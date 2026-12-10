package runner

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func TestTerminalBindingStorePersistsAndSkipsVanished(t *testing.T) {
	root := t.TempDir()
	kept := filepath.Join(root, "kept")
	if err := os.Mkdir(kept, 0700); err != nil {
		t.Fatal(err)
	}
	store := openTerminalBindingStore(root)
	store.set("term-1", kept)
	store.set("term-2", filepath.Join(root, "gone"))
	store.set("req-9", kept)

	// 磁盘格式与 Java 互通：纯 JSON 对象 {键: 目录}
	raw, err := os.ReadFile(filepath.Join(root, "terminal-bindings.json"))
	if err != nil {
		t.Fatal(err)
	}
	var onDisk map[string]string
	if err := json.Unmarshal(raw, &onDisk); err != nil || len(onDisk) != 3 {
		t.Fatalf("unexpected persisted bindings: %v %v", onDisk, err)
	}

	// term-2 指向从未创建的目录；重新加载必须跳过它。
	reloaded := openTerminalBindingStore(root)
	if _, ok := reloaded.get("term-2"); ok {
		t.Fatal("binding to a vanished directory survived reload")
	}
	if dir, ok := reloaded.get("term-1"); !ok || dir != kept {
		t.Fatalf("live binding lost on reload: %q %t", dir, ok)
	}

	reloaded.remove("term-1")
	if _, ok := reloaded.get("term-1"); ok {
		t.Fatal("remove did not drop the binding")
	}
	again := openTerminalBindingStore(root)
	if _, ok := again.get("term-1"); ok {
		t.Fatal("remove was not persisted")
	}
	if _, ok := again.get("req-9"); !ok {
		t.Fatal("unrelated binding lost after remove")
	}
}

func TestTerminalBindingStoreToleratesUnreadableFile(t *testing.T) {
	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "terminal-bindings.json"), []byte("not json"), 0600); err != nil {
		t.Fatal(err)
	}
	store := openTerminalBindingStore(root)
	if len(store.entries()) != 0 {
		t.Fatal("corrupt binding file should load as empty")
	}
	store.set("term-1", root)
	if _, ok := openTerminalBindingStore(root).get("term-1"); !ok {
		t.Fatal("store did not recover by overwriting the corrupt file")
	}
}
