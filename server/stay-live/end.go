// SPDX-License-Identifier: Apache-2.0
package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Ending the stream on purpose. An SRT session ending says nothing about why: the phone also closes its old session
// when it reconnects, and the server ends one it can't read. Treating every clean close as "the streamer ended"
// took the first real stream off Twitch twice. So the app says it: POST /v1/end on the control API when the streamer
// stops. The control API and the keeper are separate processes sharing the data directory, so the request is a file
// the keeper picks up (watchEndRequests).
//
//	POST /v1/end   (paired) the streamer ended the stream deliberately -> 200 {"ok":true}
//
// Which stream: on a bad connection the app can give up on this request while it is still on its way, and the
// streamer can be live again before it lands; it then ended the new stream. So the app names each stream when it sets
// the output as it goes live ({"stream": "..."} on PUT /v1/output) and says the name again here; a request naming a
// stream other than the newest is dropped ({"ok":true,"stale":true}). An app that names none (an older one, or a
// stream on the server's own output) is taken at its word, as before. On the server's own output the app names the
// stream on PUT /v1/extra-outputs instead, which it calls on every go-live.
//
// Names start with the time the app made them, "<ms since 1970 in base 36>-<random>" ("lz3k9q2a-AbC..."), so the
// server can tell a go-live the app has since given up on (its request arriving late) from a new one, and refuse it
// rather than let it replace the newest stream's outputs. Names without that time (older apps) can't be ordered.
//
// The keeper claims a complete request by rename. It can still read legacy timestamp-only requests.
const (
	// endRequestFile holds the time of the app's last POST /v1/end. The keeper takes it (deletes it) when it reads it.
	endRequestFile = "end.request"
	// appEndsFile records that this server's app calls /v1/end, so the keeper can drop its fallback for apps that
	// don't (a clean close with no reconnect within cleanEndWait). It stays until the data directory is cleared.
	appEndsFile = "app-calls-end"
	// streamIDFile holds the name the app gave the stream it last set the output for.
	streamIDFile = "stream.id"
	// endByFile says who asked for the pending end request (endByApp when it's missing).
	endByFile = "end.request.by"
	// modEndedFile: a mod ended the stream named in it (from the remote). Until the streamer sets up a new stream the
	// keeper puts nothing on air: a phone that was in a tunnel when the mod pressed End would otherwise reconnect and
	// start the stream again. It is ignored after modEndedFor, so a server whose app never names a new stream (an old
	// one, on the server's own output) can't stay off air for good.
	modEndedFile = "mod-ended"
	modEndedFor  = time.Hour
	// endPoll is how often the keeper looks for a request.
	endPoll = 250 * time.Millisecond
)

// Who asked for an end.
const (
	endByApp       = "app"
	endByMod       = "mod remote"
	endByNewStream = "new stream"
)

// endAsk is an end request as the keeper gets it: when it was asked, and by whom.
type endAsk struct {
	at time.Time
	by string
}

func (c *control) end(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Stream string `json:"stream"`
	}
	data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 1024))
	if err != nil || (len(data) > 0 && (json.Unmarshal(data, &body) != nil || !validStreamID(body.Stream))) {
		http.Error(w, "invalid end request", 400)
		return
	}
	routeMu.Lock()
	defer routeMu.Unlock()
	route, err := readRoute(c.dir)
	if err != nil {
		http.Error(w, "cannot read session", 500)
		return
	}
	if route.Bound && body.Stream == "" {
		http.Error(w, "expected a named session", 400)
		return
	}
	if endIsStale(c.dir, body.Stream) {
		log.Printf("control: an end request for an earlier stream arrived late; ignored")
		writeJSON(w, http.StatusOK, map[string]bool{"ok": true, "stale": true})
		return
	}
	if err := requestEnd(c.dir, time.Now()); err != nil {
		log.Printf("control: can't record the end of the stream: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "can't record it"})
		return
	}
	log.Printf("control: the app ended the stream")
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

// validStreamID: what the app may call a stream (it sends 22 random letters and digits).
func validStreamID(id string) bool {
	if len(id) < 8 || len(id) > 64 {
		return false
	}
	for _, c := range id {
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_') {
			return false
		}
	}
	return true
}

