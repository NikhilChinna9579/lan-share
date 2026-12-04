package protocol

import (
	"bytes"
	"io"
	"testing"
)

func TestCastPacketsRoundTrip(t *testing.T) {
	var buf bytes.Buffer
	in := []Packet{
		{Kind: CastVideo, Flags: FlagConfig, Time: 0, Payload: []byte{0, 0, 0, 1, 0x67, 0x64, 0, 0x28}},
		{Kind: CastVideo, Flags: FlagKey, Time: 16_666, Payload: bytes.Repeat([]byte{7}, 50_000)},
		{Kind: CastAudio, Flags: FlagConfig, Payload: []byte{0x11, 0x90}},
		{Kind: CastSize, Payload: []byte(`{"w":1920,"h":886}`)},
		{Kind: CastAlive, Time: -1},
	}
	for _, p := range in {
		if err := WritePacket(&buf, p); err != nil {
			t.Fatal(err)
		}
	}
	for i, want := range in {
		got, err := ReadPacket(&buf)
		if err != nil {
			t.Fatalf("packet %d: %v", i, err)
		}
		if got.Kind != want.Kind || got.Flags != want.Flags || got.Time != want.Time || !bytes.Equal(got.Payload, want.Payload) {
			t.Fatalf("packet %d: got %+v", i, got.Kind)
		}
	}
	if _, err := ReadPacket(&buf); err != io.EOF {
		t.Fatalf("after the last packet: %v, want EOF", err)
	}
	if !in[1].Key() || in[1].Config() || !in[0].Config() {
		t.Fatal("flags")
	}
}

func TestCastPacketLimits(t *testing.T) {
	if err := WritePacket(io.Discard, Packet{Kind: CastVideo, Payload: make([]byte, MaxCastPayload+1)}); err != ErrPacketTooLarge {
		t.Fatalf("too big to write: %v", err)
	}
	h := Packet{Kind: CastVideo}.Bytes()
	h[2], h[3] = 0x7f, 0xff // announce ~2 GB
	if _, err := ReadPacket(bytes.NewReader(h)); err != ErrPacketTooLarge {
		t.Fatalf("too big to read: %v", err)
	}
	// Cut off mid-payload
	b := Packet{Kind: CastAudio, Payload: []byte{1, 2, 3, 4}}.Bytes()
	if _, err := ReadPacket(bytes.NewReader(b[:len(b)-2])); err == nil {
		t.Fatal("a cut-off packet must fail")
	}
}
