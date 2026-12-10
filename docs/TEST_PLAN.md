# HamSeda Test Plan

## Raw microphone capture validation

The application capture path must not apply software gain, level normalization, filtering, noise suppression, echo cancellation, or other PCM transformations. `AudioEngine` requests Android's `UNPROCESSED` input only when the device advertises `PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED` and the recorder initializes successfully; otherwise it uses `MIC_FALLBACK`. A selected source name is not proof that the OEM/HAL signal path is free of processing. If `UNPROCESSED` initializes but fails at `startRecording()`, the engine retries with `MIC_FALLBACK`; device-specific behavior still needs physical testing.

Opus encoding remains lossy compression: decoded audio is not bit-identical to the PCM read from `AudioRecord`. Do not describe the transmitted stream as uncompressed or bit-exact raw audio.

Each 20 ms frame must be fully assembled even if `AudioRecord.read()` returns a short positive read; partial samples must not be discarded. The capture loop then forwards the complete PCM frame to the codec without modifying its samples. On each physical test phone, verify this behavior end-to-end. Use deterministic synthetic PCM in a unit test for any future capture-frame transformation boundary; the expected sample values before encoding must equal the values read from the recorder. On real phones, compare quiet speech, normal speech, loud speech, and room silence while connected over Wi-Fi Direct and Bluetooth Classic. Record the selected capture source (`UNPROCESSED` or `MIC_FALLBACK`), Android version, device model, audio route, and subjective intelligibility. Do not infer absence of hardware/OEM processing solely from the selected source name.

Run at least ten PTT bursts after a 60-second session. Listen for clipping, noise pumping, tail suppression, gaps, and intelligibility; inspect the timing/queue/underrun diagnostics. Synthetic tests do not prove subjective quality on every microphone or vendor audio HAL implementation.

> **Physical-device baseline:** `docs/MAIN_BASELINE_AUDIT.md` is a historical record from an older app/protocol snapshot and must not be used as evidence for current builds. Current app and protocol values are maintained in `docs/BUILD_METADATA.md`; record new handset results against the exact APK commit and hash. Emulator/CI success is not a substitute for tests on real radios and audio hardware. Do not mark unrun cases as passed.

## 1. Automated tests (run in CI)

- `SessionSequenceCounterTest`: monotonic sequence values, hard stop before the
  configured safety limit, no wrap while exhausted, and reset for a fresh session.
- Session sequence rollover is intentionally handled by ending the session
  before uint32 exhaustion. This test uses a small injected limit; it does not
  simulate a multi-year live session or physical radio teardown at the guard.

`./gradlew :app:testDebugUnitTest` — pure JVM, no device needed:

| Area | File | What's verified |
|---|---|---|
| Chat protocol v7 | `MessagingCodecTest`, `FrameTest` | 48-byte message header, reply UUID roundtrip through single/chunk messages, 56-byte chunk offsets, reaction UTF-8 bounds and clear tombstones, known v7 messaging and attachment frames |
| Local at-rest storage | `LocalContentCipherTest`, `MessageMigrationTest`, `MessageDaoTest` | AES-GCM converter roundtrip and nonce uniqueness, authenticated tamper rejection, prefix-like user text preservation, atomic v1→v5 database migration, reaction/pin/star persistence and local-delete cascade |

