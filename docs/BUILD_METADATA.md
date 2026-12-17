# Build metadata and toolchain baseline

The values in this file are the maintainer-facing source of truth for the
Android build and release toolchain. `.github/scripts/verify-consistency.sh`
checks each value against the build files and workflows.

## Application and Android toolchain

| Field | Pinned value |
|---|---|
| Application `versionName` | `1.2` |
| Application `versionCode` | `3` |
| Wire protocol (`Protocol.VERSION`) | `7` |
| Opus target bitrate | `32_000 bps` |
| Minimum Android version | API `26` (Android 8.0) |
| Target Android API | `37` |
| Compile SDK package | `37.1` |
| Android Build Tools | `37.0.0` |
| JDK distribution/version | Eclipse Temurin `17` |
| Android Gradle Plugin | `9.5.3` |
| Gradle Wrapper | `9.9.4` |
| Kotlin / Compose compiler plugin | `2.5.0` |
| Compose BOM | `2026.12.00` |
| Android NDK | `30.0.16248370` |
| CMake selected by AGP | Kitware `4.5.1` |
| SDK CMake package (Ninja provider) | `3.31.6` |
| Ninja bundled with SDK CMake | `1.12.1` |

## Dependency and artifact integrity

| Item | Integrity policy |
|---|---|
| Gradle wrapper JAR | SHA-256 `621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8` |
| Gradle distribution ZIP | SHA-256 `b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b` |
| Kitware CMake 4.5.1 archive | SHA-256 `83b71181fb62b4fe8f26067a9321448572e7a43bd04ff6c7f54a24c33698f16d` |
| Google Fonts v16 binaries | SHA-256 pinned individually in `app/build.gradle.kts` |
| Gradle dependencies and plugin artifacts | SHA-256 checked by `gradle/verification-metadata.xml` |
| Resolved application dependency versions | Locked in `app/gradle.lockfile` |
| GitHub Actions | Each external action pinned to a full 40-character commit SHA |

Exact direct dependency and plugin coordinates live in
`gradle/libs.versions.toml`. Transitive project dependency versions are
captured in the committed app lockfile; the root project has no application
dependency configurations requiring a separate lockfile. The verification metadata protects
downloaded artifact bytes (including plugin artifacts and repository metadata);
the lockfiles protect the resolved project module versions. Neither replaces
the other.

## Updating the toolchain

Update versions deliberately and as one reviewed change. For dependencies,
review the upstream release and compatibility notes, change the version
catalog, regenerate the lock state and verification metadata, inspect the
resulting diffs, then run the full Android and release validation workflows.
Do not hand-edit generated lockfiles or approve a newly generated checksum
without reviewing the dependency coordinates and their provenance.

The user-facing README intentionally excludes these maintainer details.
