package runner

import (
	"context"
	"encoding/base64"
	"regexp"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/terminal"
	"devmind-agent-runner-go/internal/workspace"
)

// terminalWorkspaceKey mirrors the Java runner: CAP-115 terminal workspaces
// carry a term-/req-/sid- pseudo-session key instead of a session UUID.
var terminalWorkspaceKey = regexp.MustCompile(`^(term|req|sid)-`)

// locateView resolves the workspace view for a session or a bound terminal
// workspace key. Called under the runner mutex. A persisted binding whose
// directory vanished is dropped here.
func (r *runner) locateView(id string, s *session) *workspace.View {
	if view := r.terminalView(id, s); view != nil {
		return view
	}
	if r.bindings == nil {
		return nil
	}
	dir, ok := r.bindings.get(id)
	if !ok {
		return nil
	}
	view, err := r.workspaces.ObservePath(dir)
	if err != nil {
		r.bindings.remove(id)
		return nil
	}
	for mutation := range r.workspaceMutations {
		if view.MatchesRepository(mutation.ProjectID, mutation.WorkspaceOwner, mutation.WorkspaceKey) {
			return nil
		}
	}
	r.rememberView(id, view)
	return view
}

// terminalPolicy reports the command policy for a session or terminal
// workspace key: bound term-/req-/sid- workspaces get the write tier
// (CAP-115 M2, mirroring the Java runner's TerminalHandler).
func (r *runner) terminalPolicy(id string) terminal.Policy {
	bound := false
	if r.bindings != nil {
		_, bound = r.bindings.get(id)
	}
	if !bound {
		return terminal.Policy{Allow: r.terminalAllowlist, Redirect: r.terminalAllowRedirect}
	}
	if r.terminalWriteAllowlist != nil {
		// 与 Java 一致：显式空表拒绝一切命令；重定向对绑定工作区恒开。
		return terminal.Policy{Allow: r.terminalWriteAllowlist, Redirect: true}
	}
	return terminal.WriteProfile()
}

// startTerminalWsPrepare materializes a terminal workspace (v26
// terminal_ws_prepare). Called under the runner mutex; git and filesystem
// work run in a bounded background job.
func (r *runner) startTerminalWsPrepare(ctx context.Context, link *control.Link, command protocol.Command) {
	ack := frame{"type": "terminal_ws_prepare_ack", "requestId": command.RequestID, "ok": false}
	req := command.Payload.(*protocol.TerminalWsPrepare)
	if command.RequestID == "" || !terminalWorkspaceKey.MatchString(req.WorkspaceKey) ||
		req.ProjectID == "" || req.WorkspaceOwner == "" || len(req.Repos) == 0 ||
		r.workspaceJobs >= r.maxConcurrent {
		ack["error"] = "Invalid terminal workspace request or runner at capacity"
		link.Send(ack)
		return
	}
	if !r.applyProxy(req.Proxy) {
		ack["error"] = "Invalid node proxy"
		link.Send(ack)
		return
	}
	ctx = workspace.WithGitProxy(ctx, r.nodeProxy.Load().For("git"))
	r.workspaceJobs++
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		job, cancel := context.WithTimeout(ctx, time.Minute+310*time.Second*time.Duration(len(req.Repos)))
		defer cancel()
		managed, err := r.workspaces.OpenRepositories(job, req.ProjectID, req.WorkspaceOwner,
			req.WorkspaceKey, repositorySpecs(req.Repos))
		if err == nil {
			err = r.bindTerminalWorkspace(req, managed, ack)
		}
		if err != nil {
			ack["error"] = protocol.RedactToken(err.Error(), r.token)
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		r.workspaceJobs--
		if r.link == link {
			link.Send(ack)
		}
	}()
}

// bindTerminalWorkspace pins the view, persists the binding and fills the ack.
// The managed workspace is closed either way: the binding keeps the directory
// addressable without holding its lease.
func (r *runner) bindTerminalWorkspace(req *protocol.TerminalWsPrepare, managed *workspace.Managed, ack frame) error {
	defer managed.Close()
	aggRoot := managed.Code.Name()
	view, err := r.workspaces.Observe(managed.Code)
	if err != nil {
		return err
	}
	worktrees := managed.Worktrees()
	r.mu.Lock()
	r.bindings.set(req.WorkspaceKey, aggRoot)
	r.rememberView(req.WorkspaceKey, view)
	r.mu.Unlock()
	ack["ok"], ack["path"], ack["branch"] = true, aggRoot, req.Repos[0].Branch
	repos := make([]frame, 0, len(worktrees))
	for _, worktree := range worktrees {
		repos = append(repos, frame{"name": worktree.Name, "path": worktree.Path, "branch": worktree.Branch})
	}
	ack["repos"] = repos
	return nil
}

// startWorkspaceFileWrite handles v26 workspace_file_write: a direct confined
// write into a session or bound terminal workspace, with optimistic locking
// via expectedSha. Called under the runner mutex.
func (r *runner) startWorkspaceFileWrite(_ context.Context, link *control.Link, command protocol.Command, s *session) {
	ack := frame{"type": "workspace_file_write_ack", "requestId": command.RequestID, "ok": false}
	req := command.Payload.(*protocol.WorkspaceFileWrite)
	if command.RequestID == "" || req.Path == "" || req.ContentBase64 == "" {
		ack["error"] = "Invalid workspace file write request"
		link.Send(ack)
		return
	}
	locateKey := req.WorkspaceKey
	if locateKey == "" {
		locateKey = command.SessionID
	}
	view := r.locateView(locateKey, s)
	if view == nil || r.workspaceJobs >= r.maxConcurrent {
		ack["error"] = "Session workspace unavailable or runner at capacity"
		link.Send(ack)
		return
	}
	content, err := base64.StdEncoding.DecodeString(req.ContentBase64)
	if err != nil {
		ack["error"] = "Invalid base64 content"
		link.Send(ack)
		return
	}
	r.workspaceJobs++
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		// 直写是同步小文件 IO（≤256 KiB），无需超时上下文。
		path, sha, conflict, err := view.WriteFile(req.Path, content, req.ExpectedSha)
		switch {
		case err != nil:
			ack["error"] = protocol.RedactToken(err.Error(), r.token)
		case conflict:
			ack["conflict"], ack["sha"] = true, sha
		default:
			ack["ok"], ack["path"], ack["sha"] = true, path, sha
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		r.workspaceJobs--
		if r.link == link {
			link.Send(ack)
		}
	}()
}
