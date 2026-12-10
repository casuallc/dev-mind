package terminal

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestAuthorizeRejectsCommandsBeforeExecution(t *testing.T) {
	for _, command := range []string{
		"echo ok && unapproved", "git push", "git -c core.pager=sh log", "git remote add x path",
		"git config user.name modified", "git branch delete-me", "git reflog expire --all",
		"git grep --open-files-in-pager=tool text", "git grep -nOtool text", "git diff --out out", "find . -delete", "find . -exec x {}",
		"echo hi > destination", "echo $(elsewhere)", "echo value &", "echo ok ||", "echo ok && cd sub",
	} {
		if script, err := Authorize(nil, "", command, Policy{}); err == nil {
			t.Errorf("accepted %q as %q", command, script)
		}
	}
	if _, err := Authorize(nil, "", "echo hello", Policy{Allow: []string{}}); err == nil {
		t.Fatal("explicit empty policy was ignored")
	}
	if _, err := Authorize(nil, "", "git fetch", Policy{Allow: []string{"git:fetch"}}); err != nil {
		t.Fatalf("explicit Git permission was ignored: %v", err)
	}
}

func TestAuthorizedCommandsRetainLiteralArgumentsAndConfinedDirectory(t *testing.T) {
	base := t.TempDir()
	root, err := os.OpenRoot(base)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	if err := root.Mkdir("with spaces", 0700); err != nil {
		t.Fatal(err)
	}
	if _, err := Authorize(root, "", "cd ../", Policy{}); err == nil {
		t.Fatal("cd accepted a path outside the workspace")
	}
	outside := t.TempDir()
	if _, err := RelativeDirectory(root, outside); err == nil {
		t.Fatal("an outside shell directory was accepted")
	}
	if err := os.Symlink(outside, filepath.Join(base, "linked")); err == nil {
		if _, err := Authorize(root, "", "cd linked", Policy{}); err == nil {
			t.Fatal("cd followed an outside symbolic link")
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	shell, err := Start(ctx, testBash(t), base)
	if err != nil {
		t.Fatal(err)
	}
	defer shell.Close()
	run := func(cwd, command string) Outcome {
		t.Helper()
		out, err := shell.RunInWorkspace(ctx, root, cwd, command, Policy{})
		if err != nil || out.ExitCode != 0 {
			t.Fatalf("command failed: %+v, %v", out, err)
		}
		return out
	}
	out := run("", `echo 'literal | $HOME; text' && echo next`)
	if strings.TrimSpace(out.Stdout) != "literal | $HOME; text\nnext" {
		t.Fatalf("unexpected shell output %q", out.Stdout)
	}
	out = run("", `cd 'with spaces'`)
	if out.Cwd != "with spaces" {
		t.Fatalf("unexpected workspace cwd %q", out.Cwd)
	}
	out = run(out.Cwd, "cd ..")
	if out.Cwd != "" {
		t.Fatalf("cd did not return to the workspace root: %q", out.Cwd)
	}
}
