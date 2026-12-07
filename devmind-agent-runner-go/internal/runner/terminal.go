package runner

import (
	"context"
	"encoding/json"
	"errors"
	"path/filepath"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/terminal"
	"devmind-agent-runner-go/internal/workspace"
)

const terminalIdle = 30 * time.Minute

type terminalSlot struct {
	view    *workspace.View
	ctx     context.Context
	cancel  context.CancelFunc
	active  chan struct{}
	idle    *time.Timer
	expires time.Time
	shell   *terminal.Shell // accessed by the active job or after it exits
	cwd     string
	started bool
}

func (r *runner) startTerminalExec(ctx context.Context, link *control.Link, command protocol.Command, s *session) {
	id := command.SessionID
	ack := frame{"type": "terminal_exec_ack", "requestId": command.RequestID, "ok": false}
	view := r.recentViews[id]
	if s != nil {
		view = s.view
		if s.terminalClosed {
			view = nil
		}
	}
	if r.execShell == "" || view == nil || command.RequestID == "" || r.terminalJobs >= r.maxConcurrent {
		ack["error"] = "Terminal unavailable, invalid request or runner at capacity"
		link.Send(ack)
		return
	}
	for mutation := range r.workspaceMutations {
		if view.MatchesRepository(mutation.ProjectID, mutation.WorkspaceOwner, mutation.WorkspaceKey) {
			ack["error"] = "Session workspace is being finalized or released"
			link.Send(ack)
			return
		}
	}
	slot := r.terminals[id]
	if slot != nil && slot.active != nil {
		ack["error"] = "Session terminal is already executing a command"
		link.Send(ack)
		return
	}
	var previous <-chan struct{}
	if slot != nil && slot.view != view {
		previous = r.retireTerminal(id)
		slot = nil
	}
	if slot == nil {
		if len(r.terminals) >= 64 {
			ack["error"] = "Runner terminal limit reached"
			link.Send(ack)
			return
		}
		slot = &terminalSlot{view: view}
		slot.ctx, slot.cancel = context.WithCancel(ctx)
		if r.terminals == nil {
			r.terminals = make(map[string]*terminalSlot)
		}
		r.terminals[id] = slot
	}
	if slot.idle != nil {
		slot.idle.Stop()
	}
	done := make(chan struct{})
	slot.active = done
	r.terminalJobs++
	r.children.Add(1)
	req := command.Payload.(*protocol.TerminalExec)
	go func() {
		defer r.children.Done()
		if previous != nil {
			<-previous
		}
		r.executeTerminal(slot, req, ack)
		r.mu.Lock()
		defer r.mu.Unlock()
		close(done)
		slot.active = nil
		r.terminalJobs--
		if r.terminals[id] == slot {
			slot.expires = time.Now().Add(terminalIdle)
			slot.idle = time.AfterFunc(terminalIdle, func() {
				r.mu.Lock()
				defer r.mu.Unlock()
				if r.terminals[id] == slot && slot.active == nil && !time.Now().Before(slot.expires) {
					r.retireTerminal(id)
				}
			})
		}
		if r.link == link {
			link.Send(ack)
		}
	}()
}

func (r *runner) executeTerminal(slot *terminalSlot, req *protocol.TerminalExec, ack frame) {
	root, err := slot.view.OpenDirectory()
	if err != nil {
		ack["error"] = err.Error()
		return
	}
	defer root.Close()
	initial := req.Cwd
	if slot.started {
		initial = slot.cwd
	}
	if slot.shell == nil || !slot.shell.Alive() {
		dir, err := workspace.OpenChildDirectory(root, initial)
		if err != nil {
			ack["error"] = "Terminal starting directory is unavailable or outside the workspace"
			return
		}
		defer dir.Close()
		rel, err := filepath.Rel(root.Name(), dir.Name())
		if err != nil {
			ack["error"] = "Terminal starting directory is unavailable"
			return
		}
		initial = filepath.ToSlash(rel)
		if initial == "." {
			initial = ""
		}
		if _, err := terminal.Authorize(root, initial, req.Command, r.terminalAllowlist); err != nil {
			ack["error"] = err.Error()
			return
		}
		slot.shell, err = terminal.Start(slot.ctx, r.execShell, dir.Name())
		if err != nil {
			ack["error"] = err.Error()
			return
		}
		slot.cwd, slot.started = initial, true
	}
	timeout := r.terminalTimeout
	if timeout <= 0 {
		timeout = 60 * time.Second
	}
	ctx, cancel := context.WithTimeout(slot.ctx, timeout)
	defer cancel()
	outcome, err := slot.shell.RunInWorkspace(ctx, root, initial, req.Command, r.terminalAllowlist)
	timedOut := errors.Is(err, context.DeadlineExceeded)
	if err != nil && !timedOut {
		ack["error"] = protocol.RedactToken(err.Error(), r.token)
		return
	}
	if timedOut {
		ack["timedOut"] = true
		outcome.Cwd = initial
	} else {
		slot.cwd, slot.started = outcome.Cwd, true
	}
	ack["ok"], ack["exitCode"], ack["cwd"] = true, outcome.ExitCode, outcome.Cwd
	stdout, stderr := protocol.RedactToken(outcome.Stdout, r.token), protocol.RedactToken(outcome.Stderr, r.token)
	ack["stdout"], ack["stderr"] = stdout, stderr
	if encoded, _ := json.Marshal(ack); len(encoded) > 480<<10 {
		ack["stdout"] = stdout[max(0, len(stdout)-(32<<10)):]
		ack["stderr"] = stderr[max(0, len(stderr)-(32<<10)):]
	}
}

// retireTerminal removes admission under r.mu and returns a signal that the
// worker and process have both exited. Filesystem cleanup waits outside r.mu.
func (r *runner) retireTerminal(id string) <-chan struct{} {
	slot := r.terminals[id]
	if slot == nil {
		return nil
	}
	delete(r.terminals, id)
	if slot.idle != nil {
		slot.idle.Stop()
	}
	slot.cancel()
	active := slot.active
	closed := make(chan struct{})
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		defer close(closed)
		if active != nil {
			<-active
		}
		if slot.shell != nil {
			slot.shell.Close()
		}
	}()
	return closed
}