| Frame codec | `FrameTest` | roundtrip, 29-byte header, max payload, rejection of bad magic/version/type, truncation, length mismatch, oversize; **timestamps NOT validated (HS-08: offline clocks may differ)** |
| Crypto | `CryptoTest` | mutual ECDH key agreement, HKDF determinism, AES-GCM roundtrip, tamper/wrong-key/wrong-AAD rejection, nonce uniqueness, key commitment binds key/nonce/HELLO/salt, SAS equality, transcript binding, role complementarity, malformed pubkey rejection, key wipe |
| Replay protection | `CryptoTest` (ReplayProtectionTest) | in-order, duplicates, too-old, in-window reorder, far jump, reset |
| Floor control | `FloorControlTest` | request→grant→release, busy deny, pending-vs-peer race, peer lease extension by audio, silent-peer timeout, self-TX cap, late grant ignored |
| Jitter buffer | `JitterBufferTest` | priming, in-order playout, gap→Lost after wait, in-time gap fill, stale drop, queue cap, stats; **HS-10: stale/duplicate at full buffer does not evict useful frames** |
| Playback queue tracker | `PlaybackQueueTrackerTest` | pending PCM accounting, underrun clamp, unsigned playback-head wrap, implausible position jump, and queue-limit rounding to the AudioTrack start threshold |
| Codecs (JVM) | `CodecTest` | PCM bit-exact roundtrip, Opus profile defaults, codec factory and bad-input checks that do not require native audio I/O |
| Platform routing and Bluetooth discovery | `ModernizationTest` | deterministic API 31+ audio route priority and expiration of discovered non-bonded peers after the 120 s freshness TTL; bonded devices remain listed |
| Native Opus | `OpusCodecInstrumentedTest` | Actual Android JNI load, runtime libopus version, 20 ms encode/decode, signal correlation/energy, DTX compaction during sustained silence, LBRR packet detection and prior-frame FEC decode, reset and bad-input rejection |
| Framed socket | `FramedSocketTest` | delimiting, clean EOF → Closed, oversized envelope rejected, truncated frame → Error, oversized write rejected |
| Full session | `SessionHandshakeTest` | v7 HELLO→KEY_COMMIT→KEY_EXCHANGE ordering; handshake→SAS→IN_SESSION; PTT→grant→audio→release; SAS mismatch and post-commitment MITM tamper → AUTH_MISMATCH before SAS; abrupt transport loss → clean teardown |
| Security (HS-01/02/05/07) | `SessionSecurityTest` | **bad-tag + huge seq does not poison replay window**; wrong session id dropped; duplicate rejected; concurrent malicious inputs don't race; **concurrent audio has unique monotonic wire seqs**; queue stays bounded; **playback failure → clean rollback (no fake IN_SESSION)**; **handshake/SAS timeouts fire (virtual time)** |

`./gradlew :app:lintDebug` must be clean. For `pull_request` events, GitHub Actions runs unit tests, lint, debug APK assembly, and the Android instrumentation suite (`:app:assembleAndroidTest` plus `:app:connectedDebugAndroidTest`) on a clean API 35 Google APIs x86_64 emulator. The API 26 minimum-SDK emulator is an additional compatibility run on manual workflow dispatch. `workflow_dispatch` also builds release and minified-release APKs. AndroidX `GrantPermissionRule` grants the runtime permissions needed by tests without changing the app's permission policy. The emulator suite verifies actual JNI loading,
packaged libopus encode/decode behavior, platform ECDH/AES-GCM behavior, declared core
runtime permissions, and `MainActivity` recreation. Reports and emulator logs are uploaded
as a workflow artifact even when the test step fails. Host-JVM tests intentionally do not
load Android ABI-specific shared libraries. Emulator success does not verify physical
microphone/HAL processing, AudioTrack output quality, Wi-Fi Direct discovery, Bluetooth
radio behavior, range, screen-off reliability, or two-phone end-to-end audio. Keep those
cases NOT RUN until physical-device evidence is recorded.

## Phase 2 — AudioTrack playback and latency

Automated JVM coverage verifies queue accounting across partial AudioTrack.write() results, repeated playback-head polls, underrun clamping, unsigned playback-head wrap, and start-threshold alignment. CI compilation is not evidence that device output is correct.

On each physical phone, test API 26–30 and API 31+ where available:
- Start/stop/restart playback at least 20 times, including rapid stop during initial playback and immediately after a transport drop. Confirm no crash, stuck isPlaying, stale worker, or delayed audio from the prior session.
- Test both Wi-Fi Direct and Bluetooth Classic; transmit normal speech, pause, then transmit again. Confirm old queued speech is not played after a pause/reconnect and record queue pacing, write timing, underrun count, jitter loss, and stale drops.
- Plug/unplug wired headphones and connect/disconnect a Bluetooth audio output during a session. Confirm the selected route updates, playback continues or fails with a clear bounded error, and the previous global audio mode/device is restored after IDLE.
- Compare speaker, earpiece, wired output, and Bluetooth SCO when the device exposes them. Do not treat the logical UI route as proof of the physical output route; capture the audio route and playback initialized logs.
- Record device model, Android/API level, output route, actual AudioTrack performance mode, sample rate, buffer size/capacity, start threshold, queue limit, underruns, and subjective cutouts. Mouth-to-ear latency requires an external/recorded timing measurement; write-call duration and queue depth are diagnostic proxies, not end-to-end latency.
- Verify no audio from a prior session survives stop, and no AudioTrack is left allocated after repeated session teardown. Keep any case without device evidence marked NOT RUN.

