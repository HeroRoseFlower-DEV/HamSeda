## 2026-12-09 — Adaptive Opus encoder complexity

- Replace the fixed Android-version split with libopus's default maximum complexity 10 on all supported APIs, then adapt it from 4 to 10 using live device CPU/wall P95 measurements.
- Add a runtime governor that uses per-thread CPU time and wall-clock P95 over 50 voice frames. It lowers complexity under sustained encode pressure and raises it gradually when the actual device has sustained headroom.
- Apply `OPUS_SET_COMPLEXITY` to the live encoder at frame boundaries; the encoder/decoder state, 32 kbps VOIP profile, FEC/DTX and wire protocol are unchanged.
- Add pure controller tests, a live JNI setter/getter test, and a per-device benchmark for complexity 4–10. Physical-device timing and listening validation remain required.

## 2026-12-06 — LocalSend v2.2 secure file transfer

- Add a standalone **Files** destination and multi-document picker for arbitrary file types. File bytes are streamed over the Wi-Fi Direct P2P network; Bluetooth RFCOMM remains available for voice/chat and is not presented as a LocalSend transport.
- Implement the LocalSend v2.2 HTTPS upload flow (prepare-upload, upload, cancel) with a per-device Android Keystore TLS identity. The endpoint and DER certificate are exchanged inside the already authenticated and AES-GCM-sealed HamSeda session; both sides require exact certificate pinning and mutual TLS.
- Remove the old 8 MiB attachment framing limit from the new general-purpose file-transfer path. The sender calculates SHA-256 while streaming from the selected SAF URI; the receiver validates the declared length and digest before publishing the file.
- Automatically save received files as original, unencrypted bytes in Downloads. Android 10+ uses a pending MediaStore.Downloads entry; Android 8/9 use a temporary file and the legacy storage permission. A persisted SAF tree can be selected as a custom destination.
- Add a separate file-transfer history and localized Persian/English UI, including a Downloads/custom-folder setting.
- Require explicit receiver approval before issuing any upload session or file token. Show the authenticated sender identity and the complete selected-file manifest (names, MIME types, sizes, checksums, batch total, and request time); reject or time out without accepting file bytes.
- Submit a multi-file selection as one offer so the receiver can review the complete manifest, choose exactly which files to receive, and reject the entire request when desired. Only selected files receive upload tokens. Navigate to the incoming-offer screen as soon as a request arrives.
- **Compatibility and validation:** LocalSend multicast discovery and RFCOMM file transport are intentionally not implemented; endpoint discovery is carried by the paired HamSeda session. LocalSend v2.2 has no standard byte-range resume. Physical two-device Wi-Fi Direct/TLS interoperability and Android 8/9/10+ storage tests remain required; CI build success alone does not establish hardware validation.

# HamSeda Changelog

## 2026-12-05 — Image and file transfer

- Upgrade the wire protocol to v7 with sealed attachment start/chunk/end frames; both phones must run v7.
- Add an Android document picker for images and files, app-private staging, an 8 MiB limit, ordered streaming chunks, and receiver-side exact-length/SHA-256 verification before message insertion and delivery ACK.
- Add attachment names, MIME metadata, file-size labels, sampled image previews, and a FileProvider-based open action.
- Add the Room v3→v4 migration and automated codec/migration regression coverage.
- Attachment bytes are app-private but **not encrypted at rest**. Interrupted inbound parts are discarded and the persistent sender outbox retries the complete transfer after reconnect.
- This is not a release. Wi-Fi Direct/Bluetooth two-phone acceptance and large-file/device compatibility tests remain outstanding.

## 2026-12-05 — Secure chat foundation and essential message actions

