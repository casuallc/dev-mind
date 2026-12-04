package workspace

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestFinalizeKeepsKeyedWorktreeAndDeletesRemoteBranch(t *testing.T) {
	ctx := context.Background()
	m, repo, managed := finalizeFixture(t, "req-1")
	code := managed.Code.Name()
	commitFixtureFile(t, code, "feature.txt", "shipped\n", "add feature")
	shipped := fixtureGit(t, code, "rev-parse", "HEAD")
	fixtureGit(t, code, "push", "origin", "HEAD:refs/heads/"+repo.Branch)
	fixtureGit(t, repo.RemoteURL, "config", "receive.denyCurrentBranch", "updateInstead")
	if err := managed.Code.WriteFile("untracked.txt", []byte("keep until explicitly discarded"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := m.Finalize(ctx, "project", "owner", "req-1", []Repository{repo}, FinalizeOptions{}); err == nil {
		t.Fatal("finalize accepted an active workspace")
	}
	if err := managed.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := m.Finalize(ctx, "project", "owner", "req-1", []Repository{repo}, FinalizeOptions{}); err == nil ||
		!strings.Contains(err.Error(), "未提交") {
		t.Fatalf("finalize did not reject dirty worktree: %v", err)
	}
	if _, err := os.Stat(filepath.Join(code, "untracked.txt")); err != nil {
		t.Fatalf("dirty file was discarded without permission: %v", err)
	}
	opts := FinalizeOptions{DiscardChanges: true, DeleteRemoteBranch: true}
	detail, err := m.Finalize(ctx, "project", "owner", "req-1", []Repository{repo}, opts)
	if err != nil || !strings.Contains(detail, "add feature") || !strings.Contains(detail, "已丢弃未提交改动") {
		t.Fatalf("unexpected finalize result: %q, %v", detail, err)
	}
	if got := fixtureGit(t, repo.RemoteURL, "rev-parse", "main"); got != shipped {
		t.Fatalf("baseline did not fast-forward: %s != %s", got, shipped)
	}
	if got := fixtureGit(t, code, "rev-parse", "HEAD"); got != shipped {
		t.Fatalf("keyed worktree did not retain matching HEAD: %s", got)
	}
	if hasRef(ctx, repo.RemoteURL, "refs/heads/"+repo.Branch) {
		t.Fatal("explicit remote branch cleanup left the remote session branch")
	}
	if _, err := os.Stat(filepath.Join(code, "untracked.txt")); !os.IsNotExist(err) {
		t.Fatalf("discard did not remove the dirty file: %v", err)
	}
	commitFixtureFile(t, repo.RemoteURL, "baseline.txt", "advanced baseline\n", "baseline advanced")
	head := fixtureGit(t, repo.RemoteURL, "rev-parse", "main")
	fixtureGit(t, repo.RemoteURL, "switch", "-c", repo.Branch)
	commitFixtureFile(t, repo.RemoteURL, "remote-only.txt", "unmerged\n", "remote-only session edit")
	remoteOnly := fixtureGit(t, repo.RemoteURL, "rev-parse", "HEAD")
	fixtureGit(t, repo.RemoteURL, "switch", "main")
	if detail, err := m.Finalize(ctx, "project", "owner", "req-1", []Repository{repo}, opts); err != nil ||
		!strings.Contains(detail, "并入基线提交 0 个") || !strings.Contains(detail, "远端会话分支未确认并入") {
		t.Fatalf("finalize with an advanced baseline: %q, %v", detail, err)
	}
	if got := fixtureGit(t, code, "rev-parse", "HEAD"); got != head || got == shipped {
		t.Fatalf("keyed worktree did not advance to the new baseline: %s", got)
	}
	if got := fixtureGit(t, repo.RemoteURL, "rev-parse", repo.Branch); got != remoteOnly {
		t.Fatal("finalize removed remote commits outside the pushed baseline")
	}
}

func TestFinalizePreservesLegacyWorktreeOnPushFailureAndRetries(t *testing.T) {
	ctx := context.Background()
	m, repo, managed := finalizeFixture(t, "")
	code := managed.Code.Name()
	commitFixtureFile(t, code, "feature.txt", "feature\n", "feature change")
	if err := managed.Code.WriteFile("CLAUDE.local.md", []byte("platform context"), 0600); err != nil {
		t.Fatal(err)
	}
	commitFixtureFile(t, repo.RemoteURL, "baseline.txt", "baseline\n", "baseline change")
	branchHead := fixtureGit(t, code, "rev-parse", "HEAD")
	baseHead := fixtureGit(t, repo.RemoteURL, "rev-parse", "main")
	fixtureGit(t, repo.RemoteURL, "config", "receive.denyCurrentBranch", "refuse")
	if err := managed.Close(); err != nil {
		t.Fatal(err)
	}
	opts := FinalizeOptions{AuthorName: "Test Operator", AuthorEmail: "operator@example.test"}
	if _, err := m.Finalize(ctx, "project", "owner", "", []Repository{repo}, opts); err == nil ||
		!strings.Contains(err.Error(), "推送基线失败") {
		t.Fatalf("push failure did not propagate: %v", err)
	}
	assertFinalizeFailureLeavesWorktree(t, code, repo, baseHead, branchHead)
	fixtureGit(t, repo.RemoteURL, "config", "receive.denyCurrentBranch", "updateInstead")
	if detail, err := m.Finalize(ctx, "project", "owner", "", []Repository{repo}, opts); err != nil {
		t.Fatalf("retry finalize: %s, %v", detail, err)
	}
	identity := fixtureGit(t, repo.RemoteURL, "show", "-s", "--format=%an <%ae>", "main")
	if identity != "Test Operator <operator@example.test>" {
		t.Fatalf("unexpected merge identity %q", identity)
	}
	parents := fixtureGit(t, repo.RemoteURL, "show", "-s", "--format=%P", "main")
	if parents != baseHead+" "+branchHead {
		t.Fatalf("unexpected merge parents %s", parents)
	}
	if !hasRef(ctx, repo.RemoteURL, "refs/heads/"+repo.Branch) {
		t.Fatal("default finalize did not publish the remote session branch")
	}
	if _, err := os.Stat(code); !os.IsNotExist(err) {
		t.Fatalf("legacy worktree not removed: %v", err)
	}
	if detail, err := m.Finalize(ctx, "project", "owner", "", []Repository{repo}, opts); err != nil ||
		!strings.Contains(detail, "已收口") {
		t.Fatalf("idempotent finalize retry failed: %q, %v", detail, err)
	}
}

func TestFinalizeConflictPreservesWorktreeAndLeavesNoMergeState(t *testing.T) {
	ctx := context.Background()
	m, repo, managed := finalizeFixture(t, "req-1")
	code := managed.Code.Name()
	commitFixtureFile(t, code, "shared.txt", "session\n", "session edit")
	commitFixtureFile(t, repo.RemoteURL, "shared.txt", "baseline\n", "baseline edit")
	branchHead := fixtureGit(t, code, "rev-parse", "HEAD")
	baseHead := fixtureGit(t, repo.RemoteURL, "rev-parse", "main")
	if err := managed.Close(); err != nil {
		t.Fatal(err)
	}
	_, err := m.Finalize(ctx, "project", "owner", "req-1", []Repository{repo}, FinalizeOptions{})
	if err == nil || !strings.Contains(err.Error(), "合并到基线存在冲突") || !strings.Contains(err.Error(), "shared.txt") {
		t.Fatalf("expected conflict with path, got %v", err)
	}
	assertFinalizeFailureLeavesWorktree(t, code, repo, baseHead, branchHead)
}

func TestFinalizeRetriesOnlyIncompleteRepositories(t *testing.T) {
	ctx := context.Background()
	first := Repository{Name: "frontend", RemoteURL: repositoryFixture(t), BaseBranch: "main", Branch: "feature/req-2"}
	second := Repository{Name: "backend", RemoteURL: repositoryFixture(t), BaseBranch: "main", Branch: "feature/req-2"}
	fixtureGit(t, first.RemoteURL, "config", "receive.denyCurrentBranch", "updateInstead")
	fixtureGit(t, second.RemoteURL, "config", "receive.denyCurrentBranch", "refuse")
	m, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer m.Close()
	specs := []Repository{first, second}
	managed, err := m.OpenRepositories(ctx, "project", "owner", "", specs)
	if err != nil {
		t.Fatal(err)
	}
	work := managed.Code.Name()
	commitFixtureFile(t, filepath.Join(work, first.Name), "feature.txt", "one\n", "frontend change")
	commitFixtureFile(t, filepath.Join(work, second.Name), "feature.txt", "two\n", "backend change")
	if err := managed.Close(); err != nil {
		t.Fatal(err)
	}
	finalize := func() (string, error) {
		return m.Finalize(ctx, "project", "owner", "", specs, FinalizeOptions{})
	}
	detail, err := finalize()
	if !strings.Contains(detail, "work/frontend:") || err == nil || !strings.Contains(err.Error(), "work/backend") {
		t.Fatalf("partial result lost repository outcomes: %q, %v", detail, err)
	}
	merged := fixtureGit(t, first.RemoteURL, "rev-parse", "main")
	if _, err := os.Stat(filepath.Join(work, first.Name)); !os.IsNotExist(err) {
		t.Fatalf("completed worktree was not removed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(work, second.Name, ".git")); err != nil {
		t.Fatalf("failed worktree was not kept: %v", err)
	}
	fixtureGit(t, second.RemoteURL, "config", "receive.denyCurrentBranch", "updateInstead")
	if detail, err := finalize(); err != nil || !strings.Contains(detail, "已收口") {
		t.Fatalf("partial retry failed: %q, %v", detail, err)
	}
	if got := fixtureGit(t, first.RemoteURL, "rev-parse", "main"); got != merged {
		t.Fatalf("retry changed the first baseline: %s", got)
	}
	if _, err := os.Stat(work); !os.IsNotExist(err) {
		t.Fatalf("empty aggregate worktree was not removed: %v", err)
	}
}

func finalizeFixture(t *testing.T, key string) (*Manager, Repository, *Managed) {
	t.Helper()
	ctx := context.Background()
	origin := repositoryFixture(t)
	commitFixtureFile(t, origin, "shared.txt", "original\n", "shared baseline file")
	repo := Repository{RemoteURL: origin, BaseBranch: "main", Branch: "feature/req-1"}
	m, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = m.Close() })
	managed, err := m.OpenRepository(ctx, "project", "owner", key, repo)
	if err != nil {
		t.Fatal(err)
	}
	return m, repo, managed
}

func commitFixtureFile(t *testing.T, dir, path, text, subject string) {
	t.Helper()
	if err := os.WriteFile(filepath.Join(dir, path), []byte(text), 0600); err != nil {
		t.Fatal(err)
	}
	fixtureGit(t, dir, "add", "--", path)
	fixtureGit(t, dir, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-m", subject)
}

func fixtureGit(t *testing.T, dir string, args ...string) string {
	t.Helper()
	out, err := git(context.Background(), dir, args...)
	if err != nil {
		t.Fatalf("git %v: %v", args, err)
	}
	return out
}

func assertFinalizeFailureLeavesWorktree(t *testing.T, code string, repo Repository, baseHead, branchHead string) {
	t.Helper()
	if got := fixtureGit(t, repo.RemoteURL, "rev-parse", "main"); got != baseHead {
		t.Fatalf("failed finalize modified remote baseline: %s", got)
	}
	if got := fixtureGit(t, code, "rev-parse", "HEAD"); got != branchHead {
		t.Fatalf("failed finalize moved the session branch: %s", got)
	}
	if got := fixtureGit(t, code, "status", "--porcelain"); got != "" {
		t.Fatalf("failed finalize changed original worktree: %q", got)
	}
	if strings.Contains(fixtureGit(t, code, "worktree", "list", "--porcelain"), ".finalize-") {
		t.Fatal("failed finalize left a temporary merge worktree registered")
	}
}
