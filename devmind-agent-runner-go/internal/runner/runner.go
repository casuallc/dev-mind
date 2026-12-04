package runner

import (
	"context"
	"crypto/tls"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"sync"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/transfer"
)

const unsupported = "This Go runner supports Claude chat only"

type frame = protocol.Frame

type Options struct {
	Endpoint        *url.URL
	TLSConfig       *tls.Config
	Token           string
	Claude          string
	ClaudeConfigDir string
	MaxConcurrent   int
	WorkspaceRoot   string
	Version         string
}

type config struct {
	endpoint        *url.URL
	token           string
	claude          string
	claudeConfigDir string
	maxConcurrent   int
}

// Run manages the workspace and blocks until the host cancels the runner.
func Run(ctx context.Context, opts Options) error {
	chatRoot := filepath.Join(opts.WorkspaceRoot, "_chat")
	if err := os.MkdirAll(chatRoot, 0700); err != nil {
		return fmt.Errorf("create workspace: %w", err)
	}
	root, err := os.OpenRoot(chatRoot)
	if err != nil {
		return fmt.Errorf("open workspace: %w", err)
	}
	defer root.Close()
	r := runner{
		config: config{opts.Endpoint, opts.Token, opts.Claude, opts.ClaudeConfigDir, opts.MaxConcurrent},
		root:   root, version: opts.Version, tlsConfig: opts.TLSConfig, sessions: make(map[string]*session),
	}
	r.run(ctx)
	return nil
}

type runner struct {
	config
	root         *os.Root
	version      string
	tlsConfig    *tls.Config
	transfers    *transfer.Client
	mu           sync.Mutex
	link         *control.Link
	sessions     map[string]*session
	children     sync.WaitGroup
	pendingBytes int
}

func (r *runner) run(ctx context.Context) {
	r.transfers = transfer.New(r.endpoint, r.token, r.tlsConfig)
	defer r.transfers.CloseIdleConnections()
	defer r.children.Wait()
	control.Run(ctx, control.Options{Endpoint: r.endpoint, TLSConfig: r.tlsConfig, Token: r.token}, control.Callbacks{
		Connected:    r.connected,
		Command:      func(link *control.Link, command protocol.Command) { r.dispatch(ctx, link, command) },
		Disconnected: r.disconnected,
	})
}

func (r *runner) connected(link *control.Link) {
	r.mu.Lock()
	defer r.mu.Unlock()
	active := make([]string, 0, len(r.sessions))
	for id := range r.sessions {
		active = append(active, id)
	}
	link.Send(frame{"type": "hello", "os": runtime.GOOS + " / " + runtime.GOARCH,
		"capabilities": "claude", "version": r.version, "protocolVersion": protocol.Version, "activeSessions": active})
	r.link = link
}

func (r *runner) disconnected() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.link = nil
}

var sessionID = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,100}$`)
var resumeID = regexp.MustCompile(`^[[:xdigit:]]{8}-[[:xdigit:]]{4}-[[:xdigit:]]{4}-[[:xdigit:]]{4}-[[:xdigit:]]{12}$`)

func (r *runner) dispatch(ctx context.Context, l *control.Link, command protocol.Command) {
	r.mu.Lock()
	defer r.mu.Unlock()
	s := r.sessions[command.SessionID]
	switch command.Type {
	case "launch":
		f := command.Payload.(*protocol.Launch)
		ack := frame{"type": "launched", "sessionId": command.SessionID, "ok": false}
		switch {
		case f.Kind != "chat" || protocol.Present(f.Repo) || len(f.Repos) > 0 ||
			len(f.Env) > 0 || f.Proxy.URL != "":
			ack["error"] = unsupported
		case !sessionID.MatchString(command.SessionID) || !filepath.IsLocal(command.SessionID) ||
			(f.ResumeSessionID != "" && !resumeID.MatchString(f.ResumeSessionID)):
			ack["error"] = "Invalid session identifier"
		case strings.HasPrefix(f.Model, "-") || strings.HasPrefix(f.PermissionMode, "-"):
			ack["error"] = "Invalid model or permission mode"
		case s != nil || len(r.sessions) >= r.maxConcurrent:
			ack["error"] = "Session already active or runner at capacity"
		default:
			ack["ok"] = true
			if l.Send(ack) {
				sessionCtx, cancel := context.WithCancel(ctx)
				s = &session{cancel: cancel, input: make(chan protocol.Command, 8)}
				r.sessions[command.SessionID] = s
				r.children.Add(1)
				go r.runSession(sessionCtx, s, command.SessionID, f)
			}
			return
		}
		l.Send(ack)
	case "input", "authorize":
		if s == nil || s.inputFinished {
			return
		}
		if len(s.input) == cap(s.input) || command.Size+r.pendingBytes > protocol.MaxFrame {
			l.Send(event(command.SessionID, "error", "Claude input queue limit reached", "stderr", nil))
			s.cancel()
			return
		}
		r.pendingBytes += command.Size
		s.input <- command
	case "finish":
		if s != nil && !s.inputFinished {
			s.inputFinished = true
			close(s.input)
		}
	case "kill", "suspend":
		if s != nil {
			s.cancel()
		}
	case "upgrade":
		l.Send(frame{"type": "upgrade_ack", "ok": false, "reason": "Install the Go binary manually"})
	case "exec":
		l.Send(frame{"type": "exec_exit", "execId": command.ExecID, "code": -1, "error": unsupported})
	case "collect_output":
		l.Send(frame{"type": "output_collected", "sessionId": command.SessionID, "ok": false, "error": unsupported})
	default:
		if ack, ok := unsupportedRequests[command.Type]; ok {
			l.Send(frame{"type": ack, "requestId": command.RequestID, "ok": false, "error": unsupported})
		}
	}
}

var unsupportedRequests = map[string]string{
	"file": "file_ack", "proc": "proc_ack", "pkg": "pkg_ack",
	"terminal_exec": "terminal_exec_ack", "terminal_complete": "terminal_complete_ack",
	"terminal_ws_prepare": "terminal_ws_prepare_ack", "workspace_file_write": "workspace_file_write_ack",
	"workspace_finalize": "workspace_finalize_ack", "workspace_release": "workspace_release_ack",
	"workspace_query": "workspace_query_ack", "worklog_push": "worklog_push_ack",
	"verify_push": "verify_ack", "verify_pack": "verify_ack", "verify_patch": "verify_ack",
}

func (r *runner) emit(f frame) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.link != nil {
		r.link.Send(f)
	}
}
