# Native Telegram Android UI migration

## Objective

Replace the Jetpack Compose presentation layer with the **actual upstream Telegram Android UI implementation**, pinned to a reviewable upstream revision. This is a source migration, not a visual imitation: upstream UI classes must retain traceable provenance and any local changes must be recorded as small, reviewable patches.

HamSeda remains an offline, direct-device application. Its existing Room storage, MessagingEngine, Wi-Fi Direct, Bluetooth, PTT/audio service, cryptography, file-transfer engine, permissions and local profile/settings remain the application backends.

## Hard boundaries

- Do not introduce Telegram accounts, MTProto, Telegram cloud/network messaging, Telegram server storage, Telegram push infrastructure or Telegram's business logic.
- Do not create empty/mock Telegram controllers or classes that merely copy Telegram class names to make upstream code compile.
- Do not rewrite upstream UI classes from scratch and describe them as Telegram source.
- Keep Kotlin for HamSeda services and domain logic. The migration concerns the UI runtime; there is no requirement to rewrite the backend in Java.
- Keep every imported upstream file identifiable by its upstream path and commit. Record each local modification and its reason.
- Keep HamSeda-only features as HamSeda-owned native pages, but build them with real Telegram UI primitives where appropriate.
- Do not remove Compose dependencies until the final Compose-zero gate is demonstrably satisfied.

## Baseline audit (main at `e7a88303df011406d8aa845a813e5c8f2750b4f7`)

The baseline is still Compose-led:

- `MainActivity.kt` extends `ComponentActivity`, calls `setContent`, and renders the `HamSedaRoot` composable.
- `HamSedaRoot` owns navigation state through a Compose `Screen` enum, Compose effects and a Material3 `Scaffold`.
- Compose pages include Home, Discovery, Pairing, Settings, Privacy, Diagnostics, Messages, Chat, File Transfer, Profile and the startup permission gate.
- `app/build.gradle.kts` applies the Kotlin Compose plugin, enables `buildFeatures.compose`, and declares Compose UI, Material3, lifecycle-compose and activity-compose dependencies.
- The main branch contains no Telegram UI runtime or Telegram source submodule.

The audit is based on the checked-in source tree and build files, not on earlier feature branches.

## Target architecture

1. **HamSeda host Activity** — owns process/lifecycle integration, service binding, saved language, Android permissions and Activity Result APIs. It must not be a Compose host.
2. **Telegram native navigation and UI runtime** — genuine upstream `ActionBarLayout`, `BaseFragment`, `ActionBar`, `Theme`, `RecyclerListView`, cells, dialogs, animation and image/text helpers, with only necessary documented boundary patches.
3. **HamSeda data bridge** — explicit adapters from upstream UI-facing operations to HamSeda domain APIs. The bridge must use real HamSeda stores/services and must not emulate Telegram's account or network controllers.
4. **HamSeda-native feature fragments** — Discovery, Pairing, PTT/Home, File Transfer, Diagnostics and privacy-specific pages have no direct Telegram screen equivalent. They will be native Android fragments using genuine Telegram UI components, not Compose and not fake Telegram screen classes.

### Screen mapping

| HamSeda area | Target implementation |
|---|---|
| Message list/search | Upstream `DialogsActivity` connected to a HamSeda conversation data source |
| Conversation | Upstream `ChatActivity`, message cells and associated native composer components, connected to HamSeda messages |
| Profile and standard settings patterns | Upstream-compatible native fragments/cells, reusing upstream screens only where their behavior is genuinely independent of Telegram account state |
| PTT/Home, Discovery, Pairing | HamSeda-owned native fragments using upstream ActionBar, RecyclerListView, cells, dialogs and bottom sheets |
| File transfer | HamSeda-owned native fragment backed by the existing LocalSend/file-transfer engine |
| Privacy and Diagnostics | HamSeda-owned native fragments backed by existing local settings and diagnostics |

## Staged execution plan

