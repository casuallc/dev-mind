package workspace

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"testing"
	"time"

	"devmind-agent-runner-go/internal/process"
)

const recoveryFixtureRole = "DEVMIND_RECONCILE_FIXTURE_ROLE"

func TestReconcileManagedSessionsAcrossRunnerRestart(t *testing.T) {
	root := t.TempDir()
	binary, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	makeWorkspace := func(parts ...string) string {
		t.Helper()
		dir := filepath.Join(append([]string{root}, parts...)...)
		if err := os.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
		return dir
	}
	legacy := makeWorkspace("project", "sessions", "previous")
	goChat := makeWorkspace("_chat", "go-chat")
	stale := makeWorkspace("_session", "stale")
	unverifiable := makeWorkspace("project", "owner", "work")
	write := func(dir, content string) {
		t.Helper()
		if err := os.WriteFile(filepath.Join(dir, sessionPIDFile), []byte(content), 0600); err != nil {
			t.Fatal(err)
		}
	}
	legacyPID, legacyExited := recoveryChild(t, binary, legacy, "parent")
	started, err := process.StartTime(legacyPID)
	if err != nil {
		t.Fatal(err)
	}
	// Java writes two lines and allows clock granularity differences.
	write(legacy, fmt.Sprintf("%d\r\n%d\r\n", legacyPID, started.Add(time.Second).UnixMilli()))
	grandchild := waitForFixturePID(t, filepath.Join(legacy, "fixture-child"))
	grandchildProcess, err := os.FindProcess(grandchild)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if _, err := process.StartTime(grandchild); err == nil {
			_ = grandchildProcess.Kill()
		}
		_ = grandchildProcess.Release()
	})
	chatPID, chatExited := recoveryChild(t, binary, goChat, "leaf")
	chatRoot, err := os.OpenRoot(goChat)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := TrackSession(chatRoot, chatPID); err != nil {
		t.Fatal(err)
	}
	if err := CheckSessionRecord(chatRoot); err == nil {
		t.Fatal("live Go session record did not guard the workspace")
	}
	chatRoot.Close()
	stalePID, staleExited := recoveryChild(t, binary, stale, "leaf")
	started, err = process.StartTime(stalePID)
	if err != nil {
		t.Fatal(err)
	}
	write(stale, fmt.Sprintf("%d\n%d\ngo\n", stalePID, started.Add(-time.Hour).UnixMilli()))
	unverifiedPID, unverifiedExited := recoveryChild(t, binary, unverifiable, "leaf")
	write(unverifiable, fmt.Sprintf("%d\n-1\n", unverifiedPID))

	manager, err := Open(root, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { manager.Close() })
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	report := manager.ReconcileSessions(ctx, binary)
	if report != (ReconcileReport{Reaped: 2, Stale: 1, Unresolved: 1}) {
		t.Logf("reconciliation context: %v", ctx.Err())
		for _, dir := range []string{legacy, goChat, stale, unverifiable} {
			_, err := os.Lstat(filepath.Join(dir, sessionPIDFile))
			t.Logf("%s process record: %v", filepath.Base(dir), err)
		}
		t.Fatalf("unexpected reconciliation: %+v", report)
	}
	for _, done := range []<-chan struct{}{legacyExited, chatExited} {
		select {
		case <-done:
		case <-ctx.Done():
			t.Fatal("verified process was not terminated")
		}
	}
	for {
		if _, err := process.StartTime(grandchild); errors.Is(err, os.ErrProcessDone) {
			break
		}
		select {
		case <-ctx.Done():
			t.Fatal("verified process descendant was not terminated")
		case <-time.After(20 * time.Millisecond):
		}
	}
	select {
	case <-staleExited:
		t.Fatal("process with a different creation time was terminated")
	default:
	}
	select {
	case <-unverifiedExited:
		t.Fatal("process without a trustworthy creation time was terminated")
	default:
	}
	for _, dir := range []string{legacy, goChat, stale} {
		if _, err := os.Stat(dir); err != nil {
			t.Fatalf("reconciliation deleted session directory %q: %v", dir, err)
		}
		if _, err := os.Lstat(filepath.Join(dir, sessionPIDFile)); !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("finished session record in %q remained: %v", dir, err)
		}
	}
	if _, err := os.Lstat(filepath.Join(unverifiable, sessionPIDFile)); err != nil {
		t.Fatalf("ambiguous session record was discarded: %v", err)
	}
}

func recoveryChild(t *testing.T, binary, dir, role string) (int, <-chan struct{}) {
	t.Helper()
	child := exec.Command(binary, "-test.run=^TestWorkspaceRecoveryFixture$")
	child.Env = append(os.Environ(), recoveryFixtureRole+"="+role)
	child.Dir = dir
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{})
	go func() {
		_ = child.Wait()
		close(done)
	}()
	t.Cleanup(func() {
		_ = child.Process.Kill()
		<-done
	})
	return child.Process.Pid, done
}

func waitForFixturePID(t *testing.T, path string) int {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if data, err := os.ReadFile(path); err == nil {
			if pid, err := strconv.Atoi(string(data)); err == nil && pid > 1 {
				return pid
			}
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("fixture descendant did not start")
	return 0
}

func TestWorkspaceRecoveryFixture(t *testing.T) {
	switch os.Getenv(recoveryFixtureRole) {
	case "parent":
		binary, err := os.Executable()
		if err != nil {
			t.Fatal(err)
		}
		child, _ := recoveryChild(t, binary, ".", "leaf")
		if err := os.WriteFile("fixture-child", []byte(strconv.Itoa(child)), 0600); err != nil {
			t.Fatal(err)
		}
	case "leaf":
	default:
		return
	}
	time.Sleep(time.Minute)
}
