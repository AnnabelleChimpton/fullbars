// SPDX-License-Identifier: Apache-2.0
package main

import (
	"testing"
	"time"
)

func TestPrimaryStallDoesNotHideBehindAdvancingInput(t *testing.T) {
	o := &ffmpegOut{ch: make(chan tsChunk, maxQueueBytes/tsPacket+1), events: func(string) {}}
	o.live.Store(1)
	s := newPhoneSimWith(t, testSlate(), newTSOut(o))
	s.k.primary = o.progress
	s.vData = func(key bool, _ int64) []byte {
		if key {
			return append(idr(0x64, 0xee), make([]byte, 25000)...)
		}
		return pFrame(25000)
	}
	s.run(7 * time.Second)
	prev := s.status.Media
	s.run(4 * time.Second)
	m := s.status.Media
	if m.VideoMs <= prev.VideoMs || m.PhoneAudioMs <= prev.PhoneAudioMs || m.Primary.State != "delayed" || m.Primary.Overflows == 0 || m.Primary.WrittenMs != 0 {
		t.Fatalf("stalled output with healthy input: %+v", m)
	}
}

func TestPrimaryNeedsFreshWriteAfterOverflowAndRestart(t *testing.T) {
	now := time.UnixMilli(50000)
	var absent *ffmpegOut
	if absent.progress(now) != (primaryProgress{}) {
		t.Fatal("reported push for non-push output")
	}
	o := &ffmpegOut{gen: 1, synced: true, syncID: 1, events: func(string) {}}
	o.live.Store(1)
	o.writtenMs.Store(now.UnixMilli())
	o.writtenSync.Store(1)
	check := func(want string) {
		t.Helper()
		if got := o.progress(now); got.State != want {
			t.Fatalf("want %s, got %+v", want, got)
		}
	}
	check("flowing")
	o.writingSince.Store(now.Add(-3 * time.Second).UnixMilli())
	check("delayed")
	o.writingSince.Store(0)
	o.overflow(188)
	check("delayed")
	if !o.progress(now).WaitingKeyframe {
		t.Fatal("missing keyframe wait")
	}
	o.synced, o.behind, o.syncID = true, false, 2
	check("syncing")
	o.writtenSync.Store(2)
	check("flowing")
	o.live.Store(0)
	check("reconnecting")
	o.live.Store(2)
	check("syncing")
	o.gen, o.syncID = 2, 3
	check("syncing")
	o.writtenSync.Store(3)
	check("flowing")
	now = now.Add(3 * time.Second)
	check("delayed")
}

func TestPrimaryPipeWriteAdvances(t *testing.T) {
	o := testOutput("rtmps://ingest.example/app/k", &evLog{}, func(int) string { return "exec cat >/dev/null" })
	defer o.Close()
	feed := frameFeeder(o)
	for i := 0; i < 20; i++ {
		feed()
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if p := o.progress(time.Now()); p.State == "flowing" && p.WrittenMs > 0 {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("no completed pipe write: %+v", o.progress(time.Now()))
}