| Stage | Work | Exit criteria |
|---|---|---|
| 0. Source and legal boundary | Pin official upstream source, preserve its license and attribution, define forbidden Telegram backend imports | Exact commit verified; upstream license retained; no Telegram backend introduced |
| 1. Dependency closure | Build a file-level dependency graph for navigation, ActionBar, Theme, fragments, dialogs, chat, cells, assets and native helpers | Every required dependency is classified as upstream UI, Android/platform, replaceable boundary, or forbidden Telegram backend |
| 2. Native host | Replace Compose root hosting with a native Activity/view hierarchy and native navigation lifecycle | No Compose in Activity or root navigation; service binding and Android result APIs remain functional |
| 3. Dialogs | Integrate upstream dialogs/search UI and bind real HamSeda conversations | List, search, unread state, navigation and empty/error/loading states work |
| 4. Chat | Integrate upstream chat screen/message renderer and map real HamSeda messages | Text, replies, reactions, read/delivery state, local actions and scrolling work |
| 5. Composer | Integrate upstream composer/attachment affordances with HamSeda attachment and PTT flows | Text, document picker, image/file transfer and voice controls work without Telegram backend |
| 6. HamSeda feature pages | Migrate remaining Compose pages to native fragments and genuine Telegram UI primitives | No remaining Compose screen; all HamSeda-specific behavior remains connected to its current backend |
| 7. System behavior and polish | Theme, RTL, font, edge-to-edge, IME/navigation insets, accessibility and low-end device performance | No navigation-bar overlap; API 26+ and current Android behavior verified |
| 8. Compose removal | Remove Compose plugin, feature flag, BOM, libraries, tooling and Compose-only tests | Repository scan and Gradle dependency report show zero Compose references/dependencies |
| 9. Regression validation | Full build/test/device pass and backend regression checks | Debug/release builds, unit/instrumented tests, API 26/35+ checks and real-device flows pass |

## Current status on this branch

- Stage 0: complete for source pinning and engineering boundary documentation. The GPL-2.0 integration/distribution compatibility review remains a prerequisite before packaging imported source.
- Stage 1: direct imports of the principal navigation, theme, dialogs, chat, composer, message-cell and helper entry points have been inspected; see `TELEGRAM_UI_DEPENDENCY_AUDIT.md`. Five low-coupling upstream source files (`CubicBezierInterpolator`, `EmptyStubSpan`, `CorrectlyMeasuringTextView`, `TextViewSwitcher` and `FadingTextViewLayout`) are compiled in the isolated `:telegram-ui-runtime` Android library. This is a compile proof only, not a connected screen runtime. `ClickableAnimatedTextView` is deferred because its upstream base class `AnimatedTextView` imports Telegram `AndroidUtilities` and `Theme`. The recursive dependency closure for ActionBar/navigation/dialogs/chat remains in progress.
- Stage 2: partially implemented. `OpenDocument` is registered by `MainActivity` through the native Activity Result API; the selected URI and destination peer survive Activity recreation and are handed to `ChatScreen` once. The Compose root/navigation and screen implementations remain in place, so the native host migration is not complete.
- Stages 3–9: not yet implemented. Compose remains enabled until screen migration and the Compose-zero gate are complete.

## Acceptance gates

- Every imported Telegram class has a provenance record: upstream path, pinned commit, license and local patch list.
- No copied class is presented as byte-identical upstream unless verified against the pinned source.
- No Telegram account, MTProto, network messaging, cloud storage or Telegram database dependency appears in HamSeda's runtime.
- HamSeda's offline messaging, PTT, Wi-Fi Direct, Bluetooth, encryption and file transfer remain the active data plane.
- Activity Result and runtime permissions stay in native Android lifecycle APIs.
- Compose is retained only while required migrated pages still depend on it; deletion is the final migration step, not an early cleanup.
- Navigation, IME and system-bar insets are verified on gesture and three-button navigation, including the minimum supported API level.
- Performance is checked on lower-end hardware; decorative animation must not add expensive overdraw or continuous rendering.

## Contributor checkout

The Telegram source is a Git submodule. To inspect its pinned source locally:

```bash
git clone --recurse-submodules https://github.com/HeroRoseFlower-DEV/HamSeda.git
```

For an existing checkout:

```bash
git submodule update --init --recursive --depth 1
```

The current app build does not compile the submodule. The runtime dependency closure and licensing review must be completed before selected upstream files are added to an Android module.
