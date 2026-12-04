package workspace

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
)

func TestManagedWorktreeReopensWithoutDiscardingChanges(t *testing.T) {
	ctx := context.Background()
	origin := t.TempDir()
	run := func(args ...string) {
		t.Helper()
		cmd := exec.Command("git", args...)
		cmd.Dir = origin
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("git %v: %v\n%s", args, err, output)
		}
	}
	run("init", "--initial-branch=main")
	run("-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "--allow-empty", "-m", "baseline")
	manager, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	repo := Repository{RemoteURL: filepath.ToSlash(origin), BaseBranch: "main", Branch: "feature/req-1"}
	open := func(repo Repository) (*Managed, error) {
		return manager.OpenRepository(ctx, "project", "owner", "req-1", repo)
	}
	first, err := open(repo)
	if err != nil {
		t.Fatal(err)
	}
	if first.CodePath != "worktrees/req-1" {
		t.Fatalf("unexpected code path %s", first.CodePath)
	}
	if err := first.Code.WriteFile("local.txt", []byte("keep"), 0600); err != nil {
		t.Fatal(err)
	}
	if dirty, err := first.HasLocalChanges(ctx); err != nil || !dirty {
		t.Fatalf("worktree changes were not detected: %v, %v", dirty, err)
	}
	if _, err := open(repo); err == nil {
		t.Fatal("a second session acquired the active worktree")
	}
	if err := first.Close(); err != nil {
		t.Fatal(err)
	}
	wrong := repo
	wrong.Branch = "feature/wrong"
	if _, err := open(wrong); err == nil {
		t.Fatal("a different branch took over the occupied worktree")
	}
	resumed, err := open(repo)
	if err != nil {
		t.Fatal(err)
	}
	defer resumed.Close()
	got, err := resumed.Code.ReadFile("local.txt")
	if err != nil || string(got) != "keep" {
		t.Fatalf("local changes were not retained: %q, %v", got, err)
	}
	if _, err := manager.OpenRepository(ctx, ".", "owner", "req-1", repo); err == nil {
		t.Fatal("accepted a project identifier that aliases the workspace root")
	}
	if _, err := os.Stat(filepath.Join(resumed.Root.Name(), "CLAUDE.local.md")); err != nil {
		t.Fatal(err)
	}
}
