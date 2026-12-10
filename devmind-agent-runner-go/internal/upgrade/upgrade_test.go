package upgrade

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

func TestStageVerifiesDownloadAndStartsHelperWithoutToken(t *testing.T) {
	archive := runnerArchive(t, "devmind-agent-runner-go"+executableExtension(), []byte("new-runner"), nil)
	hash := fmt.Sprintf("%x", sha256.Sum256(archive))
	var server *httptest.Server
	server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		if request.URL.Path != "/api/agent-nodes/runner-package/download" ||
			request.URL.Query().Get("type") != "GO" || request.URL.Query().Get("os") != runtime.GOOS ||
			request.URL.Query().Get("arch") != runtime.GOARCH || request.URL.Query().Get("token") != "fixture-token" {
			t.Errorf("unexpected download request: %s", request.URL.RequestURI())
			http.Error(w, "bad request", http.StatusBadRequest)
			return
		}
		w.Header().Set("Content-Length", fmt.Sprint(len(archive)))
		_, _ = w.Write(archive)
	}))
	defer server.Close()
	endpoint, err := url.Parse("ws" + strings.TrimPrefix(server.URL, "http") + "/ws/agent?token=fixture-token")
	if err != nil {
		t.Fatal(err)
	}
	target := filepath.Join(t.TempDir(), "runner"+executableExtension())
	if err := os.WriteFile(target, []byte("old-runner"), 0755); err != nil {
		t.Fatal(err)
	}
	client := &Client{Endpoint: endpoint, Token: "fixture-token", Executable: target, Args: []string{"-config", "runner.json"},
		CheckConfiguration: func(_ context.Context, binary string, args []string) error {
			data, err := os.ReadFile(binary)
			if err != nil || string(data) != "new-runner" {
				t.Fatalf("staged binary was not extracted: %q, %v", data, err)
			}
			if strings.Join(args, " ") != "-config runner.json" {
				t.Fatalf("original arguments not preserved: %v", args)
			}
			return nil
		}}
	update, err := client.Stage(context.Background(), Request{Version: "v1.20261210", SHA256: hash,
		SizeBytes: int64(len(archive)), RunnerKind: "go", TargetOS: runtime.GOOS, TargetArch: runtime.GOARCH})
	if err != nil {
		t.Fatal(err)
	}
	if data, _ := os.ReadFile(target); string(data) != "old-runner" {
		t.Fatal("staging modified the running binary")
	}
	var helper *exec.Cmd
	client.StartProcess = func(command *exec.Cmd) error { helper = command; return nil }
	if err := update.Start(); err != nil {
		t.Fatal(err)
	}
	if helper == nil || !strings.Contains(strings.Join(helper.Args, " "), "-apply-upgrade") {
		t.Fatalf("upgrade helper not launched: %v", helper)
	}
	if strings.Contains(strings.Join(helper.Args, " "), "fixture-token") {
		t.Fatal("node token leaked into helper arguments")
	}
	tokenPassed := false
	for _, value := range helper.Env {
		if value == "DEVMIND_RUNNER_TOKEN=fixture-token" {
			tokenPassed = true
		}
	}
	if !tokenPassed {
		t.Fatal("helper did not receive the environment-only runner token")
	}
}

func TestStageRejectsBadHashWithoutTouchingOldBinary(t *testing.T) {
	archive := runnerArchive(t, "devmind-agent-runner-go"+executableExtension(), []byte("new-runner"), nil)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(archive) }))
	defer server.Close()
	endpoint, _ := url.Parse("ws" + strings.TrimPrefix(server.URL, "http") + "/ws/agent")
	target := filepath.Join(t.TempDir(), "runner"+executableExtension())
	if err := os.WriteFile(target, []byte("old-runner"), 0755); err != nil {
		t.Fatal(err)
	}
	client := &Client{Endpoint: endpoint, Token: "token", Executable: target,
		CheckConfiguration: func(context.Context, string, []string) error { t.Fatal("bad package reached config check"); return nil }}
	_, err := client.Stage(context.Background(), Request{Version: "v1", SHA256: strings.Repeat("0", 64),
		SizeBytes: int64(len(archive)), RunnerKind: "go", TargetOS: runtime.GOOS, TargetArch: runtime.GOARCH})
	if err == nil || !strings.Contains(err.Error(), "SHA-256") {
		t.Fatalf("expected SHA-256 failure, got %v", err)
	}
	if data, _ := os.ReadFile(target); string(data) != "old-runner" {
		t.Fatal("failed upgrade modified the running binary")
	}
	matches, _ := filepath.Glob(filepath.Join(filepath.Dir(target), ".upgrade-*"))
	if len(matches) != 0 {
		t.Fatalf("failed staging directory was not removed: %v", matches)
	}
}

