package execjob

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"sync"
	"testing"
)

func TestTrustedShellPreservesStateAndExitCode(t *testing.T) {
	bash, err := exec.LookPath("bash")
	if err != nil {
		t.Skip("bash is not installed")
	}
	if runtime.GOOS == "windows" && strings.EqualFold(bash, filepath.Join(os.Getenv("SystemRoot"), "System32", "bash.exe")) {
		t.Skip("native Git Bash is not installed")
	}
	allow := []string{"bash"}
	if _, err := Prepare("not-approved --version", allow, bash); err == nil {
		t.Fatal("shell accepted a leading command outside the allowlist")
	}
	script := "export FIXTURE_VALUE='fixture value'\r\n" +
		"echo \"$FIXTURE_VALUE\" > marker.txt\r\n" +
		"echo \"$FIXTURE_VALUE\"\r\n" +
		"echo fixture-error >&2\r\n" +
		"exit 7\r\n"
	command, err := Prepare(script, allow, bash)
	if err != nil {
		t.Fatal(err)
	}
	scratch, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer scratch.Close()
	work, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer work.Close()
	var mu sync.Mutex
	logs := make(map[string]bool)
	code, err := command.Run(context.Background(), work.Name(), scratch, nil, nil, func(stream, line string) {
		mu.Lock()
		defer mu.Unlock()
		logs[stream+":"+line] = true
	})
	if err != nil || code != 7 {
		t.Fatalf("shell exit = %d, %v", code, err)
	}
	if !reflect.DeepEqual(logs, map[string]bool{"stdout:fixture value": true, "stderr:fixture-error": true}) {
		t.Fatalf("incorrect shell output: %v", logs)
	}
	if data, err := work.ReadFile("marker.txt"); err != nil || string(data) != "fixture value\n" {
		t.Fatalf("shell did not use the requested directory: %q %v", data, err)
	}
	if entries, err := os.ReadDir(scratch.Name()); err != nil || len(entries) != 0 {
		t.Fatalf("shell script residue: %v %v", entries, err)
	}
}
