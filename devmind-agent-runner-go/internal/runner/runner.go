package runner

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"sync"
	"time"

	"devmind-agent-runner-go/internal/claude"
	"github.com/gorilla/websocket"
)

const (
	frameLimit   = 16 << 20
	writeTimeout = 10 * time.Second
	unsupported  = "This Go runner supports plain Claude chat only"
)

type frame = map[string]any

type Options struct {
	Endpoint        *url.URL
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
		root:   root, version: opts.Version, sessions: make(map[string]*session),
	}
	r.run(ctx)
	return nil
}

type wireFrame struct {
	Type, SessionID, Kind, TaskSpec, Model, PermissionMode, ResumeSessionID string
	Text, RequestID, Scope, ExecID                                          string
	Accepted                                                                bool
	Images                                                                  []claude.Image
	Repo, ContextManifest                                                   json.RawMessage
	Repos, Files                                                            []json.RawMessage
	Env                                                                     map[string]string
	Proxy                                                                   struct{ URL string }
}

type link struct {
	*websocket.Conn
	out  chan frame
	done chan struct{}
}

type runner struct {
	config
	root         *os.Root
	version      string
	mu           sync.Mutex
	link         *link
	sessions     map[string]*session
	children     sync.WaitGroup
	pendingBytes int
}

func (r *runner) run(ctx context.Context) {
	defer r.children.Wait()
	delay, lastClass := time.Duration(0), -1
	for ctx.Err() == nil {
		connectedFor, code := r.connect(ctx)
		if ctx.Err() != nil {
			return
		}
		initial, maximum := time.Second, 30*time.Second
		switch code {
		case 1008:
			initial, maximum = 30*time.Second, 5*time.Minute
		case 4000:
			initial, maximum = time.Minute, 10*time.Minute
		default:
			code = 0
		}
		if connectedFor >= 10*time.Second || code != lastClass {
			delay = initial
		} else {
			delay = min(2*delay, maximum)
		}
		lastClass = code
		log.Printf("control connection unavailable (class %d), retrying in %s", code, delay)
		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			timer.Stop()
		case <-timer.C:
		}
	}
}

func (r *runner) connect(ctx context.Context) (time.Duration, int) {
	conn, response, err := websocket.DefaultDialer.DialContext(ctx, r.endpoint.String(), nil)
	if err != nil {
		if response != nil {
			response.Body.Close()
			log.Printf("control handshake returned HTTP %d", response.StatusCode)
			if response.StatusCode == 401 || response.StatusCode == 403 {
				return 0, 1008
			}
		} else if ctx.Err() == nil {
			var urlErr *url.Error
			if errors.As(err, &urlErr) {
				err = urlErr.Err
			}
			log.Printf("control dial failed: %s", r.redact(err.Error()))
		}
		return 0, 0
	}
	start := time.Now()
	l := &link{Conn: conn, out: make(chan frame, 128), done: make(chan struct{})}
	conn.SetReadLimit(frameLimit)
	refreshDeadline := func() error { return conn.SetReadDeadline(time.Now().Add(50 * time.Second)) }
	_ = refreshDeadline()
	conn.SetPongHandler(func(string) error { return refreshDeadline() })
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()

	r.mu.Lock()
	active := make([]string, 0, len(r.sessions))
	for id := range r.sessions {
		active = append(active, id)
	}
	r.link = l
	l.enqueue(frame{"type": "hello", "os": runtime.GOOS + " / " + runtime.GOARCH,
		"capabilities": "claude", "version": r.version, "protocolVersion": 1, "activeSessions": active})
	r.mu.Unlock()

	finished := make(chan struct{})
	go func() {
		defer close(finished)
		defer conn.Close()
		l.writeLoop()
	}()
	defer func() {
		r.mu.Lock()
		r.link = nil
		r.mu.Unlock()
		close(l.done)
		conn.Close()
		<-finished
	}()
	log.Print("control WebSocket connected")
	for {
		kind, data, err := conn.ReadMessage()
		if err != nil {
			var closed *websocket.CloseError
			if errors.As(err, &closed) {
				return time.Since(start), closed.Code
			}
			return time.Since(start), 0
		}
		_ = refreshDeadline()
		var command wireFrame
		if kind == websocket.TextMessage && json.Unmarshal(data, &command) == nil {
			r.dispatch(ctx, l, command)
		}
	}
}

