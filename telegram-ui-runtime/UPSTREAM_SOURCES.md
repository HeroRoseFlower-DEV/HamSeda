# Upstream source inventory — telegram-ui-runtime

All Java source entries in this module are copied verbatim from the official Telegram Android repository at:

- Repository: https://github.com/TelegramMessenger/Telegram-Android
- Commit: `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- Commit message: Telegram 13.4.6 (7421)
- License: GNU GPL version 2; exact upstream license text is included as `LICENSE-GPL-2.0` in this module

## Imported source files

| Local path | Upstream path | Upstream Git blob SHA | Local modifications |
|---|---|---|---|
| `src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java` | `TMessagesProj/src/main/java/org/telegram/ui/Components/CubicBezierInterpolator.java` | `3a9cae100e17a03abacf2f4df71db2b82757b968` | None; byte-identical |
| `src/main/java/org/telegram/ui/Components/EmptyStubSpan.java` | `TMessagesProj/src/main/java/org/telegram/ui/Components/EmptyStubSpan.java` | `ac63e03e6210dfb5177dc9562e84441359b9a716` | None; byte-identical |

CI verifies each local file using `git hash-object` against its upstream Git blob SHA. Updating the upstream commit requires updating this manifest and reviewing every affected source checksum.

## Build boundary

The module is an isolated source-compilation target. The app does not yet depend on it at runtime, and its AAR is not packaged into the HamSeda APK. This keeps the first compile experiment separate from application distribution while the upstream GPL obligations and the app's existing Apache-2.0 licensing are reviewed.

## Dependency observations

- `CubicBezierInterpolator` imports Android framework classes plus `androidx.core.graphics.PathParser`; no Telegram account, messaging, storage, network or global-controller package is imported.
- `EmptyStubSpan` imports Android text/graphics classes plus AndroidX annotations; no Telegram package is imported.
- Neither class is a page, navigation controller, Theme service or chat/dialog runtime. They are only the first low-coupling building blocks.


## Additional low-coupling native views

| Local path | Upstream path | Upstream Git blob SHA | Local modifications |
|---|---|---|---|
| `src/main/java/org/telegram/ui/Components/CorrectlyMeasuringTextView.java` | `TMessagesProj/src/main/java/org/telegram/ui/Components/CorrectlyMeasuringTextView.java` | `32e43722d08d8bdf474e4da52395cedf4c9ef8a4` | None; byte-identical |
| `src/main/java/org/telegram/ui/Components/TextViewSwitcher.java` | `TMessagesProj/src/main/java/org/telegram/ui/Components/TextViewSwitcher.java` | `1099aa2c98b34ba2dc90d09eaa7be64da0d8d8b8` | None; byte-identical |
| `src/main/java/org/telegram/ui/Components/FadingTextViewLayout.java` | `TMessagesProj/src/main/java/org/telegram/ui/Components/FadingTextViewLayout.java` | `968f5107daaf83892ec20ac81337e6e6e73f666f` | None; byte-identical |

These files have zero direct `org.telegram.*` import declarations at the pinned revision. They are Android View/text components, not Telegram account/network controllers. Their transitive class and resource dependencies are checked by the Android library compile.


## Deferred upstream component

`ClickableAnimatedTextView` is intentionally **not** included in the currently compiled slice. Although it has no direct `org.telegram.*` import, it extends upstream `AnimatedTextView` (upstream blob SHA `4903cb5dcf3eff4c900c0ea9d43337f45b589050`, 1,510 lines). That base class imports Telegram `AndroidUtilities` and `Theme`, so compiling the subclass in isolation would require pulling in global Telegram helpers and their transitive application/runtime dependencies.

The subclass source blob is `faa6bbc9f8e3ea73b4471ede3cb2f126f352647d`. It remains available in the pinned upstream submodule, but it is deferred from this module until its base-class dependency closure is separately audited. No stub or imitation of `AnimatedTextView` is permitted.