- Encrypt message bodies, denormalized peer names, known peer display names, and the local profile name at rest with AES-256-GCM and an app-scoped Android Keystore key.
- Migrate legacy Room text atomically using a dedicated content-security marker; keep the rewrite bounded in memory and make plaintext-looking prefixes safe.
- Upgrade the wire protocol to v7 with reply metadata in text/chunk headers and a sealed REACTION frame with bounded UTF-8 payloads and clear tombstones.
- Add message replies, reactions, local pin/star state, local-only deletion, copy, and in-chat text search.
- Add Persian and English labels plus regression tests for protocol framing, migrations, authenticated storage, and chat actions.
- This change is not a release. Both phones must install compatible v7 builds; PR CI now executes the API 35 instrumentation suite, while two-device Wi-Fi Direct/Bluetooth behavior still requires physical verification.

## Phase 6 — Official release pipeline (2026-10-15)

- Add a tag-triggered release workflow for signed APK and AAB artifacts; the workflow fails closed if required signing secrets or verified signatures are missing.
- Keep the private signing keystore outside Git and use repository Actions secrets; decode it only into a restricted temporary runner file and remove it during cleanup.
- Require an annotated version tag matching app versionName, reject out-of-order version tags, and require versionCode to increase beyond the previous version tag.
- Verify APK/AAB signatures and publish SHA-256 checksums with the GitHub Release.
- Document release notes, signing setup, the Android compatibility evidence matrix, and explicit production-readiness gates.
- No release was published in this phase; signing secrets, successful CI on the final commit, API 37 runtime permission validation, and two-phone physical tests remain prerequisites.

## 2026-10-15 — Emulator-executed instrumented tests

- Extend CI from compiling Android instrumentation tests to executing them on a clean API 35 Google APIs x86_64 emulator.
- Exercise the packaged native Opus JNI library and real encode/decode behavior, Android platform ECDH/AES-GCM primitives, core permission declarations, and MainActivity recreation.
- Capture connected-test reports and emulator logs as a 30-day artifact even when instrumentation fails.
- This does not emulate real radio behavior or prove physical microphone/audio quality; two-phone acceptance remains outstanding.

## 2026-10-15 — Transport stale-frame isolation

- Re-check the Wi-Fi Direct operation generation, current socket identity, and transport state after a frame read completes and before publishing it. This closes a race where a blocking read could finish on an obsolete connection attempt.
- Discard and zero frames that fail the stale-session guard.
- Add deterministic JVM tests for current-session acceptance and stale generation/socket/state rejection.
- Physical-device stop/reconnect race testing remains required; no microphone DSP or wire-protocol changes were made.

## 2026-10-15 — AudioTrack playback lifecycle hardening

- Reject a new playback start while a previous playback worker is still alive; clean up a dead worker's retained track before constructing another one.
- Treat unexpected exceptions in the playback worker as playback failures and always clear the running state and zero temporary PCM buffers on exit.
- Interrupt the playback worker during teardown, wait for it to exit before normal track release, and use a bounded forced-release fallback if a vendor call does not return promptly. Retain the worker reference if it is still alive so a new session cannot overlap its cleanup.
- Register an AudioDeviceCallback to observe output-device additions/removals that are not consistently represented by headset-plug broadcasts, and unregister it on release.
- Add JVM regression coverage for partial AudioTrack.write() accounting and repeated playback-head polling.
- CI does not measure audible or mouth-to-ear latency; physical-device route switching, rapid teardown/restart, and stale-audio tests remain required.

## 2026-10-15 — Raw microphone capture path

- Keep application-level PCM processing disabled between `AudioRecord.read()` and codec input; the capture loop computes a peak level only for UI telemetry and does not rewrite samples.
- Request Android `UNPROCESSED` input only when the device advertises support; otherwise explicitly use `MIC_FALLBACK` and avoid claiming that the source name proves a processing-free hardware path.
- Assemble a complete 20 ms frame across partial positive `AudioRecord.read()` results instead of dropping already-captured samples.
- Retry `MIC_FALLBACK` if an initialized `UNPROCESSED` recorder fails at `startRecording()`. Opus remains lossy compression; device/OEM audio behavior still requires physical validation.


