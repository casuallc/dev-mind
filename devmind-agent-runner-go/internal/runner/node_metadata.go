package runner

import (
	"context"
	"os"
	"os/user"
	"runtime"
	"strings"
	"time"
	"unicode/utf8"
)

const workspaceUsageInterval = 10 * time.Minute

type runtimeIdentity struct {
	user, mode, name, workDir string
}

func detectRuntimeIdentity(service, windowsService string) runtimeIdentity {
	identity := runtimeIdentity{mode: "process"}
	if account, err := user.Current(); err == nil {
		identity.user = strings.TrimSpace(account.Username)
	}
	identity.workDir, _ = os.Getwd()
	identity.name = strings.TrimSpace(os.Getenv("DEVMIND_RUNNER_SERVICE_NAME"))
	if identity.name == "" {
		identity.name = strings.TrimSpace(service)
	}
	switch {
	case runtime.GOOS == "windows" && windowsService != "":
		identity.mode, identity.name = "windows-service", windowsService
	case runtime.GOOS == "windows" && os.Getenv("DEVMIND_RUNNER_SERVICE") == "1":
		identity.mode = "windows-service"
	case runtime.GOOS == "linux" && strings.TrimSpace(os.Getenv("INVOCATION_ID")) != "":
		identity.mode = "systemd"
	case runtime.GOOS == "darwin" && identity.name != "":
		identity.mode = "launchd"
	}
	return identity
}

func (i runtimeIdentity) appendHello(hello frame) {
	hello["serviceMode"] = i.mode
	for _, field := range []struct {
		key, value string
		max        int
	}{
		{"runUser", i.user, 128},
		{"serviceName", i.name, 128},
		{"workDir", i.workDir, 512},
	} {
		if field.value != "" && utf8.RuneCountInString(field.value) <= field.max {
			hello[field.key] = field.value
		}
	}
}

func (r *runner) refreshWorkspaceUsage(ctx context.Context, interval time.Duration) {
	defer r.children.Done()
	for {
		measure, cancel := context.WithTimeout(ctx, 2*time.Minute)
		size, err := r.workspaces.UsageBytes(measure)
		cancel()
		if ctx.Err() != nil {
			return
		}
		if err == nil {
			r.mu.Lock()
			r.workspaceBytes = size
			r.mu.Unlock()
		}
		timer := time.NewTimer(interval)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-timer.C:
		}
	}
}

// appendWorkspaceUsage is called with r.mu held.
func (r *runner) appendWorkspaceUsage(message frame) {
	if r.workspaceBytes >= 0 {
		message["workspaceBytes"] = r.workspaceBytes
	}
}
