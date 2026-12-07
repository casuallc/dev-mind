package runner

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"

	"devmind-agent-runner-go/internal/claude"
	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/process"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/sessionio"
	"devmind-agent-runner-go/internal/workspace"
)

type session struct {
	cancel        context.CancelFunc
	input         chan protocol.Command
	inputFinished bool
	view          *workspace.View
	refreshStatus chan struct{}
	mutatingTools map[string]struct{}
	output        *sessionOutput
	collectDone   chan struct{}
	collectLink   *control.Link

	terminalClosed bool
}

func (r *runner) runSession(service, ctx context.Context, s *session, id string, f *protocol.Launch, proxy *protocol.NodeProxy) {
	defer r.children.Done()
	defer s.cancel()
	code := r.runClaude(service, workspace.WithGitProxy(ctx, proxy.For("git")), s, id, f, proxy.For("claude"))

	r.mu.Lock()
	defer r.mu.Unlock()
	delete(r.sessions, id)
	if s.view != nil {
		r.rememberView(id, s.view)
	}
	for len(s.input) > 0 {
		r.pendingBytes -= (<-s.input).Size
	}
	if r.link != nil {
		r.link.Send(frame{"type": "exit", "sessionId": id, "code": code})
	}
}

func (r *runner) runClaude(service, ctx context.Context, s *session, id string, f *protocol.Launch, proxy string) int {
	fail := func(message string) int {
		if ctx.Err() != nil {
			return -1
		}
		r.emit(event(id, "error", message, "stderr", nil))
		return 2
	}
	shared, code, task, track, cleanup, err := r.openWorkspace(ctx, id, f)
	if err != nil {
		return fail(err.Error())
	}
	defer func() {
		if f.Kind == "chat" {
			r.mu.Lock()
			s.terminalClosed = true
			closed := r.retireTerminal(id)
			r.mu.Unlock()
			if closed != nil {
				<-closed
			}
		}
		if err := cleanup(); err != nil {
			r.emit(event(id, "system", "Could not clean the session workspace", "stderr", nil))
		}
	}()
	if track {
		if err := workspace.CheckSessionRecord(code); err != nil {
			return fail(err.Error())
		}
	}
	if protocol.Present(f.ContextManifest) {
		if err := r.prepareContext(ctx, shared, code, id, f.ContextManifest); err != nil {
			return fail("Could not prepare the session context: " + err.Error())
		}
	}
	cmd := exec.CommandContext(ctx, r.claude, claude.Args(f.Model, f.PermissionMode, f.ResumeSessionID)...)
	cmd.Dir = shared.Name()
	cmd.Env = append(cmd.Environ(), "CLAUDE_CONFIG_DIR="+r.claudeConfigDir)
	for key, value := range proxyEnvironment(f.Env, proxy, true) {
		cmd.Env = append(cmd.Env, key+"="+value)
	}
	cmd.WaitDelay = 2 * time.Second
	attach, release, err := process.Prepare(cmd)
	if err != nil {
		return fail("Could not prepare Claude process containment")
	}
	release = sync.OnceFunc(release)
	defer release()

	stdin, err := cmd.StdinPipe()
	if err != nil {
		return fail("Could not open Claude stdin")
	}
	defer stdin.Close()
	stdout := process.NewLineWriter(func(line string) { r.cliLine(id, "stdout", line) })
	stderr := process.NewLineWriter(func(line string) { r.cliLine(id, "stderr", line) })
	cmd.Stdout, cmd.Stderr = stdout, stderr
	if err := cmd.Start(); err != nil {
		return fail("Could not start Claude CLI")
	}
	if err := attach(); err != nil {
		_ = cmd.Cancel()
		_ = cmd.Wait()
		return fail("Could not contain the Claude process")
	}
	if track {
		clear, err := workspace.TrackSession(code, cmd.Process.Pid)
		if err != nil {
			r.emit(event(id, "system", "Could not record the session process for restart reconciliation", "stderr", nil))
		} else {
			defer clear()
		}
	}

	// Java only exposes workspaces whose directories were registered for
	// this session, so local project mappings and legacy fallback stay private.
	var output *sessionOutput
	if f.Kind == "chat" || f.Kind == "worklog" || f.Repo != nil || len(f.Repos) > 0 {
		output = &sessionOutput{root: code}
		if f.Kind == "worklog" {
			output.cutoff = time.Now().Add(-10 * time.Minute)
		}
		r.mu.Lock()
		s.output = output
		r.mu.Unlock()
		if view, err := r.workspaces.Observe(code); err == nil {
			r.mu.Lock()
			s.view = view
			s.refreshStatus = make(chan struct{}, 1)
			r.mu.Unlock()
			done := make(chan struct{})
			go func() {
				defer close(done)
				r.watchWorkspace(ctx, id, s)
			}()
			defer func() { s.cancel(); <-done }()
		}
	}

	inputDone := make(chan struct{})
	go func() {
		defer close(inputDone)
		defer stdin.Close()
		if f.ResumeSessionID == "" && strings.TrimSpace(task) != "" {
			if err := json.NewEncoder(stdin).Encode(claude.UserMessage(task, nil)); err != nil {
				return
			}
		}
		r.writeInput(ctx, s, code, stdin)
	}()
	waitErr := cmd.Wait()
	// Wait closes the stdin pipe, which releases a writer blocked on a dead child.
	s.cancel()
	<-inputDone
	stdout.Flush()
	stderr.Flush()
	release()
	if output != nil {
		r.finishOutput(service, s, id, output)
	}
	exitCode := cmd.ProcessState.ExitCode()
	if waitErr != nil && exitCode == 0 {
		r.emit(event(id, "error", "Claude stream interrupted", "stderr", nil))
		return 2
	}
	return exitCode
}

