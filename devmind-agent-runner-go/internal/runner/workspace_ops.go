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

// startWorkspaceRelease is called under the runner mutex. Git and filesystem
// operations run in a bounded background job.
func (r *runner) startWorkspaceRelease(ctx context.Context, link *control.Link, command protocol.Command, running bool) {
	ack := frame{"type": "workspace_release_ack", "requestId": command.RequestID, "ok": false}
	if running || command.RequestID == "" || !workspace.ValidSessionID(command.SessionID) ||
		r.workspaceJobs >= r.maxConcurrent {
		ack["error"] = "Invalid release request, session still active or runner at capacity"
		link.Send(ack)
		return
	}
	req := command.Payload.(*protocol.WorkspaceRelease)
	r.workspaceJobs++
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		timeout := (60 + 120*time.Duration(len(req.Repos))) * time.Second
		job, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		detail, err := r.workspaces.Release(job, req.ProjectID, req.WorkspaceOwner, req.WorkspaceKey,
			repositorySpecs(req.Repos), req.DeleteRemoteBranch)
		if err == nil {
			ack["ok"], ack["detail"] = true, detail
		} else {
			ack["error"] = err.Error()
			if detail != "" {
				ack["error"] = detail + "\n" + err.Error()
			}
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		r.workspaceJobs--
		if err == nil || detail != "" {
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
		delete(r.recentViews, r.recentIDs[0])
		r.recentIDs = r.recentIDs[1:]
	}
}

// Called under the runner mutex. Only the immutable workspace view is passed
// to the background job.
func (r *runner) startWorkspaceQuery(ctx context.Context, link *control.Link, command protocol.Command, s *session) {
	ack := frame{"type": "workspace_query_ack", "requestId": command.RequestID, "ok": false}
	view := r.recentViews[command.SessionID]
	if s != nil {
		view = s.view
	}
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
