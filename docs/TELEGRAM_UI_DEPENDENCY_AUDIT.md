# Telegram UI dependency audit

## Scope and method

This is a **direct-import audit** of selected upstream Java entry points at commit
`4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`. Import counts below are counted from each
source file's import declarations. This is not yet a complete transitive dependency graph,
build closure, runtime call graph or license report for all assets.

The purpose is to distinguish genuinely reusable UI primitives from Telegram screens
whose source files directly depend on Telegram account, network, messaging, storage,
media or notification services.

## High-coupling entry points

| Upstream source file | Direct import declarations | Important direct Telegram/backend dependencies | Assessment |
|---|---:|---|---|
| `ui/ActionBar/ActionBarLayout.java` | 80 | `MessagesController`, `ImageLoader`, `SharedConfig`, `StoryViewer`, `Bulletin`, `ChatActivity`, `MainTabsActivity`, bot/attachment sheets | Not a standalone navigation widget; requires a host/runtime boundary and optional feature pruning |
| `ui/ActionBar/BaseFragment.java` | 70 | `AccountInstance`, `ContactsController`, `DownloadController`, `FileLoader`, `MediaController`, `MessagesController`, `MessagesStorage`, `NotificationCenter`, `NotificationsController`, `SecretChatHelper`, `SendMessagesHelper`, `UserConfig`, `ConnectionsManager`, story/glass services | Strong application-runtime coupling; cannot be copied as a harmless lifecycle base class |
| `ui/ActionBar/ActionBar.java` | 68 | `NotificationCenter`, `SharedConfig`, `FiltersView`, animated emoji, image/avatar views, glass/background helpers | UI-heavy, but still depends on Telegram global state and many visual subsystems |
| `ui/ActionBar/Theme.java` | 135 | `FileLoader`, `MessagesController`, `MediaController`, `MediaDataController`, `NotificationCenter`, `SharedConfig`, `UserConfig`, `ConnectionsManager`, `TLRPC` | Large global theme/resource service; not a simple color palette |
| `ui/Components/RecyclerListView.java` | 83 | `NotificationCenter`, `SharedConfig`, `FileLog`, Telegram cells including chat cells, blur capture and filters screens | Good list primitive candidate only after its cell/blur/global-state edges are mapped |
| `ui/DialogsActivity.java` | 272 | `AccountInstance`, `MessagesController`, `MessagesStorage`, `UserConfig`, `ConnectionsManager`, `TLRPC`, stories, notifications and many account-specific components | Do not import as-is; it is a Telegram application screen, not an isolated dialog-list view |
| `ui/ChatActivity.java` | 365 | `AccountInstance`, `MessagesController`, `MessagesStorage`, `UserConfig`, `ConnectionsManager`, `TLRPC`, media/file/story subsystems | Very high coupling; requires a real HamSeda-backed data/operation boundary before UI integration |
| `ui/Components/ChatActivityEnterView.java` | 216 | account/controllers, storage, network connection, file loader, TL models and `LaunchActivity` | Composer must be separated from Telegram send/network operations |
| `ui/Cells/ChatMessageCell.java` | 256 | account/controller state, `MessageObject`, `TLRPC`, image/media loader, story helpers | Renderer depends on Telegram message/media models; map a real HamSeda presentation model, not an empty Telegram model stub |
| `messenger/AndroidUtilities.java` | 228 | `ConnectionsManager`, `TLRPC`, bulletin/story views plus broad Android system helpers | Must be decomposed by actual call-site requirements; copying the full helper brings unrelated platform/backend behavior |
| `messenger/LocaleController.java` | 54 | `ConnectionsManager`, `TLRPC`, Telegram localization infrastructure | Localization must be detached from Telegram network/account preferences before reuse |

## Lower-coupling candidates

These classes are more promising for the first source-level integration slice, but they are
not all dependency-free:

