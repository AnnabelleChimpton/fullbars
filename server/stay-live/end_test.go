// SPDX-License-Identifier: Apache-2.0
package main

import (
	"bytes"
	"context"
	"errors"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// How the keeper tells "the streamer ended" from a dropout (end.go, keeper.onEnded). The first real stream went off
// Twitch twice because any session closing right after data counted as the streamer ending: once on a demux error,
// once when the phone closed its old session to reconnect.

type endFixture struct {
	k   *keeper
	evs *[]string
	t0  time.Time
	dts int64
}

func liveKeeper(t *testing.T, appEnds bool) *endFixture {
	t.Helper()
	evs := &[]string{}
	k, err := newKeeper(&rec{}, testSlate(), 3000, 1500*time.Millisecond, 10*time.Minute, func(e string) { *evs = append(*evs, e) })
	if err != nil {
		t.Fatal(err)
	}
	k.appEnds = appEnds
	k.st = stateWaiting
	f := &endFixture{k: k, evs: evs, t0: time.Unix(5000, 0), dts: 1000}
	f.connect(1)
	f.frame(1, true, f.t0)
	if k.st != stateLive {
		t.Fatal("expected live")
	}
	return f
}

func (f *endFixture) connect(s int) { _ = f.k.onLive(liveEvent{session: s, connected: true}, f.t0) }

func (f *endFixture) frame(s int, key bool, at time.Time) {
	f.dts += 3000
	_ = f.k.onLive(liveEvent{session: s, a: &au{kind: kindVideo, pts: f.dts, dts: f.dts, key: key}}, at)
}

func (f *endFixture) end(s int, err error, at time.Time) {
	_ = f.k.onLive(liveEvent{session: s, ended: true, err: err}, at)
}

func (f *endFixture) log() string { return strings.Join(*f.evs, "\n") }

func (f *endFixture) has(t *testing.T, sub string) {
	t.Helper()
	if !strings.Contains(f.log(), sub) {
		t.Errorf("missing event %q in:\n%s", sub, f.log())
	}
}

func TestSessionEndsAreDropouts(t *testing.T) {
	for _, c := range []struct {
		name  string
		err   error
		after time.Duration
		why   string
	}{
		{"closed by the phone", nil, 200 * time.Millisecond, "(closed by the phone)"},
		{"demux error", errors.New("astits: building new data failed: slice length is 2568, offset 5493 is invalid"), 100 * time.Millisecond, "offset 5493 is invalid"},
		{"timed out", nil, 31 * time.Second, "(timed out 31s after its last data)"},
	} {
		t.Run(c.name, func(t *testing.T) {
			f := liveKeeper(t, true)
			at := f.t0.Add(c.after)
			f.end(1, c.err, at)
			if f.k.finished {
				t.Fatal("a session ending must not end the stream")
			}
			if c.after < time.Second && (f.k.st != stateSlate || f.k.onWeak) {
				t.Fatalf("expected the BRB slate on air, st=%v onWeak=%v", f.k.st, f.k.onWeak)
			}
			f.has(t, "SLATE: session 1 lost (")
			f.has(t, c.why)
			clean := c.err == nil && c.after < endGrace
			if clean {
				// The phone closed it: the app's end request may have been lost, so the long fallback is armed. A
				// reconnect a few seconds later (below) is well inside it.
				f.k.checkEnd(at.Add(cleanEndWaitApp - time.Second))
				if f.k.finished || f.k.cleanEndAt.IsZero() {
					t.Fatalf("expected the fallback armed and still waiting (finished=%v)", f.k.finished)
				}
			} else {
				f.k.checkEnd(at.Add(time.Hour)) // a dropout: only the hold timer ends it
				if f.k.finished || !f.k.cleanEndAt.IsZero() {
					t.Fatal("a dropout must not start the clean-close fallback")
				}
			}
			// The phone reconnects: live again on its keyframe.
			f.connect(2)
			f.frame(2, true, at.Add(2*time.Second))
			if f.k.st != stateLive || f.k.session != 2 {
				t.Fatalf("expected live on session 2, st=%v session=%d", f.k.st, f.k.session)
			}
			f.k.checkEnd(at.Add(time.Hour))
			if f.k.finished {
				t.Fatal("the phone reconnected: not the end")
			}
		})
	}
}

func TestEndRequestWhileLiveWaitsForTheSessionToClose(t *testing.T) {
	f := liveKeeper(t, true)
	at := f.t0.Add(100 * time.Millisecond)
	f.k.onEndRequest(at, endAsk{at: at})
	if f.k.finished || f.k.st != stateLive {
		t.Fatal("the last frames should still go out until the phone closes the session")
	}
	f.frame(1, false, f.t0.Add(200*time.Millisecond))
	f.end(1, nil, f.t0.Add(300*time.Millisecond))
	if !f.k.finished {
		t.Fatal("the session closing after /v1/end should end the stream")
	}
	f.has(t, "stream ended by the streamer (the app said so; session 1 closed)")
}

// The app asks to end (POST /v1/end) and closes its session at once, before the watcher's next poll: the close
// must end the stream, not put the slate on air for a moment.
func TestEndRequestNotYetPolledWhenTheSessionCloses(t *testing.T) {
	for _, c := range []struct {
		name    string
		passed  bool // the watcher already passed it on (waiting in k.ends)
		pending bool // still in the file, not yet polled
	}{{"passed on", true, false}, {"not yet polled", false, true}} {
		t.Run(c.name, func(t *testing.T) {
			f := liveKeeper(t, true)
			ends := make(chan endAsk, 1)
			if c.passed {
				ends <- endAsk{at: f.t0, by: endByApp}
			}
			f.k.ends = ends
			pending := c.pending
			f.k.endPending = func() (string, bool) { p := pending; pending = false; return endByApp, p }
			f.end(1, nil, f.t0.Add(200*time.Millisecond))
			if !f.k.finished || f.k.st == stateSlate {
				t.Fatalf("expected the stream to end without the slate, finished=%v st=%v", f.k.finished, f.k.st)
			}
			f.has(t, "stream ended by the streamer (the app said so; session 1 closed)")
		})
	}
	// A dropout (a timeout, long after the last data) is not taken for an end, whatever is pending.
	f := liveKeeper(t, true)
	f.k.endPending = func() (string, bool) { t.Fatal("a timeout must not look for an end request"); return "", false }
	f.end(1, nil, f.t0.Add(31*time.Second))
	if f.k.finished {
		t.Fatal("a timed-out session is a dropout")
	}
}

func TestEndRequestAfterTheSessionClosedEndsAtOnce(t *testing.T) {
	f := liveKeeper(t, false)
	f.end(1, nil, f.t0.Add(100*time.Millisecond)) // the phone closed first: a dropout so far
	if f.k.finished || f.k.st != stateSlate {
		t.Fatal("expected the slate")
	}
	f.k.onEndRequest(f.t0.Add(400*time.Millisecond), endAsk{at: f.t0.Add(400 * time.Millisecond)})
	if !f.k.finished {
		t.Fatal("/v1/end on the slate should end the stream at once")
	}
	f.has(t, "stream ended by the streamer (the app said so)")
}

func TestEndRequestWithoutTheSessionClosingEndsAfterEndWait(t *testing.T) {
	f := liveKeeper(t, true)
	asked := f.t0.Add(time.Second)
	f.k.onEndRequest(asked, endAsk{at: asked})
	f.k.checkEnd(asked.Add(endWait - 100*time.Millisecond))
	if f.k.finished {
		t.Fatal("ended before endWait")
	}
	f.k.checkEnd(asked.Add(endWait + 100*time.Millisecond))
	if !f.k.finished {
		t.Fatal("expected the stream to end endWait after /v1/end")
	}
	f.has(t, "session 1 was still open after 5s")
}

func TestEndRequestWhileWaitingIsIgnored(t *testing.T) {
	k, _ := newKeeper(&rec{}, testSlate(), 3000, 1500*time.Millisecond, 0, func(string) {})
	k.st = stateWaiting
	k.onEndRequest(time.Unix(1, 0), endAsk{at: time.Unix(1, 0)})
	k.checkEnd(time.Unix(100, 0))
	if k.finished {
		t.Fatal("nothing is live: nothing to end")
	}
}

func TestCleanCloseFallbackForAppsThatDontCallEnd(t *testing.T) {
	// No reconnect: the stream ends cleanEndWait after the phone closed the session.
	f := liveKeeper(t, false)
	closed := f.t0.Add(500 * time.Millisecond)
	f.end(1, nil, closed)
	f.k.checkEnd(closed.Add(cleanEndWait - time.Second))
	if f.k.finished {
		t.Fatal("ended before cleanEndWait")
	}
	f.k.checkEnd(closed.Add(cleanEndWait + time.Second))
	if !f.k.finished {
		t.Fatal("expected the fallback to end the stream")
	}
	f.has(t, "stream ended by the streamer (the phone closed session 1 and nothing reconnected within 20s)")

	// A reconnect cancels it.
	f = liveKeeper(t, false)
	f.end(1, nil, closed)
	f.connect(2)
	f.k.checkEnd(closed.Add(time.Hour))
	if f.k.finished {
		t.Fatal("the phone reconnected: not the end")
	}
	f.has(t, "session 2 connected: the phone is reconnecting, not ending")

	// A session that times out (a dropout, not the phone closing it) never starts the fallback.
	f = liveKeeper(t, false)
	f.end(1, nil, f.t0.Add(31*time.Second))
	f.k.checkEnd(f.t0.Add(time.Hour))
	if f.k.finished {
		t.Fatal("a timeout is a dropout: only the hold timer ends it")
	}
}

// The second interruption of the first stream, replayed: two handshakes at once (sessions 2 and 3), the stream on
// session 3, then the duplicate times out and the phone closes session 3 to reconnect.
func TestDuplicateAndSupersededSessionsDontAffectTheLiveOne(t *testing.T) {
	for _, appEnds := range []bool{true, false} {
		f := liveKeeper(t, appEnds)
		at := f.t0.Add(time.Minute)
		f.end(1, errors.New("astits: building new data failed"), at) // session 1 lost
		f.connect(2)
		f.connect(3)
		f.frame(3, true, at.Add(6*time.Second))
		if f.k.st != stateLive || f.k.session != 3 {
			t.Fatalf("expected live on session 3, st=%v session=%d", f.k.st, f.k.session)
		}
		f.end(2, nil, at.Add(36*time.Second)) // the duplicate that never carried the stream
		if f.k.st != stateLive || f.k.finished || !f.k.cleanEndAt.IsZero() {
			t.Fatalf("the duplicate session's end changed the keeper (st=%v finished=%v)", f.k.st, f.k.finished)
		}
		f.has(t, "session 2 ended, but session 3 is the live one: ignored")
		f.frame(3, false, at.Add(36*time.Second))
		f.end(3, nil, at.Add(36100*time.Millisecond)) // the phone reconnects: closes session 3 cleanly
		if f.k.finished || f.k.st != stateSlate {
			t.Fatalf("a reconnect must show the slate, not end the stream (st=%v finished=%v)", f.k.st, f.k.finished)
		}
		f.connect(4)
		f.frame(4, true, at.Add(38*time.Second))
		f.k.checkEnd(at.Add(time.Hour))
		if f.k.finished || f.k.st != stateLive || f.k.session != 4 {
			t.Fatalf("expected live on session 4 (appEnds=%v): st=%v session=%d finished=%v", appEnds, f.k.st, f.k.session, f.k.finished)
		}
		// Session 3's old data still draining changes nothing.
		f.frame(3, true, at.Add(38*time.Second))
		if f.k.session != 4 {
			t.Fatal("an older session took over again")
		}
	}
}

// The duplicate is the newer handshake and the stream stays on the older one: the newer one ending is ignored too.
func TestNewerSessionThatNeverCarriedTheStreamIsIgnored(t *testing.T) {
	f := liveKeeper(t, true)
	f.connect(2)
	f.end(2, nil, f.t0.Add(30*time.Second))
	if f.k.st != stateLive || f.k.finished {
		t.Fatal("session 2 never carried the stream; its end must not matter")
	}
	f.has(t, "but session 1 is the live one: ignored")
}

func TestEndRequestFiles(t *testing.T) {
	dir := t.TempDir()
	if appCallsEnd(dir) {
		t.Fatal("no request yet")
	}
	if _, ok := takeEndRequest(dir); ok {
		t.Fatal("no request yet")
	}
	now := time.Now()
	if err := requestEnd(dir, now); err != nil {
		t.Fatal(err)
	}
	if !appCallsEnd(dir) {
		t.Fatal("expected the app to be recorded as calling /v1/end")
	}
	e, ok := takeEndRequest(dir)
	if !ok || e.at.Sub(now).Abs() > time.Millisecond || e.by != endByApp {
		t.Fatalf("got %v %v, want %v by the app", e, ok, now)
	}
	if _, ok := takeEndRequest(dir); ok {
		t.Fatal("a request must be taken only once")
	}
	if !appCallsEnd(dir) {
		t.Fatal("app-calls-end must stay")
	}
}

func TestWatchEndRequestsDropsStaleOnes(t *testing.T) {
	dir := t.TempDir()
	started := time.Now()
	_ = requestEnd(dir, started.Add(-time.Second)) // an earlier stream's
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	ends := make(chan endAsk, 1)
	go watchEndRequests(ctx, dir, started, ends)
	select {
	case <-ends:
		t.Fatal("a request from before the keeper started was passed on")
	case <-time.After(3 * endPoll):
	}
	_ = requestEnd(dir, time.Now())
	select {
	case <-ends:
	case <-time.After(2 * time.Second):
		t.Fatal("the request was not passed on")
	}
}

// demuxLive skips a damaged PES and carries on; demuxAUs (slates) still refuses it. The damage is the first stream's:
// an audio PES whose declared length runs past the data that arrived.
func TestDemuxLiveSkipsDamagedPES(t *testing.T) {
	var buf bytes.Buffer
	out := newTSOut(&buf)
	for i := int64(0); i < 10; i++ {
		_ = out.write(&au{kind: kindVideo, data: []byte{0, 0, 0, 1, 0x65, 0x88, byte(i)}, key: true}, 9000+i*3000, 9000+i*3000)
		a := adts(4)
		_ = out.write(&au{kind: kindAudio, data: a, dur: adtsDuration(a)}, 9000+i*3000, 9000+i*3000)
	}
	ts := buf.Bytes()
	// Find the 4th audio PES start and make its PES_packet_length claim 1000 bytes more than it has.
	n := 0
	for i := 0; i+188 <= len(ts); i += 188 {
		p := ts[i : i+188]
		if uint16(p[1]&0x1f)<<8|uint16(p[2]) != outAudioPID || p[1]&0x40 == 0 {
			continue
		}
		if n++; n == 4 {
			off := 4
			if p[3]&0x20 != 0 {
				off += 1 + int(p[4])
			}
			l := int(p[off+4])<<8 | int(p[off+5]) + 1000
			p[off+4], p[off+5] = byte(l>>8), byte(l)
			break
		}
	}
	if n != 4 {
		t.Fatal("test stream has too few audio PES")
	}

	var strict int
	if err := demuxAUs(context.Background(), bytes.NewReader(ts), func(*au) { strict++ }); err == nil {
		t.Fatal("demuxAUs should refuse damaged data (slates must be whole)")
	}

	var v, a int
	var skipped []error
	err := demuxLive(context.Background(), bytes.NewReader(ts), func(x *au) {
		if x.kind == kindVideo {
			v++
		} else {
			a++
		}
	}, func(err error) { skipped = append(skipped, err) }, nil)
	if err != nil {
		t.Fatalf("demuxLive ended on damaged data: %v", err)
	}
	if len(skipped) != 1 || v != 10 || a != 9 {
		t.Fatalf("got %d video, %d audio, %d skipped (%v); want 10, 9, 1", v, a, len(skipped), skipped)
	}
}

// Garbage that isn't MPEG-TS at all still ends the session instead of being skipped forever.
func TestDemuxLiveGivesUpOnGarbage(t *testing.T) {
	junk := bytes.Repeat([]byte{0x12, 0x34, 0x56, 0x78}, 188*(maxSkipsInARow+50)/4)
	skips := 0
	err := demuxLive(context.Background(), bytes.NewReader(junk), func(*au) {}, func(error) { skips++ }, nil)
	if err == nil || skips != maxSkipsInARow {
		t.Fatalf("err=%v skips=%d", err, skips)
	}
}

func TestEndRequestForAnEarlierStreamIsDropped(t *testing.T) {
	dir := t.TempDir()
	// Nothing named yet: every request counts, as with older apps.
	if endIsStale(dir, "") || endIsStale(dir, "streamAAAAAAAA") {
		t.Fatal("with no stream named on the server, nothing is stale")
	}
	setStreamID(dir, "streamAAAAAAAA")
	if endIsStale(dir, "streamAAAAAAAA") {
		t.Fatal("the newest stream's own end request")
	}
	if endIsStale(dir, "") {
		t.Fatal("an app that names no stream is taken at its word")
	}
	// The streamer went live again before the first stream's request landed.
	setStreamID(dir, "streamBBBBBBBB")
	if !endIsStale(dir, "streamAAAAAAAA") {
		t.Fatal("a request naming the earlier stream must be dropped")
	}
	if endIsStale(dir, "streamBBBBBBBB") {
		t.Fatal("the new stream's own request")
	}
	// A stream started without a name (the server's own output) forgets the old one.
	setStreamID(dir, "")
	if endIsStale(dir, "streamAAAAAAAA") {
		t.Fatal("no newest name: nothing to judge against")
	}
	for _, bad := range []string{"short", "has space in it", "../../etc/passwd", strings.Repeat("x", 65)} {
		setStreamID(dir, "streamBBBBBBBB")
		setStreamID(dir, bad)
		if _, err := os.Stat(filepath.Join(dir, streamIDFile)); err == nil {
			t.Fatalf("%q is not a stream name and must not be stored", bad)
		}
	}
}

// The app calls /v1/end, but this time the request was lost (2026-12-05, after a raid): the phone closed its session
// and never came back. The stream ends cleanEndWaitApp later instead of after the full hold. A dropout still doesn't.
func TestCleanCloseFallbackForAppsThatCallEnd(t *testing.T) {
	f := liveKeeper(t, true)
	closed := f.t0.Add(500 * time.Millisecond)
	f.end(1, nil, closed)
	if f.k.finished || f.k.st != stateSlate {
		t.Fatal("a clean close is a reconnect until shown otherwise: the slate goes on air")
	}
	f.k.checkEnd(closed.Add(cleanEndWaitApp - time.Second))
	if f.k.finished {
		t.Fatal("ended before cleanEndWaitApp")
	}
	f.k.checkEnd(closed.Add(cleanEndWaitApp + time.Second))
	if !f.k.finished {
		t.Fatal("expected the fallback to end the stream")
	}
	f.has(t, "if nothing reconnects within 1m30s (and the app's end request doesn't arrive first)")
	f.has(t, "stream ended by the streamer (the phone closed session 1 and nothing reconnected within 1m30s)")
	if cleanEndWaitApp >= 10*time.Minute/2 || cleanEndWaitApp < 6*8*time.Second {
		t.Fatalf("cleanEndWaitApp %v: well past several 8 s reconnect tries, well short of the hold", cleanEndWaitApp)
	}

	// A session that times out is a dropout: held for the full hold.
	f = liveKeeper(t, true)
	f.end(1, nil, f.t0.Add(31*time.Second))
	f.k.checkEnd(f.t0.Add(time.Hour))
	if f.k.finished {
		t.Fatal("a timeout is a dropout: only the hold timer ends it")
	}
}

// An end request that arrives while the keeper waits for the phone's first keyframe: the session that had already
// connected is the stream that ended, and must not go live and hold the slate for the full hold. One that connects
// after the request is a new stream and goes live as usual.
func TestEndWhileWaitingStopsTheSessionThatConnectedBefore(t *testing.T) {
	newWaiting := func() (*keeper, *rec, *[]string) {
		r, evs := &rec{}, &[]string{}
		k, err := newKeeper(r, testSlate(), 3000, 1500*time.Millisecond, 10*time.Minute, func(e string) { *evs = append(*evs, e) })
		if err != nil {
			t.Fatal(err)
		}
		k.st = stateWaiting
		return k, r, evs
	}
	key := func(dts int64) *au { return &au{kind: kindVideo, pts: dts, dts: dts, key: true} }
	t0 := time.Unix(5000, 0)

	k, r, evs := newWaiting()
	_ = k.onLive(liveEvent{session: 1, connected: true}, t0)
	k.onEndRequest(t0.Add(2*time.Second), endAsk{at: t0.Add(1500 * time.Millisecond)})
	if k.finished {
		t.Fatal("nothing is on air yet: nothing to end now")
	}
	_ = k.onLive(liveEvent{session: 1, a: key(1000)}, t0.Add(2100*time.Millisecond))
	if !k.finished || k.st == stateLive || len(r.v) != 0 {
		t.Fatalf("the ended stream's session went live (finished=%v st=%v written=%d)", k.finished, k.st, len(r.v))
	}
	if !strings.Contains(strings.Join(*evs, "\n"), "stream ended by the streamer (the app said so before session 1 went live)") {
		t.Fatalf("missing the end event in %q", *evs)
	}

	// A new stream after a stray request: it connected after it, so it goes live, and the request is forgotten.
	k, r, _ = newWaiting()
	k.onEndRequest(t0, endAsk{at: t0})
	_ = k.onLive(liveEvent{session: 1, connected: true}, t0.Add(5*time.Second))
	_ = k.onLive(liveEvent{session: 1, a: key(1000)}, t0.Add(5100*time.Millisecond))
	if k.finished || k.st != stateLive || len(r.v) != 1 || !k.waitEndAt.IsZero() {
		t.Fatalf("a stream that connected after the request must go live (finished=%v st=%v)", k.finished, k.st)
	}

	// The ended session never sends a keyframe; the phone's next stream connects later and goes live.
	k, _, _ = newWaiting()
	_ = k.onLive(liveEvent{session: 1, connected: true}, t0)
	k.onEndRequest(t0.Add(time.Second), endAsk{at: t0.Add(time.Second)})
	_ = k.onLive(liveEvent{session: 1, ended: true}, t0.Add(1200*time.Millisecond))
	_ = k.onLive(liveEvent{session: 2, connected: true}, t0.Add(30*time.Second))
	_ = k.onLive(liveEvent{session: 2, a: key(1000)}, t0.Add(31*time.Second))
	if k.finished || k.st != stateLive || k.session != 2 {
		t.Fatalf("the next stream must go live (finished=%v st=%v session=%d)", k.finished, k.st, k.session)
	}
}

// A Weak signal report processed after its session's end (watchLoss races the session closing) used to hold the
// Weak signal slate, and pause the hold timer, for good: the stream never ended.
func TestLateWeakReportAfterTheSessionEndedChangesNothing(t *testing.T) {
	hold := 10 * time.Minute
	k, _ := newKeeper(&rec{}, testSlate(), 3000, 1500*time.Millisecond, hold, func(string) {})
	k.installWeak(testSlate())
	k.st = stateWaiting
	t0 := time.Unix(3000, 0)
	_ = k.onLive(liveEvent{session: 1, a: &au{kind: kindVideo, pts: 1000, dts: 1000, key: true}}, t0)
	end := t0.Add(31 * time.Second)
	_ = k.onLive(liveEvent{session: 1, ended: true}, end)
	k.onQuality(qualityEvent{session: 1, weak: true, lost: 30}, end.Add(time.Millisecond))
	if k.weakHeld || k.onWeak {
		t.Fatal("a weak report for a session that has ended must change nothing")
	}
	if stop, err := k.tick(end.Add(hold - time.Second)); stop || err != nil {
		t.Fatalf("ended before the hold ran out: %v %v", stop, err)
	}
	if stop, err := k.tick(end.Add(hold + time.Second)); !stop || err != nil {
		t.Fatalf("the hold timer must still end the stream: %v %v", stop, err)
	}

	// A new session takes the weak reports again.
	k, _ = newKeeper(&rec{}, testSlate(), 3000, 1500*time.Millisecond, hold, func(string) {})
	k.installWeak(testSlate())
	k.st = stateWaiting
	_ = k.onLive(liveEvent{session: 1, a: &au{kind: kindVideo, pts: 1000, dts: 1000, key: true}}, t0)
	_ = k.onLive(liveEvent{session: 1, ended: true}, end)
	_ = k.onLive(liveEvent{session: 2, a: &au{kind: kindVideo, pts: 9000, dts: 9000, key: true}}, end.Add(time.Second))
	k.onQuality(qualityEvent{session: 2, weak: true, lost: 30}, end.Add(2*time.Second))
	if !k.weakHeld || !k.onWeak {
		t.Fatal("session 2's weak report must put the Weak signal slate on air")
	}
}

// On the Weak signal slate the hold timer waits while the phone's (damaged) data keeps arriving, and runs from the
// last of it once it stops.
func TestWeakHoldCountsFromTheLastData(t *testing.T) {
	hold := 10 * time.Minute
	k, _ := newKeeper(&rec{}, testSlate(), 3000, 1500*time.Millisecond, hold, func(string) {})
	k.installWeak(testSlate())
	k.st = stateWaiting
	t0 := time.Unix(3000, 0)
	_ = k.onLive(liveEvent{session: 1, a: &au{kind: kindVideo, pts: 1000, dts: 1000, key: true}}, t0)
	k.onQuality(qualityEvent{session: 1, weak: true, lost: 30}, t0.Add(time.Second))
	last := t0.Add(15 * time.Minute)
	_ = k.onLive(liveEvent{session: 1, a: &au{kind: kindVideo, pts: 4000, dts: 4000}}, last)
	if stop, _ := k.tick(last.Add(hold - time.Second)); stop {
		t.Fatal("the weak session was sending until a moment ago: the hold must not run out")
	}
	if stop, _ := k.tick(last.Add(hold + time.Second)); !stop {
		t.Fatal("no data for the whole hold: the hold must run out")
	}
}

// A new stream set up while this keeper holds the slate for the old one is never spliced into the old one's outputs.
func TestNewStreamIsNotSplicedIntoTheOldOutputs(t *testing.T) {
	f := liveKeeper(t, true)
	changed := false
	f.k.outputChanged = func() bool { return changed }
	f.end(1, errors.New("lost"), f.t0.Add(time.Second))
	f.connect(2)
	f.frame(2, true, f.t0.Add(3*time.Second))
	if f.k.finished || f.k.st != stateLive || f.k.session != 2 {
		t.Fatal("same outputs: a reconnect goes live as always")
	}
	f.end(2, errors.New("lost"), f.t0.Add(5*time.Second))
	changed = true // the app has set up a new stream meanwhile
	f.connect(3)
	if !f.k.finished || f.k.session != 2 {
		t.Fatalf("the new stream's session must end this keeper (finished=%v session=%d)", f.k.finished, f.k.session)
	}
	f.has(t, "session 3 is a new stream with other outputs")

	// The same when its data is the first the keeper hears of it.
	f = liveKeeper(t, true)
	f.k.outputChanged = func() bool { return true }
	f.end(1, errors.New("lost"), f.t0.Add(time.Second))
	before := len(f.k.out.(*rec).v)
	f.frame(2, true, f.t0.Add(3*time.Second))
	if !f.k.finished || f.k.session != 1 || len(f.k.out.(*rec).v) != before {
		t.Fatal("the new stream's data must not go out on the old stream's outputs")
	}

	// Before the output opens there's nothing to protect: the keeper opens it with what the app set last.
	k, _ := newKeeper(&rec{}, testSlate(), 3000, 1500*time.Millisecond, 0, func(string) {})
	k.st = stateWaiting
	k.outputChanged = func() bool { return true }
	_ = k.onLive(liveEvent{session: 1, connected: true}, f.t0)
	_ = k.onLive(liveEvent{session: 1, a: &au{kind: kindVideo, pts: 1000, dts: 1000, key: true}}, f.t0)
	if k.finished || k.st != stateLive {
		t.Fatal("a waiting keeper must go live")
	}
}

// The app sets up a stream (PUT /v1/output, then PUT /v1/extra-outputs) while the server still runs an earlier one:
// the server ends that one, so a fresh keeper opens the new outputs. It leaves alone a stream that is the same one.
func TestNewStreamSetUpEndsTheEarlierOne(t *testing.T) {
	dir := t.TempDir()
	p, err := loadPairing(dir, false)
	if err != nil {
		t.Fatal(err)
	}
	c := &control{dir: dir, events: filepath.Join(dir, "events.jsonl")}
	h := c.handler()
	put := func(path, body string) {
		t.Helper()
		req := httptest.NewRequest("PUT", path, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+p.Token)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		if w.Code != 200 {
			t.Fatalf("%s %s: %d %s", path, body, w.Code, w.Body)
		}
	}
	state := func(s string) { _ = os.WriteFile(filepath.Join(dir, stateFile), []byte(`{"state":"`+s+`"}`), 0o644) }
	ended := func() bool { _, ok := takeEndRequest(dir); return ok }
	const twitch = "rtmps://ingest.example/app/live_1_KEY"
	const kick = `{"outputs":[{"name":"Kick","url":"rtmps://kick.example/app/KICKKEY"}]`

	state("waiting")
	put("/v1/output", `{"url":"`+twitch+`","stream":"streamAAAAAAAA"}`)
	put("/v1/extra-outputs", kick+`}`)
	if ended() {
		t.Fatal("nothing was running: nothing to end")
	}
	state("slate") // stream A's end was lost: the server holds its slate

	put("/v1/output", `{"url":"`+twitch+`","stream":"streamAAAAAAAA"}`)
	put("/v1/extra-outputs", kick+`}`)
	if ended() {
		t.Fatal("the same stream, the same outputs: nothing to end")
	}
	put("/v1/output", `{"url":"`+twitch+`?bandwidthtest=true","stream":"streamBBBBBBBB"}`)
	if !ended() {
		t.Fatal("a new stream (a Test one): the held one must end")
	}
	if appCallsEnd(dir) {
		t.Fatal("the server's own end says nothing about whether the app calls /v1/end")
	}
	put("/v1/output", `{"url":"`+twitch+`","stream":"streamBBBBBBBB"}`)
	if !ended() {
		t.Fatal("the output changed: the held one must end")
	}
	put("/v1/extra-outputs", `{"outputs":[]}`)
	if !ended() {
		t.Fatal("an extra output was turned off: the held one must end")
	}
	put("/v1/extra-outputs", `{"outputs":[],"stream":"streamBBBBBBBB"}`)
	if ended() {
		t.Fatal("the same extras for the same stream: nothing to end")
	}

	// The server keeps its own output: the app names the stream on the extras only.
	put("/v1/extra-outputs", `{"outputs":[],"stream":"streamCCCCCCCC"}`)
	if !ended() || readStreamID(dir) != "streamCCCCCCCC" {
		t.Fatalf("a new stream named on the extras: ended=false or name %q", readStreamID(dir))
	}
	if !endIsStale(dir, "streamBBBBBBBB") {
		t.Fatal("a late end for the stream before must now be stale")
	}
	put("/v1/extra-outputs", `{"outputs":[]}`) // an older app names none: the name stays
	if ended() || readStreamID(dir) != "streamCCCCCCCC" {
		t.Fatal("extras without a stream name must leave the name alone")
	}

	// Live and output errors count as running; waiting doesn't.
	for _, st := range []string{"live", "weak", "error"} {
		state(st)
		put("/v1/output", `{"url":"`+twitch+`","stream":"stream`+st+`XXXX"}`)
		if !ended() {
			t.Fatalf("state %s: the earlier stream must end", st)
		}
	}
	state("waiting")
	put("/v1/output", `{"url":"`+twitch+`","stream":"streamDDDDDDDD"}`)
	if ended() {
		t.Fatal("waiting: nothing to end")
	}
}

// Who asked for an end goes next to the request, which stays one line holding its time; the event log says who.
func TestEndRequestSaysWhoAsked(t *testing.T) {
	dir := t.TempDir()
	now := time.Now()
	if err := writeEndRequest(dir, now, endByMod); err != nil {
		t.Fatal(err)
	}
	b, _ := os.ReadFile(filepath.Join(dir, endRequestFile))
	if _, err := time.Parse(time.RFC3339Nano, strings.TrimSpace(string(b))); err != nil {
		t.Fatalf("the request must stay one line holding its time: %q", b)
	}
	if e, ok := takeEndRequest(dir); !ok || e.by != endByMod {
		t.Fatalf("got %+v %v", e, ok)
	}
	if _, err := os.Stat(filepath.Join(dir, endByFile)); err == nil {
		t.Fatal("who asked must be taken with the request")
	}
	_ = writeEndRequest(dir, now, endByNewStream)
	_ = requestEnd(dir, now) // the app's, right after: it's the app's
	if e, _ := takeEndRequest(dir); e.by != endByApp {
		t.Fatalf("got %q", e.by)
	}
	_ = os.WriteFile(filepath.Join(dir, endRequestFile), []byte(now.UTC().Format(time.RFC3339Nano)+"\n"), 0o644)
	if e, ok := takeEndRequest(dir); !ok || e.by != endByApp {
		t.Fatal("a request with nobody named is the app's")
	}

	for by, want := range map[string]string{
		endByApp:       "stream ended by the streamer (the app said so)",
		endByMod:       "stream ended by a mod (from the mod remote)",
		endByNewStream: "stream ended for a new stream (the app set up a new stream)",
	} {
		f := liveKeeper(t, true)
		f.end(1, errors.New("lost"), f.t0.Add(time.Second)) // on the slate
		f.k.onEndRequest(f.t0.Add(2*time.Second), endAsk{at: f.t0.Add(2 * time.Second), by: by})
		if !f.k.finished {
			t.Fatal("expected the end")
		}
		f.has(t, want)
		var a airTracker
		for _, e := range *f.evs {
			a.add(e)
		}
		if a.state().State != "waiting" {
			t.Fatalf("%s: the status must show the stream over: %+v", by, a.state())
		}
	}
	// While live, the end waits for the session to close and still says who.
	f := liveKeeper(t, true)
	f.k.onEndRequest(f.t0.Add(time.Second), endAsk{at: f.t0.Add(time.Second), by: endByMod})
	f.has(t, "a mod ended the stream from the remote: ending the output when session 1 closes")
	f.k.checkEnd(f.t0.Add(time.Second + endWait + time.Millisecond))
	f.has(t, "stream ended by a mod (from the mod remote; session 1 was still open after 5s)")
}

func TestOrderedStreamNames(t *testing.T) {
	for id, want := range map[string]int64{"lz3k9q2a-AbCdEfGh": 1722050272306, "0-x": 0, "zzzzzzzzzzzz-a": 4738381338321616895} {
		if got, ok := streamTime(id); !ok || got != want {
			t.Errorf("streamTime(%q) = %d %v, want %d", id, got, ok, want)
		}
	}
	for _, id := range []string{"AbCdEfGhIjKlMnOpQrStUv", "LZ3K9Q2A-abc", "-abc", "lz3k9q2a-", "lz3k9q2a_abc", "zzzzzzzzzzzzz-a", "lz.k9q2a-abc"} {
		if _, ok := streamTime(id); ok {
			t.Errorf("%q carries no time", id)
		}
	}
	if !olderGoLive("lz3k9q2b-x", "lz3k9q2a-y") || olderGoLive("lz3k9q2a-y", "lz3k9q2b-x") || olderGoLive("lz3k9q2a-x", "lz3k9q2a-y") {
		t.Fatal("ordering")
	}
	if olderGoLive("lz3k9q2b-x", "AbCdEfGhIjKlMnOpQrStUv") || olderGoLive("AbCdEfGhIjKlMnOpQrStUv", "lz3k9q2a-y") || olderGoLive("", "lz3k9q2a-y") {
		t.Fatal("a name without its time can't be ordered")
	}
}

// A request from a go-live the app gave up on arrives after the newer one: refused, and it changes nothing.
func TestOlderGoLiveIsRefused(t *testing.T) {
	dir := t.TempDir()
	p, _ := loadPairing(dir, false)
	c := &control{dir: dir, events: filepath.Join(dir, "events.jsonl")}
	h := c.handler()
	put := func(path, body string) (int, string) {
		req := httptest.NewRequest("PUT", path, strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+p.Token)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		return w.Code, w.Body.String()
	}
	_ = os.WriteFile(filepath.Join(dir, stateFile), []byte(`{"state":"live"}`), 0o644)
	const newer, older = "lz3k9q2b-NEWnewNEW", "lz3k9q2a-OLDoldOLD"
	setStreamID(dir, newer)
	_ = os.WriteFile(filepath.Join(dir, outputFile), []byte("rtmps://ingest.example/app/live_NEW\n"), 0o600)
	_ = os.WriteFile(filepath.Join(dir, extrasFile), []byte(`[{"name":"Kick","url":"rtmps://kick.example/app/K"}]`), 0o600)

	if code, body := put("/v1/output", `{"url":"rtmps://ingest.example/app/live_OLD","stream":"`+older+`"}`); code != 409 || !strings.Contains(body, "an older go-live") {
		t.Fatalf("older output: %d %s", code, body)
	}
	if code, _ := put("/v1/extra-outputs", `{"outputs":[],"stream":"`+older+`"}`); code != 409 {
		t.Fatalf("older extras: %d", code)
	}
	if u, _ := currentOutput(dir, ""); u != "rtmps://ingest.example/app/live_NEW" || readStreamID(dir) != newer || len(loadExtras(dir)) != 1 {
		t.Fatal("a refused go-live must change nothing")
	}
	if _, ok := takeEndRequest(dir); ok {
		t.Fatal("a refused go-live must end nothing")
	}
	// The same name again, or a newer one, goes through.
	if code, _ := put("/v1/extra-outputs", `{"outputs":[],"stream":"`+newer+`"}`); code != 200 {
		t.Fatalf("same name: %d", code)
	}
	if code, _ := put("/v1/output", `{"url":"rtmps://ingest.example/app/live_NEW","stream":"lz3k9q2c-NEXTnext"}`); code != 200 {
		t.Fatalf("newer: %d", code)
	}
	// Names without their time (older apps) can't be ordered: as before.
	if code, _ := put("/v1/output", `{"url":"rtmps://ingest.example/app/live_NEW","stream":"AbCdEfGhIjKlMnOpQrStUv"}`); code != 200 {
		t.Fatalf("unordered name: %d", code)
	}
	if code, _ := put("/v1/output", `{"url":"rtmps://ingest.example/app/live_NEW","stream":"`+older+`"}`); code != 200 {
		t.Fatalf("after an unordered name: %d", code)
	}
}

// The output from the environment counts as the output: setting the same one isn't a change.
func TestSameOutputAsTheEnvironmentIsNoChange(t *testing.T) {
	dir := t.TempDir()
	p, _ := loadPairing(dir, false)
	const env = "rtmps://ingest.example/app/live_ENV"
	c := &control{dir: dir, events: filepath.Join(dir, "events.jsonl"), env: env}
	_ = os.WriteFile(filepath.Join(dir, stateFile), []byte(`{"state":"slate"}`), 0o644)
	req := httptest.NewRequest("PUT", "/v1/output", strings.NewReader(`{"url":"`+env+`"}`))
	req.Header.Set("Authorization", "Bearer "+p.Token)
	w := httptest.NewRecorder()
	c.handler().ServeHTTP(w, req)
	if w.Code != 200 {
		t.Fatalf("put: %d", w.Code)
	}
	if _, ok := takeEndRequest(dir); ok {
		t.Fatal("the same output and no new name: nothing to end")
	}
}

// Extra outputs that can't be stored change nothing else: not the stream's name, and no end.
func TestExtrasThatCantBeStoredChangeNothing(t *testing.T) {
	dir := t.TempDir()
	p, _ := loadPairing(dir, false)
	c := &control{dir: dir, events: filepath.Join(dir, "events.jsonl")}
	h := c.handler()
	_ = os.WriteFile(filepath.Join(dir, stateFile), []byte(`{"state":"slate"}`), 0o644)
	setStreamID(dir, "streamAAAAAAAA")
	// A directory where the file goes: neither writing nor removing it works.
	_ = os.MkdirAll(filepath.Join(dir, extrasFile, "x"), 0o755)
	for _, body := range []string{
		`{"outputs":[{"name":"Kick","url":"rtmps://kick.example/app/K"}],"stream":"streamBBBBBBBB"}`,
		`{"outputs":[],"stream":"streamBBBBBBBB"}`,
	} {
		req := httptest.NewRequest("PUT", "/v1/extra-outputs", strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+p.Token)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		if w.Code != 500 {
			t.Fatalf("%s: %d", body, w.Code)
		}
		if readStreamID(dir) != "streamAAAAAAAA" {
			t.Fatal("the name must not change when the extras weren't stored")
		}
		if _, ok := takeEndRequest(dir); ok {
			t.Fatal("nothing must end when the extras weren't stored")
		}
	}
}

// A mod's end sticks: until the streamer sets up a new stream, nothing goes on air (a phone back from a tunnel would
// otherwise start the stream again). The marker names the stream; a new name (or none, from older apps) clears it.
func TestModEndKeepsTheServerOffAir(t *testing.T) {
	dir := t.TempDir()
	now := time.Now()
	setStreamID(dir, "streamAAAAAAAA")
	_ = markModEnded(dir, "streamAAAAAAAA", now)
	if !modEnded(dir, now) {
		t.Fatal("expected the mark")
	}
	setStreamID(dir, "streamAAAAAAAA") // the same stream again (a retry): still ended
	if !modEnded(dir, now) {
		t.Fatal("the stream the mod ended must stay off air")
	}
	setStreamID(dir, "streamBBBBBBBB")
	if modEnded(dir, now) {
		t.Fatal("a new stream clears it")
	}
	_ = markModEnded(dir, "streamBBBBBBBB", now)
	setStreamID(dir, "")
	if modEnded(dir, now) {
		t.Fatal("a go-live that names no stream (older apps) counts as new")
	}
	_ = markModEnded(dir, "x", now.Add(-modEndedFor-time.Minute))
	if modEnded(dir, now) {
		t.Fatal("an old mark must not keep the server off air for good")
	}
	if _, err := os.Stat(filepath.Join(dir, modEndedFile)); err == nil {
		t.Fatal("an expired mark is removed")
	}

	// The keeper: waiting, it won't go live while marked, and says why once per session.
	r, evs := &rec{}, &[]string{}
	k, _ := newKeeper(r, testSlate(), 3000, 1500*time.Millisecond, 10*time.Minute, func(e string) { *evs = append(*evs, e) })
	k.st = stateWaiting
	marked := true
	k.modEnded = func() bool { return marked }
	t0 := time.Unix(5000, 0)
	for i := int64(0); i < 3; i++ {
		_ = k.onLive(liveEvent{session: 1, a: &au{kind: kindVideo, pts: 1000 + i*3000, dts: 1000 + i*3000, key: true}}, t0)
	}
	if k.st != stateWaiting || k.finished || len(r.v) != 0 {
		t.Fatalf("a mod ended this stream: nothing may go on air (st=%v)", k.st)
	}
	if n := strings.Count(strings.Join(*evs, "\n"), "session 1 stays off air until the streamer starts a new stream"); n != 1 {
		t.Fatalf("expected one explanation, got %d", n)
	}
	marked = false // a new stream was set up
	_ = k.onLive(liveEvent{session: 2, a: &au{kind: kindVideo, pts: 1000, dts: 1000, key: true}}, t0)
	if k.st != stateLive {
		t.Fatal("a new stream goes live")
	}

	// A keeper still holding the slate when it sees the mark ends rather than put the phone back on air.
	f := liveKeeper(t, true)
	f.k.modEnded = func() bool { return true }
	f.end(1, errors.New("lost"), f.t0.Add(time.Second))
	f.frame(2, true, f.t0.Add(2*time.Second))
	if !f.k.finished || f.k.st == stateLive {
		t.Fatal("the slate must not give way to the ended stream")
	}
	f.has(t, "stream ended by a mod (from the mod remote; session 2 not put back on air)")
}
