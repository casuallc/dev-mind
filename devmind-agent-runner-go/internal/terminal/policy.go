package terminal

import (
	"context"
	"errors"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"

	"devmind-agent-runner-go/internal/workspace"
)

var readCommands = []string{
	"ls", "dir", "pwd", "cat", "type", "head", "tail", "find", "grep", "echo",
	"wc", "du", "df", "tree", "which", "where", "git", "true", "false",
}

var readGitCommands = []string{
	"status", "diff", "log", "show", "branch", "remote", "rev-parse", "ls-files",
	"blame", "grep", "tag", "describe", "shortlog", "reflog", "config",
}

type commandGroup struct {
	words []string
	next  string
}

// RunInWorkspace applies terminal policy before writing to Bash and returns
// the validated workspace-relative directory on successful framing.
func (s *Shell) RunInWorkspace(ctx context.Context, root *os.Root, cwd, command string, allow []string) (Outcome, error) {
	script, err := Authorize(root, cwd, command, allow)
	if err != nil {
		return Outcome{}, err
	}
	outcome, err := s.Run(ctx, script)
	if err != nil {
		return outcome, err
	}
	outcome.Cwd, err = RelativeDirectory(root, outcome.Cwd)
	if err != nil {
		s.Close()
		return Outcome{}, err
	}
	return outcome, nil
}

// Authorize validates the entire command before execution. Passing nil uses
// the built-in profile. An explicitly empty list disables terminal commands.
// The returned string contains only approved operators and quoted literal argv.
func Authorize(root *os.Root, cwd, command string, allow []string) (string, error) {
	if allow == nil {
		allow = readCommands
	}
	if len(allow) == 0 {
		return "", errors.New("terminal command allowlist is empty")
	}
	groups, err := splitCommands(command)
	if err != nil {
		return "", err
	}
	var script strings.Builder
	for _, group := range groups {
		words := group.words
		if words[0] == "cd" {
			if len(groups) != 1 || len(words) != 2 {
				return "", errors.New("cd requires one workspace directory and must run on its own")
			}
			dir, err := resolveDirectory(root, cwd, words[1])
			if err != nil {
				return "", err
			}
			return "builtin cd -- " + quote(filepath.ToSlash(dir)), nil
		}
		if !allowedCommand(words, allow) {
			return "", errors.New("terminal command is disallowed by the node policy")
		}
		if words[0] == "git" && !slices.Contains(allow, "git:*") {
			words = append([]string{"git", "--no-pager", "--no-optional-locks", "-c", "core.fsmonitor=false"}, words[1:]...)
		}
		for i, word := range words {
			if i != 0 {
				script.WriteByte(' ')
			}
			script.WriteString(quote(word))
		}
		if group.next != "" {
			script.WriteString(" " + group.next + " ")
		}
	}
	return script.String(), nil
}

func quote(word string) string {
	return "'" + strings.ReplaceAll(word, "'", "'\\''") + "'"
}

