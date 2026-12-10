package verify

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

func writeTree(t *testing.T, root *os.Root, files map[string]string) {
	t.Helper()
	for name, content := range files {
		if dir := filepath.Dir(name); dir != "." {
			if err := os.MkdirAll(filepath.Join(root.Name(), dir), 0o700); err != nil {
				t.Fatal(err)
			}
		}
		if err := root.WriteFile(name, []byte(content), 0o600); err != nil {
			t.Fatal(err)
		}
	}
}

func openRoot(t *testing.T) *os.Root {
	t.Helper()
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { root.Close() })
	return root
}

func packFixture(t *testing.T, output *os.Root, limit int64) ([]byte, Manifest) {
	t.Helper()
	var bundle bytes.Buffer
	manifest, err := Pack(output, &bundle, limit)
	if err != nil {
		t.Fatal(err)
	}
	return bundle.Bytes(), manifest
}

func unpackFixture(t *testing.T, raw []byte, staging *os.Root, limit int64) (Manifest, error) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "bundle.zip")
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	file, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	return Unpack(file, staging, limit)
}

func TestPackUnpackRoundTripAndManifestOrder(t *testing.T) {
	output := openRoot(t)
	writeTree(t, output, map[string]string{"z.txt": "last", "nested/a.txt": "first", `中文.txt`: "quoted"})
	raw, manifest := packFixture(t, output, DefaultMaxBytes)
	if got := []string{manifest.Files[0].Path, manifest.Files[1].Path, manifest.Files[2].Path}; !reflect.DeepEqual(got, []string{"nested/a.txt", "z.txt", `中文.txt`}) {
		t.Fatalf("manifest is not sorted: %v", got)
	}
	archive, err := zip.NewReader(bytes.NewReader(raw), int64(len(raw)))
	if err != nil || archive.File[0].Name != ManifestName {
		t.Fatalf("manifest is not the first ZIP entry: %v", err)
	}
	staging := openRoot(t)
	unpacked, err := unpackFixture(t, raw, staging, DefaultMaxBytes)
	if err != nil || !reflect.DeepEqual(manifest, unpacked) {
		t.Fatalf("round trip mismatch: %+v %+v %v", manifest, unpacked, err)
	}
	for name, want := range map[string]string{"z.txt": "last", "nested/a.txt": "first", `中文.txt`: "quoted"} {
		content, err := staging.ReadFile(name)
		if err != nil || string(content) != want {
			t.Fatalf("staged %s = %q, %v", name, content, err)
		}
	}
}

func makeZIP(t *testing.T, entries []struct {
	name, content string
}) []byte {
	t.Helper()
	var raw bytes.Buffer
	archive := zip.NewWriter(&raw)
	for _, entry := range entries {
		writer, err := archive.Create(entry.name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := writer.Write([]byte(entry.content)); err != nil {
			t.Fatal(err)
		}
	}
	if err := archive.Close(); err != nil {
		t.Fatal(err)
	}
	return raw.Bytes()
}

func TestUnpackRejectsMissingManifestTraversalDuplicatesAndTampering(t *testing.T) {
	validManifest := `{"files":[{"path":"a.txt","sha256":"ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb","size":1}]}`
	for _, test := range []struct {
		name string
		raw  []byte
	}{
		{"missing manifest", makeZIP(t, []struct{ name, content string }{{"a.txt", "a"}})},
		{"manifest is not first", makeZIP(t, []struct{ name, content string }{{"a.txt", "a"}, {ManifestName, validManifest}})},
		{"manifest traversal", makeZIP(t, []struct{ name, content string }{{ManifestName, `{"files":[{"path":"../escape","sha256":"ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb","size":1}]}`}, {"../escape", "a"}})},
		{"entry traversal", makeZIP(t, []struct{ name, content string }{{ManifestName, validManifest}, {"../escape", "a"}})},
		{"duplicate entry", makeZIP(t, []struct{ name, content string }{{ManifestName, validManifest}, {"a.txt", "a"}, {"a.txt", "a"}})},
		{"tampered", makeZIP(t, []struct{ name, content string }{{ManifestName, validManifest}, {"a.txt", "b"}})},
		{"wrong size", makeZIP(t, []struct{ name, content string }{{ManifestName, `{"files":[{"path":"a.txt","sha256":"ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb","size":2}]}`}, {"a.txt", "a"}})},
		{"declared file missing", makeZIP(t, []struct{ name, content string }{{ManifestName, validManifest}})},
		{"unlisted", makeZIP(t, []struct{ name, content string }{{ManifestName, validManifest}, {"a.txt", "a"}, {"extra.txt", "x"}})},
	} {
		t.Run(test.name, func(t *testing.T) {
			if _, err := unpackFixture(t, test.raw, openRoot(t), DefaultMaxBytes); err == nil {
				t.Fatal("accepted an invalid bundle")
			}
		})
	}
	var duplicated Manifest
	if err := json.Unmarshal([]byte(`{"files":[{"path":"a","sha256":"ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb","size":1},{"path":"a","sha256":"ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb","size":1}]}`), &duplicated); err != nil {
		t.Fatal(err)
	}
	if _, err := duplicated.byPath(); err == nil {
		t.Fatal("accepted duplicate manifest paths")
	}
}

func TestApplyDiffAndRepeatedSyncPreserveUnmanagedFiles(t *testing.T) {
	oldTree := openRoot(t)
	writeTree(t, oldTree, map[string]string{"same.txt": "same", "change.txt": "old", "delete.txt": "delete"})
	_, oldManifest := packFixture(t, oldTree, DefaultMaxBytes)
	newTree := openRoot(t)
	writeTree(t, newTree, map[string]string{"same.txt": "same", "change.txt": "new", "nested/add.txt": "add"})
	raw, newManifest := packFixture(t, newTree, DefaultMaxBytes)
	staging := openRoot(t)
	if _, err := unpackFixture(t, raw, staging, DefaultMaxBytes); err != nil {
		t.Fatal(err)
	}
	target := openRoot(t)
	writeTree(t, target, map[string]string{"same.txt": "same", "change.txt": "old", "delete.txt": "delete", "config/local.ini": "keep"})
	changed, err := Apply(target, staging, oldManifest, newManifest)
	if err != nil || changed != 3 {
		t.Fatalf("changed = %d, %v", changed, err)
	}
	for name, want := range map[string]string{"same.txt": "same", "change.txt": "new", "nested/add.txt": "add", "config/local.ini": "keep"} {
		content, err := target.ReadFile(name)
		if err != nil || string(content) != want {
			t.Fatalf("patched %s = %q, %v", name, content, err)
		}
	}
	if _, err := target.Lstat("delete.txt"); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("stale manifest file survived")
	}
	changed, err = Apply(target, staging, oldManifest, newManifest)
	if err != nil || changed != 0 {
		t.Fatalf("idempotent sync changed = %d, %v", changed, err)
	}
	changed, err = Apply(target, staging, newManifest, newManifest)
	if err != nil || changed != 0 {
		t.Fatalf("same manifest sync changed = %d, %v", changed, err)
	}
}

