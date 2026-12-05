package workspace

import (
	"context"
	"errors"
	"io"
	"math"
	"os"
)

// UsageBytes measures regular files below the managed root. Project mappings
// and worklog directories outside the managed root are excluded.
func (m *Manager) UsageBytes(ctx context.Context) (int64, error) {
	return measureDirectory(ctx, m.root)
}

func measureDirectory(ctx context.Context, root *os.Root) (int64, error) {
	if err := ctx.Err(); err != nil {
		return 0, err
	}
	dir, err := root.Open(".")
	if err != nil {
		return 0, err
	}
	defer dir.Close()
	var total int64
	for {
		if err := ctx.Err(); err != nil {
			return 0, err
		}
		entries, readErr := dir.ReadDir(128)
		for _, entry := range entries {
			if !entry.IsDir() && !entry.Type().IsRegular() {
				continue
			}
			info, err := root.Lstat(entry.Name())
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			if err != nil {
				return 0, err
			}
			var size int64
			switch {
			case info.IsDir():
				size, err = measureChild(ctx, root, entry.Name(), info)
			case info.Mode().IsRegular():
				size = info.Size()
			}
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			if err != nil {
				return 0, err
			}
			if size < 0 || size > math.MaxInt64-total {
				return 0, errors.New("workspace usage exceeds the supported size")
			}
			total += size
		}
		if errors.Is(readErr, io.EOF) {
			return total, nil
		}
		if readErr != nil {
			return 0, readErr
		}
	}
}

func measureChild(ctx context.Context, parent *os.Root, name string, expected os.FileInfo) (int64, error) {
	child, err := parent.OpenRoot(name)
	if err != nil {
		return 0, err
	}
	defer child.Close()
	info, err := child.Stat(".")
	if err != nil {
		return 0, err
	}
	if !os.SameFile(expected, info) {
		return 0, errors.New("workspace changed during usage measurement")
	}
	return measureDirectory(ctx, child)
}
