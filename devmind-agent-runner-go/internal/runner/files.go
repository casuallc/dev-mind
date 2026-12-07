package runner

import (
	"context"
	"encoding/json"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/nodeops"
	"devmind-agent-runner-go/internal/protocol"
)

// File operations run off the control loop, with node-wide admission limits.
func (r *runner) startFileOperation(ctx context.Context, link *control.Link, command protocol.Command) {
	ack := frame{"type": "file_ack", "requestId": command.RequestID, "ok": false}
	if command.RequestID == "" || r.fileJobs >= r.maxConcurrent {
		ack["error"] = "Invalid file request or runner at capacity"
		link.Send(ack)
		return
	}
	req := command.Payload.(*protocol.FileOperation)
	r.fileJobs++
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		timeout := 25 * time.Second
		if req.Op == "upload" || req.Op == "download" {
			timeout = 280 * time.Second
		}
		job, cancel := context.WithTimeout(ctx, timeout)
		defer cancel()
		data, err := nodeops.FileOperation(job, nodeops.FileRequest(*req), r.transfers)
		if err == nil {
			ack["ok"], ack["payload"] = true, data
			// The Java service receives individual JSON messages up to 512 KiB.
			if encoded, err := json.Marshal(ack); err != nil || len(encoded) > 512<<10 {
				delete(ack, "payload")
				ack["ok"], ack["error"] = false, "File response is too large for the node control channel"
			}
		} else {
			ack["error"] = protocol.RedactToken(err.Error(), r.token)
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		r.fileJobs--
		if r.link == link {
			link.Send(ack)
		}
	}()
}
