package workspace

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Release discards one idle workspace using the repository snapshot supplied
// by the caller. A failed repository can be retried after earlier repos release.
func (m *Manager) Release(ctx context.Context, project, owner, key string, repos []Repository, deleteRemote bool) (string, error) {
	return m.operateIdle(ctx, project, owner, key, repos, true, func(shared *os.Root, cache, code string, repo Repository) (string, error) {
		return m.releaseOne(ctx, shared, cache, code, repo, deleteRemote)
	})
}

// operateIdle negotiates the shared layout and holds the same lease used by
// session launch while applying a workspace operation to each repository.
func (m *Manager) operateIdle(ctx context.Context, project, owner, key string, repos []Repository, pruneAggregate bool,
	operation func(*os.Root, string, string, Repository) (string, error)) (string, error) {
	if !validComponent(project) || !validComponent(owner) || (key != "" && !validComponent(key)) {
		return "", errors.New("invalid project, workspace owner or workspace key")
	}
	if err := validateRepositories(repos, len(repos) > 1); err != nil {
		return "", err
	}
	relative := filepath.Join(project, owner)
	if err := existingDirectories(m.root, relative); err != nil {
		return "", errors.New("project workspace is unavailable")
	}
	shared, err := os.OpenRoot(filepath.Join(m.root.Name(), relative))
	if err != nil {
		return "", errors.New("could not open the project workspace")
	}
	defer shared.Close()
	path := worktreePath(key)
	lease := pathKey(filepath.Join(shared.Name(), path))
	if !m.acquire(lease) {
		return "", errors.New("worktree already has an active session or operation")
	}
	defer m.active.Delete(lease)
	if err := existingDirectories(shared, path); err != nil && !errors.Is(err, os.ErrNotExist) {
		return "", errors.New("invalid worktree path")
	}

	multi := len(repos) > 1 || usesNamedWorktree(shared, path, repos[0].Name)
	if multi {
		if _, err := shared.Lstat(filepath.Join(path, ".git")); !errors.Is(err, os.ErrNotExist) {
			return "", errors.New("aggregate path is occupied by a single repository workspace")
		}
	}
	var detail []string
	var failures []error
	for _, repo := range repos {
		if err := ctx.Err(); err != nil {
			return strings.Join(detail, "\n"), errors.Join(append(failures, err)...)
		}
		cachePath, codePath := "main", path
		if multi {
			cachePath = filepath.Join(repo.Name, "main")
			codePath = filepath.Join(path, repo.Name)
		}
		message, err := operation(shared, cachePath, codePath, repo)
		if err != nil {
			failures = append(failures, fmt.Errorf("%s: %w", filepath.ToSlash(codePath), err))
		}
		if message != "" {
			detail = append(detail, filepath.ToSlash(codePath)+": "+message)
		}
	}
	if multi && pruneAggregate && len(failures) == 0 {
		// Remove the aggregate directory only if it is empty. It can contain
		// other worktrees or platform context files, which must be preserved.
		_ = shared.Remove(path)
	}
	return strings.Join(detail, "\n"), errors.Join(failures...)
}

func usesNamedWorktree(shared *os.Root, codePath, name string) bool {
	if !validComponent(name) {
		return false
	}
	if _, err := shared.Lstat(filepath.Join(codePath, name, ".git")); err == nil {
		return true
	}
	// A previous release may have removed both the worktree and its branch.
	_, singleErr := shared.Lstat(filepath.Join("main", ".git"))
	named := existingDirectories(shared, filepath.Join(name, "main", ".git")) == nil
	return errors.Is(singleErr, os.ErrNotExist) && named
}

func (m *Manager) releaseOne(ctx context.Context, shared *os.Root, cachePath, codePath string, repo Repository,
	deleteRemote bool) (string, error) {
	cache := filepath.Join(shared.Name(), cachePath)
	unlock, err := m.lockCache(ctx, cache)
	if err != nil {
		return "", err
	}
	defer unlock()
	if err := repo.verifyCache(ctx, shared, cachePath); err != nil {
		return "", err
	}
	ref := "refs/heads/" + repo.Branch
	if _, err := git(ctx, cache, "check-ref-format", ref); err != nil || repo.Branch == repo.BaseBranch {
		return "", errors.New("invalid branch for workspace release")
	}
	message := "工作区已释放"
	code := filepath.Join(shared.Name(), codePath)
	if info, err := shared.Lstat(codePath); err == nil {
		if !info.IsDir() || !isWorktree(ctx, cache, code, repo.Branch) {
			return "", errors.New("worktree belongs to another repository or branch")
		}
		status, _ := git(ctx, code, "status", "--porcelain", "--untracked-files=normal")
		commits, _ := git(ctx, code, "rev-list", "--count", "HEAD", "--not", "--remotes")
		if _, err := git(ctx, cache, "worktree", "remove", "--force", "--", code); err != nil {
			return "", err
		}
		if status != "" {
			message += fmt.Sprintf("，丢弃未提交条目 %d 个", strings.Count(status, "\n")+1)
		}
		if commits != "" && commits != "0" {
			message += "，丢弃仅存于本地的提交 " + commits + " 个"
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return "", errors.New("could not inspect the worktree path")
	}
	present, err := localBranchExists(ctx, cache, ref)
	if err != nil {
		return "", err
	}
	if present {
		if _, err := git(ctx, cache, "branch", "-D", "--", repo.Branch); err != nil {
			return "", err
		}
	}
	if err := ctx.Err(); err != nil {
		return "", err
	}
	if deleteRemote {
		if err := repo.deleteRemoteBranch(ctx, cache, ref); err != nil {
			return message, fmt.Errorf("远端分支删除失败: %w", err)
		}
		message += "，远端分支已清理"
	}
	return message, nil
}

func (r Repository) deleteRemoteBranch(ctx context.Context, cache, ref string) error {
	commit, err := r.remoteBranchTip(ctx, cache, ref)
	if err != nil || commit == "" {
		return err
	}
	return r.deleteRemoteBranchAt(ctx, cache, ref, commit)
}

func (r Repository) remoteBranchTip(ctx context.Context, cache, ref string) (string, error) {
	output, err := r.networkGit(ctx, time.Minute, cache, "ls-remote", "--heads", "origin", ref)
	if err != nil || output == "" {
		return "", err
	}
	commit, resolved, ok := strings.Cut(output, "\t")
	if !ok || resolved != ref {
		return "", errors.New("could not verify remote branch")
	}
	return commit, nil
}

func (r Repository) deleteRemoteBranchAt(ctx context.Context, cache, ref, commit string) error {
	_, err := r.networkGit(ctx, time.Minute, cache, "push", "--force-with-lease="+ref+":"+commit, "origin", ":"+ref)
	return err
}
