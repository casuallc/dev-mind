package transfer

import (
	"bytes"
	"context"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

func transferFixture(t *testing.T, handler http.Handler) (*Client, *httptest.Server) {
	t.Helper()
	server := httptest.NewServer(handler)
	endpoint, err := url.Parse("ws" + strings.TrimPrefix(server.URL, "http") + "/ws/agent")
	if err != nil {
		server.Close()
		t.Fatal(err)
	}
	client := New(endpoint, "node-secret", nil)
	t.Cleanup(func() {
		client.CloseIdleConnections()
		server.Close()
	})
	return client, server
}

func TestVerifyArtifactUploadAndBoundedDownload(t *testing.T) {
	var uploaded []byte
	client, _ := transferFixture(t, http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.URL.Query().Get("token") != "node-secret" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		switch req.URL.Path {
		case "/upload":
			if req.Method != http.MethodPost || req.Header.Get("Content-Type") != "application/zip" || req.ContentLength != 4 {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
			uploaded, _ = io.ReadAll(req.Body)
		case "/download":
			_, _ = w.Write([]byte("artifact"))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	if err := client.UploadArtifact(context.Background(), "/upload", strings.NewReader("zip!"), 4, time.Second); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(uploaded, []byte("zip!")) {
		t.Fatalf("uploaded body = %q", uploaded)
	}
	var downloaded bytes.Buffer
	size, err := client.DownloadTo(context.Background(), "/download", 8, time.Second, &downloaded)
	if err != nil || size != 8 || downloaded.String() != "artifact" {
		t.Fatalf("download = %d, %q, %v", size, downloaded.String(), err)
	}
	if _, err := client.DownloadTo(context.Background(), "/download", 4, time.Second, io.Discard); err == nil {
		t.Fatal("oversized artifact download succeeded")
	}
}

func TestArtifactTransportErrorsDoNotLeakNodeToken(t *testing.T) {
	client, server := transferFixture(t, http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {}))
	server.Close()
	if err := client.UploadArtifact(context.Background(), "/upload?token=node-secret", strings.NewReader("zip"), 3, 100*time.Millisecond); err == nil || strings.Contains(err.Error(), "node-secret") {
		t.Fatalf("upload error leaked credentials: %v", err)
	}
	if _, err := client.DownloadTo(context.Background(), "/download", 10, 100*time.Millisecond, io.Discard); err == nil || strings.Contains(err.Error(), "node-secret") {
		t.Fatalf("download error leaked credentials: %v", err)
	}
}
