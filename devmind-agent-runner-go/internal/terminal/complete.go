package terminal

import (
	"context"
	"errors"
	"io"
	"os"
	"path"
	"sort"
	"strings"
	"unicode"
	"unicode/utf8"

	"devmind-agent-runner-go/internal/workspace"
)

const candidateLimit = 100

// Complete reads candidates without touching the live shell or executing input.
func Complete(ctx context.Context, root *os.Root, cwd, input string, allow []string) (string, []string, error) {
	if len(input) > 16<<10 || strings.ContainsRune(input, 0) {
		return "", nil, errors.New("invalid terminal completion input")
	}
	word, mode := completionWord(input)
	result := make([]string, 0)
	add := func(value string) {
		i := sort.SearchStrings(result, value)
		if i == candidateLimit || (i < len(result) && result[i] == value) {
			return
		}
		if len(result) < candidateLimit {
			result = append(result, "")
		}
		copy(result[i+1:], result[i:])
		result[i] = value
	}
	if mode == 'c' {
		if allow == nil {
			allow = readCommands
		}
		for _, entry := range allow {
			name, _, _ := strings.Cut(entry, ":")
			if !strings.HasPrefix(entry, "git:") {
				name = entry
			}
			if strings.HasPrefix(name, word) {
				add(name)
			}
		}
		if len(allow) != 0 && strings.HasPrefix("cd", word) {
			add("cd")
		}
		return word, result, nil
	}
	if strings.HasPrefix(word, "/") || strings.ContainsAny(word, "\\:\r\n") {
		return word, result, nil
	}
	prefix, fragment := path.Split(word)
	dir, err := workspace.OpenChildDirectory(root, path.Join(cwd, prefix))
	if errors.Is(err, os.ErrNotExist) {
		return word, result, nil
	}
	if err != nil {
		return word, nil, err
	}
	defer dir.Close()
	file, err := dir.Open(".")
	if err != nil {
		return word, nil, errors.New("could not open terminal completion directory")
	}
	defer file.Close()
	for {
		if err := ctx.Err(); err != nil {
			return word, nil, err
		}
		entries, err := file.ReadDir(128)
		for _, entry := range entries {
			name := entry.Name()
			if !strings.HasPrefix(name, fragment) || strings.EqualFold(name, ".git") ||
				strings.HasPrefix(name, ".") && !strings.HasPrefix(fragment, ".") ||
				strings.ContainsAny(name, "\r\n") || !utf8.ValidString(name) {
				continue
			}
			if entry.IsDir() {
				add(prefix + name + "/")
			} else if mode == 'f' && entry.Type().IsRegular() {
				add(prefix + name)
			}
		}
		if errors.Is(err, io.EOF) {
			return word, result, nil
		}
		if err != nil {
			return word, nil, errors.New("could not read terminal completion directory")
		}
	}
}

func completionWord(input string) (string, byte) {
	// Use the last simple command segment, keeping separators inside quotes.
	start := 0
	var quoted rune
	for i, ch := range input {
		if quoted != 0 {
			if ch == quoted {
				quoted = 0
			}
		} else if ch == '\'' || ch == '"' {
			quoted = ch
		} else if strings.ContainsRune("|;&\n", ch) {
			start = i + 1
		}
	}
	segment := input[start:]
	words := strings.Fields(segment)
	if len(words) == 0 {
		return "", 'c'
	}
	last, _ := utf8.DecodeLastRuneInString(segment)
	word := words[len(words)-1]
	newWord := unicode.IsSpace(last)
	if newWord {
		word = ""
	}
	if len(words) == 1 && !newWord {
		return word, 'c'
	}
	if words[0] == "cd" {
		return word, 'd'
	}
	return word, 'f'
}
