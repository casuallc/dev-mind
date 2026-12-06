package nodeops

import (
	"os"
	"path/filepath"
	"testing"
)

func TestInterruptedPackagePublication(t *testing.T) {
	const name, stage = "pkg-1", "pkg-1.tmp"
	for _, published := range []bool{false, true} {
		t.Run(map[bool]string{false: "restore old directory", true: "finish checksum publication"}[published], func(t *testing.T) {
			root, err := os.OpenRoot(t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			defer root.Close()
			content := filepath.Join(stage, "content")
			for _, dir := range []string{name + ".old", content} {
				if err := root.MkdirAll(dir, 0700); err != nil {
					t.Fatal(err)
				}
			}
			for file, value := range map[string]string{
				filepath.Join(name+".old", "version"): "old", filepath.Join(content, "version"): "new",
				filepath.Join(stage, "sha256"): "new", name + ".sha256": "old",
			} {
				if err := root.WriteFile(file, []byte(value), 0600); err != nil {
					t.Fatal(err)
				}
			}
			want := "old"
			if published {
				if err := root.Rename(content, name); err != nil {
					t.Fatal(err)
				}
				want = "new"
			}
			if err := recoverPackage(root, name, stage); err != nil {
				t.Fatal(err)
			}
			for _, file := range []string{filepath.Join(name, "version"), name + ".sha256"} {
				if got, err := root.ReadFile(file); string(got) != want || err != nil {
					t.Fatalf("%s = %q, %v, want %q", file, got, err, want)
				}
			}
			if _, err := root.Lstat(stage); !os.IsNotExist(err) {
				t.Fatalf("staging directory still present: %v", err)
			}
		})
	}
}

func TestPackageChecksumPublicationFailureRestoresPreviousDirectory(t *testing.T) {
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	const name, stage = "pkg-1", "pkg-1.tmp"
	for _, dir := range []string{name, name + ".sha256", filepath.Join(stage, "content")} {
		if err := root.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
	}
	oldFile := filepath.Join(name, "old")
	if err := root.WriteFile(oldFile, []byte("old installation"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := root.WriteFile(filepath.Join(stage, "sha256"), []byte("new checksum"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := publishPackage(root, name, stage); err == nil {
		t.Fatal("package publication unexpectedly succeeded")
	}
	if got, err := root.ReadFile(oldFile); string(got) != "old installation" || err != nil {
		t.Fatalf("previous installation was not restored: %q, %v", got, err)
	}
	if _, err := root.Lstat(name + ".old"); !os.IsNotExist(err) {
		t.Fatalf("backup still present after rollback: %v", err)
	}
}
