"""Decoded continuity for the harness's moving test pattern, silent dark slate and 440 Hz tone."""
import re


def decode_metrics(video_log, audio_log, offset):
    # showinfo's byte position anchors the event to keeper output without mixing VM and host clocks.
    video = [(float(t), int(pos), checksum, int(mean))
             for t, pos, checksum, mean in re.findall(
                 r"pts_time:(\S+)\s+pos:\s*(-?\d+).*?checksum:(\w+).*?mean:\[(\d+)", video_log)]
    audio = [(float(t), float(db)) for t, db in re.findall(
        r"pts_time:(\S+)\s+lavfi.astats.Overall.RMS_level=(\S+)", audio_log)]
    start = next((t for t, pos, _, _ in video if pos >= offset), None)
    if start is None or offset <= 0 or not audio:
        raise ValueError("missing decoded A/V or event marker")
    end = start + 10
    if min(video[-1][0], audio[-1][0]) < end:
        raise ValueError("incomplete ten-second observation window")
    # Require movement and two advancing, audible AAC frames. Discard isolated corrupt frames.
    moving = [b for (a, _, prev, y), (b, _, cur, z) in zip(video, video[1:])
              if min(y, z) > 65 and prev != cur and 0 < b - a < .08]
    tone = [b for (a, x), (b, y) in zip(audio, audio[1:]) if min(x, y) > -45 and 0 < b - a < .05]
    if not any(start - 25 < t < start for t in moving) or not any(start - 25 < t < start for t in tone):
        raise ValueError("no live A/V before disturbance")

    def gaps(track):
        times = [start] + [t for t in track if start < t < end] + [end]
        return round(sum(b - a for a, b in zip(times, times[1:]) if b - a > .2), 3)

    audible = [t for t in tone if t >= start]
    i = 0
    recovery = None
    for t in moving:
        if t < start:
            continue
        while i < len(audible) and audible[i] < t - .05:
            i += 1
        if i < len(audible) and audible[i] <= t + .05:
            recovery = round(max(t, audible[i]) - start, 3)
            break
    slate_entries = sum(start <= b < end and y > 65 >= z
                        for (a, _, _, y), (b, _, _, z) in zip(video, video[1:]))
    return dict(decoded_av_return_s=recovery, motion_gap_s=gaps(moving), tone_gap_s=gaps(tone),
                slate_entries=slate_entries)
