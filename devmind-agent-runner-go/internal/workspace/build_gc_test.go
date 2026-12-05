package workspace

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

func TestBuildRetentionSkipsActiveLockedAndUnregisteredDirectories(t *testing.T) {
	ctx := context.Background()
	root := t.TempDir()
	manager, err := Open(root, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { manager.Close() })
	repo := Repository{RemoteURL: repositoryFixture(t)}
	open := func(id string) (*Directory, error) {
		return manager.OpenBuild(ctx, "project", id, "main", "", repo)
	}
	closeBuild := func(dir *Directory) {
		t.Helper()
		if err := dir.Close(); err != nil {
			t.Fatal(err)
		}
	}
	active, err := open("active")
	if err != nil {
		t.Fatal(err)
	}
	defer func() {
		if active != nil {
			active.Close()
		}
	}()
	builds := filepath.Join(root, "project", "builds")
	cache := filepath.Join(root, "project", "main")
	old := time.Now().Add(-48 * time.Hour)
	age := func(id string) {
		t.Helper()
		if err := os.Chtimes(filepath.Join(builds, id), old, old); err != nil {
			t.Fatal(err)
		}
	}
	age("active")
	for _, id := range []string{"locked", "recent", "retry"} {
		dir, err := open(id)
		if err != nil {
			t.Fatal(err)
		}
		closeBuild(dir)
	}
	for id, reason := range map[string]string{"locked": "operator retention", "retry": buildExpiryReason} {
		if _, err := git(ctx, cache, "worktree", "lock", "--reason", reason, "--", filepath.Join(builds, id)); err != nil {
			t.Fatal(err)
		}
	}
	age("locked")
	if _, err := open("retry"); err == nil || !strings.Contains(err.Error(), "pending retention cleanup") {
		t.Fatalf("expired checkout was reopened: %v", err)
	}
	// A checkout created before Go retention was enabled has no expiration
	// marker. Git registration and directory age are sufficient to collect it.
	oldBuild := filepath.Join(builds, "expired")
	if _, err := git(ctx, cache, "worktree", "add", "--detach", "--", oldBuild, "HEAD"); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(oldBuild, "build-output"), []byte("disposable"), 0600); err != nil {
		t.Fatal(err)
	}
	external := t.TempDir()
	protected := filepath.Join(external, "keep")
	if err := os.WriteFile(protected, []byte("outside the build"), 0600); err != nil {
		t.Fatal(err)
	}
	linkBuildFixture(t, filepath.Join(oldBuild, "linked"), external)
	age("expired")
	if _, err := git(ctx, cache, "worktree", "add", "-b", "operator-branch", "--", filepath.Join(builds, "branch"), "HEAD"); err != nil {
		t.Fatal(err)
	}
	age("branch")
	if err := os.Mkdir(filepath.Join(builds, "unregistered"), 0700); err != nil {
		t.Fatal(err)
	}
	age("unregistered")
	if count, err := manager.SweepBuilds(ctx, 24*time.Hour); err != nil || count != 2 {
		t.Fatalf("sweep removed %d builds, error %v", count, err)
	}
	for _, id := range []string{"expired", "retry"} {
		if _, err := os.Lstat(filepath.Join(builds, id)); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("expired build %s was not removed: %v", id, err)
		}
	}
	for _, id := range []string{"active", "branch", "locked", "recent", "unregistered"} {
		if _, err := os.Lstat(filepath.Join(builds, id)); err != nil {
			t.Fatalf("preserved build %s was removed: %v", id, err)
		}
	}
	if data, err := os.ReadFile(protected); err != nil || string(data) != "outside the build" {
		t.Fatalf("retention altered a linked external directory: %q, %v", data, err)
	}
	branch, err := open("branch")
	if err != nil {
		t.Fatalf("registered branch worktree could not be reused: %v", err)
	}
	closeBuild(branch)
	closeBuild(active)
	active = nil
	if count, err := manager.SweepBuilds(ctx, 24*time.Hour); err != nil || count != 0 {
		t.Fatalf("sweep removed a recently used build: %d, %v", count, err)
	}
	dir, err := open("expired")
	if err != nil {
		t.Fatalf("expired build could not be created again: %v", err)
	}
	closeBuild(dir)
}

func linkBuildFixture(t *testing.T, link, target string) {
	t.Helper()
	if runtime.GOOS == "windows" {
		cmd := exec.Command("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
			"New-Item -ItemType Junction -Path $env:DEVMIND_TEST_LINK -Target $env:DEVMIND_TEST_TARGET -ErrorAction Stop | Out-Null")
		cmd.Env = append(cmd.Environ(), "DEVMIND_TEST_LINK="+link, "DEVMIND_TEST_TARGET="+target)
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("create test junction: %v: %s", err, output)
		}
		return
	}
	if err := os.Symlink(target, link); err != nil {
		t.Fatal(err)
	}
}
