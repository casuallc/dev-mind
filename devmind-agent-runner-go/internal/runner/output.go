package runner

import (
	"context"
	"os"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/sessionio"
)

type sessionOutput struct {
	root   *os.Root
	cutoff time.Time
}

// startOutputCollect is called with runner.mu held. A second request for the
// same session shares the in-flight upload, and its ack targets the latest link.
func (r *runner) startOutputCollect(ctx context.Context, link *control.Link, s *session, id string) {
	ack := frame{"type": "output_collected", "sessionId": id, "ok": false}
	if s != nil && s.collectDone != nil {
		s.collectLink = link
		return
	}
	if s == nil || s.output == nil || r.workspaceJobs >= r.maxConcurrent {
		ack["error"] = "Session outputs are unavailable or runner is at capacity"
		link.Send(ack)
		return
	}
	output := s.output
	done := make(chan struct{})
	s.collectDone, s.collectLink = done, link
	r.workspaceJobs++
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		job, cancel := context.WithTimeout(ctx, 70*time.Second)
		defer cancel()
		if err := sessionio.UploadOutputs(job, r.transfers, output.root, id, output.cutoff); err != nil {
			ack["error"] = protocol.RedactToken(err.Error(), r.token)
		} else {
			ack["ok"] = true
		}
		r.mu.Lock()
		defer r.mu.Unlock()
		if r.link != nil && r.link == s.collectLink {
			r.link.Send(ack)
		}
		r.workspaceJobs--
		s.collectDone, s.collectLink = nil, nil
		close(done)
	}()
}

func (r *runner) finishOutput(service context.Context, s *session, id string, output *sessionOutput) {
	r.mu.Lock()
	s.output = nil
	done := s.collectDone
	r.mu.Unlock()
	if done != nil {
		// Collect has its own deadline and uses the same service context.
		// Wait before closing the directory or uploading a newer snapshot.
		<-done
	}
	job, cancel := context.WithTimeout(service, 3*time.Minute)
	defer cancel()
	if err := sessionio.UploadOutputs(job, r.transfers, output.root, id, output.cutoff); err != nil && service.Err() == nil {
		r.emit(event(id, "system", "Session output upload failed: "+protocol.RedactToken(err.Error(), r.token), "stderr", nil))
	}
}
