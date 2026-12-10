package runner

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"testing"

	"github.com/gorilla/websocket"

	"devmind-agent-runner-go/internal/workspace"
)

// TestTerminalWorkspacePrepareAndFileWrite 覆盖 v26 两帧端到端（CAP-115）：
// prepare 物化+绑定、直写+乐观锁、绑定回退定位、释放解绑。
func TestTerminalWorkspacePrepareAndFileWrite(t *testing.T) {
	incoming := make(chan *websocket.Conn, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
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
	r := runner{
		config:     config{endpoint: endpoint, token: "fixture-token", maxConcurrent: 2},
		workspaces: workspaces, sessions: make(map[string]*session),
		bindings:   openTerminalBindingStore(dir),
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { defer close(done); r.run(ctx) }()
	defer func() { cancel(); <-done }()

	origin := t.TempDir()
	gitFixture := func(args ...string) {
		t.Helper()
		cmd := exec.Command("git", args...)
		cmd.Dir = origin
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("fixture Git command %v: %v: %s", args, err, output)
		}
	}
	gitFixture("init", "--initial-branch=main")
	gitFixture("-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "--allow-empty", "-m", "baseline")

	conn := nextConnection(t, incoming)
	defer conn.Close()
	nextFrame(t, conn, "hello")

	repo := frame{"remoteUrl": filepath.ToSlash(origin), "baseBranch": "main", "branch": "terminal/tw-1"}
	prepare := frame{"type": "terminal_ws_prepare", "requestId": "twp-1", "sessionId": "term-ws-1",
		"workspaceKey": "term-ws-1", "projectId": "app", "workspaceOwner": "user", "repos": []frame{repo}}
	sendFrame(t, conn, prepare)
	ack := nextFrame(t, conn, "terminal_ws_prepare_ack")
	if ack["ok"] != true || ack["branch"] != "terminal/tw-1" || ack["path"] == "" {
		t.Fatalf("terminal workspace prepare failed: %v", ack)
	}
	repos := ack["repos"].([]any)
	if len(repos) != 1 || repos[0].(map[string]any)["path"] == "" {
		t.Fatalf("prepare ack is missing repository paths: %v", ack)
	}
	aggRoot := filepath.Join(dir, "app", "user", "worktrees", "term-ws-1")
	if info, err := os.Stat(aggRoot); err != nil || !info.IsDir() {
		t.Fatalf("terminal worktree was not materialized: %v", err)
	}
	raw, err := os.ReadFile(filepath.Join(dir, "terminal-bindings.json"))
	if err != nil || !strings.Contains(string(raw), "term-ws-1") {
		t.Fatalf("binding was not persisted: %v %q", err, raw)
	}

	write := func(requestID, key, path, content, expectedSha string) frame {
		t.Helper()
		sendFrame(t, conn, frame{"type": "workspace_file_write", "requestId": requestID,
			"sessionId": key, "workspaceKey": key, "path": path,
			"contentBase64": base64.StdEncoding.EncodeToString([]byte(content)), "expectedSha": expectedSha})
		return nextFrame(t, conn, "workspace_file_write_ack")
	}
	first := write("wfw-1", "term-ws-1", "notes/说明.txt", "hello", "")
	if first["ok"] != true || first["path"] != "notes/说明.txt" || first["sha"] == "" {
		t.Fatalf("workspace file write failed: %v", first)
	}
	assertFile(t, dir, "app/user/worktrees/term-ws-1/notes/说明.txt", "hello")

	if ack := write("wfw-2", "term-ws-1", "notes/说明.txt", "changed", "deadbeef"); ack["ok"] != false ||
		ack["conflict"] != true || ack["sha"] != fmt.Sprintf("%x", sha256.Sum256([]byte("hello"))) {
		t.Fatalf("stale expectedSha did not conflict: %v", ack)
	}
	if ack := write("wfw-3", "term-ws-1", "notes/说明.txt", "changed", first["sha"].(string)); ack["ok"] != true {
		t.Fatalf("matching expectedSha was rejected: %v", ack)
	}
	if ack := write("wfw-4", "term-ws-1", ".git/config", "x", ""); ack["ok"] != false {
		t.Fatalf(".git write was accepted: %v", ack)
	}
	if ack := write("wfw-5", "term-unknown", "a.txt", "x", ""); ack["ok"] != false {
		t.Fatalf("unknown workspace write was accepted: %v", ack)
	}
	sendFrame(t, conn, frame{"type": "workspace_file_write", "requestId": "wfw-6",
		"sessionId": "term-ws-1", "workspaceKey": "term-ws-1", "path": "a.txt", "contentBase64": ""})
	if ack := nextFrame(t, conn, "workspace_file_write_ack"); ack["ok"] != false {
		t.Fatalf("empty content was accepted: %v", ack)
	}

	// 视图缓存失效（模拟重启/淘汰）后靠绑定回退定位。
	r.mu.Lock()
	delete(r.recentViews, "term-ws-1")
	r.mu.Unlock()
	if ack := write("wfw-7", "term-ws-1", "fallback.txt", "via binding", ""); ack["ok"] != true {
		t.Fatalf("binding fallback write failed: %v", ack)
	}
	assertFile(t, dir, "app/user/worktrees/term-ws-1/fallback.txt", "via binding")

	// 释放成功即解绑：后续直写与查询一律失败。
	sendFrame(t, conn, frame{"type": "workspace_release", "sessionId": "term-ws-1", "requestId": "rel-1",
		"projectId": "app", "workspaceOwner": "user", "workspaceKey": "term-ws-1", "repos": []frame{repo}})
	if ack := nextFrame(t, conn, "workspace_release_ack"); ack["ok"] != true {
		t.Fatalf("terminal workspace release failed: %v", ack)
	}
	if _, ok := r.bindings.get("term-ws-1"); ok {
		t.Fatal("release did not remove the terminal binding")
	}
	if ack := write("wfw-8", "term-ws-1", "late.txt", "x", ""); ack["ok"] != false {
		t.Fatalf("write after release was accepted: %v", ack)
	}
}

// TestTerminalPolicyTiers 验证绑定工作区写档/未绑定读档的策略分派。
func TestTerminalPolicyTiers(t *testing.T) {
	r := runner{bindings: openTerminalBindingStore(t.TempDir())}
	unbound := r.terminalPolicy("chat-1")
	if unbound.Redirect || unbound.Allow != nil {
		t.Fatalf("unbound default policy = %+v", unbound)
	}
	r.bindings.set("term-1", t.TempDir())
	bound := r.terminalPolicy("term-1")
	if !bound.Redirect || !slices.Contains(bound.Allow, "git:*") || !slices.Contains(bound.Allow, "mvn") {
		t.Fatalf("bound workspace did not get the write profile: %+v", bound)
	}

	custom := runner{bindings: openTerminalBindingStore(t.TempDir()), terminalWriteAllowlist: []string{}}
	custom.bindings.set("term-1", t.TempDir())
	if policy := custom.terminalPolicy("term-1"); policy.Allow == nil || len(policy.Allow) != 0 {
		t.Fatalf("explicit empty write allowlist was ignored: %+v", policy)
	}

	redirect := runner{terminalAllowRedirect: true}
	if policy := redirect.terminalPolicy("chat-1"); !policy.Redirect {
		t.Fatal("terminalAllowRedirect did not reach the unbound policy")
	}
}

// TestTerminalBindingRestoreOnRun 验证 Run 启动时恢复绑定视图、丢弃失效绑定。
func TestTerminalBindingRestoreOnRun(t *testing.T) {
	incoming := make(chan *websocket.Conn, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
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
	live := filepath.Join(dir, "app", "user", "worktrees", "term-live")
	if err := os.MkdirAll(live, 0700); err != nil {
		t.Fatal(err)
	}
	seed := openTerminalBindingStore(dir)
	seed.set("term-live", live)
	seed.set("term-gone", filepath.Join(dir, "gone"))

	workspaces, err := workspace.Open(dir, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer workspaces.Close()
	r := runner{
		config:     config{endpoint: endpoint, token: "fixture-token", maxConcurrent: 1},
		workspaces: workspaces, sessions: make(map[string]*session),
		bindings:   openTerminalBindingStore(dir),
	}
	for key, bound := range r.bindings.entries() {
		if view, err := workspaces.ObservePath(bound); err == nil {
			r.rememberView(key, view)
		} else {
			r.bindings.remove(key)
		}
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { defer close(done); r.run(ctx) }()
	defer func() { cancel(); <-done }()

	if _, ok := r.bindings.get("term-gone"); ok {
		t.Fatal("binding to a vanished directory survived startup")
	}
	conn := nextConnection(t, incoming)
	defer conn.Close()
	nextFrame(t, conn, "hello")
	sendFrame(t, conn, frame{"type": "workspace_query", "sessionId": "term-live", "requestId": "q-1",
		"action": "tree", "path": ""})
	if ack := nextFrame(t, conn, "workspace_query_ack"); ack["ok"] != true {
		t.Fatalf("restored binding was not queryable: %v", ack)
	}
}
