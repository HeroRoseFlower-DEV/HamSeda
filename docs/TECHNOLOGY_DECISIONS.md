# HamSeda Technology Decisions

Decision record for the connectivity, audio, and platform APIs HamSeda uses.
Last reviewed: 2026-12-17. Each section states what the code actually does
— not what the phone hardware might support — with official sources and the
reason the alternative was not chosen.

Mandatory product constraints for every option below: no server, no cloud,
works with no internet, works on phones without Google Play Services where
feasible, secure application-layer peer authentication, low-latency
one-to-one push-to-talk, APK built by GitHub Actions.

---

## 1. Wi-Fi Direct — primary transport, Android 8+ (ADOPTED)

- **Android 10+ band policy:** `WifiP2pConfig.Builder.setGroupOperatingBand(GROUP_OWNER_BAND_2GHZ)` is applied to every outgoing group request. After group formation the app independently reads `WifiP2pGroup.frequency` and refuses the session unless it is verifiably within 2400–2500 MHz.
- **Android 8/9 compatibility:** Wi-Fi Direct remains available using the legacy `WifiP2pConfig()` constructor with WPS-PBC. Android chooses the operating channel. `WifiP2pGroup.getFrequency()` is also API 29+, so on Android 8/9 the channel cannot be queried through this public API; the app accepts the OS-selected group instead of rejecting an unverified frequency. This is best-effort compatibility, not a guarantee that the group is 2.4 GHz. Public band selection was added in API 29; hidden APIs/reflection are not used.
- **Band selection:** Android 10+ is fixed to 2.4 GHz. On Android 8/9 the channel is selected by the operating system and cannot be forced through the public API.

- **Runtime permissions:** API 26–30 request `ACCESS_FINE_LOCATION` for Wi-Fi Direct and Bluetooth discovery; API 31–32 request fine + coarse location together with Bluetooth scan/connect; API 33+ use `NEARBY_WIFI_DEVICES` plus Bluetooth scan/connect. The app checks Location Mode because Android documents that P2P discovery/peer-list APIs still require it. It does not collect or transmit coordinates. On API 37+, `ACCESS_LOCAL_NETWORK` is checked before opening the P2P TCP socket. Android 8/9 do not request `WRITE_EXTERNAL_STORAGE` at startup; it is deferred until the receiver accepts a file for the public Downloads destination.
- **API family:** `android.net.wifi.p2p.WifiP2pManager` (public Android Wi-Fi
  P2P / Wi-Fi Direct framework API).
- **What the code does** (`transport/WifiDirectTransport.kt`):
  `initialize()` with channel-loss callback → `discoverPeers()` →
  `requestPeers()` → `connect()` with `WifiP2pConfig.Builder` on API 29+ and the legacy
  `WifiP2pConfig()` constructor + WPS-PBC on API 26–28 → group-owner negotiation →
  local TCP socket (`ServerSocket` on the owner, `Socket` to the owner
  address on the client, port 8988) → `FramedSocket` → ECDH handshake →
  SAS confirm → voice.
- **Connection-state signal:** since 2026-10-09 the deprecated
  `EXTRA_NETWORK_INFO`/`NetworkInfo` path is removed; the
  `WIFI_P2P_CONNECTION_CHANGED_ACTION` handler queries
  `requestConnectionInfo()` directly (bounded 5 s) and branches on
  `WifiP2pInfo.groupFormed`. A transport is *connected* only after a valid
  local TCP socket exists; it is *secure/ready* only after the handshake
  and SAS confirmation.
- **What this is NOT:** the API does not pin Wi-Fi 5/6/6E/7. Those are
  radio/PHY capabilities of the device and driver. `WifiP2pManager` API
  level ≠ Wi-Fi standard version. Do not claim a Wi-Fi generation.
- **Sources:**
  - https://developer.android.com/develop/connectivity/wifi/wifi-direct
  - https://developer.android.com/develop/connectivity/wifi/nsd-wifi-direct

### 1a. Wi-Fi Aware / NAN (EVALUATED — not adopted)

- `android.net.wifi.aware.WifiAwareManager` (Neighbor Awareness Networking)
  offers device/service discovery and data paths without a P2P group.
