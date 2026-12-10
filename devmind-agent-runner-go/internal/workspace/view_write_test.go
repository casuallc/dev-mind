package workspace

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func writeTestView(t *testing.T) *View {
	t.Helper()
	manager, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { manager.Close() })
	root, err := manager.root.OpenRoot(".")
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	// 直接钉住工作区根下的子目录，避开仓库准备的 git 依赖。
	if err := manager.root.Mkdir("term-ws", 0700); err != nil {
		t.Fatal(err)
	}
	view, err := manager.ObservePath(filepath.Join(manager.root.Name(), "term-ws"))
	if err != nil {
		t.Fatal(err)
	}
	return view
}

func TestViewWriteFileCreatesParentsAndReportsSha(t *testing.T) {
	view := writeTestView(t)
	rel, sha, conflict, err := view.WriteFile("docs/nested/说明.txt", []byte("hello"), "")
	if err != nil || conflict {
		t.Fatalf("write failed: rel=%q sha=%q conflict=%t err=%v", rel, sha, conflict, err)
	}
	if rel != "docs/nested/说明.txt" || sha != sha256Hex([]byte("hello")) {
		t.Fatalf("unexpected write result: rel=%q sha=%q", rel, sha)
	}
	data, err := os.ReadFile(filepath.Join(view.base.Name(), filepath.FromSlash(view.relative), "docs", "nested", "说明.txt"))
	if err != nil || string(data) != "hello" {
		t.Fatalf("written content = %q, %v", data, err)
	}
}

func TestViewWriteFileOptimisticLock(t *testing.T) {
	view := writeTestView(t)
	if _, _, _, err := view.WriteFile("a.txt", []byte("one"), ""); err != nil {
		t.Fatal(err)
	}
	// 目标不存在但带了 expectedSha → 冲突且 sha 为空
	if _, sha, conflict, err := view.WriteFile("missing.txt", []byte("x"), "abc"); err != nil || !conflict || sha != "" {
		t.Fatalf("missing file with expectedSha: sha=%q conflict=%t err=%v", sha, conflict, err)
	}
	// sha 不匹配 → 冲突且回当前 sha（大小写不敏感）
	current := sha256Hex([]byte("one"))
	if _, sha, conflict, err := view.WriteFile("a.txt", []byte("two"), strings.ToUpper(current)+"0"); err != nil || !conflict || sha != current {
		t.Fatalf("mismatched sha: sha=%q conflict=%t err=%v", sha, conflict, err)
	}
	// sha 匹配 → 覆写成功
	if _, sha, conflict, err := view.WriteFile("a.txt", []byte("two"), strings.ToUpper(current)); err != nil || conflict || sha != sha256Hex([]byte("two")) {
		t.Fatalf("matched sha: sha=%q conflict=%t err=%v", sha, conflict, err)
	}
}

func TestViewWriteFileRejectsUnsafeTargets(t *testing.T) {
	view := writeTestView(t)
	for _, name := range []string{".git", ".git/config", "sub/.git/hooks/x", "../escape.txt", "a/../../b.txt"} {
		if _, _, _, err := view.WriteFile(name, []byte("x"), ""); err == nil {
			t.Fatalf("accepted unsafe path %q", name)
		}
	}
	if _, _, _, err := view.WriteFile("big.bin", make([]byte, FileWriteCap+1), ""); err == nil {
		t.Fatal("write beyond the 256 KiB cap was accepted")
	}
	// 符号链接目标与符号链接目录都拒绝
	base := filepath.Join(view.base.Name(), filepath.FromSlash(view.relative))
	outside := t.TempDir()
	if err := os.WriteFile(filepath.Join(outside, "plain.txt"), []byte("plain"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(outside, "plain.txt"), filepath.Join(base, "linked.txt")); err == nil {
		if _, _, _, err := view.WriteFile("linked.txt", []byte("x"), ""); err == nil {
			t.Fatal("write followed a symbolic link target")
		}
	}
	if err := os.Symlink(outside, filepath.Join(base, "linked-dir")); err == nil {
		if _, _, _, err := view.WriteFile("linked-dir/new.txt", []byte("x"), ""); err == nil {
			t.Fatal("write followed a symbolic link directory")
		}
	}
}
