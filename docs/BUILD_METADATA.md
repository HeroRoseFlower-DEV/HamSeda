# Build metadata (maintainers)

This file is intentionally separate from the end-user README. The values below
are synchronized with source by `.github/scripts/verify-consistency.sh`.

| Field | Source value |
|---|---|
| نسخهٔ نمایشی برنامه (`versionName`) | `1.2` |
| کد نسخه (`versionCode`) | `3` |
| پروتکل ارتباطی سیم (`Protocol.VERSION`) | `7` |
| نرخ هدف Opus (`DEFAULT_BITRATE_BPS`) | `32_000 bps` |
| Android Gradle Plugin | `9.5.3` |
| Gradle Wrapper | `9.9.4` |
| Android NDK | `30.0.16248370` |
| CMake | `4.5.1` |

The README is deliberately user-facing and must not regain build internals,
protocol constants, CI requirements, or release-maintainer metadata.
