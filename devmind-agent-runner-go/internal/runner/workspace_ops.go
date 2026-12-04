package runner

import (
	"context"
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
		if r.link == link {
			link.Send(ack)
		}
	}()
}
