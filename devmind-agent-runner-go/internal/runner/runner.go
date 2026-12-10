package runner

import (
	"context"
	"crypto/tls"
	"log"
	"net/url"
	"regexp"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/toolchain"
	"devmind-agent-runner-go/internal/transfer"
	"devmind-agent-runner-go/internal/tunnel"
	"devmind-agent-runner-go/internal/workspace"
)

const unsupported = "This Go runner does not support this operation"

type frame = protocol.Frame

type Options struct {
	Endpoint               *url.URL
	TLSConfig              *tls.Config
	Token                  string
	Claude                 string
	ClaudeConfigDir        string
	MaxConcurrent          int
	WorkspaceRoot          string
	WorklogRoot            string
	ProjectPaths           map[string]string
	ExecAllowlist          []string
	ExecShell              string
	TerminalAllowlist      []string
	TerminalWriteAllowlist []string
	TerminalAllowRedirect  bool
	TerminalTimeout        time.Duration
	ExecWorkDir            string
	ScanToolPaths          map[string]string
	Labels                 []string
	ToolchainPaths         map[string]string
	ToolchainRefresh       time.Duration
	ServiceName            string
	WindowsService         string
	BuildRetention         time.Duration
	SessionRetention       time.Duration
	WorktreeRetention      time.Duration
	GCInitialDelay         time.Duration
	GCInterval             time.Duration
	Version                string
	Executable             string
	Args                   []string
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
	workspaces, err := workspace.Open(opts.WorkspaceRoot, opts.ProjectPaths)
	if err != nil {
		return err
	}
	defer workspaces.Close()
	r := runner{
		config:     config{opts.Endpoint, opts.Token, opts.Claude, opts.ClaudeConfigDir, opts.MaxConcurrent},
		workspaces: workspaces, version: opts.Version, tlsConfig: opts.TLSConfig, sessions: make(map[string]*session),
		executable: opts.Executable, args: opts.Args,
		workspaceRoot:          opts.WorkspaceRoot,
		worklogRoot:            opts.WorklogRoot,
		execAllowlist:          opts.ExecAllowlist,
		execShell:              opts.ExecShell,
		terminalAllowlist:      opts.TerminalAllowlist,
		terminalWriteAllowlist: opts.TerminalWriteAllowlist,
		terminalAllowRedirect:  opts.TerminalAllowRedirect,
		terminalTimeout:        opts.TerminalTimeout,
		execWorkDir:            opts.ExecWorkDir,
		scanToolPaths:          opts.ScanToolPaths,
		labels:                 opts.Labels,
		toolchainDetector:      toolchain.Detector{Paths: opts.ToolchainPaths},
		toolchainRefresh:       opts.ToolchainRefresh,
		identity:               detectRuntimeIdentity(opts.ServiceName, opts.WindowsService),
		workspaceBytes:         -1,
		buildRetention:         opts.BuildRetention,
		sessionRetention:       workspace.SessionRetention{Sessions: opts.SessionRetention, Worktrees: opts.WorktreeRetention, WorklogRoot: opts.WorklogRoot},
		gcInitialDelay:         opts.GCInitialDelay,
		gcInterval:             opts.GCInterval,
		tunnelReset:            make(chan struct{}, 1),
	}
	r.bindings = openTerminalBindingStore(opts.WorkspaceRoot)
	for key, dir := range r.bindings.entries() {
		// 重启后恢复绑定视图（CAP-115）；目录已消失或换身份的绑定即丢弃。
		if view, err := workspaces.ObservePath(dir); err == nil {
			r.rememberView(key, view)
		} else {
			r.bindings.remove(key)
		}
	}
	r.run(ctx)
	return nil
}