- **Why not:** narrower device support than Wi-Fi Direct (requires
  hardware/driver NAN support; many phones lack it), a second
  discovery+connection state machine to maintain, and no proven benefit
  for this use case — Wi-Fi Direct already provides the needed
  high-bandwidth local socket. Revisit only if device tests show Wi-Fi
  Direct failing on a class of devices where Aware works.
- **Source:** https://developer.android.com/develop/connectivity/wifi/wifi-aware

### 1b. Nearby Connections API (EVALUATED — rejected)

- Google's `com.google.android.gms.nearby.connection` offers P2P with
  simpler UX, but it **requires Google Play Services**.
- **Why not:** violates the no-GMS / works-without-Play-Services
  constraint and the offline-device-coverage goal. Not a drop-in
  substitute; rejected on architecture grounds, not novelty.

### 1c. WifiNetworkSpecifier / Local-Only Hotspot (EVALUATED — rejected)

- These solve *app-requested infrastructure Wi-Fi* scenarios
  (connecting to a known AP), not peer discovery between two equal
  phones. Not substitutes for Wi-Fi Direct P2P.

---

## 2. Bluetooth hybrid — LE Coded PHY + secure L2CAP CoC, with Classic fallback (ADOPTED)

- **Preferred path (API 29+ when supported):** LE extended advertising and scanning are requested on `PHY_LE_CODED`; the app asks both controllers for LE Coded PHY with S=8 and logs the actual PHY callbacks. High advertising TX power and a short advertising interval are requested. These settings are requests only: Android documents that local/remote controllers and other applications can override the preferred PHY.
- **Voice data path:** a short GATT control link publishes the dynamically allocated PSM, then the app opens Android's secure LE L2CAP Connection-oriented Channel (CoC). Android documents this socket as LE-only, authenticated and encrypted. The existing HamSeda ECDH/SAS/AES-GCM handshake remains in place above it; GATT characteristic data is not used as the voice stream.
- **Compatibility:** the LE Coded PHY and Extended Advertising capability APIs, plus extended advertising itself, are available from API 26 when supported by the controller. However, the secure LE L2CAP CoC socket methods used for the voice data path (`BluetoothDevice.createL2capChannel` / `BluetoothAdapter.listenUsingL2capChannel`) were added in API 29. Therefore this implementation enables the LE long-range transport only on API 29+; Android 8/9 and devices lacking either controller feature use the existing Classic RFCOMM path.
- **Automatic fallback:** when the same peer was discovered over Classic and the LE CoC setup fails, the client retries that peer through RFCOMM instead of immediately ending the session.
- **Scope:** this remains a single two-phone session. No mesh, relay, forwarding, or third-device routing is introduced.
- **Sources:**
  - https://developer.android.com/reference/android/bluetooth/BluetoothAdapter#isLeCodedPhySupported()
  - https://developer.android.com/reference/android/bluetooth/BluetoothGatt#setPreferredPhy(int,int,int)
  - https://developer.android.com/reference/android/bluetooth/BluetoothAdapter#listenUsingL2capChannel()
  - https://developer.android.com/reference/android/bluetooth/BluetoothDevice#createL2capChannel(int)

## 2a. Bluetooth Classic RFCOMM — compatibility fallback (ADOPTED)

- **API family:** `android.bluetooth.*` Classic BR/EDR:
  `BluetoothAdapter.startDiscovery()` / `cancelDiscovery()` /
  `bondedDevices`, `BluetoothDevice.createRfcommSocketToServiceRecord(UUID)`,
  `BluetoothAdapter.listenUsingRfcommWithServiceRecord()` +
  `BluetoothServerSocket.accept()`.
- **What this is NOT:** not BLE GATT, not LE Audio. The app does not pin
  "Bluetooth 5.x" — the Bluetooth Core version is a property of the phone
  hardware, Android version, vendor stack and firmware. Android exposes no
  app-level setting to force a Bluetooth version. Do not claim one.
- **Discoverability:** Classic inquiry only finds *discoverable* phones.
  The app requests system-managed discoverability via
  `ACTION_REQUEST_DISCOVERABLE` through the Activity Result API
  (`DiscoveryScreen`), honors the finite duration (300 s max), and never
  enables it silently. Permission (`BLUETOOTH_ADVERTISE`) alone does not
  make a device discoverable.
