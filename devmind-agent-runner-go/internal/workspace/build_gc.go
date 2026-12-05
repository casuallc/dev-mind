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

const buildExpiryReason = "DevMind build retention cleanup"

type buildWorktree struct {
	path                                 string
	detached, locked, expiring, prunable bool
}

func buildWorktrees(ctx context.Context, cache string) (map[string]buildWorktree, error) {
	out, err := git(ctx, cache, "worktree", "list", "--porcelain", "-z")
	if err != nil {
		return nil, err
	}
	registry := make(map[string]buildWorktree)
	for record := range strings.SplitSeq(out, "\x00\x00") {
		var info buildWorktree
		for field := range strings.SplitSeq(record, "\x00") {
			key, value, _ := strings.Cut(field, " ")
			switch key {
			case "worktree":
				info.path = value
			case "detached":
				info.detached = true
			case "locked":
				info.locked = true
				info.expiring = value == buildExpiryReason
			case "prunable":
				info.prunable = true
			}
		}
		if filepath.IsAbs(info.path) {
			registry[pathKey(info.path)] = info
		}
	}
	return registry, nil
}

// SweepBuilds reclaims registered detached builds under the managed root.
// The caller owns this workspace root exclusively for the runner lifetime.
func (m *Manager) SweepBuilds(ctx context.Context, maxAge time.Duration) (int, error) {
	if maxAge <= 0 {
		return 0, nil
	}
	cutoff := time.Now().Add(-maxAge)
	projects, err := fs.ReadDir(m.root.FS(), ".")
	if err != nil {
		return 0, err
	}
	var removed, failures int
	for _, project := range projects {
		if err := ctx.Err(); err != nil {
			return removed, err
		}
		name := project.Name()
		if !validComponent(name) || !project.IsDir() {
			continue
		}
		count, err := m.sweepProjectBuilds(ctx, name, cutoff)
		removed += count
		if err != nil {
			failures++
		}
	}
	if failures > 0 {
		return removed, errors.New("could not finish retention cleanup for some build workspaces")
	}
	return removed, nil
}

func (m *Manager) sweepProjectBuilds(ctx context.Context, name string, cutoff time.Time) (int, error) {
	project, err := OpenChildDirectory(m.root, name)
	if err != nil {
		return 0, err
	}
	defer project.Close()
	builds, err := OpenChildDirectory(project, "builds")
	if err != nil {
		return 0, errUnlessMissing(err)
	}
	defer builds.Close()
	cache, err := OpenChildDirectory(project, "main")
	if err != nil {
		return 0, errUnlessMissing(err)
	}
	defer cache.Close()
	meta, err := cache.Lstat(".git")
	if err != nil || !meta.IsDir() {
		return 0, errUnlessMissing(err)
	}
	unlock, err := m.lockCache(ctx, cache.Name())
	if err != nil {
		return 0, err
	}
	registry, err := buildWorktrees(ctx, cache.Name())
	unlock()
	if err != nil {
		return 0, err
	}
	removed := 0
	var sweepErr error
	for _, info := range registry {
		if err := ctx.Err(); err != nil {
			return removed, err
		}
		base := filepath.Base(info.path)
		if pathKey(filepath.Dir(info.path)) != pathKey(builds.Name()) || !validComponent(base) ||
			!info.detached || info.prunable || (info.locked && !info.expiring) {
			continue
		}
		deleted, err := m.expireBuild(ctx, cache.Name(), builds, base, cutoff, info.expiring)
		sweepErr = errors.Join(sweepErr, err)
		if deleted {
			removed++
		}
	}
	return removed, sweepErr
}

func (m *Manager) expireBuild(ctx context.Context, cache string, builds *os.Root, name string, cutoff time.Time, expiring bool) (bool, error) {
	path := filepath.Join(builds.Name(), name)
	lease := pathKey(path)
	if !m.acquire(lease) {
		return false, nil
	}
	defer m.active.Delete(lease)
	dir, err := OpenChildDirectory(builds, name)
	if err != nil {
		return false, errUnlessMissing(err)
	}
	stat, statErr := dir.Stat(".")
	meta, metaErr := dir.Lstat(".git")
	// Release directory handles before calling Git so Windows can remove the
	// worktree. The active lease and cache lock still cover the operation.
	dir.Close()
	if statErr != nil || metaErr != nil || !meta.Mode().IsRegular() || (!expiring && stat.ModTime().After(cutoff)) {
		return false, nil
	}
	unlock, err := m.lockCache(ctx, cache)
	if err != nil {
		return false, err
	}
	defer unlock()
	if !belongsToCache(ctx, cache, path) {
		return false, nil
	}
	head, err := git(ctx, path, "rev-parse", "--abbrev-ref", "HEAD")
	if err != nil || head != "HEAD" {
		return false, nil
	}
	if expiring {
		registry, err := buildWorktrees(ctx, cache)
		if err != nil || !registry[pathKey(path)].expiring {
			return false, err
		}
	} else {
		// Persist the expiration decision before Git removes any files. A
		// stopped sweep can retry without lending a partial build directory.
		if _, err := git(ctx, cache, "worktree", "lock", "--reason", buildExpiryReason, "--", path); err != nil {
			return false, err
		}
	}
	// Remove checkout contents through the rooted filesystem. On Windows,
	// Git can unregister a worktree containing a junction and leave files
	// behind. Keep the .git pointer so interrupted cleanup remains registered.
	if err := clearBuildFiles(ctx, builds, name, stat); err != nil {
		return false, err
	}
	if _, err := git(ctx, cache, "worktree", "remove", "--force", "--force", "--", path); err != nil {
		return false, err
	}
	if _, err := builds.Lstat(name); !errors.Is(err, os.ErrNotExist) {
		return false, errors.New("expired build directory is still present after Git removal")
	}
	return true, nil
}

func clearBuildFiles(ctx context.Context, builds *os.Root, name string, expected os.FileInfo) error {
	dir, err := OpenChildDirectory(builds, name)
	if err != nil {
		return err
	}
	defer dir.Close()
	info, err := dir.Stat(".")
	if err != nil || !os.SameFile(expected, info) {
		return errors.New("build directory changed before removal")
	}
	entries, err := fs.ReadDir(dir.FS(), ".")
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if err := ctx.Err(); err != nil {
			return err
		}
		if strings.EqualFold(entry.Name(), ".git") {
			continue
		}
		if err := dir.RemoveAll(entry.Name()); err != nil {
			return err
		}
	}
	return nil
}

func errUnlessMissing(err error) error {
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}
