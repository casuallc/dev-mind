package tunnel

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"time"

	"devmind-agent-runner-go/internal/protocol"
)

const dialTimeout = 10 * time.Second

type stream struct {
	link    *connection
	id      int32
	ctx     context.Context
	cancel  context.CancelFunc
	failure sync.Once

	mu              sync.Mutex
	incoming        bytes.Buffer
	incomingPending int
	incomingClosed  bool
	credit          int
	readable        chan struct{}
	creditReady     chan struct{}
}

func newStream(link *connection, id int32) *stream {
	ctx, cancel := context.WithCancel(link.ctx)
	return &stream{link: link, id: id, ctx: ctx, cancel: cancel, credit: protocol.TunnelDefaultWindowBytes,
		readable: make(chan struct{}, 1), creditReady: make(chan struct{}, 1)}
}

func (s *stream) send(frame protocol.TunnelFrame) bool {
	frame.StreamID = s.id
	return s.link.send(frame)
}

func (s *stream) fail(message string) {
	s.failure.Do(func() {
		if s.ctx.Err() == nil {
			s.cancel()
			s.send(protocol.TunnelFrame{Type: protocol.TunnelReset, Error: message})
		}
	})
}

func (s *stream) receive(frame protocol.TunnelFrame) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.ctx.Err() != nil {
		return true
	}
	switch frame.Type {
	case protocol.TunnelData:
		size := len(frame.Payload)
		if s.incomingClosed || size > protocol.TunnelDefaultWindowBytes-s.incomingPending {
			return false
		}
		s.incoming.Write(frame.Payload)
		s.incomingPending += size
		wake(s.readable)
	case protocol.TunnelClose:
		s.incomingClosed = true
		wake(s.readable)
	case protocol.TunnelWindow:
		size := int(frame.WindowBytes)
		if size <= 0 || size > protocol.TunnelDefaultWindowBytes-s.credit {
			return false
		}
		s.credit += size
		wake(s.creditReady)
	}
	return true
}

func wake(ch chan struct{}) {
	select {
	case ch <- struct{}{}:
	default:
	}
}

func (s *stream) run(address string) {
	defer s.cancel()
	dialer := net.Dialer{Timeout: dialTimeout}
	conn, err := dialer.DialContext(s.ctx, "tcp", address)
	if err != nil {
		if s.ctx.Err() == nil {
			s.send(protocol.TunnelFrame{Type: protocol.TunnelOpenAck, Error: "拨号失败: " + err.Error()})
		}
		return
	}
	defer conn.Close()
	stop := context.AfterFunc(s.ctx, func() { conn.Close() })
	defer stop()
	if s.ctx.Err() != nil || !s.send(protocol.TunnelFrame{Type: protocol.TunnelOpenAck, OK: true}) {
		return
	}
	rxDone := make(chan struct{})
	go func() {
		defer close(rxDone)
		s.writeTarget(conn.(*net.TCPConn))
	}()
	s.readTarget(conn)
	<-rxDone
}

func (s *stream) readTarget(conn net.Conn) {
	buffer := make([]byte, protocol.TunnelMaxDataBytes)
	for s.ctx.Err() == nil {
		s.mu.Lock()
		size := min(s.credit, len(buffer))
		s.mu.Unlock()
		if size == 0 {
			select {
			case <-s.ctx.Done():
				return
			case <-s.creditReady:
				continue
			}
		}
		n, err := conn.Read(buffer[:size])
		if s.ctx.Err() != nil {
			return
		}
		if n > 0 {
			s.mu.Lock()
			s.credit -= n
			s.mu.Unlock()
			if !s.send(protocol.TunnelFrame{Type: protocol.TunnelData, Payload: buffer[:n]}) {
				return
			}
		}
		if errors.Is(err, io.EOF) {
			s.send(protocol.TunnelFrame{Type: protocol.TunnelClose})
			return
		}
		if err != nil {
			s.fail("目标读取失败: " + err.Error())
			return
		}
	}
}

func (s *stream) writeTarget(conn *net.TCPConn) {
	buffer := make([]byte, protocol.TunnelMaxDataBytes)
	for s.ctx.Err() == nil {
		s.mu.Lock()
		n, _ := s.incoming.Read(buffer)
		closed := s.incomingClosed
		s.mu.Unlock()
		if n > 0 {
			if _, err := conn.Write(buffer[:n]); err != nil {
				s.fail("目标写入失败: " + err.Error())
				return
			}
			s.mu.Lock()
			s.incomingPending -= n
			s.mu.Unlock()
			if !s.send(protocol.TunnelFrame{Type: protocol.TunnelWindow, WindowBytes: int32(n)}) {
				return
			}
			continue
		}
		if closed {
			if err := conn.CloseWrite(); err != nil {
				s.fail("关闭目标写入失败: " + err.Error())
			}
			return
		}
		select {
		case <-s.ctx.Done():
			return
		case <-s.readable:
		}
	}
}
