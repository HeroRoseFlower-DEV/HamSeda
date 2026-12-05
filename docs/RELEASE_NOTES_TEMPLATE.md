# HamSeda v1.2

HamSeda is an offline, two-phone Android communication app. This release is built from the repository's v1.2 source (versionCode 3).

## Highlights
- Push-to-talk voice communication and text conversations over a direct phone-to-phone connection.
- Wi-Fi Direct and Bluetooth Classic transport options; no internet, router, central server, account, or relay phone is required.
- Message replies, emoji reactions, typing indicators, delivery/read receipts, and local message search.
- Direct image and file transfer with an 8 MiB per-file limit.
- Opus voice encoding and six-digit first-pairing verification.
- Session traffic is protected by authenticated AES-GCM encryption. Stored message text and text labels use AES-256-GCM with an app-specific Android Keystore key.

## Compatibility and permissions
- Minimum supported platform: Android 8.0 (API 26).
- Both phones must use compatible builds implementing wire protocol v7; protocol v5 and v6 builds are not compatible.
- Android 8 and 9 control Wi-Fi channel selection at the OS/vendor level; the app cannot reliably enforce or verify 2.4 GHz operation on those versions.
- Android permission behavior and radio availability vary by OS version and device manufacturer. Grant the permissions requested by Android for the selected connection method and microphone use.
- No fixed communication range or audio quality is guaranteed; results depend on device hardware, radio interference, software versions, and environment.

## Security and privacy
- Session traffic is protected in transit after pairing and six-digit code verification.
- Message text and stored text labels are encrypted at rest using AES-256-GCM and an app-specific Android Keystore key.
- Attachments and profile photos are stored in app-private storage, but their file contents are not encrypted at rest by HamSeda. Their transfer is encrypted in transit.
- HamSeda has not undergone an independent security audit. Automated tests are not a substitute for an independent security assessment.

## Known issues
- End-to-end acceptance testing on two physical phones, including Wi-Fi Direct, Bluetooth Classic, secure pairing/reconnection, microphone capture, playback, route changes, and background/foreground lifecycle, has not been fully documented as passed for this release.
- Full physical-device validation of file transfers across file sizes and disconnect/reconnect scenarios remains outstanding.
- Android 37+ local-network permission behavior requires validation on actual devices; emulator or build success alone does not establish that behavior.
- HamSeda is intended for direct communication between two phones and is not emergency communication equipment.

## Verification
- Automated CI: GitHub Actions run 47578567646 passed on commit 01171abfa49d8deb0ab34f732b30deec34c3e818. The run completed the repository's consistency checks, unit tests, lint, and debug APK build. It is not evidence of physical-device acceptance testing or a signed release build.
- Physical-device test record: no complete two-phone acceptance record is currently available; see the outstanding items above.
- Release artifacts and their SHA-256 manifest: will be attached to this GitHub Release only after the release workflow successfully builds and verifies the signed APK and AAB.
