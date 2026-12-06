package workspace

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestSessionRetentionProtectsActiveMappedAndLinkedSandboxes(t *testing.T) {
	root := t.TempDir()
	mapped := filepath.Join(root, "_chat", "mapped", "local")
	external := t.TempDir()
	m, err := Open(root, map[string]string{"mapped": mapped})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { m.Close() })
	for _, name := range []string{"old", "recent", "reserved", "mapped/local"} {
		if err := os.MkdirAll(filepath.Join(root, "_chat", filepath.FromSlash(name)), 0700); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.WriteFile(filepath.Join(root, "_chat", "reserved", sessionPIDFile), []byte("unresolved"), 0600); err != nil {
		t.Fatal(err)
	}
	linkBuildFixture(t, filepath.Join(root, "_chat", "outside"), external)
	active, err := m.OpenProject("", "active")
	if err != nil {
		t.Fatal(err)
	}
	defer active.Close()
	for _, dir := range []string{"_chat/old", "_chat/reserved", "_chat/mapped", "_session/active"} {
		ageSessionDir(t, filepath.Join(root, filepath.FromSlash(dir)))
	}
	count, err := m.SweepSessions(context.Background(), SessionRetention{Sessions: 24 * time.Hour})
	if err != nil || count != 1 {
		t.Fatalf("sandbox retention removed %d directories: %v", count, err)
	}
	if _, err := os.Stat(filepath.Join(root, "_chat", "old")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expired sandbox survived: %v", err)
	}
	for _, dir := range []string{mapped, external, "_chat/recent", "_chat/reserved", "_chat/outside", "_session/active"} {
		if !filepath.IsAbs(dir) {
			dir = filepath.Join(root, filepath.FromSlash(dir))
		}
		if _, err := os.Lstat(dir); err != nil {
			t.Fatalf("retention removed protected directory %s: %v", dir, err)
		}
	}
}

func TestSessionWorktreeRetentionVerifiesAllLeavesAndRemoteCommits(t *testing.T) {
	ctx := context.Background()
	root := t.TempDir()
	m, err := Open(root, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { m.Close() })
	origin := repositoryFixture(t)
	other := repositoryFixture(t)
	owner := filepath.Join(root, "project", "owner")
	open := func(key string, repos ...Repository) *Managed {
		t.Helper()
		workspace, err := m.OpenRepositories(ctx, "project", "owner", key, repos)
		if err != nil {
			t.Fatal(err)
		}
		return workspace
	}
	run := func(dir string, args ...string) {
		t.Helper()
		if output, err := git(ctx, dir, args...); err != nil {
			t.Fatalf("git %v: %s %v", args, output, err)
		}
	}
	write := func(file string) {
		t.Helper()
		if err := os.WriteFile(file, []byte("workspace fixture\n"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	push := func(dir, branch string) {
		t.Helper()
		run(dir, "push", "origin", "HEAD:refs/heads/"+branch)
	}
	commit := func(dir string, args ...string) {
		t.Helper()
		run(dir, append([]string{"-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-m", "session change"}, args...)...)
	}
	closeAndAge := func(workspace *Managed) string {
		t.Helper()
		path := workspace.Code.Name()
		if err := workspace.Close(); err != nil {
			t.Fatal(err)
		}
		ageSessionDir(t, path)
		return path
	}
	repo := func(branch string) Repository {
		return Repository{RemoteURL: origin, BaseBranch: "main", Branch: "feature/" + branch}
	}
	localOnly := open("req-local", repo("local"))
	push(localOnly.Code.Name(), "feature/local")
	commit(localOnly.Code.Name(), "--allow-empty")
	localOnlyPath := closeAndAge(localOnly)
	retry := open("req-retry", repo("retry"))
	write(filepath.Join(retry.Code.Name(), "tracked"))
	run(retry.Code.Name(), "add", "tracked")
	commit(retry.Code.Name())
	push(retry.Code.Name(), "feature/retry")
	retryPath := closeAndAge(retry)
	run(filepath.Join(owner, "main"), "worktree", "lock", "--reason", sessionExpiryReason, "--", retryPath)
	if err := os.Remove(filepath.Join(retryPath, "tracked")); err != nil {
		t.Fatal(err)
	}
	ageSessionDir(t, retryPath)
	if _, err := m.OpenRepository(ctx, "project", "owner", "req-retry", repo("retry")); err == nil ||
		!strings.Contains(err.Error(), "pending retention cleanup") {
		t.Fatalf("partially removed worktree was reused: %v", err)
	}
	multi := open("req-multi", Repository{Name: "first", RemoteURL: origin, BaseBranch: "main", Branch: "feature/multi"},
		Repository{Name: "second", RemoteURL: other, BaseBranch: "main", Branch: "feature/multi"})
	for _, tree := range multi.repos {
		push(tree.code, tree.branch)
	}
	marker := filepath.Join(multi.Code.Name(), "second", "uncommitted")
	write(marker)
	multiPath := closeAndAge(multi)
	persistent := open("", repo("persistent"))
	push(persistent.Code.Name(), "feature/persistent")
	persistentPath := closeAndAge(persistent)

	project, err := OpenChildDirectory(m.root, "project")
	if err != nil {
		t.Fatal(err)
	}
	if err := (Repository{RemoteURL: origin}).ensureCache(ctx, project, "main"); err != nil {
		project.Close()
		t.Fatal(err)
	}
	project.Close()
	legacyPath := filepath.Join(root, "project", "sessions", "legacy")
	if err := os.MkdirAll(filepath.Dir(legacyPath), 0700); err != nil {
		t.Fatal(err)
	}
	legacyCache := filepath.Join(root, "project", "main")
	run(legacyCache, "worktree", "add", "-b", "feature/legacy", "--", legacyPath, "HEAD")
	push(legacyPath, "feature/legacy")
	ageSessionDir(t, legacyPath)
	retention := SessionRetention{Sessions: 24 * time.Hour, Worktrees: 24 * time.Hour}
	if count, err := m.SweepSessions(ctx, retention); err != nil || count != 2 {
		t.Fatalf("first collection removed %d workspaces: %v", count, err)
	}
	for _, path := range []string{legacyPath, retryPath} {
		if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("verified checkout %s remained: %v", path, err)
		}
	}
	for _, path := range []string{localOnlyPath, persistentPath, filepath.Join(multiPath, "first"), marker} {
		if _, err := os.Stat(path); err != nil {
			t.Fatalf("retention removed protected checkout %s: %v", path, err)
		}
	}
	if err := os.Remove(marker); err != nil {
		t.Fatal(err)
	}
	if count, err := m.SweepSessions(ctx, retention); err != nil || count != 1 {
		t.Fatalf("clean multi-repo collection removed %d workspaces: %v", count, err)
	}
	if _, err := os.Stat(multiPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("clean multi-repo aggregate remained: %v", err)
	}
	if !hasRef(ctx, origin, "refs/heads/feature/multi") || !hasRef(ctx, origin, "refs/heads/feature/legacy") {
		t.Fatal("retention removed a remote branch")
	}
}

func ageSessionDir(t *testing.T, path string) {
	t.Helper()
	old := time.Now().Add(-72 * time.Hour)
	if err := os.Chtimes(path, old, old); err != nil {
		t.Fatal(err)
	}
}
