package tunnel

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"sync"
	"testing"
	"time"

	"devmind-agent-runner-go/internal/protocol"
	"github.com/gorilla/websocket"
)

func TestTunnelRelayRoundTripAndClose(t *testing.T) {
	echo, echoAddr := startEchoServer(t)
	defer echo.Close()

	host, portStr, _ := net.SplitHostPort(echoAddr)
	port, _ := strconv.Atoi(portStr)

	server := startTunnelServer(t, []string{host})
	defer server.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	go Run(ctx, Options{Endpoint: server.URL, Token: "node-token"})

	conn := server.WaitConnection(ctx)

	const streamID = int32(7)
	conn.send(protocol.TunnelFrame{Type: protocol.TunnelOpen, StreamID: streamID, Host: host, Port: uint16(port)})

	ack := conn.recvType(t, protocol.TunnelOpenAck)
	if !ack.OK {
		t.Fatalf("OPEN rejected: %s", ack.Error)
	}

	payload := []byte("hello tunnel")
	conn.send(protocol.TunnelFrame{Type: protocol.TunnelData, StreamID: streamID, Payload: payload})

	got := conn.recvData(t)
	if string(got.Payload) != string(payload) {
		t.Fatalf("echo mismatch: %q", got.Payload)
	}
	conn.drainWindows(streamID)

	conn.send(protocol.TunnelFrame{Type: protocol.TunnelClose, StreamID: streamID})
	conn.recvType(t, protocol.TunnelClose)
}

func TestTunnelRejectsDisallowedHost(t *testing.T) {
	echo, echoAddr := startEchoServer(t)
	defer echo.Close()

	host, portStr, _ := net.SplitHostPort(echoAddr)
	port, _ := strconv.Atoi(portStr)

	server := startTunnelServer(t, []string{"other.example.com"})
	defer server.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	go Run(ctx, Options{Endpoint: server.URL, Token: "node-token"})

	conn := server.WaitConnection(ctx)

	const streamID = int32(1)
	conn.send(protocol.TunnelFrame{Type: protocol.TunnelOpen, StreamID: streamID, Host: host, Port: uint16(port)})

	ack := conn.recvType(t, protocol.TunnelOpenAck)
	if ack.OK || ack.Error == "" {
		t.Fatalf("expected rejected OPEN_ACK, got %+v", ack)
	}
}

func TestTunnelHeartbeatKeepsConnectionAlive(t *testing.T) {
	server := startTunnelServer(t, []string{"example.com"})
	server.heartbeatInterval = 50 * time.Millisecond
	defer server.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()

	go Run(ctx, Options{Endpoint: server.URL, Token: "node-token"})

	conn := server.WaitConnection(ctx)

	select {
	case <-conn.disconnected:
		t.Fatal("tunnel disconnected while heartbeats were active")
	case <-time.After(500 * time.Millisecond):
	}

	pings := conn.pingCount()
	if pings == 0 {
		t.Fatal("expected at least one tunnel_ping")
	}
}

func TestTunnelResetReconnects(t *testing.T) {
	server := startTunnelServer(t, []string{"example.com"})
	defer server.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	reset := make(chan struct{}, 1)
	go Run(ctx, Options{Endpoint: server.URL, Token: "node-token", Reset: reset})

	first := server.WaitConnection(ctx)
	reset <- struct{}{}

	select {
	case <-first.disconnected:
	case <-ctx.Done():
		t.Fatal("reset did not drop the established tunnel")
	}

	second := server.WaitNewConnection(ctx, first)
	if second == nil {
		t.Fatal("tunnel did not reconnect after reset")
	}
}

// ---- test infrastructure ----

type tunnelServer struct {
	*httptest.Server
	URL             *url.URL
	allowedHosts    []string
	upgrader        websocket.Upgrader
	connMu          sync.Mutex
	conn            *serverConn
	heartbeatInterval time.Duration
}

type serverConn struct {
	ws           *websocket.Conn
	mu           sync.Mutex
	recvCh       chan protocol.TunnelFrame
	disconnected chan struct{}
	pings        int
}

