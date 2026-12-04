package main

import (
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"sync"
	"time"

	"github.com/NikhilChinna9579/lan-share/windows/internal/protocol"
	"github.com/NikhilChinna9579/lan-share/windows/internal/server"
)

// Screen casting (PROTOCOL.md §5): a phone streams its screen here; the viewer window
// (cast.html, in Edge) reads the same packets from /api/cast/stream and decodes them with
// the browser's own hardware H.264 / AAC decoders.

// castSession is the cast on now (one at a time).
type castSession struct {
	device, name string
	start        protocol.CastStart
	stream       *server.CastStream
	since        time.Time
	// The latest codec configs and size, so a viewer opening mid-cast can start at once.
	videoCfg, audioCfg, size []byte
}

// castViewer is one open viewer window: packets wait in [ch]; when it falls behind, video
// is skipped up to the next key frame.
type castViewer struct {
	ch      chan []byte
	needKey bool
}

type caster struct {
	mu      sync.Mutex
	cur     *castSession
	viewers map[*castViewer]bool
	// open shows the viewer window (set by the app; tests leave it nil).
	open func()
	// changed tells the main window to redraw (the casting banner).
	changed func()
}

func newCaster() *caster { return &caster{viewers: map[*castViewer]bool{}} }

// viewerQueue is how many packets a viewer may have waiting (about 2 s at 60 fps).
const viewerQueue = 150

// run takes a phone's cast until it ends (server.OnCast).
func (k *caster) run(peerID, from string, start protocol.CastStart, st *server.CastStream) {
	s := &castSession{device: peerID, name: from, start: start, stream: st, since: time.Now()}
	sz, _ := json.Marshal(map[string]int{"w": start.W, "h": start.H})
	s.size = protocol.Packet{Kind: protocol.CastSize, Payload: sz}.Bytes()
	k.mu.Lock()
	old := k.cur
	k.cur = s
	watching := len(k.viewers) > 0
	for v := range k.viewers {
		v.needKey = true
		k.offer(v, s.size)
	}
	k.mu.Unlock()
	if old != nil {
		old.stream.Close() // a new cast replaces the old one
	}
	log.Printf("cast: %s started (%dx%d, %d fps, sound %q)", from, start.W, start.H, start.FPS, start.Audio)
	k.notify()
	if !watching && k.open != nil {
		k.open()
	}
	if watching {
		st.RequestKey()
	}
	for {
		p, err := st.Next()
		if err != nil {
			break
		}
		k.packet(s, p)
	}
	k.mu.Lock()
	if k.cur == s {
		k.cur = nil
	}
	k.mu.Unlock()
	log.Printf("cast: %s ended after %s", from, time.Since(s.since).Round(time.Second))
	k.notify()
}

func (k *caster) notify() {
	if k.changed != nil {
		k.changed()
	}
}

// packet hands one packet to every viewer, remembering configs and sizes for later ones.
func (k *caster) packet(s *castSession, p protocol.Packet) {
	if p.Kind == protocol.CastAlive {
		return // only for the idle timeout on the connection
	}
	b := p.Bytes()
	k.mu.Lock()
	defer k.mu.Unlock()
	switch {
	case p.Kind == protocol.CastSize:
		s.size = b
	case p.Kind == protocol.CastVideo && p.Config():
		s.videoCfg = b
	case p.Kind == protocol.CastAudio && p.Config():
		s.audioCfg = b
	}
	wantKey := false
	for v := range k.viewers {
		if p.Kind == protocol.CastVideo && !p.Config() {
			if v.needKey && !p.Key() {
				continue // can't decode without the key frame this depends on
			}
			if p.Key() {
				v.needKey = false
			}
		}
		if !k.offer(v, b) {
			v.needKey = true // fell behind: drop up to the next key frame
			wantKey = true
		}
	}
	if wantKey {
		go s.stream.RequestKey()
	}
}

// offer queues b for v without waiting; false if v's queue is full.
func (k *caster) offer(v *castViewer, b []byte) bool {
	select {
	case v.ch <- b:
		return true
	default:
		return false
	}
}

// serveStream is GET /api/cast/stream: the packets of the cast on now (and of later
// ones), until the window closes. Starts with the size and codec configs.
func (k *caster) serveStream(w http.ResponseWriter, r *http.Request, quit <-chan struct{}) {
	fl, ok := w.(http.Flusher)
	if !ok {
		http.Error(w, "streaming unsupported", http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	v := &castViewer{ch: make(chan []byte, viewerQueue), needKey: true}
	k.mu.Lock()
	k.viewers[v] = true
	if s := k.cur; s != nil {
		for _, b := range [][]byte{s.size, s.audioCfg, s.videoCfg} {
			if b != nil {
				k.offer(v, b)
			}
		}
		go s.stream.RequestKey()
	}
	k.mu.Unlock()
	defer func() {
		k.mu.Lock()
		delete(k.viewers, v)
		k.mu.Unlock()
	}()
	w.WriteHeader(http.StatusOK)
	fl.Flush()
	alive := time.NewTicker(5 * time.Second)
	defer alive.Stop()
	for {
		select {
		case b := <-v.ch:
			if _, err := w.Write(b); err != nil {
				return
			}
			// Send whatever else is already waiting in the same flush
			for n := len(v.ch); n > 0; n-- {
				if _, err := w.Write(<-v.ch); err != nil {
					return
				}
			}
			fl.Flush()
		case <-alive.C: // lets the window notice a dead laptop app
			if _, err := w.Write(protocol.Packet{Kind: protocol.CastAlive}.Bytes()); err != nil {
				return
			}
			fl.Flush()
		case <-r.Context().Done():
			return
		case <-quit:
			return
		}
	}
}

// stop ends the cast on now (the viewer's Stop, or the main window's).
func (k *caster) stop() {
	k.mu.Lock()
	s := k.cur
	k.mu.Unlock()
	if s != nil {
		s.stream.Close()
	}
}

// keyFrame asks the casting phone for a key frame (the viewer's decoder needs one).
func (k *caster) keyFrame() error {
	k.mu.Lock()
	s := k.cur
	k.mu.Unlock()
	if s == nil {
		return fmt.Errorf("nothing is being cast")
	}
	return s.stream.RequestKey()
}

// state is what the main window shows: who's casting, or nil.
func (k *caster) state() any {
	k.mu.Lock()
	defer k.mu.Unlock()
	if k.cur == nil {
		return nil
	}
	return map[string]any{"device": k.cur.device, "name": k.cur.name, "w": k.cur.start.W, "h": k.cur.start.H,
		"sound": k.cur.start.Audio != "", "since": k.cur.since, "viewers": len(k.viewers)}
}
