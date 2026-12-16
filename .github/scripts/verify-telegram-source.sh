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

verify_source_blob() {
  local source_path="$1"
  local expected_blob="$2"
  if [[ ! -f "$source_path" ]]; then
    echo "::error::Missing pinned upstream UI source file: $source_path"
    exit 1
  fi
  local actual_blob
  actual_blob="$(git hash-object "$source_path")"
  if [[ "$actual_blob" != "$expected_blob" ]]; then
    echo "::error::Upstream source hash mismatch for $source_path"
    echo "Expected: $expected_blob"
    echo "Actual:   $actual_blob"
    exit 1
  fi
  echo "Verified upstream source file: $source_path ($actual_blob)"
}

verify_source_blob "telegram-ui-runtime/src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java" "3a9cae100e17a03abacf2f4df71db2b82757b968"
verify_source_blob "telegram-ui-runtime/src/main/java/org/telegram/ui/Components/EmptyStubSpan.java" "ac63e03e6210dfb5177dc9562e84441359b9a716"
verify_source_blob "telegram-ui-runtime/src/main/java/org/telegram/ui/Components/CorrectlyMeasuringTextView.java" "32e43722d08d8bdf474e4da52395cedf4c9ef8a4"
verify_source_blob "telegram-ui-runtime/src/main/java/org/telegram/ui/Components/TextViewSwitcher.java" "1099aa2c98b34ba2dc90d09eaa7be64da0d8d8b8"
verify_source_blob "telegram-ui-runtime/src/main/java/org/telegram/ui/Components/FadingTextViewLayout.java" "968f5107daaf83892ec20ac81337e6e6e73f666f"
verify_source_blob "telegram-ui-runtime/src/main/java/org/telegram/ui/Components/ClickableAnimatedTextView.java" "faa6bbc9f8e3ea73b4471ede3cb2f126f352647d"

echo "Verified official Telegram Android source pin: $EXPECTED_SHA"
