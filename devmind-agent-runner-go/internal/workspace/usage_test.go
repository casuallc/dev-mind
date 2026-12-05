package workspace

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWorkspaceUsageExcludesExternalAndLinkedDirectories(t *testing.T) {
	root, external := t.TempDir(), t.TempDir()
	m, err := Open(root, map[string]string{"mapped": external})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { m.Close() })
	nested := filepath.Join(root, "nested")
	if err := os.Mkdir(nested, 0700); err != nil {
		t.Fatal(err)
	}
	for path, data := range map[string]string{
		filepath.Join(root, "top"):         "abc",
		filepath.Join(nested, "file"):      "de",
		filepath.Join(external, "outside"): strings.Repeat("x", 1024),
	} {
		if err := os.WriteFile(path, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Symlink(external, filepath.Join(root, "outside")); err != nil {
		t.Logf("directory symlinks unavailable: %v", err)
	}
	if err := os.Symlink(filepath.Join(nested, "file"), filepath.Join(root, "second-link")); err != nil {
		t.Logf("file symlinks unavailable: %v", err)
	}
	if size, err := m.UsageBytes(context.Background()); err != nil || size != 5 {
		t.Fatalf("workspace usage = %d, %v, want 5 bytes", size, err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := m.UsageBytes(ctx); !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled walk returned %v", err)
	}
}