func startTunnelServer(t *testing.T, allowedHosts []string) *tunnelServer {
	ts := &tunnelServer{allowedHosts: allowedHosts, heartbeatInterval: 25 * time.Millisecond}
	ts.upgrader.CheckOrigin = func(r *http.Request) bool { return true }
	mux := http.NewServeMux()
	mux.HandleFunc("/ws/agent-tunnel", ts.handleTunnel)
	ts.Server = httptest.NewServer(mux)
	ts.URL, _ = url.Parse("ws://" + ts.Server.Listener.Addr().String() + "/ws/agent-tunnel?token=node-token")
	return ts
}

func (ts *tunnelServer) handleTunnel(w http.ResponseWriter, r *http.Request) {
	if r.URL.Query().Get("token") != "node-token" {
		w.WriteHeader(http.StatusUnauthorized)
		return
	}
	ws, err := ts.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	conn := &serverConn{ws: ws, recvCh: make(chan protocol.TunnelFrame, 16), disconnected: make(chan struct{})}
	ts.connMu.Lock()
	ts.conn = conn
	ts.connMu.Unlock()
	defer close(conn.disconnected)
	defer ws.Close()

	hello := map[string]any{
		"type":                "tunnel_hello",
		"protocolVersion":     21,
		"allowedHosts":        ts.allowedHosts,
		"heartbeatIntervalMs": ts.heartbeatInterval.Milliseconds(),
	}
	_ = ws.WriteJSON(hello)

	go ts.heartbeat(conn)

	for {
		kind, data, err := ws.ReadMessage()
		if err != nil {
			return
		}
		if kind != websocket.BinaryMessage {
			continue
		}
		frame, err := protocol.DecodeTunnelFrame(data)
		if err != nil {
			return
		}
		select {
		case conn.recvCh <- frame:
		default:
		}
	}
}

func (ts *tunnelServer) heartbeat(conn *serverConn) {
	ticker := time.NewTicker(ts.heartbeatInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ticker.C:
			conn.mu.Lock()
			if conn.ws == nil {
				conn.mu.Unlock()
				return
			}
			conn.pings++
			conn.mu.Unlock()
			_ = conn.ws.WriteJSON(map[string]string{"type": "tunnel_ping"})
		case <-conn.disconnected:
			return
		}
	}
}

func (ts *tunnelServer) WaitConnection(ctx context.Context) *serverConn {
	return ts.WaitNewConnection(ctx, nil)
}

// WaitNewConnection 等待一个不同于 previous 的隧道连接建立。
func (ts *tunnelServer) WaitNewConnection(ctx context.Context, previous *serverConn) *serverConn {
	tick := time.NewTicker(10 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-tick.C:
			ts.connMu.Lock()
			c := ts.conn
			ts.connMu.Unlock()
			if c != nil && c != previous {
				return c
			}
		}
	}
}

func (c *serverConn) send(frame protocol.TunnelFrame) {
	wire, _ := frame.Encode()
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.ws != nil {
		_ = c.ws.WriteMessage(websocket.BinaryMessage, wire)
	}
}

func (c *serverConn) recv() protocol.TunnelFrame {
	return <-c.recvCh
}

func (c *serverConn) recvType(t *testing.T, want protocol.TunnelFrameType) protocol.TunnelFrame {
	for {
		frame := c.recv()
		if frame.Type == want {
			return frame
		}
		if frame.Type == protocol.TunnelWindow {
			continue
		}
		t.Fatalf("expected frame type %d, got %+v", want, frame)
	}
}

func (c *serverConn) recvData(t *testing.T) protocol.TunnelFrame {
	return c.recvType(t, protocol.TunnelData)
}

func (c *serverConn) drainWindows(streamID int32) {
	for {
		select {
		case frame := <-c.recvCh:
			if frame.Type != protocol.TunnelWindow || frame.StreamID != streamID {
				c.recvCh <- frame
				return
			}
		case <-time.After(100 * time.Millisecond):
			return
		}
	}
}

func (c *serverConn) pingCount() int {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.pings
}

func startEchoServer(t *testing.T) (net.Listener, string) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				_, _ = io.Copy(c, c)
			}(conn)
		}
	}()
	return ln, ln.Addr().String()
}
