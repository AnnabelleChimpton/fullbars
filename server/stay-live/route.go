// SPDX-License-Identifier: Apache-2.0
package main

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
)

// One control process serializes changes. The keeper runs separately and sees
// an entire committed generation with a single read, even during replacement.
var routeMu sync.Mutex

const routeFile = "session.json"

type routeSnapshot struct {
	Stream string
	Bound  bool // require session-specific SRT stream IDs
	URL    string
	Extras []extraOutput
}

func (r routeSnapshot) destination(env string) (string, string) {
	if r.URL != "" {
		return r.URL, "app"
	}
	if env != "" {
		return env, "environment"
	}
	return "", ""
}

func readRoute(dir string) (routeSnapshot, error) {
	var r routeSnapshot
	path := filepath.Join(dir, routeFile)
	b, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		r.URL, _ = legacyOutput(dir, "")
		r.Stream = legacyStreamID(dir)
		r.Extras = legacyExtras(dir)
		// A first commit may have happened during migration.
		b, err = os.ReadFile(path)
		if errors.Is(err, os.ErrNotExist) {
			return r, nil
		}
	}
	if err != nil {
		return routeSnapshot{}, err
	}
	r = routeSnapshot{}
	if err = json.Unmarshal(b, &r); err != nil {
		return routeSnapshot{}, err
	}
	return r, nil
}

// PUT /v1/session commits all destinations together. Omitted URL keeps the
// server's output. Reject a changed audience even on this route.
func (c *control) putSession(w http.ResponseWriter, req *http.Request) {
	var b struct {
		Stream  string
		URL     *string
		Mode    string
		Outputs *[]extraOutput
		Test    *bool
	}
	data, err := io.ReadAll(http.MaxBytesReader(w, req.Body, 20<<10))
	if err != nil || json.Unmarshal(data, &b) != nil || !validStreamID(b.Stream) || b.Outputs == nil || b.Test == nil {
		http.Error(w, "invalid session", 400)
		return
	}
	if b.Mode == obsMode && b.URL == nil {
		b.URL = &b.Mode
	} else if b.Mode != "" || (b.URL != nil && validOutput(*b.URL) != nil) {
		http.Error(w, "invalid output", 400)
		return
	}
	for i := range *b.Outputs {
		e := &(*b.Outputs)[i]
		e.Name = strings.TrimSpace(e.Name)
	}
	if validExtras(*b.Outputs) != nil || (*b.Test && len(*b.Outputs) != 0) {
		http.Error(w, "invalid extra outputs", 400)
		return
	}
	if c.updateRoute(w, &b.Stream, b.URL, b.Outputs, b.Test) {
		writeJSON(w, 200, map[string]any{"stream": b.Stream, "test": *b.Test})
	}
}

func (c *control) updateRoute(w http.ResponseWriter, id, url *string, extras *[]extraOutput, test *bool) bool {
	routeMu.Lock()
	defer routeMu.Unlock()
	r, err := readRoute(c.dir)
	if err != nil {
		http.Error(w, "cannot read session", 500)
		return false
	}
	old := r
	if id != nil {
		if *id != "" && !validStreamID(*id) {
			http.Error(w, "invalid stream", 400)
			return false
		}
		if olderGoLive(r.Stream, *id) {
			writeJSON(w, 409, map[string]string{"error": "an older go-live"})
			return false
		}
		r.Stream = *id
		r.Bound = test != nil
	}
	if url != nil {
		r.URL = *url
	}
	if extras != nil {
		r.Extras = *extras
		if len(r.Extras) == 0 {
			r.Extras = nil
		}
	}
	before, _ := old.destination(c.env)
	after, _ := r.destination(c.env)
	if test != nil && (after == "" || summarize(after).Test != *test) {
		http.Error(w, "destination changed", 409)
		return false
	}
	// Pin an environment fallback too. Changing the environment must not
	// redirect an already acknowledged preview after a server restart.
	if test != nil {
		r.URL = after
	}
	if old.Bound && old.Stream == r.Stream && (!r.Bound || before != after || !sameExtras(old.Extras, r.Extras)) {
		// Never repoint an identity which a phone may still be previewing.
		if test != nil {
			http.Error(w, "session already configured", 409)
			return false
		}
		r.Bound = false
		r.Stream = ""
	}
	data, err := json.Marshal(r)
	if err != nil || writeFileAtomic(filepath.Join(c.dir, routeFile), data, 0600) != nil {
		http.Error(w, "cannot save session", 500)
		return false
	}
	for _, name := range []string{outputFile, extrasFile, streamIDFile} {
		_ = os.Remove(filepath.Join(c.dir, name))
	}
	if id != nil {
		clearModEnded(c.dir, r.Stream)
	} else if extras != nil {
		clearModEnded(c.dir, "")
	}
	if id != nil || extras != nil {
		if old.Stream != r.Stream || before != after || !sameExtras(old.Extras, r.Extras) {
			endEarlierStream(c.dir, c.events, "the session changed")
		}
	}
	return true
}
