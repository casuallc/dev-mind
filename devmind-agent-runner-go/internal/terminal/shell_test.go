package terminal

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestShellStateAndFraming(t *testing.T) {
	bash := testBash(t)
	t.Setenv("DEVMIND_RUNNER_TOKEN", "fixture-secret")
	root := t.TempDir()
	sub := filepath.Join(root, "with spaces")
	if err := os.Mkdir(sub, 0700); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	shell, err := Start(ctx, bash, root)
	if err != nil {
		t.Fatal(err)
	}
	defer shell.Close()
	first, err := shell.Run(ctx, `cd 'with spaces'; export MESSAGE=retained; printf 'first'; printf 'stderr' >&2; false`)
	if err != nil || first.ExitCode != 1 || first.Stdout != "first" || first.Stderr != "stderr" ||
		!strings.EqualFold(filepath.Clean(first.Cwd), sub) {
		t.Fatalf("first response: %+v, %v", first, err)
	}
	second, err := shell.Run(ctx, `read unused || true; printf '%s:%s' "$MESSAGE" "$DEVMIND_RUNNER_TOKEN"`)
	if err != nil || second.ExitCode != 0 || second.Stdout != "retained:" || second.Stderr != "" || second.Cwd != first.Cwd {
		t.Fatalf("second response: %+v, %v", second, err)
	}
	large, err := shell.Run(ctx, `printf '%150000sEND' x; printf 'ERR' >&2`)
	if err != nil || len(large.Stdout) > outputLimit || !strings.HasSuffix(large.Stdout, "END") || large.Stderr != "ERR" {
		t.Fatalf("unexpected bounded response: %d stdout bytes, %q stderr, %v", len(large.Stdout), large.Stderr, err)
	}
}

func TestShellTimeoutDoesNotWaitForChild(t *testing.T) {
	shell, err := Start(context.Background(), testBash(t), t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer shell.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	started := time.Now()
	if _, err := shell.Run(ctx, `sleep 15`); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected command timeout, got %v", err)
	}
	if elapsed := time.Since(started); elapsed > 5*time.Second {
		t.Fatalf("terminal shutdown took %s", elapsed)
	}
}

func testBash(t *testing.T) string {
	t.Helper()
	if git, err := exec.LookPath("git"); err == nil {
		bundled := filepath.Join(filepath.Dir(filepath.Dir(git)), "bin", "bash.exe")
		if _, err := os.Stat(bundled); err == nil {
			return bundled
		}
	}
	bash, err := exec.LookPath("bash")
	if err != nil {
		t.Skip("Bash unavailable")
	}
	return bash
}
