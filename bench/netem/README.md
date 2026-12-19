# Bonding netem bench

The sender (`srtla-kt` CLI, built from this repo) against real SRTLA receivers over three links shaped with
`tc netem`, all in local Docker containers. One run is one scenario:

```sh
bench/netem/run.sh belabox aggregate 60                         # fixed-bitrate x264 source
SOURCE=synth ABR=balanced SEED=2 bench/netem/run.sh staylive stepdown 90   # the app's closed loop
python3 bench/netem/report.py results/*/result.json             # medians over several runs
```

Each run leaves `results/<run id>/` (git-ignored) with the raw logs, `verify.txt` and `result.json`; `verify.py`
explains every number. `run.sh` lists the scenarios and settings at the top. The on-demand GitHub job
(`.github/workflows/netem.yml`) runs every scenario with several seeds and compares the medians with
`bench/baseline.json`; see [docs/BENCHMARKS.md](../../docs/BENCHMARKS.md).

The receivers (BELABOX, irlserver and OpenIRL `srtla_rec`, GPL/AGPL) and the reference senders are built unmodified
from pinned commits inside containers and only ever run as separate test counterparts; none of their code is in
this repository.

### Receiver feedback and decoded continuity

Use `SOURCE=synth ABR=balanced FEEDBACK=shadow` or `FEEDBACK=active` with Stay-live.
Both modes read cumulative, session-scoped receiver counters every two seconds from a shared
file. Shadow records proposals. Active can also hold an increase or cut bitrate. The default
`FEEDBACK=off` keeps the original harness path. The CLI exercises the shared Android controller,
but bypasses HTTPS, phone power management and the app's live-picture confirmation gate.

For paired tests with decoded media, run from the repository root. Use a fresh results file
for each code revision. The command resumes completed rows from the file and alternates order.

```sh
python3 -B bench/netem/paired.py bench/netem/results/local-pairs.jsonl --pairs 30
python3 -B bench/netem/paired.py bench/netem/results/local-pairs.jsonl --report-only
```

Each seed runs a 6 to 2.5 Mbps capacity drop and a 15-second blackout in each mode.
`RANDOM_TIMING=1` varies disturbance timing relative to keyframes. The same seed matches
the requested timing, while kernel scheduling and packet order can still vary.
`MEDIA=1` replaces part of the existing synthetic packet budget with a 600 kbps
constant-rate MPEG-TS fixture (moving 360p picture and 440 Hz audio). The remaining
padding follows ABR. This isolates delivery changes but cannot measure the visual
quality of an encoder changing bitrate.

The harness saves the keeper's output byte offset at the capacity drop or link restoration.
FFmpeg decodes the recording. The first video frame at or beyond that offset anchors
the next ten seconds of output. Motion and tone gaps count intervals longer than 200 ms
between moving test frames or audible audio frames, including time on the silent slate.
Return requires two changing, bright frames and two audible AAC frames with advancing
timestamps, within 50 ms of each other. Missing returns count as infinite in the report.
These are estimates on the keeper output clock. They exclude player buffering, actual
microphone content, and Twitch delivery. The slate count uses bright-to-dark transitions
in this particular fixture. Never use these thresholds to classify ordinary streams.
