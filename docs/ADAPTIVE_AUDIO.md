# Adaptive voice quality and connection health

## Scope

This feature improves the direct, authenticated two-phone session only. It does not add a relay, mesh, account, cloud service, external endpoint, new radio permission, or protocol-version change.

## Measurements

HamSeda derives a smoothed quality estimate from measurements already available inside the session:

- **Round-trip time (RTT):** monotonic timestamp echoed in the existing authenticated v5 PING/PONG exchange. Both phones return the exact 8-byte payload; no wall-clock synchronization is required.
- **Receive jitter estimate:** variation from the expected 20 ms audio-frame arrival cadence during a continuous speech burst. Inter-burst silence is excluded.
- **Outbound pressure:** frame age in the bounded sender queue, transport write duration, and new freshness drops over each 50-frame observation window.
- **Playback health:** cumulative Android AudioTrack underruns, reported relative to the active track's initial counter.

The quality label is a smoothed operational estimate, not a radio-signal meter. Wi-Fi Direct and Bluetooth are stream transports, so the app does not claim to measure an IP-style packet-loss percentage from them. The percentage passed to Opus is an **encoder expected-loss hint**, not a measured loss report.

## Adaptation policy

Transmit and receive adaptation are intentionally independent:

- **TX Opus encoder:** each phone adapts only its own uplink. Authenticated RTT/RTT variation and local outbound queue age, transport write duration, and freshness drops control bitrate and the Opus expected-loss hint. The native encoder remains alive; libopus controls are changed in place between frames. It is not recreated, its prediction state is not reset, and the peer's decoder is not modified.
- **RX jitter buffer:** incoming 20 ms frame cadence and local AudioTrack underruns control the receive-side buffering. Poor incoming speech does not, by itself, lower this phone's unrelated transmit bitrate.

| TX profile | Opus target | Opus expected-loss hint |
|---|---:|---:|
| Healthy | 32 kbps | 15% |
| Moderate pressure | 24 kbps | 22% |
| Severe pressure | 16 kbps | 35% |

| RX profile | Jitter prime | Gap wait |
|---|---:|---:|
| Healthy | 3 frames | 40 ms |
| Moderate pressure | 4 frames | 60 ms |
| Severe pressure | 5 frames | 80 ms |

The app keeps the existing voice application, mono 48 kHz / 20 ms framing, DTX, and in-band FEC. More conservative profiles are applied immediately when the corresponding directional metrics degrade. Recovery is deliberately slower: after multiple healthy observation windows and a cooldown, bitrate rises in 4 kbps steps, while receive buffering relaxes one stage at a time.

Jitter tuning is bounded and updates the existing queue in place. It does not clear pending packets or reset sequence state. The maximum adaptive gap wait is capped at 120 ms.

## UI

During an active call, the Home screen displays the quality estimate, measured RTT, and receive-jitter estimate. Metrics are smoothed and UI publication is throttled so the app does not recompose at the 20 ms audio-frame rate.

## Limits and validation

- Current thresholds are conservative engineering heuristics, not universal RF limits. Real-world tuning requires a representative set of Android 8–17 phones and both supported radio paths.
- An RTT sample includes application scheduling, encryption/framing and transport behaviour, not just the radio medium.
- Audio-frame arrival jitter includes transport and Android scheduling. It is not a direct PHY-layer measurement.
- AudioTrack underrun counters are device/track dependent and are used as corroborating evidence, not as the only quality input.
- The current automated suite can verify controller decisions, queue tuning, JNI/Opus operation on an Android test runtime, and app compilation. It cannot certify range, mouth-to-ear latency, subjective speech intelligibility, OEM audio routing, or radio performance on physical devices.
- Before claiming field performance, run repeatable two-phone tests on Android 8/9/10 and current Android releases, over Wi-Fi Direct and Bluetooth, including screen-off/background, obstacles, reconnects, and congested environments. Record device models, OS versions, radio path, distances/environment, RTT, observed queue drops, underruns, and subjective intelligibility.
