// SPDX-License-Identifier: Apache-2.0
package main

import "time"

// A local FFmpeg pipe write is the last progress we can observe here. It cannot prove playback.
// Sent within the keeper's stream- and generation-scoped media snapshot.
type primaryProgress struct {
	State           string `json:"state"`
	Generation      int64  `json:"generation"`
	WrittenMs       int64  `json:"writtenMs"`
	QueueAgeMs      int64  `json:"queueAgeMs"`
	Overflows       int64  `json:"overflows"`
	Restarts        int64  `json:"restarts"`
	WaitingKeyframe bool   `json:"waitingKeyframe"`
}

// Keeper goroutine only. The consumer may still be writing the old backlog after an
// overflow. Require a completed write from the new keyframe before declaring recovery.
func (o *ffmpegOut) progress(now time.Time) primaryProgress {
	if o == nil {
		return primaryProgress{}
	}
	g := o.live.Load()
	p := primaryProgress{Generation: g, Overflows: o.overflows.Load(), Restarts: o.restarts.Load(),
		WaitingKeyframe: g != 0 && (g != o.gen || !o.synced)}
	if g == 0 || o.ending.Load() {
		p.State = "reconnecting"
		return p
	}
	if g == o.gen && o.synced && o.writtenSync.Load() == o.syncID {
		p.WrittenMs = o.writtenMs.Load()
	}
	// Include the chunk blocked in Write, even when the channel itself is empty.
	since := o.writingSince.Load()
	if since == 0 && o.queued.Load() > 0 {
		since = o.deliveredFrom.Load()
	}
	if since > 0 {
		p.QueueAgeMs = max(0, now.UnixMilli()-since)
	}
	switch {
	case o.behind || p.QueueAgeMs >= 2000:
		p.State = "delayed"
	case p.WaitingKeyframe || p.WrittenMs == 0:
		p.State = "syncing"
	case now.UnixMilli()-p.WrittenMs >= 2000:
		p.State = "delayed"
	default:
		p.State = "flowing"
	}
	return p
}
