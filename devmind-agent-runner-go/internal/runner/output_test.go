package runner

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"devmind-agent-runner-go/internal/transfer"
	"github.com/gorilla/websocket"
)

func TestWorklogCollectsAndFinalizesOutputs(t *testing.T) {
	incoming := make(chan *websocket.Conn, 1)
	type upload struct{ name, content string }
	received := make(chan upload, 8)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.URL.Query().Get("token") != "fixture-token" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		switch req.URL.Path {
		case "/ws/agent":
			upgrader := websocket.Upgrader{}
			if ws, err := upgrader.Upgrade(w, req, nil); err == nil {
				incoming <- ws
			}
		case "/api/agent/output/worklog-1":
			var body struct{ Files []transfer.TextOutput }
			if req.Method != http.MethodPost || req.Header.Get("Content-Type") != "application/json" ||
				json.NewDecoder(req.Body).Decode(&body) != nil || len(body.Files) != 1 {
				http.Error(w, "invalid text upload", http.StatusBadRequest)
				return
			}
			received <- upload{body.Files[0].Name, body.Files[0].Content}
		case "/api/agent/output/worklog-1/attachment":
			body, err := io.ReadAll(req.Body)
			if req.Method != http.MethodPost || req.Header.Get("Content-Type") != "application/octet-stream" || err != nil {
				http.Error(w, "invalid binary upload", http.StatusBadRequest)
				return
			}
			name := req.URL.Query().Get("name")
			if name == "failed.bin" {
				http.Error(w, "fixture upload failure", http.StatusBadGateway)
				return
			}
			received <- upload{name, string(body)}
		default:
			http.NotFound(w, req)
		}
	}))
	defer server.Close()
	endpoint, err := url.Parse("ws" + strings.TrimPrefix(server.URL, "http") + "/ws/agent?token=fixture-token")
	if err != nil {
		t.Fatal(err)
	}
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	drafts := t.TempDir()
	owner := filepath.Join(drafts, "alice")
	outputDir := filepath.Join(owner, ".devmind", "output")
	if err := os.MkdirAll(outputDir, 0700); err != nil {
		t.Fatal(err)
	}
	write := func(name, content string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(outputDir, name), []byte(content), 0600); err != nil {
			t.Fatal(err)
		}
	}
	write("old.md", "old draft")
	old := time.Now().Add(-time.Hour)
	if err := os.Chtimes(filepath.Join(outputDir, "old.md"), old, old); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(owner, "README.md"), []byte("existing notes"), 0600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	workspaceRoot := t.TempDir()
	go func() {
		done <- Run(ctx, Options{Endpoint: endpoint, Token: "fixture-token", Claude: executable,
			WorkspaceRoot: workspaceRoot, WorklogRoot: drafts, MaxConcurrent: 1})
	}()
	defer func() {
		cancel()
		if err := <-done; err != nil {
			t.Error(err)
		}
	}()
	conn := nextConnection(t, incoming)
	defer conn.Close()
	nextFrame(t, conn, "hello")
	sendFrame(t, conn, frame{"type": "launch", "kind": "worklog", "sessionId": "escape", "worklogOwner": "../alice"})
	if rejected := nextFrame(t, conn, "launched"); rejected["ok"] != false {
		t.Fatalf("escaped worklog owner accepted: %v", rejected)
	}
	sendFrame(t, conn, frame{"type": "launch", "kind": "worklog", "sessionId": "worklog-1",
		"worklogOwner": "alice", "taskSpec": "draft"})
	if ack := nextFrame(t, conn, "launched"); ack["ok"] != true {
		t.Fatalf("worklog launch failed: %v", ack)
	}
	nextFrame(t, conn, "event")
	nextFrame(t, conn, "event")
	nextFrame(t, conn, "event")
	write("日报.md", "draft")
	write("report.bin", "\xff\x00")
	sendFrame(t, conn, frame{"type": "collect_output", "sessionId": "worklog-1"})
	if ack := nextFrame(t, conn, "output_collected"); ack["ok"] != true || ack["sessionId"] != "worklog-1" {
		t.Fatalf("collect failed: %v", ack)
	}
	assertUploads := func(text string) {
		t.Helper()
		actual := make(map[string]string)
		for _, expected := range []string{"日报.md", "report.bin"} {
			select {
			case got := <-received:
				if got.name != expected {
					t.Fatalf("uploads delivered out of order: %q before %q", got.name, expected)
				}
				actual[got.name] = got.content
			default:
				t.Fatal("acknowledged upload before the server received all output files")
			}
		}
		if actual["日报.md"] != text || actual["report.bin"] != "\xff\x00" {
			t.Fatalf("wrong set of outputs: %v", actual)
		}
	}
	assertUploads("draft")
	write("日报.md", "finished")
	write("failed.bin", "\xff")
	sendFrame(t, conn, frame{"type": "finish", "sessionId": "worklog-1"})
	errEvent := nextFrame(t, conn, "event")
	if errEvent["eventType"] != "system" || !strings.Contains(errEvent["content"].(string), "HTTP 502") {
		t.Fatalf("upload failure was not reported: %v", errEvent)
	}
	if exit := nextFrame(t, conn, "exit"); exit["code"] != float64(0) {
		t.Fatalf("output failure changed Claude exit status: %v", exit)
	}
	assertUploads("finished")
	assertFile(t, owner, "README.md", "existing notes")
	assertFile(t, owner, "daily/.gitkeep", "")
	assertFile(t, outputDir, "old.md", "old draft")
	sendFrame(t, conn, frame{"type": "collect_output", "sessionId": "worklog-1"})
	if ack := nextFrame(t, conn, "output_collected"); ack["ok"] != false {
		t.Fatalf("finished session accepted an output collection: %v", ack)
	}
	sendFrame(t, conn, frame{"type": "worklog_push", "requestId": "legacy-worklog"})
	if ack := nextFrame(t, conn, "worklog_push_ack"); ack["ok"] != true || ack["requestId"] != "legacy-worklog" {
		t.Fatalf("legacy worklog acknowledgement failed: %v", ack)
	}
}
