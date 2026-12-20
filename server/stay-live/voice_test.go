// SPDX-License-Identifier: Apache-2.0
package main

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"hash/crc32"
	"testing"
	"time"
)

func permitFrame(data []byte, session, stamp int64) []byte {
	n := len(data) + voiceHeader
	b := make([]byte, n)
	copy(b, data[:7])
	b[3] = b[3]&0xfc | byte(n>>11)
	b[4] = byte(n >> 3)
	b[5] = b[5]&31 | byte(n<<5)
	copy(b[7:], []byte{0x81, 24, 'F', 'B', 'V', '1'})
	binary.BigEndian.PutUint64(b[13:], uint64(session))
	binary.BigEndian.PutUint64(b[21:], uint64(stamp))
	copy(b[33:], data[7:])
	binary.BigEndian.PutUint32(b[29:], crc32.Update(crc32.ChecksumIEEE(b[9:29]), crc32.IEEETable, b[33:]))
	return b
}

func TestVoiceAndroidVector(t *testing.T) {
	raw, _ := hex.DecodeString("811846425631000000000000002a000000000012d687a89d3358616263")
	a := &au{data: append([]byte{0xff, 0xf1, 0x4c, 0x80, 4, 0x9f, 0xfc}, raw...)}
	got, stamp := untagVoice(a, 42)
	if stamp != 1234567 || frameLength(got.data) != 10 || string(got.data[7:]) != "abc" {
		t.Fatalf("bad Android frame %x %d", got.data, stamp)
	}
	for i := 0; i < len(a.data); i++ {
		if _, s := untagVoice(&au{data: a.data[:i]}, 42); s != 0 {
			t.Fatal("accepted truncated frame")
		}
	}
	if _, s := untagVoice(a, 43); s != 0 {
		t.Fatal("accepted wrong session")
	}
	a.data[35] ^= 1
	if _, s := untagVoice(a, 42); s != 0 {
		t.Fatal("accepted damage")
	}
}

type voiceRecorder struct {
	phone    []int64
	fallback int
}

func (r *voiceRecorder) write(a *au, pts, dts int64) error {
	if a.kind == kindAudio {
		src, ts, _ := readTag(a)
		if src == 'L' {
			r.phone = append(r.phone, ts)
		} else {
			r.fallback++
		}
	}
	return nil
}

func speaking(t *testing.T) (*phoneSim, *voiceRecorder) {
	r := &voiceRecorder{}
	s := newPhoneSimWith(t, testSlate(), r)
	s.k.installWeak(benchSlate('W', 0x64, 8))
	s.run(time.Second)
	s.k.media.VoiceSession = 42
	s.aData = func(ts int64) []byte { return permitFrame(taggedADTS('L', ts), 42, ts) }
	s.run(time.Second)
	s.k.onQuality(qualityEvent{session: 1, weak: true}, s.now)
	return s, r
}

func TestVoiceSurvivesVideoLossAndReturnsOnFirstIDR(t *testing.T) {
	t.Run("immediate", func(t *testing.T) { checkVoiceReturn(t, 0) })
	t.Run("delayed", func(t *testing.T) { checkVoiceReturn(t, 200*time.Millisecond) })
}

func checkVoiceReturn(t *testing.T, wait time.Duration) {
	s, r := speaking(t)
	start := len(r.phone)
	s.sendV = false
	s.run(4 * time.Second)
	count := len(r.phone) - start
	if count < 185 || count > 188 || s.k.media.Source != "weak" || s.k.media.PhoneAudioMs == 0 {
		t.Fatalf("phone frames %d media %+v", count, s.k.media)
	}
	for i := start; i < len(r.phone); i++ {
		if r.phone[i]-r.phone[i-1] != voiceStep {
			t.Fatalf("gap or replay at %d", i)
		}
	}
	s.sendA = false
	s.run(250 * time.Millisecond)
	if s.k.media.PhoneAudioMs != 0 || r.fallback == 0 {
		t.Fatal("no fallback")
	}
	s.sendA = true
	s.run(time.Second)
	if s.k.media.PhoneAudioMs == 0 {
		t.Fatal("no audio recovery")
	}
	s.k.onQuality(qualityEvent{session: 1}, s.now)
	// Keep talking until the picture actually switches, even while waiting for the requested IDR.
	before := len(r.phone)
	s.run(wait)
	if wait > 0 && len(r.phone)-before < 9 {
		t.Fatal("lost speech waiting for the recovery IDR")
	}
	checkContinuous(t, "weak audio", s.r.a, s.r.aEnd, 0)
	splice := len(s.r.a)
	s.sendV, s.forceKF = true, true
	s.run(35 * time.Millisecond)
	if s.k.st != stateLive {
		t.Fatal("missed first IDR")
	}
	s.run(time.Second)
	if d := s.k.lastV - s.k.lastA; d > 3600 || d < -3600 {
		t.Fatalf("A/V offset %d", d)
	}
	// The first live AAC frame is on the camera clock. As in fillAudio,
	// allow a sub-frame remainder at that splice only.
	var remainder int64
	for i := splice; i < len(s.r.a); i++ {
		gap := s.r.a[i] - s.r.aEnd[i-1]
		if gap == 0 {
			continue
		}
		if gap < 0 || gap >= voiceStep || remainder != 0 || i >= splice+4 {
			t.Fatalf("audio discontinuity at %d: %d ticks", i, gap)
		}
		remainder = gap
	}
	for i := 1; i < len(r.phone); i++ {
		if r.phone[i] <= r.phone[i-1] {
			t.Fatal("repeated phone frame")
		}
	}
	t.Logf("splice remainder %.2f ms", float64(remainder)/90)
	t.Logf("%d phone frames in 4s, return A/V delta %d ticks", count, s.k.lastV-s.k.lastA)
}

