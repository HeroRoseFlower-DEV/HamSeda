# Build and release security

Last reviewed: 2026-12-17. This document describes the controls actually
enforced by the repository workflows. Version values are maintained in
[BUILD_METADATA.md](BUILD_METADATA.md).

## 1. Dependency locking

The root Gradle build enables locking for every resolvable configuration in
the root project and all subprojects. The `resolveAndLockAll` task resolves
directly resolvable configurations in each project's own task context. It
intentionally excludes Test- and Lint-related configurations from raw
resolution because AGP may require variant-aware artifact selection. The
bootstrap command therefore also runs unit-test, lint, debug/release build,
and `:app:assembleAndroidTest` tasks so those configurations are locked
through their normal consumers. The resulting lock state is committed as:

- `app/gradle.lockfile` — Android application dependency configurations.
  
The root project has no project dependency configurations, so Gradle does not
generate a separate root `gradle.lockfile`. Plugin artifact bytes remain
covered by `gradle/verification-metadata.xml`.

Once the generated app lockfile is committed, strict lock mode is enabled for
normal builds. If a configuration has no
recorded lock state, or its resolved module versions change, dependency
resolution fails. Plugin versions declared through the Gradle plugins DSL
are explicitly versioned in `gradle/libs.versions.toml`; their downloaded
artifacts are covered by dependency verification.

To intentionally update dependencies, first review the requested direct
version change and its compatibility notes. Then regenerate both lock and
verification state:

```bash
./gradlew resolveAndLockAll :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleAndroidTest :app:lintRelease :app:assembleRelease :app:bundleRelease --write-locks --write-verification-metadata sha256
```

Review the complete lockfile and verification-metadata diffs before
committing. Do not regenerate these files automatically in ordinary CI,
and do not treat a newly generated checksum as proof of upstream identity.

## 2. Gradle dependency verification

`gradle/verification-metadata.xml` enables SHA-256 verification globally.
Gradle verifies downloaded dependency artifacts, repository metadata and
plugin artifacts. The file is generated from every resolvable project
configuration by the same `resolveAndLockAll` task.

The checksum file is committed and reviewed. If an artifact's bytes change
without a corresponding reviewed metadata update, Gradle fails resolution
instead of silently using the changed file. This is integrity verification
against the repository's reviewed baseline; SHA-256 alone does not establish
the publisher's identity or replace upstream signature review.

## 3. Build workflow

The read-only Android workflow:

1. Checks out source with an action pinned to a full commit SHA.
2. Installs Eclipse Temurin JDK 17 and a SHA-pinned Gradle setup action.
3. Installs exact Android platform, build-tools, NDK and SDK CMake packages;
   installs Kitware CMake 4.5.1 only after validating its archive SHA-256.
4. Verifies the Gradle wrapper JAR and Gradle distribution checksum.
5. Checks the documented toolchain values, lockfiles, dependency-verification
   metadata and pinned third-party action references.
6. Resolves every project configuration under strict dependency locking and
   Gradle artifact verification before compiling.
7. Runs unit tests, lint, debug APK assembly, instrumentation compilation and
   API 35 emulator instrumentation; the workflow also validates all four
   native ABIs and 16 KiB ELF / ZIP alignment.

The workflow has repository contents read-only permissions. Third-party
actions are pinned to full 40-character commit SHAs.

## 4. Release workflow

The release workflow follows a separate gated path:

1. The CI gate requires a successful Android workflow run for the exact tagged
   commit SHA.
2. The release job starts with contents read-only. Only the publishing job
   receives contents write permission.
3. The wrapper JAR is checked before Gradle executes. Release notes, tag syntax,
   app versionName/versionCode and version-code progression are validated.
4. Signing secrets are checked before the temporary keystore is created.
   The keystore is written under the runner temporary directory with
   restrictive permissions and is removed by an `always()` cleanup step.
5. Unit tests, release lint, source/documentation consistency checks, signed
   release APK assembly and AAB assembly run on the exact release source.
6. The APK signature is verified with apksigner; the AAB must contain a
   signature block and pass jarsigner verification. Native ABI and 16 KiB
   alignment checks are repeated on the release APK.
7. APK and AAB receive SHA-256 checksums. The release publishes only the
   explicitly named APK, AAB and checksum manifest.

The workflow does not print signing passwords or private-key contents. The
keystore is not committed to Git.

## 5. Remaining operational considerations

- `HAMSEDA_CERT_SHA256` enables release-certificate fingerprint pinning.
  At present the workflow warns and continues when this optional secret is
  absent. Configure this secret to make the expected release-certificate
  identity mandatory for publication; the current behavior is not equivalent
  to mandatory certificate pinning.
- SHA-256 dependency verification protects the exact reviewed artifact bytes,
  but the baseline still needs provenance review when it is first generated
  or deliberately updated.
- CI emulator tests are not a replacement for physical-device release testing.
