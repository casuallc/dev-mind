package runner

import (
	"runtime"
	"testing"

	"devmind-agent-runner-go/internal/protocol"
)

func TestNodeProxyUpdates(t *testing.T) {
	r := &runner{}
	initial := &protocol.NodeProxy{URL: "http://127.0.0.1:8080", Scopes: []string{"git", "claude"}}
	if !r.applyProxy(initial) || !r.applyProxy(nil) || r.nodeProxy.Load() != initial {
		t.Fatal("omitted proxy should preserve prior settings")
	}
	if initial.For("git") != initial.URL || initial.For("exec") != "" {
		t.Fatal("proxy scope was ignored")
	}
	invalid := []*protocol.NodeProxy{
		{URL: "http://user:secret@127.0.0.1:8080", Scopes: []string{"git"}},
		{URL: "file:///tmp/proxy", Scopes: []string{"git"}},
		{URL: initial.URL, Scopes: []string{"unsupported"}},
	}
	for i, update := range invalid {
		if r.applyProxy(update) || r.nodeProxy.Load() != initial {
			t.Fatalf("invalid update %d replaced the active proxy", i)
		}
	}
	if !r.applyProxy(&protocol.NodeProxy{}) || r.nodeProxy.Load().For("git") != "" {
		t.Fatal("explicit empty proxy should clear prior settings")
	}
}

func TestProxyEnvironment(t *testing.T) {
	const proxy = "http://127.0.0.1:8080"
	explicit := map[string]string{"HTTPS_PROXY": "explicit"}
	claude := proxyEnvironment(explicit, proxy, true)
	if claude["HTTP_PROXY"] != proxy || claude["HTTPS_PROXY"] != "explicit" ||
		claude["NO_PROXY"] != "127.0.0.1,localhost" || len(explicit) != 1 {
		t.Fatalf("unexpected Claude environment: %v", claude)
	}
	if runtime.GOOS != "windows" && claude["https_proxy"] != proxy {
		t.Fatal("Unix tools require lowercase proxy variables as well")
	}
	exec := proxyEnvironment(nil, proxy, false)
	if exec["HTTPS_PROXY"] != proxy || exec["NO_PROXY"] != "" {
		t.Fatalf("unexpected exec environment: %v", exec)
	}
}
