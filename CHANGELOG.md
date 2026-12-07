# Changelog

All notable changes to **HomeLine** are documented in this file.

## [1.0.0] - 2026-12-07

### Added
- Cross-platform **Android** (`app/`) and **macOS** (`HomeLineMac/`) WiFi calling apps under unified **HomeLine** branding (`_homeline._tcp`).
- Opus voice transport (Concentus on Android, `libopus` / `YbridOpus` on macOS) with In-Band FEC, RED-lite recovery, PLC, 60–200 ms adaptive jitter buffer, and DSCP EF (`0xB8`).
- 4-layer incoming call UI on Android (`Telecom` self-managed connection, High-Importance Full-Screen Intent, direct launch, `TYPE_APPLICATION_OVERLAY` backup) with Slide-to-Answer and **Call Popup Health** diagnostics.
- 4-party star-topology mix-minus group calls (`ADD`, `CONF`, `LEAVE`) plus 1:1 call waiting, hold, swap, and merge.
- Private mixed call recording (AAC `.m4a` / `.wav`) with remote `REC` disclosure indicator and in-app **Recordings** manager.
- Foreground-only **Update Checker** targeting `NexVolf/HomeLine` GitHub Releases (24h check throttle + manual Settings check).
- GitHub Actions CI (`ci.yml`) and tag-triggered Android & macOS release publishing (`release-android.yml`, `release-mac.yml`).
