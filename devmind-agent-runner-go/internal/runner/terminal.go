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

var errTerminalCancelled = errors.New("terminal command cancelled")

type terminalSlot struct {
	view          *workspace.View
	ctx           context.Context
	cancel        context.CancelFunc
	cancelCommand context.CancelCauseFunc
	active        chan struct{}
	idle          *time.Timer
	idleClosed    <-chan struct{}
	expires       time.Time
	shell         *terminal.Shell // accessed by the active job or after it exits
	cwd           string
	started       bool
	lastCwd       *string // snapshot published under the runner lock
}

func (r *runner) terminalView(id string, s *session) *workspace.View {
	view := r.recentViews[id]
	if s != nil {
		view = s.view
		if s.terminalClosed {
			view = nil
		}
	}
	for mutation := range r.workspaceMutations {
		if view != nil && view.MatchesRepository(mutation.ProjectID, mutation.WorkspaceOwner, mutation.WorkspaceKey) {
			return nil
		}
	}
	return view
}

func (r *runner) startTerminalExec(ctx context.Context, link *control.Link, command protocol.Command, s *session) {
	id := command.SessionID
	ack := frame{"type": "terminal_exec_ack", "requestId": command.RequestID, "ok": false}
	view := r.locateView(id, s)
	if r.execShell == "" || view == nil || command.RequestID == "" || r.terminalJobs >= r.maxConcurrent {
		ack["error"] = "Terminal unavailable, invalid request or runner at capacity"
		link.Send(ack)
		return
	}
	policy := r.terminalPolicy(id)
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
			var oldestID string
			var oldest time.Time
			for nextID, next := range r.terminals {
				if next.active == nil && (oldestID == "" || next.expires.Before(oldest)) {
					oldestID, oldest = nextID, next.expires
				}
			}
			if oldestID == "" {
				ack["error"] = "Runner terminal limit reached"
				link.Send(ack)
				return
			}
			previous = r.retireTerminal(oldestID)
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
	idleClosed := slot.idleClosed
	done := make(chan struct{})
	slot.active = done
	job, cancel := context.WithCancelCause(slot.ctx)
	slot.cancelCommand = cancel
	r.terminalJobs++
	r.children.Add(1)
	req := command.Payload.(*protocol.TerminalExec)
	go func() {
		defer r.children.Done()
		defer cancel(nil)
		if previous != nil {
			<-previous
		}
		if idleClosed != nil {
			<-idleClosed
		}
		r.executeTerminal(job, slot, req, ack, policy)
		r.mu.Lock()
		defer r.mu.Unlock()
		if errors.Is(context.Cause(job), errTerminalCancelled) && ack["ok"] != true {
			delete(ack, "error")
			ack["ok"], ack["cancelled"], ack["exitCode"], ack["cwd"] = true, true, 130, slot.cwd
		}
		close(done)
		slot.active = nil
		slot.cancelCommand = nil
		if slot.started {
			cwd := slot.cwd
			slot.lastCwd = &cwd
		}
		r.terminalJobs--
		if r.terminals[id] == slot {
			slot.expires = time.Now().Add(terminalIdle)
			slot.idle = time.AfterFunc(terminalIdle, func() {
				r.mu.Lock()
				defer r.mu.Unlock()
				if r.terminals[id] == slot && slot.active == nil && !time.Now().Before(slot.expires) {
					if shell := slot.shell; shell != nil {
						slot.shell = nil
						closed := make(chan struct{})
						slot.idleClosed = closed
						r.children.Add(1)
						go func() {
							defer r.children.Done()
							defer close(closed)
							shell.Close()
						}()
					}
				}
			})
		}
		if r.link == link {
			link.Send(ack)
		}
	}()
}

// Completion snapshots the last validated cwd and never joins the command queue.
func (r *runner) startTerminalComplete(ctx context.Context, link *control.Link, command protocol.Command, s *session) {
	ack := frame{"type": "terminal_complete_ack", "requestId": command.RequestID, "ok": false}
	view := r.locateView(command.SessionID, s)
	if r.execShell == "" || view == nil || command.RequestID == "" || r.terminalCompletions >= r.maxConcurrent {
		ack["error"] = "Terminal completion unavailable, invalid request or runner at capacity"
		link.Send(ack)
		return
	}
	policy := r.terminalPolicy(command.SessionID)
	req := command.Payload.(*protocol.TerminalComplete)
	cwd := req.Cwd
	if slot := r.terminals[command.SessionID]; slot != nil && slot.view == view && slot.lastCwd != nil {
		cwd = *slot.lastCwd
	}
	r.terminalCompletions++
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		job, cancel := context.WithTimeout(ctx, 5*time.Second)
		defer cancel()
		root, err := view.OpenDirectory()
		if err == nil {
			var word string
			var candidates []string
			word, candidates, err = terminal.Complete(job, root, cwd, req.Input, policy.Allow)
			_ = root.Close()
			if err == nil {
				budget := 48 << 10
				for i, candidate := range candidates {
					candidate = protocol.RedactToken(candidate, r.token)
					budget -= len(candidate)
					if budget < 0 {
						candidates = candidates[:i]
						break
					}
					candidates[i] = candidate
				}
				ack["ok"], ack["word"], ack["candidates"] = true, protocol.RedactToken(word, r.token), candidates
			}
		}
		if err != nil {
			ack["error"] = protocol.RedactToken(err.Error(), r.token)
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		r.terminalCompletions--
		if r.link == link {
			link.Send(ack)
		}
	}()
}

func (r *runner) executeTerminal(job context.Context, slot *terminalSlot, req *protocol.TerminalExec, ack frame, policy terminal.Policy) {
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
		if _, err := terminal.Authorize(root, initial, req.Command, policy); err != nil {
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
	ctx, cancel := context.WithTimeout(job, timeout)
	defer cancel()
	outcome, err := slot.shell.RunInWorkspace(ctx, root, initial, req.Command, policy)
	timedOut := errors.Is(err, context.DeadlineExceeded)
	cancelled := errors.Is(err, context.Canceled) && errors.Is(context.Cause(job), errTerminalCancelled)
	if err != nil && !timedOut && !cancelled {
		ack["error"] = protocol.RedactToken(err.Error(), r.token)
		return
	}
	if timedOut {
		ack["timedOut"] = true
		outcome.Cwd = initial
	} else if cancelled {
		ack["cancelled"] = true
		outcome.ExitCode, outcome.Cwd = 130, initial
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
	idleClosed := slot.idleClosed
	closed := make(chan struct{})
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		defer close(closed)
		if active != nil {
			<-active
		}
		if idleClosed != nil {
			<-idleClosed
		}
		if slot.shell != nil {
			slot.shell.Close()
		}
	}()
	return closed
}