type runner struct {
	config
	nodeProxy         atomic.Pointer[protocol.NodeProxy]
	workspaces        *workspace.Manager
	workspaceRoot     string
	worklogRoot       string
	version           string
	executable        string
	args              []string
	tlsConfig         *tls.Config
	transfers         *transfer.Client
	mu                sync.Mutex
	link              *control.Link
	sessions          map[string]*session
	recentViews       map[string]*workspace.View
	recentIDs         []string
	children          sync.WaitGroup
	pendingBytes      int
	workspaceJobs     int
	packageJobs       map[int64]struct{}
	processJobs       map[string]struct{}
	execAllowlist     []string
	execShell         string
	execWorkDir       string
	scanToolPaths     map[string]string
	execSlots         chan struct{}
	executions        map[string]struct{}
	verifyJobs        map[string]struct{}
	labels            []string
	toolchainDetector toolchain.Detector
	toolchainRefresh  time.Duration
	toolchainSnapshot map[string]string
	toolchainDirty    bool
	identity          runtimeIdentity
	workspaceBytes    int64
	buildRetention    time.Duration
	sessionRetention  workspace.SessionRetention
	gcInitialDelay    time.Duration
	gcInterval        time.Duration

	workspaceMutations     map[*protocol.WorkspaceMutation]struct{}
	terminals              map[string]*terminalSlot
	terminalJobs           int
	terminalCompletions    int
	fileJobs               int
	terminalAllowlist      []string
	terminalWriteAllowlist []string
	terminalAllowRedirect  bool
	terminalTimeout        time.Duration
	// bindings 持久化 CAP-115 终端工作区绑定（term-/req-/sid- 键 → 聚合根目录）
	bindings *terminalBindingStore
	// tunnelReset 容量 1 的重建信号槽（v27 tunnel_reset）；隧道 goroutine 只在连接期消费
	tunnelReset    chan struct{}
	upgradeRunning bool
	runCancel      context.CancelFunc
}

func (r *runner) run(ctx context.Context) {
	ctx, cancel := context.WithCancel(ctx)
	r.runCancel = cancel
	defer cancel()
	r.execSlots = make(chan struct{}, max(1, r.maxConcurrent))
	reconcile, cancel := context.WithTimeout(ctx, 30*time.Second)
	report := r.workspaces.ReconcileSessions(reconcile, r.claude)
	timedOut := reconcile.Err() == context.DeadlineExceeded
	cancel()
	if report.Reaped != 0 || report.Stale != 0 || report.Unresolved != 0 || timedOut {
		log.Printf("session process reconciliation: reaped=%d, stale=%d, unresolved=%d, timedOut=%t",
			report.Reaped, report.Stale, report.Unresolved, timedOut)
	}
	r.transfers = transfer.New(r.endpoint, r.token, r.tlsConfig)
	defer r.transfers.CloseIdleConnections()
	defer r.children.Wait()
	defer func() {
		r.mu.Lock()
		defer r.mu.Unlock()
		for id := range r.terminals {
			r.retireTerminal(id)
		}
	}()
	r.children.Add(2)
	go r.refreshToolchain(ctx)
	go r.refreshWorkspaceUsage(ctx, workspaceUsageInterval)
	if r.gcInterval > 0 && (r.buildRetention > 0 || r.sessionRetention.Sessions > 0 || r.sessionRetention.Worktrees > 0) {
		r.children.Add(1)
		go r.sweepWorkspaces(ctx)
	}
	if r.protocolVersion() >= 21 {
		r.children.Add(1)
		go func() {
			defer r.children.Done()
			tunnel.Run(ctx, tunnel.Options{Endpoint: r.endpoint, TLSConfig: r.tlsConfig, Token: r.token, Reset: r.tunnelReset})
		}()
	}
	control.Run(ctx, control.Options{Endpoint: r.endpoint, TLSConfig: r.tlsConfig, Token: r.token}, control.Callbacks{
		Connected:    r.connected,
		Command:      func(link *control.Link, command protocol.Command) { r.dispatch(ctx, link, command) },
		Disconnected: r.disconnected,
		Heartbeat:    r.heartbeat,
	})
}

func (r *runner) connected(link *control.Link) {
	r.mu.Lock()
	defer r.mu.Unlock()
	active := make([]string, 0, len(r.sessions))
	for id := range r.sessions {
		active = append(active, id)
		r.sessions[id].requestStatus()
	}
	hello := frame{"type": "hello", "os": runtime.GOOS + " / " + runtime.GOARCH,
		"runnerKind": "go", "runnerArch": runtime.GOARCH,
		"capabilities": "claude", "version": r.version, "protocolVersion": r.protocolVersion(), "activeSessions": active}
	if len(r.labels) != 0 {
		hello["labels"] = r.labels
	}
	r.appendToolchain(hello)
	r.appendWorkspaceUsage(hello)
	r.identity.appendHello(hello)
	link.Send(hello)
	r.link = link
}

