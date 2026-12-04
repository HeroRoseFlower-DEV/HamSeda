# Phase 4 — Emulator-executed instrumented tests

## Goal

Execute Android instrumentation tests in GitHub Actions on an Android runtime. Compiling `androidTest` sources is necessary but insufficient: JNI loading, the packaged native library, Android cryptography providers, and activity lifecycle behavior need an Android process.

## CI implementation

The `Build HamSeda APK` workflow executes this phase on **every pull request and push**
(as well as manual runs); emulator installation and execution are not gated behind
`workflow_dispatch`:

1. Installs Android platform-tools, the emulator, and the API 35 Google APIs x86_64 system image.
2. Creates a clean Pixel 2 AVD, starts it headlessly, and waits for `sys.boot_completed=1` with a bounded timeout.
3. Uses AndroidX `GrantPermissionRule` in the instrumentation suite to grant only the runtime permissions needed to keep the first-run permission gate from blocking unrelated lifecycle checks; Gradle installs the APK as part of the connected test task.
4. Executes `:app:connectedDebugAndroidTest` after the existing unit tests, lint, APK builds, and `:app:assembleAndroidTest`.
5. Collects logcat, emulator properties, emulator console output, and connected-test reports; uploads available evidence even if a test fails.
6. Shuts down the emulator during cleanup.

The workflow's third-party actions remain pinned to full commit SHAs. The emulator boot and instrumentation steps have bounded timeouts.

## Instrumented coverage

- App package identity.
- Manifest declarations for microphone, nearby Wi-Fi, Bluetooth scan/connect, and wake-lock permissions.
- MainActivity create/recreate/close lifecycle.
- Platform ECDH P-256, key derivation, and AES-GCM seal/open.
- Actual packaged JNI library load and runtime libopus version.
- 20 ms Opus encode/decode, signal energy/correlation, DTX, in-band FEC behavior, reset, and invalid-input rejection.
- Room v1-to-v3 migration, transactional message DAO behavior, retry identity, and keyset-paged conversation history.
- Private attachment staging, exact-size/SHA-256 verification, and rejection of mismatched file hashes.

Existing JVM tests continue to cover protocol/session state machines, replay/security invariants, and transport framing. Emulator tests supplement those tests; they do not replace them.

## Acceptance criteria

- [x] Workflow schedules emulator boot and `:app:connectedDebugAndroidTest` on every PR/push.
- [x] Every connected instrumentation test passed in [run #518](https://github.com/HeroRoseFlower-DEV/HamSeda/actions/runs/47385233692): 34 tests, 0 failures, 0 errors.
- [x] Connected-test XML, logcat, emulator properties, and console logs are uploaded even when the test step fails.
- [x] Emulator boot and connected-test failures fail the build; failed-run diagnostics are retained when available.
- [x] Physical-device tests remain separately tracked and are never auto-marked passed by emulator results.

## Verified CI execution

- Workflow run: [#518 — Build HamSeda APK](https://github.com/HeroRoseFlower-DEV/HamSeda/actions/runs/47385233692)
- Commit: `53f4634a4b64fef5878052266f4f1191f8f06aa3`
- Unit tests, lint, debug APK build, and Android instrumentation compilation: **passed**.
- API 35 Google APIs x86_64 emulator: booted successfully.
- `:app:connectedDebugAndroidTest`: **34 test cases, 0 failures, 0 errors**.
- Connected-test XML validation: passed; report XML existed and contained executed test cases.
- Instrumented-test XML, logcat, emulator properties, and emulator console logs: uploaded as `HamSeda-instrumented-test-results`.
- Debug APK: uploaded as `HamSeda-debug-apk`; all four JNI ABIs and 16 KiB ELF LOAD alignment checks passed.

This evidence applies to the API 35 emulator and the exact commit above. It does not establish API 37 runtime permission behavior or any physical two-phone/radio behavior.

## Known limits

- API 35 emulator coverage does not validate Android 17/API 37 `ACCESS_LOCAL_NETWORK` runtime enforcement.
- The emulator cannot establish real Wi-Fi Direct or Bluetooth Classic discovery/range/reconnect behavior between two independent phones.
- Emulator tests do not prove microphone hardware/HAL is free of vendor processing, subjective intelligibility, AudioTrack behavior on OEM devices, or mouth-to-ear latency.
- No software audio gain, filtering, normalization, echo cancellation, noise suppression, or other PCM transformation is introduced by this phase.

## Physical two-phone acceptance checklist

For each case, record both phone models, Android/API levels, APK commit/SHA, transport, timestamped logs, outcome, and notes. Keep any unrun case marked **NOT RUN**.

- [ ] Wi-Fi Direct: discovery, connect, handshake/SAS, bidirectional PTT audio.
- [ ] Bluetooth Classic: discovery/pairing/connect, handshake/SAS, bidirectional PTT audio.
- [ ] Repeat Stop → reconnect at least 10 times; confirm no old-session frame/audio reaches the new session.
- [ ] Run a 60-second session followed by at least 10 PTT bursts; note dropouts and intelligibility.
- [ ] Turn the display off during an active session and confirm the expected bounded behavior.
- [ ] Verify permission denial/regrant flows on a real phone, including API 37 local-network permission where available.
- [ ] Exercise speaker, earpiece, wired headset, and Bluetooth audio output only where the device supports them; record actual route diagnostics.