## 2026-10-15 — Bluetooth peer freshness and platform regression coverage

- Track discovery sightings with monotonic elapsed-realtime timestamps. Remove
  non-bonded devices that have not been seen for 120 seconds; bonded devices
  remain in the paired-device cache and are not expired by this policy.
- Prune stale entries when publishing peer results and on discovery-finished
  broadcasts, including scans that find no new peers.
- Add JVM regression tests for API 31+ audio-route decisions and exact TTL
  boundary behavior, plus a source-backed technology-decision record.
- Add a 45-minute CI timeout and compile the release variant in addition to the
  debug APK. Release APK build success does not replace physical-device tests.

## 2026-10-15 — Stop sessions before wire-sequence rollover

- Replace silent uint32 sequence wrap with a per-session monotonic counter.
- End the session at `0xFFFF0000`, before counter exhaustion; a new authenticated
  session starts a new sequence space. No wire-format change is made.
- Add unit tests for monotonic allocation, exhaustion, reset and invalid limits.

## 2026-10-15 — Add gated, optional microphone leveler

- Add a stateful PCM leveler with a 5,500 RMS target, maximum 8× gain,
  a 30,000 peak ceiling, immediate gain reduction, and smoothed gain increase.
- Do not amplify frames below RMS 160. Add a persisted setting to disable
  software gain; disabled processing leaves PCM samples unchanged and resets
  applied gain to unity.
- Add synthetic JVM tests for quiet input, noise-floor guard, disabled
  processing, loud transients, full-scale safety and gain release to silence.
- Real-device checks of platform AEC/NS/AGC interaction, microphone noise,
  perceived loudness and far-field intelligibility remain required.

## 2026-10-14 — Adaptive microphone input level
- **Software gain control:** normalize low-level active PCM speech before encoding,
  complementing Android's optional vendor AGC rather than relying on it alone.
- **Bounded gain:** gradual gain increases target about 5,500 RMS samples with an
  8x maximum (+18 dB); sudden loud input reduces gain immediately and output
  peaks are held below 30,000 to leave headroom.
- **Near-silence guard:** frames below the configured RMS floor are not amplified
  to avoid making electronic/background noise dominate quiet moments.
- **Diagnostics:** every 50 captured frames report mean input RMS, mean/max
  applied gain, and near-silence frame count, without logging audio content.
- **Validation caveat:** deterministic JVM tests cover gain-up, silence guard,
  rapid reduction and peak safety. Input sensitivity and intelligibility still
  need confirmation on the two physical phones; digital gain cannot recover
  speech that is buried below the microphone's noise floor.


## 2026-10-14 — Adaptive playback headroom
- **Default AudioTrack mode:** request 100 ms native output capacity and permit
  up to five PCM frames (100 ms) in the app-fed queue when LOW_LATENCY mode is
  unavailable. This provides headroom for the 80–90 ms scheduling/HAL spikes
  observed in the logs.
- **Real low-latency mode:** retain a three-frame (60 ms) cap if the platform
  actually reports LOW_LATENCY. Queue-pacing logs now report the effective cap,
  rather than the maximum profile for every device.
- **Trade-off:** default-mode playback can add up to about 40 ms of queued output
  versus the former 60 ms profile. This is intended to reduce underruns; it is
  not a measured claim of end-to-end latency or audible improvement.

## 2026-10-14 — PTT audio backpressure and timing diagnostics
- **Bluetooth freshness under congestion:** limit queued outbound audio from six
  frames to three (about 60 ms). When a socket write stalls, the queue now keeps
  newer speech instead of allowing a long stale backlog to accumulate.
- **Inbound media backpressure:** remove the 64-frame SharedFlow receive backlog
  from both transports. Socket readers now wait for the session collector to
  process each frame, propagating pressure to the peer's bounded sender queue
  rather than allowing up to about 1.28 seconds of stale frames to pile up.
