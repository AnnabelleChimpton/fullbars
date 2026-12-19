// SPDX-License-Identifier: Apache-2.0
package main

import (
	"crypto/tls"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// The mod remote end to end: the phone fetches the link, a mod opens it and picks a scene, the phone collects it on
// its next poll (once), and the page shows what the phone reported. A wrong or old link gets nothing.
func TestModRemote(t *testing.T) {
	dir := t.TempDir()
	p, err := loadPairing(dir, false)
	if err != nil {
		t.Fatal(err)
	}
	cert, _, err := loadOrCreateCert(dir)
	if err != nil {
		t.Fatal(err)
	}
	c := &control{dir: dir, events: ""}
	srv := httptest.NewUnstartedServer(c.handler())
	srv.TLS = &tls.Config{Certificates: []tls.Certificate{cert}}
	srv.StartTLS()
	defer srv.Close()
	client := srv.Client()
	client.Transport.(*http.Transport).TLSClientConfig.InsecureSkipVerify = true // a mod clicking past the warning

	call := func(method, path, tok, body string) (int, string) {
		req, _ := http.NewRequest(method, srv.URL+path, strings.NewReader(body))
		if tok != "" {
			req.Header.Set("Authorization", "Bearer "+tok)
		}
		resp, err := client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, string(b)
	}
	field := func(js, key string) any {
		var m map[string]any
		_ = json.Unmarshal([]byte(js), &m)
		return m[key]
	}

	// Only the paired phone gets the link.
	if code, _ := call("GET", "/v1/remote", "", ""); code != 401 {
		t.Fatalf("unpaired: %d", code)
	}
	code, body := call("GET", "/v1/remote", p.Token, "")
	path, _ := field(body, "path").(string)
	if code != 200 || !strings.HasPrefix(path, "/remote/") || len(path) != len("/remote/")+32 {
		t.Fatalf("remote link: %d %q", code, body)
	}
	if _, again := call("GET", "/v1/remote", p.Token, ""); field(again, "path") != path {
		t.Fatal("the link must stay the same until reset")
	}

	// The page, with headers that keep the secret from leaking.
	req, _ := http.NewRequest("GET", srv.URL+path, nil)
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	page, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != 200 || !strings.Contains(string(page), "Mod remote") || resp.Header.Get("Referrer-Policy") != "no-referrer" {
		t.Fatalf("page: %d %v", resp.StatusCode, resp.Header)
	}

	// Before the phone polls: offline.
	if _, st := call("GET", path+"/status", "", ""); field(st, "online") != false {
		t.Fatalf("status before any poll: %s", st)
	}
	// Scene buttons require a live, scoped poll.
	if code, _ := call("POST", path+"/scene", "", `{"scene":"BRB"}`); code != 409 {
		t.Fatalf("scene: %d", code)
	}
	if code, _ := call("POST", path+"/scene", "", `{"scene":"EVIL"}`); code != 400 {
		t.Fatalf("unknown scene: %d", code)
	}
	// A skip needs the phone online and live, so none is saved up for later.
	if code, _ := call("POST", path+"/skip", "", ""); code != 409 {
		t.Fatalf("skip while offline: %d", code)
	}
	// The page names the revision it saw, and the phone confirms the receipt on its next poll.
	setStreamID(dir, "streamAAAAAAAA")
	const live = `{"stream":"streamAAAAAAAA","revision":"r1","live":true,"scene":"LIVE","mic":true}`
	call("POST", "/v1/remote/poll", p.Token, live)
	if code, _ := call("POST", path+"/scene", "", `{"scene":"BRB","revision":"old"}`); code != 409 {
		t.Fatalf("stale page: %d", code)
	}
	code, pick := call("POST", path+"/scene", "", `{"scene":"BRB","revision":"r1"}`)
	receipt, _ := field(pick, "receipt").(string)
	if code != 200 || receipt == "" {
		t.Fatalf("pick: %s", pick)
	}
	_, polled := call("POST", "/v1/remote/poll", p.Token, live)
	var reply struct{ Commands []remoteCmd }
	if json.Unmarshal([]byte(polled), &reply) != nil || len(reply.Commands) != 1 || reply.Commands[0].Receipt != receipt || reply.Commands[0].Scene != "BRB" {
		t.Fatalf("poll: %q", polled)
	}
	_, polled = call("POST", "/v1/remote/poll", p.Token, `{"stream":"streamAAAAAAAA","revision":"r2","sceneAck":"`+receipt+`","sceneApplied":true,"live":true,"scene":"BRB","mic":true}`)
	if cmds, _ := field(polled, "commands").([]any); len(cmds) != 0 {
		t.Fatalf("a command must be delivered once: %s", polled)
	}
	if _, st := call("GET", path+"/status", "", ""); field(st, "online") != true || field(st, "scene") != "BRB" || field(st, "sceneResult") != "applied" {
		t.Fatalf("status after poll: %s", st)
	}

	// Now live: a mod skips the TTS message, and the phone gets an action with no scene, once.
	if code, _ := call("POST", path+"/skip", "", `{}`); code != 200 {
		t.Fatalf("skip: %d", code)
	}
	if code, _ := call("POST", path+"/skip", "", strings.Repeat("x", 2048)); code != 400 {
		t.Fatalf("oversized skip: %d", code)
	}
	if _, polled = call("POST", "/v1/remote/poll", p.Token, `{"stream":"streamAAAAAAAA","revision":"r2","live":true,"scene":"BRB","mic":true}`); polled != `{"commands":[{"id":2,"action":"skip"}]}`+"\n" {
		t.Fatalf("skip poll: %q", polled)
	}
	if _, polled = call("POST", "/v1/remote/poll", p.Token, `{"stream":"streamAAAAAAAA","revision":"r2","live":true,"scene":"BRB","mic":true}`); polled != `{"commands":[]}`+"\n" {
		t.Fatalf("a skip must be delivered once: %q", polled)
	}
	if !strings.Contains(string(page), ">Skip TTS</button>") {
		t.Fatal("the page must offer Skip TTS")
	}

	// Wrong and old links get nothing; a reset retires the old one.
	if code, body := call("GET", "/remote/00000000000000000000000000000000", "", ""); code != 404 || !strings.Contains(body, "doesn't work any more") {
		t.Fatalf("wrong secret: %d", code)
	}
	if code, _ := call("POST", "/remote/00000000000000000000000000000000/skip", "", ""); code != 404 {
		t.Fatalf("skip with a wrong secret: %d", code)
	}
	_, reset := call("POST", "/v1/remote/reset", p.Token, "")
	if field(reset, "path") == path {
		t.Fatal("reset must change the link")
	}
	if code, _ := call("POST", path+"/scene", "", `{"scene":"LIVE"}`); code != 404 {
		t.Fatalf("old link after reset: %d", code)
	}
	if code, _ := call("POST", path+"/skip", "", ""); code != 404 {
		t.Fatalf("skip on an old link after reset: %d", code)
	}
}

// A skip is only queued while the phone is online and live, is dropped like a pick if the phone doesn't collect it in
// time, and shares the id sequence with scene picks.
func TestModRemoteSkip(t *testing.T) {
	rm := &remote{dir: t.TempDir()}
	t0 := time.Unix(1000, 0)
	if rm.skip(t0) {
		t.Fatal("no poll yet: a skip must be refused")
	}
	rm.poll(remoteStatus{Live: false, Scene: "LIVE"}, t0)
	if rm.skip(t0) {
		t.Fatal("online but not live: a skip must be refused")
	}
	rm.poll(remoteStatus{Live: true, Scene: "LIVE"}, t0)
	if rm.skip(t0.Add(remoteOnline + time.Second)) {
		t.Fatal("the phone stopped polling: a skip must be refused")
	}

	// A skip is never replayed while awaiting a scene acknowledgement.
	st := liveRemote(t, rm, t0)
	rm.add("BRB", st.Revision, t0)
	if !rm.skip(t0) {
		t.Fatal("live: a skip must be queued")
	}
	got := rm.poll(st, t0)
	if len(got) != 2 || got[0].Scene != "BRB" || got[0].ID != 1 || got[1].ID != 2 {
		t.Fatalf("commands: %+v", got)
	}
	if got[1].Action != remoteSkip || got[1].Scene != "" {
		t.Fatalf("skip: %+v", got)
	}
	if retry := rm.poll(st, t0); len(retry) != 1 || retry[0].Scene != "BRB" {
		t.Fatalf("retry: %+v", retry)
	}
	st.SceneAck, st.SceneApplied = got[0].Receipt, true
	if got := rm.poll(st, t0); len(got) != 0 {
		t.Fatalf("drained: %+v", got)
	}

	// Stale: the phone went quiet after the mod pressed Skip and came back too late.
	t1 := t0.Add(time.Second)
	if !rm.skip(t1) {
		t.Fatal("still live: a skip must be queued")
	}
	if got := rm.poll(st, t1.Add(remoteCmdTTL+time.Second)); len(got) != 0 {
		t.Fatalf("a stale skip must be dropped: %+v", got)
	}

	// The queue cap holds for skips too.
	for i := 0; i < 8; i++ {
		rm.skip(t1.Add(remoteCmdTTL + time.Second))
	}
	if got := rm.poll(st, t1.Add(remoteCmdTTL+time.Second)); len(got) != remoteMaxCmds {
		t.Fatalf("expected at most %d, got %d", remoteMaxCmds, len(got))
	}
}

// Picks the phone doesn't collect in time are dropped (a mod pressing buttons while the phone is offline).
func TestModRemoteDropsStalePicks(t *testing.T) {
	rm := &remote{dir: t.TempDir()}
	t0 := time.Unix(1000, 0)
	st := liveRemote(t, rm, t0)
	rm.add("BRB", st.Revision, t0)
	if got := rm.poll(st, t0.Add(remoteCmdTTL+time.Second)); len(got) != 0 {
		t.Fatalf("expired: %+v", got)
	}
	if rm.snapshot(t0.Add(time.Minute))["sceneResult"] != "expired" {
		t.Fatal("missing expiry")
	}
	now := t0.Add(time.Minute)
	rm.poll(st, now)
	for i := 0; i < 8; i++ {
		rm.add("BRB", st.Revision, now)
	}
	rm.add("ENDING", st.Revision, now)
	if got := rm.poll(st, now); len(got) != 1 || got[0].Scene != "ENDING" {
		t.Fatalf("latest pick: %+v", got)
	}
}

// During a dropout the phone can't poll, but viewers are watching the BRB slate: the page gets the keeper's own
// state ("air") and says so instead of "isn't live". The control API wires it to state.json.
func TestModRemoteShowsTheSlateDuringADropout(t *testing.T) {
	dir := t.TempDir()
	c := &control{dir: dir, events: filepath.Join(dir, "events.jsonl")}
	c.handler() // wires the remote to the keeper's state
	t0 := time.Unix(1000, 0)
	st := liveRemote(t, c.remote, t0)
	write := func(source string, at time.Time) {
		b, err := json.Marshal(airState{State: source, Media: mediaProgress{Stream: st.Stream, Generation: "keeper", Source: source, VideoMs: at.UnixMilli()}})
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, stateFile), b, 0644); err != nil {
			t.Fatal(err)
		}
	}
	write("live", t0)
	if s := c.remote.snapshot(t0.Add(time.Second)); s["online"] != true || s["air"] != "live" {
		t.Fatalf("live: %v", s)
	}
	write("slate", t0.Add(time.Minute))
	s := c.remote.snapshot(t0.Add(time.Minute))
	if s["online"] != false || s["live"] != false || s["air"] != "slate" {
		t.Fatalf("dropout: %v", s)
	}
	if s := c.remote.snapshot(t0.Add(time.Minute + 4*time.Second)); s["air"] != "unknown" || s["canEnd"] != true {
		t.Fatalf("stale output: %v", s)
	}
	setStreamID(dir, "streamBBBBBBBB")
	if s := c.remote.snapshot(t0.Add(time.Minute)); s["air"] != "unknown" {
		t.Fatalf("old stream: %v", s)
	}
	if !strings.Contains(remotePage, "Server · ") || !strings.Contains(remotePage, "Phone · ") {
		t.Fatal("the page must distinguish the keeper from the phone")
	}
	if s := (&remote{dir: dir}).snapshot(t0); s["air"] != "unknown" {
		t.Fatalf("no keeper wired: %v", s)
	}
}

