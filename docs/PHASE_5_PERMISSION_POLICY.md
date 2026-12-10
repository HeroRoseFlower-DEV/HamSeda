# Phase 5 — Runtime permission policy and Android 17 local-network readiness

## Goal

Keep first-run permissions limited to the features needed for nearby discovery, voice, and a direct Wi-Fi session. Preserve the Android 8 minimum (API 26), use the correct legacy location permissions, and handle Android 17's `ACCESS_LOCAL_NETWORK` requirement without requesting newer permissions on older releases.

## Runtime policy

- API 26–30: request `ACCESS_FINE_LOCATION` for Wi-Fi Direct and Bluetooth discovery. Android 8/9 do not use `ACCESS_COARSE_LOCATION` as a substitute for the required precise-location grant.
- API 31–32: request `ACCESS_FINE_LOCATION` and `ACCESS_COARSE_LOCATION` together, as required by Android 12's approximate/precise location request model; also request `BLUETOOTH_SCAN` and `BLUETOOTH_CONNECT`.
- API 33–36: use `NEARBY_WIFI_DEVICES` for Wi-Fi Direct and the Android 12+ Bluetooth permissions; do not request location for these discovery operations.
- API 37+: additionally request `ACCESS_LOCAL_NETWORK` before opening the Wi-Fi Direct TCP socket.
- All supported API levels: request `RECORD_AUDIO` before voice features are available. Request `BLUETOOTH_ADVERTISE` only when the user explicitly starts Bluetooth incoming-wait/discoverable mode.
- Android 8/9: do not request `WRITE_EXTERNAL_STORAGE` at startup. Request it only after the receiver accepts an incoming file offer when the default public Downloads directory is selected. A user-selected Storage Access Framework folder does not need this broad permission.

## Implementation

- Keep the version-to-runtime-permission mapping in the pure `PermissionHelper.startupRuntimePermissionNames` policy and test every permission boundary.
- Keep the actual Wi-Fi Direct and Bluetooth transport preflight checks aligned with the startup mapping; discovery must fail clearly rather than call the framework without its required permission.
- Keep `ACCESS_LOCAL_NETWORK` declared and requested only on API 37+.
- Keep legacy Downloads permission handling in the file-accept flow, not the first-run permission gate.
- Keep `BLUETOOTH_ADVERTISE` out of the startup request.
- Do not change the audio protocol, codec profile, cryptographic handshake, or transport wire format as part of permission handling.

## Validation criteria

- [ ] JVM policy tests cover API 26, 28, 29, 30, 31, 32, 33, 36, and 37 plus future-version stability.
- [ ] Android instrumentation uses only runtime permissions valid for the emulator's API level.
- [ ] Unit tests, lint, and debug APK build pass.
- [ ] Instrumentation runs on the minimum API 26 image and a recent API image.
- [ ] Android 8/9 first launch does not request storage permission; accepting a file to Downloads requests it only at that point.
- [ ] Android 8/9 custom SAF destination receives files without `WRITE_EXTERNAL_STORAGE`.
- [ ] Actual API 37 system-dialog behavior, grant/deny/settings recovery, and Wi-Fi Direct TCP connectivity are verified on an API 37 emulator/device before claiming runtime validation.

## Known limits

A pure policy test proves the application's permission mapping, not the platform's actual dialog behavior or hardware discovery. The API 35 emulator does not prove API 37 local-network enforcement. Physical radio, microphone, audio output, OEM battery behavior, and two-phone end-to-end tests must remain **NOT RUN** until supported by device evidence.