- **Stale-frame guard:** before encryption/serialization, drop any dequeued
  audio frame already older than 120 ms and count it with the existing freshness
  drops. This prevents a delayed RFCOMM write from replaying old queued speech.
- **Opus transport profile:** target 32 kbps instead of 40 kbps and enable
  constrained VBR to reduce packet bursts. Android API 26–28 use encoder
  complexity 4 (from 6) to leave more CPU headroom; API 29+ retain complexity 8.
- **Receive diagnostics:** average cadence now excludes intervals longer than
  250 ms and reports those separately as inter-burst gaps. The maximum raw
  interval remains visible, so true long stalls are not hidden.
- **Playback writer:** replace potentially long blocking AudioTrack writes with
  bounded non-blocking submissions. Native write-call time and time waiting for
  output capacity are logged independently; a write submission that misses its deadline fails within
  250 ms rather than pinning the audio worker indefinitely.
- **Playback queue timeout:** reduce the output-head pacing timeout from 1 s to
  500 ms so an unhealthy output path does not keep stale speech queued for too long.
- **Validation status:** code and regression-test expectations are updated.
  CI must pass before the change is considered build-verified; audible latency,
  intelligibility, and hardware-specific Bluetooth behavior are not claimed
  without physical-device evidence.

## 2026-10-14 — AudioTrack startup-threshold deadlock fix
- **Playback startup:** the queue previously capped at 60 ms even when an
  AudioTrack's default streaming start threshold was its full 64–80 ms buffer.
  This could prevent the playback head from starting, then end the session when
  the queue wait timed out. Reduce the effective PCM buffer where supported,
  set a 40 ms start threshold on API 31+, and round legacy fallback limits up
  to a full PCM-frame boundary at or above the effective start threshold.
- **Validation status:** unit tests cover queue-limit calculation. The new APK
  still needs fresh playback tests on API 27 and API 36; a successful build is
  not proof of audible output or acceptable latency.

## 2026-10-14 — Real-time audio backpressure hardening
- **Android 8/9 audio compatibility:** use Opus encoder complexity 6 on API 26–28
  and complexity 8 on API 29+ to lower CPU work, retaining 48 kHz mono, 20 ms
  frames, and 40 kbps. If a legacy OEM cannot construct/initialize
  VOICE_COMMUNICATION capture, try MIC once as a compatibility fallback.

- **Session lifecycle diagnostics:** correlate connection attempts with a
  process-local attempt counter and monotonic elapsed durations for transport
  connection, handshake start, successful session entry, and teardown. Logs
  deliberately omit peer names, addresses, SAS codes, key material, and audio.


- **Bluetooth RFCOMM write watchdog:** close the matching active socket if a
  blocking stream write remains stalled for 350 ms. This bounds how long the
  sender can remain stuck behind a bad write; the session must reconnect and
  authenticate again after a triggered timeout.
- **Cancellation cleanup:** cancelling a send also initiates cleanup for that
  exact socket instead of leaving a blocking stream write orphaned.
- **Race regression tests:** added deterministic completion/timeout/abort cases
  and a 100-iteration concurrent completion-versus-timeout test.
- **Playback backlog bound (preceding commit):** cap application-fed PCM in
  AudioTrack at three 20 ms frames and report pacing waits separately from
  native write timing.
- **HS-12 transport-loss teardown test:** exercise a secure, active PTT session
  and verify both sides stop capture/playback, clear floor/SAS state, and return
  to IDLE after a socket loss. This tests session recovery, not radio behavior.
- **Validation caveat:** the 350 ms threshold is an experiment for real-device
  validation, not an end-to-end audio latency measurement or proof of improved
  speech quality.

## 2026-10-09 — Security hardening & modernization

### Fixed (HS-01…HS-11, with regression tests)

- **HS-01 (HIGH):** Inbound frames are now AEAD-authenticated *before* the
  replay window, liveness timestamp, or floor state may change. Previously
  `replay.accept()` and `lastPeerSeen` updated before tag verification, and
  out-of-floor audio was dropped without authentication.
