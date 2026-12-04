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
	"strings"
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
// stream on the server's own output) is taken at its word, as before.

const (
	// endRequestFile holds the time of the app's last POST /v1/end. The keeper takes it (deletes it) when it reads it.
	endRequestFile = "end.request"
	// appEndsFile records that this server's app calls /v1/end, so the keeper can drop its fallback for apps that
	// don't (a clean close with no reconnect within cleanEndWait). It stays until the data directory is cleared.
	appEndsFile = "app-calls-end"
	// streamIDFile holds the name the app gave the stream it last set the output for.
	streamIDFile = "stream.id"
	// endPoll is how often the keeper looks for a request.
	endPoll = 250 * time.Millisecond
)

func (c *control) end(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Stream string `json:"stream"`
	}
	_ = json.NewDecoder(io.LimitReader(r.Body, 1024)).Decode(&body) // no body at all is an older app's request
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
	b, err := os.ReadFile(filepath.Join(dir, streamIDFile))
	if err != nil {
		return false
	}
	now := strings.TrimSpace(string(b))
	return now != "" && now != id
}

// requestEnd records an end request for the keeper.
func requestEnd(dir string, now time.Time) error {
	if _, err := os.Stat(filepath.Join(dir, appEndsFile)); errors.Is(err, os.ErrNotExist) {
		_ = writeFileAtomic(filepath.Join(dir, appEndsFile), []byte(now.UTC().Format(time.RFC3339)+"\n"), 0o644)
	}
	return writeFileAtomic(filepath.Join(dir, endRequestFile), []byte(now.UTC().Format(time.RFC3339Nano)+"\n"), 0o644)
}

// takeEndRequest returns the time of a pending end request and removes it, so it is acted on once.
func takeEndRequest(dir string) (time.Time, bool) {
	path := filepath.Join(dir, endRequestFile)
	b, err := os.ReadFile(path)
	if err != nil {
		return time.Time{}, false
	}
	_ = os.Remove(path)
	at, err := time.Parse(time.RFC3339Nano, strings.TrimSpace(string(b)))
	if err != nil {
		return time.Time{}, false
	}
	return at, true
}

// appCallsEnd reports whether this server's app has ever called /v1/end.
func appCallsEnd(dir string) bool {
	_, err := os.Stat(filepath.Join(dir, appEndsFile))
	return err == nil
}

// watchEndRequests hands the keeper each end request made after it started (started). One from before belongs to an
// earlier stream (made while no keeper was running, or a retry after it had already ended) and is dropped.
func watchEndRequests(ctx context.Context, dir string, started time.Time, ends chan<- struct{}) {
	t := time.NewTicker(endPoll)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			if at, ok := takeEndRequest(dir); ok && !at.Before(started) {
				select {
				case ends <- struct{}{}:
				default: // one is already waiting
				}
			}
		}
	}
}
