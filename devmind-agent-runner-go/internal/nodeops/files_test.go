package nodeops

import (
	"context"
	"crypto/sha256"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"devmind-agent-runner-go/internal/transfer"
)

func TestFileOperationsRespectNodeRoot(t *testing.T) {
	root, outside := t.TempDir(), t.TempDir()
	for _, dir := range []string{".git", "Dir"} {
		if err := os.Mkdir(filepath.Join(root, dir), 0700); err != nil {
			t.Fatal(err)
		}
	}
	for name, value := range map[string]string{"note.txt": "old", "binary": "b\x00"} {
		if err := os.WriteFile(filepath.Join(root, name), []byte(value), 0600); err != nil {
			t.Fatal(err)
		}
	}
	ctx := context.Background()
	run := func(op, path string, text *string) (map[string]any, error) {
		return FileOperation(ctx, FileRequest{Op: op, Root: root + "/", Path: path, Roots: []string{root}, Content: text}, nil)
	}
	listing, err := run("list", "", nil)
	if err != nil {
		t.Fatal(err)
	}
	entries := listing["entries"].([]fileEntry)
	if len(entries) != 3 || !entries[0].Dir || entries[0].Name != "Dir" || entries[1].Name != "binary" ||
		entries[2].Name != "note.txt" || *entries[2].Size != 3 || entries[2].Mtime == "" || listing["truncated"] != false {
		t.Fatalf("unexpected list: %+v", listing)
	}
	if _, err := FileOperation(ctx, FileRequest{Op: "list", Root: outside, Roots: []string{root}}, nil); err == nil {
		t.Fatal("accepted an unapproved root")
	}
	for _, name := range []string{"binary", "../note.txt", ".git/config", "note.txt:stream", "/note.txt", "Dir"} {
		if _, err := run("read", name, nil); err == nil {
			t.Errorf("accepted invalid text preview %q", name)
		}
	}
	if err := os.Symlink(outside, filepath.Join(root, "linked")); err == nil {
		if _, err := run("list", "linked", nil); err == nil {
			t.Fatal("followed a directory link outside the root")
		}
	}
	value := "中文\n"
	if written, err := run("write", "note.txt", &value); err != nil || written["size"] != len(value) {
		t.Fatalf("write result %v, %v", written, err)
	}
	big := strings.Repeat("x", fileTextLimit+1)
	if _, err := run("write", "note.txt", &big); err == nil {
		t.Fatal("accepted oversized overwrite")
	}
	if read, err := run("read", "note.txt", nil); err != nil || read["content"] != value {
		t.Fatalf("original content changed: %v, %v", read, err)
	}
	rename := FileRequest{Op: "rename", Root: root, Roots: []string{root}, Path: "Dir", NewName: "renamed"}
	if result, err := FileOperation(ctx, rename, nil); err != nil || result["name"] != "renamed" {
		t.Fatalf("could not rename a node directory: %v, %v", result, err)
	}
	if info, err := os.Stat(filepath.Join(root, "renamed")); err != nil || !info.IsDir() {
		t.Fatalf("renamed node directory unavailable: %v, %v", info, err)
	}
}

func TestNodeFileUploadPreservesTargetOnInvalidDigest(t *testing.T) {
	const id = "9baa7855-c969-4419-957f-6eabbdd3056b"
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/agent/files-transfer/"+id || r.URL.Query().Get("token") != "fixture-token" {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte("new"))
	}))
	defer server.Close()
	endpoint, err := url.Parse(server.URL)
	if err != nil {
		t.Fatal(err)
	}
	client := transfer.New(endpoint, "fixture-token", nil)
	defer client.CloseIdleConnections()
	root := t.TempDir()
	destination := filepath.Join(root, "target.txt")
	if err := os.WriteFile(destination, []byte("old"), 0600); err != nil {
		t.Fatal(err)
	}
	size := int64(3)
	request := FileRequest{Op: "upload", Root: root, Roots: []string{root}, Path: "target.txt",
		TransferID: id, Size: &size, SHA256: fmt.Sprintf("%x", sha256.Sum256([]byte("bad")))}
	if _, err := FileOperation(context.Background(), request, client); err == nil {
		t.Fatal("accepted a bad upload checksum")
	}
	if data, err := os.ReadFile(destination); err != nil || string(data) != "old" {
		t.Fatalf("bad upload changed the existing target: %q, %v", data, err)
	}
	if entries, err := os.ReadDir(root); err != nil || len(entries) != 1 {
		t.Fatalf("temporary upload file remained: %v, %v", entries, err)
	}
}