## 2. Manual two-device tests (cannot run on GitHub-hosted CI)

### AudioTrack startup-threshold regression

The playback queue ceiling must not be below the threshold Android requires to
start consuming a streaming AudioTrack. The app requests 100 ms native output
capacity. If Android actually grants LOW_LATENCY mode, it caps application-fed
PCM at three 20 ms frames (60 ms); otherwise it keeps up to five frames (100 ms)
to absorb occasional output scheduling/HAL stalls. API 31+ requests a two-frame
start threshold. On API 26–30, the queue ceiling is rounded to a complete 20 ms
PCM frame at or above the effective streaming threshold.

On API 27 and API 36 devices, inspect `playback initialized` for
`actualPerformanceMode`, `bufferFrames`, `capacityFrames`,
`startThresholdFrames`, `queueLimitFrames`, and `bufferResizeResult`.
Confirm ordinary close-range speech no longer triggers
`AudioTrack queue pacing timed out`. The expected queue limit is 4,800 frames
in default mode and 2,880 frames only when LOW_LATENCY is actually active.
Record underruns and audible gaps; absence of the timeout alone does not prove
that playback quality is good.

### Session timing diagnostics

For each connection attempt, retain the lines **session attempt=**,
**session transport connected**, **handshake started**, **session timing**,
and **session ending**. The attempt counter is local to one app process; pair
the two phones' logs by timestamp and selected transport. **setupMs** measures
local elapsed time from attaching a transport to session entry, not radio
round-trip time or mouth-to-ear latency. A value of **-1** means the phase was
not reached or its timestamp was unavailable.


Setup for every case: install `HamSeda-debug-apk` on **two physical phones**,
mobile data OFF, no internet (see README "تضمین آفلاین بودن" for the airplane
procedure and its device variations).

### 2.1 Wi-Fi Direct voice (primary path)
1. Choose **Wi-Fi Direct** explicitly on both phones for this test; avoid Automatic initially because each phone can select a different transport.
2. Phone B: Discovery → select Wi-Fi Direct → tap "Start waiting" and keep the screen open. On Android 13+, the app must log that Wi-Fi Direct incoming-listen mode started.
3. Phone A: Discovery → select Wi-Fi Direct → tap "Scan"; verify B appears, then tap "اتصال امن" on B's peer card. Only A initiates the connection.
4. Do not use two independent outgoing attempts. One phone must remain in Wait for connection so it has an active SessionManager listener ready to accept the socket and secure handshake.
5. Both show the 6-digit SAS. Read the codes aloud; confirm they match on both → session starts.
6. A holds PTT for 10 s and speaks; B hears. Release is immediate (< 300 ms
   perceived). B then holds PTT; A hears.
7. While A transmits, B presses PTT → B sees "peer busy", A keeps the floor.
8. A walks out of range / disables Wi-Fi → both show "connection lost",
   session ends, keys wiped (no crash, no stuck mic icon).
9. Repeat cold starts and incoming/outgoing connection attempts. If Android
   reports a formed group before `groupOwnerAddress` is available, verify the
   transport performs bounded connection-info polling (up to 2.5 s) and recovers
   without an immediate socket failure. If the address never appears, verify a
   finite error and confirm a delayed callback cannot resurrect the failed session.

### 2.2 SAS mismatch (MITM simulation)
1. Start pairing as in 2.1 but tap "کدها فرق دارند" on one phone.
2. Session aborts on both; no audio path ever opens.

### 2.3 Bluetooth Classic voice
1. Both phones: Settings → connection mode → Bluetooth. Enable Bluetooth via
   the system prompt (the app never toggles radios itself).
2. Phone B: Discovery → "Start waiting" → accept Android's discoverability
   prompt and leave the screen open. Phone A scans and connects to B.
3. Verify the 6-digit SAS, then test PTT in both directions. Note any audio
   artifacts vs Wi-Fi Direct; ordinary audio accessories (e.g., headphones)
   must not appear as phone candidates.
4. During repeated discovery cycles, a non-bonded peer not re-seen for 120 s
   disappears from results; a bonded peer remains listed. Seeing a peer again
   refreshes its TTL.