func TestStageRejectsWrongTargetBeforeDownload(t *testing.T) {
	client := &Client{Endpoint: &url.URL{Scheme: "ws", Host: "unused"}, Token: "token"}
	targetOS, targetArch := runtime.GOOS, runtime.GOARCH
	if targetOS == "windows" {
		targetOS = "linux"
	} else {
		targetOS = "windows"
	}
	_, err := client.Stage(context.Background(), Request{Version: "v1", SHA256: strings.Repeat("0", 64), SizeBytes: 1,
		RunnerKind: "go", TargetOS: targetOS, TargetArch: targetArch})
	if err == nil || !strings.Contains(err.Error(), "does not match") {
		t.Fatalf("expected target mismatch, got %v", err)
	}
}

func TestArchiveRejectsTraversalAndMissingBinary(t *testing.T) {
	name := "devmind-agent-runner-go" + executableExtension()
	for _, test := range []struct {
		name       string
		binaryName string
		extra      map[string][]byte
	}{
		{"missing", "other" + executableExtension(), nil},
		{"traversal", name, map[string][]byte{"../escape": {1}}},
	} {
		t.Run(test.name, func(t *testing.T) {
			archive := runnerArchive(t, test.binaryName, []byte("runner"), test.extra)
			path := filepath.Join(t.TempDir(), "package")
			if err := os.WriteFile(path, archive, 0600); err != nil {
				t.Fatal(err)
			}
			if err := extractBinary(path, filepath.Join(t.TempDir(), "runner")); err == nil {
				t.Fatal("unsafe or incomplete archive was accepted")
			}
		})
	}
}

func runnerArchive(t *testing.T, binaryName string, binary []byte, extra map[string][]byte) []byte {
	t.Helper()
	var buffer bytes.Buffer
	if runtime.GOOS == "windows" {
		writer := zip.NewWriter(&buffer)
		for name, content := range map[string][]byte{binaryName: binary} {
			entry, err := writer.Create(name)
			if err != nil {
				t.Fatal(err)
			}
			_, _ = entry.Write(content)
		}
		for name, content := range extra {
			entry, err := writer.Create(name)
			if err != nil {
				t.Fatal(err)
			}
			_, _ = entry.Write(content)
		}
		if err := writer.Close(); err != nil {
			t.Fatal(err)
		}
		return buffer.Bytes()
	}
	compressed := gzip.NewWriter(&buffer)
	writer := tar.NewWriter(compressed)
	for name, content := range map[string][]byte{binaryName: binary} {
		if err := writer.WriteHeader(&tar.Header{Name: name, Mode: 0755, Size: int64(len(content))}); err != nil {
			t.Fatal(err)
		}
		if _, err := writer.Write(content); err != nil {
			t.Fatal(err)
		}
	}
	for name, content := range extra {
		if err := writer.WriteHeader(&tar.Header{Name: name, Mode: 0600, Size: int64(len(content))}); err != nil {
			t.Fatal(err)
		}
		if _, err := io.Copy(writer, bytes.NewReader(content)); err != nil {
			t.Fatal(err)
		}
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	if err := compressed.Close(); err != nil {
		t.Fatal(err)
	}
	return buffer.Bytes()
}

func executableExtension() string {
	if runtime.GOOS == "windows" {
		return ".exe"
	}
	return ""
}
