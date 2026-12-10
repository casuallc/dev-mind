package workspace

import (
	"bytes"
	"context"
	"errors"
	"io"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
)

const (
	treeLimit = 500
	fileLimit = 256 << 10
)

var errWorkspaceUnavailable = errors.New("session workspace is unavailable")

// View remembers the directory's identity so a query for a finished session
// cannot accidentally read a different worktree later created at that path.
type View struct {
	base     *os.Root
	relative string
	identity os.FileInfo
}

func (v *View) MatchesRepository(project, owner, key string) bool {
	return pathKey(v.relative) == pathKey(filepath.Join(project, owner, worktreePath(key)))
}

func (m *Manager) Observe(root *os.Root) (*View, error) {
	if view, err := observeBelow(m.root, root); err == nil {
		return view, nil
	}
	m.worklogMu.Lock()
	defer m.worklogMu.Unlock()
	if m.worklog == nil {
		return nil, errWorkspaceUnavailable
	}
	return observeBelow(m.worklog, root)
}

// ObservePath pins a view to an existing directory below the managed root,
// given its absolute path. CAP-115 reloads persisted terminal workspace
// bindings through this entry point.
func (m *Manager) ObservePath(absolute string) (*View, error) {
	if !filepath.IsAbs(absolute) {
		return nil, errWorkspaceUnavailable
	}
	resolved, err := filepath.EvalSymlinks(absolute)
	if err != nil {
		return nil, errWorkspaceUnavailable
	}
	base, err := filepath.EvalSymlinks(m.root.Name())
	if err != nil {
		return nil, errWorkspaceUnavailable
	}
	rel, err := filepath.Rel(base, resolved)
	if err != nil || !filepath.IsLocal(rel) {
		return nil, errWorkspaceUnavailable
	}
	root, err := m.root.OpenRoot(rel)
	if err != nil {
		return nil, errWorkspaceUnavailable
	}
	defer root.Close()
	identity, err := root.Stat(".")
	if err != nil {
		return nil, errWorkspaceUnavailable
	}
	actual, err := os.Stat(resolved)
	if err != nil || !os.SameFile(identity, actual) {
		return nil, errWorkspaceUnavailable
	}
	return &View{base: m.root, relative: rel, identity: identity}, nil
}

func observeBelow(base, root *os.Root) (*View, error) {
	rel, err := filepath.Rel(base.Name(), root.Name())
	if err != nil || !filepath.IsLocal(rel) || rel == "." {
		return nil, errWorkspaceUnavailable
	}
	identity, err := root.Stat(".")
	if err != nil {
		return nil, errWorkspaceUnavailable
	}
	return &View{base: base, relative: rel, identity: identity}, nil
}

func (v *View) open() (*os.Root, error) {
	root, err := os.OpenRoot(filepath.Join(v.base.Name(), v.relative))
	if err != nil {
		return nil, errWorkspaceUnavailable
	}
	info, err := root.Stat(".")
	if err != nil || !os.SameFile(info, v.identity) {
		root.Close()
		return nil, errWorkspaceUnavailable
	}
	return root, nil
}

// OpenDirectory opens this view only while it still identifies the original workspace.
func (v *View) OpenDirectory() (*os.Root, error) { return v.open() }

func (v *View) Query(ctx context.Context, action, repo, name string) (any, error) {
	root, err := v.open()
	if err != nil {
		return nil, err
	}
	defer root.Close()
	switch action {
	case "tree":
		return viewTree(ctx, root, name)
	case "file":
		return viewFile(root, name)
	case "diff":
		return viewDiff(ctx, root, repo, name)
	case "status":
		return collectSnapshot(ctx, root)
	default:
		return nil, errors.New("unknown workspace query action")
	}
}

func viewPath(name string, rootAllowed bool) (string, error) {
	return limitedViewPath(name, rootAllowed, 8)
}

