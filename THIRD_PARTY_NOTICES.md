# Third-party notices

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

The adapted copy is distributed under GNU GPL version 3.0 only, relying on the original source file's explicit “version 2 or later” grant. The full license text is in [LICENSE](LICENSE).

HamSeda is an independent, unofficial application. It does not include Telegram's application logo or claim to be an official Telegram client. No Telegram trademark license is granted by this notice.
