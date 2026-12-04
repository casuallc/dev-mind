package runner

import (
	"context"
	"encoding/json"
	"io"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/claude"
)

type session struct {
	cancel        context.CancelFunc
	input         chan []byte
	inputFinished bool
}

func (r *runner) runSession(ctx context.Context, s *session, f wireFrame) {
	defer r.children.Done()
	defer s.cancel()
	id := f.SessionID
	code := r.runClaude(ctx, s, f)

	r.mu.Lock()
	defer r.mu.Unlock()
	delete(r.sessions, id)
	for len(s.input) > 0 {
		r.pendingBytes -= len(<-s.input)
	}
	if r.link != nil {
		r.link.enqueue(frame{"type": "exit", "sessionId": id, "code": code})
	}
}

func (r *runner) runClaude(ctx context.Context, s *session, f wireFrame) int {
	id := f.SessionID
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
	cmd := exec.CommandContext(ctx, r.claude, claude.Args(f.Model, f.PermissionMode, f.ResumeSessionID)...)
	cmd.Dir = filepath.Join(r.root.Name(), id)
	cmd.Env = append(cmd.Environ(), "CLAUDE_CONFIG_DIR="+r.claudeConfigDir)
	cmd.WaitDelay = 2 * time.Second
	attach, release, err := claude.PrepareProcess(cmd)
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
		r.writeInput(ctx, s, stdin)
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

func (r *runner) writeInput(ctx context.Context, s *session, stdin io.Writer) {
	for {
		select {
		case <-ctx.Done():
			return
		case line, ok := <-s.input:
			if !ok {
				return
			}
			_, err := stdin.Write(line)
			r.mu.Lock()
			r.pendingBytes -= len(line)
			r.mu.Unlock()
			if err != nil {
				return
			}
		}
	}
}

func inputMessage(f wireFrame) frame {
	if f.Type == "authorize" {
		return claude.PermissionResult(f.RequestID, f.Accepted, f.Scope)
	}
	return claude.UserMessage(f.Text, f.Images)
}