func limitedViewPath(name string, rootAllowed bool, maxDepth int) (string, error) {
	if rootAllowed && (name == "" || name == "/" || name == ".") {
		return ".", nil
	}
	name = strings.ReplaceAll(name, `\`, "/")
	parts := strings.Split(name, "/")
	if len(parts) > maxDepth {
		return "", errors.New("workspace path exceeds depth limit")
	}
	for _, part := range parts {
		if part == "" || part == "." || part == ".." || strings.HasSuffix(part, ".") ||
			strings.HasSuffix(part, " ") || strings.EqualFold(part, ".git") ||
			strings.ContainsAny(part, ":\x00") || !filepath.IsLocal(part) {
			return "", errors.New("invalid workspace relative path")
		}
	}
	return name, nil
}

// openViewDir traverses and verifies each component without following links.
func openViewDir(root *os.Root, name string) (*os.Root, error) {
	current, err := root.OpenRoot(".")
	if err != nil {
		return nil, errWorkspaceUnavailable
	}
	var parts []string
	if name != "." {
		parts = strings.Split(name, "/")
	}
	for _, part := range parts {
		info, err := current.Lstat(part)
		if err != nil || !info.IsDir() || isGitMetadata(current, info) {
			current.Close()
			if errors.Is(err, os.ErrNotExist) {
				return nil, os.ErrNotExist
			}
			return nil, errors.New("workspace directory is unavailable")
		}
		next, err := current.OpenRoot(part)
		current.Close()
		if err != nil {
			return nil, errors.New("workspace directory is unavailable")
		}
		opened, err := next.Stat(".")
		if err != nil || !os.SameFile(info, opened) {
			next.Close()
			return nil, errors.New("workspace directory changed during lookup")
		}
		current = next
	}
	// Git and child processes need an absolute cwd. Nested os.Root.Name values
	// are relative to their parent, so reopen the verified path from the base
	// root's absolute name and confirm it still denotes the traversed directory.
	absolute := root.Name()
	if name != "." {
		absolute = filepath.Join(absolute, filepath.FromSlash(name))
	}
	result, err := os.OpenRoot(absolute)
	if err != nil {
		current.Close()
		return nil, errWorkspaceUnavailable
	}
	original, originalErr := current.Stat(".")
	opened, openedErr := result.Stat(".")
	current.Close()
	if originalErr != nil || openedErr != nil || !os.SameFile(original, opened) {
		result.Close()
		return nil, errWorkspaceUnavailable
	}
	return result, nil
}

// OpenChildDirectory opens a relative directory under root without following links.
func OpenChildDirectory(root *os.Root, name string) (*os.Root, error) {
	return OpenChildDirectoryDepth(root, name, 8)
}

// OpenChildDirectoryDepth supports a caller's protocol-specific directory depth limit.
func OpenChildDirectoryDepth(root *os.Root, name string, maxDepth int) (*os.Root, error) {
	rel, err := limitedViewPath(name, true, maxDepth)
	if err != nil {
		return nil, err
	}
	return openViewDir(root, rel)
}

func isGitMetadata(root *os.Root, info os.FileInfo) bool {
	git, err := root.Lstat(".git")
	return err == nil && os.SameFile(git, info)
}

type treeEntry struct {
	Name string `json:"name"`
	Path string `json:"path"`
	Dir  bool   `json:"dir"`
	Size *int64 `json:"size,omitempty"`
}

type treeResult struct {
	Entries   []treeEntry `json:"entries"`
	Truncated bool        `json:"truncated"`
}

func viewTree(ctx context.Context, root *os.Root, name string) (treeResult, error) {
	rel, err := viewPath(name, true)
	if err != nil {
		return treeResult{}, err
	}
	dir, err := openViewDir(root, rel)
	if err != nil {
		return treeResult{}, err
	}
	defer dir.Close()
	file, err := dir.Open(".")
	if err != nil {
		return treeResult{}, errors.New("could not list workspace directory")
	}
	defer file.Close()
	result := treeResult{Entries: make([]treeEntry, 0)}
	for {
		if err := ctx.Err(); err != nil {
			return treeResult{}, err
		}
		entries, err := file.ReadDir(128)
		for _, item := range entries {
			if strings.EqualFold(item.Name(), ".git") || item.Type()&os.ModeSymlink != 0 {
				continue
			}
			row := treeEntry{Name: item.Name(), Path: path.Join(rel, item.Name()), Dir: item.IsDir()}
			if !row.Dir {
				if info, err := item.Info(); err == nil && info.Mode().IsRegular() {
					size := info.Size()
					row.Size = &size
				}
			}
			result.Entries = append(result.Entries, row)
		}
		sort.Slice(result.Entries, func(i, j int) bool {
			a, b := result.Entries[i], result.Entries[j]
			if a.Dir != b.Dir {
				return a.Dir
			}
			if lowerA, lowerB := strings.ToLower(a.Name), strings.ToLower(b.Name); lowerA != lowerB {
				return lowerA < lowerB
			}
			return a.Name < b.Name
		})
		if len(result.Entries) > treeLimit {
			result.Entries = result.Entries[:treeLimit]
			result.Truncated = true
		}
		if errors.Is(err, io.EOF) {
			return result, nil
		}
		if err != nil {
			return treeResult{}, errors.New("could not list workspace directory")
		}
	}
}

type fileResult struct {
	Content string `json:"content"`
	Size    int    `json:"size"`
}

func viewFile(root *os.Root, name string) (fileResult, error) {
	rel, err := viewPath(name, false)
	if err != nil {
		return fileResult{}, err
	}
	dir, err := openViewDir(root, path.Dir(rel))
	if err != nil {
		return fileResult{}, err
	}
	defer dir.Close()
	file, err := OpenRegularFile(dir, path.Base(rel))
	if err != nil {
		return fileResult{}, err
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, fileLimit+1))
	if err != nil {
		return fileResult{}, errors.New("could not read workspace file")
	}
	if len(data) > fileLimit {
		return fileResult{}, errors.New("file exceeds the 256 KiB preview limit")
	}
	if bytes.IndexByte(data[:min(len(data), 8192)], 0) >= 0 {
		return fileResult{}, errors.New("binary files cannot be previewed")
	}
	return fileResult{Content: string(data), Size: len(data)}, nil
}

// OpenRegularFile opens an immediate child without following symbolic links.
func OpenRegularFile(dir *os.Root, name string) (*os.File, error) {
	base, err := viewPath(name, false)
	if err != nil || strings.Contains(base, "/") {
		return nil, errors.New("invalid workspace file name")
	}
	info, err := dir.Lstat(base)
	if err != nil || !info.Mode().IsRegular() || isGitMetadata(dir, info) {
		return nil, errors.New("workspace path is not a regular file")
	}
	file, err := dir.OpenFile(base, os.O_RDONLY|previewOpenFlags, 0)
	if err != nil {
		return nil, errors.New("could not open workspace file")
	}
	opened, err := file.Stat()
	if err != nil || !os.SameFile(info, opened) {
		file.Close()
		return nil, errors.New("workspace file changed during lookup")
	}
	return file, nil
}