func (r *runner) protocolVersion() int {
	if r.execShell != "" {
		return protocol.CurrentVersion
	}
	return protocol.Version
}

func (r *runner) disconnected() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.link = nil
}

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
		case (f.Kind != "chat" && f.Kind != "session" && f.Kind != "worklog" && f.Kind != "") ||
			((f.Kind == "chat" || f.Kind == "worklog") && (f.Repo != nil || len(f.Repos) > 0)) ||
			!validLaunchEnv(f.Env) || !r.applyProxy(f.Proxy):
			ack["error"] = unsupported
		case f.Kind == "worklog" && !workspace.ValidWorklogOwner(f.WorklogOwner):
			ack["error"] = "Invalid worklog workspace owner"
		case !workspace.ValidSessionID(command.SessionID) ||
			(f.ResumeSessionID != "" && !resumeID.MatchString(f.ResumeSessionID)):
			ack["error"] = "Invalid session identifier"
		case strings.HasPrefix(f.Model, "-") || strings.HasPrefix(f.PermissionMode, "-"):
			ack["error"] = "Invalid model or permission mode"
		case r.upgradeRunning:
			ack["error"] = "Runner upgrade in progress"
		case s != nil || len(r.sessions) >= r.maxConcurrent:
			ack["error"] = "Session already active or runner at capacity"
		default:
			ack["ok"] = true
			if l.Send(ack) {
				sessionCtx, cancel := context.WithCancel(ctx)
				s = &session{cancel: cancel, input: make(chan protocol.Command, 8)}
				r.sessions[command.SessionID] = s
				r.children.Add(1)
				go r.runSession(ctx, sessionCtx, s, command.SessionID, f, r.nodeProxy.Load())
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
		r.startUpgrade(ctx, l, command.Payload.(*protocol.Upgrade))
	case "exec":
		r.startExec(ctx, l, command)
	case "verify_push", "verify_pack", "verify_patch":
		r.startVerify(ctx, l, command)
	case "pkg":
		r.startPackageInstall(ctx, l, command)
	case "proc":
		r.startManagedProcess(ctx, l, command)
	case "collect_output":
		r.startOutputCollect(ctx, l, s, command.SessionID)
	case "worklog_push":
		if !r.applyProxy(command.Payload.(*protocol.WorkspaceMutation).Proxy) {
			l.Send(frame{"type": "worklog_push_ack", "requestId": command.RequestID, "ok": false, "detail": "Invalid node proxy"})
			return
		}
		l.Send(frame{"type": "worklog_push_ack", "requestId": command.RequestID, "ok": true,
			"detail": "CAP-74 起工作日志推送由服务端执行"})
	case "workspace_release", "workspace_finalize":
		r.startWorkspaceMutation(ctx, l, command, s != nil)
	case "workspace_query":
		r.startWorkspaceQuery(ctx, l, command, s)
	case "terminal_ws_prepare":
		r.startTerminalWsPrepare(ctx, l, command)
	case "workspace_file_write":
		r.startWorkspaceFileWrite(ctx, l, command, s)
	case "terminal_exec":
		r.startTerminalExec(ctx, l, command, s)
	case "terminal_complete":
		r.startTerminalComplete(ctx, l, command, s)
	case "terminal_cancel":
		if slot := r.terminals[command.SessionID]; slot != nil && slot.cancelCommand != nil {
			slot.cancelCommand(errTerminalCancelled)
		}
	case "file":
		r.startFileOperation(ctx, l, command)
	case "tunnel_reset":
		// v27 隧道人工重建：fire-and-forget，非阻塞投递（积存即丢弃，隧道侧幂等）
		select {
		case r.tunnelReset <- struct{}{}:
		default:
		}
	default:
		return
	}
}

func validLaunchEnv(env map[string]string) bool {
	for key, value := range env {
		switch key {
		case "GIT_AUTHOR_NAME", "GIT_AUTHOR_EMAIL", "GIT_COMMITTER_NAME", "GIT_COMMITTER_EMAIL",
			"HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy", "NO_PROXY", "no_proxy":
			if strings.ContainsRune(value, 0) {
				return false
			}
		default:
			return false
		}
	}
	return true
}

func (r *runner) emit(f frame) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.link != nil {
		r.link.Send(f)
	}
}
