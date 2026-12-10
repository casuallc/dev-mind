package workspace

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"sync"
)

var sessionID = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,100}$`)

func ValidSessionID(id string) bool {
	return sessionID.MatchString(id) && filepath.IsLocal(id)
}

type Manager struct {
	root      *os.Root
	projects  map[string]string
	active    sync.Map
	caches    sync.Map
	worklogMu sync.Mutex
	worklog   *os.Root
}

func Open(path string, projects map[string]string) (*Manager, error) {
	if err := os.MkdirAll(path, 0700); err != nil {
		return nil, fmt.Errorf("create runner workspace root: %w", err)
	}
	absolute, err := filepath.Abs(path)
	if err != nil {
		return nil, fmt.Errorf("resolve runner workspace root: %w", err)
	}
	root, err := os.OpenRoot(absolute)
	if err != nil {
		return nil, fmt.Errorf("open runner workspace root: %w", err)
	}
	return &Manager{root: root, projects: projects}, nil
}

func (m *Manager) Close() error {
	m.worklogMu.Lock()
	defer m.worklogMu.Unlock()
	var worklogErr error
	if m.worklog != nil {
		worklogErr = m.worklog.Close()
	}
	return errors.Join(m.root.Close(), worklogErr)
}

func (m *Manager) OpenChat(id string) (*Directory, error) {
	return m.openSandbox("_chat", id)
}

func (m *Manager) OpenProject(projectID, id string) (*Directory, error) {
	if path, ok := m.projects[projectID]; ok {
		resolved, err := filepath.EvalSymlinks(path)
		if err != nil {
			return nil, errors.New("configured project directory is unavailable")
		}
		root, err := os.OpenRoot(resolved)
		if err != nil {
			return nil, errors.New("configured project directory is unavailable")
		}
		key := pathKey(resolved)
		if !m.acquire(key) {
			root.Close()
			return nil, errors.New("configured project directory is in use")
		}
		return &Directory{Root: root, cleanup: func() error {
			m.active.Delete(key)
			return nil
		}}, nil
	}
	return m.openSandbox("_session", id)
}

func (m *Manager) openSandbox(bucket, id string) (*Directory, error) {
	if !ValidSessionID(id) {
		return nil, errors.New("invalid session identifier")
	}
	if err := makeDirectory(m.root, bucket); err != nil {
		return nil, errors.New("could not create the workspace bucket")
	}
	target := filepath.Join(bucket, id)
	lease := pathKey(filepath.Join(m.root.Name(), target))
	if !m.acquire(lease) {
		return nil, errors.New("session workspace is already in use")
	}
	if err := m.root.Mkdir(target, 0700); err != nil {
		m.active.Delete(lease)
		return nil, errors.New("could not create the session workspace (it may already exist)")
	}
	root, err := os.OpenRoot(filepath.Join(m.root.Name(), target))
	if err != nil {
		_ = m.root.RemoveAll(target)
		m.active.Delete(lease)
		return nil, errors.New("could not open the session workspace")
	}
	cleanup := sync.OnceValue(func() error {
		defer m.active.Delete(lease)
		return m.root.RemoveAll(target)
	})
	return &Directory{Root: root, TrackSession: true, cleanup: cleanup}, nil
}

func (m *Manager) acquire(key string) bool {
	_, busy := m.active.LoadOrStore(key, struct{}{})
	return !busy
}

func pathKey(path string) string {
	path = filepath.Clean(path)
	if runtime.GOOS == "windows" {
		return strings.ToLower(path)
	}
	return path
}

type Directory struct {
	Root         *os.Root
	TrackSession bool
	beforeClose  func() error
	cleanup      func() error
}

func (d *Directory) Close() error {
	var err error
	if d.beforeClose != nil {
		err = d.beforeClose()
	}
	err = errors.Join(err, d.Root.Close())
	if d.cleanup != nil {
		err = errors.Join(err, d.cleanup())
	}
	return err
}
