package runner

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestExecStreamsExitAndReusesDetachedWorkspace(t *testing.T) {
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	program := filepath.Base(executable)
	t.Setenv("PATH", filepath.Dir(executable)+string(os.PathListSeparator)+os.Getenv("PATH"))
	origin := t.TempDir()
	for _, args := range [][]string{
		{"init", "--initial-branch=main"},
		{"-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "--allow-empty", "-m", "baseline"},
	} {
		cmd := exec.Command("git", args...)
		cmd.Dir = origin
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("creating test repository: %v: %s", err, output)
		}
	}
	incoming := make(chan *websocket.Conn, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		upgrader := websocket.Upgrader{}
		if ws, err := upgrader.Upgrade(w, req, nil); err == nil {
			incoming <- ws
		}
	}))
	defer server.Close()
	endpoint, err := url.Parse("ws" + strings.TrimPrefix(server.URL, "http") + "/ws/agent?token=fixture-token")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	root := t.TempDir()
	go func() {
		done <- Run(ctx, Options{Endpoint: endpoint, Token: "fixture-token", Claude: executable,
			WorkspaceRoot: root, MaxConcurrent: 1, ExecAllowlist: []string{"git", program}})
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

	run := func(f frame) (map[string][]string, frame) {
		t.Helper()
		f["type"] = "exec"
		sendFrame(t, conn, f)
		_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		logs := make(map[string][]string)
		for {
			var got frame
			if err := conn.ReadJSON(&got); err != nil {
				t.Fatal(err)
			}
			if got["execId"] != f["execId"] {
				t.Fatalf("mismatched exec ID: %v", got)
			}
			switch got["type"] {
			case "exec_exit":
				return logs, got
			case "exec_log":
				source := got["stream"].(string)
				logs[source] = append(logs[source], got["chunk"].(string))
			default:
				t.Fatalf("unexpected exec frame: %v", got)
			}
		}
	}
	logs, exit := run(frame{"execId": "fixture", "command": program + " exec-fixture",
		"env": frame{"FIXTURE_OUTPUT": "stdout fixture-token"}})
	if exit["code"] != float64(7) || strings.Join(logs["stdout"], "\n") != "stdout [redacted]" ||
		strings.Join(logs["stderr"], "\n") != "fixture stderr" {
		t.Fatalf("incorrect exit and logs: %v %v", exit, logs)
	}
	if _, exit := run(frame{"execId": "timeout", "command": program + " exec-fixture wait", "timeoutSec": 1}); exit["timedOut"] != true {
		t.Fatalf("timeout not reported: %v", exit)
	}
	if _, exit := run(frame{"execId": "reject", "command": "git --version; unexpected"}); exit["code"] != float64(-1) {
		t.Fatalf("shell operators accepted: %v", exit)
	}
	if _, exit := run(frame{"execId": "escape", "command": "git --version", "workingDir": "../other"}); exit["code"] != float64(-1) {
		t.Fatalf("escaped working directory accepted: %v", exit)
	}
	build := frame{"execId": "build-1", "projectId": "repo", "workspaceId": "chain-1",
		"repo":    frame{"remoteUrl": filepath.ToSlash(origin), "branch": "main"},
		"command": program + " exec-fixture write \"retained space\""}
	if _, exit := run(build); exit["code"] != float64(0) {
		t.Fatalf("could not start build workspace: %v", exit)
	}
	build["execId"], build["command"] = "build-2", program+" exec-fixture read"
	logs, exit = run(build)
	if exit["code"] != float64(0) || strings.Join(logs["stdout"], "\n") != "retained space" {
		t.Fatalf("build workspace was not reused: %v %v", exit, logs)
	}
	if _, err := os.Stat(filepath.Join(root, "repo", "builds", "chain-1", ".git")); err != nil {
		t.Fatal(err)
	}
}