- **HS-02 (HIGH):** All outbound messages now flow through a single bounded
  channel (capacity 256) with one consumer that allocates sequences and
  writes in FIFO order. Eliminates the `sendSeq++` race and the per-frame
  coroutine spawn. Audio drops (counted) on overflow; control is never
  expected to overflow.
- **HS-03 (MEDIUM):** Teardown is now one explicit, idempotent, ordered
  routine guarded by a mutex: stop sender → stop audio → cancel jobs →
  wipe keys → disconnect transport → reset state. `close()` (from
  `Service.onDestroy`) does synchronous critical cleanup (audio, keys)
  without depending on the cancelling service scope.
- **HS-04 (MEDIUM):** `FrameException` from `FramedSocket.readFrame()` is now
  caught in both transport reader loops and routed through the common
  disconnect path (previously stranded the transport in CONNECTED).
- **HS-05 (MEDIUM):** `enterSession()` now checks the `startPlayback()`
  result; on failure the session rolls back with `PLAYBACK_UNAVAILABLE`
  instead of a fake IN_SESSION.
- **HS-06 (MEDIUM):** Bluetooth `connect()` now runs on `Dispatchers.IO`
  with a watchdog that *closes* the socket on timeout (which unblocks the
  blocking connect — `withTimeout` alone cannot). An `AtomicReference`
  prevents closing a newer socket.
- **HS-07 (MEDIUM):** Handshake (30 s) and SAS-confirm (120 s) deadlines
  added; both fail closed. A monotonic `sessionGeneration` guards async
  callbacks against stale-session mutation.
- **HS-08 (MEDIUM/LOW):** Wall-clock timestamp validation removed. Two
  offline phones with different manual clocks can now connect; anti-replay
  relies on AEAD + sequences.
- **HS-09 (MEDIUM/LOW):** `AudioRecord.read()` errors are classified:
  `ERROR_DEAD_OBJECT`/invalid-op are fatal (stop, no spin); transient
  errors back off with a bounded retry count (10).
- **HS-10 (LOW):** Jitter buffer validates staleness/duplicates *before*
  evicting; a stale frame at a full buffer no longer evicts a useful frame.
- **HS-11 (LOW):** Bonded-device cache is always reconciled; a successfully
  empty bonded set clears the UI (only permission failure keeps the old
  cache).

### Security / privacy

- Diagnostic log redacts Bluetooth/Wi-Fi MAC addresses before storage (M1).
- `networkSecurityConfig` explicitly disables cleartext traffic (L13).
- GitHub Actions pinned to commit SHAs (M2); `contents: read`,
  concurrency group, APK SHA-256 checksum published (Phase 8).

### Toolchain (verified 2026-10-09)

- AGP 8.10.1 → **8.13.2** (latest 8.x, Google Maven)
- Kotlin 2.0.20 → **2.1.20**
- Compose BOM 2024.10.00 → **2025.04.00**
- core-ktx 1.13.1 → 1.16.0, lifecycle 2.8.6 → 2.9.1,
  activity-compose 1.9.2 → 1.10.1, datastore 1.1.1 → 1.1.2,
  coroutines 1.8.1 → 1.10.2
- Gradle wrapper stays 8.14.6 (satisfies AGP 8.13.2 ≥ 8.13); JDK 17.
- AGP 9.x / Kotlin 2.4.x intentionally not adopted (KGP model change;
  migration not yet validated).

### Tests

- 75 JVM unit tests (was 64): new `SessionSecurityTest` (HS-01/02/05/07),
  new HS-10 jitter-buffer cases, HS-08 clock-skew cases updated.
- All pass; lint clean (see CI).

### Known limitations (not verified)

- No physical-device testing in this pass: Bluetooth/Wi-Fi Direct
  interop, SAS UX, PTT latency, and audio routing still require two real
  phones (see `docs/TEST_PLAN.md` §2).
- No independent security audit; external review recommended.
