package protocol

import (
	"encoding/json"
	"net/url"
	"strings"
)

const (
	Version = 2
	// InputFileVersion 是 v20 台阶：execShell 兼容模式覆盖 v3~v20 的
	// 有效门控帧。保留常量用于版本史对照，实际上报见 TunnelVersion。
	InputFileVersion = 20
	// TunnelVersion 上报即承诺实现 v21 及此前的全部「必须认识」帧，
	// 并在控制连接之外维护 /ws/agent-tunnel 出口隧道。
	TunnelVersion = 21
	// VerifyVersion 是 v22 台阶：verify_push / verify_pack / verify_patch（CAP-73）。
	VerifyVersion = 22
	// TerminalWorkspaceVersion 是 v26 台阶：terminal_ws_prepare 物化终端工作区、
	// workspace_file_write 直写工作区文件（CAP-115）。
	TerminalWorkspaceVersion = 26
	// CurrentVersion 包含 v27 的 tunnel_reset；版本门控按累计能力比较。
	CurrentVersion = 27
	MaxFrame       = 16 << 20

	CloseUnauthorized = 1008
	CloseReplaced     = 4000
)

type Frame = map[string]any

type Command struct {
	Type      string `json:"type"`
	SessionID string `json:"sessionId"`
	RequestID string `json:"requestId"`
	ExecID    string `json:"execId"`

	Payload any `json:"-"`
	Size    int `json:"-"`
}

type TerminalExec struct {
	Command string `json:"command"`
	Cwd     string `json:"cwd"`
}

type TerminalComplete struct {
	Input string `json:"input"`
	Cwd   string `json:"cwd"`
}

type FileOperation struct {
	Op         string   `json:"op"`
	Root       string   `json:"root"`
	Path       string   `json:"path"`
	Roots      []string `json:"roots"`
	Content    *string  `json:"content"`
	NewName    string   `json:"newName"`
	Recursive  bool     `json:"recursive"`
	TransferID string   `json:"transferId"`
	Size       *int64   `json:"size"`
	SHA256     string   `json:"sha256"`
}

type Launch struct {
	ProjectID       string            `json:"projectId"`
	WorkspaceOwner  string            `json:"workspaceOwner"`
	WorklogOwner    string            `json:"worklogOwner"`
	WorkspaceKey    string            `json:"workspaceKey"`
	Kind            string            `json:"kind"`
	TaskSpec        string            `json:"taskSpec"`
	Model           string            `json:"model"`
	PermissionMode  string            `json:"permissionMode"`
	ResumeSessionID string            `json:"resumeSessionId"`
	Repo            *Repository       `json:"repo"`
	Repos           []Repository      `json:"repos"`
	ContextManifest json.RawMessage   `json:"contextManifest"`
	Env             map[string]string `json:"env"`
	Proxy           *NodeProxy        `json:"proxy"`
}

type Repository struct {
	RemoteURL  string `json:"remoteUrl"`
	BaseBranch string `json:"baseBranch"`
	Branch     string `json:"branch"`
	Token      string `json:"token"`
	Name       string `json:"name"`
}

type Input struct {
	Text   string      `json:"text"`
	Images []Image     `json:"images"`
	Files  []InputFile `json:"files"`
}

type Image struct {
	MediaType string `json:"mediaType"`
	Data      string `json:"data"`
}

type InputFile struct {
	ID   string `json:"id"`
	Name string `json:"name"`
	Data string `json:"data"`
}

type Authorize struct {
	Accepted bool   `json:"accepted"`
	Scope    string `json:"scope"`
}

type WorkspaceMutation struct {
	ProjectID          string       `json:"projectId"`
	WorkspaceOwner     string       `json:"workspaceOwner"`
	WorkspaceKey       string       `json:"workspaceKey"`
	Repos              []Repository `json:"repos"`
	DeleteRemoteBranch bool         `json:"deleteRemoteBranch"`
	DiscardChanges     bool         `json:"discardChanges"`
	GitAuthorName      string       `json:"gitAuthorName"`
	GitAuthorEmail     string       `json:"gitAuthorEmail"`
	Proxy              *NodeProxy   `json:"proxy"`
}