### 2.4 Interruptions & lifecycle
- Incoming phone call during transmission → TX stops instantly (audio focus).
- Plug/unplug wired headset mid-session → route switches, no crash.
- Rotate screen, lock screen, background the app (notification persists),
  foreground again → session survives; Stop from notification ends everything.
- Rapidly start and end playback/session around AudioTrack initialization
  (at least 20 cycles) → teardown wins cleanly; no late playback startup,
  leaked track, stuck audio route, or wake lock after the session returns to IDLE.
- Deny microphone permission → clear recovery message, no nag loop.
- Deny nearby-devices/Bluetooth permission → rationale card, then system
  settings path.
- **Android 17 (API 37) local-network permission:** on a phone running
  Android 17, tap a peer → the app shows the local-network rationale and the
  system prompt. Grant → Wi-Fi Direct voice works. Deny → a clear
  \"permission denied\" error, no silent stall. Revoke mid-session in system
  Settings → session ends cleanly with the transport-lost message.

### 2.5 Offline & network audit
- With the airplane+manual-radio procedure: full session works.
- Practical network check: run the session while a packet capture (e.g.
  `tcpdump` on a rooted device, or a Wi-Fi AP in monitor mode nearby)
  records traffic — assert no packets to public IPs / no DNS for app
  services. (Not an accredited audit; the statement in README is limited to
  this procedure.)

### 2.6 Performance (before any numeric claim)
- Measure end-to-end latency (mouth-to-ear) on real devices before quoting it.
- Confirm diagnostics report the selected AudioTrack performance mode, buffer
  limit, and 3-frame initial jitter target. In actual LOW_LATENCY mode the app
  caps pending output PCM at three 20 ms frames (2,880 mono frames); when the
  platform falls back to default mode it allows five frames (4,800 mono frames).
  Inspect `AudioTrack queue pacing` for `waitedFrames`, `maxWaitMs`,
  `maxObservedQueuedFrames`, and the effective `queueLimitFrames`. A queue-pacing timeout
  is a playback failure, not a pass. Compare audibility, perceived gaps,
  underruns, and pacing waits against the prior APK on both transports. This
  bounds queued PCM; it is not a measurement of mouth-to-ear latency.
- Repeat with the screen locked for 5 minutes and verify voice remains smooth;
  the active-session partial CPU wake lock should be acquired and released on
  teardown. Record the battery cost.
- Force sender backpressure in a test build and verify the outbound queue stays
  freshness-first: old pending audio is evicted, recent audio survives, and
  control frames remain queued in order.
- HS-12 regression: during an active PTT session, simulate an RFCOMM write
  watchdog disconnect on one endpoint and a peer-side EOF on the other.
  Both session managers must return to IDLE; microphone capture/playback stop,
  jitter and floor state clear, SAS is discarded, and the error is
  TRANSPORT_LOST. On real phones, repeat this with a naturally occurring write
  stall (do not inject a forced stall during a live/private conversation). For Bluetooth, confirm that a stream
  write completing under 350 ms proceeds normally, while a simulated/observed
  write exceeding 350 ms closes only the matching active socket, emits a
  connection-lost diagnostic, and allows a fresh authenticated reconnect.
  Check that a late return cannot report the timed-out write as delivered.
  Do not deliberately inject a production timeout on a live conversation; use
  a controlled lab/test build for the forced-stall scenario.
- 10-minute continuous session: watch CPU/battery/thermal in Android Studio
  profiler; note anomalies per device model.
- RF range and transmit power are hardware / Android-framework controlled.
  Do not claim that the APK boosts antenna power; measure range, drop rate and
  reconnect behavior on physical devices at increasing distances.

## Android 8/9 legacy-device validation (API 26–28)

Run the following before calling the compatibility changes verified. Prefer at
least one API 26/27 phone and one API 28 phone if available; an emulator does
not validate vendor audio HAL behavior.

- First launch with Location permission denied, then granted; confirm the
  rationale/retry route is usable and no discovery call crashes.
- Turn Location Mode off/on while testing Wi-Fi Direct discovery. The app
  should clearly report a platform blocker, not claim peers are being scanned.
- Test Bluetooth Classic discovery and incoming RFCOMM listening on a fresh
  install and with an already-bonded peer. API 26–30 must request
  `ACCESS_FINE_LOCATION` for radio discovery, not `ACCESS_COARSE_LOCATION`
  or Android 12+ Nearby-device permissions. API 31–32 must request coarse and
  fine location together with the Bluetooth runtime permissions.
