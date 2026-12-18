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
	// result 是最终产出通道（一次性执行/知识分析的结构化结果全量依赖它），协议不截断；
	// 其余事件（assistant 等）按协议截断预览，服务端 WS 缓冲 512KB 足够容纳全量 result。
	if kind != "result" {
		content = claude.Preview(content)
	}
	return frame{
		"type": "event", "sessionId": id, "eventType": kind, "content": content,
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
