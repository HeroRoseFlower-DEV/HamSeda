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
