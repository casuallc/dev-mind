package control

import (
	"context"
	"crypto/tls"
	"errors"
	"log"
	"net/url"
	"time"

	"devmind-agent-runner-go/internal/protocol"
	"github.com/gorilla/websocket"
)

const writeTimeout = 10 * time.Second

type Options struct {
	Endpoint  *url.URL
	TLSConfig *tls.Config
	Token     string
}

type Callbacks struct {
	Connected    func(*Link)
	Command      func(*Link, protocol.Command)
	Disconnected func()
	Heartbeat    func() protocol.Frame
}

type Link struct {
	conn *websocket.Conn
	out  chan outbound
	done chan struct{}
}

type outbound struct {
	frame   protocol.Frame
	written chan struct{}
}

// Run handles the control connection until ctx is cancelled. Callbacks run
// serially in the read loop. Connected enqueues hello before dispatch begins.
func Run(ctx context.Context, opts Options, callbacks Callbacks) {
	delay, lastClass := time.Duration(0), -1
	for ctx.Err() == nil {
		connectedFor, code := connect(ctx, opts, callbacks)
		if ctx.Err() != nil {
			return
		}
		initial, maximum := time.Second, 30*time.Second
		switch code {
		case protocol.CloseUnauthorized:
			initial, maximum = 30*time.Second, 5*time.Minute
		case protocol.CloseReplaced:
			initial, maximum = time.Minute, 10*time.Minute
		default:
			code = 0
		}
		if connectedFor >= 10*time.Second || code != lastClass {
			delay = initial
		} else {
			delay = min(2*delay, maximum)
		}
		lastClass = code
		log.Printf("control connection unavailable (class %d), retrying in %s", code, delay)
		timer := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			timer.Stop()
		case <-timer.C:
		}
	}
}

func connect(ctx context.Context, opts Options, callbacks Callbacks) (time.Duration, int) {
	dialer := *websocket.DefaultDialer
	dialer.TLSClientConfig = opts.TLSConfig
	conn, response, err := dialer.DialContext(ctx, opts.Endpoint.String(), nil)
	if err != nil {
		if response != nil {
			response.Body.Close()
			log.Printf("control handshake returned HTTP %d", response.StatusCode)
			if response.StatusCode == 401 || response.StatusCode == 403 {
				return 0, protocol.CloseUnauthorized
			}
		} else if ctx.Err() == nil {
			var urlErr *url.Error
			if errors.As(err, &urlErr) {
				err = urlErr.Err
			}
			log.Printf("control dial failed: %s", protocol.RedactToken(err.Error(), opts.Token))
		}
		return 0, 0
	}
	start := time.Now()
	l := &Link{conn: conn, out: make(chan outbound, 128), done: make(chan struct{})}
	conn.SetReadLimit(protocol.MaxFrame)
	refreshDeadline := func() error { return conn.SetReadDeadline(time.Now().Add(50 * time.Second)) }
	_ = refreshDeadline()
	conn.SetPongHandler(func(string) error { return refreshDeadline() })
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()

	callbacks.Connected(l)

	finished := make(chan struct{})
	go func() {
		defer close(finished)
		defer conn.Close()
		l.writeLoop(callbacks.Heartbeat)
	}()
	defer func() {
		callbacks.Disconnected()
		close(l.done)
		conn.Close()
		<-finished
	}()
	log.Print("control WebSocket connected")
	for {
		kind, data, err := conn.ReadMessage()
		if err != nil {
			var closed *websocket.CloseError
			if errors.As(err, &closed) {
				return time.Since(start), closed.Code
			}
			return time.Since(start), 0
		}
		_ = refreshDeadline()
		if kind == websocket.TextMessage {
			if command, err := protocol.DecodeCommand(data); err == nil {
				callbacks.Command(l, command)
			}
		}
	}
}

func (l *Link) writeLoop(heartbeat func() protocol.Frame) {
	ticker := time.NewTicker(15 * time.Second)
	defer ticker.Stop()
	for {
		var next outbound
		select {
		case next = <-l.out:
		case <-l.done:
			return
		case <-ticker.C:
			if l.conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(writeTimeout)) != nil {
				return
			}
			next.frame = protocol.Frame{"type": "heartbeat"}
			if heartbeat != nil {
				next.frame = heartbeat()
			}
		}
		_ = l.conn.SetWriteDeadline(time.Now().Add(writeTimeout))
		writeErr := l.conn.WriteJSON(next.frame)
		if next.written != nil {
			close(next.written)
		}
		if writeErr != nil {
			return
		}
	}
}

// Send enqueues a frame without waiting on network I/O. An overflow closes the
// connection so the next hello can reconcile sessions with undelivered exits.
func (l *Link) Send(f protocol.Frame) bool {
	select {
	case l.out <- outbound{frame: f}:
		return true
	default:
		l.conn.Close()
		return false
	}
}

// SendWait applies backpressure to background producers of bounded batches.
// Callers must not hold the runner lock while waiting for the writer.
func (l *Link) SendWait(ctx context.Context, f protocol.Frame) bool {
	select {
	case <-l.done:
		return false
	case <-ctx.Done():
		return false
	default:
	}
	select {
	case l.out <- outbound{frame: f}:
		return true
	case <-l.done:
		return false
	case <-ctx.Done():
		l.conn.Close()
		return false
	}
}

// SendSync waits until the connection's sole writer has attempted this frame.
// Upgrade uses it to ensure the server receives the ack before the runner exits.
func (l *Link) SendSync(ctx context.Context, f protocol.Frame) bool {
	written := make(chan struct{})
	message := outbound{frame: f, written: written}
	select {
	case l.out <- message:
	case <-l.done:
		return false
	case <-ctx.Done():
		return false
	}
	select {
	case <-written:
		return true
	case <-l.done:
		return false
	case <-ctx.Done():
		return false
	}
}
