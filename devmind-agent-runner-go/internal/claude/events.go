package claude

import (
	"encoding/json"
	"strings"
	"unicode/utf8"
)

func Preview(s string) string {
	const limit = 8192
	if len(s) <= limit {
		return s
	}
	end := limit
	for !utf8.RuneStart(s[end]) {
		end--
	}
	return s[:end] + "…"
}

func ParseEvent(line string, emit func(string, string, map[string]any)) {
	var value map[string]json.RawMessage
	if json.Unmarshal([]byte(line), &value) != nil {
		emit("log", line, nil)
		return
	}
	kind, subtype := str(value["type"]), str(value["subtype"])
	switch kind {
	case "system":
		switch subtype {
		case "init":
			id := str(value["session_id"])
			emit("system", "init: "+id, map[string]any{"subtype": subtype, "sessionId": id, "model": Preview(str(value["model"]))})
		case "thinking_tokens":
		default:
			emit("log", line, nil)
		}
	case "assistant", "user":
		parseMessage(kind, value["message"], emit)
	case "tool_use", "tool_result":
		parseTool(kind, value, emit)
	case "permission_request":
		tool := Preview(str(value["tool_name"]))
		raw := value["input"]
		input := str(raw)
		if input == "" {
			input = string(raw)
		}
		emit(kind, tool+" "+input, map[string]any{"requestId": Preview(str(value["request_id"])),
			"action": Preview(str(value["action"])), "toolName": tool, "input": Preview(input),
			"options": Preview(string(value["options"]))})
	case "permission_result":
		permission := Preview(str(value["permission"]))
		emit(kind, permission+" request="+str(value["permission_request_id"]), map[string]any{"permission": permission})
	case "result":
		payload := map[string]any{"isError": string(value["is_error"]) == "true", "subtype": Preview(subtype)}
		if cost := value["total_cost_usd"]; len(cost) > 0 {
			payload["cost"] = Preview(string(cost))
		}
		if duration := value["duration_ms"]; len(duration) > 0 {
			payload["durationMs"] = duration
		}
		if usage := value["usage"]; len(usage) > 0 {
			payload["usage"] = Preview(string(usage))
			var counts map[string]json.RawMessage
			if json.Unmarshal(usage, &counts) == nil {
				for key, field := range usageFields {
					raw := counts[key]
					var count int64
					if len(raw) > 0 && string(raw) != "null" && json.Unmarshal(raw, &count) == nil {
						payload[field] = count
					}
				}
			}
		}
		emit(kind, str(value["result"]), payload)
	case "error":
		emit(kind, str(value["message"]), nil)
	case "stream_event":
		// This runner sends complete assistant messages.
	default:
		emit("log", line, nil)
	}
}

var usageFields = map[string]string{
	"input_tokens": "inputTokens", "output_tokens": "outputTokens",
	"cache_read_input_tokens": "cacheReadTokens", "cache_creation_input_tokens": "cacheCreationTokens",
}

func parseMessage(kind string, raw json.RawMessage, emit func(string, string, map[string]any)) {
	var message map[string]json.RawMessage
	if json.Unmarshal(raw, &message) != nil {
		return
	}
	var blocks []map[string]json.RawMessage
	_ = json.Unmarshal(message["content"], &blocks)
	if kind == "assistant" {
		text := contentText(message["content"], blocks)
		if text != "" {
			emit(kind, text, map[string]any{"model": Preview(str(message["model"]))})
		}
	}
	for _, block := range blocks {
		name := str(block["type"])
		if (kind == "assistant" && name == "tool_use") || (kind == "user" && name == "tool_result") {
			parseTool(name, block, emit)
		}
	}
}

func parseTool(kind string, fields map[string]json.RawMessage, emit func(string, string, map[string]any)) {
	if kind == "tool_use" {
		name := Preview(str(fields["name"]))
		input := fields["input"]
		if len(input) == 0 {
			input = fields["tool_input"]
		}
		emit(kind, name, map[string]any{"name": name, "toolUseId": Preview(str(fields["id"])), "toolInput": Preview(string(input))})
		return
	}
	var blocks []map[string]json.RawMessage
	_ = json.Unmarshal(fields["content"], &blocks)
	emit(kind, contentText(fields["content"], blocks), map[string]any{
		"isError": string(fields["is_error"]) == "true", "toolUseId": Preview(str(fields["tool_use_id"])),
	})
}

func contentText(raw json.RawMessage, blocks []map[string]json.RawMessage) string {
	if blocks == nil {
		return str(raw)
	}
	var text strings.Builder
	for _, block := range blocks {
		if str(block["type"]) == "text" {
			text.WriteString(str(block["text"]))
		}
	}
	return text.String()
}

func str(raw json.RawMessage) string {
	var s string
	_ = json.Unmarshal(raw, &s)
	return s
}
