// SPDX-License-Identifier: Apache-2.0
package main

import (
	"fmt"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestConcurrentSetup(t *testing.T) {
	for _, combined := range []bool{false, true} {
		c := &control{dir: t.TempDir()}
		for i := 0; i < 100; i++ {
			var wg sync.WaitGroup
			gate := make(chan struct{})
			for j := 0; j < 2; j++ {
				wg.Add(1)
				go func(n int) {
					defer wg.Done()
					id := fmt.Sprintf("%d-session", n)
					body := fmt.Sprintf(`{"stream":"%s","url":"rtmps://main/%s","test":false,"outputs":[{"name":"X","url":"rtmp://other/%s"}]}`, id, id, id)
					w := httptest.NewRecorder()
					r := httptest.NewRequest("PUT", "/", strings.NewReader(body))
					<-gate
					if combined {
						c.putSession(w, r)
					} else {
						c.putOutput(w, r)
					}
					if w.Code != 200 && !(n%2 == 0 && w.Code == 409) {
						t.Errorf("setup %d: %d", n, w.Code)
					}
				}(10000 + i*2 + j)
			}
			close(gate)
			wg.Wait()
			got := (&sink{dir: c.dir}).config()
			want := fmt.Sprintf("%d-session", 10001+i*2)
			if got.stream != want || got.main != "rtmps://main/"+want || combined && (len(got.extras) != 1 || got.extras[0].URL != "rtmp://other/"+want) {
				t.Fatalf("mixed or stale session %+v", got)
			}
		}
	}
}

func TestSessionAndEndValidation(t *testing.T) {
	c := &control{dir: t.TempDir()}
	configure := func(id string, test bool) int {
		w := httptest.NewRecorder()
		c.putSession(w, httptest.NewRequest("PUT", "/", strings.NewReader(fmt.Sprintf(`{"stream":"%s","url":"rtmps://main/key","outputs":[],"test":%t}`, id, test))))
		return w.Code
	}
	if configure("10000-current", false) != 200 || configure("10001-current", true) != 409 || readStreamID(c.dir) != "10000-current" {
		t.Fatal("audience mismatch committed")
	}
	for _, body := range []string{"", `{"stream":"9999-old"`, `{}`, `{"stream":""}`, `{"stream":"10000-current"}{}`, strings.Repeat(" ", 1025)} {
		w := httptest.NewRecorder()
		c.end(w, httptest.NewRequest("POST", "/", strings.NewReader(body)))
		if _, ok := takeEndRequest(c.dir); ok || w.Code != 400 || appCallsEnd(c.dir) {
			t.Fatal("invalid end was accepted")
		}
	}
	if err := requestEnd(c.dir, time.Now()); err != nil {
		t.Fatal(err)
	}
	if configure("10001-current", false) != 200 {
		t.Fatal("second setup")
	}
	if _, ok := takeEndRequest(c.dir); ok {
		t.Fatal("earlier request ended newer session")
	}
}

func TestPreviewCannotReachReplacementRoute(t *testing.T) {
	token := "fake"
	route := routeSnapshot{Stream: "10000-session", Bound: true}
	for _, kind := range []string{"live", "slate", "slate-weak"} {
		prefix := "/" + kind + "/" + publishID(token)
		if got, ok := classifySession(prefix+"-"+route.Stream+"?latency=1000", token, route); !ok || got != kind {
			t.Fatal("matching media rejected")
		}
		for _, id := range []string{prefix, prefix + "-9999-previous"} {
			if _, ok := classifySession(id, token, route); ok {
				t.Fatal("accepted stale media")
			}
		}
	}
}

func TestUpgradeKeepsExistingDestinationsTogether(t *testing.T) {
	c := &control{dir: t.TempDir()}
	const url = "rtmps://example.invalid/app/key"
	if err := os.WriteFile(filepath.Join(c.dir, outputFile), []byte(url), 0600); err != nil {
		t.Fatal(err)
	}
	setStreamID(c.dir, "10000-previous")
	id := "10001-current"
	test := false
	extras := []extraOutput{{Name: "Other", URL: "rtmps://other.invalid/app/key"}}
	if !c.updateRoute(httptest.NewRecorder(), &id, nil, &extras, &test) {
		t.Fatal("upgrade failed")
	}
	r, err := readRoute(c.dir)
	if err != nil || !r.Bound || r.Stream != id || r.URL != url || !sameExtras(r.Extras, extras) {
		t.Fatalf("invalid migrated session: %v", err)
	}
	other := "rtmps://changed.invalid/app/key"
	if c.updateRoute(httptest.NewRecorder(), &id, &other, &extras, &test) {
		t.Fatal("reused session redirected")
	}
	s := &sink{dir: c.dir, expected: "10000-previous", events: func(string) {}}
	s.open()
	if !s.opened.invalid {
		t.Fatal("stale media reached new sink")
	}
}
