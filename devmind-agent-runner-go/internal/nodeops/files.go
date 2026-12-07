package nodeops

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
	"unicode"

	"devmind-agent-runner-go/internal/workspace"
)

const (
	fileDepthLimit = 32
	fileListLimit  = 1000
	fileTextLimit  = 512 << 10
)

type FileRequest struct {
	Op, Root, Path string
	Roots          []string
	Content        *string
}

type fileEntry struct {
	Name  string `json:"name"`
	Dir   bool   `json:"dir"`
	Size  *int64 `json:"size,omitempty"`
	Mtime string `json:"mtime,omitempty"`
}

func FileOperation(ctx context.Context, req FileRequest) (map[string]any, error) {
	root, err := openFileRoot(req.Root, req.Roots)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	switch req.Op {
	case "list":
		return listFiles(ctx, root, req.Path)
	case "read", "write":
		parent, name, err := openFileParent(root, req.Path)
		if err != nil {
			return nil, err
		}
		defer parent.Close()
		if req.Op == "read" {
			return readTextFile(parent, name)
		}
		return writeTextFile(ctx, parent, name, req.Content)
	default:
		return nil, errors.New("file operation is unavailable on this runner")
	}
}

func normalizeFileRoot(value string) string {
	value = strings.ReplaceAll(strings.TrimSpace(value), `\`, "/")
	if len(value) > 1 {
		value = strings.TrimRight(value, "/")
		if value == "" {
			value = "/"
		}
	}
	if len(value) >= 2 && value[1] == ':' {
		value = strings.ToLower(value[:1]) + value[1:]
	}
	return value
}

func openFileRoot(requested string, allowed []string) (*os.Root, error) {
	name := normalizeFileRoot(requested)
	if name == "" || len(allowed) > 16 {
		return nil, errors.New("invalid file root or root allowlist")
	}
	for _, entry := range allowed {
		entry = strings.TrimSpace(entry)
		if normalizeFileRoot(entry) != name {
			continue
		}
		if !filepath.IsAbs(entry) || strings.IndexFunc(entry, unicode.IsControl) >= 0 {
			return nil, errors.New("file root must name an absolute node directory")
		}
		root, err := os.OpenRoot(entry)
		if err != nil {
			return nil, errors.New("approved file root is unavailable")
		}
		return root, nil
	}
	return nil, errors.New("file root is outside the node allowlist")
}

func openFileParent(root *os.Root, name string) (*os.Root, string, error) {
	name = strings.ReplaceAll(name, `\`, "/")
	if strings.HasPrefix(name, "/") || strings.IndexFunc(name, unicode.IsControl) >= 0 {
		return nil, "", errors.New("file path must be relative to the approved root")
	}
	parent, base := "", name
	if cut := strings.LastIndexByte(name, '/'); cut >= 0 {
		parent, base = name[:cut], name[cut+1:]
	}
	if base == "" || base == "." || base == ".." || strings.EqualFold(base, ".git") ||
		strings.HasSuffix(base, ".") || strings.HasSuffix(base, " ") || strings.ContainsRune(base, ':') || !filepath.IsLocal(base) {
		return nil, "", errors.New("invalid node file name")
	}
	dir, err := workspace.OpenChildDirectoryDepth(root, parent, fileDepthLimit-1)
	return dir, base, err
}

func listFiles(ctx context.Context, root *os.Root, name string) (map[string]any, error) {
	if strings.IndexFunc(name, unicode.IsControl) >= 0 {
		return nil, errors.New("invalid node directory name")
	}
	dir, err := workspace.OpenChildDirectoryDepth(root, name, fileDepthLimit)
	if err != nil {
		return nil, err
	}
	defer dir.Close()
	children, err := dir.Open(".")
	if err != nil {
		return nil, errors.New("could not open node directory")
	}
	defer children.Close()
	result := make([]fileEntry, 0)
	truncated := false
	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		entries, readErr := children.ReadDir(128)
		for _, entry := range entries {
			if strings.EqualFold(entry.Name(), ".git") || entry.Type()&os.ModeSymlink != 0 {
				continue
			}
			item := fileEntry{Name: entry.Name(), Dir: entry.IsDir()}
			if info, err := entry.Info(); err == nil {
				item.Mtime = info.ModTime().UTC().Format(time.RFC3339Nano)
				if !item.Dir {
					size := info.Size()
					item.Size = &size
				}
			}
			result = append(result, item)
		}
		if len(result) > fileListLimit || errors.Is(readErr, io.EOF) {
			sort.Slice(result, func(i, j int) bool { return fileEntryLess(result[i], result[j]) })
			if len(result) > fileListLimit {
				truncated = true
				result = result[:fileListLimit]
			}
		}
		if errors.Is(readErr, io.EOF) {
			return map[string]any{"entries": result, "truncated": truncated}, nil
		}
		if readErr != nil {
			return nil, errors.New("could not read node directory")
		}
	}
}

func fileEntryLess(a, b fileEntry) bool {
	if a.Dir != b.Dir {
		return a.Dir
	}
	left, right := strings.ToLower(a.Name), strings.ToLower(b.Name)
	if left == right {
		return a.Name < b.Name
	}
	return left < right
}

func readTextFile(parent *os.Root, name string) (map[string]any, error) {
	file, err := workspace.OpenRegularFile(parent, name)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, fileTextLimit+1))
	if err != nil {
		return nil, errors.New("could not read node text file")
	}
	if len(data) > fileTextLimit || bytes.IndexByte(data[:min(len(data), 8192)], 0) >= 0 {
		return nil, errors.New("node file is too large or binary for text preview")
	}
	return map[string]any{"content": strings.ToValidUTF8(string(data), "\uFFFD"), "size": len(data)}, nil
}

func writeTextFile(ctx context.Context, parent *os.Root, name string, content *string) (map[string]any, error) {
	if content == nil || len(*content) > fileTextLimit {
		return nil, errors.New("missing or oversized node text content")
	}
	info, err := parent.Lstat(name)
	if err == nil && !info.Mode().IsRegular() || err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, errors.New("node text target is not a regular file")
	}
	tmp := ".file-write-" + rand.Text()
	file, err := parent.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return nil, errors.New("could not stage node text file")
	}
	defer parent.Remove(tmp)
	_, err = io.WriteString(file, *content)
	if errors.Join(err, file.Close()) != nil {
		return nil, errors.New("could not write node text file")
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if err := parent.Rename(tmp, name); err != nil {
		return nil, errors.New("could not publish node text file")
	}
	return map[string]any{"size": len(*content)}, nil
}