- Verify the Wi-Fi Direct band limitation is reported accurately: API 29+
  requests the public 2.4 GHz group band and checks the negotiated frequency.
  Android 8/9 expose neither the public band selector nor the public group
  frequency getter, so the OS-selected band cannot be guaranteed or verified.
  Record API 26–28 Wi-Fi Direct as best-effort, not as a strict 2.4 GHz pass.
  If strict 2.4 GHz is mandatory on those devices, use Bluetooth Classic instead.
- Confirm BLE Coded-PHY long-range mode is not offered below API 29; Android
  8/9 use the Classic RFCOMM fallback where available.
- Confirm first launch does not request `WRITE_EXTERNAL_STORAGE`. With the
  default Downloads destination, the permission should be requested only after
  the receiver accepts an incoming offer. If denied, no upload token or file is
  created; choosing a custom SAF folder should allow receipt without this grant.
- Test 10-second PTT in each direction over each available transport. Record
  the capture initialization log and confirm the selected source is
  `UNPROCESSED` only when the device advertises support; otherwise
  `MIC_FALLBACK` must initialize. Confirm audible OEM AEC/noise behavior
  because the fallback microphone path may sound different.
- Run `benchmarksEncoderComplexitiesFourThroughTenOnThisDevice` on API
  26/28, 29/31 and a recent API device. Record the per-level CPU and wall P50/P95,
  average packet bytes, device model, SoC, thermal state, battery state and API.
  Every release starts at complexity 10; runtime adaptation may move it between
  4 and 10 according to measured headroom. Compare speech intelligibility and
  encode P95 against the previous fixed 4/8 profile. A higher complexity is
  more compute, not a promise of a fixed audible gain. Do not treat API 35
  emulator timing as physical-device performance evidence.
- The sender drops audio older than 120 ms before serialization and counts
  it in `droppedAudioTotal`; stale audio must not be replayed after a blocked send.
- Inbound transport flows have no application-side frame backlog: when the
  session consumer slows, the reader must suspend and backpressure the peer
  rather than accumulating up to 64 frames. Verify ordinary floor/control frames
  still arrive and the session does not disconnect due to routine backpressure.
- In `AudioTrack write timing`, compare `nativeAvgMs/nativeMaxMs` (time inside
  native write calls) separately from `avgWaitMs/maxWaitMs` (waiting for output
  capacity). `deadlineTimeouts` should remain zero during ordinary speech.
  In `audio receive timing`, `cadenceIntervals/avgIntervalMs` describe
  within-burst cadence; `interBurstGapsOver250Ms` separates long gaps.
- Lock the screen for 5 minutes and test repeated PTT, stop notification,
  headset insertion/removal, incoming call/audio-focus loss, radio loss, and
  reconnect. Confirm microphone, wake lock, and foreground notification are
  released after leaving the session.

The build can verify code paths and JVM tests, but only an actual API 26–28
phone can validate that device's audio HAL, Bluetooth firmware, Wi-Fi Direct
implementation, battery manager, and speaker routing.

## 3. Version matrix

Manual passes should cover: one device on Android 8/9 (minSdk), one on
Android 12 (Bluetooth permission model), one on Android 13/14 (notification
permission, NEARBY_WIFI_DEVICES), one on the latest stable release. Emulator
runs cannot validate Wi-Fi Direct/Bluetooth audio — they only compile.

## 4. Not automated (and why)

- Real radio discovery/connection (needs two radios + framework).
- AudioRecord/AudioTrack latency & quality (needs hardware + ears).
- Foreground-service microphone behavior under OEM battery savers.
- Wi-Fi Direct group-owner negotiation across vendors.


### Raw microphone capture and distant speech (physical-device check)

The application must not add software gain, normalization, filtering, noise
suppression, echo cancellation, or other PCM transforms. On the same two phones,
transport, room, and receiver volume, speak the same phrase at roughly 15–20 cm
and then 60–100 cm from the transmitting phone; repeat on both devices and both
transports. Compare intelligibility, clipping, dropouts, and room silence without
changing software gain or enabling an app-level audio effect. Record the selected
capture source (`UNPROCESSED` or `MIC_FALLBACK`), device model/API, transport,
and observations. Source selection alone does not prove that the OEM microphone
path or audio HAL applies no processing; Opus is also lossy compression. This is
a qualitative device check, not a calibrated microphone-sensitivity measurement.