type WorkspaceQuery struct {
	Action string `json:"action"`
	Repo   string `json:"repo"`
	Path   string `json:"path"`
}

// TerminalWsPrepare 是 v26 的终端工作区物化帧（CAP-115）。sessionId 与
// workspaceKey 同为 term-/req-/sid- 伪会话标识，ack 回聚合根绝对路径、
// 首仓库分支及各仓库的 {name,path,branch}。
type TerminalWsPrepare struct {
	WorkspaceKey   string       `json:"workspaceKey"`
	ProjectID      string       `json:"projectId"`
	WorkspaceOwner string       `json:"workspaceOwner"`
	Repos          []Repository `json:"repos"`
	Proxy          *NodeProxy   `json:"proxy"`
}

// WorkspaceFileWrite 是 v26 的终端工作区单文件直写帧（CAP-115 M2）。
// ExpectedSha 为空省略乐观锁；冲突时 ack 回 conflict=true 与当前 sha。
type WorkspaceFileWrite struct {
	WorkspaceKey  string `json:"workspaceKey"`
	Path          string `json:"path"`
	ContentBase64 string `json:"contentBase64"`
	ExpectedSha   string `json:"expectedSha"`
}

type Exec struct {
	ProjectID   string            `json:"projectId"`
	WorkspaceID string            `json:"workspaceId"`
	Command     string            `json:"command"`
	WorkingDir  string            `json:"workingDir"`
	TimeoutSec  *int64            `json:"timeoutSec"`
	Env         map[string]string `json:"env"`
	Repo        *BuildRepository  `json:"repo"`
	Bundle      *ExecBundle       `json:"bundle"`
	Proxy       *NodeProxy        `json:"proxy"`
}

type NodeProxy struct {
	URL    string   `json:"url"`
	Scopes []string `json:"scopes"`
}

