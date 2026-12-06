package workspace

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestNetworkGitUsesScopedProxy(t *testing.T) {
	requests := make(chan string, 1)
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		select {
		case requests <- req.URL.Host:
		default:
		}
		http.NotFound(w, req)
	}))
	defer proxy.Close()
	t.Setenv("NO_PROXY", "")
	t.Setenv("no_proxy", "")
	const host = "git.fixture.invalid"
	ctx := WithGitProxy(context.Background(), proxy.URL)
	_, err := (Repository{}).networkGit(ctx, 5*time.Second, t.TempDir(), "ls-remote", "http://"+host+"/repo.git")
	if err == nil {
		t.Fatal("fixture proxy returns 404")
	}
	select {
	case got := <-requests:
		if got != host {
			t.Fatalf("proxy received host %q, want %q", got, host)
		}
	default:
		t.Fatal("Git did not use the scoped proxy")
	}
}