// setStreamID remembers the stream the app is about to start; an app that names none clears it, so its end requests
// aren't judged against an older stream's name.
func setStreamID(dir, id string) {
	clearModEnded(dir, streamIDFor(id))
	path := filepath.Join(dir, streamIDFile)
	if !validStreamID(id) {
		_ = os.Remove(path)
		return
	}
	_ = writeFileAtomic(path, []byte(id+"\n"), 0o600)
}

// endIsStale: the request names a stream, the server knows which one is the newest, and they differ.
func endIsStale(dir, id string) bool {
	if !validStreamID(id) {
		return false
	}
	now := readStreamID(dir)
	return now != "" && now != id
}

// streamTime is the time an ordered stream name was made (in ms since 1970), from the lowercase base-36 digits before
// its first '-'; false for a name without one.
func streamTime(id string) (int64, bool) {
	t, rest, ok := strings.Cut(id, "-")
	if !ok || t == "" || len(t) > 12 || rest == "" {
		return 0, false
	}
	for _, c := range t {
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'z') {
			return 0, false
		}
	}
	ms, err := strconv.ParseInt(t, 36, 64)
	return ms, err == nil
}

// olderGoLive: both names carry their time, and id was made before newest. Its go-live was given up on.
func olderGoLive(newest, id string) bool {
	n, ok := streamTime(newest)
	m, ok2 := streamTime(id)
	return ok && ok2 && m < n
}

// streamIDFor is what setStreamID stores for id: the id, or "" for one that isn't a stream name.
func streamIDFor(id string) string {
	if !validStreamID(id) {
		return ""
	}
	return id
}

// requestEnd records the app's end request for the keeper, and that this server's app calls /v1/end.
func requestEnd(dir string, now time.Time) error {
	if _, err := os.Stat(filepath.Join(dir, appEndsFile)); errors.Is(err, os.ErrNotExist) {
		_ = writeFileAtomic(filepath.Join(dir, appEndsFile), []byte(now.UTC().Format(time.RFC3339)+"\n"), 0o644)
	}
	return writeEndRequest(dir, now, endByApp)
}

// writeEndRequest records an end request for the keeper, asked by by. The server's own ends (a new stream being set
// up, a mod's End stream) use it directly: they say nothing about whether the app calls /v1/end.
func writeEndRequest(dir string, now time.Time, by string) error {
	b, err := json.Marshal(endRecord{At: now.UTC(), By: by, Stream: readStreamID(dir)})
	if err != nil {
		return err
	}
	return writeFileAtomic(filepath.Join(dir, endRequestFile), b, 0600)
}

// markModEnded records that a mod ended the stream named stream ("" for an unnamed one) at now.
func markModEnded(dir, stream string, now time.Time) error {
	return writeFileAtomic(filepath.Join(dir, modEndedFile), []byte(stream+"\n"+now.UTC().Format(time.RFC3339)+"\n"), 0o644)
}

// modEnded reports a mod's end that still keeps the server off air (see modEndedFile); an expired one is removed.
func modEnded(dir string, now time.Time) bool {
	b, err := os.ReadFile(filepath.Join(dir, modEndedFile))
	if err != nil {
		return false
	}
	_, at, _ := strings.Cut(string(b), "\n")
	t, err := time.Parse(time.RFC3339, strings.TrimSpace(at))
	if err == nil && now.Sub(t) > modEndedFor {
		_ = os.Remove(filepath.Join(dir, modEndedFile))
		return false
	}
	return true
}

