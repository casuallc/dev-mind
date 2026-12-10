package workspace

import (
	"context"
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"
)

func TestRepositoryLocalFileURL(t *testing.T) {
	if err := (Repository{RemoteURL: "file:///repo/example.git"}).validateRemote(); err != nil {
		t.Fatal(err)
	}
	for _, repo := range []Repository{
		{RemoteURL: "file://server/repo/example.git"},
		{RemoteURL: "file:////server/repo/example.git"},
		{RemoteURL: "file:///repo/example.git", Token: "fixture"},
		{RemoteURL: "file:///repo/%00example.git"},
	} {
		if err := repo.validateRemote(); err == nil {
			t.Errorf("accepted invalid file remote %q", repo.RemoteURL)
		}
	}
}

func TestRepositoryTokenRemoteSchemes(t *testing.T) {
	for _, remote := range []string{"http://gitlab.example.test/team/repo.git", "https://gitlab.example.test/team/repo.git"} {
		if err := (Repository{RemoteURL: remote, Token: "fixture"}).validateRemote(); err != nil {
			t.Errorf("rejected token-authenticated remote %q: %v", remote, err)
		}
	}
	for _, remote := range []string{"ssh://git@gitlab.example.test/team/repo.git", "file:///repo/example.git", repositoryFixture(t)} {
		if err := (Repository{RemoteURL: remote, Token: "fixture"}).validateRemote(); err == nil {
			t.Errorf("accepted token-authenticated non-HTTP remote %q", remote)
		}
	}
}

func TestNetworkGitSendsHTTPToken(t *testing.T) {
	const token = "test-only-token"
	want := "Basic " + base64.StdEncoding.EncodeToString([]byte("oauth2:"+token))
	authorization := make(chan string, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		select {
		case authorization <- req.Header.Get("Authorization"):
		default:
		}
		http.NotFound(w, req)
	}))
	defer server.Close()
	t.Setenv("NO_PROXY", "127.0.0.1,localhost")
	t.Setenv("no_proxy", "127.0.0.1,localhost")
	repo := Repository{RemoteURL: server.URL + "/repo.git", Token: token}
	_, err := repo.networkGit(context.Background(), 5*time.Second, t.TempDir(), "ls-remote", repo.RemoteURL)
	if err == nil {
		t.Fatal("fixture Git remote unexpectedly succeeded")
	}
	select {
	case got := <-authorization:
		if got != want {
			t.Fatalf("unexpected Git authorization scheme or credential")
		}
	default:
		t.Fatal("HTTP Git remote did not receive the scoped authorization header")
	}
}

