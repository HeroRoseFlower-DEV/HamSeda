# Pinned upstream source

The official Telegram Android source is tracked as a Git submodule at:

- Path: `vendor/Telegram-Android`
- Repository: https://github.com/TelegramMessenger/Telegram-Android
- Pinned commit: `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- Source release at that commit: Telegram Android 13.4.6 (7421)

The submodule pins the source tree rather than copying a moving branch. This makes the complete original UI implementation available in the HamSeda checkout without silently following upstream changes.

## UI source entry points

- `TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java`
- `TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java`
- `TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java`
- `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBar.java`
- `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/ActionBarLayout.java`
- `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/BaseFragment.java`
- `TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java`
- `TMessagesProj/src/main/java/org/telegram/ui/Components/RecyclerListView.java`
- `TMessagesProj/src/main/java/org/telegram/ui/Cells/DialogCell.java`
- `TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java`
- `TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java`

## Checkout

A normal Git clone needs submodule initialization:

```bash
git submodule update --init vendor/Telegram-Android
```

The CI checkout is configured to initialize this top-level submodule. Telegram's own nested native-code submodules are intentionally not recursively fetched at this stage; they are not required just to inspect the Java UI source.

## Integration boundary

This repository must not start Telegram's account, MTProto, cloud messaging, or Telegram storage engines. Imported screen components will be connected to HamSeda's existing offline transport, encryption, Room storage, attachment pipeline, and PTT services through the bridge in `com.hamseda.walkie.telegrambridge`.

The submodule is the unmodified upstream source reference. Adapted files copied into HamSeda must keep their original headers and be listed in `THIRD_PARTY_NOTICES.md`.
