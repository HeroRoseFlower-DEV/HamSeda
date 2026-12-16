# Telegram Android UI source integration

## Current stage: Phase 1 — source-backed conversation-list primitive

This pull request starts a staged integration of original Telegram Android UI source into HamSeda. It adapts the upstream `DividerCell` into `TelegramDividerCell` and mounts it in the real conversation list through a small Jetpack Compose `AndroidView` bridge. Attribution, the pinned upstream revision, the original per-file GPL notice and the modifications are recorded in [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).

The conversation list continues to read data from HamSeda's own Room-backed `MessagingEngine` / view models. The imported view is only a rendering component; it does not introduce Telegram accounts, cloud services, network protocol or Telegram data models.

## Why this is staged instead of a wholesale copy

Telegram's full `DialogsActivity`, `ChatActivity`, `ChatMessageCell` and `ChatActivityEnterView` are not standalone views. They depend on Telegram-specific account state, `TLRPC` models, controllers, theme resources, image pipeline, localization, custom RecyclerView classes, and a large set of helper views. Copying these files alone would leave HamSeda with unresolved imports and incompatible data contracts.

The next integration work must map those responsibilities onto HamSeda's existing architecture rather than importing Telegram's network/account stack:

1. Dialog list cells and headers: adapt the rendering primitives to HamSeda's conversation/profile models.
2. Chat message cells: map Telegram bubble, grouped-message, timestamp, delivery-state and selection rendering to HamSeda's local message model.
3. Composer: adapt the input bar and attachment affordances while preserving HamSeda's offline message transport and file picker.
4. Menus, transitions and theme: port only source files with verified per-file licensing and manageable dependencies; retain HamSeda's Persian/RTL and accessibility behavior.

## Invariants

- Do not replace `MessagingEngine`, local storage, wire protocol, pairing, encryption, Wi-Fi Direct, Bluetooth, push-to-talk or file-transfer behavior with Telegram services.
- Do not bring Telegram app branding or logos into HamSeda.
- Keep source provenance, exact upstream revision, the original license notice, and each meaningful adaptation in `THIRD_PARTY_NOTICES.md`.
- Treat full-screen/activity imports as blocked until their dependency graph and per-file licensing have been audited.
