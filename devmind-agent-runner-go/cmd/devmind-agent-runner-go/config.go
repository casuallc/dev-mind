package main

import (
	"bytes"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/execjob"
	"devmind-agent-runner-go/internal/runner"
	"devmind-agent-runner-go/internal/toolchain"
)

const tokenEnv = "DEVMIND_RUNNER_TOKEN"
const defaultToolchainRefreshMinutes = 10
const defaultBuildGCHours = 24
const defaultSessionGCDays = 14
const defaultWorktreeGCDays = 7
const defaultGCInitialDelayMinutes = 10
const defaultGCIntervalMinutes = 360

type settings struct {
	ServiceName             string            `json:"serviceName"`
	ServerURL               string            `json:"serverUrl"`
	WorkspaceRoot           string            `json:"workspaceRoot"`
	WorklogRoot             string            `json:"worklogRoot"`
	ProjectPaths            map[string]string `json:"projectPaths"`
	ExecAllowlist           []string          `json:"execAllowlist"`
	ExecShell               string            `json:"execShell"`
	TerminalAllowlist       []string          `json:"terminalAllowlist"`
	TerminalWriteAllowlist  []string          `json:"terminalWriteAllowlist"`
	TerminalAllowRedirect   bool              `json:"terminalAllowRedirect"`
	TerminalTimeoutSec      int               `json:"terminalTimeoutSec"`
	ScanToolPaths           map[string]string `json:"scanToolPaths"`
	WorkDir                 string            `json:"workDir"`
	Labels                  []string          `json:"labels"`
	ToolchainPaths          map[string]string `json:"toolchainPaths"`
	ToolchainRefreshMinutes int               `json:"toolchainRefreshMinutes"`
	BuildGCHours            int               `json:"buildGcHours"`
	SessionGCDays           int               `json:"gcDays"`
	WorktreeGCDays          int               `json:"worktreeGcDays"`
	GCInitialDelayMinutes   int               `json:"gcInitialDelayMinutes"`
	GCIntervalMinutes       int               `json:"gcIntervalMinutes"`
	ClaudePath              string            `json:"claudePath"`
	ClaudeConfigDir         string            `json:"claudeConfigDir"`
	TokenFile               string            `json:"tokenFile"`
	CAFile                  string            `json:"caFile"`
	LogFile                 string            `json:"logFile"`
	MaxConcurrent           int               `json:"maxConcurrent"`
}

func readSettings(path string) (settings, error) {
	cfg := defaultSettings()
	absolute, err := filepath.Abs(path)
	if err != nil {
		return cfg, err
	}
	raw, err := os.ReadFile(absolute)
	if err != nil {
		return cfg, fmt.Errorf("read configuration: %w", err)
	}
	decoder := json.NewDecoder(bytes.NewReader(bytes.TrimPrefix(raw, []byte{0xef, 0xbb, 0xbf})))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&cfg); err != nil {
		return cfg, errors.New("invalid runner configuration JSON")
	}
	if err := decoder.Decode(new(any)); err != io.EOF {
		return cfg, errors.New("expected one configuration object")
	}
	base := filepath.Dir(absolute)
	for _, field := range []*string{&cfg.WorkspaceRoot, &cfg.WorklogRoot, &cfg.WorkDir, &cfg.ClaudeConfigDir, &cfg.TokenFile, &cfg.CAFile, &cfg.LogFile} {
		if *field != "" && !filepath.IsAbs(*field) {
			*field = filepath.Join(base, *field)
		}
	}
	if strings.ContainsAny(cfg.ClaudePath, "/\\") && !filepath.IsAbs(cfg.ClaudePath) {
		cfg.ClaudePath = filepath.Join(base, cfg.ClaudePath)
	}
	if strings.ContainsAny(cfg.ExecShell, "/\\") && !filepath.IsAbs(cfg.ExecShell) {
		cfg.ExecShell = filepath.Join(base, cfg.ExecShell)
	}
	for id, path := range cfg.ProjectPaths {
		if strings.TrimSpace(id) == "" || strings.TrimSpace(path) == "" || strings.ContainsRune(path, 0) {
			return cfg, errors.New("projectPaths requires nonempty project IDs and paths")
		}
		if !filepath.IsAbs(path) {
			cfg.ProjectPaths[id] = filepath.Join(base, path)
		}
	}
	for name, path := range cfg.ScanToolPaths {
		path = strings.TrimSpace(path)
		if !execjob.ValidScanEngine(name) || path == "" || strings.ContainsRune(path, 0) {
			return cfg, errors.New("scanToolPaths requires supported engines and nonempty paths")
		}
		if !filepath.IsAbs(path) {
			path = filepath.Join(base, path)
		}
		cfg.ScanToolPaths[name] = path
	}
	for key, path := range cfg.ToolchainPaths {
		path = strings.TrimSpace(path)
		if !toolchain.ValidKey(key) || path == "" || strings.ContainsRune(path, 0) {
			return cfg, errors.New("toolchainPaths requires supported tool keys and nonempty paths")
		}
		if !filepath.IsAbs(path) {
			path = filepath.Join(base, path)
		}
		cfg.ToolchainPaths[key] = path
	}
	return cfg, nil
}

