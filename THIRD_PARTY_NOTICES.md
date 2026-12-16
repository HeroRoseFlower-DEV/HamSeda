# Third-party notices

## Telegram for Android — pinned upstream source tree

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7` (13.4.6 / 7421)
- **Local path:** `vendor/Telegram-Android` (Git submodule)
- **Upstream license:** GNU GPL version 2 or later; original per-file copyright and license headers are retained in the upstream tree.

The submodule is pinned to an immutable commit. It is an unmodified source reference; files later copied or adapted into HamSeda source directories must receive their own per-file attribution and change description below. CI verifies the submodule revision and the presence of the upstream dialogs, chat, ActionBar and composer entry points.

## Telegram for Android — adapted conversation-list divider

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original file:** `TMessagesProj/src/main/java/org/telegram/ui/Cells/DividerCell.java`
- **Original file URL:** https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/Cells/DividerCell.java
- **Original copyright:** Nikolai Kudashov, 2013–2018
- **Original file license notice:** GNU GPL version 2 or later

The original Telegram `DividerCell` drawing and measurement implementation has been adapted into `app/src/main/java/com/hamseda/walkie/ui/telegram/TelegramDividerCell.java`.

**Changes made for HamSeda (2026-12-16):** renamed and moved the class into the HamSeda package; removed Telegram's `AndroidUtilities` and `Theme.ResourcesProvider` dependencies; replaced theme lookups with a color supplied by the Compose host; removed the original vertical cell padding to preserve HamSeda's compact conversation row height; added an AndroidView Compose bridge with view reuse.

The copied source is distributed under the repository's GPL-2.0-or-later licensing selection, relying on the original file's explicit “version 2 or later” grant. The full license text is in [LICENSE](LICENSE).

HamSeda is an independent, unofficial application. It does not include Telegram's application logo or claim to be an official Telegram client. No Telegram trademark license is granted by this notice.

## Telegram for Android — adapted message bubble path

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original file:** `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/MessageDrawable.java`
- **Original file URL:** https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ActionBar/MessageDrawable.java
- **Per-file copyright/license header:** this source file has no individual header. Telegram's official Android applications page identifies the Android app as licensed under GNU GPL version 2 or later: https://telegram.org/apps

The `TYPE_TEXT` path-generation logic from `MessageDrawable.generatePath()` has been adapted into `app/src/main/java/com/hamseda/walkie/ui/telegram/TelegramMessageBubbleDrawable.java`.

**Changes made for HamSeda (2026-12-16):** extracted only the rounded message-body and tail path; removed Telegram's global theme, wallpaper, gradient, bitmap, NinePatch and account dependencies; replaced `AndroidUtilities.dp` and `SharedConfig.bubbleRadius` with injected density and fixed 17dp/6dp geometry matching HamSeda's existing design; added a cached no-tail path for grouped messages; and kept the shadow/fill paints local to the Drawable. The Compose host continues to render the message text, timestamp and delivery ticks from HamSeda's own message model.

The adapted copy is distributed under GNU GPL version 2 or later, relying on the official Telegram Android app's published “GNU GPL v. 2 or later” license grant. The full license text is in [LICENSE](LICENSE).


## Telegram for Android — adapted animated back arrow drawable

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original file:** `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BackDrawable.java`
- **Original file URL:** https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BackDrawable.java
- **Original copyright:** Nikolai Kudashov, 2013–2018
- **Original file license notice:** GNU GPL version 2 or later

The original upstream `BackDrawable.java` is copied into `app/src/main/java/org/telegram/ui/ActionBar/BackDrawable.java` and used directly by HamSeda's native action bar. The only portability changes are redirecting the two `AndroidUtilities.dp/lerp` calls to the narrow `TelegramUiAndroidUtilities` shim and removing the unused `Utilities` import. The drawable's geometry, animation timing, interpolation, public methods and Canvas drawing are otherwise retained from the pinned upstream file. The previously adapted duplicate `TelegramBackDrawable.java` was removed when this upstream source was activated.

**Changes made for HamSeda (2026-12-16):** added the `TelegramUiAndroidUtilities` shim, initialized from the host view's density, and switched the action bar's ImageView to the upstream `BackDrawable`. The original source's copyright and GPL notice are preserved in the file header.

The copied source is distributed under the repository's GPL-2.0-or-later licensing selection, relying on the original source file's explicit “version 2 or later” grant. The full license text is in [LICENSE](LICENSE).

## Telegram for Android — adapted typing indicator

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original files:**
  - `TMessagesProj/src/main/java/org/telegram/ui/Components/StatusDrawable.java`
  - `TMessagesProj/src/main/java/org/telegram/ui/Components/TypingDotsDrawable.java`
- **Original file URL:** https://github.com/TelegramMessenger/Telegram-Android/tree/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/Components
- **Original copyright:** Nikolai Kudashov, 2013–2018
- **Original file license notice:** GNU GPL version 2 or later

The upstream three-dot animation is adapted into `org.telegram.ui.Components.StatusDrawable` and `TypingDotsDrawable`, then mounted by HamSeda's `TelegramTypingDotsView` in the chat action bar.

**Changes made for HamSeda (2026-12-16):** retained the original three-dot scale animation, 150ms stagger, decelerate interpolation, dot positions and chat baseline. Removed Telegram's selected account, NotificationCenter animation lock and Theme paint dependencies. The base drawable now uses Android's own `scheduleSelf`/`unscheduleSelf` callback at approximately 30fps, and the density calls use the narrow `TelegramUiAndroidUtilities` shim. The host starts animation only while the view is attached and the peer is typing, and stops/reset the animation when typing ends or the view detaches.

The adapted copies are distributed under the repository's GPL-2.0-or-later licensing selection, relying on the original source files' explicit “version 2 or later” grant. The full license text is in [LICENSE](LICENSE).

## Telegram for Android — adapted animated menu drawable

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original file:** `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/MenuDrawable.java`
- **Original file URL:** https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ActionBar/MenuDrawable.java
- **Original copyright:** Nikolai Kudashov, 2013–2018
- **Original file license notice:** GNU GPL version 2 or later

The upstream `MenuDrawable.java` is compiled at `app/src/main/java/org/telegram/ui/ActionBar/MenuDrawable.java` and is used by HamSeda's chat-list ActionBar. It retains Telegram's hamburger-to-back animation, easing, timing and Canvas line geometry.

**Changes made for HamSeda (2026-12-16):** replaced Telegram `AndroidUtilities` imports with `TelegramUiAndroidUtilities`; replaced four Theme color lookups with neutral fallbacks while the host injects the actual light/dark toolbar colors; and routed the media progress angle normalizer to an equivalent helper. No Telegram Theme, media controller, account or networking runtime is included. The menu button opens HamSeda's existing nearby-peer discovery and settings destinations; its popup dismissal animates the icon back to the hamburger state.

The copied source is distributed under the repository's GPL-2.0-or-later licensing selection, relying on the original source file's explicit “version 2 or later” grant. The full license text is in [LICENSE](LICENSE).

## Native Telegram-derived UI bridge

`TelegramActionBarView`, `TelegramConversationCell` and `TelegramBottomNavigationView` are HamSeda-owned native Android View implementations, not copied Telegram source files. They use Telegram-derived layout proportions and interaction patterns and are mounted from the existing Compose navigation host via `AndroidView`. Only the specifically listed adapted Telegram files are represented as copied/derived source. The screens continue to bind to HamSeda state, localized strings, Room-backed conversations and local profile photos.

## Telegram for Android — adapted UI layout utility

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original file:** `TMessagesProj/src/main/java/org/telegram/ui/Components/LayoutHelper.java`
- **Original file URL:** https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/Components/LayoutHelper.java
- **Original copyright:** Nikolai Kudashov, 2013–2018
- **Original license:** GNU GPL version 2 or later (as stated in the source header)

The original source is copied without code changes to `app/src/main/java/org/telegram/ui/Components/LayoutHelper.java`. It retains Telegram's relative-gravity, dp sizing, margin conversion and FrameLayout/LinearLayout/RelativeLayout parameter factory behavior. Its only runtime dependencies are the narrow `org.telegram.messenger.AndroidUtilities` and `LocaleController` compatibility facades; those facades provide density and locale direction only.

## Telegram for Android — cubic Bézier interpolation utility

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original file:** `TMessagesProj/src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java`
- **Original file URL:** https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java
- **Source file header:** no per-file copyright/license header is present in this upstream file; Telegram's official Android application source is licensed under GNU GPL version 2 or later (https://telegram.org/apps).

The source is copied unchanged to `app/src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java`. It keeps the upstream cubic-bezier solving algorithm and standard/emphasized interpolator constants, using the existing AndroidX Core PathParser dependency.

## HamSeda-owned Telegram Theme compatibility facade

`app/src/main/java/org/telegram/ui/ActionBar/Theme.java` and `com/hamseda/walkie/telegrambridge/TelegramUiPalette.java` are newly authored HamSeda compatibility code, not copied Telegram source. They provide the small `Theme.ResourcesProvider` / `Theme.Colorable` surface needed by the upcoming ActionBar port and map Telegram action-bar color keys to HamSeda's existing light/dark palette. Selector drawables and color alpha helpers are implemented locally. Holiday, remote-theme, wallpaper, animation-service and account-bound Theme features are deliberately unavailable and return safe neutral values; these classes do not load Telegram theme files or Telegram account/runtime services.

## HamSeda-owned AndroidUtilities and LocaleController facades

`app/src/main/java/org/telegram/messenger/AndroidUtilities.java` and `LocaleController.java` are HamSeda-authored compatibility facades, not copied upstream files. The supported UI-only surface includes density conversion, layout direction, display metrics, tablet detection, main-thread callbacks, IME show/hide, status-bar icon appearance, and small drawing/animation helpers used by the ActionBar dependency closure.

The arrow-to-drawable text helper intentionally returns the original localized text unchanged because Telegram's drawable resource pack is not part of this stage. No Telegram `ApplicationLoader`, account, NotificationCenter, messages, file, storage or network runtime is introduced.

## Telegram for Android — adapted SimpleTextView

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original file:** `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/SimpleTextView.java`
- **Original URL:** https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ActionBar/SimpleTextView.java
- **Original copyright:** Nikolai Kudashov, 2013–2018
- **Original license:** GNU GPL version 2 or later

The upstream text-view measurement, drawing, alignment, RTL, scroll-non-fitting-text, gradient ellipsize, drawable placement, touch handling and multi-line layout implementation is adapted into `app/src/main/java/org/telegram/ui/ActionBar/SimpleTextView.java`.

**Changes made for HamSeda (2026-12-17):** removed custom Telegram animated-emoji and spoiler runtime hooks (including their account/media/theme/image/cache dependencies), replaced the `DialogCell.FixedWidthSpan` dependency with a local `ReplacementSpan` for the same reserved drawable width, and removed Telegram-only emoji drawing flags. The public emoji customization methods remain as no-op compatibility methods so callers do not accidentally initialize Telegram emoji services. Text drawing, clipping, scrolling, sizing and Android Drawable callbacks remain based on the upstream class.

## Telegram for Android — adapted StaticLayoutEx and copied EmptyStubSpan

- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original files:**
  - `TMessagesProj/src/main/java/org/telegram/ui/Components/StaticLayoutEx.java`
  - `TMessagesProj/src/main/java/org/telegram/ui/Components/EmptyStubSpan.java`
- **Original copyright:** Nikolai Kudashov, 2013–2018 for StaticLayoutEx; EmptyStubSpan has no per-file license header.
- **License:** GNU GPL version 2 or later under Telegram Android's source distribution.

`StaticLayoutEx` removes the AnimatedEmojiSpan-specific ellipsize branch and redirects error logging to Android Log rather than Telegram FileLog. `EmptyStubSpan` is copied without code changes. These helpers preserve text layout and truncation without importing Telegram account or message models.


## Telegram for Android — adapted ActionBar menu and popup primitives

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original files:**
  - `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarMenu.java`
  - `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarMenuItem.java`
  - `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarPopupWindow.java`
- **Original copyright:** Nikolai Kudashov, 2013–2018.
- **Original license:** GNU GPL version 2 or later.

The HamSeda package adds UI-only adaptations at the corresponding paths under `app/src/main/java/org/telegram/ui/ActionBar/`. It retains the ActionBar menu host contract, item IDs, lazy item insertion, title/icon presentation, submenu content, search-field presentation and keyboard callbacks, popup layout measurement, and native Android popup transitions.

**Changes made for HamSeda (2026-12-17):** the upstream `ActionBarMenu` and `ActionBarMenuItem` are adapted rather than copied as complete files. Telegram account, reaction, animated-media, RLottie, blur, media-filter, image cache, notification-locker, MTProto and account-state dependencies are omitted. A narrow `ActionBarMenu.Host` supplies item colors and event callbacks to the next ActionBar integration stage. The popup uses Android's native `PopupWindow`, `ScrollView`, `LinearLayout`, `GradientDrawable` and lightweight property animations; Telegram's swipe-back/reaction-specific rendering and account services are not imported.

The Theme compatibility facade and HamSeda-owned palette provide submenu background, item, icon and selector colors in both light and dark modes. These UI components do not call Telegram messaging controllers, storage, network, or account services. The original source is pinned by the submodule revision and the upstream popup file blob is verified by CI.


## Telegram for Android — adapted ActionBar core host

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original file:** `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBar.java`
- **Original file URL:** https://github.com/TelegramMessenger/Telegram-Android/blob/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7/TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBar.java
- **Original copyright:** Nikolai Kudashov, 2013–2018.
- **Original license:** GNU GPL version 2 or later.

The core host contract is adapted into `app/src/main/java/org/telegram/ui/ActionBar/ActionBar.java`. It connects the migrated `SimpleTextView`, `ActionBarMenu`, `BackDrawable`, and Theme compatibility facade.

**Changes made for HamSeda (2026-12-17):** retained the title/subtitle, back-button, menu host, search visibility, popup color, theme update and status-bar inset contracts. Removed Telegram-specific BaseFragment/navigation layout, account and messaging state, blur/glass rendering, chat avatar/media helpers, holiday effects, animated emoji and animation-service integrations. The class uses native Android FrameLayout measurement/layout and platform window insets; it does not initialize or call Telegram's account or network runtime.

This is an adapted core UI host, not a byte-for-byte copy of the full 2,778-line upstream file. Original source remains available in the pinned submodule; the exact upstream blob is verified by CI.


## Telegram for Android — restricted navigation and dialogs UI adaptations

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Upstream reference files:** `ActionBarLayout.java`, `BaseFragment.java`, `INavigationLayout.java`, and `DialogsActivity.java`
- **Original copyright:** Nikolai Kudashov, 2013–2018
- **Original license:** GNU GPL version 2 or later.

HamSeda adds restricted, UI-only adaptations at:

- `app/src/main/java/org/telegram/ui/ActionBar/ActionBarLayout.java`
- `app/src/main/java/org/telegram/ui/ActionBar/BaseFragment.java`
- `app/src/main/java/org/telegram/ui/ActionBar/INavigationLayout.java`
- `app/src/main/java/org/telegram/ui/DialogsActivity.java`

These files preserve the fragment-stack, lifecycle, navigation-transition, ActionBar and conversation-list presentation contracts needed by HamSeda. They are **not byte-for-byte copies** of Telegram's complete upstream runtime. Telegram account configuration, TL message/dialog models, MessagesController, MessagesStorage, MTProto, Telegram image receivers, story services, and Telegram's global application shell are excluded. Data and actions are provided only by HamSeda's `TelegramUiDataSource` adapter and local `MessagingEngine`.

The modified files are marked as HamSeda adaptations and retain the upstream attribution and GPL-2.0-or-later notice. No Telegram account or service is required to use these UI components.


## Telegram Android chat UI adaptations — stages 5–7

- **Upstream project:** Telegram for Android
- **Repository:** https://github.com/TelegramMessenger/Telegram-Android
- **Pinned upstream revision:** `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- **Original license:** GNU GPL version 2 or later.
- **Original copyright:** Nikolai Kudashov, 2013–2018.

HamSeda adds focused, UI-only adaptations at:

- `app/src/main/java/org/telegram/ui/ChatActivity.java`
- `app/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java`
- `app/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java`

These classes are not byte-for-byte copies of Telegram's complete upstream runtime. The official files depend on Telegram account configuration, TL message objects, MessagesController, Telegram media receivers and network/storage services. Those services are intentionally excluded. The adaptations preserve the relevant Android View, ActionBar, composer, message-cell and interaction patterns and use HamSeda's local `TelegramUiDataSource` / `MessagingEngine` boundary.

All message operations (send, attachment import, typing, read, reply, reaction, pin, save and local delete) remain owned by HamSeda. No Telegram account, API ID, MTProto or Telegram backend is required.
