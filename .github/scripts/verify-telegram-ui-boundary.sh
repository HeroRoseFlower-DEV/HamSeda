#!/usr/bin/env bash
set -euo pipefail

readonly SOURCE_ROOT="telegram-ui-runtime/src/main/java"
readonly APP_GRADLE="app/build.gradle.kts"

if [[ ! -d "$SOURCE_ROOT" ]]; then
  echo "::error::Telegram UI runtime source directory is missing: $SOURCE_ROOT"
  exit 1
fi

# This guard is intentionally about direct source imports. It does not claim
# to prove the complete transitive dependency graph; that remains documented
# in docs/TELEGRAM_UI_DEPENDENCY_AUDIT.md.
readonly FORBIDDEN_IMPORT_RE='^[[:space:]]*import[[:space:]]+(static[[:space:]]+)?org\\.telegram\\.(tgnet(\\.|;)|messenger\\.(AccountInstance|AndroidUtilities|ApplicationLoader|ContactsController|DownloadController|FileLoader|GiftAuctionController|ImageLoader|ImageReceiver|LocationController|MediaController|MediaDataController|MessagesController|MessagesStorage|NotificationCenter|NotificationsController|SecretChatHelper|SendMessagesHelper|SharedConfig|UserConfig|ConnectionsManager|LocaleController)(\\.|;)|ui\\.(LaunchActivity|ChatActivity|DialogsActivity|MainTabsActivity|Stories\\.|bots\\.))'

if grep -RInE --include='*.java' --include='*.kt' "$FORBIDDEN_IMPORT_RE" "$SOURCE_ROOT"; then
  echo "::error::Telegram UI runtime imports Telegram account, network, messaging, storage, media or app-screen backend code."
  echo "Keep the runtime UI-only and connect it through explicit HamSeda-backed adapters."
  exit 1
fi

if grep -RInE --include='*.java' --include='*.kt' '^[[:space:]]*import[[:space:]]+(androidx\\.compose|org\\.jetbrains\\.compose)\\.' "$SOURCE_ROOT"; then
  echo "::error::Compose imports are not allowed inside the isolated Telegram Android View runtime."
  exit 1
fi

# GPL integration/distribution review has not yet been completed. Keep the
# compile-only AAR isolated and out of the shipped application until the
# licensing boundary is explicitly reviewed.
if grep -Fq 'implementation(project(":telegram-ui-runtime"))' "$APP_GRADLE" \
  || grep -Fq 'api(project(":telegram-ui-runtime"))' "$APP_GRADLE" \
  || grep -Fq 'implementation(project(path = ":telegram-ui-runtime"))' "$APP_GRADLE"; then
  echo "::error::Do not package telegram-ui-runtime into the app before the GPL-2.0 integration review."
  exit 1
fi

echo "Verified Telegram UI runtime boundary: no direct Telegram backend or Compose imports; AAR remains isolated."
