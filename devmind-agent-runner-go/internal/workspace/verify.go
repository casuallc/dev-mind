package workspace

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// PushOutcome carries the complete, credential-free Git diagnostic needed by
// CAP-73. The caller emits the output and returns its tail on failure.
type PushOutcome struct {
	Output string
	Err    error
}

// VerifyPush publishes an explicit requirement branch from an existing keyed
// worktree. It never creates or resets the session worktree.
func (m *Manager) VerifyPush(ctx context.Context, project, owner, key, remote, branch, token string,
	timeout time.Duration) PushOutcome {
	repo := Repository{RemoteURL: remote, Branch: branch, Token: token}
	if !validComponent(project) || !validComponent(owner) || !validComponent(key) {
		return PushOutcome{Err: errors.New("invalid project, workspace owner or workspace key")}
	}
	if err := repo.validateRemote(); err != nil {
		return PushOutcome{Err: err}
	}
	if branch == "" || strings.HasPrefix(branch, "-") {
		return PushOutcome{Err: errors.New("invalid verify branch")}
	}
	relative := filepath.Join(project, owner)
	if err := existingDirectories(m.root, relative); err != nil {
		return PushOutcome{Err: errors.New("requirement workspace does not exist")}
	}
	shared, err := os.OpenRoot(filepath.Join(m.root.Name(), relative))
	if err != nil {
		return PushOutcome{Err: errors.New("could not open the requirement workspace")}
	}
	defer shared.Close()
	codePath := worktreePath(key)
	if info, err := shared.Lstat(codePath); err != nil || !info.IsDir() {
		return PushOutcome{Err: errors.New("requirement worktree does not exist or has been released")}
	}
	code := filepath.Join(shared.Name(), codePath)
	if _, err := git(ctx, code, "check-ref-format", "refs/heads/"+branch); err != nil {
		return PushOutcome{Err: errors.New("invalid verify branch")}
	}
	if top, err := git(ctx, code, "rev-parse", "--show-toplevel"); err != nil || pathKey(top) != pathKey(code) {
		return PushOutcome{Err: errors.New("requirement worktree is not a Git repository")}
	}
	if timeout <= 0 {
		timeout = 5 * time.Minute
	}
	output, pushErr := repo.networkGitOutput(ctx, timeout, code, "push", remote,
		"refs/heads/"+branch+":refs/heads/"+branch)
	return PushOutcome{Output: output, Err: pushErr}
}

// OpenVerify prepares the independent persistent clone used only by CAP-73
// builds. Unlike session/build worktrees, every run resets and cleans this clone.
func (m *Manager) OpenVerify(ctx context.Context, project, key, branch, commit string, repo Repository) (*Directory, error) {
	if !validComponent(project) || !validComponent(key) {
		return nil, errors.New("invalid verify project or workspace key")
	}
	if err := repo.validateRemote(); err != nil {
		return nil, err
	}
	if commit != "" && !buildCommit.MatchString(commit) {
		return nil, errors.New("invalid verify commit")
	}
	parent := filepath.Join(project, "verify")
	if err := m.makeDirectories(parent); err != nil {
		return nil, errors.New("could not create the verify workspace parent")
	}
	projectRoot, err := os.OpenRoot(filepath.Join(m.root.Name(), project))
	if err != nil {
		return nil, errors.New("could not open the verify project")
	}
	defer projectRoot.Close()
	relative := filepath.Join("verify", key)
	dir := filepath.Join(projectRoot.Name(), relative)
	lease := pathKey(dir)
	if !m.acquire(lease) {
		return nil, errors.New("verify workspace is already in use")
	}
	release := sync.OnceFunc(func() { m.active.Delete(lease) })
	root, err := m.prepareVerify(ctx, projectRoot, relative, branch, commit, repo)
	if err != nil {
		release()
		return nil, err
	}
	return &Directory{Root: root, cleanup: func() error { release(); return nil }}, nil
}

func (m *Manager) prepareVerify(ctx context.Context, project *os.Root, relative, branch, commit string,
	repo Repository) (*os.Root, error) {
	unlock, err := m.lockCache(ctx, filepath.Join(project.Name(), relative))
	if err != nil {
		return nil, err
	}
	defer unlock()
	if branch != "" {
		if strings.HasPrefix(branch, "-") {
			return nil, errors.New("invalid verify branch")
		}
		if _, err := git(ctx, project.Name(), "check-ref-format", "refs/heads/"+branch); err != nil {
			return nil, errors.New("invalid verify branch")
		}
	}
	info, err := project.Lstat(relative)
	switch {
	case err == nil:
		if !info.IsDir() || repo.verifyCache(ctx, project, relative) != nil {
			return nil, errors.New("verify directory belongs to another repository")
		}
	case errors.Is(err, os.ErrNotExist):
		dir := filepath.Join(project.Name(), relative)
		temp, err := os.MkdirTemp(filepath.Dir(dir), ".verify-clone-")
		if err != nil {
			return nil, errors.New("could not create the temporary verify clone")
		}
		defer os.RemoveAll(temp)
		if _, err := repo.networkGit(ctx, 30*time.Minute, filepath.Dir(dir), "clone", "--no-local", "--", repo.RemoteURL, temp); err != nil {
			return nil, errors.New("could not clone the verify workspace")
		}
		tempRelative := filepath.Join(filepath.Dir(relative), filepath.Base(temp))
		if err := project.Rename(tempRelative, relative); err != nil {
			return nil, errors.New("could not publish the verify clone")
		}
	default:
		return nil, errors.New("could not inspect the verify workspace")
	}
	dir := filepath.Join(project.Name(), relative)
	fetch := []string{"fetch", "--prune", "origin"}
	if branch != "" {
		fetch = append(fetch, branch)
	}
	if _, err := repo.networkGit(ctx, 10*time.Minute, dir, fetch...); err != nil {
		return nil, errors.New("could not fetch the verify workspace")
	}
	target := "FETCH_HEAD"
	if commit != "" {
		target = commit
	}
	if _, err := git(ctx, dir, "reset", "--hard", target); err != nil {
		return nil, errors.New("could not reset the verify workspace to the requested commit")
	}
	// Deliberately no -x: ignored output trees persist between incremental runs.
	_, _ = git(ctx, dir, "clean", "-fd")
	return OpenChildDirectory(project, filepath.ToSlash(relative))
}

// OpenVerifyManifests exposes only the runner-owned manifest state directory.
func (m *Manager) OpenVerifyManifests(key string) (*os.Root, error) {
	if !validComponent(key) {
		return nil, fmt.Errorf("invalid verify manifest key")
	}
	if err := m.makeDirectories(filepath.Join("_verify", "manifests")); err != nil {
		return nil, errors.New("could not create the verify manifest directory")
	}
	root, err := m.root.OpenRoot(filepath.Join("_verify", "manifests"))
	if err != nil {
		return nil, errors.New("could not open the verify manifest directory")
	}
	return root, nil
}