func defaultSettings() settings {
	return settings{
		ClaudePath: "claude", MaxConcurrent: 2, ToolchainRefreshMinutes: defaultToolchainRefreshMinutes,
		BuildGCHours: defaultBuildGCHours, GCInitialDelayMinutes: defaultGCInitialDelayMinutes,
		GCIntervalMinutes: defaultGCIntervalMinutes,
		SessionGCDays:     defaultSessionGCDays, WorktreeGCDays: defaultWorktreeGCDays,
	}
}

func (cfg settings) options() (runner.Options, error) {
	var opts runner.Options
	if cfg.TerminalTimeoutSec < 0 || cfg.TerminalTimeoutSec > 60 {
		return opts, errors.New("terminalTimeoutSec must be between 0 and 60")
	}
	if cfg.ToolchainRefreshMinutes < 0 || int64(cfg.ToolchainRefreshMinutes) > int64((1<<63-1)/time.Minute) {
		return opts, errors.New("toolchainRefreshMinutes must be a nonnegative duration in minutes")
	}
	if cfg.BuildGCHours < 0 || int64(cfg.BuildGCHours) > int64((1<<63-1)/time.Hour) {
		return opts, errors.New("buildGcHours must be a nonnegative duration in hours")
	}
	const day = 24 * time.Hour
	const maxDays = int((1<<63 - 1) / day)
	if cfg.SessionGCDays < 0 || cfg.SessionGCDays > maxDays || cfg.WorktreeGCDays < 0 || cfg.WorktreeGCDays > maxDays {
		return opts, errors.New("gcDays and worktreeGcDays must be nonnegative durations in days")
	}
	if cfg.GCInitialDelayMinutes < 0 || int64(cfg.GCInitialDelayMinutes) > int64((1<<63-1)/time.Minute) ||
		cfg.GCIntervalMinutes <= 0 || int64(cfg.GCIntervalMinutes) > int64((1<<63-1)/time.Minute) {
		return opts, errors.New("choose a nonnegative gcInitialDelayMinutes and a positive gcIntervalMinutes")
	}
	labels := make([]string, 0, len(cfg.Labels))
	for _, label := range cfg.Labels {
		label = strings.TrimSpace(label)
		if strings.ContainsAny(label, ",\r\n\x00") {
			return opts, errors.New("labels entries must be individual node labels")
		}
		if label != "" {
			labels = append(labels, label)
		}
	}
	endpoint, err := url.Parse(cfg.ServerURL)
	if err != nil || (endpoint.Scheme != "ws" && endpoint.Scheme != "wss") ||
		endpoint.Hostname() == "" || endpoint.User != nil || endpoint.Fragment != "" || endpoint.Query().Has("token") {
		return opts, errors.New("server URL must use ws:// or wss:// and omit user info, token and fragment")
	}
	var tlsConfig *tls.Config
	if cfg.CAFile != "" {
		if endpoint.Scheme != "wss" {
			return opts, errors.New("caFile requires a wss:// server URL")
		}
		certificates, err := os.ReadFile(cfg.CAFile)
		if err != nil {
			return opts, fmt.Errorf("read TLS certificates: %w", err)
		}
		roots := x509.NewCertPool()
		if !roots.AppendCertsFromPEM(certificates) {
			return opts, errors.New("caFile must contain a PEM certificate")
		}
		tlsConfig = &tls.Config{RootCAs: roots}
	}
	token := strings.TrimSpace(os.Getenv(tokenEnv))
	if token == "" && cfg.TokenFile != "" {
		file, err := os.Open(cfg.TokenFile)
		if err != nil {
			return opts, fmt.Errorf("open token file: %w", err)
		}
		defer file.Close()
		raw, err := io.ReadAll(io.LimitReader(file, 4097))
		if err != nil || len(raw) > 4096 {
			return opts, errors.New("cannot read the token file or it exceeds 4096 bytes")
		}
		token = strings.TrimSpace(strings.TrimPrefix(string(raw), "\ufeff"))
	}
	if token == "" || strings.ContainsAny(token, "\r\n\x00") {
		return opts, errors.New("set " + tokenEnv + " or configure a single token in tokenFile")
	}
	if err := os.Unsetenv(tokenEnv); err != nil {
		return opts, errors.New("could not remove the node token from the child environment")
	}
	query := endpoint.Query()
	query.Set("token", token)
	endpoint.RawQuery = query.Encode()

	if cfg.WorkspaceRoot == "" || cfg.MaxConcurrent < 1 || cfg.MaxConcurrent > 16 {
		return opts, errors.New("set workspaceRoot and choose maxConcurrent between 1 and 16")
	}
	executable, err := exec.LookPath(cfg.ClaudePath)
	if err != nil {
		return opts, errors.New("Claude CLI executable unavailable; check claudePath")
	}
	executable, err = filepath.Abs(executable)
	if err != nil {
		return opts, errors.New("could not resolve the Claude CLI executable")
	}
	switch strings.ToLower(filepath.Ext(executable)) {
	case ".cmd", ".bat":
		return opts, errors.New("use the native Claude executable")
	}
	shell := strings.TrimSpace(cfg.ExecShell)
	if shell != "" {
		shell, err = execjob.ResolveShell(shell)
		if err != nil {
			return opts, err
		}
	}
	workspace, err := filepath.Abs(cfg.WorkspaceRoot)
	if err != nil {
		return opts, err
	}
	configDir := cfg.ClaudeConfigDir
	worklog := cfg.WorklogRoot
	if worklog != "" {
		worklog, err = filepath.Abs(worklog)
		if err != nil {
			return opts, err
		}
	}
	if configDir == "" {
		configDir = filepath.Join(workspace, "claude-config")
	}
	configDir, err = filepath.Abs(configDir)
	if err != nil {
		return opts, err
	}
	return runner.Options{
		Endpoint: endpoint, TLSConfig: tlsConfig, Token: token, Claude: executable, ClaudeConfigDir: configDir,
		WorkspaceRoot: workspace, WorklogRoot: worklog, ProjectPaths: cfg.ProjectPaths,
		ExecAllowlist: cfg.ExecAllowlist, MaxConcurrent: cfg.MaxConcurrent, Version: version,
		ExecShell: shell, ExecWorkDir: cfg.WorkDir, ScanToolPaths: cfg.ScanToolPaths,
		TerminalAllowlist: cfg.TerminalAllowlist,
		TerminalWriteAllowlist: cfg.TerminalWriteAllowlist,
		TerminalAllowRedirect:  cfg.TerminalAllowRedirect,
		TerminalTimeout:        time.Duration(cfg.TerminalTimeoutSec) * time.Second,
		Labels:            labels, ToolchainPaths: cfg.ToolchainPaths, ServiceName: cfg.ServiceName,
		ToolchainRefresh:  time.Duration(cfg.ToolchainRefreshMinutes) * time.Minute,
		BuildRetention:    time.Duration(cfg.BuildGCHours) * time.Hour,
		SessionRetention:  time.Duration(cfg.SessionGCDays) * day,
		WorktreeRetention: time.Duration(cfg.WorktreeGCDays) * day,
		GCInitialDelay:    time.Duration(cfg.GCInitialDelayMinutes) * time.Minute,
		GCInterval:        time.Duration(cfg.GCIntervalMinutes) * time.Minute,
	}, nil
}
