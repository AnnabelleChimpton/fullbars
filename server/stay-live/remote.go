// SPDX-License-Identifier: Apache-2.0
package main

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"
)

// The mod remote: a web page the streamer's mods open to switch scenes, served by the control API (TLS with the
// server's own key, so browsers warn once). Mods get a secret link, never the pairing token. The server only holds
// their picks: the phone collects them while it's live (POST /v1/remote/poll, every ~2 s) and applies them like the
// mods' chat commands, and reports what viewers see so the page can show it.
//
//	GET  /v1/remote          (paired) the remote's path, creating its secret if needed
//	POST /v1/remote/reset    (paired) a new secret: old links stop working
//	POST /v1/remote/poll     (paired) {"live","scene","mic","scenes"} in, {"commands":[{"id","scene"} or {"id","action"}]} out
//	GET  /remote/{secret}         the page
//	GET  /remote/{secret}/status  {"online","live","scene","mic","air","scenes"}
//	POST /remote/{secret}/scene   {"scene":"BRB"}
//	POST /remote/{secret}/skip    (no body) skip the viewer TTS message being read; 409 unless the phone is online and live
//	POST /remote/{secret}/raid    {"channel":"somestreamer"} raid that channel; 409 unless the phone is online and live
//	POST /remote/{secret}/unraid  (no body) cancel the raid counting down; 409 unless the phone is online and live
//
// A scene command reaches the phone as {"id":1,"scene":"BRB"}, exactly as before skips existed; a skip as
// {"id":2,"action":"skip"}, with no scene, which phones that predate it ignore (they drop commands without one).
// "scenes" are the streamer's own scenes the phone reports ([{"id":"CUSTOM_1","name":"Lunch"}]), so the page can
// offer a button for each; an older phone sends none and the page shows the built-in five. A raid reaches the phone as
// {"id":3,"action":"raid","channel":"somestreamer"} and a cancel as {"id":4,"action":"unraid"}; the phone reports how
// its raid is going as "raid" (empty without one), which the page shows.
type remote struct {
	dir     string
	mu      sync.Mutex
	pending []remoteCmd
	nextID  int
	status  remoteStatus
	seen    time.Time // last poll from the phone
	keeper  func() string
}

type remoteCmd struct {
	ID      int       `json:"id"`
	Scene   string    `json:"scene,omitempty"`   // a scene pick; always set on those
	Action  string    `json:"action,omitempty"`  // remoteSkip, remoteRaid or remoteUnraid; Scene is then empty
	Channel string    `json:"channel,omitempty"` // with remoteRaid: the login to raid
	at      time.Time // dropped if the phone hasn't collected it within remoteCmdTTL
}

// remoteSkip is a mod skipping the viewer TTS message the phone is reading; remoteRaid and remoteUnraid start and
// cancel a raid, as the mods' !raid and !unraid do.
const (
	remoteSkip   = "skip"
	remoteRaid   = "raid"
	remoteUnraid = "unraid"
)

// remoteLogin is a Twitch login: 1-25 letters, digits or underscores.
var remoteLogin = regexp.MustCompile(`^[a-z0-9_]{1,25}$`)

// raidChannel is what a mod typed as a Twitch login (lowercase, without an @ or a twitch.tv/ link), or "" when it
// can't be one.
func raidChannel(in string) string {
	c := strings.ToLower(strings.TrimSpace(in))
	c = strings.TrimPrefix(strings.TrimPrefix(strings.TrimPrefix(c, "https://"), "www."), "twitch.tv/")
	c = strings.TrimPrefix(c, "@")
	if !remoteLogin.MatchString(c) {
		return ""
	}
	return c
}

type remoteStatus struct {
	Live   bool          `json:"live"`
	Scene  string        `json:"scene"`
	Mic    bool          `json:"mic"`
	Scenes []remoteScene `json:"scenes,omitempty"`
	Raid   string        `json:"raid,omitempty"` // how the streamer's raid is going, in words; empty without one
}

// remoteScene is one of the streamer's own scenes: its fixed slot and the name they gave it.
type remoteScene struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

