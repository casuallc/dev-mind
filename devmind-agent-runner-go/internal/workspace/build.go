package workspace

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"sync"
	"time"
)

var buildCommit = regexp.MustCompile(`^(?:[[:xdigit:]]{7,40}|[[:xdigit:]]{64})$`)

// OpenBuild prepares the detached workspace shared by the steps of one build.
func (m *Manager) OpenBuild(ctx context.Context, project, id, branch, commit string, repo Repository) (*Directory, error) {
	if !validComponent(project) || !validComponent(id) {
		return nil, errors.New("invalid build project or workspace identifier")
	}
	if err := repo.validateRemote(); err != nil {
		return nil, err
	}
	if commit != "" && !buildCommit.MatchString(commit) {
		return nil, errors.New("invalid build commit")
	}
	if err := m.makeDirectories(filepath.Join(project, "builds")); err != nil {
		return nil, errors.New("could not create the build workspace parent")
	}
	projectRoot, err := os.OpenRoot(filepath.Join(m.root.Name(), project))
	if err != nil {
		return nil, errors.New("could not open the build project")
	}
	defer projectRoot.Close()
	relative := filepath.Join("builds", id)
	dir := filepath.Join(projectRoot.Name(), relative)
	lease := pathKey(dir)
	if !m.acquire(lease) {
		return nil, errors.New("build workspace is already in use")
	}
	root, err := m.prepareBuild(ctx, projectRoot, relative, branch, commit, repo)
	if err != nil {
		m.active.Delete(lease)
		return nil, err
	}
	release := sync.OnceFunc(func() { m.active.Delete(lease) })
	return &Directory{
		Root:        root,
		beforeClose: func() error { return touchWorkspace(root) },
		cleanup: func() error {
			release()
			return nil
		},
	}, nil
}

func (m *Manager) prepareBuild(ctx context.Context, project *os.Root, relative, branch, commit string, repo Repository) (*os.Root, error) {
	cache := filepath.Join(project.Name(), "main")
	dir := filepath.Join(project.Name(), relative)
	unlock, err := m.lockCache(ctx, cache)
	if err != nil {
		return nil, err
	}
	defer unlock()
	if info, err := project.Lstat(relative); err == nil {
		if !info.IsDir() || repo.verifyCache(ctx, project, "main") != nil || !belongsToCache(ctx, cache, dir) {
			return nil, errors.New("build directory belongs to another repository")
		}
		registry, err := registeredWorktrees(ctx, cache)
		if err != nil {
			return nil, err
		}
		entry, ok := registry[pathKey(dir)]
		if !ok || entry.prunable {
			return nil, errors.New("build directory is not a registered worktree")
		}
		if entry.lockReason == buildExpiryReason {
			return nil, errors.New("build workspace is pending retention cleanup")
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, errors.New("could not inspect the build workspace")
	} else {
		if branch != "" {
			if _, err := git(ctx, project.Name(), "check-ref-format", "refs/heads/"+branch); err != nil {
				return nil, errors.New("invalid build branch")
			}
		}
		if err := repo.ensureCache(ctx, project, "main"); err != nil {
			return nil, err
		}
		revision := "HEAD"
		if commit != "" {
			revision = commit
		} else if branch != "" {
			revision = "refs/remotes/origin/" + branch
		}
		tip, err := git(ctx, cache, "rev-parse", "--verify", revision+"^{commit}")
		if err != nil {
			return nil, errors.New("could not resolve build revision")
		}
		if _, err := git(ctx, cache, "worktree", "add", "--detach", "--", dir, tip); err != nil {
			return nil, err
		}
	}
	root, err := OpenChildDirectory(project, filepath.ToSlash(relative))
	if err != nil {
		return nil, err
	}
	if err := touchWorkspace(root); err != nil {
		root.Close()
		return nil, err
	}
	return root, nil
}

func touchWorkspace(root *os.Root) error {
	now := time.Now()
	if err := root.Chtimes(".", now, now); err != nil {
		return errors.New("could not update the workspace last-use time")
	}
	return nil
}

// OpenExec uses a configured project directory or the node's shared work
// directory for execution chains without a repository.
func (m *Manager) OpenExec(project, fallback string) (*Directory, error) {
	if _, mapped := m.projects[project]; mapped {
		return m.OpenProject(project, "")
	}
	if fallback != "" {
		if err := os.MkdirAll(fallback, 0700); err != nil {
			return nil, errors.New("could not create the configured execution directory")
		}
		dir, err := os.OpenRoot(fallback)
		if err != nil {
			return nil, errors.New("could not open the configured execution directory")
		}
		return &Directory{Root: dir}, nil
	}
	if err := makeDirectory(m.root, "work"); err != nil {
		return nil, errors.New("could not create the runner execution directory")
	}
	dir, err := os.OpenRoot(filepath.Join(m.root.Name(), "work"))
	if err != nil {
		return nil, errors.New("could not open the runner execution directory")
	}
	return &Directory{Root: dir}, nil
}
