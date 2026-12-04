package main

import (
	"os"
	"testing"
)

// The phone simulator's recorded cast: one packet per picture, key frames where the
// encoder put them, and the AAC config read from the ADTS headers.
func TestCastFixtures(t *testing.T) {
	vb, err := os.ReadFile("../../e2e/fixtures/cast.h264")
	if err != nil {
		t.Fatal(err)
	}
	cfg, frames := videoFrames(vb)
	if len(frames) != 60 {
		t.Fatalf("%d pictures, want 60 (2 s at 30 fps)", len(frames))
	}
	if !frames[0].Key() || !frames[30].Key() || frames[1].Key() {
		t.Fatal("key frames should be every 30th picture")
	}
	types := map[byte]bool{}
	for _, n := range nals(cfg) {
		types[nalType(n)] = true
	}
	if !types[7] || !types[8] {
		t.Fatalf("config should hold SPS and PPS: %v", types)
	}
	ab, err := os.ReadFile("../../e2e/fixtures/cast.aac")
	if err != nil {
		t.Fatal(err)
	}
	asc, rate, ch, af := audioFrames(ab)
	if rate != 48000 || ch != 2 || len(asc) != 2 || asc[0] != 0x11 || asc[1] != 0x90 {
		t.Fatalf("audio config %x %d Hz %d ch", asc, rate, ch)
	}
	if len(af) < 90 {
		t.Fatalf("%d sound frames, want ~94", len(af))
	}
}