func TestCorruptLocalManifestMeansFullSyncAndStateIsAtomic(t *testing.T) {
	state := openRoot(t)
	if err := state.WriteFile("req.json", []byte("not json"), 0o600); err != nil {
		t.Fatal(err)
	}
	if manifest := ReadLocalManifest(state, "req"); len(manifest.Files) != 0 {
		t.Fatalf("corrupt local state was trusted: %+v", manifest)
	}
	manifest := Manifest{Files: []Entry{{Path: "a.txt", SHA256: strings.Repeat("0", 64), Size: 1}}}
	if err := WriteManifest(state, "req", manifest); err != nil {
		t.Fatal(err)
	}
	if _, err := state.Lstat("req.json.tmp"); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("temporary manifest state survived rename")
	}
}

func TestBundleSizeLimit(t *testing.T) {
	output := openRoot(t)
	writeTree(t, output, map[string]string{"large.bin": strings.Repeat("x", 4096)})
	raw, _ := packFixture(t, output, DefaultMaxBytes)
	var destination bytes.Buffer
	if _, err := Pack(output, &destination, 128); !errors.Is(err, ErrBundleTooLarge) {
		t.Fatalf("oversized bundle error = %v", err)
	}
	if _, err := unpackFixture(t, raw, openRoot(t), 128); !errors.Is(err, ErrBundleTooLarge) {
		t.Fatalf("oversized unpack error = %v", err)
	}
}

func TestApplyRetriesStaleTemporaryFile(t *testing.T) {
	staging := openRoot(t)
	writeTree(t, staging, map[string]string{"nested/app.txt": "new"})
	raw, manifest := packFixture(t, staging, DefaultMaxBytes)
	staged := openRoot(t)
	if _, err := unpackFixture(t, raw, staged, DefaultMaxBytes); err != nil {
		t.Fatal(err)
	}
	target := openRoot(t)
	writeTree(t, target, map[string]string{"nested/app.txt": "old", "nested/app.txt.devmind-verify-tmp": "interrupted"})
	changed, err := Apply(target, staged, Manifest{}, manifest)
	if err != nil || changed != 1 {
		t.Fatalf("retry changed = %d, %v", changed, err)
	}
	content, err := target.ReadFile("nested/app.txt")
	if err != nil || string(content) != "new" {
		t.Fatalf("retry target = %q, %v", content, err)
	}
	if _, err := target.Lstat("nested/app.txt.devmind-verify-tmp"); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("temporary patch file survived a successful retry")
	}
}

func TestApplyRejectsSymlinkParentWithoutTouchingOutside(t *testing.T) {
	outside := t.TempDir()
	target := openRoot(t)
	if err := os.Symlink(outside, filepath.Join(target.Name(), "linked")); err != nil {
		t.Skipf("symlinks are unavailable: %v", err)
	}
	manifest := Manifest{Files: []Entry{{Path: "linked/escape.txt", SHA256: strings.Repeat("0", 64), Size: 1}}}
	if _, err := Apply(target, openRoot(t), Manifest{}, manifest); err == nil {
		t.Fatal("patch followed a symbolic-link parent")
	}
	if _, err := os.Stat(filepath.Join(outside, "escape.txt")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("patch wrote outside the target root")
	}
}
