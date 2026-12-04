# srtla-kt

A permissively licensed (Apache-2.0) **SRTLA sender** for the JVM and Android. It bonds one SRT stream across several network links (cellular, Wi‑Fi, Ethernet, helper phones), and it is wire-compatible with `srtla_rec` and the hosted SRTLA relays. It also has a bitrate controller for the encoder feeding it, and both sides of Moblink, the protocol that lets another phone lend its mobile data as one more link.

```
libsrt (SRT caller) ──UDP──▶ SrtlaSender (localhost) ──▶ link A ─┐
                                                      ──▶ link B ─┼──▶ srtla_rec ──▶ SRT listener
                                                      ──▶ link C ─┘
```

## Design
- **`SrtlaCore`: an I/O-free state machine with no clock of its own.** It handles registration (REG1/REG2/REG3, NGP/ERR/NAK), per-link congestion windows, scheduling (see below), SRT ACK/NAK bookkeeping, keepalive RTT, and de-duplication of receiver control packets. All of it is deterministic and unit-tested.
- **`SrtlaSender`: a thin NIO layer**, with one selector thread and thread-safe `addLink` / `removeLink` / `stats`.
  - On Android, pass a `channelFactory` that calls `network.bindSocket(channel.socket())` so each link really leaves through its own `Network`.
- **Liveness is proof of delivery.** A link stays alive only while the receiver confirms it hears that link's uplink: a keepalive echo, an SRTLA ACK for a packet this link sent, or REG3. Plain inbound traffic doesn't count. Receivers send SRT ACKs down every link, so a link whose uplink is dead but whose downlink still works would otherwise look healthy forever.
- **Scheduling.** Each packet goes to the connected link with the best `window / (inFlight + 1)` score, within limits that keep a weak link from hiding a queue: a cap on each link's packets in flight (about twice its bandwidth-delay product), priority classes (`LinkPriority`: a lower class is spilled into only when the class above is full, behind or silent, and otherwise gets a trickle to keep its estimates fresh), a check that the link's delay fits the SRT latency, and retransmissions steered to the fastest link with room.
- **Extended keepalives** (38 bytes) carry per-link telemetry. Receivers that don't understand them still read the standard 10-byte prefix.

## What else is in here
- **`srtlakt.abr.BitrateController`**: a delay-based controller that turns the sender's stats into a bitrate for the encoder, with three presets (`DelayPreset`: fast, balanced, rock solid). Clock-free and unit-tested like the core.
- **`srtlakt.moblink`**: Moblink, as spoken by Moblin and moblink-rust. `MoblinkStreamer` is the streaming phone's side (accepts helpers, checks their password, asks each for a tunnel that becomes a bonding link); `MoblinkRelay` is the helper's side (forwards UDP between the streamer and the server over its own mobile data). `WebSocket` is the small RFC 6455 implementation they share. The streamer's port is open to the local network, so what a peer can do before giving the password is bounded.

## Usage
```kotlin
val sender = SrtlaSender(InetSocketAddress("127.0.0.1", 0)).start()
sender.addLink("cellular", relay) { DatagramChannel.open().also { cellNetwork.bindSocket(it.socket()) } }
sender.addLink("wifi", relay) { DatagramChannel.open().also { wifiNetwork.bindSocket(it.socket()) } }
// point libsrt's caller at 127.0.0.1:${sender.localPort}
val stats = sender.stats // per-link phase, window, in-flight, RTT, kbps, NAKs
```

## Build and test
Needs a JDK 17 or newer (CI uses 21; Android Studio's bundled JDK works).
```bash
./gradlew test               # unit tests, the bonding lab, and real-UDP loopback tests with an in-process fake receiver
./gradlew :cli:installDist   # desktop CLI for testing against a real srtla_rec
```

The CLI (`cli/build/install/srtla-send-kt/bin/srtla-send-kt`) bonds a local SRT caller over the links you name (`--link LABEL=LOCAL_IP@HOST:PORT`, repeatable), can stand in for the encoder (`--synth`, with `--abr fast|balanced|rock` to drive it with the bitrate controller), and with `moblink-relay` as its first argument runs a helper on a computer (`moblink-relay --streamer HOST[:PORT] --password-file FILE [--name NAME]`; the password is read from a file so it stays out of the process list). The network bench that uses it is in [`../bench/netem`](../bench/netem).

## Provenance (read before contributing)
This library is Apache-2.0 and must stay free of GPL/AGPL code.
- **Protocol constants and behaviour** were taken from the public protocol description and cross-checked against **irlserver/srtla_send** (MIT, © 2025 Thomas Lekanger). See [NOTICE](NOTICE).
- **No code from BELABOX srtla, OpenIRL, irlserver/srtla (receiver), CERALIVE, Brix, LifeStreamer or Bond Bunny** (all GPL/AGPL) may be copied here. Those projects may only be run, unmodified, as test counterparts.
