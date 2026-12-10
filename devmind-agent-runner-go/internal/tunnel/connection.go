package tunnel

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"log"
	"net"
	"net/url"
	"path"
	"strconv"
	"strings"
	"sync"
	"time"

	"devmind-agent-runner-go/internal/protocol"
	"github.com/gorilla/websocket"
)

const (
	helloTimeout   = 30 * time.Second
	silenceTimeout = 75 * time.Second
	writeTimeout   = 10 * time.Second
	maxStreams     = 256
)

type Options struct {
	Endpoint  *url.URL
	TLSConfig *tls.Config
	Token     string
	// Reset 每收到一个信号就断开当前隧道连接并重连（协议 v27 tunnel_reset 人工重建，
	// 应对主通道健康但隧道通道僵尸的假死场景）。仅在连接建立期间消费信号；
	// 未连接期间的积存信号在下次拨号前丢弃，等效 Java forceReconnect 的幂等空转。
	Reset <-chan struct{}
}

func tunnelEndpoint(control *url.URL) url.URL {
	endpoint := *control
	endpoint.Path = path.Join(path.Dir(control.Path), "agent-tunnel")
	endpoint.RawPath = ""
	return endpoint
}

// Run maintains the independent egress connection until ctx is cancelled.
func Run(ctx context.Context, opts Options) {
	endpoint := tunnelEndpoint(opts.Endpoint)
	dialer := *websocket.DefaultDialer
	dialer.TLSClientConfig = opts.TLSConfig
	var delay time.Duration
	var lastCode int
	for ctx.Err() == nil {
		// 拨号前丢弃未连接期间积存的重建信号：隧道本就在重连循环里
		select {
		case <-opts.Reset:
		default:
		}
		start := time.Now()
		code := connect(ctx, dialer, &endpoint, opts.Token, opts.Reset)
		if ctx.Err() != nil {
			return
		}
		initial, maximum := time.Second, 30*time.Second
		if code == protocol.CloseUnauthorized {
			initial, maximum = 30*time.Second, 5*time.Minute
		}
		if delay == 0 || lastCode != code || time.Since(start) >= 10*time.Second {
			delay = initial
		} else {
			delay = min(delay*2, maximum)
		}
		lastCode = code
		log.Printf("egress tunnel disconnected (class %d), retrying in %s", code, delay)
		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			timer.Stop()
		case <-timer.C:
		}
	}
}

func connect(ctx context.Context, dialer websocket.Dialer, endpoint *url.URL, token string, reset <-chan struct{}) int {
	ws, response, err := dialer.DialContext(ctx, endpoint.String(), nil)
	if err != nil {
		if response != nil {
			response.Body.Close()
			if response.StatusCode == 401 || response.StatusCode == 403 {
				return protocol.CloseUnauthorized
			}
			log.Printf("egress tunnel handshake returned HTTP %d", response.StatusCode)
		} else if ctx.Err() == nil {
			var urlErr *url.Error
			if errors.As(err, &urlErr) {
				err = urlErr.Err
			}
			log.Printf("egress tunnel dial failed: %s", protocol.RedactToken(err.Error(), token))
		}
		return 0
	}
	return serve(ctx, ws, reset)
}

type connection struct {
	ctx     context.Context
	cancel  context.CancelFunc
	out     chan []byte
	mu      sync.Mutex
	streams map[int32]*stream
	workers sync.WaitGroup
	allowed allowlist
}

