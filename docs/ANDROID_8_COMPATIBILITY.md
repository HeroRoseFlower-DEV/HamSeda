# Android 8+ compatibility profile

## Supported platform floor

- `minSdk = 26` (Android 8.0 / Oreo).
- `targetSdk = 37` to comply with the current Android 17 local-network access model.
- The minimum is intentionally not lower than API 26: the app uses `AudioFocusRequest.Builder` and `java.nio.file.Files` for the audio/file-transfer paths, both available from API 26. Supporting API 25 or earlier would require separate compatibility implementations, not just a manifest change.

## Radio transports

| Platform | Primary path | Fallback / limitation |
|---|---|---|
| API 26–28 | Wi-Fi Direct using the legacy `WifiP2pConfig` API | Android does not expose the public group-band selector or the public group-frequency getter. The app cannot guarantee or verify a 2.4 GHz-only P2P group on these releases. Bluetooth Classic RFCOMM remains available where the device supports it. |
| API 29–30 | Wi-Fi Direct with the public 2.4 GHz group-band request and negotiated-frequency check | BLE Coded-PHY long-range is used only when both the API and adapter capabilities support it; otherwise use Bluetooth Classic. |
| API 31–32 | Same 2.4 GHz Wi-Fi Direct policy | Runtime Bluetooth permissions are required. Wi-Fi Direct still uses the paired precise/approximate location permission request. |
| API 33–36 | Wi-Fi Direct with `NEARBY_WIFI_DEVICES` | Bluetooth uses `BLUETOOTH_SCAN` and `BLUETOOTH_CONNECT`. |
| API 37+ | Same radio paths, plus explicit local-network permission before the P2P TCP socket is opened | A denied `ACCESS_LOCAL_NETWORK` permission blocks the Wi-Fi Direct socket; Bluetooth does not depend on it. |

**2.4 GHz caveat:** the app deliberately does not use hidden APIs or reflection to force or inspect the band on Android 8/9. It keeps Wi-Fi Direct available there as best-effort because the public platform API cannot prove the group is on 2.4 GHz. A strict 2.4 GHz guarantee is available only from API 29 onward in the current public-API implementation. If strict band enforcement is non-negotiable on API 26–28, Bluetooth Classic is the safe fallback; Wi-Fi Direct must not be represented as guaranteed 2.4 GHz on those releases.

## Permission policy

- API 26–30: `ACCESS_FINE_LOCATION` is used for Wi-Fi Direct and Bluetooth discovery.
- API 31–32: request `ACCESS_FINE_LOCATION` and `ACCESS_COARSE_LOCATION` together, plus Bluetooth runtime permissions.
- API 33+: use `NEARBY_WIFI_DEVICES` and the modern Bluetooth permissions rather than location for nearby-radio discovery.
- Every supported release requires `RECORD_AUDIO` before voice capture.
- API 37+ requires `ACCESS_LOCAL_NETWORK` before opening a Wi-Fi Direct TCP connection.
- API 26–28 do not request `WRITE_EXTERNAL_STORAGE` at app launch. It is requested only after explicit acceptance of an incoming file when the default public Downloads location is selected. A user-selected SAF destination does not require broad storage permission.
- `BLUETOOTH_ADVERTISE` is requested only when the user explicitly starts Bluetooth incoming-wait/discoverable mode.

## Audio compatibility

- Voice frames remain 48 kHz, mono, PCM16, 20 ms and use the packaged native libopus implementation; no runtime codec download is required.
- Opus starts at complexity 10 on every supported Android version (libopus default maximum). Runtime measurement of encoder CPU/wall-time P95 adapts the live encoder between 4 and 10 according to the actual SoC, load and thermal state; Android version is not used as a CPU-speed proxy. See `docs/OPUS_COMPLEXITY_POLICY.md`.
- Capture prefers `UNPROCESSED` only when the device advertises support and falls back to `MIC_FALLBACK` if the OEM audio HAL cannot initialize it.
- Newer audio-routing APIs are guarded by API checks; pre-API 31 uses the legacy routing/SCO path.
- Software AEC, noise suppression, gain, and normalization are not assumed to be available or applied. Actual microphone and speaker behavior must be validated on each physical device/OEM.

## Background and file transfer

- Android 8+ voice sessions use the foreground-service path and an ongoing session notification; API 29+ microphone foreground-service typing is guarded by platform level.
- File transfer uses the existing authenticated Wi-Fi Direct session and mutually authenticated TLS; it is not sent over the Bluetooth RFCOMM fallback.
- API 29+ saves to MediaStore Downloads with pending-file publication.
- API 26–28 uses a temporary file and publishes it only after validation; default public Downloads requires the deferred storage grant, while SAF custom folders use the persisted document-tree permission.
- The app keeps the same wire protocol and cryptographic handshake across supported API levels.

## Validation status and limits

- JVM policy tests cover API 26, 28, 29, 30, 31, 32, 33, 36 and 37.
- The normal PR workflow continues to run its recent-API emulator suite. A separate API 26 emulator smoke suite runs only on manual workflow dispatch to avoid slowing routine PR checks.
- Emulator success does not prove Wi-Fi Direct negotiation, Bluetooth radio behavior, screen-off operation, microphone sensitivity, audio quality, range, or two-phone interoperability. Those remain unverified until tested on real devices from at least two vendors.