func resolveDirectory(root *os.Root, cwd, arg string) (string, error) {
	arg = strings.ReplaceAll(arg, `\`, "/")
	if strings.HasPrefix(arg, "/") || strings.ContainsAny(arg, ":\r\n\x00") || arg == "" {
		return "", errors.New("cd requires a relative workspace path")
	}
	rel := path.Join(cwd, arg)
	dir, err := workspace.OpenChildDirectory(root, rel)
	if err != nil {
		return "", errors.New("terminal directory is unavailable or outside the workspace")
	}
	defer dir.Close()
	return dir.Name(), nil
}

// RelativeDirectory verifies the physical path reported by the shell before
// recording it as the session's working directory.
func RelativeDirectory(root *os.Root, location string) (string, error) {
	if !filepath.IsAbs(location) || strings.ContainsAny(location, "\r\n\x00") {
		return "", errors.New("invalid terminal working directory")
	}
	base, err := filepath.EvalSymlinks(root.Name())
	if err != nil {
		return "", errors.New("terminal workspace is unavailable")
	}
	rel, err := filepath.Rel(base, filepath.Clean(location))
	if err != nil || !filepath.IsLocal(rel) {
		return "", errors.New("terminal working directory is outside the workspace")
	}
	dir, err := workspace.OpenChildDirectory(root, filepath.ToSlash(rel))
	if err != nil {
		return "", errors.New("terminal working directory is unavailable")
	}
	defer dir.Close()
	actual, actualErr := os.Stat(location)
	opened, openedErr := dir.Stat(".")
	if actualErr != nil || openedErr != nil || !os.SameFile(actual, opened) {
		return "", errors.New("terminal working directory changed during verification")
	}
	if rel == "." {
		return "", nil
	}
	return filepath.ToSlash(rel), nil
}

func allowedCommand(words, allow []string) bool {
	name, args := words[0], words[1:]
	if name == "git" {
		return allowedGit(args, allow)
	}
	if !slices.Contains(allow, name) || strings.ContainsAny(name, ":\\/") && !filepath.IsAbs(name) {
		return false
	}
	base := strings.ToLower(filepath.Base(name))
	if base == "mkfs" || strings.HasPrefix(base, "mkfs.") {
		return false
	}
	if base == "find" || base == "find.exe" {
		for _, arg := range args {
			switch arg {
			case "-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprint0", "-fprintf", "-fls":
				return false
			}
		}
	}
	return true
}

func allowedGit(args, allow []string) bool {
	if len(args) == 0 {
		return false
	}
	if slices.Contains(allow, "git:*") {
		return true
	}
	sub := args[0]
	if slices.Contains(allow, "git:"+sub) {
		return !strings.HasPrefix(sub, "-")
	}
	if !slices.Contains(allow, "git") || !slices.Contains(readGitCommands, sub) {
		return false
	}
	for _, arg := range args[1:] {
		if forbiddenGitOption(sub, arg) {
			return false
		}
	}
	switch sub {
	case "remote":
		return len(args) == 1 || len(args) == 2 && args[1] == "-v"
	case "config":
		return len(args) == 2 && args[1] == "--list" ||
			len(args) == 3 && slices.Contains([]string{"--get", "--get-all"}, args[1]) && !strings.HasPrefix(args[2], "-")
	case "branch", "tag":
		return len(args) == 1 || len(args) == 2 && slices.Contains([]string{"--list", "-l"}, args[1])
	case "reflog":
		return len(args) == 1 || args[1] == "show"
	default:
		return true
	}
}

func forbiddenGitOption(sub, arg string) bool {
	if strings.HasPrefix(arg, "--") && len(arg) > 2 {
		option, _, _ := strings.Cut(arg, "=")
		for _, forbidden := range []string{"--ext-diff", "--textconv", "--show-signature", "--open-files-in-pager", "--output"} {
			if strings.HasPrefix(forbidden, option) {
				return true
			}
		}
	}
	return sub == "grep" && strings.HasPrefix(arg, "-") && !strings.HasPrefix(arg, "--") && strings.Contains(arg, "O")
}

// splitCommands recognizes literal words and a bounded list of shell operators.
// Quotes are decoded here and reconstructed by Authorize. Arbitrary shell
// expressions never reach Bash from the terminal entry point.
func splitCommands(command string) ([]commandGroup, error) {
	if len(command) > 16<<10 || strings.ContainsRune(command, 0) {
		return nil, errors.New("terminal command is invalid or too large")
	}
	command = strings.TrimSpace(strings.ReplaceAll(command, "\r\n", "\n"))
	var groups []commandGroup
	var words []string
	var word strings.Builder
	var quoted byte
	started := false
	flush := func() {
		if started {
			words = append(words, word.String())
			word.Reset()
			started = false
		}
	}
	for i := 0; i < len(command); i++ {
		ch := command[i]
		if quoted != 0 {
			if ch == quoted {
				quoted = 0
			} else {
				word.WriteByte(ch)
			}
			continue
		}
		switch ch {
		case '\'', '"':
			quoted, started = ch, true
		case ' ', '\t':
			flush()
		case ';', '\n', '|', '&':
			flush()
			op := string(ch)
			if (ch == '|' || ch == '&') && i+1 < len(command) && command[i+1] == ch {
				i++
				op += string(ch)
			}
			if len(words) == 0 || op == "&" {
				return nil, errors.New("invalid terminal command separator")
			}
			if ch == '\n' {
				op = ";"
			}
			groups = append(groups, commandGroup{words, op})
			words = nil
		case '$', '`', '(', ')', '<', '>', '\\', '\r':
			return nil, errors.New("terminal shell expression is unsupported")
		default:
			word.WriteByte(ch)
			started = true
		}
	}
	flush()
	if quoted != 0 || len(words) == 0 {
		return nil, errors.New("terminal command is incomplete")
	}
	return append(groups, commandGroup{words: words}), nil
}
