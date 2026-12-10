# Main Branch Baseline Audit and Two-Device Validation

> **Historical report warning (updated 2026-12-06):** this document records observations from an earlier source snapshot, not a current-version audit. The reviewed snapshot is `80463e4e6ec095707d0d9de935b20f5668a6a3b9`, with app `1.1` / `versionCode=2` / wire protocol v3. When this report was prepared, the then-current source was app `1.2` / `versionCode=3` / wire protocol v5; the current source has since advanced to wire protocol v7. See [`BUILD_METADATA.md`](BUILD_METADATA.md) for current build and protocol values. Do not attribute this report's device logs or outcomes to the current build unless tests are repeated against that build.

**Status at the time of review (2026-10-15):** two physical-device log batches received. The earlier Wi-Fi Direct reconnect failures did not recur in the second batch; Bluetooth outbound-queue drops remain. Audio timing diagnostics have now been added to main; the exact diagnostic build still needs device validation. Formal 10-attempt baseline remains incomplete.  
**Branch reviewed:** `main`  
**Source snapshot at review start:** `80463e4e6ec095707d0d9de935b20f5668a6a3b9`  
**App version in reviewed snapshot:** `1.1` (`versionCode=2`)  
**Wire protocol in reviewed snapshot:** v3  
**Purpose:** make the first validation milestone reproducible and prevent build success from being mistaken for real-radio/audio validation.

> This document does not claim that two-device tests were performed. A repository/CI review cannot verify OEM radio behavior, microphone capture, audio routing, audible quality, range, or end-to-end latency. Fill in the result tables only after running the APK on physical devices.

## 1. Review summary

### Confirmed in the reviewed historical snapshot

- The app has separate Wi-Fi Direct and Bluetooth Classic transports and a shared length-prefixed frame layer.
- The session layer implements ephemeral P-256 ECDH, HKDF-SHA-256, AES-GCM-protected session traffic, transcript-bound key confirmation, six-digit short-authentication-string confirmation, replay protection, half-duplex floor control, liveness checks, and bounded handshake/SAS deadlines.
- The audio path uses 48 kHz mono PCM internally and native libopus; the playback path uses a jitter buffer, bounded frame queues, and packet-loss concealment.
- Logging is intended for diagnostics and the security documentation states that keys, audio content, and pairing material are not logged. Inspect the actual log bundle before sharing it anyway.
- Unit-test coverage includes protocol/frame validation, cryptographic primitives, replay behavior, handshake/session transitions, queue bounds, jitter buffering, settings, and audio routing. An Android instrumented test exists for loading and exercising native Opus.
- GitHub Actions runs unit tests, Android lint, and a debug APK build on pushes. Pull requests also execute Android instrumentation tests on an API 35 emulator. The workflow checks the packaged native JNI library for the configured ABIs and ELF page alignment; it does not validate radio behavior between two physical phones.

### Validation gaps found

1. **No physical-device evidence is recorded in CI.** The workflow runs instrumentation tests on an API 35 emulator, but it does not connect two real phones. It cannot establish whether Wi-Fi Direct discovery, Bluetooth RFCOMM, audio focus, OEM routing, or screen-off operation works on a particular device pair.
2. **No completed device baseline report is present.** The existing test plan describes manual tests, but a versioned result sheet with device/build identity, repeat counts, observations, and disposition is needed to compare builds without relying on memory.
3. **Audio performance still requires measurement.** Source diagnostics include initialization information and jitter counters, but CI does not measure mouth-to-ear latency or subjective intelligibility. Do not infer those measurements from codec settings, buffer configuration, or a successful build.
4. **Radio range is not a source-code-only property.** Record distances, environment, line of sight, interruptions, and recovery behavior. Do not claim a range improvement without comparable device measurements.
5. **The security document explicitly says there has not been an independent security audit.** Existing automated tests are valuable evidence, but must not be presented as independent certification.

These are evidence/validation gaps; they are not by themselves proof that the implementation is defective. The source review does not justify blind changes to transport timing, codec parameters, or jitter-buffer thresholds before a baseline is collected.