// The streamer's own scenes: the phone reports them with their names, the page gets them back checked (known slots,
// once each, named, names cut to 20 runes), and a mod's pick of one reaches the phone like any other.
func TestModRemoteOwnScenes(t *testing.T) {
	rm := &remote{dir: t.TempDir()}
	t0 := time.Unix(1000, 0)
	long := strings.Repeat("é", 30)
	rm.poll(remoteStatus{Live: true, Scene: "CUSTOM_2", Mic: true, Scenes: []remoteScene{
		{ID: "CUSTOM_2", Name: " Lunch "},
		{ID: "CUSTOM_2", Name: "Again"}, // a slot once only
		{ID: "EVIL", Name: "Nope"},      // not a slot
		{ID: "CUSTOM_3", Name: "  "},    // no name
		{ID: "CUSTOM_4", Name: long},
	}}, t0)
	s := rm.snapshot(t0.Add(time.Second))
	got, _ := s["scenes"].([]remoteScene)
	want := []remoteScene{{ID: "CUSTOM_2", Name: "Lunch"}, {ID: "CUSTOM_4", Name: strings.Repeat("é", remoteNameMax)}}
	if len(got) != len(want) || got[0] != want[0] || got[1] != want[1] {
		t.Fatalf("scenes: %+v", got)
	}
	if s["scene"] != "CUSTOM_2" {
		t.Fatalf("scene: %v", s["scene"])
	}
	// An older phone sends none: an empty list, never null, so the page draws no extra buttons.
	rm.poll(remoteStatus{Live: true, Scene: "LIVE"}, t0)
	if b, _ := json.Marshal(rm.snapshot(t0)); !strings.Contains(string(b), `"scenes":[]`) {
		t.Fatalf("no scenes: %s", b)
	}
	for _, id := range []string{"CUSTOM_1", "CUSTOM_2", "CUSTOM_3", "CUSTOM_4"} {
		if !remoteScenes[id] {
			t.Fatalf("%s must be a scene mods can pick", id)
		}
	}
	st := liveRemote(t, rm, t0)
	rm.add("CUSTOM_1", st.Revision, t0)
	if cmds := rm.poll(st, t0); len(cmds) != 1 || cmds[0].Scene != "CUSTOM_1" {
		t.Fatalf("pick: %+v", cmds)
	}
	if !strings.Contains(remotePage, `id="own"`) || !strings.Contains(remotePage, "textContent=x.name") {
		t.Fatal("the page must draw the streamer's own scenes, as text")
	}
}