| Upstream source file | Direct imports | Direct dependency observations |
|---|---:|---|
| `ui/Components/CubicBezierInterpolator.java` | 4 | Android framework plus AndroidX `PathParser`; no direct Telegram package imports |
| `ui/Components/LayoutHelper.java` | 10 | Android views plus Telegram `AndroidUtilities` and `LocaleController` |
| `ui/Cells/TextSettingsCell.java` | 28 | `Theme`, `ThemeBind`, `AnimatedEmojiDrawable`, `AnimatedTextView`, `BackupImageView`, `LayoutHelper`, RLottie view and platform helpers |
| `ui/Cells/HeaderCell.java` | 20 | `Theme`, `ThemeBind`, `SimpleTextView`, `AnimatedTextView`, `LayoutHelper` |
| `ui/Cells/TextInfoPrivacyCell.java` | 22 | `Theme`, `ThemeBind`, `LayoutHelper`, link drawable and file logging |
| `ui/Cells/TextDetailSettingsCell.java` | 16 | `Theme`, `ThemeBind`, `LayoutHelper`, emoji helper |
| `ui/Cells/RadioCell.java` | 19 | `Theme`, `ThemeBind`, `LayoutHelper`, `RadioButton` |
| `ui/Cells/TextCheckCell.java` | 33 | `Theme`, `ThemeBind`, avatar span, animation properties, `Switch`, RLottie and layout helper |
| `ui/ActionBar/ActionBarMenu.java` | 18 | Relatively small direct import surface, but composes other menu classes |
| `ui/ActionBar/ActionBarMenuItem.java` | 81 | Direct `UserConfig` and `TLRPC` dependencies among other UI components |
| `ui/ActionBar/ActionBarPopupWindow.java` | 46 | Direct `UserConfig` dependency |

## Consequences for the migration

1. **Do not import the full Telegram app module as a shortcut.** The navigation and screens
   are tightly coupled to account, network, storage, notification, media and TL-model layers.
   Pulling in the full app module would also bring a much larger dependency/native-build and
   licensing surface than the UI goal requires.
2. **Do not drop in `ActionBarLayout` and `BaseFragment` unchanged.** Their direct imports
   already cross the backend boundary. First enumerate which calls are essential to navigation
   and which belong to Telegram-only stories, bots, account/session, media or logging behavior.
3. **Start with a small upstream source slice.** Prefer low-coupling visual/layout primitives,
   record exact source provenance, and compile them in isolation before integrating screen roots.
4. **Build real adapters, not fake controllers.** A Telegram UI operation may be mapped only
   when a corresponding HamSeda service/store operation exists. Unsupported Telegram-only
   features must be removed through explicit documented patches, not satisfied with empty mocks.
5. **Treat Dialogs and Chat as separate migrations.** Their view classes depend on Telegram
   model types as well as controllers; first define presentation/operation mappings to the
   actual HamSeda conversation, message, receipt, reaction, attachment and local-action APIs.
6. **Keep the full dependency closure open.** Direct imports are only the first pass. Before
   creating the runtime Android module, recursively trace required source symbols, resources,
   drawables, fonts, assets, generated `R` references, native helpers and third-party libraries.

## Recommended next coding slice

The next source-import candidate should be the smallest genuine upstream UI/helper group that
can be compiled without Telegram account or network services. The first target for proof is
`CubicBezierInterpolator`, followed by the required layout/text/cell dependencies. The exact
group is selected only after the recursive symbol/resource scan and source-license checks;
no partial source import is declared complete by this audit.

## Status

- Direct imports for the entry points listed above: inspected.
- Recursive class/resource/native dependency closure: pending.
- Compile-isolated upstream UI module: created as `:telegram-ui-runtime`; the five currently selected source classes are compiled by CI as a separate library target.
- Five genuine upstream Telegram UI source files are copied into that isolated module and verified against their pinned Git blob SHAs. They are not yet runtime dependencies of the app APK.


## Compile-isolated upstream slice (added on PR #84)

Two small upstream classes with no direct Telegram package imports have been added byte-for-byte to the independent `:telegram-ui-runtime` Android library:

| Source file | Direct Telegram imports | Upstream Git blob SHA | Build treatment |
|---|---:|---|---|
| `ui/Components/CubicBezierInterpolator.java` | 0 | `3a9cae100e17a03abacf2f4df71db2b82757b968` | Android framework + AndroidX Core |
| `ui/Components/EmptyStubSpan.java` | 0 | `ac63e03e6210dfb5177dc9562e84441359b9a716` | Android framework + AndroidX annotations |

The exact source hashes are enforced by `.github/scripts/verify-telegram-source.sh`. CI builds the library as a separate AAR task; the library is **not yet a dependency of the shipped app APK**. This keeps the first compile experiment separate from application distribution while the upstream GPL-2.0 boundary is reviewed. The full upstream license remains available through the pinned `vendor/Telegram-Android` submodule and its upstream `LICENSE` file.

