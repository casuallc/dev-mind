package runner

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/workspace"
)

func repositorySpecs(repos []protocol.Repository) []workspace.Repository {
	specs := make([]workspace.Repository, len(repos))
	for i, repo := range repos {
		specs[i] = workspace.Repository(repo)
	}
	return specs
}

// startWorkspaceMutation is called under the runner mutex. Git and filesystem
// operations run in a bounded background job.
func (r *runner) startWorkspaceMutation(ctx context.Context, link *control.Link, command protocol.Command, running bool) {
	ack := frame{"type": command.Type + "_ack", "requestId": command.RequestID, "ok": false}
	if running || command.RequestID == "" || !workspace.ValidSessionID(command.SessionID) ||
		r.workspaceJobs >= r.maxConcurrent {
		ack["error"] = "Invalid workspace request, session still active or runner at capacity"
		link.Send(ack)
		return
	}
	req := command.Payload.(*protocol.WorkspaceMutation)
	if !r.applyProxy(req.Proxy) {
		ack["error"] = "Invalid node proxy"
		link.Send(ack)
		return
	}
	ctx = workspace.WithGitProxy(ctx, r.nodeProxy.Load().For("git"))
	if r.workspaceMutations == nil {
		r.workspaceMutations = make(map[*protocol.WorkspaceMutation]struct{})
	}
	r.workspaceMutations[req] = struct{}{}
	var terminals []<-chan struct{}
	for id, slot := range r.terminals {
		if slot.view.MatchesRepository(req.ProjectID, req.WorkspaceOwner, req.WorkspaceKey) {
			terminals = append(terminals, r.retireTerminal(id))
		}
	}
	r.workspaceJobs++
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		for _, closed := range terminals {
			<-closed
		}
		finalize := command.Type == "workspace_finalize"
		perRepo := 120 * time.Second
		if finalize {
			perRepo = 310 * time.Second
		}
		job, cancel := context.WithTimeout(ctx, time.Minute+perRepo*time.Duration(len(req.Repos)))
		defer cancel()
		var detail string
		var err error
		repos := repositorySpecs(req.Repos)
		if finalize {
			detail, err = r.workspaces.Finalize(job, req.ProjectID, req.WorkspaceOwner, req.WorkspaceKey,
				repos, workspace.FinalizeOptions{DiscardChanges: req.DiscardChanges, DeleteRemoteBranch: req.DeleteRemoteBranch,
					AuthorName: req.GitAuthorName, AuthorEmail: req.GitAuthorEmail})
		} else {
			detail, err = r.workspaces.Release(job, req.ProjectID, req.WorkspaceOwner, req.WorkspaceKey, repos, req.DeleteRemoteBranch)
		}
		detail = protocol.RedactToken(detail, r.token)
		if err == nil {
			ack["ok"], ack["detail"] = true, detail
		} else {
			message := protocol.RedactToken(err.Error(), r.token)
			if detail != "" {
				message = detail + "\n" + message
			}
			ack["error"] = message
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		delete(r.workspaceMutations, req)
		r.workspaceJobs--
		if !finalize && err == nil && req.WorkspaceKey != "" && r.bindings != nil {
			// 释放成功即解绑终端工作区（CAP-115）；否则绑定会钉住后续同名目录。
			r.bindings.remove(req.WorkspaceKey)
		}
		if (!finalize && (err == nil || detail != "")) || (finalize && req.WorkspaceKey == "" && err == nil) {
			r.recentIDs = slices.DeleteFunc(r.recentIDs, func(id string) bool {
				if v := r.recentViews[id]; v != nil && v.MatchesRepository(req.ProjectID, req.WorkspaceOwner, req.WorkspaceKey) {
					delete(r.recentViews, id)
					return true
				}
				return false
			})
		}
		if r.link == link {
			link.Send(ack)
		}
	}()
}

func (r *runner) rememberView(id string, view *workspace.View) {
	const limit = 200
	if r.recentViews == nil {
		r.recentViews = make(map[string]*workspace.View)
	}
	if _, exists := r.recentViews[id]; exists {
		r.recentIDs = slices.DeleteFunc(r.recentIDs, func(entry string) bool { return entry == id })
	}
	r.recentViews[id] = view
	r.recentIDs = append(r.recentIDs, id)
	if len(r.recentIDs) > limit {
		r.retireTerminal(r.recentIDs[0])
		delete(r.recentViews, r.recentIDs[0])
		r.recentIDs = r.recentIDs[1:]
	}
}

// Called under the runner mutex. Only the immutable workspace view is passed
// to the background job.
func (r *runner) startWorkspaceQuery(ctx context.Context, link *control.Link, command protocol.Command, s *session) {
	ack := frame{"type": "workspace_query_ack", "requestId": command.RequestID, "ok": false}
	view := r.locateView(command.SessionID, s)
	if view == nil || command.RequestID == "" || r.workspaceJobs >= r.maxConcurrent {
		ack["error"] = "Session workspace unavailable, invalid query or runner at capacity"
		link.Send(ack)
		return
	}
	query := command.Payload.(*protocol.WorkspaceQuery)
	r.workspaceJobs++
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		job, cancel := context.WithTimeout(ctx, 25*time.Second)
		defer cancel()
		payload, err := view.Query(job, query.Action, query.Repo, query.Path)
		var encoded []byte
		if err == nil {
			encoded, err = json.Marshal(payload)
			if len(encoded) > protocol.MaxFrame/2 {
				err = errors.New("workspace query result is too large")
			}
		}
		if err == nil {
			ack["ok"], ack["payload"] = true, json.RawMessage(encoded)
		} else {
			ack["error"] = err.Error()
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		r.workspaceJobs--
		if r.link == link {
			link.Send(ack)
		}
	}()
}
