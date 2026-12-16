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
