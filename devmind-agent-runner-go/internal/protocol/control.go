package protocol

import (
	"encoding/json"
	"net/url"
	"strings"
)

const (
	Version        = 2
	WorklogVersion = 5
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
	Proxy           struct {
		URL string `json:"url"`
	} `json:"proxy"`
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
	Proxy              struct {
		URL string `json:"url"`
	} `json:"proxy"`
}

type WorkspaceQuery struct {
	Action string `json:"action"`
	Repo   string `json:"repo"`
	Path   string `json:"path"`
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
	Proxy       struct {
		URL string `json:"url"`
	} `json:"proxy"`
}

type ExecBundle struct {
	Kind string `json:"kind"`
	ID   string `json:"id"`
}

type BuildRepository struct {
	RemoteURL string `json:"remoteUrl"`
	Branch    string `json:"branch"`
	Commit    string `json:"commit"`
	Token     string `json:"token"`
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
	case "exec":
		command.Payload = new(Exec)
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
