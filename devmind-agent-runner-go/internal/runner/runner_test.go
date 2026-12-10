package runner

import (
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"devmind-agent-runner-go/internal/workspace"
	"github.com/gorilla/websocket"
)

func TestMain(m *testing.M) {
	if len(os.Args) > 1 && os.Args[1] == "verify-fixture" {
		if len(os.Args) > 2 {
			switch os.Args[2] {
			case "build":
				if err := os.MkdirAll("output", 0700); err != nil {
					os.Exit(2)
				}
				if err := os.WriteFile(filepath.Join("output", "app.txt"), []byte("built"), 0600); err != nil {
					os.Exit(2)
				}
				fmt.Println(os.Getenv("FIXTURE_OUTPUT"))
				os.Exit(0)
			case "touch":
				if len(os.Args) != 4 || os.WriteFile(os.Args[3], []byte(os.Args[2]), 0600) != nil {
					os.Exit(2)
				}
				os.Exit(0)
			case "fail":
				os.Exit(9)
			}
		}
		os.Exit(2)
	}
	if len(os.Args) == 2 && os.Args[1] == "-version" && os.Getenv("FIXTURE_JAVA_VERSION_FILE") != "" {
		version, err := os.ReadFile(os.Getenv("FIXTURE_JAVA_VERSION_FILE"))
		if err != nil || os.Getenv("DEVMIND_RUNNER_TOKEN") != "" {
			os.Exit(2)
		}
		fmt.Fprintf(os.Stderr, "openjdk version %q\n", string(version))
		os.Exit(0)
	}
	if len(os.Args) > 1 && os.Args[1] == "exec-fixture" {
		if len(os.Args) > 2 {
			switch os.Args[2] {
			case "wait":
				time.Sleep(30 * time.Second)
			case "write":
				if err := os.WriteFile("fixture.txt", []byte(os.Args[3]), 0600); err != nil {
					os.Exit(1)
				}
			case "read":
				if data, err := os.ReadFile("fixture.txt"); err == nil {
					fmt.Println(string(data))
				} else {
					os.Exit(1)
				}
			case "lab":
				if len(os.Args) != 7 || os.Args[3] != os.Getenv("DEVMIND_LAB_SCRIPT") ||
					os.Args[4] != "--payload" || os.Args[5] != os.Getenv("DEVMIND_LAB_PAYLOAD") ||
					os.Args[6] != "$DEVMIND_LAB_SCRIPT" {
					os.Exit(2)
				}
				for _, name := range []string{os.Args[3], os.Args[5]} {
					data, err := os.ReadFile(name)
					if err != nil {
						os.Exit(2)
					}
					fmt.Println(string(data))
				}
			case "program":
				_, hasEncodedInput := os.LookupEnv("DEVMIND_PROGRAM_INPUT_B64")
				_, hasRunnerToken := os.LookupEnv("DEVMIND_RUNNER_TOKEN")
				input, err := os.ReadFile(os.Getenv("DEVMIND_INPUT"))
				companion, companionErr := os.ReadFile(filepath.Join("..", "lib", "fixture.txt"))
				if hasEncodedInput || hasRunnerToken || err != nil || companionErr != nil || string(companion) != "companion" {
					os.Exit(2)
				}
				if os.WriteFile(os.Getenv("DEVMIND_RESULT"), input, 0600) != nil {
					os.Exit(2)
				}
				artifactDir := filepath.Join(os.Getenv("DEVMIND_ARTIFACTS"), "nested")
				if os.Mkdir(artifactDir, 0700) != nil {
					os.Exit(2)
				}
				artifact := []byte(strings.Repeat("a", 2<<20))
				for i := range 9 {
					if os.WriteFile(filepath.Join(artifactDir, fmt.Sprintf("%d.txt", i)), artifact, 0600) != nil {
						os.Exit(2)
					}
				}
				os.Exit(7)
			}
			os.Exit(0)
		}
		fmt.Println(os.Getenv("FIXTURE_OUTPUT"))
		fmt.Fprintln(os.Stderr, "fixture stderr")
		os.Exit(7)
	}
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
	const pkg = `{"schemaVersion":2,"claudeMd":"  context  ","settingsLocalJson":"{}",
		"skills":[{"name":"review","files":{"examples/data.bin":"AAE="}}],
		"docs":[{"docId":"guide","title":"Guide","contentMd":"Example"}],
		"inputs":[{"path":"attachments/seed.txt","base64":"c2VlZA=="}]}`
	manifest := frame{"totalBytes": len(pkg), "sha256": fmt.Sprintf("%x", sha256.Sum256([]byte(pkg)))}
	incoming := make(chan *websocket.Conn, 2)
	contextReady := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.URL.Query().Get("token") != "fixture-token" {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		if strings.HasPrefix(req.URL.Path, "/api/agent/context/") {
			if req.URL.Path == "/api/agent/context/chat-1" {
				select {
				case <-contextReady:
				case <-req.Context().Done():
					return
				}
			}
			fmt.Fprint(w, pkg)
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
	workspaces, err := workspace.Open(dir, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer workspaces.Close()
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	r := runner{
		config:     config{endpoint: endpoint, token: "fixture-token", claude: executable, maxConcurrent: 1},
		workspaces: workspaces, sessions: make(map[string]*session),
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { defer close(done); r.run(ctx) }()
	defer func() { cancel(); <-done }()

	conn := nextConnection(t, incoming)
	defer conn.Close()
	hello := nextFrame(t, conn, "hello")
	if hello["protocolVersion"] != float64(2) {
		t.Fatalf("unexpected protocol version: %v", hello)
	}
	if hello["runnerKind"] != "go" || hello["runnerArch"] != runtime.GOARCH {
		t.Fatalf("hello omitted explicit Go runner identity: %v", hello)
	}
	fileRequest := frame{"type": "file", "requestId": "file-write", "root": dir,
		"roots": []string{dir}, "path": "browse.txt", "op": "write", "content": "node content"}
	sendFrame(t, conn, fileRequest)
	if ack := nextFrame(t, conn, "file_ack"); ack["requestId"] != "file-write" || ack["ok"] != true {
		t.Fatalf("file write failed: %v", ack)
	}
	fileRequest["requestId"], fileRequest["op"] = "file-read", "read"
	delete(fileRequest, "content")
	sendFrame(t, conn, fileRequest)
	if ack := nextFrame(t, conn, "file_ack"); ack["requestId"] != "file-read" || ack["ok"] != true ||
		ack["payload"].(map[string]any)["content"] != "node content" {
		t.Fatalf("file read failed: %v", ack)
	}
	sendFrame(t, conn, frame{"type": "launch", "sessionId": "bad", "kind": "chat", "repo": frame{}})
	if nextFrame(t, conn, "launched")["ok"] != false {
		t.Fatal("repository launch should be rejected")
	}
	sendFrame(t, conn, frame{"type": "launch", "sessionId": "chat-1", "kind": "chat", "taskSpec": "first",
		"contextManifest": manifest})
	if nextFrame(t, conn, "launched")["ok"] != true {
		t.Fatal("scenario chat launch rejected")
	}
	sendFrame(t, conn, frame{"type": "upgrade", "version": "v1", "sha256": "unused", "sizeBytes": 1,
		"runnerKind": "go", "targetOs": runtime.GOOS, "targetArch": runtime.GOARCH})
	if ack := nextFrame(t, conn, "upgrade_ack"); ack["ok"] != false || ack["reason"] != "busy" || ack["activeSessions"] != float64(1) {
		t.Fatalf("non-forced upgrade did not report busy active session: %v", ack)
	}
	sendFrame(t, conn, frame{"type": "input", "sessionId": "chat-1", "text": "queued"})
	sendFrame(t, conn, frame{"type": "exec", "execId": "unsupported"})
	if ack := nextFrame(t, conn, "exec_exit"); ack["execId"] != "unsupported" || ack["code"] != float64(-1) {
		t.Fatalf("wrong unsupported exec response: %v", ack)
	}
	close(contextReady)
	if init := nextFrame(t, conn, "event"); init["eventType"] != "system" {
		t.Fatalf("missing CLI init: %v", init)
	}
	for name, want := range map[string]string{
		"CLAUDE.local.md":                         "context\n",
		".claude/settings.local.json":             "{}",
		".claude/skills/review/examples/data.bin": "\x00\x01",
		".devmind/docs/guide.md":                  "# Guide\n\nExample",
		".devmind/input/attachments/seed.txt":     "seed",
	} {
		assertFile(t, dir, "_chat/chat-1/"+name, want)
	}
	if first := nextFrame(t, conn, "event"); first["content"] != "text:first" {
		t.Fatalf("missing initial prompt: %v", first)
	}
	result := nextFrame(t, conn, "event")
	if result["eventType"] != "result" || result["payload"].(map[string]any)["inputTokens"] != float64(5) {
		t.Fatalf("missing result and usage: %v", result)
	}
	if queued := nextFrame(t, conn, "event"); queued["content"] != "text:queued" {
		t.Fatalf("input queued during context preparation was lost or reordered: %v", queued)
	}
	nextFrame(t, conn, "event")

	conn.Close()
	reconnected := nextConnection(t, incoming)
	defer reconnected.Close()
	active := nextFrame(t, reconnected, "hello")["activeSessions"].([]any)
	if len(active) != 1 || active[0] != "chat-1" {
		t.Fatalf("incorrect active session list: %v", active)
	}
	sendFrame(t, reconnected, frame{"type": "input", "sessionId": "chat-1", "text": "next",
		"images": []frame{{"mediaType": "image/png", "data": "AA=="}},
		"files": []frame{
			{"id": "attachment-1", "name": `C:\local\设计稿.txt`, "data": "AAE="},
			{"id": "attachment-2", "name": "broken.txt", "data": "!"},
		}})
	reply := nextFrame(t, reconnected, "event")
	content, _ := reply["content"].(string)
	if !strings.HasPrefix(content, "image:,text:next") ||
		!strings.Contains(content, ".devmind/incoming/attachment-1-设计稿.txt") ||
		!strings.Contains(content, "broken.txt（未能送达") {
		t.Fatalf("wrong image, text or attachment note: %v", reply)
	}
	assertFile(t, dir, "_chat/chat-1/.devmind/incoming/attachment-1-设计稿.txt", "\x00\x01")
	nextFrame(t, reconnected, "event")
	sendFrame(t, reconnected, frame{"type": "authorize", "sessionId": "chat-1", "requestId": "action-1", "accepted": true})
	if permission := nextFrame(t, reconnected, "event"); permission["eventType"] != "permission_result" {
		t.Fatalf("wrong authorization reply: %v", permission)
	}
	sendFrame(t, reconnected, frame{"type": "finish", "sessionId": "chat-1"})
	if exit := nextFrame(t, reconnected, "exit"); exit["code"] != float64(0) {
		t.Fatalf("wrong exit: %v", exit)
	}
	if _, err := os.Stat(filepath.Join(dir, "_chat", "chat-1")); !os.IsNotExist(err) {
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
	manifest["sha256"] = strings.Repeat("0", 64)
	sendFrame(t, reconnected, frame{"type": "launch", "sessionId": "chat-3", "kind": "chat",
		"contextManifest": manifest})
	nextFrame(t, reconnected, "launched")
	if failure := nextFrame(t, reconnected, "event"); failure["eventType"] != "error" ||
		!strings.Contains(failure["content"].(string), "checksum mismatch") {
		t.Fatalf("expected context checksum failure before Claude starts: %v", failure)
	}
	if exit := nextFrame(t, reconnected, "exit"); exit["code"] == float64(0) {
		t.Fatalf("unexpected normal exit after context failure: %v", exit)
	}
	if _, err := os.Stat(filepath.Join(dir, "_chat", "chat-3")); !os.IsNotExist(err) {
		t.Fatalf("failed session workspace still exists or cannot be checked: %v", err)
	}
	origin := t.TempDir()
	gitFixture := func(dir string, args ...string) string {
		t.Helper()
		cmd := exec.Command("git", args...)
		cmd.Dir = dir
		output, err := cmd.CombinedOutput()
		if err != nil {
			t.Fatalf("fixture Git command %v: %v: %s", args, err, output)
		}
		return strings.TrimSpace(string(output))
	}
	for _, args := range [][]string{
		{"init", "--initial-branch=main"},
		{"-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "--allow-empty", "-m", "baseline"},
	} {
		gitFixture(origin, args...)
	}
	manifest["sha256"] = fmt.Sprintf("%x", sha256.Sum256([]byte(pkg)))
	sendFrame(t, reconnected, frame{
		"type": "launch", "sessionId": "project-1", "kind": "session", "taskSpec": "repository session",
		"projectId": "app", "workspaceOwner": "user", "workspaceKey": "req-1", "contextManifest": manifest,
		"repo": frame{"remoteUrl": filepath.ToSlash(origin), "baseBranch": "main", "branch": "feature/req-1"},
	})
	if ack := nextFrame(t, reconnected, "launched"); ack["ok"] != true {
		t.Fatalf("single repository launch rejected: %v", ack)
	}
	if init := nextFrame(t, reconnected, "event"); init["eventType"] != "system" {
		t.Fatalf("missing CLI init for repository session: %v", init)
	}
	if reply := nextFrame(t, reconnected, "event"); !strings.Contains(reply["content"].(string), "【代码目录】worktrees/req-1/") {
		t.Fatalf("missing worktree route in first prompt: %v", reply)
	}
	nextFrame(t, reconnected, "event")
	assertFile(t, dir, "app/user/.claude/settings.local.json", "{}")
	assertFile(t, dir, "app/user/worktrees/req-1/CLAUDE.local.md", "context\n")
	sendFrame(t, reconnected, frame{"type": "finish", "sessionId": "project-1"})
	if exit := nextFrame(t, reconnected, "exit"); exit["code"] != float64(0) {
		t.Fatalf("repository session failed to exit: %v", exit)
	}
	assertFile(t, dir, "app/user/worktrees/req-1/CLAUDE.local.md", "context\n")
	repos := []frame{
		{"name": "frontend", "remoteUrl": filepath.ToSlash(origin), "baseBranch": "main", "branch": "feature/req-2"},
		{"name": "backend", "remoteUrl": filepath.ToSlash(origin), "baseBranch": "main", "branch": "feature/req-2"},
	}
	sendFrame(t, reconnected, frame{
		"type": "launch", "sessionId": "project-2", "kind": "session", "taskSpec": "multi-repo session",
		"projectId": "app", "workspaceOwner": "user", "workspaceKey": "req-2", "contextManifest": manifest,
		"repo": repos[0], "repos": repos,
	})
	if ack := nextFrame(t, reconnected, "launched"); ack["ok"] != true {
		t.Fatalf("multi-repository launch rejected: %v", ack)
	}
	if init := nextFrame(t, reconnected, "event"); init["eventType"] != "system" {
		t.Fatalf("missing CLI init for multi-repository session: %v", init)
	}
	if reply := nextFrame(t, reconnected, "event"); !strings.Contains(reply["content"].(string), "【代码目录】worktrees/req-2/") {
		t.Fatalf("missing aggregate route in first prompt: %v", reply)
	}
	nextFrame(t, reconnected, "event")
	assertFile(t, dir, "app/user/worktrees/req-2/CLAUDE.local.md", "context\n")
	for _, repo := range []string{"frontend", "backend"} {
		if _, err := os.Stat(filepath.Join(dir, "app", "user", "worktrees", "req-2", repo, ".git")); err != nil {
			t.Fatal(err)
		}
	}
	changedPath := filepath.Join(dir, "app", "user", "worktrees", "req-2", "frontend", "new.txt")
	if err := os.WriteFile(changedPath, []byte("new"), 0600); err != nil {
		t.Fatal(err)
	}
	sendFrame(t, reconnected, frame{"type": "input", "sessionId": "project-2", "text": "refresh status"})
	_ = reconnected.SetReadDeadline(time.Now().Add(10 * time.Second))
	for {
		var push frame
		if err := reconnected.ReadJSON(&push); err != nil {
			t.Fatalf("workspace status update did not arrive: %v", err)
		}
		if push["type"] == "workspace_status" && push["sessionId"] == "project-2" {
			snapshot := push["snapshot"].(map[string]any)
			if snapshot["total"].(map[string]any)["files"] == float64(1) {
				if len(snapshot["repos"].([]any)) != 2 {
					t.Fatalf("unexpected multi-repository status: %v", push)
				}
				break
			}
		}
	}
	frontend := filepath.Dir(changedPath)
	gitFixture(frontend, "add", "new.txt")
	gitFixture(frontend, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test",
		"-c", "commit.gpgsign=false", "commit", "-m", "session change")
	if err := os.WriteFile(filepath.Join(origin, "baseline.txt"), []byte("baseline"), 0600); err != nil {
		t.Fatal(err)
	}
	gitFixture(origin, "add", "baseline.txt")
	gitFixture(origin, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test",
		"-c", "commit.gpgsign=false", "commit", "-m", "diverge baseline")
	gitFixture(origin, "config", "receive.denyCurrentBranch", "updateInstead")
	query := frame{"type": "workspace_query", "sessionId": "project-2", "requestId": "query-active",
		"action": "file", "path": "CLAUDE.local.md"}
	sendFrame(t, reconnected, query)
	if ack := nextFrame(t, reconnected, "workspace_query_ack"); ack["ok"] != true || ack["requestId"] != "query-active" ||
		ack["payload"].(map[string]any)["content"] != "context\n" {
		t.Fatalf("unexpected active workspace query: %v", ack)
	}
	release := frame{
		"type": "workspace_release", "sessionId": "project-2", "requestId": "release-active",
		"projectId": "app", "workspaceOwner": "user", "workspaceKey": "req-2", "repos": repos,
	}
	sendFrame(t, reconnected, release)
	if ack := nextFrame(t, reconnected, "workspace_release_ack"); ack["ok"] != false || ack["requestId"] != "release-active" {
		t.Fatalf("active workspace release returned wrong response: %v", ack)
	}
	finalize := frame{
		"type": "workspace_finalize", "sessionId": "project-2", "requestId": "finalize-active",
		"projectId": "app", "workspaceOwner": "user", "workspaceKey": "req-2", "repos": repos,
		"gitAuthorName": "Fixture Operator", "gitAuthorEmail": "operator@example.test",
	}
	sendFrame(t, reconnected, finalize)
	if ack := nextFrame(t, reconnected, "workspace_finalize_ack"); ack["ok"] != false || ack["requestId"] != "finalize-active" {
		t.Fatalf("active workspace finalize returned wrong response: %v", ack)
	}
	sendFrame(t, reconnected, frame{"type": "finish", "sessionId": "project-2"})
	nextFrame(t, reconnected, "exit")
	finalize["requestId"] = "finalize-finished"
	sendFrame(t, reconnected, finalize)
	if ack := nextFrame(t, reconnected, "workspace_finalize_ack"); ack["ok"] != true || ack["requestId"] != "finalize-finished" {
		t.Fatalf("finished workspace finalize returned wrong response: %v", ack)
	}
	if got := gitFixture(origin, "show", "--no-patch", "--format=%an <%ae>", "main"); got != "Fixture Operator <operator@example.test>" {
		t.Fatalf("merge used unexpected author: %q", got)
	}
	if got := gitFixture(origin, "branch", "--list", "feature/req-2"); got != "feature/req-2" {
		t.Fatalf("finalize did not publish remote session branch: %q", got)
	}
	query["requestId"], query["action"], query["path"] = "query-finished", "tree", ""
	sendFrame(t, reconnected, query)
	if ack := nextFrame(t, reconnected, "workspace_query_ack"); ack["ok"] != true || ack["requestId"] != "query-finished" {
		t.Fatalf("finished workspace was not queryable: %v", ack)
	}
	release["requestId"] = "release-finished"
	release["deleteRemoteBranch"] = true
	sendFrame(t, reconnected, release)
	if ack := nextFrame(t, reconnected, "workspace_release_ack"); ack["ok"] != true || ack["requestId"] != "release-finished" {
		t.Fatalf("finished workspace release returned wrong response: %v", ack)
	}
	if got := gitFixture(origin, "branch", "--list", "feature/req-2"); got != "" {
		t.Fatalf("requested remote cleanup left session branch: %q", got)
	}
	for _, repo := range []string{"frontend", "backend"} {
		if _, err := os.Stat(filepath.Join(dir, "app", "user", "worktrees", "req-2", repo)); !os.IsNotExist(err) {
			t.Fatalf("released repository %s is still present: %v", repo, err)
		}
	}
	query["requestId"] = "query-released"
	sendFrame(t, reconnected, query)
	if ack := nextFrame(t, reconnected, "workspace_query_ack"); ack["ok"] != false || ack["requestId"] != "query-released" {
		t.Fatalf("released workspace could still be queried: %v", ack)
	}
}

func assertFile(t *testing.T, root, name, want string) {
	t.Helper()
	got, err := os.ReadFile(filepath.Join(root, filepath.FromSlash(name)))
	if err != nil || string(got) != want {
		t.Fatalf("file %s = %q, %v, want %q", name, got, err, want)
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
	_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
	for {
		var f frame
		err := conn.ReadJSON(&f)
		if err == nil && f["type"] == "workspace_status" && kind != "workspace_status" {
			continue
		}
		if err != nil || f["type"] != kind {
			t.Fatalf("expected %s, got %v (%v)", kind, f, err)
		}
		return f
	}
}

func sendFrame(t *testing.T, conn *websocket.Conn, f frame) {
	t.Helper()
	_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if err := conn.WriteJSON(f); err != nil {
		t.Fatal(err)
	}
}
