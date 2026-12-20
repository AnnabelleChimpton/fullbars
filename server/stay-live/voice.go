// SPDX-License-Identifier: Apache-2.0
package main

import (
	"encoding/binary"
	"hash/crc32"
	"time"
)

// Android WeakAudio adds an aligned AAC data_stream_element to one encoder AU.
// It grants only this frame, never subsequent packets. SRT supplies the paired
// transport; the CRC detects damaged payloads, not sender identity.
const voiceHeader = 26
const voiceStep = 1920 // 1024 samples at 48 kHz on the 90 kHz clock

func frameLength(b []byte) int {
	if len(b) < 7 || b[0] != 0xff || b[1]&0xf7 != 0xf1 || b[6]&3 != 0 {
		return 0
	}
	n := int(b[3]&3)<<11 | int(b[4])<<3 | int(b[5])>>5
	if n <= 7 || n > len(b) {
		return 0
	}
	return n
}

// Strip valid metadata even on the ordinary live path. Never modify the caller's AU.
func untagVoice(a *au, session int64) (*au, int64) {
	b := a.data
	if len(b) <= 7+voiceHeader || b[7] != 0x81 || b[8] != 24 || string(b[9:13]) != "FBV1" || frameLength(b) != len(b) {
		return a, 0
	}
	raw := b[7+voiceHeader:]
	crc := crc32.Update(crc32.ChecksumIEEE(b[9:29]), crc32.IEEETable, raw)
	if crc != binary.BigEndian.Uint32(b[29:33]) {
		return a, 0
	}
	clean := *a
	n := len(b) - voiceHeader
	d := make([]byte, n)
	copy(d, b[:7])
	d[3] = d[3]&0xfc | byte(n>>11)
	d[4] = byte(n >> 3)
	d[5] = d[5]&31 | byte(n<<5)
	copy(d[7:], raw)
	clean.data = d
	if session <= 0 || int64(binary.BigEndian.Uint64(b[13:21])) != session {
		return &clean, 0
	}
	return &clean, int64(binary.BigEndian.Uint64(b[21:29]))
}

// Keep a frame-granularity fallback. FFmpeg slates can group several ADTS
// frames in one PES. Leave unsupported tracks and the default path untouched.
func voiceFallback(a track) track {
	var frames []*au
	for _, packet := range a.aus {
		for b := packet.data; len(b) > 0; {
			n := frameLength(b)
			if n == 0 || b[2]&0xfd != 0x4c || b[3]&0xc0 != 0x80 {
				return track{}
			}
			at := int64(len(frames)) * voiceStep
			frames = append(frames, &au{kind: kindAudio, pts: at, dts: at, data: b[:n], dur: voiceStep})
			b = b[n:]
		}
	}
	return track{aus: frames, dur: int64(len(frames)) * voiceStep}
}

type voiceState struct {
	permitted          bool // only wait for jitter while the latest input was marked
	lastStamp, lastPTS int64
	session            int // connection that entered this Weak hold
}

func (v *voiceState) observe(stamp, pts int64) bool {
	fresh := stamp > v.lastStamp && pts > v.lastPTS
	v.permitted = fresh
	v.lastPTS = max(v.lastPTS, pts)
	v.lastStamp = max(v.lastStamp, stamp)
	return fresh
}

// No phone audio is buffered. Replace only the next unplayed slot, using
// the pre-slate mapping to reject delayed bursts and implausible future PTS.
func (k *keeper) weakVoice(a *au, pts int64, now time.Time) error {
	if !k.onWeak || k.st != stateSlate || k.liveEnded || k.endAsked || k.finished ||
		k.newestConn > k.session || len(k.voiceTrack.aus) == 0 || a.dur != voiceStep ||
		!sameAAC(a.data, k.curA.next().data) {
		return nil
	}
	target := k.slateTSStart + int64(now.Sub(k.slateWallStart).Seconds()*90000)
	mapped := pts + k.liveOffset
	if mapped < target-9000 || mapped > target+9000 {
		return nil
	}
	if k.curA != &k.voiceTrack {
		// Opt-in may arrive during a hold. Finish the already-written slate PES.
		k.voiceTrack.idx, k.voiceTrack.loopBase = 0, k.lastA+k.lastADur
		k.curA = &k.voiceTrack
	}
	slot := k.curA.loopBase + k.curA.next().pts
	if slot < target-3*voiceStep || slot > target+voiceStep/2 {
		return nil
	}
	ok, err := k.emit(a, slot, slot, now, true)
	if ok {
		k.curA.advance()
	}
	return err
}
