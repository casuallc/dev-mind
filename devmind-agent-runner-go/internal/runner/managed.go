package runner

import (
	"context"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/nodeops"
	"devmind-agent-runner-go/internal/protocol"
)

// Called under r.mu. The command is bounded; a managed service deliberately
// runs independently of both the control connection and the runner lifetime.
func (r *runner) startManagedProcess(ctx context.Context, link *control.Link, command protocol.Command) {
	req := command.Payload.(*protocol.ManagedProcess)
	ack := frame{"type": "proc_ack", "requestId": command.RequestID, "action": req.Action,
		"ok": false, "status": "UNKNOWN"}
	key := strings.ToLower(req.InstanceID)
	_, busy := r.processJobs[key]
	if command.RequestID == "" || key == "" || busy || len(r.processJobs) >= r.maxConcurrent {
		ack["error"] = "Invalid process request, instance already busy or runner at capacity"
		link.Send(ack)
		return
	}
	if r.processJobs == nil {
		r.processJobs = make(map[string]struct{})
	}
	r.processJobs[key] = struct{}{}
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		job, cancel := context.WithTimeout(ctx, 30*time.Second)
		defer cancel()
		result, err := nodeops.ManageProcess(job, r.workspaceRoot, nodeops.ProcessRequest(*req))
		if err != nil {
			ack["error"] = protocol.RedactToken(err.Error(), r.token)
		} else {
			ack["ok"], ack["status"] = true, result.Status
			if result.PID != 0 {
				ack["pid"] = result.PID
			}
			if result.Detail != "" {
				ack["detail"] = protocol.RedactToken(result.Detail, r.token)
			}
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		delete(r.processJobs, key)
		if r.link == link {
			link.Send(ack)
		}
	}()
}
