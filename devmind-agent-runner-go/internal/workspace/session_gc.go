package workspace

import (
	"context"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const sessionExpiryReason = "DevMind session retention cleanup"

type SessionRetention struct {
	Sessions    time.Duration
	Worktrees   time.Duration
	WorklogRoot string
}

// SweepSessions collects expired session sandboxes and repository worktrees
// inside the managed root. Each candidate shares the lease used by launch.
func (m *Manager) SweepSessions(ctx context.Context, retention SessionRetention) (int, error) {
	if retention.Sessions <= 0 && retention.Worktrees <= 0 {
		return 0, nil
	}
	now := time.Now()
	var protected []string
	protect := func(path string) {
		if path == "" {
			return
		}
		protected = append(protected, path)
		if resolved, err := filepath.EvalSymlinks(path); err == nil {
			protected = append(protected, resolved)
		}
	}
	protect(retention.WorklogRoot)
	for _, path := range m.projects {
		protect(path)
	}
	m.worklogMu.Lock()
	if m.worklog != nil {
		protected = append(protected, m.worklog.Name())
	}
	m.worklogMu.Unlock()
	removed, incomplete := 0, false
	sweep := func(bucket, cacheOwner *os.Root, name string, maxAge time.Duration) {
		if ctx.Err() != nil {
			return
		}
		path := filepath.Join(bucket.Name(), name)
		resolved := ""
		if len(protected) != 0 {
			resolved, _ = filepath.EvalSymlinks(path)
		}
		for _, root := range protected {
			if pathsOverlap(path, root) || (resolved != "" && pathsOverlap(resolved, root)) {
				return
			}
		}
		deleted, err := m.expireSession(ctx, bucket, cacheOwner, name, now.Add(-maxAge))
		if deleted {
			removed++
		}
		incomplete = incomplete || err != nil
	}
	if retention.Sessions > 0 {
		for _, name := range []string{"_chat", "_session"} {
			withReconcileDir(m.root, name, func(bucket *os.Root) {
				workspaceChildren(ctx, bucket, validComponent, func(id string) {
					sweep(bucket, nil, id, retention.Sessions)
				})
			})
		}
	}
	reconcileChildren(ctx, m.root, validComponent, func(project *os.Root) {
		if retention.Sessions > 0 {
			withReconcileDir(project, "sessions", func(bucket *os.Root) {
				workspaceChildren(ctx, bucket, validComponent, func(id string) {
					sweep(bucket, project, id, retention.Sessions)
				})
			})
		}
		if retention.Worktrees > 0 {
			reconcileChildren(ctx, project, validComponent, func(owner *os.Root) {
				withReconcileDir(owner, "worktrees", func(bucket *os.Root) {
					workspaceChildren(ctx, bucket, validComponent, func(key string) {
						sweep(bucket, owner, key, retention.Worktrees)
					})
				})
			})
		}
	})
	if err := ctx.Err(); err != nil {
		return removed, err
	}
	if incomplete {
		return removed, errors.New("could not finish retention cleanup for some session workspaces")
	}
	return removed, nil
}

func pathsOverlap(a, b string) bool {
	a, b = pathKey(a), pathKey(b)
	inside := func(base, path string) bool {
		rel, err := filepath.Rel(base, path)
		return err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator))
	}
	return inside(a, b) || inside(b, a)
}

func (m *Manager) expireSession(ctx context.Context, bucket, cacheOwner *os.Root, name string, cutoff time.Time) (bool, error) {
	lease := pathKey(filepath.Join(bucket.Name(), name))
	if !m.acquire(lease) {
		return false, nil
	}
	defer m.active.Delete(lease)
	dir, err := OpenChildDirectory(bucket, name)
	if err != nil {
		return false, errUnlessMissing(err)
	}
	info, err := dir.Stat(".")
	idle := CheckSessionRecord(dir) == nil
	dir.Close()
	if err != nil || !idle || info.ModTime().After(cutoff) {
		return false, err
	}
	if cacheOwner == nil {
		if err := ctx.Err(); err != nil {
			return false, err
		}
		err = bucket.RemoveAll(name)
		return err == nil, err
	}
	return m.expireSessionWorktrees(ctx, bucket, cacheOwner, name, info)
}

type sessionLeaf struct {
	name, cache, path string
	info              os.FileInfo
}

func sessionLeaves(bucket *os.Root, name string) ([]sessionLeaf, bool, error) {
	dir, err := OpenChildDirectory(bucket, name)
	if err != nil {
		return nil, false, err
	}
	defer dir.Close()
	if meta, err := dir.Lstat(".git"); err == nil {
		info, err := dir.Stat(".")
		if err != nil || !meta.Mode().IsRegular() {
			return nil, false, err
		}
		return []sessionLeaf{{name, "main", dir.Name(), info}}, false, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, false, err
	}
	entries, err := fs.ReadDir(dir.FS(), ".")
	if err != nil {
		return nil, false, err
	}
	leaves := make([]sessionLeaf, 0, len(entries))
	for _, entry := range entries {
		repo := entry.Name()
		if !entry.IsDir() || !validComponent(repo) {
			return nil, false, nil
		}
		leaf, err := OpenChildDirectory(dir, repo)
		if err != nil {
			return nil, false, err
		}
		meta, metaErr := leaf.Lstat(".git")
		info, statErr := leaf.Stat(".")
		idle := CheckSessionRecord(leaf) == nil
		leaf.Close()
		if metaErr != nil || statErr != nil || !meta.Mode().IsRegular() || !idle {
			return nil, false, nil
		}
		leaves = append(leaves, sessionLeaf{repo, filepath.Join(repo, "main"), filepath.Join(dir.Name(), repo), info})
	}
	return leaves, true, nil
}

