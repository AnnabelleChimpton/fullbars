// SPDX-License-Identifier: Apache-2.0
package main

import (
	"path/filepath"
	"testing"
	"time"
)

func TestReceiverScopeAndSession(t *testing.T) {
	dir := t.TempDir()
	now := time.UnixMilli(50000)
	feed := receiverFeed{path: filepath.Join(dir, feedbackFile), generation: "current"}
	if readReceiver(dir, "phone", "current", now) != nil {
		t.Fatal("unexpected legacy sample")
	}
	sample := receiverSample{Stream: "phone", AtMs: now.UnixMilli(), Session: 2, Sequence: 1, Received: 500, Lost: 3}
	feed.publish(sample)
	sample.Session = 1
	sample.Lost = 99
	feed.publish(sample)
	got := readReceiver(dir, "phone", "current", now)
	if got == nil || got.Session != 2 || got.Lost != 3 {
		t.Fatalf("late session won: %+v", got)
	}
	if readReceiver(dir, "other", "current", now) != nil || readReceiver(dir, "phone", "previous", now) != nil ||
		readReceiver(dir, "phone", "current", now.Add(2501*time.Millisecond)) != nil ||
		readReceiver(dir, "phone", "current", now.Add(-time.Millisecond)) != nil {
		t.Fatal("accepted unrelated or expired sample")
	}
}