func TestModRemoteRaid(t *testing.T) {
	for in, want := range map[string]string{
		"SomeStreamer": "somestreamer", " @some_streamer ": "some_streamer", "https://www.twitch.tv/Friend": "friend",
		"twitch.tv/friend": "friend", "two words": "", "": "", "bad-name": "", "abcdefghijklmnopqrstuvwxyz": "",
	} {
		if got := raidChannel(in); got != want {
			t.Errorf("raidChannel(%q) = %q, want %q", in, got, want)
		}
	}

	rm := &remote{dir: t.TempDir()}
	t0 := time.Unix(1000, 0)
	if rm.live(remoteCmd{Action: remoteRaid, Channel: "friend"}, t0) {
		t.Fatal("not live: a raid must be refused")
	}
	rm.poll(remoteStatus{Live: true, Scene: "ENDING", Raid: "  Raiding Friend in 1:12  "}, t0)
	if !rm.live(remoteCmd{Action: remoteRaid, Channel: "friend"}, t0) || !rm.live(remoteCmd{Action: remoteUnraid}, t0) {
		t.Fatal("live: raid and unraid must be queued")
	}
	if s := rm.snapshot(t0); s["raid"] != "Raiding Friend in 1:12" {
		t.Fatalf("the page shows the phone's raid line, trimmed: %v", s["raid"])
	}
	got := rm.poll(remoteStatus{Live: true, Scene: "ENDING"}, t0)
	b, _ := json.Marshal(got)
	if string(b) != `[{"id":1,"action":"raid","channel":"friend"},{"id":2,"action":"unraid"}]` {
		t.Fatalf("commands: %s", b)
	}
	if s := rm.snapshot(t0.Add(remoteOnline + time.Second)); s["raid"] != "" {
		t.Fatalf("an offline phone's raid line isn't shown: %v", s["raid"])
	}
}