The classes are genuine upstream source from the pinned commit, not reimplementations. No local source changes are recorded for these files.

### Remaining Stage 1 work

This slice proves that the project can compile pinned Telegram UI source in an Android library without importing Telegram account/network controllers. It does **not** close the dependency graph for ActionBar, Theme, fragments, RecyclerListView, dialogs, chat, composer or message cells. Those remain blocked on recursive resource/class dependency tracing and explicit HamSeda data/operation adapters.


## Additional low-coupling native views

A second source selection added four genuine upstream Android View classes with zero direct Telegram package imports:

| Class | Upstream blob SHA | Direct Telegram imports |
|---|---|---:|
| `CorrectlyMeasuringTextView` | `32e43722d08d8bdf474e4da52395cedf4c9ef8a4` | 0 |
| `TextViewSwitcher` | `1099aa2c98b34ba2dc90d09eaa7be64da0d8d8b8` | 0 |
| `FadingTextViewLayout` | `968f5107daaf83892ec20ac81337e6e6e73f666f` | 0 |


The five selected classes are compiled by the separate Android library CI task. Their source hashes are enforced individually. They remain source components only; no existing Compose screen has been replaced by this slice yet.

`ClickableAnimatedTextView` has been deferred despite having no direct Telegram imports: it extends `AnimatedTextView` (upstream blob `4903cb5dcf3eff4c900c0ea9d43337f45b589050`, 1,510 lines), which imports both Telegram `AndroidUtilities` and `Theme`. A compile attempt without that base class failed at `:telegram-ui-runtime:compileDebugJavaWithJavac`. The subclass will be reconsidered only after a real dependency closure for `AnimatedTextView`, `AndroidUtilities` and `Theme` exists; no stub controller or placeholder base class will be introduced.


## Native Activity Result boundary (PR #84)

The chat attachment picker is now registered by `MainActivity` through Android's
`registerForActivityResult(OpenDocument())` API. `ChatScreen` no longer creates a
`rememberLauncherForActivityResult` launcher. The Activity records the destination peer
when the picker opens, carries that peer with the returned URI, persists the pending target
and completed selection through Activity state, and acknowledges consumption after the
matching chat sends the attachment. This prevents a result from being routed to a different
conversation after navigation or Activity recreation.

This is an incremental native-lifecycle step only: `MainActivity` still calls Compose
`setContent`, the root navigation remains Compose, and all other screens are still Compose.
The attachment transfer continues to use the existing HamSeda `ChatViewModel` and
`MessagingEngine`; no Telegram backend or file-transfer logic has been introduced.


---

## Navigation dependency closure review (2026-12-17)

This section supersedes earlier statements that described the dependency work as a direct-import-only inspection. The following source sizes and imports were measured from the exact pinned upstream commit `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`. Import counts are direct declarations only; they are not counts of the recursive transitive graph.

### Core navigation and presentation services

| Upstream class | Source size | Lines | Direct imports | Direct `org.telegram.*` imports | Main finding |
|---|---:|---:|---:|---:|---|
| `ui/ActionBar/ActionBarLayout.java` | 169 KB | 3,743 | 80 | 26 | Owns transitions and stack, but also integrates app activities, stories, bot sheets, chat attachments and global app state |
| `ui/ActionBar/INavigationLayout.java` | 16 KB | 468 | 15 | 1 | Not an independent replacement: its method contract references `BaseFragment`, `ActionBar`, `DrawerLayoutContainer`, `NavigationParams`, `ThemeAnimationSettings`, `MessageDrawable`; its static factory constructs `ActionBarLayout` |
| `ui/ActionBar/BaseFragment.java` | 61 KB | 1,771 | 70 | 35 | Direct dependency on Telegram account/session, storage, send, media, files and notification services |
| `ui/ActionBar/ActionBar.java` | 115 KB | 2,778 | 68 | 20 | Depends on Telegram global notification/configuration state, visual subsystems and `me.vkryl.android.animator` |
| `ui/ActionBar/Theme.java` | 554 KB | 9,974 | 135 | 54 | Global theme service depends on `TLRPC`, account/configuration, storage/media, wallpapers and Telegram app screens |
| `messenger/AndroidUtilities.java` | 288 KB | 7,162 | 228 | 43 | Broad system helper with direct TL/network, account, media, activity and UI dependencies; not safe to import as a generic utility |
| `ui/Components/AnimatedTextView.java` | 61 KB | 1,510 | 44 | 2 | Imports both Telegram `AndroidUtilities` and `Theme`; this is the missing base dependency that caused `ClickableAnimatedTextView` to fail compilation |