- **Peer model:** bonded devices, discovered devices (with bounded 120 s
  TTL — stale entries expire), and active connections are separate
  concepts in the data model, UI, and diagnostics.
- **Blocking connect:** `BluetoothSocket.connect()` runs on
  `Dispatchers.IO`; a watchdog *closes the socket* on timeout (closing
  unblocks the pending connect — `withTimeout` alone cannot), guarded by
  an `AtomicReference` so a stale watchdog never closes a newer socket.
- **Sources:**
  - https://developer.android.com/develop/connectivity/bluetooth
  - https://developer.android.com/develop/connectivity/bluetooth/bt-permissions

### 2b. GATT notifications for voice (NOT ADOPTED)

- GATT is used only for the short PSM control exchange. Live audio does not
  travel as notifications/characteristic fragments; the app uses L2CAP CoC
  as a byte stream to avoid GATT MTU/notification pacing as the media path.

### 2c. Bluetooth LE Audio (EVALUATED — not applicable)

- LE Audio is a *system audio profile family* (broadcast/unicast audio to
  headsets), not a generic bidirectional application socket. Android
  exposes no public API to stream app-defined encrypted frames between
  two app instances over LE Audio. Not a candidate; do not claim it.

### 2d. Companion Device Manager (EVALUATED — not adopted)

- `android.companion.CompanionDeviceManager` gives a system-mediated
  association/pairing UX.
- **Why not:** it is an association UI aid, not a replacement for
  general discovery or for RFCOMM data sockets, and it does not remove
  the need for the Classic flow HamSeda already implements. Documented
  here so a future pairing-UX improvement can revisit it.

---

## 3. Broadcast receiver export flags (ADOPTED)

- All context-registered receivers specify an explicit export flag on API 33+
  (required when targeting API 34+ to avoid `SecurityException`).
- `AudioEngine`'s audio-route receiver (`ACTION_HEADSET_PLUG`,
  `ACTION_AUDIO_BECOMING_NOISY`, `ACTION_SCO_AUDIO_STATE_UPDATED`) uses
  `Context.RECEIVER_NOT_EXPORTED`.
- `BluetoothTransport` and `WifiDirectTransport` use
  `Context.RECEIVER_EXPORTED` because `ACTION_FOUND` and Wi-Fi P2P module
  broadcasts may originate from the privileged Bluetooth/Wi-Fi module UIDs
  rather than `android`'s system UID (causing `RECEIVER_NOT_EXPORTED` to
  silently drop them on modern Android). Intent extras from exported receivers
  are treated as untrusted: Wi-Fi Direct queries `WifiP2pManager` directly for
  authoritative state, and peer identity is enforced solely by the
  cryptographic handshake.
- **Source:** Android 13/14 behavior changes,
  https://developer.android.com/about/versions/14/behavior-changes-14

---

## 4. Audio routing (ADOPTED)

- Capture/playback use the supported builder APIs: `AudioRecord.Builder`
  / `AudioTrack.Builder` with `VOICE_COMMUNICATION`, 48 kHz mono PCM16,
  20 ms frames. These were already modern; retained.
- **Endpoint selection:** on API 31+, `AudioManager.availableCommunicationDevices`
  + `setCommunicationDevice()` / `clearCommunicationDevice()` explicitly
  choose the route (wired > BT SCO > speaker/earpiece); on API 26–30 the
  legacy `isSpeakerphoneOn` path is kept. `MODE_IN_COMMUNICATION` is set
  in both paths. The deprecated `isWiredHeadsetOn` is no longer used on
  API 31+.
- **Not adopted:** Oboe/AAudio. Voice I/O uses `AudioRecord`/`AudioTrack`;
  only the `libopus 1.6.1` codec uses NDK/CMake (`app/src/main/cpp/`). Revisit
  native audio HAL I/O only with measured device benchmarks.

### 4a. Opus encoder complexity (ADOPTED)