// End stream on the mod remote: the server ends the stream itself (the phone may be dead), only while something is
// on air, and only as the streamer allows. A phone that has never said whether mods may end (an older app) allows it
// only while it's offline.
func TestModRemoteEndStream(t *testing.T) {
	dir := t.TempDir()
	if _, err := loadPairing(dir, false); err != nil {
		t.Fatal(err)
	}
	c := &control{dir: dir, events: filepath.Join(dir, "events.jsonl")}
	h := c.handler()
	secret, err := c.remote.secret(true)
	if err != nil {
		t.Fatal(err)
	}
	post := func(path string) (int, string) {
		req := httptest.NewRequest("POST", path, strings.NewReader(""))
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		var m map[string]any
		_ = json.Unmarshal(w.Body.Bytes(), &m)
		e, _ := m["error"].(string)
		return w.Code, e
	}
	state := func(s string) { _ = os.WriteFile(filepath.Join(dir, stateFile), []byte(`{"state":"`+s+`"}`), 0o644) }
	ended := func() bool { _, ok := takeEndRequest(dir); return ok }
	path := "/remote/" + secret + "/end"

	if code, _ := post("/remote/00000000000000000000000000000000/end"); code != 404 {
		t.Fatalf("wrong secret: %d", code)
	}
	state("waiting")
	if code, why := post(path); code != 409 || why != "Nothing is on air to end." || ended() {
		t.Fatalf("nothing on air: %d %q", code, why)
	}
	if s := c.remote.snapshot(time.Now()); s["canEnd"] != false {
		t.Fatalf("nothing on air: the page must not offer it: %v", s)
	}

	// The phone died mid-stream (it never polled this control process): the slate is held, and a mod ends it.
	state("slate")
	if s := c.remote.snapshot(time.Now()); s["canEnd"] != true {
		t.Fatalf("the page must offer End stream: %v", s)
	}
	if code, why := post(path); code != 200 || !ended() {
		t.Fatalf("dead phone, slate on air: %d %q", code, why)
	}
	if appCallsEnd(dir) {
		t.Fatal("a mod's end says nothing about whether the app calls /v1/end")
	}

	// An older app that's online: it ends its own stream.
	c.remote.poll(remoteStatus{Live: true, Scene: "LIVE"}, time.Now())
	if code, why := post(path); code != 409 || !strings.Contains(why, "phone is connected") || ended() {
		t.Fatalf("older app online: %d %q", code, why)
	}
	if s := c.remote.snapshot(time.Now()); s["canEnd"] != false {
		t.Fatalf("older app online: %v", s)
	}
	// ...and once it stops polling it's the dead-phone case.
	if code, _ := c.remote.end(time.Now().Add(remoteOnline + time.Second)); code != 200 || !ended() {
		t.Fatal("older app gone quiet: a mod may end it")
	}

	// The streamer doesn't let mods end: refused, online or not.
	no := false
	c.remote.poll(remoteStatus{Live: true, Scene: "LIVE", ModsCanEnd: &no}, time.Now())
	if code, why := post(path); code != 409 || why != "The streamer hasn't allowed mods to end the stream." || ended() {
		t.Fatalf("not allowed: %d %q", code, why)
	}
	if code, _ := c.remote.end(time.Now().Add(time.Hour)); code != 409 || ended() {
		t.Fatal("not allowed, phone offline: still refused")
	}

	// Allowed, phone online and live: the server ends it, and the phone is told too, so it doesn't reconnect and
	// start the stream again. A later poll that doesn't mention the setting keeps it.
	yes := true
	c.remote.poll(remoteStatus{Live: true, Scene: "LIVE", ModsCanEnd: &yes}, time.Now())
	c.remote.poll(remoteStatus{Live: true, Scene: "LIVE"}, time.Now())
	state("live")
	if code, why := post(path); code != 200 || !ended() {
		t.Fatalf("allowed: %d %q", code, why)
	}
	cmds := c.remote.poll(remoteStatus{Live: true, Scene: "LIVE"}, time.Now())
	if b, _ := json.Marshal(cmds); len(cmds) != 1 || !strings.Contains(string(b), `"action":"end"`) || cmds[0].Scene != "" {
		t.Fatalf("the phone must get the end: %s", b)
	}

	// The page: the button, an inline confirm, no browser dialogs, and the plain reason when refused.
	for _, want := range []string{">End stream</button>", ">Yes, end it</button>", "s.canEnd", "base+'/end'", "j.error"} {
		if !strings.Contains(remotePage, want) {
			t.Errorf("the page lacks %q", want)
		}
	}
	for _, bad := range []string{"alert(", "confirm(", "prompt("} {
		if strings.Contains(remotePage, bad) {
			t.Errorf("the page uses %s", bad)
		}
	}
}

