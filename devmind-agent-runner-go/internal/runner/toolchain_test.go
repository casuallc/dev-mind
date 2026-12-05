package runner

import (
	"context"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestToolchainHeartbeatAndReconnect(t *testing.T) {
	binary, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	scale := t.TempDir()
	workspace := t.TempDir()
	if err := os.WriteFile(filepath.Join(workspace, "workspace-file"), []byte("report usage"), 0600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("DEVMIND_RUNNER_SERVICE_NAME", "")
	versionPath := filepath.Join(scale, "version")
	t.Setenv("PATH", scale)
	t.Setenv("JAVA_HOME", "")
	t.Setenv("FIXTURE_JAVA_VERSION_FILE", versionPath)
	t.Setenv("DEVMIND_RUNNER_TOKEN", "do-not-inherit")
	writeVersion := func(version string) {
		t.Helper()
		if err := os.WriteFile(versionPath, []byte(version), 0600); err != nil {
			t.Fatal(err)
		}
	}
	writeVersion("21.0.7")
	incoming := make(chan *websocket.Conn, 2)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		upgrader := websocket.Upgrader{}
		if conn, err := upgrader.Upgrade(w, req, nil); err == nil {
			incoming <- conn
		}
	}))
	defer server.Close()
	endpoint, err := url.Parse("ws" + strings.TrimPrefix(server.URL, "http") + "/ws/agent")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		done <- Run(ctx, Options{
			Endpoint: endpoint, Claude: binary, WorkspaceRoot: workspace, MaxConcurrent: 1,
			Labels: []string{"test", "build"}, ToolchainPaths: map[string]string{"java": binary},
			ToolchainRefresh: time.Second, ServiceName: "fixture-runner",
		})
	}()
	defer func() {
		cancel()
		if err := <-done; err != nil {
			t.Error(err)
		}
	}()
	first := nextConnection(t, incoming)
	defer first.Close()
	hello := nextFrame(t, first, "hello")
	if !reflect.DeepEqual(hello["labels"], []any{"test", "build"}) {
		t.Fatalf("hello omitted configured labels: %v", hello)
	}
	workDir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	mode, _ := hello["serviceMode"].(string)
	if hello["serviceName"] != "fixture-runner" || mode == "" || hello["workDir"] != workDir {
		t.Fatalf("hello omitted runtime identity: %v", hello)
	}
	if err := first.SetReadDeadline(time.Now().Add(20 * time.Second)); err != nil {
		t.Fatal(err)
	}
	var heartbeat frame
	if err := first.ReadJSON(&heartbeat); err != nil {
		t.Fatal(err)
	}
	want := map[string]any{"java": "21.0.7"}
	if heartbeat["type"] != "heartbeat" || !reflect.DeepEqual(heartbeat["toolchain"], want) &&
		!reflect.DeepEqual(hello["toolchain"], want) {
		t.Fatalf("initial snapshot missing from hello and heartbeat: %v %v", hello, heartbeat)
	}
	if heartbeat["workspaceBytes"] != float64(len("report usage")) {
		t.Fatalf("heartbeat omitted workspace usage: %v", heartbeat)
	}
	writeVersion("21.0.8")
	if err := first.SetReadDeadline(time.Now().Add(20 * time.Second)); err != nil {
		t.Fatal(err)
	}
	heartbeat = nil
	if err := first.ReadJSON(&heartbeat); err != nil {
		t.Fatal(err)
	}
	want["java"] = "21.0.8"
	if heartbeat["type"] != "heartbeat" || !reflect.DeepEqual(heartbeat["toolchain"], want) {
		t.Fatalf("heartbeat did not report refreshed version: %v", heartbeat)
	}
	first.Close()
	reconnected := nextConnection(t, incoming)
	defer reconnected.Close()
	if hello := nextFrame(t, reconnected, "hello"); !reflect.DeepEqual(hello["toolchain"], want) {
		t.Fatalf("reconnect lost latest toolchain snapshot: %v", hello)
	}
}

func TestUnchangedToolchainIsOmittedFromHeartbeat(t *testing.T) {
	r := runner{}
	r.updateToolchain(map[string]string{"java": "21.0.7"})
	if _, ok := r.heartbeat()["toolchain"]; !ok {
		t.Fatal("first toolchain snapshot was omitted")
	}
	r.updateToolchain(map[string]string{"java": "21.0.7"})
	if _, ok := r.heartbeat()["toolchain"]; ok {
		t.Fatal("unchanged toolchain repeated in heartbeat")
	}
}
