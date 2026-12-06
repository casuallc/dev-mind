package runner

import (
	"archive/zip"
	"bytes"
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
	javaVersion := filepath.Join(t.TempDir(), "java-version")
	if err := os.WriteFile(javaVersion, []byte("21.0.7"), 0600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("FIXTURE_JAVA_VERSION_FILE", javaVersion)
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
	validBundle := zipFixture(t, map[string]string{
		"bundle.json": `{"entry":"entry script.py"}`, "entry script.py": "script fixture",
		"payload.json": `{"dataset":"fixture"}`, "_common.py": "# companion module",
	})
	badBundle := zipFixture(t, map[string]string{
		"bundle.json": `{"entry":"entry.py"}`, "entry.py": "# entry", "payload.json": "{}",
		"../outside.py": "# unwanted",
	})
	const manifest = `{"contractVersion":"1","name":"fixture","version":"1.0","runtime":"JAVA","runtimeVersion":">=21","entrypoint":"bin/run.sh"}`
	programBundle := zipFixture(t, map[string]string{
		".devmind-program.json": manifest, "bin/run.sh": "# fixture", "lib/fixture.txt": "companion",
	})
	programTraversal := zipFixture(t, map[string]string{
		".devmind-program.json": manifest, "bin/run.sh": "# fixture", "bin/../outside.sh": "# unwanted",
	})
	programRequiresNewerJava := zipFixture(t, map[string]string{
		".devmind-program.json": strings.Replace(manifest, ">=21", ">21.0.7", 1), "bin/run.sh": "# fixture",
	})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if strings.HasPrefix(req.URL.Path, "/api/agent/test-program/") {
			if req.Method != http.MethodGet || req.URL.Query().Get("token") != "fixture-token" {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}
			switch req.URL.Path {
			case "/api/agent/test-program/assets/1/bundle":
				w.Header().Set("X-Content-Sha256", fmt.Sprintf("%x", sha256.Sum256(programBundle)))
				_, _ = w.Write(programBundle)
			case "/api/agent/test-program/assets/2/bundle":
				w.Header().Set("X-Content-Sha256", strings.Repeat("0", 64))
				_, _ = w.Write(programBundle)
			case "/api/agent/test-program/assets/3/bundle":
				w.Header().Set("X-Content-Sha256", fmt.Sprintf("%x", sha256.Sum256(programTraversal)))
				_, _ = w.Write(programTraversal)
			case "/api/agent/test-program/assets/4/bundle":
				_, _ = w.Write(programBundle)
			case "/api/agent/test-program/assets/5/bundle":
				w.Header().Set("X-Content-Sha256", fmt.Sprintf("%x", sha256.Sum256(programRequiresNewerJava)))
				_, _ = w.Write(programRequiresNewerJava)
			default:
				http.NotFound(w, req)
			}
			return
		}
		if strings.HasPrefix(req.URL.Path, "/api/agent/decision-lab/bundles/") {
			if req.Method != http.MethodGet || req.URL.Query().Get("token") != "fixture-token" {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}
			switch req.URL.Path {
			case "/api/agent/decision-lab/bundles/evaluation/1", "/api/agent/decision-lab/bundles/finetune/1":
				_, _ = w.Write(validBundle)
			case "/api/agent/decision-lab/bundles/evaluation/2":
				_, _ = w.Write(badBundle)
			default:
				http.NotFound(w, req)
			}
			return
		}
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
			WorkspaceRoot: root, MaxConcurrent: 1, ExecAllowlist: []string{"git", program},
			ToolchainPaths: map[string]string{"java": executable}})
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
	labCommand := program + ` exec-fixture lab "$DEVMIND_LAB_SCRIPT" --payload "$DEVMIND_LAB_PAYLOAD" '$DEVMIND_LAB_SCRIPT'`
	for _, kind := range []string{"evaluation", "finetune"} {
		logs, exit := run(frame{"execId": kind, "command": labCommand, "bundle": frame{"kind": kind, "id": "1"},
			"env": frame{"DEVMIND_LAB_SCRIPT": "ignored requested path"}})
		if exit["code"] != float64(0) || !strings.Contains(strings.Join(logs["stdout"], "\n"),
			"script fixture\n{\"dataset\":\"fixture\"}") {
			t.Fatalf("bundle %s failed: %v, %v", kind, exit, logs)
		}
	}
	for _, bad := range []string{"2", "3", "../1"} {
		logs, exit := run(frame{"execId": bad, "command": labCommand, "bundle": frame{"kind": "evaluation", "id": bad}})
		if exit["code"] != float64(-1) || len(logs["stdout"]) != 0 {
			t.Fatalf("invalid bundle started a program: %v, %v", exit, logs)
		}
	}
	{
		const input = `{"input":"fixture"}`
		t.Setenv("DEVMIND_PROGRAM_INPUT_B64", "inherited-input")
		t.Setenv("DEVMIND_RUNNER_TOKEN", "inherited-fixture-token")
		command := func(id, encodedInput string) frame {
			return frame{"execId": "program-" + id, "command": program + " exec-fixture program",
				"workingDir": "bin", "bundle": frame{"kind": "test-program", "id": id},
				"env": frame{"DEVMIND_PROGRAM_INPUT_B64": encodedInput, "DEVMIND_RESULT": "ignored"}}
		}
		encoded := base64.StdEncoding.EncodeToString([]byte(input))
		for _, scenario := range []struct{ id, input, errorText string }{
			{"2", encoded, "checksum mismatch"},
			{"3", encoded, "ZIP entry"},
			{"4", encoded, "SHA-256 digest"},
			{"5", encoded, "[toolchain] detected java 21.0.7 does not satisfy"},
			{"1", "!!!", "invalid test program input"},
		} {
			logs, exit := run(command(scenario.id, scenario.input))
			if exit["code"] != float64(-1) || !strings.Contains(fmt.Sprint(exit["error"]), scenario.errorText) || len(logs["stdout"]) != 0 {
				t.Fatalf("bad program bundle reached execution: %v %v", exit, logs)
			}
		}
		logs, exit := run(command("1", encoded))
		lines := logs["stdout"]
		if exit["code"] != float64(7) || len(logs["stderr"]) != 0 || len(lines) != 3+9*17 {
			t.Fatalf("test program exit or evidence count incorrect: exit=%v stdout lines=%d stderr=%v", exit, len(lines), logs["stderr"])
		}
		resultMeta := fmt.Sprintf("DEVMIND_PROGRAM_RESULT %d %x", len(input), sha256.Sum256([]byte(input)))
		if lines[1] != resultMeta || lines[2] != "DEVMIND_PROGRAM_RESULT_CHUNK 0 "+encoded {
			t.Fatalf("incorrect test program result metadata or content")
		}
		artifactHash := sha256.Sum256([]byte(strings.Repeat("a", 2<<20)))
		chunk := base64.StdEncoding.EncodeToString([]byte(strings.Repeat("a", 128<<10)))
		for i := range 9 {
			name := base64.StdEncoding.EncodeToString([]byte(fmt.Sprintf("nested/%d.txt", i)))
			start := 3 + i*17
			if lines[start] != fmt.Sprintf("DEVMIND_PROGRAM_ARTIFACT %s %d %x", name, 2<<20, artifactHash) {
				t.Fatalf("incorrect artifact metadata for %d", i)
			}
			for seq := range 16 {
				if lines[start+seq+1] != fmt.Sprintf("DEVMIND_PROGRAM_ARTIFACT_CHUNK %s %d %s", name, seq, chunk) {
					t.Fatalf("incorrect artifact %d chunk %d", i, seq)
				}
			}
		}
	}
	if entries, err := os.ReadDir(filepath.Join(root, "_exec")); err != nil || len(entries) != 0 {
		t.Fatalf("execution bundle files survived exec_exit: %v, %v", entries, err)
	}
	sendFrame(t, conn, frame{"type": "exec", "execId": "occupied", "command": program + " exec-fixture wait", "timeoutSec": 1})
	sendFrame(t, conn, frame{"type": "exec", "execId": "queued", "command": "git --version"})
	_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
	var exitOrder []string
	for len(exitOrder) != 2 {
		var got frame
		if err := conn.ReadJSON(&got); err != nil {
			t.Fatal(err)
		}
		if got["type"] == "exec_exit" {
			id := got["execId"].(string)
			exitOrder = append(exitOrder, id)
			if id == "queued" && got["code"] != float64(0) {
				t.Fatalf("queued exec failed: %v", got)
			}
		}
	}
	if strings.Join(exitOrder, ",") != "occupied,queued" {
		t.Fatalf("exec capacity did not queue the second job: %v", exitOrder)
	}
}

func zipFixture(t *testing.T, files map[string]string) []byte {
	t.Helper()
	var body bytes.Buffer
	archive := zip.NewWriter(&body)
	for name, content := range files {
		entry, err := archive.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := entry.Write([]byte(content)); err != nil {
			t.Fatal(err)
		}
	}
	if err := archive.Close(); err != nil {
		t.Fatal(err)
	}
	return body.Bytes()
}
