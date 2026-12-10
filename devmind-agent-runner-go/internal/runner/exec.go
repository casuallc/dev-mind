package runner

import (
	"context"
	"errors"
	"math"
	"os"
	"path"
	"path/filepath"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/execjob"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/workspace"
)

const maxPendingExecutions = 64

// startExec is called with runner.mu held.
func (r *runner) startExec(ctx context.Context, link *control.Link, command protocol.Command) {
	if strings.TrimSpace(command.ExecID) == "" {
		return
	}
	if _, running := r.executions[command.ExecID]; running {
		return
	}
	if len(r.executions) >= cap(r.execSlots)+maxPendingExecutions {
		link.Send(frame{"type": "exec_exit", "execId": command.ExecID, "code": -1, "error": "Runner exec capacity reached"})
		return
	}
	req := command.Payload.(*protocol.Exec)
	if !r.applyProxy(req.Proxy) {
		link.Send(frame{"type": "exec_exit", "execId": command.ExecID, "code": -1, "error": "Invalid node proxy"})
		return
	}
	proxy := r.nodeProxy.Load()
	if r.executions == nil {
		r.executions = make(map[string]struct{})
	}
	r.executions[command.ExecID] = struct{}{}
	hasSlot := false
	select {
	case r.execSlots <- struct{}{}:
		hasSlot = true
	default:
	}
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		if !hasSlot {
			select {
			case r.execSlots <- struct{}{}:
			case <-ctx.Done():
				r.mu.Lock()
				delete(r.executions, command.ExecID)
				r.mu.Unlock()
				return
			}
		}
		defer func() { <-r.execSlots }()
		id := command.ExecID
		jobCtx, cancel := context.WithCancel(ctx)
		defer cancel()
		send := func(message frame) {
			deadline, stop := context.WithTimeout(ctx, 15*time.Second)
			defer stop()
			if !link.SendWait(deadline, message) {
				cancel()
			}
		}
		emit := func(stream, chunk string) {
			chunk = protocol.RedactToken(chunk, r.token)
			if req.Repo != nil {
				chunk = protocol.RedactToken(chunk, req.Repo.Token)
			}
			send(frame{"type": "exec_log", "execId": id, "stream": stream, "chunk": chunk})
		}
		code, err := r.executeJob(workspace.WithGitProxy(jobCtx, proxy.For("git")), req, proxy.For("exec"), emit)
		exit := frame{"type": "exec_exit", "execId": id, "code": code}
		if errors.Is(err, context.DeadlineExceeded) {
			exit["timedOut"] = true
		}
		if err != nil {
			message := protocol.RedactToken(err.Error(), r.token)
			if req.Repo != nil {
				message = protocol.RedactToken(message, req.Repo.Token)
			}
			exit["error"] = message
		}
		r.mu.Lock()
		delete(r.executions, id)
		r.mu.Unlock()
		send(exit)
	}()
}

