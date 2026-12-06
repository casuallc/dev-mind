package execjob

import (
	"context"
	"crypto/rand"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"
	"unicode"

	"devmind-agent-runner-go/internal/process"
)

var envName = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)

const runnerTokenEnv = "DEVMIND_RUNNER_TOKEN"

type Step struct {
	program string
	args    []argument
}

type Command struct {
	steps  []Step
	shell  string
	script string
}

type argument struct {
	value   string
	binding string
}

// Prepare validates the entire command before workspace or process side effects.
// The default accepts literal command lines, with quotes for arguments.
func Prepare(script string, allow []string, shell string) (Command, error) {
	if len(allow) == 0 {
		return Command{}, errors.New("execAllowlist is empty")
	}
	if len(script) > 64<<10 {
		return Command{}, errors.New("exec command is too large")
	}
	if strings.ContainsRune(script, 0) {
		return Command{}, errors.New("invalid exec command")
	}
	if shell != "" {
		return prepareShell(script, allow, shell)
	}
	allowed := make(map[string]struct{}, len(allow))
	for _, name := range allow {
		allowed[name] = struct{}{}
	}
	var steps []Step
	for _, line := range strings.Split(script, "\n") {
		tokens, err := literalArgs(strings.TrimSpace(line))
		if err != nil {
			return Command{}, err
		}
		if len(tokens) == 0 {
			continue
		}
		name := tokens[0].value
		if _, ok := allowed[name]; !ok || name == "" ||
			(strings.ContainsAny(name, "/\\:") && !filepath.IsAbs(name)) {
			return Command{}, errors.New("exec program is not in the node allowlist")
		}
		program, err := exec.LookPath(name)
		if err != nil || strings.HasSuffix(strings.ToLower(program), ".cmd") ||
			strings.HasSuffix(strings.ToLower(program), ".bat") {
			return Command{}, errors.New("approved exec program is unavailable as a native executable")
		}
		steps = append(steps, Step{program: program, args: tokens[1:]})
	}
	if len(steps) == 0 {
		return Command{}, errors.New("exec command is empty")
	}
	return Command{steps: steps}, nil
}

func literalArgs(line string) ([]argument, error) {
	var args []argument
	var token strings.Builder
	var quote rune
	started := false
	start := 0
	appendToken := func(raw string) {
		arg := argument{value: token.String()}
		name := strings.TrimPrefix(arg.value, "$")
		if raw == `"$`+name+`"` && envName.MatchString(name) {
			arg.binding = name
		}
		args = append(args, arg)
		token.Reset()
	}
	for i, ch := range line {
		if ch == 0 {
			return nil, errors.New("invalid exec argument")
		}
		if quote != 0 {
			if ch == quote {
				quote = 0
			} else {
				token.WriteRune(ch)
			}
			continue
		}
		switch {
		case ch == '#' && !started:
			return args, nil
		case unicode.IsSpace(ch):
			if started {
				appendToken(line[start:i])
				started = false
			}
		case ch == '\'' || ch == '"':
			if !started {
				start = i
			}
			started, quote = true, ch
		case strings.ContainsRune(";&|<>$*?`()", ch):
			return nil, errors.New("shell syntax is unsupported in a literal exec command")
		default:
			if !started {
				start = i
			}
			started = true
			token.WriteRune(ch)
		}
	}
	if quote != 0 {
		return nil, errors.New("unterminated exec argument quote")
	}
	if started {
		appendToken(line[start:])
	}
	return args, nil
}

func Environment(values map[string]string) ([]string, error) {
	result := make([]string, 0, len(values))
	for key, value := range values {
		if !envName.MatchString(key) || strings.ContainsRune(value, 0) ||
			strings.EqualFold(key, runnerTokenEnv) {
			return nil, errors.New("invalid exec environment")
		}
		result = append(result, key+"="+value)
	}
	return result, nil
}

func (c Command) NeedsScratch() bool { return c.shell != "" }

func (c Command) Run(ctx context.Context, dir string, scratch *os.Root, env []string, bindings map[string]string, emit func(string, string)) (int, error) {
	if c.shell != "" {
		name := "exec-" + rand.Text() + ".sh"
		file, err := scratch.OpenFile(name, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			return -1, errors.New("could not write exec script")
		}
		defer scratch.Remove(name)
		_, err = file.WriteString(c.script)
		if errors.Join(err, file.Close()) != nil {
			return -1, errors.New("could not write exec script")
		}
		return runStep(ctx, dir, c.shell, []string{filepath.ToSlash(filepath.Join(scratch.Name(), name))}, env, emit)
	}
	code := 0
	for _, step := range c.steps {
		if ctx.Err() != nil {
			return -1, ctx.Err()
		}
		var err error
		args := make([]string, 0, len(step.args))
		for _, arg := range step.args {
			value := arg.value
			if bound, ok := bindings[arg.binding]; ok {
				value = bound
			}
			args = append(args, value)
		}
		code, err = runStep(ctx, dir, step.program, args, env, emit)
		if err != nil {
			return code, err
		}
	}
	return code, nil
}

func runStep(ctx context.Context, dir, program string, args, env []string, emit func(string, string)) (int, error) {
	cmd := exec.CommandContext(ctx, program, args...)
	cmd.Dir = dir
	cmd.Env = append(cmd.Environ(), env...)
	cmd.Env = slices.DeleteFunc(cmd.Env, func(entry string) bool {
		key, _, _ := strings.Cut(entry, "=")
		return strings.EqualFold(key, programInputEnv) || strings.EqualFold(key, runnerTokenEnv)
	})
	cmd.WaitDelay = 2 * time.Second
	attach, release, err := process.Prepare(cmd)
	if err != nil {
		return -1, errors.New("could not prepare exec process containment")
	}
	defer release()
	stdout := process.NewLineWriter(func(line string) { emit("stdout", strings.TrimSuffix(line, "\r")) })
	stderr := process.NewLineWriter(func(line string) { emit("stderr", strings.TrimSuffix(line, "\r")) })
	cmd.Stdout, cmd.Stderr = stdout, stderr
	if err := cmd.Start(); err != nil {
		return -1, errors.New("could not start exec program")
	}
	if err := attach(); err != nil {
		_ = cmd.Cancel()
		_ = cmd.Wait()
		return -1, errors.New("could not contain exec process")
	}
	err = cmd.Wait()
	stdout.Flush()
	stderr.Flush()
	if ctx.Err() != nil {
		return -1, ctx.Err()
	}
	var exit *exec.ExitError
	if err != nil && !errors.As(err, &exit) {
		return -1, errors.New("exec process output did not drain")
	}
	return cmd.ProcessState.ExitCode(), nil
}
