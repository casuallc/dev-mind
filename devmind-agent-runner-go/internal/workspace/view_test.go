package workspace

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWorkspaceQueryUsesLiteralGitPathsAndReportsCombinedChanges(t *testing.T) {
	ctx := context.Background()
	origin := repositoryFixture(t)
	for _, file := range []string{"tracked.txt", "to-delete.txt"} {
		if err := os.WriteFile(filepath.Join(origin, file), []byte("one\n"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	for _, args := range [][]string{{"add", "--all"},
		{"-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-m", "files"}} {
		if _, err := git(ctx, origin, args...); err != nil {
			t.Fatal(err)
		}
	}
	manager, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	repo := Repository{RemoteURL: origin, BaseBranch: "main", Branch: "feature/one"}
	managed, err := manager.OpenRepository(ctx, "project", "owner", "req-1", repo)
	if err != nil {
		t.Fatal(err)
	}
	defer managed.Close()
	code := managed.Code
	if err := code.WriteFile("tracked.txt", []byte("one\ntwo\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := git(ctx, code.Name(), "add", "tracked.txt"); err != nil {
		t.Fatal(err)
	}
	if err := code.WriteFile("tracked.txt", []byte("one\ntwo\nthree\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := git(ctx, code.Name(), "rm", "to-delete.txt"); err != nil {
		t.Fatal(err)
	}
	if err := code.WriteFile("说明.txt", []byte("new"), 0600); err != nil {
		t.Fatal(err)
	}
	view, err := manager.Observe(code)
	if err != nil {
		t.Fatal(err)
	}
	snapshot, err := view.Status(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if !snapshot.GitAvailable || len(snapshot.Repos) != 1 || snapshot.Repos[0].Branch != repo.Branch ||
		snapshot.Total != (totals{Files: 3, Adds: 2, Dels: 1}) {
		t.Fatalf("unexpected snapshot: %+v", snapshot)
	}
	codes := make(map[string]string)
	for _, change := range snapshot.Repos[0].Changes {
		codes[change.Path] = change.Code
	}
	if codes["tracked.txt"] != "MM" || codes["to-delete.txt"] != "D " || codes["说明.txt"] != "??" {
		t.Fatalf("unexpected Git status codes: %+v", codes)
	}
	for name, want := range map[string]string{"tracked.txt": "+three", "to-delete.txt": "-one"} {
		got, err := view.Query(ctx, "diff", "", name)
		if err != nil || !strings.Contains(got.(diffResult).Diff, want) {
			t.Fatalf("diff %s = %+v, %v", name, got, err)
		}
	}
	if got, err := view.Query(ctx, "diff", "", "说明.txt"); err != nil || !(got.(diffResult)).Untracked {
		t.Fatalf("untracked diff = %+v, %v", got, err)
	}
	if _, err := view.Query(ctx, "diff", "../owner", "tracked.txt"); err == nil {
		t.Fatal("accepted a repository outside the code workspace")
	}
}

func TestWorkspaceQueryConfinesAndBoundsFileReads(t *testing.T) {
	manager, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	dir, err := manager.OpenChat("chat-1")
	if err != nil {
		t.Fatal(err)
	}
	defer dir.Close()
	root := dir.Root
	for name, data := range map[string][]byte{
		".git": []byte("metadata"), "notes.txt": []byte("text\n"),
		"binary.dat": {1, 0, 2}, "large.txt": make([]byte, fileLimit+1),
	} {
		if err := root.WriteFile(name, data, 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := root.Mkdir("folder", 0700); err != nil {
		t.Fatal(err)
	}
	view, err := manager.Observe(root)
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	if got, err := view.Query(ctx, "file", "", "notes.txt"); err != nil || got != (fileResult{Content: "text\n", Size: 5}) {
		t.Fatalf("text result = %+v, %v", got, err)
	}
	for _, path := range []string{".git", "folder/../.git", `..\notes.txt`, "binary.dat", "large.txt", "folder"} {
		if _, err := view.Query(ctx, "file", "", path); err == nil {
			t.Errorf("unexpectedly opened %q", path)
		}
	}
	if err := root.Symlink(".git", "alias.txt"); err == nil {
		if _, err := view.Query(ctx, "file", "", "alias.txt"); err == nil {
			t.Fatal("opened Git metadata through a symbolic link")
		}
	}
	result, err := view.Query(ctx, "tree", "", "/")
	if err != nil {
		t.Fatal(err)
	}
	entries := result.(treeResult).Entries
	if len(entries) != 4 || entries[0].Name != "folder" || entries[0].Dir != true {
		t.Fatalf("unexpected tree entries: %+v", entries)
	}
}
