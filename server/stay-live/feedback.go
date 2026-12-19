// SPDX-License-Identifier: Apache-2.0
package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sync"
	"time"
)

const feedbackFile = "receiver.json"

// Cumulative unique receive and final delivery skip counters. A delayed poll can bridge
// missed samples, without treating repair requests or duplicate discards as lost media.
type receiverSample struct {
	Stream     string `json:"stream"`
	Generation string `json:"generation"`
	Session    int    `json:"session"`
	Sequence   int64  `json:"sequence"`
	AtMs       int64  `json:"atMs"`
	ElapsedMs  int64  `json:"elapsedMs"`
	Received   uint64 `json:"received"`
	Lost       uint64 `json:"lost"`
}

type receiverFeed struct {
	path, generation string
	mu               sync.Mutex
	latest           int
}

func (f *receiverFeed) publish(sample receiverSample) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if sample.Session < f.latest {
		return
	}
	f.latest = sample.Session
	sample.Generation = f.generation
	b, _ := json.Marshal(sample)
	_ = writeFileAtomic(f.path, b, 0600)
}

func readReceiver(dir, stream, generation string, now time.Time) *receiverSample {
	if stream == "" || generation == "" {
		return nil
	}
	b, err := os.ReadFile(filepath.Join(dir, feedbackFile))
	var s receiverSample
	if err != nil || json.Unmarshal(b, &s) != nil || s.Stream != stream || s.Generation != generation {
		return nil
	}
	if age := now.UnixMilli() - s.AtMs; age < 0 || age > 2500 {
		return nil
	}
	return &s
}
