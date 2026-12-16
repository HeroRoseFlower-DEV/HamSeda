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
  ["TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarPopupWindow.java"]="7b8fbb607c124b34b6521bb751f62ded83173bd6"
  ["TMessagesProj/src/main/java/org/telegram/ui/ActionBar/INavigationLayout.java"]="308858460b37a4543979c6ce370d30722baac0d5"
)

for path in "${!expected_blobs[@]}"; do
  expected="${expected_blobs[$path]}"
  actual="$(git -C "$UPSTREAM" rev-parse "HEAD:$path")"
  [[ "$actual" == "$expected" ]] || fail "Pinned upstream blob changed for $path: expected $expected, got $actual."
done

echo "Telegram ActionBar source lock passed: commit=$EXPECTED_COMMIT, files=${#expected_blobs[@]}."

# Directly copied UI primitives must remain byte-for-byte identical to the pinned submodule source.
declare -A copied_ui_files=(
  ["app/src/main/java/org/telegram/ui/Components/LayoutHelper.java"]="TMessagesProj/src/main/java/org/telegram/ui/Components/LayoutHelper.java"
  ["app/src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java"]="TMessagesProj/src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java"
)

for local_path in "${!copied_ui_files[@]}"; do
  upstream_path="${copied_ui_files[$local_path]}"
  [[ -f "$local_path" ]] || fail "Missing copied Telegram UI file: $local_path"
  expected="$(git -C "$UPSTREAM" rev-parse "HEAD:$upstream_path")"
  actual="$(git hash-object "$local_path")"
  [[ "$actual" == "$expected" ]] || fail "Copied Telegram UI source differs from pinned upstream: $local_path"
done

echo "Copied Telegram UI primitives match pinned upstream source."

# Guard the Theme compatibility facade against accidental Telegram backend coupling.
theme_facade="app/src/main/java/org/telegram/ui/ActionBar/Theme.java"
[[ -f "$theme_facade" ]] || fail "Missing HamSeda Theme compatibility facade."
if grep -Eq 'MessagesController|MessagesStorage|ConnectionsManager|UserConfig|TLRPC|org\.telegram\.tgnet|MTProto' "$theme_facade"; then
  fail "Theme compatibility facade must not depend on Telegram account/network/storage runtime."
fi
grep -Fq 'Theme.setDarkTheme(darkTheme)' app/src/main/java/com/hamseda/walkie/MainActivity.kt || fail "App theme state is not connected to the Telegram UI facade."
grep -Fq 'Theme.getColor(Theme.key_actionBarDefault)' app/src/main/java/com/hamseda/walkie/ui/telegram/TelegramActionBarView.java || fail "Native toolbar is not consuming the shared Theme adapter."

for facade in \
  "app/src/main/java/org/telegram/messenger/AndroidUtilities.java" \
  "app/src/main/java/org/telegram/messenger/LocaleController.java" \
  "app/src/main/java/org/telegram/ui/ActionBar/Theme.java"; do
  [[ -f "$facade" ]] || fail "Missing Telegram UI compatibility facade: $facade"
  if grep -Eq 'MessagesController|MessagesStorage|ConnectionsManager|UserConfig|TLRPC|org\.telegram\.tgnet|MTProto|AccountInstance' "$facade"; then
    fail "UI compatibility facade must not depend on Telegram account/network/storage runtime: $facade"
  fi
done

grep -Fq 'org.telegram.messenger.AndroidUtilities.initialize(this)' app/src/main/java/com/hamseda/walkie/MainActivity.kt || fail "AndroidUtilities facade is not initialized."
grep -Fq 'org.telegram.messenger.LocaleController.initialize(this)' app/src/main/java/com/hamseda/walkie/MainActivity.kt || fail "LocaleController facade is not initialized."

# Verify the adapted Telegram text-view dependency boundary.
simple_text_view="app/src/main/java/org/telegram/ui/ActionBar/SimpleTextView.java"
static_layout="app/src/main/java/org/telegram/ui/Components/StaticLayoutEx.java"
empty_stub="app/src/main/java/org/telegram/ui/Components/EmptyStubSpan.java"
[[ -s "$simple_text_view" ]] || fail "Missing adapted Telegram SimpleTextView."
[[ -s "$static_layout" ]] || fail "Missing adapted Telegram StaticLayoutEx."
[[ -s "$empty_stub" ]] || fail "Missing Telegram EmptyStubSpan."

grep -Fq 'class SimpleTextView extends View implements Drawable.Callback' "$simple_text_view" || fail "SimpleTextView no longer extends the upstream Android View contract."
grep -Fq 'setScrollNonFitText' "$simple_text_view" || fail "SimpleTextView lost non-fitting text scrolling."
grep -Fq 'setEllipsizeByGradient' "$simple_text_view" || fail "SimpleTextView lost gradient ellipsizing."
grep -Fq 'onTouchEvent(MotionEvent event)' "$simple_text_view" || fail "SimpleTextView lost drawable touch handling."
grep -Fq 'createStaticLayout' "$static_layout" || fail "StaticLayoutEx layout builder is missing."

if grep -Eq 'import org\.telegram\.(messenger\.Emoji|ui\.Cells\.DialogCell|ui\.Components\.(AnimatedEmoji|spoilers))|MessagesController|MessagesStorage|ConnectionsManager|UserConfig|TLRPC|AccountInstance|org\.telegram\.tgnet' "$simple_text_view" "$static_layout" "$empty_stub"; then
  fail "Adapted Telegram text primitives must not depend on Telegram emoji, spoilers, models, accounts or network runtime."
