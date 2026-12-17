#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
BACKTICK=$'\x60'

fail() {
  echo "::error::$*" >&2
  exit 1
}

extract_one() {
  local label="$1" file="$2" pattern="$3"
  local -a matches=()
  mapfile -t matches < <(sed -nE "s|${pattern}|\\1|p" "$file")
  if [[ ${#matches[@]} -ne 1 || -z "${matches[0]}" ]]; then
    fail "Expected exactly one source value for ${label} in ${file}; found ${#matches[@]}."
  fi
  printf '%s' "${matches[0]}"
}

check_table_row_value() {
  local file="$1" label="$2" value="$3"
  if ! awk -F '|' -v wanted_label="$label" -v wanted_value="$value" '
    function trim(s) {
      sub(/^[[:space:]]+/, "", s)
      sub(/[[:space:]]+$/, "", s)
      return s
    }
    substr($0, 1, 1) == "|" && trim($2) == wanted_label && trim($3) == wanted_value {
      matches++
    }
    END { exit(matches == 1 ? 0 : 1) }
  ' "$file"; then
    fail "Expected exactly one metadata row in ${file} for ${label}=${value}."
  fi
}

APP_VERSION="$(extract_one 'versionName' app/build.gradle.kts '^[[:space:]]*versionName = "([^"]+)".*$')"
APP_CODE="$(extract_one 'versionCode' app/build.gradle.kts '^[[:space:]]*versionCode = ([0-9]+).*$')"
WIRE_VERSION="$(extract_one 'Protocol.VERSION' app/src/main/java/com/hamseda/walkie/proto/Protocol.kt '^[[:space:]]*const val VERSION: Byte = ([0-9]+).*$')"
BITRATE_BPS="$(extract_one 'Opus target bitrate' app/src/main/java/com/hamseda/walkie/audio/OpusCodec.kt '^[[:space:]]*const val DEFAULT_BITRATE_BPS = ([0-9_]+).*$')"
KEY_INFO="$(extract_one 'SessionCrypto.INFO' app/src/main/java/com/hamseda/walkie/crypto/SessionCrypto.kt '^[[:space:]]*private const val INFO = "([^"]+)".*$')"
SAS_INFO="$(extract_one 'SessionCrypto.SAS_INFO' app/src/main/java/com/hamseda/walkie/crypto/SessionCrypto.kt '^[[:space:]]*private const val SAS_INFO = "([^"]+)".*$')"
COMMIT_INFO="$(extract_one 'SessionCrypto.COMMIT_INFO' app/src/main/java/com/hamseda/walkie/crypto/SessionCrypto.kt '^[[:space:]]*private const val COMMIT_INFO = "([^"]+)".*$')"
TRANSCRIPT_INFO="$(extract_one 'SessionCrypto.TRANSCRIPT_INFO' app/src/main/java/com/hamseda/walkie/crypto/SessionCrypto.kt '^[[:space:]]*private const val TRANSCRIPT_INFO = "([^"]+)".*$')"
IDENTITY_PROOF_INFO="$(extract_one 'SessionCrypto.IDENTITY_PROOF_INFO' app/src/main/java/com/hamseda/walkie/crypto/SessionCrypto.kt '^[[:space:]]*private const val IDENTITY_PROOF_INFO = "([^"]+)".*$')"

AGP_VERSION="$(extract_one 'Android Gradle Plugin version' gradle/libs.versions.toml '^[[:space:]]*agp = "([^"]+)".*$')"
KOTLIN_VERSION="$(extract_one 'Kotlin version' gradle/libs.versions.toml '^[[:space:]]*kotlin = "([^"]+)".*$')"
COMPOSE_BOM_VERSION="$(extract_one 'Compose BOM version' gradle/libs.versions.toml '^[[:space:]]*composeBom = "([^"]+)".*$')"
GRADLE_VERSION="$(extract_one 'Gradle wrapper version' gradle/wrapper/gradle-wrapper.properties '^[[:space:]]*distributionUrl=.*gradle-([^/-]+)-bin\.zip.*$')"
GRADLE_DISTRIBUTION_SHA="$(extract_one 'Gradle distribution checksum' gradle/wrapper/gradle-wrapper.properties '^[[:space:]]*distributionSha256Sum=([a-f0-9]{64})$')"
WRAPPER_JAR_SHA="$(extract_one 'Gradle wrapper JAR checksum' .github/workflows/android.yml '^[[:space:]]*echo "([a-f0-9]{64})  gradle/wrapper/gradle-wrapper.jar".*$')"

MIN_SDK="$(extract_one 'minSdk' app/build.gradle.kts '^[[:space:]]*minSdk = ([0-9]+).*$')"
TARGET_SDK="$(extract_one 'targetSdk' app/build.gradle.kts '^[[:space:]]*targetSdk = ([0-9]+).*$')"
COMPILE_SDK="$(extract_one 'compileSdk' app/build.gradle.kts '^[[:space:]]*compileSdk = ([0-9]+).*$')"
COMPILE_SDK_MINOR="$(extract_one 'compileSdkMinor' app/build.gradle.kts '^[[:space:]]*compileSdkMinor = ([0-9]+).*$')"
NDK_VERSION="$(extract_one 'Android NDK version' app/build.gradle.kts '^[[:space:]]*ndkVersion = "([^"]+)".*$')"
CMAKE_VERSION="$(extract_one 'CMake version' app/build.gradle.kts '^[[:space:]]*version = "([^"]+)".*$')"

JDK_VERSION="$(extract_one 'JDK version' .github/workflows/android.yml '^[[:space:]]*java-version: "([^"]+)".*$')"
BUILD_TOOLS_VERSION="$(extract_one 'Android Build Tools version' .github/workflows/android.yml '.*build-tools;([0-9.]+).*$')"
SDK_CMAKE_VERSION="$(extract_one 'SDK CMake version' .github/workflows/android.yml '.*cmake;([0-9.]+).*$')"
RELEASE_SDK_CMAKE_VERSION="$(extract_one 'release SDK CMake version' .github/workflows/release.yml '.*cmake;([0-9.]+).*$')"
NINJA_VERSION="$(extract_one 'Ninja version' .github/scripts/install-cmake.sh '^[[:space:]]*readonly EXPECTED_NINJA_VERSION="([^"]+)".*$')"
CMAKE_ARCHIVE_SHA="$(extract_one 'CMake archive checksum' .github/scripts/install-cmake.sh '^[[:space:]]*readonly CMAKE_SHA256="([a-f0-9]{64})".*$')"

if [[ "$SDK_CMAKE_VERSION" != "$RELEASE_SDK_CMAKE_VERSION" ]]; then
  fail "Android and Release workflows use different SDK CMake/Ninja provider versions."
fi

printf -v APP_VERSION_DOC '%s%s%s' "$BACKTICK" "$APP_VERSION" "$BACKTICK"
printf -v APP_CODE_DOC '%s%s%s' "$BACKTICK" "$APP_CODE" "$BACKTICK"
printf -v WIRE_VERSION_DOC '%s%s%s' "$BACKTICK" "$WIRE_VERSION" "$BACKTICK"
printf -v BITRATE_DOC '%s%s bps%s' "$BACKTICK" "$BITRATE_BPS" "$BACKTICK"
printf -v KEY_INFO_DOC '%s%s%s' "$BACKTICK" "$KEY_INFO" "$BACKTICK"
printf -v SAS_INFO_DOC '%s%s%s' "$BACKTICK" "$SAS_INFO" "$BACKTICK"
printf -v COMMIT_INFO_DOC '%s%s%s' "$BACKTICK" "$COMMIT_INFO" "$BACKTICK"
printf -v TRANSCRIPT_INFO_DOC '%s%s%s' "$BACKTICK" "$TRANSCRIPT_INFO" "$BACKTICK"
printf -v IDENTITY_PROOF_INFO_DOC '%s%s%s' "$BACKTICK" "$IDENTITY_PROOF_INFO" "$BACKTICK"

printf -v AGP_VERSION_DOC '%s%s%s' "$BACKTICK" "$AGP_VERSION" "$BACKTICK"
printf -v GRADLE_VERSION_DOC '%s%s%s' "$BACKTICK" "$GRADLE_VERSION" "$BACKTICK"
printf -v KOTLIN_VERSION_DOC '%s%s%s' "$BACKTICK" "$KOTLIN_VERSION" "$BACKTICK"
printf -v COMPOSE_BOM_VERSION_DOC '%s%s%s' "$BACKTICK" "$COMPOSE_BOM_VERSION" "$BACKTICK"
printf -v MIN_SDK_DOC 'API %s%s%s (Android 8.0)' "$BACKTICK" "$MIN_SDK" "$BACKTICK"
printf -v TARGET_SDK_DOC '%s%s%s' "$BACKTICK" "$TARGET_SDK" "$BACKTICK"
printf -v COMPILE_SDK_DOC '%s%s.%s%s' "$BACKTICK" "$COMPILE_SDK" "$COMPILE_SDK_MINOR" "$BACKTICK"
printf -v BUILD_TOOLS_VERSION_DOC '%s%s%s' "$BACKTICK" "$BUILD_TOOLS_VERSION" "$BACKTICK"
printf -v JDK_VERSION_DOC 'Eclipse Temurin %s%s%s' "$BACKTICK" "$JDK_VERSION" "$BACKTICK"
printf -v NDK_VERSION_DOC '%s%s%s' "$BACKTICK" "$NDK_VERSION" "$BACKTICK"
printf -v CMAKE_VERSION_DOC 'Kitware %s%s%s' "$BACKTICK" "$CMAKE_VERSION" "$BACKTICK"
printf -v SDK_CMAKE_VERSION_DOC '%s%s%s' "$BACKTICK" "$SDK_CMAKE_VERSION" "$BACKTICK"
printf -v NINJA_VERSION_DOC '%s%s%s' "$BACKTICK" "$NINJA_VERSION" "$BACKTICK"
printf -v WRAPPER_JAR_SHA_DOC 'SHA-256 %s%s%s' "$BACKTICK" "$WRAPPER_JAR_SHA" "$BACKTICK"
printf -v GRADLE_DISTRIBUTION_SHA_DOC 'SHA-256 %s%s%s' "$BACKTICK" "$GRADLE_DISTRIBUTION_SHA" "$BACKTICK"
printf -v CMAKE_ARCHIVE_SHA_DOC 'SHA-256 %s%s%s' "$BACKTICK" "$CMAKE_ARCHIVE_SHA" "$BACKTICK"

check_table_row_value docs/BUILD_METADATA.md "Application ${BACKTICK}versionName${BACKTICK}" "$APP_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md "Application ${BACKTICK}versionCode${BACKTICK}" "$APP_CODE_DOC"
check_table_row_value docs/BUILD_METADATA.md "Wire protocol (${BACKTICK}Protocol.VERSION${BACKTICK})" "$WIRE_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Opus target bitrate' "$BITRATE_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Android Gradle Plugin' "$AGP_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Gradle Wrapper' "$GRADLE_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Kotlin / Compose compiler plugin' "$KOTLIN_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Compose BOM' "$COMPOSE_BOM_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Minimum Android version' "$MIN_SDK_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Target Android API' "$TARGET_SDK_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Compile SDK package' "$COMPILE_SDK_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Android Build Tools' "$BUILD_TOOLS_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'JDK distribution/version' "$JDK_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Android NDK' "$NDK_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'CMake selected by AGP' "$CMAKE_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'SDK CMake package (Ninja provider)' "$SDK_CMAKE_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Ninja bundled with SDK CMake' "$NINJA_VERSION_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Gradle wrapper JAR' "$WRAPPER_JAR_SHA_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Gradle distribution ZIP' "$GRADLE_DISTRIBUTION_SHA_DOC"
check_table_row_value docs/BUILD_METADATA.md 'Kitware CMake 4.5.1 archive' "$CMAKE_ARCHIVE_SHA_DOC"

check_table_row_value SECURITY.md "${BACKTICK}SessionCrypto.INFO${BACKTICK}" "$KEY_INFO_DOC"
check_table_row_value SECURITY.md "${BACKTICK}SessionCrypto.SAS_INFO${BACKTICK}" "$SAS_INFO_DOC"
check_table_row_value SECURITY.md "${BACKTICK}SessionCrypto.COMMIT_INFO${BACKTICK}" "$COMMIT_INFO_DOC"
check_table_row_value SECURITY.md "${BACKTICK}SessionCrypto.TRANSCRIPT_INFO${BACKTICK}" "$TRANSCRIPT_INFO_DOC"
check_table_row_value SECURITY.md "${BACKTICK}SessionCrypto.IDENTITY_PROOF_INFO${BACKTICK}" "$IDENTITY_PROOF_INFO_DOC"

echo "Consistency checks passed: app=$APP_VERSION/$APP_CODE, protocol=$WIRE_VERSION, AGP=$AGP_VERSION, Gradle=$GRADLE_VERSION, Kotlin=$KOTLIN_VERSION, Compose BOM=$COMPOSE_BOM_VERSION, SDK=$COMPILE_SDK.$COMPILE_SDK_MINOR/target$TARGET_SDK, NDK=$NDK_VERSION, CMake=$CMAKE_VERSION."
