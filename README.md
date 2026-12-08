# HomeLine

[![Latest Release](https://img.shields.io/github/v/release/NexVolf/HomeLine?label=Download%20Latest&color=28CD41)](https://github.com/NexVolf/HomeLine/releases/latest)

**HomeLine** is an offline, local-WiFi voice calling suite with full **Android <-> macOS <-> Windows** interoperability:
- **Android** (`app/`): Kotlin + Jetpack Compose (minSdk 26, targetSdk 34)
- **macOS** (`HomeLineMac/`): Swift + SwiftUI menu bar app (macOS 13+, Universal `arm64` + `x86_64`)
- **Windows** (`HomeLineWin/`): .NET 10 WPF tray & calling app (Windows 10 19041+ / Windows 11, `x64` & `ARM64`)

Make real-time voice calls between phones, Macs, and Windows PCs on the same WiFi network or hotspot — **no internet, no SIM card, no phone numbers, and no external servers required.**

---

## Features

- **Zero-Internet Discovery**: mDNS/Bonjour (`_homeline._tcp`) paired with UDP broadcast discovery (`45454`), peer gossip exchange, cached endpoints, and manual QR / IP probing (`homeline://peer?...`).
- **Resilient Opus Voice Engine**: Concentus (Android) / `libopus` via `YbridOpus` (macOS) with VBR, In-Band FEC, RED-lite loss recovery, Packet Loss Concealment (PLC), 60–200 ms adaptive jitter buffer, and DSCP `EF` (`0xB8`) QoS on a single symmetric UDP socket.
- **4-Party Mix-Minus Group Calls**: Add up to 4 participants on a star topology hosted by the initiator, sending customized mix-minus audio streams to every peer, plus 1:1 call waiting, hold, swap, and merge.
- **Built-in Call Recording**: Mixes local microphone and remote voices privately to AAC `.m4a` (`.wav` fallback), broadcasts a visible `REC` notice banner to all participants, and includes an in-app Recordings library.
- **Instant Android Incoming Call UI**: 4-layer delivery (`Telecom` self-managed VoIP -> high-importance Full-Screen Intent -> direct launch -> `TYPE_APPLICATION_OVERLAY` backup) with an interactive Slide-to-Answer control and OEM popup diagnostics (**Call Popup Health**).
- **Minimal In-App Update Checker**: Checks GitHub Releases at most once every 24 hours from the foreground UI (or manually in Settings) without touching background services.

---

## Screenshots

> Add screenshots under `docs/screenshots/` before showcasing visually:
> - `docs/screenshots/android-recents.png` — Android Recents, Contacts & Settings
> - `docs/screenshots/android-incoming-call.png` — Lock-screen Slide-to-Answer UI
> - `docs/screenshots/macos-menubar.png` — macOS Menu Bar Popover & Active Call

---

## Download

Get the latest prebuilt **Android APK** (`HomeLine-android-vX.Y.Z.apk`), **macOS DMG** (`HomeLine-mac-vX.Y.Z.dmg`), and **Windows Installer / Portable ZIP** (`HomeLine-windows-x64-vX.Y.Z-setup.exe`, `HomeLine-windows-arm64-vX.Y.Z-setup.exe`) from:
- **[GitHub Latest Release](https://github.com/NexVolf/HomeLine/releases/latest)**

---

## Installation

### Android Setup
1. Download `HomeLine-android-vX.Y.Z.apk` from the latest release and open it on your phone.
2. When prompted, allow **Install unknown apps** for your browser or Files app.
3. Complete Onboarding and grant:
   - **Microphone** & **Nearby WiFi Devices**
   - **Notifications** & **Full-Screen Call Alerts**
   - **Display over other apps** (strongly recommended for instant popups over other apps)
   - **Battery optimization: Unrestricted / Don't optimize**
4. Open **Settings -> Call Popup Health** inside HomeLine to test locked/background popups and apply brand-specific instructions:
   - **Xiaomi / MIUI / HyperOS**: App Info -> *Autostart = ON*, *Show on Lock screen*, *Display pop-up windows while running in the background*.
   - **Vivo / iQOO / Oppo / Realme / OnePlus**: App Info -> *Allow background activity / Auto-launch* and lock the app in Recents if needed.
   - **Samsung One UI**: App Info -> *Appear on top = ON*, Battery -> *Unrestricted*.

### macOS Setup
1. Download `HomeLine-mac-vX.Y.Z.dmg`, open it, and drag **HomeLine.app** into **Applications**.
2. Because the macOS build is **ad-hoc signed** (not notarized with an Apple Developer ID), macOS Gatekeeper will warn on first launch:
   - **Option A**: Right-click (or Control-click) `HomeLine.app` -> **Open** -> **Open**.
   - **Option B (Terminal)**:
     ```bash
     xattr -dr com.apple.quarantine /Applications/HomeLine.app
     ```
3. Grant **Microphone** and **Local Network** permissions when prompted (or under **System Settings -> Privacy & Security**).

### Windows Setup
1. Download `HomeLine-windows-x64-vX.Y.Z-setup.exe` (or `arm64` on Snapdragon/ARM64 PCs) or the `-portable.zip` archive.
2. Run the installer (installs per-user cleanly with optional Start-at-login and Desktop shortcut).
3. On first launch, complete onboarding and click **Allow HomeLine in Windows Firewall** (or open **Check -> Allow HomeLine in Windows Firewall**) so Windows Defender Firewall permits incoming WiFi calls across Private and Public WiFi profiles.
4. Ensure **Settings -> Privacy & security -> Microphone -> Let desktop apps access your microphone** is enabled.

---

## How It Works (WiFi / Router Tip)

1. Both devices connect to the same WiFi router or mobile hotspot (`192.168.x.x`, `10.x.x.x`, or hotspot subnet).
2. Discovery advertises `_homeline._tcp` on mDNS/Bonjour and sends UDP heartbeats (`45454`).
3. Calls signal over TCP (`45455`) using newline-delimited JSON and stream encrypted-free local UDP Opus/PCM audio (`60–200 ms` jitter buffer) on the advertised socket.

### Router & Firewall Troubleshooting
- **Devices do not see each other**: Log into your router and turn **OFF** `AP Isolation` / `Client Isolation` / `Guest Mode`.
- **Same WiFi but discovery still silent**: Disable split/full-tunnel VPNs on either device, or tap **Add Contact Manually** / scan **Show My QR Code** in Settings.
- **Incoming calls fail on macOS**: Open **System Settings -> Network -> Firewall** and allow incoming connections for **HomeLine.app**, and verify **System Settings -> Privacy & Security -> Local Network -> HomeLine** is enabled.

---

## Building from Source (CLI Only)

### Android
Requires **JDK 17** and **Android SDK Command-Line Tools** (`platforms;android-34`, `build-tools;34.0.0`):
```bash
export ANDROID_HOME=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk-17
chmod +x gradlew

./gradlew testDebugUnitTest
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```
To verify a release build with R8 minification & resource shrinking (falls back to debug signing locally if release env vars are unset):
```bash
./gradlew assembleRelease
```

### macOS
Requires Xcode / Xcode Command Line Tools on macOS 13+:
```bash
cd HomeLineMac
swift test
chmod +x scripts/build_app.sh
VERSION=1.0.0 ./scripts/build_app.sh
# Outputs: HomeLineMac/build/HomeLine.app and HomeLineMac/build/HomeLine.dmg
```

### Windows
Requires **.NET 10 SDK** (and optionally **Inno Setup 6** for `-setup.exe`) on Windows 10/11:
```powershell
cd HomeLineWin
dotnet test HomeLine.sln --configuration Release
dotnet run --project tools/HomeLine.LoopbackTest/HomeLine.LoopbackTest.csproj --configuration Release
.\scripts\build.ps1 -Version 1.0.0 -Arch x64
# Outputs: HomeLineWin/dist/HomeLine-windows-x64-v1.0.0-setup.exe and -portable.zip
```

---

## Release Signing & GitHub Secrets Setup

Create your Android release keystore **ONCE** locally (never commit the `.jks` file):
```bash
keytool -genkeypair -v \
  -keystore homeline-release.jks \
  -alias homeline \
  -keyalg RSA -keysize 4096 -validity 10000
```
Encode the keystore as base64 (single line):
- **macOS**: `base64 -i homeline-release.jks | tr -d '\n'`
- **Linux**: `base64 -w 0 homeline-release.jks`

Add these **4 Repository Secrets** in GitHub (**Settings -> Secrets and variables -> Actions**):
1. `ANDROID_KEYSTORE_BASE64` — base64 output above
2. `KEYSTORE_PASSWORD` — keystore password
3. `KEY_ALIAS` — `homeline` (or the alias you chose)
4. `KEY_PASSWORD` — key password

> **CRITICAL WARNINGS**:
> - **Back up `homeline-release.jks` safely offline (password manager / encrypted USB).** If you lose this file or its passwords, existing users will NOT be able to upgrade future releases without uninstalling first (losing local contacts and call history).
> - **Debug vs Release Signatures**: A debug-signed APK (`HomeLine-debug-apk`) cannot update over a release-signed APK (`HomeLine-android-vX.Y.Z.apk`), and vice versa.

---

## Versioning & Cutting a Release

Tag versions use Semantic Versioning (`vMAJOR.MINOR.PATCH`). Android derives `versionCode` automatically as:
```text
versionCode = MAJOR * 10000 + MINOR * 100 + PATCH
```
For example: `v1.0.0` -> `versionName = "1.0.0"`, `versionCode = 10000`; `v1.2.3` -> `versionName = "1.2.3"`, `versionCode = 10203`.

To publish Android APK, Universal macOS DMG, and Windows x64/ARM64 installers + portable ZIPs to GitHub Releases:
```bash
git tag v1.0.1
git push origin v1.0.1
```
[release-android.yml](.github/workflows/release-android.yml), [release-mac.yml](.github/workflows/release-mac.yml), and [release-windows.yml](.github/workflows/release-windows.yml) trigger on `v*`, run tests, build artifacts + `.sha256` checksums, and attach all files to the GitHub Release.

---

## How In-App Updates Work

- **Android & macOS** check `https://api.github.com/repos/NexVolf/HomeLine/releases/latest` with a 5-second timeout **only when the foreground UI opens** (Recents on Android / menu bar popover on macOS) and at most once per 24 hours, or when manually tapped in **Settings -> Check for updates**.
- All network exceptions fail silently on offline WiFi.
- Tapping **Update** opens the release download URL in your browser/Download manager (no automatic background download or `REQUEST_INSTALL_PACKAGES`).

---

## Recording & Legal Notice

When recording starts on either device, HomeLine broadcasts a `REC` signaling event so every connected participant sees an active `"Recording"` indicator and banner. You are responsible for informing callers and complying with all local, state, and national call-recording consent laws.

---

## Privacy

- **Zero accounts, zero telemetry, zero analytics, zero relay cloud servers.**
- Calls, audio streams, contacts, discovery heartbeats, and recordings stay strictly on your own devices and local WiFi network.
- The **only** internet request HomeLine ever makes is the optional GitHub Releases API check for app updates (`api.github.com/repos/NexVolf/HomeLine/releases/latest`), which sends only standard `Accept` and `User-Agent` headers — **never contacts, UUIDs, device IPs, or call metadata**.