// The phone gets a mod's end on its next poll, however long that takes and however many scenes mods press meanwhile,
// but only for the stream the mod ended: a phone back in preview, or a stream set up since, never gets it.
func TestModRemoteEndReachesOnlyTheEndedStream(t *testing.T) {
	dir := t.TempDir()
	air := "slate"
	rm := &remote{dir: dir, keeper: func() airState { return airState{State: air} }}
	t0 := time.Unix(1000, 0)
	setStreamID(dir, "streamAAAAAAAA")
	yes := true
	rm.poll(remoteStatus{Live: true, Scene: "LIVE", ModsCanEnd: &yes}, t0)

	// The phone is in a tunnel when the mod ends it.
	later := t0.Add(time.Minute)
	if code, why := rm.end(later); code != 200 {
		t.Fatalf("end: %d %q", code, why)
	}
	if !modEnded(dir, later) {
		t.Fatal("the server must stay off air until a new stream")
	}
	if b, _ := os.ReadFile(filepath.Join(dir, modEndedFile)); !strings.HasPrefix(string(b), "streamAAAAAAAA\n") {
		t.Fatalf("the mark must name the stream: %q", b)
	}
	rm.mu.Lock()
	for i := 0; i < 8; i++ {
		rm.queue(remoteCmd{Action: remoteSkip}, later)
	}
	rm.mu.Unlock()
	// Back ten minutes later, still live: it gets the end, once, with the picks.
	back := later.Add(10 * time.Minute)
	got := rm.poll(remoteStatus{Live: true, Scene: "LIVE"}, back)
	n := 0
	for _, c := range got {
		if c.Action == remoteEnd {
			n++
		}
	}
	if n != 1 {
		t.Fatalf("the end must reach the phone once: %+v", got)
	}
	if got := rm.poll(remoteStatus{Live: true}, back); len(got) != 0 {
		t.Fatalf("delivered once: %+v", got)
	}

	// The phone has ended and is in preview for its next stream: the end is dropped.
	_, _ = rm.end(back)
	if got := rm.poll(remoteStatus{Live: false}, back); len(got) != 0 {
		t.Fatalf("not live: %+v", got)
	}
	if got := rm.poll(remoteStatus{Live: true}, back); len(got) != 0 {
		t.Fatalf("dropped, not kept for later: %+v", got)
	}
	// A new stream was set up before the phone polled: the end was for the one before.
	_, _ = rm.end(back)
	setStreamID(dir, "streamBBBBBBBB")
	if modEnded(dir, back) {
		t.Fatal("a new stream clears the mark")
	}
	if got := rm.poll(remoteStatus{Live: true}, back); len(got) != 0 {
		t.Fatalf("the new stream must not get the old one's end: %+v", got)
	}

	// The main output failing counts as running: mods can still end it.
	air = "error"
	if code, _ := rm.end(back); code != 200 {
		t.Fatal("an output error is a running stream")
	}
	if s := rm.snapshot(back); s["canEnd"] != true {
		t.Fatalf("the page must offer End stream during an output error: %v", s)
	}
}

// The streamer's "mods can end" setting survives a restart of the control API: an offline phone that said no isn't
// taken for an older app that never said.
func TestModsCanEndIsKept(t *testing.T) {
	dir := t.TempDir()
	keeper := func() airState { return airState{State: "slate"} }
	rm := &remote{dir: dir, keeper: keeper}
	t0 := time.Unix(1000, 0)
	no := false
	rm.poll(remoteStatus{Live: true, ModsCanEnd: &no}, t0)

	restarted := &remote{dir: dir, keeper: keeper}
	if code, why := restarted.end(t0.Add(time.Hour)); code != 409 || !strings.Contains(why, "hasn't allowed") {
		t.Fatalf("after a restart: %d %q", code, why)
	}
	yes := true
	restarted.poll(remoteStatus{Live: true, ModsCanEnd: &yes}, t0)
	if code, _ := (&remote{dir: dir, keeper: keeper}).end(t0.Add(time.Hour)); code != 200 {
		t.Fatal("the newest setting is the one kept")
	}
}