func (l *link) writeLoop() {
	ticker := time.NewTicker(15 * time.Second)
	defer ticker.Stop()
	for {
		var next frame
		select {
		case next = <-l.out:
		case <-l.done:
			return
		case <-ticker.C:
			if l.WriteControl(websocket.PingMessage, nil, time.Now().Add(writeTimeout)) != nil {
				return
			}
			next = frame{"type": "heartbeat"}
		}
		_ = l.SetWriteDeadline(time.Now().Add(writeTimeout))
		if l.WriteJSON(next) != nil {
			return
		}
	}
}

// Called under runner.mu. Force a reconnect on overflow so hello can reconcile
// sessions whose exit frames could not be delivered.
func (l *link) enqueue(f frame) bool {
	select {
	case l.out <- f:
		return true
	default:
		l.Close()
		return false
	}
}

var sessionID = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,100}$`)
var resumeID = regexp.MustCompile(`^[[:xdigit:]]{8}-[[:xdigit:]]{4}-[[:xdigit:]]{4}-[[:xdigit:]]{4}-[[:xdigit:]]{12}$`)

func (r *runner) dispatch(ctx context.Context, l *link, f wireFrame) {
	r.mu.Lock()
	defer r.mu.Unlock()
	s := r.sessions[f.SessionID]
	switch f.Type {
	case "launch":
		ack := frame{"type": "launched", "sessionId": f.SessionID, "ok": false}
		switch {
		case f.Kind != "chat" || present(f.Repo) || len(f.Repos) > 0 || present(f.ContextManifest) ||
			len(f.Env) > 0 || f.Proxy.URL != "":
			ack["error"] = unsupported
		case !sessionID.MatchString(f.SessionID) || !filepath.IsLocal(f.SessionID) ||
			(f.ResumeSessionID != "" && !resumeID.MatchString(f.ResumeSessionID)):
			ack["error"] = "Invalid session identifier"
		case strings.HasPrefix(f.Model, "-") || strings.HasPrefix(f.PermissionMode, "-"):
			ack["error"] = "Invalid model or permission mode"
		case s != nil || len(r.sessions) >= r.maxConcurrent:
			ack["error"] = "Session already active or runner at capacity"
		default:
			ack["ok"] = true
			if l.enqueue(ack) {
				sessionCtx, cancel := context.WithCancel(ctx)
				s = &session{cancel: cancel, input: make(chan []byte, 8)}
				r.sessions[f.SessionID] = s
				r.children.Add(1)
				go r.runSession(sessionCtx, s, f)
			}
			return
		}
		l.enqueue(ack)
	case "input", "authorize":
		if s == nil || s.inputFinished {
			return
		}
		if len(f.Files) > 0 {
			l.enqueue(event(f.SessionID, "error", "File attachments require the Java runner", "stderr", nil))
			s.cancel()
			return
		}
		line, _ := json.Marshal(inputMessage(f))
		line = append(line, '\n')
		if len(s.input) == cap(s.input) || len(line)+r.pendingBytes > frameLimit {
			l.enqueue(event(f.SessionID, "error", "Claude input queue limit reached", "stderr", nil))
			s.cancel()
			return
		}
		r.pendingBytes += len(line)
		s.input <- line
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
		l.enqueue(frame{"type": "upgrade_ack", "ok": false, "reason": "Install the Go binary manually"})
	case "exec":
		l.enqueue(frame{"type": "exec_exit", "execId": f.ExecID, "code": -1, "error": unsupported})
	case "collect_output":
		l.enqueue(frame{"type": "output_collected", "sessionId": f.SessionID, "ok": false, "error": unsupported})
	default:
		if ack, ok := unsupportedRequests[f.Type]; ok {
			l.enqueue(frame{"type": ack, "requestId": f.RequestID, "ok": false, "error": unsupported})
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

func present(raw json.RawMessage) bool {
	return len(raw) > 0 && string(raw) != "null"
}

func (r *runner) emit(f frame) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.link != nil {
		r.link.enqueue(f)
	}
}