func (r *runner) executeJob(ctx context.Context, req *protocol.Exec, proxy string, emit func(string, string)) (int, error) {
	timeout := 1800 * time.Second
	if req.TimeoutSec != nil {
		if *req.TimeoutSec < 1 || *req.TimeoutSec > (math.MaxInt64/int64(time.Second))-120 {
			return -1, errors.New("invalid exec timeout")
		}
		timeout = time.Duration(*req.TimeoutSec) * time.Second
	}
	command, err := execjob.Prepare(req.Command, r.execAllowlist, r.execShell)
	if err != nil {
		return -1, err
	}
	values, err := execjob.WithScanPath(proxyEnvironment(req.Env, proxy, false), r.scanToolPaths)
	if err != nil {
		return -1, err
	}
	env, err := execjob.Environment(values)
	if err != nil {
		return -1, err
	}
	if req.Bundle != nil && req.Bundle.Kind == execjob.ProgramKind {
		return r.executeProgram(ctx, req, values, command, timeout, emit)
	}
	preparation, cancelPrep := context.WithTimeout(ctx, 120*time.Second)
	defer cancelPrep()
	var bindings map[string]string
	var scratchRoot *os.Root
	if command.NeedsScratch() || req.Bundle != nil {
		scratch, err := r.workspaces.NewExecScratch()
		if err != nil {
			return -1, err
		}
		defer func() {
			if err := scratch.Close(); err != nil {
				emit("stderr", "[runner] could not clean the execution scratch directory")
			}
		}()
		scratchRoot = scratch.Root
	}
	if req.Bundle != nil {
		path, err := execjob.LabBundlePath(req.Bundle.Kind, req.Bundle.ID)
		if err != nil {
			return -1, err
		}
		bindings, err = execjob.MaterializeLabBundle(preparation, r.transfers, scratchRoot, path)
		if err != nil {
			return -1, err
		}
		for key, value := range bindings {
			env = append(env, key+"="+value)
		}
		emit("stdout", "[runner] decision lab bundle is ready")
	}
	var base *workspace.Directory
	if req.Repo != nil && strings.TrimSpace(req.Repo.RemoteURL) != "" {
		repo := req.Repo
		base, err = r.workspaces.OpenBuild(preparation, req.ProjectID, req.WorkspaceID, repo.Branch, repo.Commit,
			workspace.Repository{RemoteURL: repo.RemoteURL, Token: repo.Token})
	} else {
		base, err = r.workspaces.OpenExec(req.ProjectID, r.execWorkDir)
	}
	if err != nil {
		return -1, err
	}
	defer base.Close()
	workingDir := path.Clean(strings.ReplaceAll(req.WorkingDir, `\`, "/"))
	if strings.HasPrefix(workingDir, "/") {
		return -1, errors.New("invalid exec working directory")
	}
	dir, err := workspace.OpenChildDirectory(base.Root, workingDir)
	if err != nil {
		return -1, errors.New("invalid exec working directory")
	}
	defer dir.Close()
	job, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	code, err := command.Run(job, dir.Name(), scratchRoot, env, bindings, emit)
	if errors.Is(err, context.DeadlineExceeded) {
		emit("stderr", "[runner] execution timed out")
	}
	return code, err
}

func (r *runner) executeProgram(ctx context.Context, req *protocol.Exec, values map[string]string, command execjob.Command, timeout time.Duration, emit func(string, string)) (int, error) {
	endpoint, err := execjob.ProgramBundlePath(req.Bundle.ID)
	if err != nil {
		return -1, err
	}
	scratch, err := r.workspaces.NewExecScratch()
	if err != nil {
		return -1, err
	}
	defer func() {
		if err := scratch.Close(); err != nil {
			emit("stderr", "[runner] could not clean the test program bundle")
		}
	}()
	const packageDir = "package"
	if err := scratch.Root.Mkdir(packageDir, 0700); err != nil {
		return -1, errors.New("could not create test program workspace")
	}
	root, err := os.OpenRoot(filepath.Join(scratch.Root.Name(), packageDir))
	if err != nil {
		return -1, errors.New("could not open test program workspace")
	}
	defer root.Close()
	preparation, cancelPrep := context.WithTimeout(ctx, 190*time.Second)
	defer cancelPrep()
	manifest, err := execjob.MaterializeProgram(preparation, r.transfers, scratch.Root, root, endpoint)
	if err != nil {
		return -1, err
	}
	env, err := execjob.PrepareProgramInput(root, values)
	if err != nil {
		return -1, err
	}
	if err := execjob.CheckProgramRuntime(preparation, manifest, values, r.toolchainDetector); err != nil {
		return -1, err
	}
	emit("stdout", "[runner] test program bundle is ready")
	return runProgram(ctx, root, scratch.Root, req.WorkingDir, command, env, timeout, emit)
}

func runProgram(ctx context.Context, root, scratch *os.Root, workingDir string, command execjob.Command, env []string, timeout time.Duration, emit func(string, string)) (int, error) {
	dir, err := workspace.OpenChildDirectory(root, strings.ReplaceAll(workingDir, `\`, "/"))
	if err != nil {
		return -1, errors.New("invalid test program working directory")
	}
	defer dir.Close()
	job, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	code, err := command.Run(job, dir.Name(), scratch, env, nil, emit)
	if errors.Is(err, context.DeadlineExceeded) {
		emit("stderr", "[runner] execution timed out")
	}
	if (err == nil || errors.Is(err, context.DeadlineExceeded)) && ctx.Err() == nil {
		if collectErr := execjob.CollectProgram(ctx, root, emit); collectErr != nil {
			emit("stderr", "[runner] could not collect test program outputs")
		}
	}
	return code, err
}
