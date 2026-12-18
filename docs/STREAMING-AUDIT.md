# Fullbars 0.10.0 · IRL streaming audit

Reviewed 18 December 2026 at `819d2b8`. Scope covers the Android app, media engine, Twitch integration, SRTLA sender and Go BRB service. Priorities assume one streamer on their own hardware. This is a source review with local tests and synthetic media. No account, broadcast, deployed server or physical phone was used.

## Follow-up in the working tree

The original review below describes the pre-fix revision. Its line numbers and reproduction notes refer to that revision. All nine findings now have code changes and regression coverage. The automated checks cover specific failure paths. The [field plan](#field-validation-plan-for-one-phone) still applies.

| Findings | Changes and regression checks |
|---|---|
| 1–4 · Audience, routing and End | Freeze the audience before setup and check the destination. Commit bonded routes together and match incoming media to the session. Reject damaged End requests and keep pending retries tied to the original pairing. Tests cover late mode changes, concurrent writes, migration, stale previews and End handling. |
| 5–7 · Mute, audio and startup | Separate manual and scene mute, bound nonblocking microphone reads, recover when audio stops progressing and wait for a rendered card and fresh keyframe. Tests exercise the transition rules, simulated reads and startup gate. |
| 8–9 · Rewards and teardown | Track unsettled redemptions through cancellation and retry, and release partially started outputs in reverse order. Tests cover reward decisions and repeated cleanup with failures. |
| Performance | Skip chat-triggered logo redraws, throttle hot overlay work and limit socket backlog and routine log writes. Tests cover redraw decisions and queue pressure. Updated [simulation results](BENCHMARKS.md). |

**Local verification** — 1,183 JVM tests and 123 top-level Go tests passed, up from 1,169 and 119. The race detector, Go vet, bundled SRT tests and synthetic FFmpeg dropout check passed. Android debug assembly, release Kotlin compilation and engine instrumented test assembly succeeded. This initial pass retained 66 lint warnings. Instrumented tests were built only.

**Lint follow-up** — Debug and release Android lint now report no issues. The BRB client keeps one class-specific lint exception for QR-pinned self-signed keys, covered by handshake tests. The app targets SDK 37 and requests local network access for local devices. Two new endpoint tests bring the Android JVM total to 1,058, all passing. The debug build and release Kotlin compilation passed again. On Android 17, check Nearby devices permission denial and retry with your camera, helper and local BRB server. Run screen-off streams and helper relays past ten minutes to verify wake lock renewal and check release after End.

**Before using bonding**, follow the [server upgrade notes](../server/README.md#upgrading-an-existing-server). Back up the data directory privately, update both server components between streams, then update the phone. No deployment or phone installation was performed.

## Original decision

**I would fix the Test/Live mismatch before trusting a private rehearsal.** The most consequential failure is a preview labelled Test that can actually publish to your public Twitch channel. It still takes the final tap. If you use the BRB server, make destination changes and End reliable in the same round of work.

The transport and media paths have substantial recovery logic. The tests support confidence in packet diversion, bitrate reduction and server splicing. The largest unresolved performance question is how long your particular phone can maintain video cadence and audio sync as it heats up. A passing desktop build cannot answer that.

### What I would do on the next outing

- For a genuinely private rehearsal use a controlled local recording destination with no public forwarding, or stay in preview. Until finding 1 is fixed, leave Test/Live untouched once setup starts. If you change your mind, cancel preview and start again. The Test label alone cannot verify the route.
- For an important mobile stream start with 720p30 on an unproven route. Try 1080p30 after a comparable walk. Keep 60 fps for a configuration that has passed a long run. This is a conservative starting point, not a measured limit of your phone.
- Treat returning from Privacy as a possible unmute. For a sensitive conversation, avoid relying on a previous manual mute surviving a moderator's return to camera.
- After ending in poor coverage, verify every destination has gone offline before another setup attempt. A pending server End can disappear from the app. Avoid overlapping retries or rapid public-to-test switches.
- If your main risk is losing Wi-Fi while walking, use a tested bonded setup. Direct RTMPS has reconnect logic but cannot provide the server's continuity during a total outage.

## Evidence from this run

| Check | Result | What it establishes |
|---|---|---|
| App / engine / Twitch JVM tests | 499 / 427 / 116 passed | 1,042 tests, no skips or failures |
| SRTLA JVM tests | 127 passed | Includes loopback, failover, helper and bitrate scenarios |
| Android build | Debug APK assembled, release Kotlin compiled | No signed release install or runtime test |
| Debug and release lint | Each had 0 errors, 66 warnings | 56 per variant were UseKtx. Two wake-lock warnings and the custom trust manager deserve intentional review |
| Go 1.26 on Linux | gofmt clean, vet passed, 119 top-level tests passed under the race detector | No Go memory race reported in those tests. File operations can still conflict |
| Vendored gosrt | Root, live congestion, circular and packet tests passed | Includes the project's modified receiver |
| Real FFmpeg and ffprobe on macOS | Integration passed, 466 video frames and 728 audio packets | Synthetic 640×360 H.264/AAC, dropout, recovery and weak signal. Zero backwards audio/video, zero output overflows, zero FFmpeg restarts. Keeper filled 8 audio frames (170 ms total) and dropped 4 overlaps |
| Extra local Go probes | Two failures of expected behaviour reproduced | Direct handler calls, temporary data, fake URLs, no media sent |

No device was visible to ADB. I did not run Android instrumentation, real carrier handoffs, Linux netem, a thermal soak, DJI/USB hardware, actual Twitch ingest or a live mod session. The FFmpeg test ran faster than real time. Its duration and memory readings are unsuitable for sizing a production server. The audit does not certify security or third-party services.

## Findings in priority order

“Reproduced” means observed in an isolated test. “Code path” means the control flow is visible in source but I did not exercise it on a phone. “Risk” means timing, hardware or workload determines the outcome. Android references below are relative to the app's `ui/` or `service/` package, or to the engine package. Go files are in `server/stay-live/`.

### 1 · High · A public URL can sit behind START TEST — code path

[HomeScreen.kt](../android/app/src/main/kotlin/app/irlsupreme/ui/HomeScreen.kt#L720) lines 720–768 keeps both tabs selectable while the start button is busy. [SetupController.kt](../android/app/src/main/kotlin/app/irlsupreme/ui/SetupController.kt#L1399) lines 1399–1409 and 1455–1458 reads mutable `testMode` at different times for the URL and the flag saved by `rememberStart`. MainActivity.kt:99 passes the saved flag to the preview.

**Failure sequence.** Start a signed-in Live setup. Once the request has read false, switch to Test while Twitch or the BRB server is responding. The returned URL was prepared for public broadcast. The later flag can now be true. Confirming the apparent test can go public. The reverse order can silently send an intended broadcast to bandwidth test. The bonded key branch also separates the reads. PreviewOutput itself discards media.

**Fix and prove.** Freeze route, audience, destinations and quality before the first suspension. Pass a single immutable prepared session through service, preview and extras. Disable edits during setup or invalidate the request when edited. Use a delayed fake Twitch client and a delayed fake server to flip both ways. Assert the actual URL, preview action, persisted mode and extras always agree. Fail closed on disagreement.

### 2 · High for bonding · Concurrent setup can select the wrong output — reproduced

[control.go](../server/stay-live/control.go#L139) 139–158 and [extras.go](../server/stay-live/extras.go#L105) 105–144 check ordering and then separately write files. [pairing.go](../server/stay-live/pairing.go#L279) 279–289 uses a shared temporary filename per destination. end.go:109–119 ignores failures saving the stream ID. sink.go:53–59, 76–104 reads multiple files and loads extras again when opening.

In **200 deliberately simultaneous pairs** of distinct ordered output updates, **51** pairs left the URL and stored stream ID inconsistent, **54** pairs produced at least one HTTP 500, and **47** pairs returned two successes but kept the older URL. Categories can overlap. This stress test forces overlap. It does not estimate the chance per real stream. Even one phone can have an old request still completing after a timeout. I did not reproduce an actual misrouted broadcast.

**Fix and prove.** Serialize comparison and commit across control handlers. Use unique temporary files, propagate errors, and expose one versioned snapshot of ID, main output and extras to the keeper. Stage the two app updates until complete or send one combined request. Have the keeper use the same snapshot for comparison and opening. Test overlapping old/new requests, a failed second write and a reader between writes. A newer successful setup must never regress.

### 3 · High for bonding · A damaged End can bypass session matching — reproduced

[end.go](../server/stay-live/end.go#L70) ignores the JSON decode error. An empty or invalid name skips stale detection. In a temporary directory with a newer ID stored, a request naming an older stream but missing its final closing brace returned **HTTP 200 and queued an End**. Tested at the handler boundary. Whether any particular interrupted transport delivers that body depends on the HTTP path.

**Fix and prove.** Distinguish a deliberately empty legacy body from malformed nonempty input. Reject invalid or truncated requests without changing any state. Record the intended session with the pending request and recheck it when consumed. Serialize against setup. Exercise valid current, valid stale, malformed, empty legacy and delayed delivery cases. The current request file contains a timestamp with the reason in a separate file.

### 4 · High for bonding · A failed restart can erase an outstanding End — code path

[SetupController.kt](../android/app/src/main/kotlin/app/irlsupreme/ui/SetupController.kt#L1379) 1379–1391 increments the retry epoch, clears the pending warning and forgets the previous name before Twitch preparation or server setup succeeds. If sign-in fails or the server is still unreachable, the old server can still be showing the slate. [ServerEnd.kt](../android/app/src/main/kotlin/app/irlsupreme/service/ServerEnd.kt#L92) 92–104 stops the old retry. Home may rediscover the slate later, but the automatic action relies on the missing pending marker.

Two related reporting gaps matter here. BrbServer.kt:240–249 returns false on a stale response. StreamService.kt:587–604 and ServerEnd.kt:101 treat any nonthrowing return as confirmation. Home's manual action checks true. The retry also assumes an 11-minute horizon while entrypoint.sh:73 allows custom HOLD. Home checks slate and weak, while the server can also report live or error with extras still running.

**Fix and prove.** Keep the old ID and pending intent until acknowledged or explicitly superseded. Bind retries to the original pairing. Distinguish accepted, stale, offline and unknown in logs and UI. Resume pending work after process restart and reconcile with actual output state. Test End offline → new setup fails → network returns, including a custom hold and an extra destination.

### 5 · High for privacy · Returning to camera can undo a manual mute — code path

[LiveScreen.kt](../android/app/src/main/kotlin/app/irlsupreme/ui/LiveScreen.kt#L377) 377–391 and [StreamService.kt](../android/app/src/main/kotlin/app/irlsupreme/service/StreamService.kt#L897) 897–907 both explicitly unmute on Privacy → Live. Manual mute → Privacy → moderator !live therefore opens the mic. The code intentionally unmutes on exit, but has lost the earlier mute intent.

**Fix and prove.** Store manual and scene mute separately. A scene change should clear only its own mute. Define an explicit override if talking over the Privacy card is desired. Check actual mixed samples, caption feed and UI for every transition, including Privacy → BRB → Live and remote commands.

### 6 · High impact, frequency unknown · Audio can stop for the rest of a session — risk

[AudioPipeline.kt](../android/engine/src/main/kotlin/app/irlsupreme/engine/audio/AudioPipeline.kt#L375) 375–393, 453–465, 524–531 handles negative and repeated empty reads with reopen and silence. A read that never returns cannot reach that recovery. An unexpected exception escaping the loop marks audio failed and exits the only capture thread. Stop joins for two seconds before proceeding (256–261). I found no independent restart of that worker. The mixing clock for camera audio, effects and TTS is in this same loop.

**Fix and prove.** Track last PCM and encoded AAC progress separately using monotonic time. Have the monitor report a stalled stage, unblock and retire its owner safely, then restart with bounded backoff. Never allow two owners to feed the encoder. Inject a stuck read, an exception and USB removal. Verify timestamp continuity, visible warning, recovery and immediate subsequent start.

### 7 · Medium · Starting soon relies on a timer to hide camera frames — risk

[StreamEngine.kt](../android/engine/src/main/kotlin/app/irlsupreme/engine/StreamEngine.kt#L350) 350–388 sleeps 280 + 70 ms before switching outputs. [Compositor.kt](../android/engine/src/main/kotlin/app/irlsupreme/engine/video/Compositor.kt#L745) 745–781 starts the fade when the render thread observes the change. A delayed render can outlast the margin. The timestamp cutoff drops old preview frames, but a newly rendered blend after the cutoff could still contain camera pixels if the network connects quickly. No leak was observed in a device test.

**Fix and prove.** Cut directly to the chosen first card in preview, wait for a rendered-frame acknowledgement, then gate output on a clean keyframe for that scene. Simulate a stalled renderer and fast local receiver. Inspect every decoded startup frame against a distinctive camera pattern.

### 8 · Medium if viewer TTS is enabled · Refund and cleanup gaps — code path

- StreamService.kt:1231–1243, 1262–1316 cancels playback and refunds the waiting queue. A request already removed by `next()` and waiting for speech permission is outside the queue. Normal cancellation bypasses the failure handler. Ending while muted can strand that redemption.
- MainActivity.kt:60–79 creates and binds the service before setup is composed. StreamService.kt:107–110 marks it alive even when idle. SetupController.kt:448 and KeepGoing.kt:101–103 require it to be absent to pause an abandoned reward. Ordinary cold launch therefore skips the intended recovery.
- StreamService.kt:239–258, 644, 1168–1203 starts reward management from preview, including signed-in tests. The preview media sink is idle, but account actions can still happen.

**Fix and prove.** Use a session-owned record of unsettled redemptions. Persist pending decisions and settle each ID once, including on cancellation. Gate reward activation on a real broadcast and cleanup on actual session state. Test preview cancellation, End during the wait, process death and immediate restart with a fake reward API.

### 9 · Medium · Partial output startup and teardown can leave workers behind — risk

[BondedOutput.kt](../android/engine/src/main/kotlin/app/irlsupreme/engine/output/BondedOutput.kt#L60) 60–96 starts the sender and network callbacks before construction completes. StreamEngine.kt:365–374 returns to preview on construction failure without a completed output to close. BondedOutput.kt:308–322 performs sequential shutdown. If disconnect throws or the grace sleep is interrupted, later cleanup is skipped. The outer catch in StreamEngine.kt:436 keeps teardown moving but does not release those components individually.

**Fix and prove.** Build resources in stages with reverse-order cleanup on failure and independent shutdown guards. Fault each stage and run 50 preview/start/stop cycles. Track sockets, callback registrations, worker threads and memory after each cycle. This is a failure-path risk, not evidence of a leak during normal sessions.

## Performance and endurance

### What the simulations measured

The fresh SRTLA reports include all eight FailoverTest cases. [BENCHMARKS.md](BENCHMARKS.md) still says first-link cases are ignored. Refresh the table from this revision and keep its hardware rows explicitly unmeasured.

| Scenario | Result | Interpretation |
|---|---|---|
| First link dies, simulated RTT 80 ms | Last send at 200 ms, 19 packets into dead link, down at 4.05 s | Traffic moves before the link is formally removed |
| Last link dies, simulated RTT 160 ms | Last send at 236 ms, 18 packets, down at 4.10 s | Same results for uplink-only and two-way cuts |
| Single link drops from 6 to 2.5 Mbps | Median 750 ms to target ≤2.25 Mbps | Controller reacts quickly to a sustained drop |
| Wi-Fi disappears leaving cellular | Median 250 ms to the benchmark's safe target | Sender target change, not viewer recovery time |
| Single link improves from 2.5 to 6 Mbps | Median 19 s, 90th percentile 32.75 s to 85% of modeled sustainable rate | Picture quality may stay soft after coverage returns |
| Steady three-link bond | Median run's 95th-percentile queue 83 ms, mean target about 76% of modeled sustainable rate | A conservative tradeoff that needs real route data before tuning |

The bitrate benchmark uses 20 seeds per scenario. Source and thresholds are in [AbrBenchTest.kt](../srtla-kt/src/test/kotlin/srtlakt/AbrBenchTest.kt). I would leave the controller alone until a paired field run shows slow quality recovery without meaningful packet loss. Measure time to clean picture independently from link registration, bitrate target and keyframe arrival.

### Biggest plausible phone-side saving

[OverlayComposer.kt](../android/app/src/main/kotlin/app/irlsupreme/service/OverlayComposer.kt#L64) allocates a full-size bitmap on each nonempty redraw. StreamService.kt:1514–1559 keys redraw on chat IDs and emote version even when only a static logo is visible. At normal 300 ms spacing a busy feed can trigger about 3.3 redraws/s. Compositor.kt:78 and 720–736 replaces old pending bitmaps and throttles hot uploads, so the producer can still spend CPU and memory bandwidth on discarded frames.

| Preset | One 4-byte/pixel overlay | Approximate allocation at 3.3 redraws/s | Nominal video payload per hour |
|---|---:|---:|---:|
| 1080p at 6 Mbps | 7.91 MiB | 26.4 MiB/s | 2.70 GB |
| 720p at 3.5 Mbps | 3.52 MiB | 11.7 MiB/s | 1.58 GB |

These are calculations, not measured heap growth or carrier billing. Audio, network overhead, resends and adaptive rate changes alter data usage. Bonding divides traffic across links. The whole payload is not necessarily cellular. A quiet unchanged overlay skips drawing.

**First optimization.** Ignore chat and emote changes when no visible layer uses them. Coalesce work before rasterization when hot. Compare no overlay, logo only and active chat with identical scripted messages. Count bitmaps produced, replaced and uploaded plus render time and garbage collection. Consider smaller textures only if that first change leaves meaningful cost.

**Secondary checks.** TwitchChatClient.kt:480 and TipsClient.kt:143 use unlimited WebSocket queues. Measure peak backlog and oldest event age during a busy chat or slow consumer. Bound ordinary chat separately from moderation and reward events. SessionLog.kt:50, 155–156 uses a single writer and keeps five files with a roughly 5 MB per-file limit. Watch pending writes during storage pressure. These are lower priorities for a personal channel.

## Strengths worth keeping

- PreviewOutput discards media. Direct RTMP measures backlog, waits for keyframes, flushes deep queues and checks for a stalled send. The bonded path requests keyframes after recovery.
- The compositor isolates frame failures and rebuilds failed encoders. The engine uses thermal status and forecasts, can reduce preview work and pauses captions under heat. Preserve those controls while measuring.
- The keeper separates output writes from the media loop, uses bounded FFmpeg queues and resumes at keyframes. The FFmpeg test exercises real decoding through switches. Keep the original timestamp and splice tests alongside any new control tests.
- SecretStore uses Android Keystore-backed encryption. BrbServer.kt:296–305 compares the paired public-key digest, so the custom trust-manager lint warning alone does not show unconditional trust. Keep pairing links and exported session logs private. Session logs have redaction, but device and connection details still identify a session.
- The app already has useful session diagnostics, including heat, audio and connection events. Add a nonsecret per-session identifier shared by phone and keeper, monotonically timed transitions, last video/AAC progress and positive confirmation of active destinations. Distinguish phone connected, server receiving and destination publishing.

## Field validation plan for one phone

Use the phone, case, battery pack, camera and mic you actually carry. Use controlled nonpublic sinks and synthetic audio until the routing and mute checks pass. Save the phone session log, keeper events and received recording together. Compare the same route and brightness each time. The following are proposed acceptance criteria, not results.

| Order | Exercise | Pass condition |
|---|---|---|
| 1 | Delay setup, change audience in both directions, cancel preview, switch public/test equivalents using two local sinks | No media before confirmation. First frame and every destination match the confirmed session. Zero unexpected forwarding |
| 2 | Manual mute, Privacy, moderator return, scene changes, captions and TTS, then End | No unintended voice or captions. No outstanding reward after cancellation. No camera pixels on card-only start |
| 3 | Remove Wi-Fi, then all links for 5, 30 and 120 s. Repeat with a helper if used | With a viable surviving link the downstream session stays up. With none the server shows its slate, then returns on a clean keyframe. Record viewer-visible gaps and recovery delay |
| 4 | End offline, kill and reopen app, fail a second setup, reconnect, then begin a new session | Old output ends or remains visibly unconfirmed. No stale End terminates the next stream. Verify extras independently |
| 5 | Run 60–90 min at 720p30, then repeat at 1080p30. Include screen off, pocket mode, charging and a busy overlay segment | No crash, silent audio death or manual recovery. Compare battery %/h, temperature, thermal rung time, missed frames, AAC gaps, memory trend and bitrate by 10-minute window |
| 6 | Clap or flash at start, every 15 min and after each handoff. Unplug USB, interrupt Pocket Wi-Fi, restore each source | Use [tools/avsync](../tools/avsync) on the received file. Aim for absolute offset under 100 ms and no accumulating drift. Check the fallback picture is acceptable and the mic source is clear |

Run the existing Android engine instrumentation described in [BENCHMARKS.md](BENCHMARKS.md) before the soak. For server sizing, repeat at real time with your normal extra outputs and one deliberately slow local sink. Track queue peaks, drops, RSS, CPU and FFmpeg restarts. Require the healthy output to remain decodable.

## Reproduction notes

- Android used Android Studio's JDK, the installed SDK and offline Gradle with rerun tasks. Tasks matched the app CI workflow for all three debug unit suites, debug assembly, release Kotlin compilation and both lint variants. Reports are under each module's `build/test-results` and `app/build/reports`.
- In `srtla-kt` run `./gradlew --offline --rerun-tasks test`. Read `build/bench/abr.json` and the FailoverTest XML standard output.
- In `server/stay-live` run `gofmt -l .`, `go vet ./...` and `go test -count=1 -race -v ./...`. In `third_party/gosrt` run `go test -count=1 . ./congestion/... ./circular/... ./packet/...`. For integration use `go test -count=1 -tags integration -run Integration -v .` with FFmpeg and ffprobe. This run cross-compiled the integration test in Go 1.26 for macOS arm64 and executed it locally.
- The additional probes ran in a disposable Go source copy. For finding 2 use one temporary control directory. For each i from 0 through 199 release two goroutines from one barrier, each calling putOutput with httptest recorders. Use IDs formed by appending `-session` to 10000 + 2i and 10001 + 2i, and matching URLs under `rtmps://example.invalid/`. Wait for both before reading currentOutput and readStreamID. Compare the URL suffix with the ID and, on two successes, the newer request. Counts vary with scheduling. For finding 3 store `zzz-current`, invoke the End handler with the incomplete body `{"stream":"aaa-older"`, then check takeEndRequest. Expected rejection with no pending request.
- No production code, settings or tracked tests were changed. The highest-value regression additions are the two handler checks above and an Android delayed-setup test that compares the label with the actual output.