func TestVoiceBoundaries(t *testing.T) {
	for _, why := range []string{"unmarked", "wrong session", "replayed", "damaged", "incompatible", "late", "future", "end", "new connection", "dropout", "stale connection", "wrong route"} {
		t.Run(why, func(t *testing.T) {
			s, r := speaking(t)
			s.run(200 * time.Millisecond)
			n := len(r.phone)
			switch why {
			case "end":
				s.k.onEndRequest(s.now, endAsk{})
			case "new connection":
				s.k.onConnected(2, s.now)
			case "dropout":
				s.k.enterSlate(s.now, "drop")
			case "stale connection":
				s.session = 0
			case "wrong route":
				s.k.media.Stream = "other"
			case "late":
				s.aOff = -45000
			case "future":
				s.aOff = 45000
			}
			s.aData = func(ts int64) []byte {
				d := taggedADTS('L', ts)
				id, stamp := int64(42), ts
				switch why {
				case "unmarked":
					return d
				case "wrong session":
					id++
				case "replayed":
					stamp = 1
				case "incompatible":
					d[3] = 0x40
				}
				b := permitFrame(d, id, stamp)
				if why == "damaged" {
					b[33] ^= 1
				}
				return b
			}
			s.run(time.Second)
			if len(r.phone) != n {
				t.Fatalf("leaked %d frames", len(r.phone)-n)
			}
		})
	}
}

func TestVoiceStripsMetadataWithoutChangingAudio(t *testing.T) {
	d := taggedADTS('L', 123)
	a, _ := untagVoice(&au{data: permitFrame(d, 42, 1)}, 42)
	if !bytes.Equal(a.data, d) {
		t.Fatal("payload changed")
	}
}

func TestVoiceReconnectRevokesPreviousSessionBeforeFirstKeyframe(t *testing.T) {
	s, r := speaking(t)
	s.run(200 * time.Millisecond)
	n := len(r.phone)
	s.session = 2
	s.sendV = false
	s.k.onConnected(2, s.now)
	s.run(300 * time.Millisecond)
	if len(r.phone) != n || s.k.media.VoiceSession != 0 {
		t.Fatal("previous grant survived reconnect")
	}
	if !s.k.lastVWall.After(s.now.Add(-50*time.Millisecond)) || s.k.lastA < s.k.lastV-5400 {
		t.Fatal("lost fallback during reconnect")
	}
}

func TestVoiceLateOptInAndFallback(t *testing.T) {
	s := newPhoneSim(t)
	s.k.installWeak(benchSlate('W', 0x64, 8))
	s.run(time.Second)
	s.k.media.VoiceSession = 42
	s.k.onQuality(qualityEvent{session: 1, weak: true}, s.now)
	s.run(time.Second)
	if s.k.media.PhoneAudioMs != 0 {
		t.Fatal("unmarked audio on weak")
	}
	s.aData = func(ts int64) []byte { return permitFrame(taggedADTS('L', ts), 42, ts) }
	s.run(time.Second)
	if s.k.media.PhoneAudioMs == 0 {
		t.Fatal("no voice after opt-in")
	}
	s.aData = nil
	s.run(80 * time.Millisecond)
	if s.k.media.PhoneAudioMs != 0 {
		t.Fatal("unmarked audio retained")
	}
	checkContinuous(t, "fallback", s.r.a, s.r.aEnd, 0)
}
