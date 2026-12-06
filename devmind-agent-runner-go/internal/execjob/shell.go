package execjob

import (
	"errors"
	"os/exec"
	"slices"
	"strings"
	"unicode"
)

var shellBuiltins = strings.Fields(
	"echo cd if then else elif fi for while do done case esac export set unset exit return test [ [[ local readonly shift " +
		"source . true false : wait trap umask pwd pushd popd let declare typeset eval exec break continue function select until in { } !")

// prepareShell implements the Java runner's script admission contract for
// operators who explicitly configure the trusted exec shell.
func prepareShell(script string, allow []string, shell string) (Command, error) {
	script = strings.ReplaceAll(script, "\r\n", "\n")
	if strings.TrimSpace(script) == "" {
		return Command{}, errors.New("exec command is empty")
	}
	for _, line := range strings.Split(script, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		first := line
		if split := strings.IndexFunc(first, unicode.IsSpace); split >= 0 {
			first = first[:split]
		}
		if !slices.Contains(shellBuiltins, strings.ToLower(first)) &&
			!slices.ContainsFunc(allow, func(prefix string) bool {
				return prefix != "" && strings.HasPrefix(first, prefix)
			}) {
			return Command{}, errors.New("exec command is not in the node allowlist")
		}
	}
	executable, err := ResolveShell(shell)
	if err != nil {
		return Command{}, err
	}
	return Command{shell: executable, script: script}, nil
}

func ResolveShell(shell string) (string, error) {
	executable, err := exec.LookPath(shell)
	if err != nil || strings.HasSuffix(strings.ToLower(executable), ".cmd") ||
		strings.HasSuffix(strings.ToLower(executable), ".bat") {
		return "", errors.New("configured exec shell is unavailable as a native executable")
	}
	return executable, nil
}
