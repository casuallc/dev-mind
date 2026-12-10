package runner

import (
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestVerifyPackAndPatchFrames(t *testing.T) {
	origin := t.TempDir()
	for _, args := range [][]string{{"init", "--initial-branch=main"},
		{"-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "--allow-empty", "-m", "baseline"}} {
		command := exec.Command("git", args...)
		command.Dir = origin
		if output, err := command.CombinedOutput(); err != nil {
			t.Fatalf("git %v: %v\n%s", args, err, output)
		}
	}
	var mu sync.Mutex
	var bundle []byte
	incoming := make(chan *websocket.Conn, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.URL.Query().Get("token") != "fixture-token" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		switch req.URL.Path {
		case "/ws/agent":
			conn, err := (&websocket.Upgrader{}).Upgrade(w, req, nil)
			if err == nil {
				incoming <- conn
			}
		case "/api/agent/verify/runs/1/bundle":
			mu.Lock()
			defer mu.Unlock()
			if req.Method == http.MethodPost {
				bundle, _ = io.ReadAll(req.Body)
				return
			}
			_, _ = w.Write(bundle)
		case "/api/agent/verify/runs/2/bundle":
			w.WriteHeader(http.StatusBadGateway)
		default:
			w.WriteHeader(http.StatusNotFound)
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
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		done <- Run(ctx, Options{Endpoint: endpoint, Token: "fixture-token", WorkspaceRoot: t.TempDir(),
			MaxConcurrent: 1, ExecAllowlist: []string{executable}})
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
	run := func(request frame) ([]frame, frame) {
		t.Helper()
		sendFrame(t, conn, request)
		_ = conn.SetReadDeadline(time.Now().Add(30 * time.Second))
		var logs []frame
		for {
			var got frame
			if err := conn.ReadJSON(&got); err != nil {
				t.Fatal(err)
			}
			switch got["type"] {
			case "verify_log":
				logs = append(logs, got)
			case "verify_ack":
				return logs, got
			}
		}
	}
	logs, ack := run(frame{"type": "verify_pack", "requestId": "pack", "runId": 1,
		"projectId": "project", "workspaceKey": "req-1", "remoteUrl": filepath.ToSlash(origin),
		"branch": "main", "outputDir": "output", "env": frame{"FIXTURE_OUTPUT": "fixture-token"},
		"steps": []frame{{"name": "build", "command": executable + " verify-fixture build"}}})
	if ack["ok"] != true || ack["fileCount"] != float64(1) {
		t.Fatalf("verify_pack failed: %v, logs=%v", ack, logs)
	}
	if len(logs) < 2 || logs[len(logs)-1]["requestId"] != "pack" {
		t.Fatalf("verify logs were not correlated before ack: %v", logs)
	}
	for _, log := range logs {
		if strings.Contains(log["chunk"].(string), "fixture-token") {
			t.Fatalf("verify log leaked the node token: %v", log)
		}
	}
	patchDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(patchDir, "local.ini"), []byte("keep"), 0o600); err != nil {
		t.Fatal(err)
	}
	_, ack = run(frame{"type": "verify_patch", "requestId": "patch", "runId": 1,
		"patchDir": patchDir, "manifestKey": "req-1", "preHook": executable + " verify-fixture touch pre.marker",
		"postHook": executable + " verify-fixture touch post.marker"})
	if ack["ok"] != true || ack["filesChanged"] != float64(1) {
		t.Fatalf("verify_patch failed: %v", ack)
	}
	for name, want := range map[string]string{"app.txt": "built", "local.ini": "keep", "pre.marker": "touch", "post.marker": "touch"} {
		content, err := os.ReadFile(filepath.Join(patchDir, name))
		if err != nil || string(content) != want {
			t.Fatalf("patched %s = %q, %v", name, content, err)
		}
	}
	if err := os.Remove(filepath.Join(patchDir, "post.marker")); err != nil {
		t.Fatal(err)
	}
	_, ack = run(frame{"type": "verify_patch", "requestId": "recovery", "runId": 2,
		"patchDir": patchDir, "manifestKey": "req-1", "preHook": executable + " verify-fixture touch pre.marker",
		"postHook": executable + " verify-fixture touch post.marker"})
	if ack["ok"] != false || !strings.Contains(ack["error"].(string), "post_hook 恢复已执行") ||
		strings.Contains(ack["error"].(string), "混合版本") {
		t.Fatalf("download failure did not recover cleanly: %v", ack)
	}
	if content, err := os.ReadFile(filepath.Join(patchDir, "app.txt")); err != nil || string(content) != "built" {
		t.Fatalf("failed download changed the live application: %q, %v", content, err)
	}
	if _, err := os.Stat(filepath.Join(patchDir, "post.marker")); err != nil {
		t.Fatal("recovery post hook did not run")
	}
	if err := os.Remove(filepath.Join(patchDir, "post.marker")); err != nil {
		t.Fatal(err)
	}
	_, ack = run(frame{"type": "verify_patch", "requestId": "pre-failure", "runId": 1,
		"patchDir": patchDir, "manifestKey": "req-1", "preHook": executable + " verify-fixture fail",
		"postHook": executable + " verify-fixture touch post.marker"})
	if ack["ok"] != false || !strings.Contains(ack["error"].(string), "现场未动") {
		t.Fatalf("pre hook failure ack = %v", ack)
	}
	if _, err := os.Stat(filepath.Join(patchDir, "post.marker")); !os.IsNotExist(err) {
		t.Fatal("post hook ran after a pre hook failure")
	}
}
