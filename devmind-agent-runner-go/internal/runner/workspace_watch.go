package runner

import (
	"context"
	"encoding/json"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/protocol"
)

const workspaceDebounce = 500 * time.Millisecond

func (s *session) requestStatus() {
	select {
	case s.refreshStatus <- struct{}{}:
	default:
	}
}

func (r *runner) noteWorkspaceEvent(id, kind, content string, payload frame) {
	switch kind {
	case "tool_use", "tool_result", "result":
	default:
		return
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	s := r.sessions[id]
	if s == nil || s.refreshStatus == nil {
		return
	}
	toolID, _ := payload["toolUseId"].(string)
	switch kind {
	case "tool_use":
		switch content {
		case "Edit", "MultiEdit", "Write", "NotebookEdit", "Bash":
			if toolID != "" && len(s.mutatingTools) < 256 {
				if s.mutatingTools == nil {
					s.mutatingTools = make(map[string]struct{})
				}
				s.mutatingTools[toolID] = struct{}{}
			}
		}
	case "tool_result":
		if _, mutating := s.mutatingTools[toolID]; mutating {
			delete(s.mutatingTools, toolID)
			s.requestStatus()
		}
	case "result":
		clear(s.mutatingTools)
		s.requestStatus()
	}
}

func (r *runner) watchWorkspace(ctx context.Context, id string, s *session) {
	timer := time.NewTimer(workspaceDebounce)
	defer timer.Stop()
	poll := time.NewTicker(15 * time.Second)
	defer poll.Stop()
	var last string
	var lastLink *control.Link
	for ctx.Err() == nil {
		select {
		case <-ctx.Done():
			return
		case <-s.refreshStatus:
			timer.Reset(workspaceDebounce)
			continue
		case <-timer.C:
		case <-poll.C:
			timer.Stop()
		}
		job, cancel := context.WithTimeout(ctx, 10*time.Second)
		snapshot, err := s.view.Status(job)
		cancel()
		if err != nil || ctx.Err() != nil {
			continue
		}
		ts := snapshot.TS
		snapshot.TS = 0
		encoded, err := json.Marshal(snapshot)
		if err != nil || len(encoded) > protocol.MaxFrame/2 {
			continue
		}
		snapshot.TS = ts
		r.mu.Lock()
		if link := r.link; link != nil && (last != string(encoded) || lastLink != link) && ctx.Err() == nil {
			if link.Send(frame{"type": "workspace_status", "sessionId": id, "snapshot": snapshot}) {
				last, lastLink = string(encoded), link
			}
		}
		r.mu.Unlock()
	}
}
