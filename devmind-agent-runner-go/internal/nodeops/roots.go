package nodeops

import (
	"errors"
	"os"
	"path/filepath"
)

func openClassify(workspaceRoot string) (*os.Root, error) {
	abs, err := filepath.Abs(workspaceRoot)
	if err != nil {
		return nil, errors.New("could not resolve node workspace root")
	}
	workspace, err := os.OpenRoot(abs)
	if err != nil {
		return nil, errors.New("could not open node workspace root")
	}
	defer workspace.Close()
	return openDirectory(workspace, "classify")
}

func openDirectory(root *os.Root, name string) (*os.Root, error) {
	if err := root.Mkdir(name, 0700); err != nil && !errors.Is(err, os.ErrExist) {
		return nil, errors.New("could not create classification directory")
	}
	return openExistingDirectory(root, name)
}

func openExistingDirectory(root *os.Root, name string) (*os.Root, error) {
	info, err := root.Lstat(name)
	if err != nil || !info.IsDir() {
		return nil, errors.New("classification path must be a directory")
	}
	dir, err := os.OpenRoot(filepath.Join(root.Name(), name))
	if err != nil {
		return nil, errors.New("could not open classification directory")
	}
	opened, err := dir.Stat(".")
	if err != nil || !os.SameFile(info, opened) {
		dir.Close()
		return nil, errors.New("classification directory changed during lookup")
	}
	return dir, nil
}