## Phase 3 — Transport receive freshness and stale-session isolation

The Wi-Fi Direct reader must validate the operation generation, current socket identity, and active transport state **after** a frame read completes and immediately before publishing the frame to the session flow. A generation check only at the top of the read loop is insufficient because the blocking read can complete concurrently with Stop/reconnect. Frames failing the guard are discarded and their byte arrays are zeroed before the obsolete reader exits.

Automated JVM coverage: `IncomingFrameGuardTest` verifies current connected/authenticating frames are accepted and that stale generations, replaced sockets, and inactive states are rejected. This predicate test does not simulate Android's real socket scheduling race.

Physical-device acceptance (NOT RUN until evidence is recorded):
- [ ] At least 20 rapid Wi-Fi Direct stop/reconnect cycles while the peer sends continuously.
- [ ] Stop during handshake/authentication and immediately reconnect; no prior-session frame is processed by the new session.
- [ ] Repeat after abrupt peer shutdown; verify the next session starts cleanly.
- [ ] Confirm Bluetooth Classic behavior and existing session-handshake regression tests remain unchanged.


## Phase 5 — Startup permission policy / Android 17 local network

Automated JVM regression coverage verifies the startup runtime-permission policy at API 26, 28, 29, 30, 31, 32, 33, 36, and 37 boundaries. API 26–30 request `ACCESS_FINE_LOCATION`; API 31–32 request coarse and fine location together; API 33+ use `NEARBY_WIFI_DEVICES` instead of location. API 37+ must include `ACCESS_LOCAL_NETWORK` before the main UI is exposed; API 26–36 must not request this newer permission. The policy test is pure so it can run on API 35 CI without pretending that API 35 enforces Android 17 behavior. Android 8/9 no longer request `WRITE_EXTERNAL_STORAGE` during startup: the permission is requested only when accepting a file to the default public Downloads folder. A selected SAF folder does not require it.

The Android instrumentation suite also asserts that `ACCESS_LOCAL_NETWORK` is present in the merged app manifest. This declaration assertion does **not** prove Android 17's system prompt, denial handling, grant persistence, or TCP enforcement.

Physical/API 37 acceptance remains **NOT RUN** until verified on an API 37 emulator or real phone:
- [ ] Fresh install: radio-discovery permissions are requested, then local-network permission (API 37+), then microphone; main UI stays gated until all required permissions are granted. On API 31–32, coarse and fine location are requested together.
- [ ] Deny local-network permission: no Wi-Fi Direct TCP connection is attempted and the user sees a clear recovery path without a repeated prompt loop.
- [ ] Retry and grant from the system prompt; confirm the gate advances and Wi-Fi Direct can open the local socket.
- [ ] Revoke local-network permission in system Settings during/after a session; verify connection failure and cleanup are bounded and no stale session is resurrected.
- [ ] Confirm Bluetooth Classic permission/discoverability behavior remains independent of local-network permission.




## Stage 3 — LocalSend v2.2 file transfer and receiver consent

Automated CI verifies compilation and the existing LocalSend TLS identity tests. These do not prove receiver consent, mutual TLS interoperability, Android storage-provider behavior, or physical Wi-Fi Direct operation. Do not mark the two-device cases as passed until exercised on real phones.

Physical two-device acceptance:
- [ ] Connect two trusted phones over Wi-Fi Direct and open the Files screen on the receiver.
- [ ] Select one file on the sender. Before the receiver approves, confirm the sender remains waiting, the receiver sees the sender alias, model/type, request time, certificate fingerprint, exact filename, MIME type, size, and SHA-256, and no bytes or destination file have been created.
- [ ] Reject the offer. Confirm the sender receives an explicit rejection, the receiver creates no file or partial download, and the offer disappears.
- [ ] Repeat with several files. Confirm the receiver sees every file and the batch count/total size in one request. Deselect some files and accept; verify only selected files arrive, declined files have no receiver-side record or storage entry, and the sender marks them as not accepted. Then accept all files in a separate run and verify original names/content and matching SHA-256.
- [ ] Leave the request unanswered for 120 seconds. Confirm it expires, the sender receives a rejection/timeout, and no upload token or file is created.
- [ ] Submit a second offer while one is awaiting a decision or a transfer is active. Confirm the receiver does not replace the first request and the second sender gets HTTP 409.
- [ ] Start an accepted batch, then cancel from the sender or terminate the session during an upload. Confirm partial files are removed, remaining files are marked failed, and no incomplete file is published.
- [ ] Background or lock the receiver while a new offer arrives. With POST_NOTIFICATIONS granted, confirm the incoming-request notification identifies the sender and opens the review screen; with permission denied, confirm the in-app prompt still appears whenever HamSeda is open.
- [ ] Verify file names containing path separators/control characters are displayed/saved safely and duplicate names never overwrite an existing Downloads file.
- [ ] Repeat on Android 8/9, Android 10+, and the latest supported Android version. Verify Downloads and user-selected SAF destinations separately.
- [ ] Verify Bluetooth-only sessions clearly report that general-purpose LocalSend transfer requires Wi-Fi Direct; voice/chat over Bluetooth remain unaffected.

