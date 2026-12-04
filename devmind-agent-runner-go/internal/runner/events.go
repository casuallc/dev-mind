package runner

import (
	"strings"
	"time"

	"devmind-agent-runner-go/internal/claude"
	"devmind-agent-runner-go/internal/protocol"
)

func event(id, kind, content, source string, payload frame) frame {
	if payload == nil {
		payload = frame{}
	}
	return frame{
		"type": "event", "sessionId": id, "eventType": kind, "content": claude.Preview(content),
		"source": source, "timestamp": time.Now().UnixMilli(), "payload": payload,
	}
}

func (r *runner) cliLine(id, source, line string) {
	line = strings.TrimSpace(protocol.RedactToken(line, r.token))
	if line == "" {
		return
	}
	claude.ParseEvent(line, func(kind, content string, payload frame) {
		r.emit(event(id, kind, content, source, payload))
		r.noteWorkspaceEvent(id, kind, content, payload)
	})
}