func (r *runner) openWorkspace(ctx context.Context, id string, f *protocol.Launch) (shared, code *os.Root, task string, track bool, cleanup func() error, err error) {
	repos := f.Repos
	if len(repos) <= 1 && f.Repo != nil {
		repos = []protocol.Repository{*f.Repo}
	}
	if len(repos) > 0 {
		managed, err := r.workspaces.OpenRepositories(ctx, f.ProjectID, f.WorkspaceOwner, f.WorkspaceKey, repositorySpecs(repos))
		if err != nil {
			return nil, nil, "", false, nil, err
		}
		task := "【代码目录】" + managed.CodePath + "/\n请先进入此目录，读取其中的 CLAUDE.local.md，再执行 Git 命令和代码操作。"
		if strings.TrimSpace(f.TaskSpec) != "" {
			task += "\n\n" + f.TaskSpec
		}
		return managed.Root, managed.Code, task, true, func() error {
			checkCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
			defer cancel()
			dirty, _ := managed.Changes(checkCtx)
			for _, name := range dirty {
				r.emit(event(id, "system", "["+name+"] 工作区存在未提交改动，已保留在节点", "stdout", nil))
			}
			return managed.Close()
		}, nil
	}
	var dir *workspace.Directory
	switch f.Kind {
	case "chat":
		dir, err = r.workspaces.OpenChat(id)
	case "worklog":
		dir, err = r.workspaces.OpenWorklog(r.worklogRoot, f.WorklogOwner)
	default:
		dir, err = r.workspaces.OpenProject(f.ProjectID, id)
	}
	if err != nil {
		return nil, nil, "", false, nil, err
	}
	return dir.Root, dir.Root, f.TaskSpec, dir.TrackSession, dir.Close, nil
}

func (r *runner) writeInput(ctx context.Context, s *session, work *os.Root, stdin io.Writer) {
	encoder := json.NewEncoder(stdin)
	for {
		select {
		case <-ctx.Done():
			return
		case input, ok := <-s.input:
			if !ok {
				return
			}
			err := encoder.Encode(inputMessage(work, input))
			r.mu.Lock()
			r.pendingBytes -= input.Size
			r.mu.Unlock()
			if err != nil {
				return
			}
		}
	}
}

func inputMessage(work *os.Root, command protocol.Command) frame {
	if response, ok := command.Payload.(*protocol.Authorize); ok {
		return claude.PermissionResult(command.RequestID, response.Accepted, response.Scope)
	}
	input := command.Payload.(*protocol.Input)
	images := make([]claude.Image, len(input.Images))
	for i, image := range input.Images {
		images[i] = claude.Image{MediaType: image.MediaType, Data: image.Data}
	}
	files := make([]sessionio.InputFile, len(input.Files))
	for i, file := range input.Files {
		files[i] = sessionio.InputFile(file)
	}
	return claude.UserMessage(sessionio.WithInputFiles(work, input.Text, files), images)
}