func (p *NodeProxy) Valid() bool {
	if p == nil || p.URL == "" {
		return true
	}
	u, err := url.Parse(p.URL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") ||
		u.Hostname() == "" || u.User != nil || len(p.Scopes) == 0 {
		return false
	}
	for _, scope := range p.Scopes {
		if scope != "git" && scope != "claude" && scope != "exec" {
			return false
		}
	}
	return true
}

func (p *NodeProxy) For(scope string) string {
	if p != nil {
		for _, next := range p.Scopes {
			if next == scope {
				return p.URL
			}
		}
	}
	return ""
}

type ExecBundle struct {
	Kind string `json:"kind"`
	ID   string `json:"id"`
}

type Upgrade struct {
	Version    string `json:"version"`
	SHA256     string `json:"sha256"`
	SizeBytes  int64  `json:"sizeBytes"`
	Force      bool   `json:"force"`
	RunnerKind string `json:"runnerKind"`
	TargetOS   string `json:"targetOs"`
	TargetArch string `json:"targetArch"`
}

type PackageInstall struct {
	PackageID  int64  `json:"packageId"`
	SHA256     string `json:"sha256"`
	SizeBytes  int64  `json:"sizeBytes"`
	FileName   string `json:"fileName"`
	InstallDir string `json:"installDir"`
}

type ManagedProcess struct {
	Action     string            `json:"action"`
	InstanceID string            `json:"instanceId"`
	Command    string            `json:"command"`
	Workdir    string            `json:"workdir"`
	PIDFile    string            `json:"pidFile"`
	LogFile    string            `json:"logFile"`
	Argv       []string          `json:"argv"`
	Env        map[string]string `json:"env"`
}

type BuildRepository struct {
	RemoteURL string `json:"remoteUrl"`
	Branch    string `json:"branch"`
	Commit    string `json:"commit"`
	Token     string `json:"token"`
}

// VerifyPush 是 CAP-73 会话节点的需求分支推送指令（v22）。
type VerifyPush struct {
	RunID          int64      `json:"runId"`
	ProjectID      string     `json:"projectId"`
	WorkspaceOwner string     `json:"workspaceOwner"`
	WorkspaceKey   string     `json:"workspaceKey"`
	RemoteURL      string     `json:"remoteUrl"`
	Branch         string     `json:"branch"`
	Token          string     `json:"token"`
	TimeoutSec     int64      `json:"timeoutSec"`
	Proxy          *NodeProxy `json:"proxy"`
}

type VerifyStep struct {
	Name       string `json:"name"`
	Command    string `json:"command"`
	WorkingDir string `json:"workingDir"`
}

// VerifyPack 在独立持久 clone 中构建并上传完整部署物树。
type VerifyPack struct {
	RunID          int64             `json:"runId"`
	ProjectID      string            `json:"projectId"`
	WorkspaceKey   string            `json:"workspaceKey"`
	RemoteURL      string            `json:"remoteUrl"`
	Branch         string            `json:"branch"`
	CommitSHA      string            `json:"commitSha"`
	Token          string            `json:"token"`
	Steps          []VerifyStep      `json:"steps"`
	OutputDir      string            `json:"outputDir"`
	Env            map[string]string `json:"env"`
	TimeoutSec     int64             `json:"timeoutSec"`
	BundleMaxBytes int64             `json:"bundleMaxBytes"`
	Proxy          *NodeProxy        `json:"proxy"`
}

// VerifyPatch 将已校验的产物树按本需求清单增量同步到环境目录。
type VerifyPatch struct {
	RunID       int64      `json:"runId"`
	PatchDir    string     `json:"patchDir"`
	PreHook     string     `json:"preHook"`
	PostHook    string     `json:"postHook"`
	ManifestKey string     `json:"manifestKey"`
	TimeoutSec  int64      `json:"timeoutSec"`
	Proxy       *NodeProxy `json:"proxy"`
}

func DecodeCommand(data []byte) (Command, error) {
	var command Command
	if err := json.Unmarshal(data, &command); err != nil {
		return command, err
	}
	switch command.Type {
	case "launch":
		command.Payload = new(Launch)
	case "input":
		command.Payload = new(Input)
	case "authorize":
		command.Payload = new(Authorize)
	case "workspace_release", "workspace_finalize":
		command.Payload = new(WorkspaceMutation)
	case "workspace_query":
		command.Payload = new(WorkspaceQuery)
	case "terminal_ws_prepare":
		command.Payload = new(TerminalWsPrepare)
	case "workspace_file_write":
		command.Payload = new(WorkspaceFileWrite)
	case "terminal_exec":
		command.Payload = new(TerminalExec)
	case "terminal_complete":
		command.Payload = new(TerminalComplete)
	case "file":
		command.Payload = new(FileOperation)
	case "exec":
		command.Payload = new(Exec)
	case "verify_push":
		command.Payload = new(VerifyPush)
	case "verify_pack":
		command.Payload = new(VerifyPack)
	case "verify_patch":
		command.Payload = new(VerifyPatch)
	case "upgrade":
		command.Payload = new(Upgrade)
	case "pkg":
		command.Payload = new(PackageInstall)
	case "proc":
		command.Payload = new(ManagedProcess)
	case "worklog_push":
		command.Payload = new(WorkspaceMutation)
	}
	command.Size = len(data)
	if command.Payload != nil {
		return command, json.Unmarshal(data, command.Payload)
	}
	return command, nil
}

func Present(raw json.RawMessage) bool {
	return len(raw) > 0 && string(raw) != "null"
}

func RedactToken(text, token string) string {
	if token == "" {
		return text
	}
	text = strings.ReplaceAll(text, token, "[redacted]")
	if escaped := url.QueryEscape(token); escaped != token {
		text = strings.ReplaceAll(text, escaped, "[redacted]")
	}
	return text
}
