// SPDX-License-Identifier: Apache-2.0
package main

import (
	"testing"
	"time"
)

func liveRemote(t *testing.T, rm *remote, now time.Time) remoteStatus {
	t.Helper()
	setStreamID(rm.dir, "streamAAAAAAAA")
	st := remoteStatus{Stream: "streamAAAAAAAA", Live: true, Scene: "LIVE", Revision: "first"}
	rm.poll(st, now)
	return st
}

func TestSceneFromPreviousStream(t *testing.T) {
	rm := &remote{dir: t.TempDir()}
	now := time.Now()
	st := liveRemote(t, rm, now)
	st.Scene = "BRB"
	rm.poll(st, now)
	if rm.add("LIVE", st.Revision, now) == "" {
		t.Fatal("expected a queued Live")
	}
	setStreamID(rm.dir, "streamBBBBBBBB")
	next := remoteStatus{Stream: "streamBBBBBBBB", Live: true, Scene: "PRIVACY", Revision: "second"}
	if got := rm.poll(next, now.Add(10*time.Second)); len(got) > 0 {
		t.Fatalf("previous stream: %+v", got)
	}
	if rm.add("LIVE", st.Revision, now.Add(10*time.Second)) != "" {
		t.Fatal("stale page changed scenes")
	}
	if rm.add("BRB", next.Revision, now.Add(10*time.Second)) == "" {
		t.Fatal("new pick refused")
	}
	if got := rm.poll(st, now.Add(11*time.Second)); len(got) > 0 {
		t.Fatal("late poll drained the new stream")
	}
	if got := rm.poll(next, now.Add(12*time.Second)); len(got) != 1 || got[0].Scene != "BRB" {
		t.Fatal("lost new pick")
	}
}

func TestDroppedPollAndRepeatedAck(t *testing.T) {
	rm := &remote{dir: t.TempDir()}
	now := time.Now()
	st := liveRemote(t, rm, now)
	receipt := rm.add("PRIVACY", st.Revision, now)
	_ = rm.poll(st, now.Add(time.Second)) // lost response
	got := rm.poll(st, now.Add(3*time.Second))
	if len(got) != 1 || receipt == "" || got[0].Receipt != receipt || got[0].Scene != "PRIVACY" || got[0].Stream != st.Stream || got[0].Revision != st.Revision {
		t.Fatalf("retry: %+v", got)
	}
	st.Scene, st.Revision, st.SceneAck, st.SceneApplied = "PRIVACY", "second", receipt, true
	for i := 4; i <= 6; i++ {
		if got := rm.poll(st, now.Add(time.Duration(i)*time.Second)); len(got) != 0 {
			t.Fatalf("replayed: %+v", got)
		}
	}
	if rm.snapshot(now.Add(6 * time.Second))["sceneResult"] != "applied" {
		t.Fatal("missing confirmation")
	}
}

func TestSceneSupersededByLocalChange(t *testing.T) {
	rm := &remote{dir: t.TempDir()}
	now := time.Now()
	st := liveRemote(t, rm, now)
	if rm.add("LIVE", st.Revision, now) == "" {
		t.Fatal("pick refused")
	}
	st.Scene, st.Revision, st.PrivacyLocked = "PRIVACY", "second", true
	if got := rm.poll(st, now); len(got) != 0 {
		t.Fatal("stale pick delivered")
	}
	if rm.add("LIVE", st.Revision, now) != "" || rm.snapshot(now)["sceneResult"] != "superseded" {
		t.Fatal("privacy bypass")
	}
}

func TestSceneReceiptScopeAndRejection(t *testing.T) {
	rm := &remote{dir: t.TempDir()}
	now := time.Now()
	st := liveRemote(t, rm, now)
	st.SceneAck = rm.add("BRB", st.Revision, now)
	st.SceneApplied = true
	current := rm.add("PRIVACY", st.Revision, now)
	if got := rm.poll(st, now); len(got) != 1 || got[0].Receipt != current {
		t.Fatalf("old ack consumed new pick: %+v", got)
	}
	st.SceneAck, st.SceneApplied = current, false
	if got := rm.poll(st, now); len(got) != 0 || rm.snapshot(now)["sceneResult"] != "rejected" {
		t.Fatal("rejected command replayed")
	}
}

func TestLegacyPhoneCannotAuthorizeSceneChanges(t *testing.T) {
	rm := &remote{dir: t.TempDir()}
	now := time.Now()
	setStreamID(rm.dir, "streamAAAAAAAA")
	rm.poll(remoteStatus{Live: true, Scene: "PRIVACY"}, now)
	if rm.add("LIVE", "", now) != "" {
		t.Fatal("unscoped scene accepted")
	}
}

func TestOneShotActionsStayOnTheirStream(t *testing.T) {
	rm := &remote{dir: t.TempDir()}
	now := time.Now()
	liveRemote(t, rm, now)
	if !rm.skip(now) || !rm.live(remoteCmd{Action: remoteRaid, Channel: "friend"}, now) {
		t.Fatal("not queued")
	}
	setStreamID(rm.dir, "streamBBBBBBBB")
	if got := rm.poll(remoteStatus{Stream: "streamBBBBBBBB", Live: true}, now); len(got) != 0 {
		t.Fatal("old actions crossed streams")
	}
}