- Use official libopus 1.6.1, `OPUS_APPLICATION_VOIP`, 48 kHz mono, 20 ms
  frames and a 32 kbps target. The `OPUS_SET_COMPLEXITY` range is 0–10;
  10 is the highest computational complexity and libopus default.
- All supported Android APIs start at complexity 10 (libopus's default
  maximum). SDK version is not used as a CPU-speed proxy because OEM updates,
  custom ROMs, thermal state and SoC performance do not map reliably to API level.
- A one-second/50-frame controller measures the encoding thread CPU time
  (`Debug.threadCpuTimeNanos`) and wall time, evaluates P95, and changes
  `OPUS_SET_COMPLEXITY` on the existing encoder without resetting its stream.
  Sustained load lowers complexity; sustained headroom on voiced frames raises
  it slowly. The normal operating floor is 4 to avoid unbounded quality loss.
- The device benchmark runs the same synthetic speech-like stream at complexity
  4–10 and records CPU/wall P50/P95 and packet size. It reports measurements
  rather than asserting emulator-specific thresholds. Physical voice tests
  remain necessary to evaluate intelligibility and clipping.
- Policy, thresholds, implementation and validation: `docs/OPUS_COMPLEXITY_POLICY.md`.

- **Sources:**
  - https://developer.android.com/reference/android/media/AudioManager#setCommunicationDevice(android.media.AudioDeviceInfo)
  - https://developer.android.com/reference/android/media/AudioManager#getAvailableCommunicationDevices()

---

## 5. Cryptography (ADOPTED — standard primitives, audited composition)

- Ephemeral ECDH on NIST P-256 → HKDF-SHA-256 key separation (audio key,
  control key, session id, SAS seed) → AES-256-GCM frames with fresh
  96-bit random nonce per frame; the 29-byte frame header is AEAD
  associated data; replay protection updates only after authentication;
  6-digit SAS is compared by both users before audio flows.
- No custom ciphers, no invented protocols, no network/cloud identity.
  Threat model and frame layout: `docs/PROTOCOL.md`, `SECURITY.md`.
- **Production codec:** upstream Xiph `libopus 1.6.1`, built from the pinned
  source archive with NDK/CMake and loaded through the app's JNI bridge. The
  legacy pure-Java Concentus files under `org/concentus` are retained for
  provenance only and are excluded from the Android production source set;
  they are not the active audio backend. The native source hash and license
  details are recorded alongside `app/src/main/cpp/CMakeLists.txt`.

---

## 6. Build toolchain (REVIEWED 2026-12-17)

The complete, single-source version matrix and integrity pins are maintained
in [docs/BUILD_METADATA.md](BUILD_METADATA.md). CI checks that document against
the actual Gradle catalog, wrapper properties, Android build configuration,
and workflow package declarations.

- Android Gradle Plugin 9.5.3, Gradle Wrapper 9.9.4, Kotlin 2.5.0, and JDK 17.
  AGP's built-in Kotlin support is used; `org.jetbrains.kotlin.android` is
  not applied separately.
- Compose BOM 2026.12.00 and explicitly versioned AndroidX / Kotlin libraries
  are declared in `gradle/libs.versions.toml`; resolved transitive project
  modules are kept in `app/gradle.lockfile`; the root project has no app
dependency configurations that require a separate lockfile.
- Gradle dependency verification uses SHA-256 checksums in
  `gradle/verification-metadata.xml`. It covers downloaded artifacts,
  repository metadata, and Gradle plugin artifacts.
- compileSdk 37.1, targetSdk 37, minSdk 26, Android Build Tools 37.0.0,
  Android NDK 30.0.16248370, and Kitware CMake 4.5.1. The SDK CMake 3.31.6
  package provides Ninja; the exact Ninja and archive hashes are recorded in
  the build metadata and native build guide.
- The Gradle wrapper JAR and distribution ZIP are SHA-256 checked. All
  third-party GitHub Actions are pinned to full commit SHAs.
- Build and release responsibilities, permissions, signing flow, lock
  regeneration, and dependency-verification updates are documented in
  `docs/BUILD_SECURITY.md`.

Avoid copying individual version numbers into other decision records. Update
the source-of-truth metadata and its CI consistency checks together whenever
the toolchain changes.
