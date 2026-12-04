package runner

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestMain(m *testing.M) {
	if len(os.Args) > 1 && os.Args[1] == "-p" {
		// The test executable doubles as a deterministic stream-json CLI.
		fmt.Println(`{"type":"system","subtype":"init","session_id":"12345678-0000-0000-0000-000000000000"}`)
		scanner := bufio.NewScanner(os.Stdin)
		for scanner.Scan() {
			var input struct {
				Type    string
				Message struct {
					Content []struct {
						Type, Text string
						Source     struct {
							Type, Data string
							MediaType  string `json:"media_type"`
						}
					}
				}
			}
			if json.Unmarshal(scanner.Bytes(), &input) != nil {
				os.Exit(2)
			}
			if input.Type == "permission_result" {
				fmt.Println(`{"type":"permission_result","permission":"allow"}`)
				continue
			}
			var received []string
			for _, block := range input.Message.Content {
				if block.Type == "image" && (block.Source.Type != "base64" ||
					block.Source.MediaType != "image/png" || block.Source.Data == "") {
					os.Exit(2)
				}
				received = append(received, block.Type+":"+block.Text)
			}
			_ = json.NewEncoder(os.Stdout).Encode(frame{
				"type": "assistant", "message": frame{"content": []frame{{"type": "text", "text": strings.Join(received, ",")}}},
			})
			fmt.Println(`{"type":"result","subtype":"success","usage":{"input_tokens":5,"server_tool_use":{"web_search_requests":0}}}`)
		}
		os.Exit(0)
	}
	os.Exit(m.Run())
}

func TestControlAndClaudeSession(t *testing.T) {
	incoming := make(chan *websocket.Conn, 2)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.URL.Query().Get("token") != "fixture-token" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		upgrader := websocket.Upgrader{}
		if conn, err := upgrader.Upgrade(w, req, nil); err == nil {
			incoming <- conn
		}
	}))
	defer server.Close()
	endpoint, err := url.Parse("ws" + strings.TrimPrefix(server.URL, "http") + "/ws/agent?token=fixture-token")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	root, err := os.OpenRoot(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	r := runner{
		config: config{endpoint: endpoint, token: "fixture-token", claude: executable, maxConcurrent: 1},
		root:   root, sessions: make(map[string]*session),
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { defer close(done); r.run(ctx) }()
	defer func() { cancel(); <-done }()

	conn := nextConnection(t, incoming)
	defer conn.Close()
	hello := nextFrame(t, conn, "hello")
	if hello["protocolVersion"] != float64(1) {
		t.Fatalf("unexpected protocol version: %v", hello)
	}
	sendFrame(t, conn, frame{"type": "launch", "sessionId": "bad", "kind": "chat", "repo": frame{}})
	if nextFrame(t, conn, "launched")["ok"] != false {
		t.Fatal("repository launch should be rejected")
	}
	sendFrame(t, conn, frame{"type": "launch", "sessionId": "chat-1", "kind": "chat", "taskSpec": "first"})
	if nextFrame(t, conn, "launched")["ok"] != true {
		t.Fatal("plain chat launch rejected")
	}
	if init := nextFrame(t, conn, "event"); init["eventType"] != "system" {
		t.Fatalf("missing CLI init: %v", init)
	}
	if first := nextFrame(t, conn, "event"); first["content"] != "text:first" {
		t.Fatalf("missing initial prompt: %v", first)
	}
	result := nextFrame(t, conn, "event")
	if result["eventType"] != "result" || result["payload"].(map[string]any)["inputTokens"] != float64(5) {
		t.Fatalf("missing result and usage: %v", result)
	}

	conn.Close()
	reconnected := nextConnection(t, incoming)
	defer reconnected.Close()
	active := nextFrame(t, reconnected, "hello")["activeSessions"].([]any)
	if len(active) != 1 || active[0] != "chat-1" {
		t.Fatalf("incorrect active session list: %v", active)
	}
	sendFrame(t, reconnected, frame{"type": "input", "sessionId": "chat-1", "text": "next",
		"images": []frame{{"mediaType": "image/png", "data": "AA=="}}})
	if reply := nextFrame(t, reconnected, "event"); reply["content"] != "image:,text:next" {
		t.Fatalf("wrong image and text order: %v", reply)
	}
	nextFrame(t, reconnected, "event")
	sendFrame(t, reconnected, frame{"type": "authorize", "sessionId": "chat-1", "requestId": "action-1", "accepted": true})
	if permission := nextFrame(t, reconnected, "event"); permission["eventType"] != "permission_result" {
		t.Fatalf("wrong authorization reply: %v", permission)
	}
	sendFrame(t, reconnected, frame{"type": "finish", "sessionId": "chat-1"})
	if exit := nextFrame(t, reconnected, "exit"); exit["code"] != float64(0) {
		t.Fatalf("wrong exit: %v", exit)
	}
	if _, err := os.Stat(filepath.Join(dir, "chat-1")); !os.IsNotExist(err) {
		t.Fatalf("session workspace still exists or cannot be checked: %v", err)
	}
	sendFrame(t, reconnected, frame{"type": "launch", "sessionId": "chat-2", "kind": "chat"})
	if nextFrame(t, reconnected, "launched")["ok"] != true {
		t.Fatal("capacity was not released")
	}
	nextFrame(t, reconnected, "event")
	sendFrame(t, reconnected, frame{"type": "kill", "sessionId": "chat-2"})
	if exit := nextFrame(t, reconnected, "exit"); exit["code"] == float64(0) {
		t.Fatalf("unexpected normal exit after cancellation: %v", exit)
	}
}

func nextConnection(t *testing.T, incoming <-chan *websocket.Conn) *websocket.Conn {
	t.Helper()
	select {
	case conn := <-incoming:
		return conn
	case <-time.After(5 * time.Second):
		t.Fatal("runner connection timed out")
		return nil
	}
}

func nextFrame(t *testing.T, conn *websocket.Conn, kind string) frame {
	t.Helper()
	var f frame
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	if err := conn.ReadJSON(&f); err != nil || f["type"] != kind {
		t.Fatalf("expected %s, got %v (%v)", kind, f, err)
	}
	return f
}

func sendFrame(t *testing.T, conn *websocket.Conn, f frame) {
	t.Helper()
	_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if err := conn.WriteJSON(f); err != nil {
		t.Fatal(err)
	}
}
