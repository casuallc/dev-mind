package workspace

import (
	"context"
	"encoding/base64"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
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

func TestGitFailureBoundsAndRedactsDiagnostic(t *testing.T) {
	const (
		username = "fixture user/name"
		password = "fixture password/with spaces"
		token    = "fixture-token"
	)
	proxy := "http://" + url.UserPassword(username, password).String() + "@proxy.fixture.invalid:8443"
	gitBasic := base64.StdEncoding.EncodeToString([]byte("oauth2:" + token))
	proxyBasic := base64.StdEncoding.EncodeToString([]byte(username + ":" + password))
	stderr := strings.Repeat("x", 4096) + "\nproxy=" + proxy + " token=" + token +
		"\nquery escaped=" + url.QueryEscape(password) +
		"\nAuthorization: Basic " + gitBasic + "\nProxy-Authorization: Basic " + proxyBasic +
		"\nfinal diagnostic"
	err := gitFailure([]string{"-c", "core.longpaths=true", "-c", "http.proxy=" + proxy, "fetch", "origin"},
		"", stderr, []string{token, gitBasic, proxy, proxyBasic, username, password})
	if err == nil {
		t.Fatal("expected Git failure")
	}
	message := err.Error()
	if !strings.HasPrefix(message, "git fetch failed:") || !strings.HasSuffix(message, "final diagnostic") {
		t.Fatalf("unexpected Git diagnostic: %v", err)
	}
	if len([]rune(message)) > 2200 {
		t.Fatalf("unbounded Git diagnostic: %d runes", len([]rune(message)))
	}
	for _, secret := range []string{token, username, password, gitBasic, proxyBasic,
		url.QueryEscape(username), url.PathEscape(username),
		url.QueryEscape(password), url.PathEscape(password)} {
		if strings.Contains(message, secret) {
			t.Fatalf("Git diagnostic leaked %q: %v", secret, err)
		}
	}
}

func TestNetworkGitFailureIdentifiesCommandAndRedactsCredentials(t *testing.T) {
	const (
		proxyUser = "fixture-proxy-user"
		proxyPass = "fixture-proxy-password"
		token     = "fixture-git-token"
	)
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		http.Error(w, "fixture proxy rejected request", http.StatusBadGateway)
	}))
	defer proxy.Close()
	t.Setenv("NO_PROXY", "")
	t.Setenv("no_proxy", "")
	// curl tracing demonstrates the redaction boundary even when Git prints
	// derived Basic credentials instead of their raw forms.
	t.Setenv("GIT_TRACE_CURL", "1")
	proxyURL := "http://" + proxyUser + ":" + proxyPass + "@" + strings.TrimPrefix(proxy.URL, "http://")
	repo := Repository{RemoteURL: "http://git.fixture.invalid/repo.git", Token: token}

	_, err := repo.networkGit(WithGitProxy(context.Background(), proxyURL), 5*time.Second,
		t.TempDir(), "ls-remote", repo.RemoteURL)
	if err == nil {
		t.Fatal("fixture proxy unexpectedly allowed Git fetch")
	}
	message := err.Error()
	if !strings.Contains(message, "git ls-remote failed") {
		t.Fatalf("Git failure did not identify the real subcommand: %v", err)
	}
	if strings.Contains(message, "git -c failed") {
		t.Fatalf("proxy configuration was misreported as the Git subcommand: %v", err)
	}
	if !strings.Contains(message, "fixture proxy rejected request") {
		t.Fatalf("Git failure discarded its diagnostic: %v", err)
	}
	for _, secret := range []string{proxyUser, proxyPass, token,
		base64.StdEncoding.EncodeToString([]byte(proxyUser + ":" + proxyPass)),
		base64.StdEncoding.EncodeToString([]byte("oauth2:" + token))} {
		if strings.Contains(message, secret) {
			t.Fatalf("Git failure leaked credential %q: %v", secret, err)
		}
	}
}
