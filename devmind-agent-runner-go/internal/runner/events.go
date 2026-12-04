package runner

import (
	"net/url"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/claude"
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
	line = strings.TrimSpace(r.redact(line))
	if line == "" {
		return
	}
	claude.ParseEvent(line, func(kind, content string, payload frame) {
		r.emit(event(id, kind, content, source, payload))
	})
}

func (r *runner) redact(text string) string {
	if r.token == "" {
		return text
	}
	text = strings.ReplaceAll(text, r.token, "[redacted]")
	if escaped := url.QueryEscape(r.token); escaped != r.token {
		text = strings.ReplaceAll(text, escaped, "[redacted]")
	}
	return text
}
