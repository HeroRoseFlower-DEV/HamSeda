#!/usr/bin/env bash
set -euo pipefail

readonly MODULE_PATH="vendor/Telegram-Android"
readonly EXPECTED_SHA="4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7"
readonly EXPECTED_URL="https://github.com/TelegramMessenger/Telegram-Android.git"

entry="$(git ls-tree HEAD "$MODULE_PATH")"
if [[ -z "$entry" ]]; then
  echo "::error::Missing pinned Telegram Android submodule at $MODULE_PATH"
  exit 1
fi

read -r mode object_type actual_sha actual_path <<< "$entry"
if [[ "$mode" != "160000" || "$object_type" != "commit" || "$actual_sha" != "$EXPECTED_SHA" || "$actual_path" != "$MODULE_PATH" ]]; then
  echo "::error::Telegram submodule pin mismatch."
  echo "Expected: 160000 commit $EXPECTED_SHA $MODULE_PATH"
  echo "Actual:   $entry"
  exit 1
fi

if ! grep -Fq "path = $MODULE_PATH" .gitmodules; then
  echo "::error::Missing submodule path declaration in .gitmodules"
  exit 1
fi
if ! grep -Fq "url = $EXPECTED_URL" .gitmodules; then
  echo "::error::Unexpected Telegram upstream URL in .gitmodules"
  exit 1
fi

echo "Verified official Telegram Android source pin: $EXPECTED_SHA"
