package nodeops

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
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
		return FileOperation(ctx, FileRequest{Op: op, Root: root + "/", Path: path, Roots: []string{root}, Content: text})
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
	if _, err := FileOperation(ctx, FileRequest{Op: "list", Root: outside, Roots: []string{root}}); err == nil {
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
}