## 2. Build identity — mandatory for every run

1. Select a **successful** GitHub Actions run for the exact commit being tested:
   [HamSeda Actions](https://github.com/HeroRoseFlower-DEV/HamSeda/actions).
2. Download `HamSeda-debug-apk` and keep `app-debug.apk` with its `.sha256` file.
3. Verify the APK hash on a trusted computer before installing. On a shell with `sha256sum`:
   ```sh
   sha256sum -c app-debug.apk.sha256
   ```
   Run the command from the directory containing the APK and checksum file; if the checksum file uses a different filename, adjust the path or inspect the recorded hash explicitly.
4. Install the **same APK bytes** on both phones. Record the workflow run URL, source commit SHA, APK SHA-256, app version, and protocol version. Do not mix builds in one test pair.
5. Disable mobile data and avoid any Wi-Fi access point/internet route during offline tests. Keep Wi-Fi enabled for Wi-Fi Direct and Bluetooth enabled for Bluetooth Classic. Do not assume airplane mode behaves identically on every OEM; record which radios were manually re-enabled.

## 3. Test environment record

Complete one copy of this section for every device pair.

| Field | Phone A | Phone B |
|---|---|---|
| Manufacturer / model | NOT RECORDED | NOT RECORDED |
| Android version / API level | NOT RECORDED | NOT RECORDED |
| Security patch date | NOT RECORDED | NOT RECORDED |
| App version / versionCode | NOT RECORDED | NOT RECORDED |
| Source commit SHA | NOT RECORDED | NOT RECORDED |
| APK SHA-256 | NOT RECORDED | NOT RECORDED |
| Battery saver / vendor app autostart policy | NOT RECORDED | NOT RECORDED |
| Available audio outputs tested | NOT RECORDED | NOT RECORDED |
| Wi-Fi / Bluetooth firmware notes, if exposed | NOT RECORDED | NOT RECORDED |

**Initial execution status:** Superseded by the first user-supplied device logs in Section 9. Exact APK identity and formal repeat counts are still not recorded.

## 4. Test procedure and release gates

Use a fresh app process before each independent connection attempt. Alternate which phone initiates the connection. For each row, record PASS, FAIL, BLOCKED, or NOT RUN; include the corresponding sanitized log excerpt and a short observation.

### A. Start-up, permission, and discovery

| ID | Procedure | Pass criteria | Result |
|---|---|---|---|
| A1 | Cold-launch the app on each phone. | No crash; startup screen reaches a usable state. | NOT RUN |
| A2 | Grant required permissions on first launch. | Only expected system permission prompts appear; discovery screen explains any remaining blocker. | NOT RUN |
| A3 | Deny a required permission, then retry or open system settings and grant it. | Clear recovery path; no crash or endless prompt loop. | NOT RUN |
| A4 | Test Wi-Fi Direct with system Location Mode both enabled and disabled where relevant to that Android version. | The app reports the actual blocker accurately; no false claim that discovery started. | NOT RUN |
| A5 | Test Bluetooth discovery and the explicit incoming-listen/discoverability flow. | Candidate phone appears; ordinary audio accessories are not presented as phone peers. | NOT RUN |

### B. Connection and authenticated session

Run **10 attempts per transport per device pair**, alternating the initiator (Phone A then Phone B). Preserve failed attempts as well as successful ones.

| ID | Procedure | Pass criteria | Result |
|---|---|---|---|
| B1 | Connect using Wi-Fi Direct only. | Discovery, socket connection, protocol handshake, SAS display, and mutual confirmation complete without a stuck state. | NOT RUN |
| B2 | Repeat using Bluetooth Classic only. | RFCOMM connection and the same authenticated session process complete. | NOT RUN |
| B3 | Compare the six-digit SAS values, then confirm on both phones. | Audio remains unavailable until both users confirm the same displayed code. | NOT RUN |
| B4 | Select “codes differ” on one phone. | Session aborts; neither phone transmits or plays session audio. | NOT RUN |
| B5 | Stop/leave during discovery, connection, handshake, and SAS confirmation. | The old attempt does not resurrect later; UI and transport return to a usable state. | NOT RUN |
| B6 | Repeat connection after a successful session has ended. | Fresh handshake and SAS flow; no stale session keys or prior floor state are reused. | NOT RUN |

**Gate:** for a release candidate, target 10/10 successful baseline connections for each transport on each claimed-supported device pair. If any attempt fails, do not hide it: record the failure stage, error reason, retry outcome, and whether a known OEM limitation explains it.

### C. Voice and audio route

For each transport, perform five PTT transmissions in each direction, first with the phones close together and then at a recorded distance.

| ID | Procedure | Pass criteria | Result |
|---|---|---|---|
| C1 | Hold PTT and speak for 10 seconds, then release. Repeat five times in each direction. | Correct direction, intelligible speech, no stuck microphone, and PTT release stops capture promptly. | NOT RUN |
| C2 | While one side owns the floor, press PTT on the other. | The second side is denied/busy; the first side retains the floor. | NOT RUN |
| C3 | Switch between speaker and any available earpiece/wired/Bluetooth audio route during a session. | The route state matches audible output; no crash, runaway volume, or permanently wrong route after teardown. | NOT RUN |
| C4 | Attach and remove a wired headset during a session, if supported by the device. | Route changes are handled without a crash or stuck playback. | NOT RUN |
| C5 | Trigger audio focus loss (for example, a real incoming cellular call where possible). | Transmission stops safely and the session/audio route recovers or ends cleanly. | NOT RUN |
| C6 | Listen for clipping, robotic artifacts, gaps, echoes, excessive noise, and delayed/replayed old speech. | Each issue is described and tied to transport/device/route; do not mark audio “good” from connectivity alone. | NOT RUN |

For an initial, comparable listening test, use the same short speech passage and speaker distance, record the output route and volume, and compare both APKs on the same hardware. A successful Opus encode/decode unit test is not evidence of good microphone input or audible playback on an OEM device.

### D. Background, interruptions, and cleanup

| ID | Procedure | Pass criteria | Result |
|---|---|---|---|
| D1 | Maintain a 5-minute session with the screen locked. | Voice continues; foreground-service notification remains; no unexplained disconnect. | NOT RUN |
| D2 | Keep a 10-minute session active on each transport. | No crash, runaway queue delay, stuck PTT, or unrecoverable loss of the session. Record battery/thermal observations. | NOT RUN |
| D3 | Disable the active radio during speech, then restore it. | Both sides leave the stale session safely; rejoin requires a new authenticated session. Record whether manual restart is needed. | NOT RUN |
| D4 | Stop via the UI and via the foreground notification. | Microphone, sockets, wake lock, audio focus/effects, and foreground notification are released. | NOT RUN |
| D5 | Background/foreground the app and rotate the screen where applicable. | Session state remains coherent; the UI does not show a false active session after teardown. | NOT RUN |

### E. Range and repeatability

Do this only after A–D pass. For both transports, test at measured distances (for example: 1 m, 5 m, and 10 m where safe and practical), recording indoor/outdoor, walls, line of sight, other nearby radios, and orientation. Repeat each distance three times. Do not compare tests done in materially different environments as if they were a controlled experiment.

Record: connection success, time to establish, audible gaps, disconnects, recovery behavior, approximate distance, and device orientation. Range numbers must describe the tested pair and environment, not a universal HamSeda capability.

## 5. Capturing diagnostics safely

- Export the app's diagnostic log immediately after an attempt and associate it with the run ID, transport, and test ID (for example `B2-Attempt-03`).
- Keep the original private. Before posting anything publicly, inspect and sanitize it again; do not rely solely on automatic redaction.
- Never share APK signing secrets, keystores, private keys, session keys, audio recordings of private conversations, SAS codes from a real session, or unredacted device identifiers.
- Record exact local time and both phones' displayed app/transport states around the failure.
- Do not enable additional logging of audio contents, crypto key material, or full packet payloads to diagnose latency.

## 6. Performance measurements

Do not invent values where no reliable measurement exists. Record each measurement along with method, device pair, transport, audio route, and repetitions.

| Measurement | Method | Result |
|---|---|---|
| Discovery duration | Stopwatch from tapping Scan/Wait to the peer being selectable; 10 attempts. | NOT MEASURED |
| Connection + handshake duration | Stopwatch/log timestamps from connect action to SAS screen; 10 attempts. | NOT MEASURED |
| SAS confirmation to first audible output | Synchronized stopwatch/video/audio recording or a repeatable external measurement setup. | NOT MEASURED |
| Mouth-to-ear latency | A repeatable acoustic method with known recording frame rate/sample rate; state uncertainty. | NOT MEASURED |
| Audio gaps / late speech | Count perceived interruptions in a fixed speech passage and correlate with sanitized jitter diagnostics. | NOT MEASURED |
| Reconnect duration | Time from restoring the radio to a usable, newly authenticated session. | NOT MEASURED |
| Battery/thermal behavior | Record start/end battery level and device thermal state during a fixed 10-minute run. | NOT MEASURED |

**Important distinction:** a network ping/round-trip measurement, if later added, is not the same as mouth-to-ear audio latency. Do not use one as a substitute for the other.

## 7. Final result sheet

Duplicate this block per device pair and software build.

- Build workflow URL:
- Source commit SHA:
- APK SHA-256:
- Device pair:
- Date/time and test operator:
- Transports tested:
- Passed / failed / blocked / not-run case IDs:
- Successful connections / attempts, per transport:
- Crashes or ANRs:
- Worst observed audio issue:
- Measured discovery and connection times:
- Measured mouth-to-ear latency and method:
- Range conditions and results:
- Sanitized diagnostic-log references:
- Known OEM-specific behavior:
- Release recommendation: **NOT DECIDED — await actual results**

## 8. Exit criteria for Priority 1

Priority 1 is complete only when:

1. Both named physical phones and their Android versions are recorded.
2. The exact tested APK is tied to a successful CI workflow, commit SHA, and checksum.
3. The Wi-Fi Direct and Bluetooth test cases have explicit outcomes and failure evidence.
4. Voice, SAS mismatch, permission recovery, interruption, screen-off, and teardown tests have been run.
5. At least one comparable audio-performance baseline is recorded for each transport; any missing measurement remains explicitly marked missing.
6. All failed cases have a disposition (fixed and retested, known limitation, or release-blocking).
7. The report is updated with observed facts only. Never change NOT RUN to PASS based on source inspection or CI compilation alone.


## 9. First physical-device run — user-supplied logs

**Evidence received:** two device logs pasted into the conversation. These are observations from that run, not a statement that all release-gate tests passed.

### Device/build identity available

| Field | Phone A (user's phone) | Phone B |
|---|---|---|
| Android API level from log | API 36 | API 27 |
| App version / versionCode | NOT PROVIDED | NOT PROVIDED |
| Source commit SHA used to build APK | NOT PROVIDED | NOT PROVIDED |
| APK SHA-256 | NOT PROVIDED | NOT PROVIDED |
| Manufacturer / model | NOT encoded in the supplied excerpt | NOT encoded in the supplied excerpt |

The absence of the APK identity means these results cannot yet be attributed conclusively to the exact post-fix main build.

### Observed results

| Test area | Observed evidence | Assessment |
|---|---|---|
| First Wi-Fi Direct session | Both devices establish P2P sockets, complete protocol v3 HELLO/key exchange, and log `session established (codec=0)`. | **PASS once** for establishing a session; audio intelligibility and performance were not measured objectively. |
| First Bluetooth Classic session | RFCOMM socket establishes on both sides and both log `session established (codec=0)`. | **PASS once** for establishing a session; not a 10-attempt baseline. |
| Audio route / playback | Phone A logs `performanceMode=0, bufferFrames=3072`; Phone B logs `performanceMode=0, bufferFrames=3848`, at 48 kHz. | Output mode is normal rather than low-latency. Nominal configured buffer durations are ~64 ms and ~80 ms respectively; these are not mouth-to-ear latency measurements. |
| Bluetooth transmit queue | Phone B reports `realtime audio freshness drops=50, pendingAudio=6, pendingMessages=7` during the Bluetooth session. | **Needs investigation.** At least 50 audio frames were dropped by the freshness policy by the time this cumulative diagnostic fired. The log does not isolate whether the bottleneck is codec work, scheduling, or RFCOMM backpressure. |
| Wi-Fi Direct reconnect — handshake | Phone A logs `received frame type=2 before HELLO`; type 2 is KEY_EXCHANGE. Phone B logs an incoming HELLO and starts its own handshake within a few milliseconds. | **FAIL observed.** Strongly consistent with concurrent handshake startup/inbound-frame processing allowing KEY_EXCHANGE to be queued ahead of the local HELLO. A serialization fix and stress regression test were committed to main. |
| Wi-Fi Direct reconnect — owner listener | Phone A later logs `BindException: bind failed: EADDRINUSE` on the fixed P2P TCP port 8988. | **FAIL observed.** The listener failed to bind. The code now enables address reuse only on the specific P2P interface, keeps a reference available for teardown before binding, and retries transient bind contention within a short bounded window. |
| Wi-Fi Direct reconnect — client side | Phone B logs repeated connection attempts and finally a timeout connecting to the group-owner address on port 8988. | **FAIL observed.** This is consistent with no listener becoming available on the owner during that attempt; it may be the downstream consequence of the owner-side bind failure. |
| Session cleanup | Both devices log session teardown and release of the partial CPU wake lock. | **Observed on these paths.** Separate background, interruption, and long-duration cleanup cases remain untested. |

### Important interpretation notes

- The first Wi-Fi Direct and Bluetooth sessions did establish. The failures occurred on later Wi-Fi Direct reconnection attempts; they should not be reported as if the transports never worked.
- The repeated `capture initialized` messages align with multiple capture-start events (for example, separate PTT transmissions) and are not alone proof of a leak. Correlate them with actual PTT press/release events and verify no microphone remains active after release.
- The reported audio queue drop count is cumulative. It is useful evidence of congestion but does not directly measure loss on the radio, end-to-end delay, or speech intelligibility.
- The `performanceMode=0` log proves the created AudioTrack is not reporting Android's low-latency mode. The configured buffers are comparatively large, but we should not reduce them blindly: the native output rate differs on some devices and must be measured before choosing a safe buffering/resampling strategy.
- The API 27 device uses the legacy Wi-Fi Direct discovery fallback; results on this pair should not be generalized to all supported Android versions.

### Targeted main-branch fixes following these logs

1. **Handshake ordering:** serialize `beginHandshake()` with inbound frame processing so the local HELLO is queued before a racing inbound HELLO can enqueue KEY_EXCHANGE; add a dispatcher-concurrency regression test.
2. **P2P listener rebinding:** use `SO_REUSEADDR` while remaining bound to the specific P2P group-owner address, check the operation generation around bind, publish the server socket before the blocking bind so teardown can close it, and retry transient `EADDRINUSE` for at most 2.5 seconds.
3. **Verification pending:** run the latest main-branch CI and repeat the same two-device reconnect scenario. These code changes have not yet been proven to fix the physical-device symptom until the rebuilt APK is tested on the same devices.


### Runtime-permission correction (2026-12-09)

The follow-up Android 8+ review corrected the legacy discovery policy: API 26–30 request `ACCESS_FINE_LOCATION` for Wi-Fi Direct and Bluetooth discovery; API 31–32 request `ACCESS_FINE_LOCATION` and `ACCESS_COARSE_LOCATION` together with the Bluetooth runtime permissions. Android 8/9 no longer request `WRITE_EXTERNAL_STORAGE` at app startup; it is requested only if the receiver accepts a file and keeps the default public Downloads destination. These are source-level corrections; physical API 26–28 discovery and storage behavior still require device validation.

### Android 8/9 compatibility pass (source changes, device validation pending)

- minSdk=26 continues to support Android 8.0 and later; no minSdk increase was made.
- The former fixed 4/8 complexity split has been superseded: all supported
  APIs start at libopus's default maximum 10, and runtime CPU/wall P95 feedback
  adapts the live encoder between 4 and 10. Android API level is not used as a
  CPU-speed proxy. The 32 kbps VOIP profile, mono 48 kHz PCM, 20 ms frames and
  wire protocol are unchanged. See docs/OPUS_COMPLEXITY_POLICY.md; actual
  CPU/quality trade-offs still require per-device benchmarks and speech tests.
- If constructing or initializing an AudioRecord with VOICE_COMMUNICATION fails,
  the engine makes one bounded attempt with MIC. The primary source remains
  preferred. The fallback path has not been validated on a real OEM audio HAL
  and may have different AEC/noise behavior.
- The API 26–28 test matrix is in docs/TEST_PLAN.md. Legacy Wi-Fi Direct
  discovery still depends on Android's Location Mode and runtime
  `ACCESS_FINE_LOCATION` permission; Bluetooth Classic discovery also uses
  `ACCESS_FINE_LOCATION` on API 26–30. This supersedes the earlier coarse-location
  note in this audit.

### Remaining release gates

- The exact new APK SHA-256 must be recorded on both phones.
- Repeat at least 10 Wi-Fi Direct connections (alternating initiator) and 10 Bluetooth connections on the same pair.
- Re-test repeated PTT and confirm no freshness-drop growth under normal close-range Bluetooth conditions; if drops recur, add or use timing diagnostics around encode, queue wait, and socket write.
- Measure audio quality and mouth-to-ear latency with a repeatable method, separately for both routes. The values in these logs are not latency results.
- Do not mark the baseline complete until the post-fix build is physically tested.


## 10. Second physical-device run — updated user-supplied logs

**Evidence received:** a second pair of logs from the same apparent device pair (Phone A API 36, Phone B API 27). The exact installed commit and APK SHA-256 were still not supplied, so these logs confirm observed behavior for that run only and cannot prove which source commit was installed.

### Results compared with the first run

| Test | New observation | Assessment |
|---|---|---|
| Wi-Fi Direct, Phone A initiates | P2P group and socket established; v3 HELLO/key exchange completed; session established at 22:56:23. | **PASS observed once** |
| Wi-Fi Direct, Phone B initiates / Phone A waits | Group and socket established; v3 handshake completed; session established at 23:02:05. | **PASS observed once** |
| Wi-Fi Direct, Phone B initiates / Phone A waits in the first run | The peer API-27 phone also logged socket + handshake success. | **PASS observed in both directions across the supplied runs** |
| Previous HELLO ordering failure | No `received frame type=2 before HELLO` appeared in the new logs. | **Not reproduced** |
| Previous owner-side port bind failure | No `EADDRINUSE` appeared in the new logs. | **Not reproduced** |
| Bluetooth outgoing and incoming sessions | Multiple RFCOMM connections and protocol-v3 sessions established on both devices, including a later session with the roles reversed. | **Connection success observed; not yet a 10-attempt pass rate** |
| Bluetooth outgoing audio queue | Phone B logged `freshness drops=50` at 23:04:39 and `freshness drops=100` at 23:04:44. | **Performance issue remains.** The counter is frames evicted/rejected by the app's outbound freshness policy, not a direct radio packet-loss counter. At 20 ms/frame, 100 drops represent about 2 seconds of queued source audio removed over that diagnostic window/session. |
| AudioTrack output buffering | Phone A logged 11,724 effective frames at 48 kHz for the first speaker-route playback, about 244 ms; later earpiece playback logged 3,072 frames (~64 ms). Phone B logged 3,848 frames (~80 ms). | **Needs latency investigation.** Buffer duration is not full mouth-to-ear latency. The speaker-route value is notably high, but don't reduce it without checking actual minimum sizes and underrun behavior. |
| AudioTrack performance mode | Reported `performanceMode=0` in the runs. | Platform did not report low-latency mode for these tracks; source logs didn't yet expose enough detail to tell whether native output rate, a builder fallback, or the OEM's selected sink affected mode selection. |
| Capture lifecycle | Repeated `capture initialized` messages align with repeated separate PTT start events in the excerpt. | Not proof of a leak by itself; verify each matching release and check no active capture remains after PTT up/session teardown. |

### Targeted diagnostic instrumentation added on main

The source now emits aggregate-only timing summaries instead of payload-level or per-frame logging:
- Session lifecycle events also include a process-local attempt counter and
  monotonic elapsed durations. These fields are diagnostic only, do not identify
  a peer across installs, and are not network or audio-latency measurements.


- `HamSedaAudio capture encode timing`: encode average and maximum over each 50 successfully encoded frames.
- `HamSedaSession audio sender timing`: queue wait, frame-build/seal time, transport send duration, successful/failed sends, queue depth, and cumulative freshness drops over each 50 processed audio messages.
- `HamSedaAudio playback initialized`: native output rate, minimum/requested buffer bytes, requested and actual performance mode, effective buffer duration, and initial underrun count.
- `HamSedaAudio playback health`: periodic underrun count, current/capacity buffer frames, and jitter-buffer loss/drop/occupancy.

The next log must contain these new lines to establish that the instrumented build was installed. The timing summaries allow the bottleneck to be separated:
- high **queueWait** with low build/send time points to sender scheduling or queue starvation;
- high **frameBuild** points to local frame construction/cryptographic cost;
- high **transportSend** points to blocking/backpressure in the selected transport;
- high **capture encode** points to encoder/CPU cost on the transmitting device;
- rising **underruns** or jitter losses points to the receiving/playback path.

The codec profile and wire protocol remain unchanged. Playback now requests 100 ms native output capacity and adapts the app-fed PCM backlog to the actual AudioTrack performance mode: three 20 ms frames (60 ms) only when LOW_LATENCY is granted, otherwise up to five frames (100 ms). Playback-head pacing is logged separately from native write duration; the output-head stall limit is 500 ms and each non-blocking frame submission is bounded to 250 ms.

The Bluetooth Classic output path now has a separate **350 ms RFCOMM write watchdog**. A blocking Java stream write cannot be safely cancelled by coroutine timeout alone, so the watchdog closes the *currently matching socket* if the write remains blocked past the limit; a late return cannot be counted as a successful write. Cancellation also tears down the matching connection rather than leaving a blocked write behind. This deliberately favors a clean connection loss/re-authentication over playing stale speech indefinitely. The threshold is a conservative experimental limit and must be checked on the two physical phones; it is not a guaranteed audio-latency figure.

A new **HS-12 session-level regression test** drives a secure PTT session, simulates the local socket drop plus remote EOF, and verifies that both session managers return to IDLE, microphone capture stops, playback buffers are released, floor ownership clears, and SAS state is removed. This exercises the handoff from transport loss into the shared ordered session teardown; real device reconnect behavior still needs the two-phone run.

### Current conclusion and next gate

The reconnect fixes remain **not reproduced** in the latest supplied logs, but the full physical-device baseline and audio quality are still unverified. Build/install the latest successful CI artifact, record its SHA-256, and test both transports in both directions. Specifically inspect `AudioTrack queue pacing`, `AudioTrack write timing` (native-call time separately from submission wait), `audio receive timing` (within-burst cadence separately from inter-burst gaps), playback underruns, and RFCOMM write timing. On Bluetooth, confirm the new watchdog only fires when a write exceeds 350 ms; if it fires repeatedly at close range, reconsider the threshold only after correlating it with audible gaps and queue drops. Compare the same speech passage before/after under the same route and phone pair; do not mark either performance change successful until the logs and audible result support it.
