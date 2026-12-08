# Changelog

All notable changes to **HomeLine** are documented in this file.

## [1.0.1] - 2026-12-08

### Added
- Native Windows WPF (.NET 10, `x64` & `ARM64`) client (`HomeLineWin/`) with WASAPI Communications audio, Concentus Opus + FEC/RED-lite/PLC, Makaretu mDNS + UDP 45454 discovery, non-activating cursor-monitor incoming call popup, system tray badge, Windows Firewall & Mic Privacy diagnostics, AAC/WAV call recording, and Inno Setup 6 installer.
- Windows CI job in `.github/workflows/ci.yml` and tag-triggered Windows release publishing in `.github/workflows/release-windows.yml`.

## [1.0.0] - 2026-12-07

### Added
- Cross-platform **Android** (`app/`) and **macOS** (`HomeLineMac/`) WiFi calling apps under unified **HomeLine** branding (`_homeline._tcp`).
- Opus voice transport (Concentus on Android & Windows, `libopus` / `YbridOpus` on macOS) with In-Band FEC, RED-lite recovery, PLC, 60–200 ms adaptive jitter buffer, and DSCP EF (`0xB8`).
- 4-layer incoming call UI on Android (`Telecom` self-managed connection, High-Importance Full-Screen Intent, direct launch, `TYPE_APPLICATION_OVERLAY` backup) with Slide-to-Answer and **Call Popup Health** diagnostics.
- 4-party star-topology mix-minus group calls (`ADD`, `CONF`, `LEAVE`) plus 1:1 call waiting, hold, swap, and merge.
- Private mixed call recording (AAC `.m4a` / `.wav`) with remote `REC` disclosure indicator and in-app **Recordings** manager.
- Foreground-only **Update Checker** targeting `NexVolf/HomeLine` GitHub Releases (24h check throttle + manual Settings check).
- GitHub Actions CI (`ci.yml`) and tag-triggered Android, macOS, and Windows release publishing (`release-android.yml`, `release-mac.yml`, `release-windows.yml`).
