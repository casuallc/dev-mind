package workspace

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestVerifyPushUsesExplicitBranchInsteadOfHEAD(t *testing.T) {
	ctx := context.Background()
	origin := repositoryFixture(t)
	manager, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	repo := Repository{RemoteURL: origin, BaseBranch: "main", Branch: "feature/req-1"}
	managed, err := manager.OpenRepository(ctx, "project", "owner", "req-1", repo)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := git(ctx, managed.Code.Name(), "checkout", "-b", "feature/not-pushed"); err != nil {
		t.Fatal(err)
	}
	if err := managed.Close(); err != nil {
		t.Fatal(err)
	}
	outcome := manager.VerifyPush(ctx, "project", "owner", "req-1", origin, repo.Branch, "", 0)
	if outcome.Err != nil {
		t.Fatalf("explicit branch push failed: %v\n%s", outcome.Err, outcome.Output)
	}
	if !hasRef(ctx, origin, "refs/heads/"+repo.Branch) {
		t.Fatal("requested requirement branch was not pushed")
	}
	if hasRef(ctx, origin, "refs/heads/feature/not-pushed") {
		t.Fatal("current HEAD branch was pushed unexpectedly")
	}
	missing := manager.VerifyPush(ctx, "project", "owner", "missing", origin, repo.Branch, "", 0)
	if missing.Err == nil || !strings.Contains(missing.Err.Error(), "does not exist") {
		t.Fatalf("missing worktree push = %+v", missing)
	}
}

func TestOpenVerifyResetsCommitAndCleansWithoutDeletingIgnoredOutput(t *testing.T) {
	ctx := context.Background()
	origin := repositoryFixture(t)
	if err := os.WriteFile(filepath.Join(origin, ".gitignore"), []byte("output/\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := git(ctx, origin, "add", ".gitignore"); err != nil {
		t.Fatal(err)
	}
	if _, err := git(ctx, origin, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-m", "ignore output"); err != nil {
		t.Fatal(err)
	}
	baseline, err := git(ctx, origin, "rev-parse", "HEAD")
	if err != nil {
		t.Fatal(err)
	}
	manager, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	repo := Repository{RemoteURL: origin}
	first, err := manager.OpenVerify(ctx, "project", "req-1", "main", baseline, repo)
	if err != nil {
		t.Fatal(err)
	}
	if !filepath.IsAbs(first.Root.Name()) {
		t.Fatalf("verify root is relative: %q", first.Root.Name())
	}
	if err := first.Root.WriteFile("untracked.txt", []byte("remove"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := first.Root.Mkdir("output", 0o700); err != nil {
		t.Fatal(err)
	}
	if err := first.Root.WriteFile("output/artifact.txt", []byte("keep"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := manager.OpenVerify(ctx, "project", "req-1", "main", baseline, repo); err == nil {
		t.Fatal("active verify workspace was acquired twice")
	}
	if err := first.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(origin, "next.txt"), []byte("next"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := git(ctx, origin, "add", "next.txt"); err != nil {
		t.Fatal(err)
	}
	if _, err := git(ctx, origin, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-m", "next"); err != nil {
		t.Fatal(err)
	}
	second, err := manager.OpenVerify(ctx, "project", "req-1", "main", baseline, repo)
	if err != nil {
		t.Fatal(err)
	}
	defer second.Close()
	if _, err := second.Root.Lstat("next.txt"); !os.IsNotExist(err) {
		t.Fatal("verify clone did not reset to the requested older commit")
	}
	if _, err := second.Root.Lstat("untracked.txt"); !os.IsNotExist(err) {
		t.Fatal("ordinary untracked file survived clean -fd")
	}
	content, err := second.Root.ReadFile("output/artifact.txt")
	if err != nil || string(content) != "keep" {
		t.Fatalf("ignored incremental output was deleted: %q, %v", content, err)
	}
	other := repo
	other.RemoteURL = repositoryFixture(t)
	otherClone, err := manager.OpenVerify(ctx, "project", "other", "main", "", other)
	if err != nil {
		t.Fatal(err)
	}
	if err := otherClone.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := manager.OpenVerify(ctx, "project", "req-1", "main", baseline, other); err == nil {
		t.Fatal("verify clone accepted a different repository owner")
	}
}
