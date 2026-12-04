package client

import (
	"bytes"
	"net"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/NikhilChinna9579/lan-share/windows/internal/files"
	"github.com/NikhilChinna9579/lan-share/windows/internal/identity"
	"github.com/NikhilChinna9579/lan-share/windows/internal/protocol"
	"github.com/NikhilChinna9579/lan-share/windows/internal/server"
	"github.com/NikhilChinna9579/lan-share/windows/internal/trust"
)

// PROTOCOL.md §5, Screen casting: the phone casts to the laptop; the laptop can ask for key
// frames, and ask a phone to cast.
func TestScreenCast(t *testing.T) {
	dir := t.TempDir()
	laptop, _ := identity.LoadOrCreate(filepath.Join(dir, "laptop"), "Laptop")
	phone, _ := identity.LoadOrCreate(filepath.Join(dir, "phone"), "Phone")
	lt, _ := trust.Open(filepath.Join(dir, "laptop"))
	lt.Add(trust.Device{ID: phone.Fingerprint, Name: "Pixel"})
	pt, _ := trust.Open(filepath.Join(dir, "phone"))
	pt.Add(trust.Device{ID: laptop.Fingerprint, Name: "Laptop"})

	var mu sync.Mutex
	var got []protocol.Packet
	var start protocol.CastStart
	var from string
	ended := make(chan struct{}, 2)
	streams := make(chan *server.CastStream, 1)
	lsrv := &server.Server{Name: "Laptop", Identity: laptop, Trust: lt, Folders: files.NewFolders("d"),
		OnCast: func(_, f string, s protocol.CastStart, st *server.CastStream) {
			mu.Lock()
			start, from = s, f
			mu.Unlock()
			streams <- st
			for {
				p, err := st.Next()
				if err != nil {
					ended <- struct{}{}
					return
				}
				mu.Lock()
				got = append(got, p)
				mu.Unlock()
			}
		}}
	lln, _ := net.Listen("tcp", "127.0.0.1:0")
	defer lln.Close()
	go lsrv.Serve(lln)

	c, err := Dial(lln.Addr().String(), laptop.Fingerprint, phone, "Pixel", 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	k, err := c.StartCast(protocol.CastStart{W: 886, H: 1920, FPS: 60, Audio: "aac", Rate: 48000, Channels: 2})
	if err != nil {
		t.Fatal(err)
	}
	st := <-streams
	sent := []protocol.Packet{
		{Kind: protocol.CastVideo, Flags: protocol.FlagConfig, Payload: []byte{0, 0, 0, 1, 0x67}},
		{Kind: protocol.CastVideo, Flags: protocol.FlagKey, Time: 1000, Payload: bytes.Repeat([]byte{9}, 200_000)},
		{Kind: protocol.CastAudio, Flags: protocol.FlagConfig, Payload: []byte{0x11, 0x90}},
		{Kind: protocol.CastAlive},
	}
	for _, p := range sent {
		if err := k.Send(p); err != nil {
			t.Fatal(err)
		}
	}
	// The laptop asks for a key frame; the phone hears it
	if err := st.RequestKey(); err != nil {
		t.Fatal(err)
	}
	select {
	case <-k.Keys:
	case <-time.After(2 * time.Second):
		t.Fatal("the phone never heard cast_key")
	}
	// A still screen: no packets for longer than... the alive packets keep it open (checked by the 15 s rule in server)
	k.Close()
	select {
	case <-ended:
	case <-time.After(3 * time.Second):
		t.Fatal("the cast didn't end when the phone stopped")
	}
	mu.Lock()
	if start.W != 886 || start.H != 1920 || start.FPS != 60 || start.Audio != "aac" || from != "Pixel" {
		t.Fatalf("start: %+v from %q", start, from)
	}
	if len(got) != len(sent) {
		t.Fatalf("got %d packets, want %d", len(got), len(sent))
	}
	for i := range sent {
		if got[i].Kind != sent[i].Kind || got[i].Flags != sent[i].Flags || got[i].Time != sent[i].Time || !bytes.Equal(got[i].Payload, sent[i].Payload) {
			t.Fatalf("packet %d differs", i)
		}
	}
	mu.Unlock()

	// The laptop ends it: the phone's side closes
	c2, _ := Dial(lln.Addr().String(), laptop.Fingerprint, phone, "Pixel", 2*time.Second)
	k2, err := c2.StartCast(protocol.CastStart{W: 1920, H: 886, FPS: 60})
	if err != nil {
		t.Fatal(err)
	}
	(<-streams).Close()
	select {
	case _, open := <-k2.Keys:
		if open {
			<-k2.Keys
		}
	case <-time.After(3 * time.Second):
		t.Fatal("the phone didn't notice the laptop stopping the cast")
	}
}

func TestCastRefusedAndRequested(t *testing.T) {
	dir := t.TempDir()
	laptop, _ := identity.LoadOrCreate(filepath.Join(dir, "laptop"), "Laptop")
	phone, _ := identity.LoadOrCreate(filepath.Join(dir, "phone"), "Phone")
	pt, _ := trust.Open(filepath.Join(dir, "phone"))
	pt.Add(trust.Device{ID: laptop.Fingerprint, Name: "Laptop"})
	asked := ""
	allow := true
	psrv := &server.Server{Name: "Pixel", Identity: phone, Trust: pt, Folders: files.NewFolders("d"),
		OnCastRequest: func(_, f string) bool { asked = f; return allow }}
	pln, _ := net.Listen("tcp", "127.0.0.1:0")
	defer pln.Close()
	go psrv.Serve(pln)

	c, err := Dial(pln.Addr().String(), phone.Fingerprint, laptop, "Laptop", 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if err := c.RequestCast(); err != nil || asked != "Laptop" {
		t.Fatalf("request: %v, asked by %q", err, asked)
	}
	allow = false
	if err := c.RequestCast(); err == nil || !strings.Contains(err.Error(), "cast") {
		t.Fatalf("refused request: %v", err)
	}
	c.Close()
	// A device without OnCast (here: the phone) refuses cast_start
	c, _ = Dial(pln.Addr().String(), phone.Fingerprint, laptop, "Laptop", 2*time.Second)
	defer c.Close()
	if _, err := c.StartCast(protocol.CastStart{W: 10, H: 10}); err == nil || !strings.Contains(err.Error(), "cast") {
		t.Fatalf("cast to a device that can't show it: %v", err)
	}
}
