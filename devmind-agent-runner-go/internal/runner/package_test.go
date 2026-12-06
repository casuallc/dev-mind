package runner

import (
	"context"
	"crypto/sha256"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/gorilla/websocket"
)

func TestClassificationPackageFrames(t *testing.T) {
	updates := make(chan []byte, 1)
	incoming := make(chan *websocket.Conn, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.URL.Query().Get("token") != "fixture-token" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		switch req.URL.Path {
		case "/ws/agent":
			upgrader := websocket.Upgrader{}
			if conn, err := upgrader.Upgrade(w, req, nil); err == nil {
				incoming <- conn
			}
		case "/api/agent/classify/packages/1":
			select {
			case body := <-updates:
				_, _ = w.Write(body)
			case <-req.Context().Done():
			}
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer server.Close()
	endpoint, err := url.Parse("ws" + strings.TrimPrefix(server.URL, "http") + "/ws/agent?token=fixture-token")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		done <- Run(ctx, Options{Endpoint: endpoint, Token: "fixture-token", WorkspaceRoot: dir, MaxConcurrent: 1})
	}()
	defer func() {
		cancel()
		if err := <-done; err != nil {
			t.Error(err)
		}
	}()
	conn := nextConnection(t, incoming)
	defer conn.Close()
	nextFrame(t, conn, "hello")

	install := func(requestID, dest string, body []byte, digest string, download bool) frame {
		t.Helper()
		if download {
			updates <- body
		}
		sendFrame(t, conn, frame{"type": "pkg", "requestId": requestID, "packageId": 1,
			"sha256": digest, "sizeBytes": len(body), "fileName": "fixture.zip", "installDir": dest})
		ack := nextFrame(t, conn, "pkg_ack")
		if ack["requestId"] != requestID {
			t.Fatalf("unexpected package ack: %v", ack)
		}
		return ack
	}
	const target = "packages/pkg-1"
	installed := filepath.Join(dir, "classify", filepath.FromSlash(target))
	first := zipFixture(t, map[string]string{"model/weights.txt": "first"})
	firstHash := fmt.Sprintf("%x", sha256.Sum256(first))
	sendFrame(t, conn, frame{"type": "pkg", "requestId": "first", "packageId": 1,
		"sha256": firstHash, "sizeBytes": len(first), "fileName": "fixture.zip", "installDir": target})
	if ack := install("duplicate", target, first, firstHash, false); ack["ok"] != false {
		t.Fatalf("duplicate package install accepted: %v", ack)
	}
	updates <- first
	if ack := nextFrame(t, conn, "pkg_ack"); ack["requestId"] != "first" || ack["ok"] != true || ack["installDir"] != installed {
		t.Fatalf("package install failed: %v", ack)
	}
	assertFile(t, installed, "model/weights.txt", "first")
	assertFile(t, dir, "classify/packages/pkg-1.sha256", firstHash+"  fixture.zip\n")

	invalid := zipFixture(t, map[string]string{"../escaped.txt": "outside"})
	if ack := install("traversal", target, invalid, fmt.Sprintf("%x", sha256.Sum256(invalid)), true); ack["ok"] != false {
		t.Fatalf("out-of-root archive entry accepted: %v", ack)
	}
	if ack := install("destination", "run/inst-1", first, firstHash, false); ack["ok"] != false {
		t.Fatalf("unexpected install destination accepted: %v", ack)
	}
	second := zipFixture(t, map[string]string{"model/data.txt": "second"})
	if ack := install("checksum", target, second, firstHash, true); ack["ok"] != false {
		t.Fatalf("mismatched archive accepted: %v", ack)
	}
	assertFile(t, installed, "model/weights.txt", "first")
	assertFile(t, dir, "classify/packages/pkg-1.sha256", firstHash+"  fixture.zip\n")

	secondHash := fmt.Sprintf("%x", sha256.Sum256(second))
	if ack := install("replace", target, second, secondHash, true); ack["ok"] != true {
		t.Fatalf("package replacement failed: %v", ack)
	}
	assertFile(t, installed, "model/data.txt", "second")
	assertFile(t, dir, "classify/packages/pkg-1.sha256", secondHash+"  fixture.zip\n")
	for _, stale := range []string{"pkg-1.old", "pkg-1.tmp", "escaped.txt"} {
		if _, err := os.Lstat(filepath.Join(filepath.Dir(installed), stale)); !os.IsNotExist(err) {
			t.Fatalf("unexpected installation artifact %s: %v", stale, err)
		}
	}
	if _, err := os.Lstat(filepath.Join(installed, "model", "weights.txt")); !os.IsNotExist(err) {
		t.Fatalf("previous installation still present: %v", err)
	}
}
