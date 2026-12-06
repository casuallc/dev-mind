package runner

import (
	"context"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/nodeops"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/transfer"
)

// Called under r.mu. Installation can continue across a control reconnect.
func (r *runner) startPackageInstall(ctx context.Context, link *control.Link, command protocol.Command) {
	req := command.Payload.(*protocol.PackageInstall)
	ack := frame{"type": "pkg_ack", "requestId": command.RequestID, "ok": false}
	_, busy := r.packageJobs[req.PackageID]
	if command.RequestID == "" || req.PackageID <= 0 || busy || len(r.packageJobs) >= r.maxConcurrent {
		ack["error"] = "Invalid package request, package already installing or runner at capacity"
		link.Send(ack)
		return
	}
	if r.packageJobs == nil {
		r.packageJobs = make(map[int64]struct{})
	}
	r.packageJobs[req.PackageID] = struct{}{}
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		job, cancel := context.WithTimeout(ctx, 29*time.Minute)
		defer cancel()
		location, err := nodeops.InstallPackage(job, r.workspaceRoot, r.transfers, nodeops.Package{
			ID: req.PackageID, InstallDir: req.InstallDir, FileName: req.FileName,
			Manifest: transfer.Manifest{TotalBytes: req.SizeBytes, SHA256: req.SHA256},
		})
		if err == nil {
			ack["ok"], ack["installDir"] = true, location
		} else {
			ack["error"] = protocol.RedactToken(err.Error(), r.token)
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		delete(r.packageJobs, req.PackageID)
		if r.link == link {
			link.Send(ack)
		}
	}()
}
