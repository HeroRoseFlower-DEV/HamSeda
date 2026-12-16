# Telegram Android UI migration — runtime stages 1–4

## Implemented on the HamSeda migration branch

This checkpoint records the runtime work added after the source/dependency audit.

### 1. ActionBar integration

- TelegramActionBarView now hosts org.telegram.ui.ActionBar.ActionBar.
- Chat headers use the migrated ActionBar for title/subtitle, back drawable, menu callbacks and theme colors.
- The HamSeda avatar and typing indicator remain small overlays because Telegram's avatar/media presentation services are intentionally outside this migration.
- The ActionBar supports a configurable title start inset so the local avatar does not overlap title text.
- The search menu item now expands and collapses without leaving the item icon hidden or retaining an incorrect measured width.

### 2. ActionBarLayout

- Added a restricted ActionBarLayout ViewGroup implementing the local INavigationLayout contract.
- It maintains a fragment stack, push/pop operations, RTL-aware directional transitions, host attach/detach lifecycle and theme dispatch.
- It contains no Telegram account, MTProto, message storage or notification runtime.

### 3. BaseFragment lifecycle

- Added a restricted BaseFragment lifecycle surface with create/view/resume/pause/destroy callbacks.
- Fragment views are owned and destroyed by ActionBarLayout.
- Back handling is split correctly: a fragment may consume Back (for example, collapsing search) before the stack pops.

### 4. DialogsActivity runtime

- MessagesScreen is now a thin Compose-to-native host for ActionBarLayout.
- The active dialogs page is a native org.telegram.ui.DialogsActivity adaptation using the migrated ActionBar and Telegram-derived native conversation cells.
- Conversation, online and unread state come through TelegramUiDataSource; peer photos are observed from HamSeda's local profile data.
- Search, empty states, offline banner, overflow destinations and conversation taps are wired to HamSeda's existing local engine/navigation.
- The data-source owner closes its coroutine scope and fragment observers are cancelled when the page leaves composition.

## Explicit scope boundary

DialogsActivity is a HamSeda UI-only adaptation, not a byte-for-byte copy of Telegram's complete upstream DialogsActivity. The official class depends on Telegram account configuration, TL message/dialog models, MessagesController, Telegram image receivers, filters, stories and other services. Those dependencies are deliberately not imported. The UI behavior and local data mapping are implemented against HamSeda models instead.

ActionBarLayout and BaseFragment are similarly restricted lifecycle/navigation ports rather than wholesale copies of Telegram's full runtime classes. They preserve the relevant fragment-stack and transition contracts without importing Telegram's app shell.

## Not included in this checkpoint

- ChatActivity and ChatActivityEnterView / composer migration.
- Telegram's full DialogCell, MessagesController, image cache and account runtime.
- Complete official Telegram theme/resource system.
- Physical-device interaction validation on Samsung devices and Android 8.

## Validation requirement

Keep PR #83 in Draft until CI passes for the new commit and the messaging list is manually checked on Android 8+ and a recent Android release, in both Persian RTL and English LTR, including three-button navigation, gesture navigation, IME/search and back-stack behavior.


## Runtime stages 5–7 — native ChatActivity, composer and message cells

### Stage 5 — ChatActivity

- The active chat route now hosts a native `org.telegram.ui.ChatActivity` Fragment inside the migrated `ActionBarLayout`.
- It uses the migrated ActionBar for back navigation, title/status and search-field behavior.
- Messages, peer profile, online state and typing state are observed through `TelegramUiDataSource`.
- Active-peer routing, typing-off cleanup and visible read receipts remain connected to HamSeda's local engine.

### Stage 6 — ChatActivityEnterView

- The active input is now a native Android View composer with IME send, attachment picker callback, typing notifications and send-in-progress handling.
- Text and attachment operations go through the HamSeda bridge. Failed text sends preserve the draft; successful sends clear it.
- The existing Activity Result API launches the document picker, then returns the selected URI to the native chat fragment for local import.
- The native host applies the larger of the IME and navigation bottom insets once.

### Stage 7 — ChatMessageCell

- Messages are rendered by native `org.telegram.ui.Cells.ChatMessageCell` instances in a recycling `ListView`.
- Bubble drawing uses the source-derived Telegram message bubble Drawable; the renderer includes grouped-corner/tail state, local delivery status, reply preview, attachments, pin/save markers and reactions.
- Long-press message actions call the local bridge for reply, copy, reaction, pin/unpin, save/remove and local deletion.
- Attachment opening checks that the resolved canonical path is inside the app-private attachments directory before granting FileProvider read access.

## Current upstream boundary

These classes are focused, attributed UI adaptations, not byte-for-byte copies of Telegram's complete multi-megabyte ChatActivity, ChatActivityEnterView and ChatMessageCell classes. The original source depends on Telegram's TL message objects, account configuration, MessagesController, MessagesStorage, media receivers and network/runtime services. Those dependencies are intentionally excluded; the UI reads HamSeda projections and delegates every data operation to HamSeda's MessagingEngine.

The chat route's outer navigation state is still Compose-hosted temporarily. Its active page, message list, ActionBar and composer are native Views. Complete removal of Compose from the Activity shell is a later migration task and is not claimed here.

## Validation added

Instrumentation tests now instantiate and bind the native message cell and exercise composer typing, send and draft-clear behavior. The final CI run must pass before this PR is marked ready; manual device checks remain required for Android 8+, recent Android, Persian RTL, English LTR, IME and Samsung navigation modes.


## Correction to phase numbering and source provenance — 17 December 2026

The section above that labels the HamSeda chat adaptations as “runtime stages 5–7” does **not** correspond to the numbered phases in `docs/TELEGRAM_NATIVE_UI_MIGRATION.md`. The migration plan's phase numbering is authoritative:

- Phase 5: profile, settings, files and context-menu pages.
- Phase 6: theme, icons, fonts, RTL and system behavior.
- Phase 7: complete removal of Compose UI and temporary components.

The current `ChatActivity.java`, `ChatActivityEnterView.java`, `ChatMessageCell.java`, `DialogsActivity.java`, `ActionBar.java`, `ActionBarLayout.java` and `BaseFragment.java` under the app source tree are HamSeda adaptations/restricted ports. They are **not** byte-for-byte upstream Telegram files and must not be described as the original Telegram runtime. The exact upstream repository remains available as the pinned submodule at `vendor/Telegram-Android`, but these classes are not yet wired to compile from that submodule.

At this checkpoint, the application root navigation in `MainActivity.kt` and most feature pages are still Compose. The chat attachment result is now registered by the native Activity using AndroidX Activity Result; the chat composable no longer owns an Activity Result launcher. This does not complete native navigation or phase 7.

**Actual completion status:** phases 5, 6 and 7 remain incomplete. The remaining migration must use the pinned upstream implementations and their real dependency closure, while replacing Telegram account/network/storage operations with HamSeda-owned adapters. No mock controller, look-alike navigation class or unused copied source file satisfies that requirement.
