package runner

import (
	"maps"
	"runtime"
	"strings"

	"devmind-agent-runner-go/internal/protocol"
)

// applyProxy keeps the previous values when an older server omits the field.
// A job retains its snapshot even if another command refreshes node settings.
func (r *runner) applyProxy(update *protocol.NodeProxy) bool {
	if !update.Valid() {
		return false
	}
	if update != nil {
		r.nodeProxy.Store(update)
	}
	return true
}

func proxyEnvironment(values map[string]string, url string, loopback bool) map[string]string {
	if url == "" {
		return values
	}
	result := make(map[string]string, len(values)+6)
	maps.Copy(result, values)
	setDefault := func(key, value string) {
		for present := range result {
			if present == key || (runtime.GOOS == "windows" && strings.EqualFold(present, key)) {
				return
			}
		}
		result[key] = value
	}
	for _, key := range []string{"HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy"} {
		setDefault(key, url)
	}
	if loopback {
		setDefault("NO_PROXY", "127.0.0.1,localhost")
		setDefault("no_proxy", "127.0.0.1,localhost")
	}
	return result
}
