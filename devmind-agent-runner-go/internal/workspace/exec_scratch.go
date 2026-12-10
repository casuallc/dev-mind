package workspace

import (
	"crypto/rand"
	"errors"
	"os"
	"path/filepath"
)

func (m *Manager) NewExecScratch() (*Directory, error) {
	const bucket = "_exec"
	if err := makeDirectory(m.root, bucket); err != nil {
		return nil, errors.New("could not open the execution scratch directory")
	}
	relative := filepath.Join(bucket, rand.Text())
	if err := m.root.Mkdir(relative, 0700); err != nil {
		return nil, errors.New("could not create execution scratch directory")
	}
	root, err := os.OpenRoot(filepath.Join(m.root.Name(), relative))
	if err != nil {
		_ = m.root.RemoveAll(relative)
		return nil, errors.New("could not open the execution scratch workspace")
	}
	return &Directory{Root: root, cleanup: func() error { return m.root.RemoveAll(relative) }}, nil
}
