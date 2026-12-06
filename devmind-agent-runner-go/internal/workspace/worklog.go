package workspace

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
)

func ValidWorklogOwner(owner string) bool {
	return workspaceID.MatchString(owner) && !strings.EqualFold(owner, ".git") &&
		filepath.IsLocal(owner) && !strings.HasSuffix(owner, ".")
}

func (m *Manager) OpenWorklog(path, owner string) (*Directory, error) {
	if !ValidWorklogOwner(owner) {
		return nil, errors.New("invalid worklog workspace owner")
	}
	base, err := m.openWorklogRoot(path)
	if err != nil {
		return nil, err
	}
	resolved, err := filepath.EvalSymlinks(base.Name())
	if err != nil {
		return nil, errors.New("could not resolve worklog root")
	}
	lease := pathKey(filepath.Join(resolved, owner))
	if !m.acquire(lease) {
		return nil, errors.New("worklog workspace already has an active session")
	}
	drop := sync.OnceValue(func() error {
		m.active.Delete(lease)
		return nil
	})
	opened := false
	defer func() {
		if !opened {
			_ = drop()
		}
	}()
	if err := makeDirectory(base, owner); err != nil {
		return nil, errors.New("could not create worklog draft directory")
	}
	root, err := openViewDir(base, owner)
	if err != nil {
		return nil, errors.New("could not open worklog draft directory")
	}
	if err := writeWorklogSkeleton(root); err != nil {
		root.Close()
		return nil, errors.New("could not prepare worklog draft directory")
	}
	opened = true
	return &Directory{Root: root, cleanup: drop}, nil
}

func (m *Manager) openWorklogRoot(path string) (*os.Root, error) {
	m.worklogMu.Lock()
	defer m.worklogMu.Unlock()
	if m.worklog != nil {
		return m.worklog, nil
	}
	if path == "" {
		home, err := os.UserHomeDir()
		if err != nil {
			return nil, errors.New("could not locate the home directory for worklog drafts")
		}
		path = filepath.Join(home, "worklog")
	}
	if err := os.MkdirAll(path, 0700); err != nil {
		return nil, errors.New("could not create worklog root")
	}
	root, err := os.OpenRoot(path)
	if err != nil {
		return nil, errors.New("could not open worklog root")
	}
	m.worklog = root
	return root, nil
}

func writeWorklogSkeleton(root *os.Root) error {
	const readme = "# 工作日志空间\n\n" +
		"此目录保存草稿。将成稿写入 `.devmind/output/` 可回传管控台，远端备份由服务端执行。\n\n" +
		"- `daily/yyyy-MM-dd.md` 日报\n- `weekly/yyyy-Www.md` ISO 周报\n" +
		"- `entries/yyyy-MM-dd.md` 工时条目，按 worklog skill 的注释格式分隔\n"
	if err := writeNew(root, "README.md", readme); err != nil {
		return err
	}
	if err := writeNew(root, ".gitignore", "# DevMind runner\nCLAUDE.local.md\nCLAUDE.md\n.claude/\n.devmind/\n"); err != nil {
		return err
	}
	for _, name := range []string{"daily", "weekly", "entries"} {
		if err := makeDirectory(root, name); err != nil {
			return err
		}
		if err := writeNew(root, filepath.Join(name, ".gitkeep"), ""); err != nil {
			return err
		}
	}
	return nil
}

func writeNew(root *os.Root, name, content string) error {
	file, err := root.OpenFile(name, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if errors.Is(err, os.ErrExist) {
		return nil
	}
	if err != nil {
		return err
	}
	_, writeErr := file.WriteString(content)
	return errors.Join(writeErr, file.Close())
}
