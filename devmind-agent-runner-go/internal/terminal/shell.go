package terminal

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"io"
	"os/exec"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"devmind-agent-runner-go/internal/process"
)

const outputLimit = 128 << 10

type Outcome struct {
	ExitCode int
	Stdout   string
	Stderr   string
	Cwd      string
}

// Shell owns a Bash process and its pipes. Callers must authorize commands
// and verify the returned working directory against the session workspace.
type Shell struct {
	cancel context.CancelFunc
	stdin  io.WriteCloser
	done   chan struct{}
	cmd    *exec.Cmd
	serial sync.Mutex
	mu     sync.Mutex
	active *exchange
}

type exchange struct {
	marker string
	out    [2][]byte
	begun  [2]bool
	seen   [2]bool
	status string
	done   chan struct{}
}

// Start uses the runner's native process containment for the entire shell.
func Start(ctx context.Context, executable, cwd string) (*Shell, error) {
	ctx, cancel := context.WithCancel(ctx)
	cmd := exec.CommandContext(ctx, executable, "--noprofile", "--norc", "-s")
	cmd.Dir = cwd
	cmd.Env = slices.DeleteFunc(cmd.Environ(), func(value string) bool {
		key, _, _ := strings.Cut(value, "=")
		return strings.EqualFold(key, "DEVMIND_RUNNER_TOKEN") || strings.EqualFold(key, "BASH_ENV") ||
			strings.EqualFold(key, "ENV") || strings.HasPrefix(strings.ToUpper(key), "BASH_FUNC_")
	})
	cmd.WaitDelay = 2 * time.Second
	s := &Shell{cancel: cancel, cmd: cmd, done: make(chan struct{})}
	out, stderr := &shellOutput{shell: s}, &shellOutput{shell: s, index: 1}
	cmd.Stdout, cmd.Stderr = out, stderr
	attach, release, err := process.Prepare(cmd)
	if err != nil {
		cancel()
		return nil, errors.New("could not contain terminal shell")
	}
	s.stdin, err = cmd.StdinPipe()
	if err != nil {
		cancel()
		release()
		return nil, errors.New("could not open terminal shell input")
	}
	if err := cmd.Start(); err != nil {
		cancel()
		_ = s.stdin.Close()
		release()
		return nil, errors.New("could not start terminal shell")
	}
	if err := attach(); err != nil {
		_ = cmd.Cancel()
		_ = cmd.Wait()
		cancel()
		release()
		return nil, errors.New("could not attach terminal shell to process containment")
	}
	go func() {
		defer close(s.done)
		defer release()
		_ = cmd.Wait()
		out.flush()
		stderr.flush()
	}()
	return s, nil
}

func (s *Shell) Close() {
	s.cancel()
	<-s.done
}

func (s *Shell) Alive() bool {
	select {
	case <-s.done:
		return false
	default:
		return true
	}
}

// Run sends one authorized command and waits for delimiters on both streams.
// Cancellation closes the shell, so the next command must start a fresh one.
func (s *Shell) Run(ctx context.Context, command string) (Outcome, error) {
	s.serial.Lock()
	defer s.serial.Unlock()
	if err := ctx.Err(); err != nil {
		return Outcome{}, err
	}
	m := &exchange{marker: "__DEVMIND_" + rand.Text() + "__", done: make(chan struct{})}
	s.mu.Lock()
	s.active = m
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		s.active = nil
		s.mu.Unlock()
	}()
	// eval retains Bash state. The single-quoted argument prevents command
	// text from being parsed as part of the runner's framing script.
	quoted := quote(command)
	begin := "builtin printf '\\n" + m.marker + "_BEGIN\\n'"
	script := begin + "\n" + begin + " >&2\n" + "builtin eval -- " + quoted + " </dev/null\n" +
		"builtin printf '\\n" + m.marker + ":%s:%s\\n' \"$?\" \"$(builtin pwd -W 2>/dev/null || builtin pwd -P)\"\n" +
		"builtin printf '\\n" + m.marker + "\\n' >&2\n"
	written := make(chan error, 1)
	go func() {
		_, err := io.WriteString(s.stdin, script)
		written <- err
	}()
	select {
	case err := <-written:
		if err != nil {
			s.Close()
			return s.result(m, true)
		}
	case <-ctx.Done():
		s.Close()
		result, _ := s.result(m, true)
		return result, ctx.Err()
	}
	select {
	case <-m.done:
		return s.result(m, false)
	case <-s.done:
		return s.result(m, true)
	case <-ctx.Done():
		s.Close()
		result, _ := s.result(m, true)
		return result, ctx.Err()
	}
}

func (s *Shell) result(m *exchange, exited bool) (Outcome, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	text := func(index int) string {
		data := m.out[index]
		if m.seen[index] {
			data = bytes.TrimSuffix(data, []byte{'\n'})
		}
		return strings.ToValidUTF8(string(data), "\uFFFD")
	}
	result := Outcome{ExitCode: -1, Stdout: text(0), Stderr: text(1)}
	if m.seen[0] && m.seen[1] {
		code, cwd, ok := strings.Cut(m.status, ":")
		value, err := strconv.Atoi(code)
		if !ok || err != nil || cwd == "" {
			return result, errors.New("invalid terminal shell response")
		}
		result.ExitCode, result.Cwd = value, cwd
		return result, nil
	}
	if exited && s.cmd.ProcessState != nil {
		result.ExitCode = s.cmd.ProcessState.ExitCode()
	}
	return result, errors.New("terminal shell exited before completing its response")
}

type shellOutput struct {
	shell *Shell
	index int
	line  []byte
}

func (w *shellOutput) Write(data []byte) (int, error) {
	size := len(data)
	for len(data) != 0 {
		line, rest, newline := bytes.Cut(data, []byte{'\n'})
		w.line = appendTail(w.line, line)
		if newline {
			w.collect(true)
		}
		data = rest
	}
	return size, nil
}

func (w *shellOutput) flush() {
	if len(w.line) > 0 {
		w.collect(false)
	}
}

func (w *shellOutput) collect(newline bool) {
	s := w.shell
	s.mu.Lock()
	defer s.mu.Unlock()
	defer func() { w.line = w.line[:0] }()
	m := s.active
	if m == nil || m.seen[w.index] {
		return
	}
	if !m.begun[w.index] {
		m.begun[w.index] = string(bytes.TrimSuffix(w.line, []byte{'\r'})) == m.marker+"_BEGIN"
		return
	}
	if w.index == 0 && bytes.HasPrefix(w.line, []byte(m.marker+":")) {
		m.status = string(bytes.TrimSuffix(w.line[len(m.marker)+1:], []byte{'\r'}))
		m.seen[0] = true
	} else if w.index == 1 && string(bytes.TrimSuffix(w.line, []byte{'\r'})) == m.marker {
		m.seen[1] = true
	} else {
		m.out[w.index] = appendTail(m.out[w.index], w.line)
		if newline {
			m.out[w.index] = appendTail(m.out[w.index], []byte{'\n'})
		}
	}
	if m.seen[0] && m.seen[1] {
		close(m.done)
	}
}

func appendTail(buffer, data []byte) []byte {
	if len(data) >= outputLimit {
		return append(buffer[:0], data[len(data)-outputLimit:]...)
	}
	if drop := len(buffer) + len(data) - outputLimit; drop > 0 {
		buffer = buffer[:copy(buffer, buffer[drop:])]
	}
	return append(buffer, data...)
}
