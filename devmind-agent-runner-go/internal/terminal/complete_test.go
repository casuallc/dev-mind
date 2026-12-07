package terminal

import (
	"context"
	"os"
	"slices"
	"testing"
)

func TestCompleteWorkspaceCandidates(t *testing.T) {
	root, err := os.OpenRoot(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	if err := root.MkdirAll("src/target", 0700); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"src/test.txt", "src/.test", "test-outside.txt"} {
		if err := root.WriteFile(name, nil, 0600); err != nil {
			t.Fatal(err)
		}
	}
	for _, item := range []struct {
		cwd, input, word string
		want             []string
	}{
		{"src", "cat t", "t", []string{"target/", "test.txt"}},
		{"", "cat src/t", "src/t", []string{"src/target/", "src/test.txt"}},
		{"src", "cd t", "t", []string{"target/"}},
		{"src", "echo 'a|b' && gr", "gr", []string{"grep"}},
		{"src", "cat t; ", "", readCompletionCommands()},
	} {
		word, got, err := Complete(context.Background(), root, item.cwd, item.input, nil)
		if err != nil || word != item.word || !slices.Equal(got, item.want) {
			t.Errorf("%q => %q %v, %v", item.input, word, got, err)
		}
	}
	if _, _, err := Complete(context.Background(), root, "", "cat ../", nil); err == nil {
		t.Fatal("completion accepted an outside path")
	}
}

func readCompletionCommands() []string {
	commands := append(slices.Clone(readCommands), "cd")
	slices.Sort(commands)
	return commands
}