func TestManagedWorktreeReopensWithoutDiscardingChanges(t *testing.T) {
	ctx := context.Background()
	manager, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	repo := Repository{RemoteURL: repositoryFixture(t), BaseBranch: "main", Branch: "feature/req-1"}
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
	if dirty, err := first.Changes(ctx); err != nil || len(dirty) != 1 || dirty[0] != first.CodePath {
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

func TestMultiRepositoryRollbackPreservesReusedWorktree(t *testing.T) {
	ctx := context.Background()
	base := t.TempDir()
	manager, err := Open(base, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	first := Repository{Name: "frontend", RemoteURL: repositoryFixture(t), BaseBranch: "main", Branch: "feature/one"}
	second := Repository{Name: "backend", RemoteURL: repositoryFixture(t), BaseBranch: "main", Branch: "feature/one"}
	third := Repository{Name: "docs", RemoteURL: first.RemoteURL, BaseBranch: "missing", Branch: "feature/one"}
	open := func(key string, repos ...Repository) (*Managed, error) {
		return manager.OpenRepositories(ctx, "app", "owner", key, repos)
	}
	original, err := open("", first, second)
	if err != nil {
		t.Fatal(err)
	}
	if original.CodePath != "work" {
		t.Fatalf("legacy aggregate path = %q", original.CodePath)
	}
	if err := original.Code.WriteFile("frontend/keep.txt", []byte("uncommitted"), 0600); err != nil {
		t.Fatal(err)
	}
	if dirty, err := original.Changes(ctx); err != nil || len(dirty) != 1 || dirty[0] != first.Name {
		t.Fatalf("incorrect per-repository status: %v, %v", dirty, err)
	}
	if err := original.Close(); err != nil {
		t.Fatal(err)
	}
	// Put a new repository first so rollback must remove it while preserving
	// both worktrees that were already present before the attempt.
	fresh := Repository{Name: "assets", RemoteURL: second.RemoteURL, BaseBranch: "main", Branch: "feature/one"}
	if _, err := open("", fresh, first, second, third); err == nil {
		t.Fatal("missing baseline branch did not stop multi-repository preparation")
	}
	root := filepath.Join(base, "app", "owner")
	if _, err := os.Stat(filepath.Join(root, "work", fresh.Name)); !os.IsNotExist(err) {
		t.Fatalf("new worktree remained after rollback: %v", err)
	}
	resumed, err := open("", first, second)
	if err != nil {
		t.Fatal(err)
	}
	defer resumed.Close()
	if got, err := resumed.Code.ReadFile("frontend/keep.txt"); err != nil || string(got) != "uncommitted" {
		t.Fatalf("rollback modified a reused worktree: %q, %v", got, err)
	}
	first.Branch, second.Branch = "feature/keyed", "feature/keyed"
	keyed, err := open("req-2", first, second)
	if err != nil {
		t.Fatal(err)
	}
	defer keyed.Close()
	if keyed.CodePath != "worktrees/req-2" {
		t.Fatalf("keyed aggregate path = %q", keyed.CodePath)
	}
	for _, repo := range []Repository{first, second} {
		if _, err := keyed.Code.Stat(filepath.Join(repo.Name, ".git")); err != nil {
			t.Fatal(err)
		}
	}
	duplicate := second
	duplicate.Name = "FRONTEND"
	if _, err := open("req-3", first, duplicate); err == nil {
		t.Fatal("case-insensitive repository name collision was accepted")
	}
}

func TestReleaseWorktreeAndRemoteBranch(t *testing.T) {
	ctx := context.Background()
	origin := repositoryFixture(t)
	repo := Repository{RemoteURL: origin, BaseBranch: "main", Branch: "feature/req-1"}
	if _, err := git(ctx, origin, "branch", repo.Branch); err != nil {
		t.Fatal(err)
	}
	manager, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	managed, err := manager.OpenRepository(ctx, "project", "owner", "req-1", repo)
	if err != nil {
		t.Fatal(err)
	}
	release := func(spec Repository, remote bool) error {
		_, err := manager.Release(ctx, "project", "owner", "req-1", []Repository{spec}, remote)
		return err
	}
	if err := release(repo, true); err == nil {
		t.Fatal("release succeeded while a session owned the workspace")
	}
	if err := managed.Code.WriteFile("discard.txt", []byte("temporary change"), 0600); err != nil {
		t.Fatal(err)
	}
	code := managed.Code.Name()
	if err := managed.Close(); err != nil {
		t.Fatal(err)
	}
	wrong := repo
	wrong.Branch = "feature/another"
	if err := release(wrong, true); err == nil {
		t.Fatal("release accepted a branch other than the checked-out branch")
	}
	first, second := repo, repo
	first.Name, second.Name = "frontend", "backend"
	if _, err := manager.Release(ctx, "project", "owner", "req-1", []Repository{first, second}, true); err == nil {
		t.Fatal("multi-repository release accepted an occupied single-repository path")
	}
	if err := release(repo, false); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(code); !os.IsNotExist(err) {
		t.Fatalf("released worktree was not removed: %v", err)
	}
	if !hasRef(ctx, origin, "refs/heads/"+repo.Branch) {
		t.Fatal("local release removed the remote branch")
	}
	for range 2 {
		if err := release(repo, true); err != nil {
			t.Fatalf("remote cleanup or idempotent retry failed: %v", err)
		}
	}
	if hasRef(ctx, origin, "refs/heads/"+repo.Branch) || !hasRef(ctx, origin, "refs/heads/main") {
		t.Fatal("remote cleanup did not preserve the requested branch boundary")
	}
}

func repositoryFixture(t *testing.T) string {
	t.Helper()
	path := t.TempDir()
	for _, args := range [][]string{
		{"init", "--initial-branch=main"},
		{"-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "--allow-empty", "-m", "baseline"},
	} {
		cmd := exec.Command("git", args...)
		cmd.Dir = path
		if output, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("git %v: %v\n%s", args, err, output)
		}
	}
	return filepath.ToSlash(path)
}
