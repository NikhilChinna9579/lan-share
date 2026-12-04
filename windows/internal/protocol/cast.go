package protocol

import (
	"encoding/binary"
	"errors"
	"io"
)

// Screen casting (PROTOCOL.md §5, Screen casting): after cast_ok the phone streams packets.

// CastStart opens a cast: the phone's video size and frame rate, and its sound format.
type CastStart struct {
	Type     string `json:"type"` // "cast_start"
	W        int    `json:"w"`
	H        int    `json:"h"`
	FPS      int    `json:"fps"`
	Audio    string `json:"audio"` // "aac" or "" (no sound)
	Rate     int    `json:"rate,omitempty"`
	Channels int    `json:"channels,omitempty"`
}

// Packet kinds and flags.
const (
	CastVideo = 1
	CastAudio = 2
	CastSize  = 3
	CastAlive = 4

	FlagKey    = 1
	FlagConfig = 2

	// MaxCastPayload caps one packet (a big key frame is well under this).
	MaxCastPayload = 8 << 20
	// CastHeader is the packet header length: kind, flags, length, time.
	CastHeader = 14
)

// ErrPacketTooLarge is returned for a packet over MaxCastPayload.
var ErrPacketTooLarge = errors.New("protocol: cast packet too large")

// Packet is one piece of a cast: a video or audio frame, a size change, or "still here".
type Packet struct {
	Kind    byte
	Flags   byte
	Time    int64 // µs, the phone's capture time
	Payload []byte
}

// Key reports a video key frame; Config a codec config packet.
func (p Packet) Key() bool    { return p.Flags&FlagKey != 0 }
func (p Packet) Config() bool { return p.Flags&FlagConfig != 0 }

// Bytes encodes the packet as it goes on the wire (also what the viewer window reads).
func (p Packet) Bytes() []byte {
	b := make([]byte, CastHeader+len(p.Payload))
	b[0], b[1] = p.Kind, p.Flags
	binary.BigEndian.PutUint32(b[2:], uint32(len(p.Payload)))
	binary.BigEndian.PutUint64(b[6:], uint64(p.Time))
	copy(b[CastHeader:], p.Payload)
	return b
}

// WritePacket writes one packet in a single Write.
func WritePacket(w io.Writer, p Packet) error {
	if len(p.Payload) > MaxCastPayload {
		return ErrPacketTooLarge
	}
	_, err := w.Write(p.Bytes())
	return err
}

// ReadPacket reads one packet.
func ReadPacket(r io.Reader) (Packet, error) {
	var h [CastHeader]byte
	if _, err := io.ReadFull(r, h[:]); err != nil {
		return Packet{}, err
	}
	n := binary.BigEndian.Uint32(h[2:])
	if n > MaxCastPayload {
		return Packet{}, ErrPacketTooLarge
	}
	p := Packet{Kind: h[0], Flags: h[1], Time: int64(binary.BigEndian.Uint64(h[6:])), Payload: make([]byte, n)}
	if _, err := io.ReadFull(r, p.Payload); err != nil {
		return Packet{}, err
	}
	return p, nil
}
