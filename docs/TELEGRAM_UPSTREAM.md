# Telegram Android upstream source record

## Pinned source

- Project: Telegram Android
- Official repository: https://github.com/TelegramMessenger/Telegram-Android
- Pinned commit: `4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7`
- Commit page: https://github.com/TelegramMessenger/Telegram-Android/commit/4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7
- Commit date: 2026-12-08
- Upstream release marker in commit message: Telegram 13.4.6 (7421)
- Source license advertised by the upstream repository: GPL-2.0
- Source location in this repository: `vendor/Telegram-Android` (Git submodule)

The commit SHA is recorded as a Git gitlink, not as a moving branch or tag. The official commit endpoint was checked before adding the pin.

## Licensing and attribution rules

HamSeda's existing root `LICENSE` is Apache-2.0. The Telegram source is separately identified by its upstream GPL-2.0 license. The submodule boundary does **not** relicense Telegram code, and the HamSeda license file must not be treated as a replacement for upstream notices.

Before compiling, packaging or distributing a combined application containing imported Telegram source, complete a file-by-file license and compatibility review. Keep upstream copyright and license notices, preserve required attribution, publish corresponding source and modifications as required by the applicable upstream terms, and document the license of every additional vendored dependency. Do not silently change a third-party license or remove upstream notices.

This record is engineering provenance, not legal advice. If the combined distribution cannot satisfy all applicable licenses, do not package that combination; redesign the integration boundary before importing the affected code.

## Import policy

- Keep the official repository as the source of truth.
- Do not copy the full Telegram application module or initialize its full backend in HamSeda.
- Import only source files and resources required by the approved UI dependency closure.
- Maintain changes as a patch series against the pinned upstream commit.
- For each imported or patched file, record original upstream path, source SHA (or an upstream diff), local patch rationale and applicable license.
- Re-run the source comparison whenever the pinned revision changes.

## Known upstream integration risk

Telegram UI entry points are coupled to application-level objects and services (account configuration, controllers, storage, notifications, media and TL models). A UI class can look like a view-layer class while still reaching Telegram's account/network backend. Dependency decisions must therefore be based on actual imports and call paths, not package names.
