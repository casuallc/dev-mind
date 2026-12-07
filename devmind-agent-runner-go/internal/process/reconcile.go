package process

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"time"
)

type trackedProcess struct {
	start time.Time
	image string
	cwd   string
	kill  func() error
	alive func() error
	close func()
}

// StartTime returns the operating system's recorded process creation time.
func StartTime(pid int) (time.Time, error) {
	proc, err := openTrackedProcess(pid, false)
	if err != nil {
		return time.Time{}, err
	}
	defer proc.close()
	return proc.start, nil
}

// StopManaged terminates an independently launched process tree only when its
// creation time still identifies the original process.
func StopManaged(ctx context.Context, pid int, started time.Time) error {
	if pid <= 1 || pid == os.Getpid() || pid == os.Getppid() || started.IsZero() {
		return errors.New("invalid managed process identity")
	}
	root, err := openTrackedProcess(pid, false)
	if errors.Is(err, os.ErrProcessDone) {
		return nil
	}
	if err != nil {
		return err
	}
	defer root.close()
	if !root.start.Equal(started) {
		return nil
	}
	if _, _, err := reapTree(ctx, pid, root); err != nil && !errors.Is(err, os.ErrProcessDone) {
		return errors.Join(errors.New("terminate managed process tree"), err)
	}
	poll := time.NewTicker(50 * time.Millisecond)
	defer poll.Stop()
	for {
		var err error
		if root.alive != nil {
			err = root.alive()
		} else {
			var actual time.Time
			actual, err = StartTime(pid)
			if err == nil && !actual.Equal(started) {
				return nil
			}
		}
		if errors.Is(err, os.ErrProcessDone) {
			return nil
		}
		if err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return errors.Join(errors.New("wait for managed process exit"), ctx.Err())
		case <-poll.C:
		}
	}
}

// ReapSession checks a workspace process record and terminates its validated
// tree. A stale record can be removed. Ambiguous matches are left untouched.
func ReapSession(ctx context.Context, pid int, started time.Time, legacy bool, executable, code, shared string) (reaped, stale bool, err error) {
	if pid <= 1 || pid == os.Getpid() || pid == os.Getppid() {
		return false, false, nil
	}
	root, err := openTrackedProcess(pid, true)
	if errors.Is(err, os.ErrProcessDone) {
		return false, true, nil
	}
	if err != nil {
		return false, false, err
	}
	defer root.close()
	skew := 5 * time.Second
	if !legacy {
		skew = time.Millisecond
	}
	diff := root.start.Sub(started)
	if diff <= -skew || diff >= skew {
		return false, true, nil
	}
	program, err := os.Stat(executable)
	if err != nil {
		return false, false, err
	}
	image, err := os.Stat(root.image)
	if err != nil || !os.SameFile(program, image) {
		return false, false, nil
	}
	if root.cwd != "" {
		if resolved, err := filepath.EvalSymlinks(code); err == nil {
			code = resolved
		}
		if resolved, err := filepath.EvalSymlinks(shared); err == nil {
			shared = resolved
		}
		relative, err := filepath.Rel(code, root.cwd)
		if root.cwd != shared && (err != nil || relative == ".." || strings.HasPrefix(relative, ".."+string(filepath.Separator))) {
			return false, false, nil
		}
	}
	return reapTree(ctx, pid, root)
}

func reapTree(ctx context.Context, pid int, root trackedProcess) (bool, bool, error) {
	const maxTree = 4096
	observed := time.Now()
	parents, err := processParents()
	if err != nil {
		return false, false, err
	}
	self := os.Getpid()
	parentPID := parents[self]
	children := make(map[int][]int)
	for child, parent := range parents {
		if child > 1 && child != self && child != parentPID && child != pid {
			children[parent] = append(children[parent], child)
		}
	}
	type member struct {
		id   int
		proc trackedProcess
	}
	tree := []member{{pid, root}}
	defer func() {
		for _, next := range tree[1:] {
			next.proc.close()
		}
	}()
	seen := map[int]bool{pid: true}
	for i := 0; i < len(tree); i++ {
		if err := ctx.Err(); err != nil {
			return false, false, err
		}
		parent := tree[i]
		for _, child := range children[parent.id] {
			if seen[child] {
				continue
			}
			seen[child] = true
			proc, err := openTrackedProcess(child, false)
			if errors.Is(err, os.ErrProcessDone) {
				continue
			}
			if err != nil {
				return false, false, err
			}
			if proc.start.Before(parent.proc.start) || proc.start.After(observed) {
				proc.close()
				continue
			}
			tree = append(tree, member{child, proc})
			if len(tree) > maxTree {
				return false, false, errors.New("session process tree is too large to reconcile")
			}
		}
	}
	if err := ctx.Err(); err != nil {
		return false, false, err
	}
	if err := root.kill(); err != nil {
		return false, errors.Is(err, os.ErrProcessDone), err
	}
	var childErrors error
	for i := len(tree) - 1; i > 0; i-- {
		if err := tree[i].proc.kill(); err != nil && !errors.Is(err, os.ErrProcessDone) {
			childErrors = errors.Join(childErrors, err)
		}
	}
	return true, false, childErrors
}
