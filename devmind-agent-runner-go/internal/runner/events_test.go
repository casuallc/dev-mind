package runner

import (
	"strings"
	"testing"
)

// result 事件是最终产出通道（知识分析结构化结果依赖完整 JSON），协议约定全量不截断。
func TestEventResultContentNotPreviewed(t *testing.T) {
	long := strings.Repeat("x", 9000)
	f := event("s1", "result", long, "stdout", nil)
	if f["content"] != long {
		t.Fatalf("result content 被截断: len=%d", len(f["content"].(string)))
	}
}

// assistant 等其余事件仍按协议截断预览。
func TestEventAssistantContentPreviewed(t *testing.T) {
	long := strings.Repeat("y", 9000)
	f := event("s1", "assistant", long, "stdout", nil)
	content := f["content"].(string)
	if len(content) >= len(long) || !strings.HasSuffix(content, "…") {
		t.Fatalf("assistant content 未截断: len=%d", len(content))
	}
}