func serve(parent context.Context, ws *websocket.Conn, reset <-chan struct{}) int {
	ctx, cancel := context.WithCancel(parent)
	link := &connection{ctx: ctx, cancel: cancel, out: make(chan []byte, 256), streams: make(map[int32]*stream)}
	stop := context.AfterFunc(ctx, func() { ws.Close() })
	// 隧道人工重建（v27）：断开当前连接，Run 的重连循环随即接管
	go func() {
		select {
		case <-ctx.Done():
		case <-reset:
			log.Printf("egress tunnel reset requested, reconnecting")
			ws.Close()
		}
	}()
	writerDone := make(chan struct{})
	go func() {
		defer close(writerDone)
		defer cancel()
		for {
			select {
			case <-ctx.Done():
				return
			case wire := <-link.out:
				_ = ws.SetWriteDeadline(time.Now().Add(writeTimeout))
				if err := ws.WriteMessage(websocket.BinaryMessage, wire); err != nil {
					return
				}
			}
		}
	}()
	defer func() {
		cancel()
		ws.Close()
		stop()
		<-writerDone
		link.workers.Wait()
	}()
	ws.SetReadLimit(protocol.MaxFrame)
	_ = ws.SetReadDeadline(time.Now().Add(helloTimeout))
	hello, heartbeat := false, false
	for {
		kind, wire, err := ws.ReadMessage()
		if err != nil {
			if websocket.IsCloseError(err, protocol.CloseUnauthorized) {
				return protocol.CloseUnauthorized
			}
			return 0
		}
		switch kind {
		case websocket.TextMessage:
			var message struct {
				Type                string   `json:"type"`
				AllowedHosts        []string `json:"allowedHosts"`
				HeartbeatIntervalMS int64    `json:"heartbeatIntervalMs"`
			}
			if json.Unmarshal(wire, &message) == nil {
				switch message.Type {
				case "tunnel_hello":
					hello = true
					heartbeat = heartbeat || message.HeartbeatIntervalMS > 0
					link.allowed = newAllowlist(message.AllowedHosts)
				case "tunnel_ping":
					heartbeat = true
				}
			}
		case websocket.BinaryMessage:
			frame, err := protocol.DecodeTunnelFrame(wire)
			if err != nil || !link.dispatch(frame) {
				return 0
			}
		}
		if hello {
			deadline := time.Time{}
			if heartbeat {
				deadline = time.Now().Add(silenceTimeout)
			}
			_ = ws.SetReadDeadline(deadline)
		}
	}
}

// send never blocks the read loop. A full queue invalidates the connection
// because peers must receive ordered DATA, credit, and terminal frames.
func (c *connection) send(frame protocol.TunnelFrame) bool {
	if c.ctx.Err() != nil {
		return false
	}
	wire, err := frame.Encode()
	if err != nil {
		c.cancel()
		return false
	}
	select {
	case c.out <- wire:
		return true
	default:
		c.cancel()
		return false
	}
}

func (c *connection) dispatch(frame protocol.TunnelFrame) bool {
	if frame.Type == protocol.TunnelOpen {
		c.open(frame)
		return true
	}
	if frame.Type == protocol.TunnelOpenAck {
		return false
	}
	c.mu.Lock()
	s := c.streams[frame.StreamID]
	c.mu.Unlock()
	if s != nil {
		switch frame.Type {
		case protocol.TunnelData, protocol.TunnelClose, protocol.TunnelWindow:
			if !s.receive(frame) {
				s.fail("隧道流状态或流控额度无效")
			}
		case protocol.TunnelReset:
			s.cancel()
		}
	}
	return true
}

func (c *connection) open(frame protocol.TunnelFrame) {
	fail := protocol.TunnelFrame{Type: protocol.TunnelOpenAck, StreamID: frame.StreamID}
	if !c.allowed.permits(frame.Host) || frame.Port == 0 {
		fail.Error = "目标不在出口白名单或端口无效"
		c.send(fail)
		return
	}
	c.mu.Lock()
	if _, exists := c.streams[frame.StreamID]; exists {
		c.mu.Unlock()
		c.cancel()
		return
	}
	if len(c.streams) >= maxStreams {
		c.mu.Unlock()
		fail.Error = "出口隧道并发流已达上限"
		c.send(fail)
		return
	}
	s := newStream(c, frame.StreamID)
	c.streams[frame.StreamID] = s
	c.mu.Unlock()
	c.workers.Add(1)
	go func() {
		defer c.workers.Done()
		defer func() {
			c.mu.Lock()
			delete(c.streams, frame.StreamID)
			c.mu.Unlock()
		}()
		host := strings.TrimSuffix(strings.TrimPrefix(frame.Host, "["), "]")
		s.run(net.JoinHostPort(host, strconv.Itoa(int(frame.Port))))
	}()
}