const (
	remoteFile    = "remote.token"
	remoteCmdTTL  = 30 * time.Second
	remoteOnline  = 10 * time.Second // the phone counts as connected if it polled within this
	remoteMaxCmds = 5
	remoteNameMax = 20 // runes; the phone keeps names to 20 characters too
	remoteRaidMax = 120
)

// The streamer's own scenes are fixed slots; the phone only acts on one it has.
var remoteCustom = map[string]bool{"CUSTOM_1": true, "CUSTOM_2": true, "CUSTOM_3": true, "CUSTOM_4": true}

var remoteScenes = map[string]bool{
	"LIVE": true, "BRB": true, "PRIVACY": true, "STARTING_SOON": true, "ENDING": true,
	"CUSTOM_1": true, "CUSTOM_2": true, "CUSTOM_3": true, "CUSTOM_4": true,
}

// ownScenes keeps what the phone reported that can be one of the streamer's scenes: known slots, once each, in
// order, with a name (trimmed, at most remoteNameMax runes). The page only ever sets names as text.
func ownScenes(in []remoteScene) []remoteScene {
	out := []remoteScene{}
	seen := map[string]bool{}
	for _, sc := range in {
		if !remoteCustom[sc.ID] || seen[sc.ID] {
			continue
		}
		name := strings.TrimSpace(sc.Name)
		if r := []rune(name); len(r) > remoteNameMax {
			name = strings.TrimSpace(string(r[:remoteNameMax]))
		}
		if name == "" {
			continue
		}
		seen[sc.ID] = true
		out = append(out, remoteScene{ID: sc.ID, Name: name})
	}
	return out
}

func (rm *remote) secret(create bool) (string, error) {
	path := filepath.Join(rm.dir, remoteFile)
	if b, err := os.ReadFile(path); err == nil && len(strings.TrimSpace(string(b))) >= 32 {
		return strings.TrimSpace(string(b)), nil
	}
	if !create {
		return "", os.ErrNotExist
	}
	return rm.newSecret()
}

func (rm *remote) newSecret() (string, error) {
	b := make([]byte, 16) // 128 bits
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	s := hex.EncodeToString(b)
	tmp := filepath.Join(rm.dir, remoteFile+".tmp")
	if err := os.WriteFile(tmp, []byte(s+"\n"), 0o600); err != nil {
		return "", err
	}
	return s, os.Rename(tmp, filepath.Join(rm.dir, remoteFile))
}

// valid reports whether a mod's link carries the current secret (constant time; slow on a miss).
func (rm *remote) valid(got string) bool {
	want, err := rm.secret(false)
	if err != nil || subtle.ConstantTimeCompare([]byte(got), []byte(want)) != 1 {
		time.Sleep(time.Second)
		return false
	}
	return true
}

