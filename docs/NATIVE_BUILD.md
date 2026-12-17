# Native build and validation

## Pinned toolchain

- Android NDK: `30.0.16248370`.
- CMake: Kitware `4.5.1`, installed from the official Linux x86_64 archive.
- CMake archive: `cmake-4.5.1-linux-x86_64.tar.gz`.
- SHA-256: `83b71181fb62b4fe8f26067a9321448572e7a43bd04ff6c7f54a24c33698f16d`.
- Ninja: `ninja` from the Android SDK CMake package `3.31.6`; the CMake 4.5.1 archive is selected by AGP through the generated, untracked `local.properties` entry `cmake.dir`.

The CMake archive is downloaded only by CI, SHA-256 checked before extraction, and installed in the runner temporary directory. For a local Android Studio build, install NDK `30.0.16248370`, download and verify the same Kitware archive, set `cmake.dir` to its extracted root in `local.properties`, and ensure a compatible Ninja executable is on `PATH`. Never commit machine-specific `local.properties`.

The root CMake project keeps `cmake_minimum_required(VERSION 3.22.1)` as its source-compatibility floor. The selected build-tool version is independently pinned to 4.5.1 in the Android Gradle Plugin configuration; the minimum CMake syntax version is not a claim that CI uses CMake 3.22.1.

## Native target and runtime contract

- Official Xiph libopus `1.6.1`, fetched from the versioned source archive and SHA-256 verified.
- Static libopus linked into `libhamseda_opus_jni.so`; no separate libopus shared object is shipped.
- The JNI bridge exposes the existing Kotlin `NativeOpusCodec` methods; the Android instrumentation suite exercises create/encode/decode/FEC/complexity/version/destroy paths.
- The shipped profile remains 48 kHz mono PCM16, 20 ms frames, 32 kbps target, Opus VOIP, DTX and in-band FEC. This phase changes the build tool only; it does not change codec settings, DSP, bitrate, protocol or audio routing.
- All four ABI filters remain enabled: `arm64-v8a`, `armeabi-v7a`, `x86_64`, and `x86`.

## 16 KiB validation

The NDK is r28 or newer, which emits 16 KiB-compatible ELF alignment by default. HamSeda also retains the explicit linker maximum-page-size option in `CMakeLists.txt`. CI checks every packaged `.so`, not only the HamSeda JNI bridge:

1. All four expected ABI directories must be present, each with `libhamseda_opus_jni.so`.
2. Each ELF machine/class must match its ABI.
3. Every ELF `PT_LOAD` segment must use at least 16 KiB alignment and satisfy 16 KiB offset/address congruence.
4. Every uncompressed native library payload in the APK must start at a 16 KiB-aligned ZIP data offset.

The same verifier runs against release APKs. Instrumentation is also executed on the API 35 x86_64 emulator; the manual workflow can exercise API 26. Emulator coverage does not replace physical-device testing.

## Phase 1 baseline before CMake 4.5.1

This baseline was measured from the successful Android workflow for commit `13a5f2e61b3a4ec938ee77db7dd21ee8147a47ab` (run `49940740934`), using NDK `30.0.16248370` and CMake `3.31.6`.

- Universal debug APK: **24,993,492 bytes** (23.836 MiB).
- APK SHA-256: `fb093a3915dc87e2258a5dcffabdacbe769949bf361980f436cae96f311ff89c`.
- Packaged native libraries: 12 total (three per ABI), 2,351,888 bytes combined.
- ABI JNI library sizes: arm64-v8a 591,000 B; armeabi-v7a 447,392 B; x86_64 624,488 B; x86 623,344 B.
- All 12 ELF files passed the 16 KiB segment and uncompressed ZIP payload alignment inspection.

The API 35 x86_64 emulator ran the existing 120-frame-per-level encoder benchmark for complexities 4–10. CPU P95 ranged from 0.799 to 1.560 ms per 20 ms frame; average encoded packet size ranged from 80.4 to 81.7 bytes. Wall-clock P95 was noisier (3.852–30.794 ms) because hosted-emulator scheduling can introduce pauses. These are diagnostic emulator values, not physical handset guarantees or acoustic-quality evidence.

`docs/NATIVE_BUILD_BASELINE.json` contains the exact per-ABI sizes and benchmark values. Every subsequent PR run reports the APK-size and native-library-size deltas and compares the same Opus complexity levels to this baseline.

## Scope of this phase

CMake 4.5.1 is a build-host tool and does not ship inside the APK. No NDK, libopus, JNI API, ABI, runtime codec profile, audio routing, or protocol change is intended. Any APK-size change must therefore be explained by the produced build artifacts, not assumed from the CMake version itself.