### Additional ActionBar surface

| Upstream class | Direct imports | Specific concern |
|---|---:|---|
| `ActionBarMenu.java` | 18 | Uses filters, RLottie and Telegram utilities |
| `ActionBarMenuItem.java` | 81 | Directly imports `UserConfig`, `TLRPC`, animated emoji, image and reaction components |
| `ActionBarPopupWindow.java` | 46 | Direct `UserConfig` and Telegram view-helper dependencies |

### Dependency edges that block a direct drop-in

**`ActionBarLayout`** directly imports or references `LaunchActivity`, `ChatActivity`, `MainTabsActivity`, `StoryViewer`, `BotWebViewSheet`, `AttachSheetDialog`, `ChatAttachAlert`, `GroupCallPip`, `Bulletin`, `MessagesController`, `ImageLoader` and `SharedConfig`. The navigation class is therefore also a host for Telegram application features; it is not just a generic fragment stack.

**`BaseFragment`** imports `AccountInstance`, `UserConfig`, `MessagesController`, `MessagesStorage`, `ConnectionsManager`, `SendMessagesHelper`, `MediaController`, `FileLoader`, `NotificationCenter`, `NotificationsController`, `ContactsController`, `DownloadController` and `SecretChatHelper`, among other screen/media classes. Its default account field is initialized from `UserConfig.selectedAccount`. Copying it unchanged would implicitly introduce the Telegram account model into HamSeda.

**`Theme`** is not a color-constant file. It has direct imports for `TLRPC`, `TL_account`, `TL_keyboard`, `UserConfig`, `SharedConfig`, `MessagesController`, `FileLoader`, `NotificationCenter`, wallpaper loaders/stores and Telegram activities. The pinned source references `TLRPC` throughout its implementation. Importing it as a shortcut for the Telegram look would pull a significant part of Telegram's application runtime into the UI module.

**`INavigationLayout`** is useful as a contract to study, but not as a ready-made host. Its apparent small import surface hides references to concrete Telegram fragment, theme, drawer, message-drawable and transition types; its factory method instantiates the high-coupling `ActionBarLayout`.

### Engineering decision

1. Do not copy `ActionBarLayout`, `BaseFragment`, `ActionBar` or `Theme` into the isolated module until every required method and resource path is classified.
2. Do not satisfy any of those references with fake Telegram controllers, empty classes or classes that merely copy Telegram names.
3. For each UI operation retained, define a typed bridge to a real HamSeda capability: lifecycle/activity host, navigation result, local profile, conversation/message query, local media access, local notification/event delivery or existing file-transfer/messaging service.
4. Remove Telegram-only branches only through small, recorded upstream patches. Preserve the upstream View drawing, measurement, transition and touch code wherever its behavior is required.
5. Decompose `AndroidUtilities` and `Theme` by actual call sites of the selected UI components. Do not import either monolithic helper wholesale.
6. Keep the current five-file AAR compile-only. It is not yet a runtime dependency of the app and is not packaged into the APK.

### CI enforcement added in this stage

`.github/scripts/verify-telegram-ui-boundary.sh` now rejects direct imports of Telegram account/network/messaging/storage/media controllers, Telegram app entry screens, and Compose inside `:telegram-ui-runtime`. It also rejects adding the AAR to the app Gradle dependencies before the GPL-2.0 integration review. This is intentionally a **direct-import boundary check**, not a claim that the full transitive dependency graph is complete.

### Stage 1 exit status

Stage 1 remains **in progress**. The principal entry-point surface and the first recursive base-class edge (`ClickableAnimatedTextView` → `AnimatedTextView` → `AndroidUtilities` + `Theme`) have been traced. Resource/drawable/font/native-library closure and method-by-method HamSeda adapter mapping for the navigation spine remain open. No Telegram navigation class is claimed to be integrated at this point.
