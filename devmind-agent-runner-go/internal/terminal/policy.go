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

// writeCommands is the CAP-115 write tier for bound terminal workspaces (the
// Java runner's DEFAULT_WRITE_ALLOWLIST): the read profile plus full Git,
// file writes and common build tools.
var writeCommands = slices.Concat(readCommands, []string{
	"git:*",
	"cp", "mv", "mkdir", "touch", "tee", "sed", "ln", "chmod",
	"mvn", "./mvnw", "mvnw.cmd", "npm", "npx", "node", "yarn", "pnpm",
	"gradle", "./gradlew", "gradlew.bat", "javac", "java", "tar", "zip", "unzip",
})

// Policy combines the command allowlist with redirect permission. A nil Allow
// list uses the built-in read profile; an explicitly empty list disables
// terminal commands. Redirect permits one confined `>`/`>>` target per command.
type Policy struct {
	Allow    []string
	Redirect bool
}

// ReadProfile is the default read-only terminal policy.
func ReadProfile() Policy { return Policy{} }

// WriteProfile is the policy for CAP-115 bound terminal workspaces.
func WriteProfile() Policy { return Policy{Allow: writeCommands, Redirect: true} }

type commandGroup struct {
	words    []string
	next     string
	redirect string
	target   string
}

// RunInWorkspace applies terminal policy before writing to Bash and returns
// the validated workspace-relative directory on successful framing.
func (s *Shell) RunInWorkspace(ctx context.Context, root *os.Root, cwd, command string, policy Policy) (Outcome, error) {
	script, err := Authorize(root, cwd, command, policy)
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

// Authorize validates the entire command before execution and returns a
// script containing only approved operators and quoted literal argv.
func Authorize(root *os.Root, cwd, command string, policy Policy) (string, error) {
	allow := policy.Allow
	if allow == nil {
		allow = readCommands
	}
	if len(allow) == 0 {
		return "", errors.New("terminal command allowlist is empty")
	}
	groups, err := splitCommands(command, policy.Redirect)
	if err != nil {
		return "", err
	}
	var script strings.Builder
	for _, group := range groups {
		words := group.words
		if words[0] == "cd" {
			if len(groups) != 1 || len(words) != 2 || group.redirect != "" {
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
		if err := checkHardBlocks(group); err != nil {
			return "", err
		}
		if group.redirect != "" {
			if err := validateRedirect(root, cwd, group.target); err != nil {
				return "", err
			}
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
		if group.redirect != "" {
			script.WriteString(" " + group.redirect + " " + quote(group.target))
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
	if !slices.Contains(allow, name) || !validCommandName(name) {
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

// validCommandName admits bare names, absolute paths and explicit "./x"
// workspace-relative entries (e.g. "./mvnw" from the write tier). Other
// relative paths with separators could escape the verified working directory.
func validCommandName(name string) bool {
	if !strings.ContainsAny(name, ":\\/") {
		return true
	}
	if filepath.IsAbs(name) {
		return true
	}
	if strings.HasPrefix(name, "./") {
		cleaned := path.Clean(name)
		return cleaned != ".." && !strings.HasPrefix(cleaned, "../")
	}
	return false
}

// hardRmTargets are refused as recursive delete targets in every profile
// (mirrors the Java runner's HARD_RM_TARGETS; quote reconstruction makes
// ~ and $HOME literal words here).
var hardRmTargets = map[string]bool{
	"/": true, "/*": true, "~": true, "~/": true, "$HOME": true, "${HOME}": true,
}

// checkHardBlocks applies the write protections that hold regardless of the
// configured allowlist (CAP-115 M2, mirroring the Java runner): no recursive
// delete of root or HOME, and no writes to Git's info/exclude (CAP-42 FR-10
// platform materialization must survive terminal commands). The fork-bomb
// pattern needs no separate block: the parser rejects parentheses outright.
func checkHardBlocks(group commandGroup) error {
	words := group.words
	base := strings.ToLower(filepath.Base(words[0]))
	if (base == "rm" || base == "rm.exe") && slices.ContainsFunc(words[1:], isRecursiveFlag) {
		for _, arg := range words[1:] {
			if hardRmTargets[arg] {
				return errors.New("terminal command is blocked by the node policy")
			}
		}
	}
	exclude := group.redirect != "" && strings.Contains(group.target, "info/exclude")
	for _, word := range words[1:] {
		exclude = exclude || strings.Contains(word, "info/exclude")
	}
	if exclude {
		writeVerb := group.redirect != "" ||
			slices.Contains([]string{"rm", "rm.exe", "mv", "mv.exe", "cp", "cp.exe", "tee", "tee.exe"}, base) ||
			(base == "sed" || base == "sed.exe") && slices.ContainsFunc(words[1:], isInPlaceFlag)
		if writeVerb {
			return errors.New("terminal command is blocked by the node policy")
		}
	}
	return nil
}

func isRecursiveFlag(arg string) bool {
	return arg == "--recursive" ||
		strings.HasPrefix(arg, "-") && !strings.HasPrefix(arg, "--") && strings.ContainsAny(arg, "rR")
}

func isInPlaceFlag(arg string) bool {
	return arg == "--in-place" ||
		strings.HasPrefix(arg, "-i") && !strings.HasPrefix(arg, "--")
}

// validateRedirect confines a redirect target to the workspace: the parent
// directory must already exist (create it with mkdir first) and contain no
// symbolic links; an existing target must be a regular file. Only `>`/`>>`
// reach this point; descriptor redirects like 2> are rejected at parse time.
func validateRedirect(root *os.Root, cwd, target string) error {
	target = strings.ReplaceAll(target, `\`, "/")
	if target == "" || strings.HasPrefix(target, "/") || strings.ContainsAny(target, ":\r\n\x00") {
		return errors.New("redirect target must be a relative workspace path")
	}
	rel := path.Join(cwd, target)
	if !filepath.IsLocal(filepath.FromSlash(rel)) {
		return errors.New("redirect target is outside the workspace")
	}
	base := path.Base(rel)
	if strings.EqualFold(base, ".git") || strings.HasSuffix(base, ".") || strings.HasSuffix(base, " ") {
		return errors.New("invalid redirect target name")
	}
	dir, err := workspace.OpenChildDirectory(root, path.Dir(rel))
	if err != nil {
		return errors.New("redirect target directory is unavailable")
	}
	defer dir.Close()
	if info, err := dir.Lstat(base); err == nil && !info.Mode().IsRegular() {
		return errors.New("redirect target is not a regular file")
	}
	return nil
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
// expressions never reach Bash from the terminal entry point. When
// allowRedirect is set, one trailing `>`/`>>` target per command is parsed
// into the group; Authorize validates it against the workspace.
func splitCommands(command string, allowRedirect bool) ([]commandGroup, error) {
	if len(command) > 16<<10 || strings.ContainsRune(command, 0) {
		return nil, errors.New("terminal command is invalid or too large")
	}
	command = strings.TrimSpace(strings.ReplaceAll(command, "\r\n", "\n"))
	var groups []commandGroup
	var group commandGroup
	var word strings.Builder
	var quoted byte
	started := false
	flush := func() {
		if started {
			group.words = append(group.words, word.String())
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
		if group.redirect != "" {
			// Only a command separator may follow the redirect target.
			if ch == ' ' || ch == '\t' {
				continue
			}
			if ch != ';' && ch != '\n' && ch != '|' && ch != '&' {
				return nil, errors.New("redirect target must be the last word of its command")
			}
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
			if len(group.words) == 0 || op == "&" {
				return nil, errors.New("invalid terminal command separator")
			}
			if ch == '\n' {
				op = ";"
			}
			group.next = op
			groups = append(groups, group)
			group = commandGroup{}
		case '>':
			if !allowRedirect {
				return nil, errors.New("terminal shell expression is unsupported")
			}
			if group.redirect != "" {
				return nil, errors.New("a command supports one redirect target")
			}
			if started && isDigits(word.String()) {
				return nil, errors.New("file descriptor redirects are unsupported")
			}
			flush()
			group.redirect = ">"
			if i+1 < len(command) && command[i+1] == '>' {
				i++
				group.redirect = ">>"
			}
			target, next, err := scanRedirectTarget(command, i+1)
			if err != nil {
				return nil, err
			}
			group.target = target
			i = next - 1
		case '$', '`', '(', ')', '<', '\\', '\r':
			return nil, errors.New("terminal shell expression is unsupported")
		default:
			word.WriteByte(ch)
			started = true
		}
	}
	flush()
	if quoted != 0 || len(group.words) == 0 {
		return nil, errors.New("terminal command is incomplete")
	}
	return append(groups, group), nil
}

// scanRedirectTarget reads one possibly quoted word starting at i and returns
// it with the index of the first unparsed byte.
func scanRedirectTarget(command string, i int) (string, int, error) {
	var word strings.Builder
	var quoted byte
	started := false
scan:
	for ; i < len(command); i++ {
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
			if started {
				break scan
			}
		case ';', '\n', '|', '&', '>', '<':
			break scan
		default:
			word.WriteByte(ch)
			started = true
		}
	}
	if quoted != 0 || !started {
		return "", i, errors.New("missing redirect target")
	}
	return word.String(), i, nil
}

func isDigits(word string) bool {
	if word == "" {
		return false
	}
	for i := 0; i < len(word); i++ {
		if word[i] < '0' || word[i] > '9' {
			return false
		}
	}
	return true
}
