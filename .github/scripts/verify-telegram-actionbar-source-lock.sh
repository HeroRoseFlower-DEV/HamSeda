#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

UPSTREAM="vendor/Telegram-Android"
EXPECTED_COMMIT="4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7"

fail() {
  echo "::error::$*" >&2
  exit 1
}

[[ -d "$UPSTREAM/.git" || -f "$UPSTREAM/.git" ]] || fail "Telegram Android submodule is not initialized."

actual_commit="$(git -C "$UPSTREAM" rev-parse HEAD)"
[[ "$actual_commit" == "$EXPECTED_COMMIT" ]] || fail "Telegram source pin mismatch: expected $EXPECTED_COMMIT, got $actual_commit."

declare -A expected_blobs=(
  ["TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBar.java"]="b787c2fafceb858a77c91ef7cbb51be3a2577ba0"
  ["TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarLayout.java"]="6295e1060b3c232fa5535318618fd4fa391438af"
  ["TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BaseFragment.java"]="b152aac3307395516a8ce977216c5f08aaca2f0d"
  ["TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarMenu.java"]="49c4c96c20a07e773f332aa158ada3c0807372fc"
  ["TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarMenuItem.java"]="173d8c0bb8ee43883f54bdfbde866bdfff02c198"
  ["TMessagesProj/src/main/java/org/telegram/ui/ActionBar/INavigationLayout.java"]="308858460b37a4543979c6ce370d30722baac0d5"
)

for path in "${!expected_blobs[@]}"; do
  expected="${expected_blobs[$path]}"
  actual="$(git -C "$UPSTREAM" rev-parse "HEAD:$path")"
  [[ "$actual" == "$expected" ]] || fail "Pinned upstream blob changed for $path: expected $expected, got $actual."
done

echo "Telegram ActionBar source lock passed: commit=$EXPECTED_COMMIT, files=${#expected_blobs[@]}."
