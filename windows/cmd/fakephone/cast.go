package main

import (
	"encoding/json"
	"log"
	"os"
	"time"

	"github.com/NikhilChinna9579/lan-share/windows/internal/client"
	"github.com/NikhilChinna9579/lan-share/windows/internal/identity"
	"github.com/NikhilChinna9579/lan-share/windows/internal/protocol"
	"github.com/NikhilChinna9579/lan-share/windows/internal/trust"
)

// Casting like a phone does (PROTOCOL.md §5, Screen casting), from recorded files:
// H.264 (Annex B) and AAC (ADTS), looped, at real time.

// nals splits an Annex B stream into NAL units (start codes kept).
func nals(b []byte) [][]byte {
	var starts []int
	for i := 0; i+3 < len(b); i++ {
		if b[i] == 0 && b[i+1] == 0 && (b[i+2] == 1 || (b[i+2] == 0 && b[i+3] == 1)) {
			starts = append(starts, i)
			if b[i+2] == 1 {
				i += 2
			} else {
				i += 3
			}
		}
	}
	var out [][]byte
	for k, s := range starts {
		e := len(b)
		if k+1 < len(starts) {
			e = starts[k+1]
		}
		out = append(out, b[s:e])
	}
	return out
}

func nalType(n []byte) byte {
	if n[2] == 1 {
		return n[3] & 31
	}
	return n[4] & 31
}

// videoFrames: the SPS+PPS config, then one packet per picture (key frames flagged).
func videoFrames(b []byte) (cfg []byte, frames []protocol.Packet) {
	var pending []byte
	for _, n := range nals(b) {
		switch t := nalType(n); t {
		case 7, 8:
			if cfg == nil || len(frames) == 0 {
				cfg = append(cfg, n...)
			}
		case 1, 5:
			p := protocol.Packet{Kind: protocol.CastVideo, Payload: append(pending, n...)}
			if t == 5 {
				p.Flags = protocol.FlagKey
			}
			frames = append(frames, p)
			pending = nil
		default: // SEI, delimiters: with the next picture
			pending = append(pending, n...)
		}
	}
	return
}

// audioFrames: the AudioSpecificConfig and raw AAC frames (ADTS headers removed).
func audioFrames(b []byte) (asc []byte, rate, channels int, frames [][]byte) {
	rates := []int{96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350}
	for i := 0; i+7 <= len(b); {
		if b[i] != 0xff || b[i+1]&0xf0 != 0xf0 {
			break
		}
		hl := 7
		if b[i+1]&1 == 0 {
			hl = 9
		}
		n := int(b[i+3]&3)<<11 | int(b[i+4])<<3 | int(b[i+5])>>5
		if n < hl || i+n > len(b) {
			break
		}
		if asc == nil {
			aot := int(b[i+2]>>6) + 1
			fi := int(b[i+2]>>2) & 15
			ch := int(b[i+2]&1)<<2 | int(b[i+3]>>6)
			asc = []byte{byte(aot<<3 | fi>>1), byte(fi&1<<7 | ch<<3)}
			rate, channels = rates[fi], ch
		}
		frames = append(frames, b[i+hl:i+n])
		i += n
	}
	return
}

// castTo streams the files to every paired laptop until it says stop.
func castTo(id *identity.Identity, ts *trust.Store, name, videoFile, audioFile string, fps int) {
	vb, err := os.ReadFile(videoFile)
	if err != nil {
		log.Printf("cast: %v", err)
		return
	}
	cfg, frames := videoFrames(vb)
	var asc []byte
	var rate, ch int
	var aframes [][]byte
	if audioFile != "" {
		if ab, err := os.ReadFile(audioFile); err == nil {
			asc, rate, ch, aframes = audioFrames(ab)
		}
	}
	for _, d := range ts.List() {
		c, err := client.Dial(d.Addr, d.ID, id, name, 5*time.Second)
		if err != nil {
			log.Printf("cast: %v", err)
			continue
		}
		start := protocol.CastStart{W: 640, H: 360, FPS: fps}
		if asc != nil {
			start.Audio, start.Rate, start.Channels = "aac", rate, ch
		}
		k, err := c.StartCast(start)
		if err != nil {
			log.Printf("cast: %v", err)
			c.Close()
			continue
		}
		log.Printf("casting to %s (%d frames, %d sound frames)", d.Name, len(frames), len(aframes))
		go func() {
			defer k.Close()
			sz, _ := json.Marshal(map[string]int{"w": 640, "h": 360})
			k.Send(protocol.Packet{Kind: protocol.CastSize, Payload: sz})
			if asc != nil {
				k.Send(protocol.Packet{Kind: protocol.CastAudio, Flags: protocol.FlagConfig, Payload: asc})
			}
			k.Send(protocol.Packet{Kind: protocol.CastVideo, Flags: protocol.FlagConfig, Payload: cfg})
			t0 := time.Now()
			frameDur := time.Second / time.Duration(fps)
			audioDur := time.Duration(0)
			if rate > 0 {
				audioDur = time.Duration(1024 * int64(time.Second) / int64(rate))
			}
			ai := 0
			wantKey := false
			for i := 0; ; i++ {
				select {
				case _, open := <-k.Keys:
					if !open {
						log.Printf("cast ended by the laptop")
						return
					}
					wantKey = true
				default:
				}
				p := frames[i%len(frames)]
				if wantKey && !p.Key() { // like a phone's encoder: the next frame is a key frame
					for j := i; ; j++ {
						if frames[j%len(frames)].Key() {
							p = frames[j%len(frames)]
							break
						}
					}
				}
				if p.Key() {
					wantKey = false
				}
				at := time.Duration(i) * frameDur
				p.Time = at.Microseconds()
				for ; audioDur > 0 && time.Duration(ai)*audioDur <= at; ai++ {
					if err := k.Send(protocol.Packet{Kind: protocol.CastAudio, Time: (time.Duration(ai) * audioDur).Microseconds(), Payload: aframes[ai%len(aframes)]}); err != nil {
						return
					}
				}
				if err := k.Send(p); err != nil {
					log.Printf("cast ended: %v", err)
					return
				}
				time.Sleep(time.Until(t0.Add(at + frameDur)))
			}
		}()
	}
}
