package runner

import (
	"context"
	"encoding/json"
	"io"
	"os"
	"os/exec"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/claude"
	"devmind-agent-runner-go/internal/process"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/sessionio"
)

type session struct {
	cancel        context.CancelFunc
	input         chan protocol.Command
	inputFinished bool
}

func (r *runner) runSession(ctx context.Context, s *session, id string, f *protocol.Launch) {
	defer r.children.Done()
	defer s.cancel()
	code := r.runClaude(ctx, s, id, f)

	r.mu.Lock()
	defer r.mu.Unlock()
	delete(r.sessions, id)
	for len(s.input) > 0 {
		r.pendingBytes -= (<-s.input).Size
	}
	if r.link != nil {
		r.link.Send(frame{"type": "exit", "sessionId": id, "code": code})
	}
}

func (r *runner) runClaude(ctx context.Context, s *session, id string, f *protocol.Launch) int {
	fail := func(message string) int {
		if ctx.Err() != nil {
			return -1
		}
		r.emit(event(id, "error", message, "stderr", nil))
		return 2
	}
	if err := r.root.Mkdir(id, 0700); err != nil {
		return fail("Could not create the session workspace (it may already exist)")
	}
	defer func() {
		if err := r.root.RemoveAll(id); err != nil {
			r.emit(event(id, "system", "Could not clean the session workspace", "stderr", nil))
		}
	}()
	work, err := r.root.OpenRoot(id)
	if err != nil {
		return fail("Could not open the session workspace")
	}
	defer work.Close()
	if protocol.Present(f.ContextManifest) {
		if err := r.prepareContext(ctx, work, id, f.ContextManifest); err != nil {
			return fail("Could not prepare the session context: " + err.Error())
		}
	}
	cmd := exec.CommandContext(ctx, r.claude, claude.Args(f.Model, f.PermissionMode, f.ResumeSessionID)...)
	cmd.Dir = work.Name()
	cmd.Env = append(cmd.Environ(), "CLAUDE_CONFIG_DIR="+r.claudeConfigDir)
	cmd.WaitDelay = 2 * time.Second
	attach, release, err := process.Prepare(cmd)
	if err != nil {
		return fail("Could not prepare Claude process containment")
	}
	defer release()

	stdin, err := cmd.StdinPipe()
	if err != nil {
		return fail("Could not open Claude stdin")
	}
	defer stdin.Close()
	stdout := claude.NewLineWriter(func(line string) { r.cliLine(id, "stdout", line) })
	stderr := claude.NewLineWriter(func(line string) { r.cliLine(id, "stderr", line) })
	cmd.Stdout, cmd.Stderr = stdout, stderr
	if err := cmd.Start(); err != nil {
		return fail("Could not start Claude CLI")
	}
	if err := attach(); err != nil {
		_ = cmd.Cancel()
		_ = cmd.Wait()
		return fail("Could not contain the Claude process")
	}

	inputDone := make(chan struct{})
	go func() {
		defer close(inputDone)
		defer stdin.Close()
		if f.ResumeSessionID == "" && strings.TrimSpace(f.TaskSpec) != "" {
			if err := json.NewEncoder(stdin).Encode(claude.UserMessage(f.TaskSpec, nil)); err != nil {
				return
			}
		}
		r.writeInput(ctx, s, work, stdin)
	}()
	waitErr := cmd.Wait()
	// Wait closes the stdin pipe, which releases a writer blocked on a dead child.
	s.cancel()
	<-inputDone
	stdout.Flush()
	stderr.Flush()
	code := cmd.ProcessState.ExitCode()
	if waitErr != nil && code == 0 {
		r.emit(event(id, "error", "Claude stream interrupted", "stderr", nil))
		return 2
	}
	return code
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
