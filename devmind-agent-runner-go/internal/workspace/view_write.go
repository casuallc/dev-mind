package workspace

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"os"
	"path"
	"strings"
)

// FileWriteCap bounds one terminal-workspace direct write (CAP-115 M2,
// mirrors the Java runner's FILE_WRITE_CAP_BYTES).
const FileWriteCap = 256 << 10

// WriteFile replaces one regular file inside the viewed workspace and returns
// the workspace-relative POSIX path plus the SHA-256 of the written content.
// A nonblank expectedSHA is an optimistic lock: a missing file reports a
// conflict with an empty current SHA, a mismatch reports the current SHA;
// neither writes. Parent directories are created; symbolic links and .git
// components are rejected everywhere along the path.
func (v *View) WriteFile(name string, content []byte, expectedSHA string) (string, string, bool, error) {
	rel, err := viewPath(name, false)
	if err != nil {
		return "", "", false, err
	}
	if len(content) > FileWriteCap {
		return "", "", false, errors.New("file exceeds the 256 KiB direct-write limit")
	}
	root, err := v.open()
	if err != nil {
		return "", "", false, err
	}
	defer root.Close()
	dir, err := openOrCreateViewDir(root, path.Dir(rel))
	if err != nil {
		return "", "", false, err
	}
	defer dir.Close()
	base := path.Base(rel)
	info, statErr := dir.Lstat(base)
	exists := statErr == nil
	if exists && !info.Mode().IsRegular() {
		return "", "", false, errors.New("workspace path is not a regular file")
	}
	if expectedSHA != "" {
		if !exists {
			return "", "", true, nil
		}
		current, err := dir.ReadFile(base)
		if err != nil {
			return "", "", false, errors.New("could not read the workspace file")
		}
		if sum := sha256Hex(current); !strings.EqualFold(sum, expectedSHA) {
			return "", sum, true, nil
		}
	}
	if err := dir.WriteFile(base, content, 0600); err != nil {
		return "", "", false, errors.New("could not write the workspace file")
	}
	return rel, sha256Hex(content), false, nil
}

func sha256Hex(content []byte) string {
	sum := sha256.Sum256(content)
	return hex.EncodeToString(sum[:])
}

// openOrCreateViewDir opens a relative directory, creating missing components.
// Like openViewDir it rejects symbolic links and .git metadata at every level.
func openOrCreateViewDir(root *os.Root, name string) (*os.Root, error) {
	current, err := root.OpenRoot(".")
	if err != nil {
		return nil, errWorkspaceUnavailable
	}
	if name == "." {
		return current, nil
	}
	for _, part := range strings.Split(name, "/") {
		info, err := current.Lstat(part)
		if errors.Is(err, os.ErrNotExist) {
			if err := current.Mkdir(part, 0700); err != nil {
				current.Close()
				return nil, errors.New("could not create the workspace directory")
			}
			info, err = current.Lstat(part)
		}
		if err != nil || !info.IsDir() || isGitMetadata(current, info) {
			current.Close()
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
	return current, nil
}