Security checks:
- [ ] Ensure `prepare-upload` contains metadata only. Before explicit receiver approval there must be no upload session ID, per-file token, file bytes, or destination file.
- [ ] Verify only the certificate pinned during the authenticated HamSeda session can submit offers or upload bytes; an unpinned TLS certificate and a mismatched peer IP are rejected.
- [ ] Tamper with the declared length or SHA-256. The receiver must abort the pending file, never publish it, and mark the transfer failed.
- [ ] Close/reconnect during a pending offer. The old offer must be cleared and cannot be accepted in the next session.

## Official release and compatibility evidence

A successful build is recorded as build-only evidence unless the relevant runtime scenario was executed. Use the version-specific release gate in docs/RELEASE_PROCESS.md before publishing. Never mark API 37 permission enforcement or physical radio/audio cases as passed based only on the API 35 emulator job.

| Android API range | Automated coverage currently intended | Physical-device status |
|---|---|---|
| 26–28 | JVM policy boundaries; API 26 emulator instrumentation on manual dispatch | Physical radio/audio behavior not verified |
| 29–30 | JVM policy boundaries and build coverage | Not verified in this phase |
| 31–32 | JVM policy boundaries and build coverage | Not verified in this phase |
| 33–35 | API 35 emulator instrumentation; runtime permission grants in test fixtures | Physical radio/audio behavior not verified |
| 36 | Build/policy coverage only unless a device run is recorded | Not verified in this phase |
| 37+ | Pure JVM policy boundary and merged-manifest declaration only | Actual system permission prompt and local-network socket enforcement NOT RUN |

For every physical test, record the device model, Android build/API level, app versionCode/versionName, transport, permission decisions, result, and evidence link. Do not promote a row from not verified to tested without a reproducible run record.


## Stage 2 — Image and file transfer (wire v7)

Automated JVM tests cover attachment metadata/chunk/end codecs, UTF-8 and size bounds, exact chunk geometry; Android instrumentation covers Room v1→v5 migration, including attachment metadata and the outgoing-sequence ledger. The sender stages SAF documents in app-private storage and streams chunks through the sealed control channel. The receiver writes bounded sequential chunks to a temporary file and inserts the chat item / sends the normal delivery ACK only after exact byte count and SHA-256 verification.

Physical acceptance (NOT RUN until tested with two real devices):
- [ ] Transfer a small JPEG, PNG, PDF, and generic binary file over Wi-Fi Direct; verify the received bytes match the source SHA-256.
- [ ] Repeat over Bluetooth Classic, including a file near the 8 MiB cap; verify voice/control traffic remains responsive and the transfer does not exhaust the outbound queue.
- [ ] Cancel the picker and verify no message or temporary file is created.
- [ ] Try an empty file and a file larger than 8 MiB; verify they are rejected before being queued.
- [ ] Drop the connection during transfer; verify no partial message/file is exposed and reconnect retries the whole file exactly once.
- [ ] Corrupt/truncate/reorder chunks in a protocol test; verify the receiver drops the partial file and sends no delivery ACK.
- [ ] Confirm thumbnails are sampled (not full-resolution decoded), the file open action grants only temporary read access, and local deletion removes the app-private file.
- [ ] Repeat on Android 8–10 (API 26–29) and a current Android release. The system document picker requires no broad storage permission.
- [ ] Confirm v6 peers are rejected by the existing wire-version check and v7 works only when both phones use compatible builds.
