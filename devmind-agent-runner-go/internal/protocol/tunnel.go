package protocol

import (
	"bytes"
	"encoding/binary"
	"fmt"
)

type TunnelFrameType byte

const (
	TunnelOpen TunnelFrameType = iota + 1
	TunnelOpenAck
	TunnelData
	TunnelClose
	TunnelReset
	TunnelWindow
)

const (
	TunnelMaxDataBytes       = 32 * 1024
	TunnelDefaultWindowBytes = 256 * 1024
	tunnelMaxHostBytes       = 512
	tunnelMaxErrorBytes      = 1024
	tunnelHeaderBytes        = 5
)

// TunnelFrame is one binary WebSocket message on /ws/agent-tunnel.
type TunnelFrame struct {
	Type        TunnelFrameType
	StreamID    int32
	Host        string
	Port        uint16
	OK          bool
	Error       string
	Payload     []byte
	WindowBytes int32
}

func (f TunnelFrame) Encode() ([]byte, error) {
	header := [tunnelHeaderBytes]byte{byte(f.Type)}
	binary.BigEndian.PutUint32(header[1:], uint32(f.StreamID))
	switch f.Type {
	case TunnelOpen:
		if len(f.Host) > tunnelMaxHostBytes {
			return nil, fmt.Errorf("tunnel OPEN host exceeds %d bytes", tunnelMaxHostBytes)
		}
		frame := make([]byte, tunnelHeaderBytes, tunnelHeaderBytes+4+len(f.Host))
		copy(frame, header[:])
		frame = binary.BigEndian.AppendUint16(frame, uint16(len(f.Host)))
		frame = append(frame, f.Host...)
		return binary.BigEndian.AppendUint16(frame, f.Port), nil
	case TunnelOpenAck, TunnelReset:
		message := f.Error
		var extra []byte
		if f.Type == TunnelOpenAck {
			if f.OK {
				extra = []byte{1}
				message = ""
			} else {
				extra = []byte{0}
			}
		}
		message = message[:min(len(message), tunnelMaxErrorBytes)]
		frame := make([]byte, tunnelHeaderBytes, tunnelHeaderBytes+len(extra)+2+len(message))
		copy(frame, header[:])
		frame = append(frame, extra...)
		frame = binary.BigEndian.AppendUint16(frame, uint16(len(message)))
		return append(frame, message...), nil
	case TunnelData:
		if f.Payload == nil || len(f.Payload) > TunnelMaxDataBytes {
			return nil, fmt.Errorf("invalid tunnel DATA payload length %d", len(f.Payload))
		}
		return append(header[:], f.Payload...), nil
	case TunnelClose:
		return header[:], nil
	case TunnelWindow:
		return binary.BigEndian.AppendUint32(header[:], uint32(f.WindowBytes)), nil
	default:
		return nil, fmt.Errorf("unknown tunnel frame type %d", f.Type)
	}
}

func DecodeTunnelFrame(message []byte) (TunnelFrame, error) {
	if len(message) < tunnelHeaderBytes {
		return TunnelFrame{}, fmt.Errorf("truncated tunnel frame header")
	}
	frame := TunnelFrame{
		Type:     TunnelFrameType(message[0]),
		StreamID: int32(binary.BigEndian.Uint32(message[1:tunnelHeaderBytes])),
	}
	body := message[tunnelHeaderBytes:]
	switch frame.Type {
	case TunnelOpen:
		if len(body) >= 4 {
			hostBytes := int(binary.BigEndian.Uint16(body))
			if hostBytes <= tunnelMaxHostBytes && len(body) == hostBytes+4 {
				frame.Host = string(body[2 : 2+hostBytes])
				frame.Port = binary.BigEndian.Uint16(body[2+hostBytes:])
				return frame, nil
			}
		}
	case TunnelOpenAck:
		if len(body) > 0 && body[0] <= 1 {
			frame.OK = body[0] == 1
			if reason, valid := decodeTunnelError(body[1:]); valid {
				if !frame.OK {
					frame.Error = reason
				}
				return frame, nil
			}
		}
	case TunnelData:
		if len(body) <= TunnelMaxDataBytes {
			frame.Payload = bytes.Clone(body)
			return frame, nil
		}
	case TunnelClose:
		if len(body) == 0 {
			return frame, nil
		}
	case TunnelReset:
		if reason, valid := decodeTunnelError(body); valid {
			frame.Error = reason
			return frame, nil
		}
	case TunnelWindow:
		if len(body) == 4 {
			frame.WindowBytes = int32(binary.BigEndian.Uint32(body))
			return frame, nil
		}
	default:
		return TunnelFrame{}, fmt.Errorf("unknown tunnel frame type %d", frame.Type)
	}
	return TunnelFrame{}, fmt.Errorf("invalid tunnel frame body for type %d", frame.Type)
}

func decodeTunnelError(body []byte) (string, bool) {
	if len(body) == 0 {
		return "", true
	}
	if len(body) < 2 {
		return "", false
	}
	size := int(binary.BigEndian.Uint16(body))
	if size > tunnelMaxErrorBytes || len(body) != size+2 {
		return "", false
	}
	return string(body[2:]), true
}