func (rm *remote) routes(mux *http.ServeMux, auth func(http.HandlerFunc) http.HandlerFunc) {
	mux.HandleFunc("GET /v1/remote", auth(func(w http.ResponseWriter, r *http.Request) {
		s, err := rm.secret(true)
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "can't create the remote"})
			return
		}
		writeJSON(w, http.StatusOK, map[string]string{"path": "/remote/" + s})
	}))
	mux.HandleFunc("POST /v1/remote/reset", auth(func(w http.ResponseWriter, r *http.Request) {
		s, err := rm.newSecret()
		if err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "can't create the remote"})
			return
		}
		rm.mu.Lock()
		rm.pending = nil
		rm.mu.Unlock()
		writeJSON(w, http.StatusOK, map[string]string{"path": "/remote/" + s})
	}))
	mux.HandleFunc("POST /v1/remote/poll", auth(func(w http.ResponseWriter, r *http.Request) {
		var st remoteStatus
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&st); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "bad status"})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"commands": rm.poll(st, time.Now())})
	}))
	mux.HandleFunc("GET /remote/{secret}", func(w http.ResponseWriter, r *http.Request) {
		if !rm.valid(r.PathValue("secret")) {
			// Still a 404, in words a mod can act on: the same answer for any address that isn't the current link.
			w.Header().Set("Content-Type", "text/plain; charset=utf-8")
			w.Header().Set("Cache-Control", "no-store")
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(remoteGone + "\n"))
			return
		}
		h := w.Header()
		h.Set("Content-Type", "text/html; charset=utf-8")
		h.Set("Cache-Control", "no-store")
		h.Set("Referrer-Policy", "no-referrer") // the secret is in the URL
		h.Set("X-Frame-Options", "DENY")
		h.Set("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'")
		_, _ = w.Write([]byte(remotePage))
	})
	mux.HandleFunc("GET /remote/{secret}/status", func(w http.ResponseWriter, r *http.Request) {
		if !rm.valid(r.PathValue("secret")) {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		writeJSON(w, http.StatusOK, rm.snapshot(time.Now()))
	})
	mux.HandleFunc("POST /remote/{secret}/scene", func(w http.ResponseWriter, r *http.Request) {
		if !rm.valid(r.PathValue("secret")) {
			http.NotFound(w, r)
			return
		}
		var body struct {
			Scene string `json:"scene"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&body); err != nil || !remoteScenes[body.Scene] {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "unknown scene"})
			return
		}
		rm.add(body.Scene, time.Now())
		writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	})
	mux.HandleFunc("POST /remote/{secret}/skip", func(w http.ResponseWriter, r *http.Request) {
		if !rm.valid(r.PathValue("secret")) {
			http.NotFound(w, r)
			return
		}
		if _, err := io.Copy(io.Discard, http.MaxBytesReader(w, r.Body, 1024)); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "bad request"})
			return
		}
		if !rm.skip(time.Now()) {
			writeJSON(w, http.StatusConflict, map[string]string{"error": "the streamer isn't live"})
			return
		}
		writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	})
	mux.HandleFunc("POST /remote/{secret}/raid", func(w http.ResponseWriter, r *http.Request) {
		if !rm.valid(r.PathValue("secret")) {
			http.NotFound(w, r)
			return
		}
		var body struct {
			Channel string `json:"channel"`
		}
		ch := ""
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&body); err == nil {
			ch = raidChannel(body.Channel)
		}
		if ch == "" {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "that isn't a Twitch channel name"})
			return
		}
		if !rm.live(remoteCmd{Action: remoteRaid, Channel: ch}, time.Now()) {
			writeJSON(w, http.StatusConflict, map[string]string{"error": "the streamer isn't live"})
			return
		}
		writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	})
	mux.HandleFunc("POST /remote/{secret}/unraid", func(w http.ResponseWriter, r *http.Request) {
		if !rm.valid(r.PathValue("secret")) {
			http.NotFound(w, r)
			return
		}
		if _, err := io.Copy(io.Discard, http.MaxBytesReader(w, r.Body, 1024)); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "bad request"})
			return
		}
		if !rm.live(remoteCmd{Action: remoteUnraid}, time.Now()) {
			writeJSON(w, http.StatusConflict, map[string]string{"error": "the streamer isn't live"})
			return
		}
		writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
	})
}

// add queues a mod's pick; the newest few are kept.
func (rm *remote) add(scene string, now time.Time) {
	rm.mu.Lock()
	defer rm.mu.Unlock()
	rm.queue(remoteCmd{Scene: scene}, now)
}

// skip queues a mod's skip of the TTS message being read, only while the phone is online and live (a skip saved for
// later would cut off some other viewer's message). It reports whether it was queued.
func (rm *remote) skip(now time.Time) bool { return rm.live(remoteCmd{Action: remoteSkip}, now) }

// live queues c only while the phone is online and live (a raid or skip saved for later would surprise everyone),
// and reports whether it did.
func (rm *remote) live(c remoteCmd, now time.Time) bool {
	rm.mu.Lock()
	defer rm.mu.Unlock()
	if !rm.liveLocked(now) {
		return false
	}
	rm.queue(c, now)
	return true
}

// queue adds a command with the next id, keeping the newest few; rm.mu is held.
func (rm *remote) queue(c remoteCmd, now time.Time) {
	rm.nextID++
	c.ID, c.at = rm.nextID, now
	rm.pending = append(rm.pending, c)
	if len(rm.pending) > remoteMaxCmds {
		rm.pending = rm.pending[len(rm.pending)-remoteMaxCmds:]
	}
}

// onlineLocked reports whether the phone polled recently; liveLocked, whether it's also live. rm.mu is held.
func (rm *remote) onlineLocked(now time.Time) bool {
	return !rm.seen.IsZero() && now.Sub(rm.seen) <= remoteOnline
}

func (rm *remote) liveLocked(now time.Time) bool { return rm.onlineLocked(now) && rm.status.Live }

// poll records what viewers see and hands the phone the picks waiting for it (dropping stale ones).
func (rm *remote) poll(st remoteStatus, now time.Time) []remoteCmd {
	st.Scenes = ownScenes(st.Scenes)
	st.Raid = strings.TrimSpace(st.Raid)
	if r := []rune(st.Raid); len(r) > remoteRaidMax {
		st.Raid = string(r[:remoteRaidMax])
	}
	rm.mu.Lock()
	defer rm.mu.Unlock()
	rm.status, rm.seen = st, now
	out := []remoteCmd{}
	for _, c := range rm.pending {
		if now.Sub(c.at) <= remoteCmdTTL {
			out = append(out, c)
		}
	}
	rm.pending = nil
	return out
}

// snapshot is what the page shows. "air" is the keeper's own view of what viewers see (live, slate, weak, waiting,
// error, unknown): during a dropout the phone can't poll, but viewers are watching the BRB slate, and the page
// should say so rather than "isn't live".
func (rm *remote) snapshot(now time.Time) map[string]any {
	air := "unknown"
	if rm.keeper != nil {
		air = rm.keeper() // a file read: outside the lock
	}
	rm.mu.Lock()
	defer rm.mu.Unlock()
	online := rm.onlineLocked(now)
	scenes := rm.status.Scenes
	if scenes == nil {
		scenes = []remoteScene{}
	}
	raid := ""
	if online {
		raid = rm.status.Raid
	}
	return map[string]any{"online": online, "live": online && rm.status.Live, "scene": rm.status.Scene, "mic": rm.status.Mic, "air": air, "scenes": scenes, "raid": raid}
}

// remoteGone is what a mod is told once the streamer has made a new link (or the address was never one): before, the
// page said "Can't reach the server", and mods told streamers mid-stream that their server was down.
const remoteGone = "This remote link doesn't work any more. Ask the streamer for a new one."

// remotePage is the mods' page: what viewers see, a button per scene (the streamer's own under the built-in five,
// named with textContent only), and a quieter Skip TTS button under them. No external resources.
const remotePage = `<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><meta name="robots" content="noindex">
<title>Fullbars mod remote</title>
<style>
:root{color-scheme:dark;--bg:#111317;--card:#1d2027;--ink:#f4f1ea;--dim:#a7abb4;--accent:#ffd666}
body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.4 system-ui,sans-serif}
main{max-width:480px;margin:0 auto;padding:16px}
h1{font-size:20px;margin:8px 0 4px}#st{color:var(--dim);margin:0 0 16px;min-height:1.4em}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:12px}
button{min-height:64px;border-radius:14px;border:2px solid #3a3f4a;background:var(--card);color:var(--ink);font:600 17px system-ui,sans-serif}
button.on{border-color:var(--accent);box-shadow:0 0 0 2px var(--accent) inset}
button:disabled{opacity:.45}#live{grid-column:1/-1;min-height:72px}
#own{margin-top:12px}#own:empty{display:none}
button.sec{display:block;width:100%;min-height:52px;margin-top:20px;background:transparent;border-style:dashed;color:var(--dim)}
#msg{color:var(--dim);margin-top:16px;min-height:1.4em}
h2{font-size:16px;margin:24px 0 8px}#raidst{color:var(--accent);margin:0 0 8px;min-height:1.4em}
.row{display:flex;gap:8px}input{flex:1;min-width:0;min-height:52px;border-radius:14px;border:2px solid #3a3f4a;background:var(--card);color:var(--ink);font:16px system-ui,sans-serif;padding:0 12px}
.row button{min-height:52px;padding:0 16px}#unraid{width:100%;min-height:52px;margin-top:8px}#unraid[hidden]{display:none}
</style></head><body><main>
<h1>Mod remote</h1><p id="st">Connecting…</p>
<div class="grid">
<button id="live" data-s="LIVE">Camera</button>
<button data-s="BRB">BRB</button><button data-s="PRIVACY">Privacy (mic off)</button>
<button data-s="STARTING_SOON">Starting soon</button><button data-s="ENDING">Ending</button>
</div><div class="grid" id="own"></div>
<button id="skip" class="sec" data-a="skip">Skip TTS</button>
<h2>Raid</h2><p id="raidst"></p>
<div class="row"><input id="ch" placeholder="Channel name" autocomplete="off" autocapitalize="off" spellcheck="false" maxlength="40"><button id="raid" data-a="raid">Raid</button></div>
<button id="unraid" data-a="unraid" hidden>Cancel raid</button>
<p id="msg"></p></main>
<script>
var base=location.pathname.replace(/\/$/,''),names={LIVE:'Camera',BRB:'BRB',PRIVACY:'Privacy',STARTING_SOON:'Starting soon',ENDING:'Ending'};
var own={},ownKey='',grid=document.getElementById('own'),st=document.getElementById('st'),msg=document.getElementById('msg');
function nameOf(id){return names[id]||own[id]||id}
function send(b){var a=b.dataset.a,ch=document.getElementById('ch').value.trim();
if(a==='raid'&&!ch){msg.textContent='Type the channel to raid first.';return}
msg.textContent='Sending…';
var path=a==='skip'?'/skip':a==='raid'?'/raid':a==='unraid'?'/unraid':'/scene',body=a==='raid'?{channel:ch}:a?{}:{scene:b.dataset.s};
var what=a==='skip'?'skip the TTS message':a==='raid'?'raid '+ch:a==='unraid'?'cancel the raid':nameOf(b.dataset.s);
fetch(base+path,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)})
.then(function(r){if(r.status===404){gone();return}msg.textContent=r.ok?'Sent: '+what+'. It takes a couple of seconds.':r.status===409?'The streamer isn\'t live.':r.status===400&&a==='raid'?'That isn\'t a Twitch channel name.':'Didn\'t work. Reload the page.'})
.catch(function(){msg.textContent='Can\'t reach the server.'})}
function render(list){list=list||[];var k=JSON.stringify(list);if(k===ownKey)return;ownKey=k;own={};grid.textContent='';
list.forEach(function(x){own[x.id]=x.name;var b=document.createElement('button');b.dataset.s=x.id;b.textContent=x.name;b.onclick=function(){send(b)};grid.appendChild(b)})}
function show(s){render(s.scenes);var on=s.online&&s.live;
var held=s.air==='slate'||s.air==='weak',screen=s.air==='weak'?'Weak signal':'BRB';
st.textContent=!s.online?(held?'Viewers see the '+screen+' screen. The streamer\'s phone is reconnecting; scene buttons come back when it does.':'The streamer isn\'t live (or their phone can\'t reach the server).')
:s.air==='weak'?'Live · viewers see the Weak signal screen until the connection steadies'
:'Live · viewers see '+nameOf(s.scene)+(s.mic?'':' · mic off');
document.querySelectorAll('button').forEach(function(b){b.disabled=!on;b.classList.toggle('on',on&&b.dataset.s===s.scene)});
var raid=s.raid||'';document.getElementById('raidst').textContent=raid;document.getElementById('unraid').hidden=!/^(Raiding|Starting)/.test(raid)}
var timer,dead=false,GONE='This remote link doesn\'t work any more. Ask the streamer for a new one.';
function gone(){dead=true;clearInterval(timer);st.textContent=GONE;msg.textContent='';document.querySelectorAll('button,input').forEach(function(b){b.disabled=true})}
function poll(){if(dead)return;fetch(base+'/status',{cache:'no-store'}).then(function(r){if(r.status===404){gone();return null}return r.json()}).then(function(s){if(s&&!dead)show(s)}).catch(function(){if(!dead)st.textContent='Can\'t reach the server.'})}
document.querySelectorAll('button').forEach(function(b){b.onclick=function(){send(b)}});
poll();timer=setInterval(poll,2000);
</script></body></html>`