fi
if grep -Eq 'AnimatedEmojiSpan\.class|FileLog\.e' "$static_layout"; then
  fail "StaticLayoutEx retains a Telegram animated-emoji or FileLog runtime reference."
fi


# Verify the adapted ActionBar menu/popup stack remains UI-only and keeps its host contracts.
actionbar_menu="app/src/main/java/org/telegram/ui/ActionBar/ActionBarMenu.java"
actionbar_menu_item="app/src/main/java/org/telegram/ui/ActionBar/ActionBarMenuItem.java"
actionbar_popup="app/src/main/java/org/telegram/ui/ActionBar/ActionBarPopupWindow.java"
[[ -s "$actionbar_menu" ]] || fail "Missing adapted Telegram ActionBarMenu."
[[ -s "$actionbar_menu_item" ]] || fail "Missing adapted Telegram ActionBarMenuItem."
[[ -s "$actionbar_popup" ]] || fail "Missing adapted Telegram ActionBarPopupWindow."

grep -Fq 'class ActionBarMenu extends LinearLayout' "$actionbar_menu" || fail "ActionBarMenu lost the native horizontal ViewGroup contract."
grep -Fq 'interface Host' "$actionbar_menu" || fail "ActionBarMenu must dispatch to the HamSeda host interface."
grep -Fq 'addItemAt(' "$actionbar_menu" || fail "ActionBarMenu item insertion contract is missing."
grep -Fq 'onSearchFieldVisibilityChanged(boolean visible)' "$actionbar_menu" || fail "ActionBarMenu search visibility callback is missing."
grep -Fq 'class ActionBarMenuItem extends FrameLayout' "$actionbar_menu_item" || fail "ActionBarMenuItem lost the native FrameLayout contract."
grep -Fq 'toggleSubMenu()' "$actionbar_menu_item" || fail "ActionBarMenuItem submenu toggle is missing."
grep -Fq 'setIsSearchField(boolean value)' "$actionbar_menu_item" || fail "ActionBarMenuItem search-field contract is missing."
grep -Fq 'class ActionBarPopupWindow extends PopupWindow' "$actionbar_popup" || fail "ActionBarPopupWindow no longer wraps Android PopupWindow."
grep -Fq 'class ActionBarPopupWindowLayout extends FrameLayout' "$actionbar_popup" || fail "ActionBar popup content layout is missing."
grep -Fq 'showAsDropDown(View anchor' "$actionbar_popup" || fail "ActionBar popup anchor presentation is missing."

if grep -Eq 'MessagesController|MessagesStorage|ConnectionsManager|UserConfig|TLRPC|AccountInstance|org\.telegram\.tgnet|MTProto|AnimationNotificationsLocker|FileLog|PopupSwipeBackLayout|RLottieDrawable|FiltersView|ReactionsLayoutInBubble|BlurredBackground|me\.vkryl|org\.telegram\.ui\.Components\.(AnimatedEmoji|BackupImageView|ItemOptions)' "$actionbar_menu" "$actionbar_menu_item" "$actionbar_popup"; then
  fail "Adapted Telegram ActionBar menu/popup primitives must not depend on Telegram account, media, filter, animation-service or network runtime."
fi

theme_facade="app/src/main/java/org/telegram/ui/ActionBar/Theme.java"
for color_key in key_actionBarDefaultSubmenuBackground key_actionBarDefaultSubmenuItem key_actionBarDefaultSubmenuItemIcon key_dialogButtonSelector; do
  grep -Fq "$color_key" "$theme_facade" || fail "Missing Theme color key required by ActionBar popups: $color_key"
done


# Verify the adapted core ActionBar host and its UI-only dependency boundary.
actionbar_core="app/src/main/java/org/telegram/ui/ActionBar/ActionBar.java"
[[ -s "$actionbar_core" ]] || fail "Missing adapted Telegram ActionBar core."
grep -Fq 'class ActionBar extends FrameLayout implements ActionBarMenu.Host, Theme.Colorable' "$actionbar_core" || fail "ActionBar must be the native FrameLayout host for menu and theme."
for api in 'setTitle(CharSequence value)' 'setSubtitle(CharSequence value)' 'createMenu()' 'setBackButtonOnClickListener' 'onSearchFieldVisibilityChanged(boolean visible)' 'setOccupyStatusBar(boolean value)' 'updateColors()'; do
  grep -Fq "$api" "$actionbar_core" || fail "ActionBar core contract missing: $api"
done
if grep -Eq 'BaseFragment|INavigationLayout|MessagesController|MessagesStorage|ConnectionsManager|UserConfig|TLRPC|AccountInstance|org\.telegram\.tgnet|MTProto|BlurredBackground|ChatAvatarContainer|FiltersView|SnowflakesEffect|FireworksEffect|AnimatedEmoji|BackupImageView|me\.vkryl' "$actionbar_core"; then
  fail "Adapted ActionBar core must not pull Telegram fragment, account, media, blur or animator services."
fi
grep -Fq 'new SimpleTextView(context)' "$actionbar_core" || fail "ActionBar title/subtitle must use the migrated SimpleTextView."
grep -Fq 'new ActionBarMenu(getContext(), this)' "$actionbar_core" || fail "ActionBar must host the migrated ActionBarMenu."