func (m *Manager) expireSessionWorktrees(ctx context.Context, bucket, owner *os.Root, name string, expected os.FileInfo) (bool, error) {
	leaves, aggregate, err := sessionLeaves(bucket, name)
	if err != nil || (!aggregate && len(leaves) == 0) {
		return false, err
	}
	if !aggregate && !os.SameFile(expected, leaves[0].info) {
		return false, errors.New("session worktree changed before retention cleanup")
	}
	// ReadDir returns names sorted lexically, which orders the cache locks.
	// Keep them until all leaves have been verified and removal has finished.
	lockedCaches := make(map[string]struct{}, len(leaves))
	for _, leaf := range leaves {
		if existingDirectories(owner, filepath.Join(leaf.cache, ".git")) != nil {
			return false, nil
		}
		cache := filepath.Join(owner.Name(), leaf.cache)
		key := pathKey(cache)
		if _, duplicate := lockedCaches[key]; duplicate {
			return false, errors.New("session worktrees share a cache path")
		}
		lockedCaches[key] = struct{}{}
		unlock, err := m.lockCache(ctx, cache)
		if err != nil {
			return false, err
		}
		defer unlock()
	}
	type safeLeaf struct {
		sessionLeaf
		branch   string
		expiring bool
	}
	verified := make([]safeLeaf, 0, len(leaves))
	for _, leaf := range leaves {
		leaf.cache = filepath.Join(owner.Name(), leaf.cache)
		branch, expiring := verifySessionLeaf(ctx, leaf)
		if branch == "" {
			return false, nil
		}
		verified = append(verified, safeLeaf{leaf, branch, expiring})
	}
	for _, leaf := range verified {
		if !leaf.expiring {
			if _, err := git(ctx, leaf.cache, "worktree", "lock", "--reason", sessionExpiryReason, "--", leaf.path); err != nil {
				return false, err
			}
		}
	}
	parent := bucket
	if aggregate {
		parent, err = OpenChildDirectory(bucket, name)
		if err != nil {
			return false, err
		}
		defer func() {
			if parent != nil {
				parent.Close()
			}
		}()
		info, err := parent.Stat(".")
		if err != nil || !os.SameFile(expected, info) {
			return false, errors.New("session directory changed before retention cleanup")
		}
	}
	for _, leaf := range verified {
		if err := removeExpiredWorktree(ctx, leaf.cache, parent, leaf.name, leaf.info); err != nil {
			// Retry the partially removed workspace on the next sweep.
			_ = parent.Chtimes(leaf.name, leaf.info.ModTime(), leaf.info.ModTime())
			if aggregate {
				_ = parent.Chtimes(".", expected.ModTime(), expected.ModTime())
			}
			return false, err
		}
		if _, err := git(ctx, leaf.cache, "branch", "-D", "--", leaf.branch); err != nil {
			if aggregate {
				_ = parent.Chtimes(".", expected.ModTime(), expected.ModTime())
			}
			return false, err
		}
	}
	if aggregate {
		parent.Close()
		parent = nil
		if err := bucket.Remove(name); err != nil {
			return false, err
		}
	}
	return true, nil
}

func verifySessionLeaf(ctx context.Context, leaf sessionLeaf) (branch string, expiring bool) {
	if !belongsToCache(ctx, leaf.cache, leaf.path) {
		return "", false
	}
	registry, err := registeredWorktrees(ctx, leaf.cache)
	entry := registry[pathKey(leaf.path)]
	expiring = entry.lockReason == sessionExpiryReason
	if err != nil || entry.path == "" || entry.detached || entry.prunable || (entry.locked && !expiring) {
		return "", false
	}
	ref, err := git(ctx, leaf.path, "symbolic-ref", "--quiet", "HEAD")
	branch, ok := strings.CutPrefix(ref, "refs/heads/feature/")
	if err != nil || !ok || branch == "" {
		return "", false
	}
	if !cleanSessionLeaf(ctx, leaf.path, expiring) {
		return "", false
	}
	local, err := git(ctx, leaf.path, "rev-parse", "--verify", "HEAD^{commit}")
	if err != nil || local == "" {
		return "", false
	}
	remoteCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	// A stale remote-tracking ref or mere existence of a branch cannot prove
	// that its current remote tip contains the local session commits.
	remote, err := (Repository{}).remoteBranchTip(remoteCtx, leaf.cache, ref)
	if err != nil || !buildCommit.MatchString(remote) {
		return "", false
	}
	if remote != local {
		if _, err := git(ctx, leaf.cache, "merge-base", "--is-ancestor", local, remote); err != nil {
			return "", false
		}
	}
	return "feature/" + branch, expiring
}

func cleanSessionLeaf(ctx context.Context, dir string, expiring bool) bool {
	status, err := readGit(ctx, time.Minute, dir, nil, "--no-optional-locks", "status", "--porcelain", "-z",
		"--untracked-files=all", "--ignored=matching", "--ignore-submodules=none")
	if err != nil {
		return false
	}
	for entry := range strings.SplitSeq(status, "\x00") {
		if entry == "" {
			continue
		}
		if expiring && strings.HasPrefix(entry, " D ") {
			continue
		}
		ignored, ok := strings.CutPrefix(entry, "!! ")
		if !ok {
			return false
		}
		ignored = strings.TrimSuffix(ignored, "/")
		switch ignored {
		case "CLAUDE.local.md", ".devmind", ".claude/settings.local.json", ".claude/skills":
			continue
		}
		if !strings.HasPrefix(ignored, ".devmind/") && !strings.HasPrefix(ignored, ".claude/skills/") {
			return false
		}
	}
	return true
}