// clearModEnded: the app is setting up the stream named id. Unless that is the very stream the mod ended, it is a new
// one and may go on air. A go-live that names no stream (older apps) can't be told from that one, and counts as new.
func clearModEnded(dir, id string) {
	b, err := os.ReadFile(filepath.Join(dir, modEndedFile))
	if err != nil {
		return
	}
	ended, _, _ := strings.Cut(string(b), "\n")
	if id != "" && id == strings.TrimSpace(ended) {
		return
	}
	_ = os.Remove(filepath.Join(dir, modEndedFile))
	log.Printf("control: a new stream is being set up: the mod's end no longer keeps the server off air")
}

// readStreamID is the name of the newest stream ("" when the app named none).
func readStreamID(dir string) string {
	r, _ := readRoute(dir)
	return r.Stream
}

func legacyStreamID(dir string) string {
	b, err := os.ReadFile(filepath.Join(dir, streamIDFile))
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

// onAir: the keeper's state says a stream is running: live, a slate held for a reconnect, or an output error (the
// keeper only reports one once a stream has started; the extra outputs may still be showing it).
func onAir(state string) bool {
	return state == "live" || state == "slate" || state == "weak" || state == "error"
}

// endEarlierStream ends the stream the keeper is still running when the app sets up a new one with another name or
// other outputs. A keeper holding the slate for a reconnect would otherwise take the new stream's session for that
// reconnect and splice it into the outputs it opened for the old stream: a Test stream went to the real Twitch
// channel, and an "Also stream to" the streamer had turned off still got it. The app sets the output and the extra
// outputs before it connects, and previews before it sends anything, so the held keeper (it looks every endPoll) has
// ended, and a fresh one is waiting with the new outputs, before the new stream goes live. An output error counts as
// running too (onAir): the old output would be kept as well.
func endEarlierStream(dir, events, why string) {
	if !onAir(readAirState(dir, events).State) {
		return
	}
	if err := writeEndRequest(dir, time.Now(), endByNewStream); err != nil {
		log.Printf("control: can't end the earlier stream: %v", err)
		return
	}
	log.Printf("control: %s; ending the earlier stream the server was still running", why)
}

var endReadMu sync.Mutex

type endRecord struct {
	At     time.Time
	By     string
	Stream string
}

// takeEndRequest returns a pending end request (when it was asked, and by whom) and removes it, so it is acted on
// once.
func takeEndRequest(dir string) (endAsk, bool) {
	path := filepath.Join(dir, endRequestFile)
	// Two consumers (poll and clean close) can race. Only the winner owns this file.
	claim := path + ".claimed"
	endReadMu.Lock()
	defer endReadMu.Unlock()
	if os.Rename(path, claim) != nil {
		return endAsk{}, false
	}
	defer os.Remove(claim)
	b, err := os.ReadFile(claim)
	if err != nil {
		return endAsk{}, false
	}
	var record endRecord
	if json.Unmarshal(b, &record) != nil {
		record.At, err = time.Parse(time.RFC3339Nano, strings.TrimSpace(string(b)))
		if err != nil {
			return endAsk{}, false
		}
		record.By = endByApp
		if by, err := os.ReadFile(filepath.Join(dir, endByFile)); err == nil {
			record.By = strings.TrimSpace(string(by))
			_ = os.Remove(filepath.Join(dir, endByFile))
		}
	} else if record.At.IsZero() || record.Stream != readStreamID(dir) {
		return endAsk{}, false
	}
	return endAsk{at: record.At, by: record.By}, true
}

// appCallsEnd reports whether this server's app has ever called /v1/end.
func appCallsEnd(dir string) bool {
	_, err := os.Stat(filepath.Join(dir, appEndsFile))
	return err == nil
}

// watchEndRequests hands the keeper each end request made after it started (started), with the time it was made.
// One from before belongs to an earlier stream (made while no keeper was running, or a retry after it had already
// ended) and is dropped.
func watchEndRequests(ctx context.Context, dir string, started time.Time, ends chan<- endAsk) {
	t := time.NewTicker(endPoll)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			if e, ok := takeEndRequest(dir); ok && !e.at.Before(started) {
				select {
				case ends <- e:
				default: // one is already waiting
				}
			}
		}
	}
}
