#!/usr/bin/env bash
set -euo pipefail

export ANDROID_HOME="${ANDROID_HOME:-/usr/local/lib/android/sdk}"
export RUNNER_TEMP="${RUNNER_TEMP:-$(mktemp -d)}"

readonly CMAKE_VERSION="4.5.1"
readonly CMAKE_SHA256="83b71181fb62b4fe8f26067a9321448572e7a43bd04ff6c7f54a24c33698f16d"
readonly CMAKE_ARCHIVE="$RUNNER_TEMP/cmake-${CMAKE_VERSION}-linux-x86_64.tar.gz"
readonly CMAKE_HOME="$RUNNER_TEMP/cmake-${CMAKE_VERSION}-linux-x86_64"
readonly CMAKE_URL="https://github.com/Kitware/CMake/releases/download/v${CMAKE_VERSION}/cmake-${CMAKE_VERSION}-linux-x86_64.tar.gz"
readonly SDK_NINJA="$ANDROID_HOME/cmake/3.31.6/bin/ninja"
readonly EXPECTED_NINJA_VERSION="1.12.1"

echo "Downloading official Kitware CMake ${CMAKE_VERSION}."
curl --fail --location --retry 3 --retry-all-errors "$CMAKE_URL" --output "$CMAKE_ARCHIVE"
echo "${CMAKE_SHA256}  ${CMAKE_ARCHIVE}" | sha256sum --check --strict
tar -xzf "$CMAKE_ARCHIVE" -C "$RUNNER_TEMP"

test -x "$CMAKE_HOME/bin/cmake"
test -x "$SDK_NINJA"
"$CMAKE_HOME/bin/cmake" --version
echo "Ninja supplied by the pinned Android SDK CMake package:"
NINJA_VERSION="$("$SDK_NINJA" --version)"
echo "$NINJA_VERSION"
if [[ "$NINJA_VERSION" != "$EXPECTED_NINJA_VERSION" ]]; then
  echo "::error::Unexpected Ninja version: expected $EXPECTED_NINJA_VERSION, got $NINJA_VERSION."
  exit 1
fi

# AGP's cmake.dir property selects the custom Kitware installation. Ninja is
# kept on PATH from the SDK package; CMake itself is not sourced from that package.
touch local.properties
sed -i '/^cmake\.dir=/d' local.properties
printf 'cmake.dir=%s\n' "$CMAKE_HOME" >> local.properties

echo "$CMAKE_HOME/bin" >> "$GITHUB_PATH"
echo "$(dirname "$SDK_NINJA")" >> "$GITHUB_PATH"
echo "HAMSEDA_CMAKE_VERSION=$CMAKE_VERSION" >> "$GITHUB_ENV"
echo "CMake ${CMAKE_VERSION} installed and SHA-256 verified."
