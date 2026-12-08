# HomeLine for Windows (`HomeLineWin/`)

Native **WPF (.NET 10)** local-WiFi voice calling client for **Windows 10 (19041+) and Windows 11** (`x64` and `ARM64`), wire-compatible with **HomeLine Android** (`app/`) and **HomeLine macOS** (`HomeLineMac/`).

## Architecture

- **`src/HomeLine.Protocol`**: Pure `.NET 10` cross-platform protocol library:
  - Wire signaling (`TCP 45455`, newline-delimited JSON, `v1`/`v2`, `HELLO`, `PEERS` gossip, `WHOAMI`/`IAM`, `INVITE` + `via`/`to` relay, `RINGING`, `WAITING`, `ACCEPT`, `REJECT`, `BUSY`, `END`, `HOLD`, `RESUME`, `PING`/`PONG` 5s/15s, `REC`, `ADD`, `CONF`, `LEAVE`).
  - UDP discovery (`45454` `HB` heartbeats) + mDNS/DNS-SD (`_homeline._tcp.local.` via `Makaretu.Dns.Multicast`, zero Apple Bonjour dependency) + adapter preference (`PhysicalFirst`, `PhysicalOnly`, `AllInterfaces` filtering Hyper-V/WSL/Docker/VPN/Loopback) + `/24` unicast probe fallback.
  - Adaptive Opus/PCM16 UDP audio engine (`Concentus 2.2.3` managed C# Opus — works on `x64` and `ARM64` with zero native `.dll` dependency), In-Band FEC, RED-lite (`seq - 1`), PLC, 60–200 ms jitter buffer, RTCP-like `RR` reports (`0x52`), DSCP `EF` (`0xB8`), TCP relay fallback when UDP audio is blocked, and 4-party star-topology mix-minus conferencing.
- **`src/HomeLine.App`**: Pure-white minimalist Apple-Phone-style WPF application (`PerMonitorV2` DPI aware):
  - Single-instance mutex (`Local\HomeLine_SingleInstance_Mutex`), dynamic tray badge (`H.NotifyIcon.Wpf` with EcoQoS disabled), `--minimized` login launch support.
  - Non-activating cursor-monitor borderless incoming call popup (`WS_EX_NOACTIVATE`) with optional **Slide to Answer** + Windows `ToastScenario.IncomingCall` notification + floating Mini Call Widget.
  - WASAPI shared-mode event-driven audio (`NAudio 3.3.0`) with `AudioStreamCategory.Communications`, MMCSS `"Pro Audio"` thread priority, `timeBeginPeriod(1)`, EcoQoS disablement (`PROCESS_POWER_THROTTLING_EXECUTION_SPEED`) and `ES_SYSTEM_REQUIRED` during calls, dynamic mix-format resampling (`WdlResamplingSampleProvider`), Bluetooth HFP/A2DP pairing, `IMMNotificationClient` hotplug recovery, and mixed `.m4a` (`.wav` fallback) call recording.
  - **Audio / Echo Cancellation Notes**: Uses Windows WASAPI `AcousticEchoCancellationControl` when supported by the OS and audio driver. Legacy Windows Voice Capture DMO (`CLSID_CWMAudioAEC`) raw `IMediaObject` mic/speaker loopback alignment is unreliable across Bluetooth/virtual drivers (Voicemeeter, VB-Cable, Nahimic/Waves APO), so when OS/driver AEC is absent, HomeLine applies a lightweight lock-free software echo-suppression attenuation filter and recommends headphones in Settings.
- **`tests/HomeLine.Protocol.Tests`**: xUnit tests covering binary packet/RED-lite/RR roundtrips, jitter buffer adaptation/PLC, signaling JSON serialization, `PeerQrCodec`, and loopback engine calls.
- **`tools/HomeLine.LoopbackTest`**: Localhost dual-engine CLI smoke test verifying TCP signaling, UDP Opus audio exchange, mute/hold, and clean teardown.
- **`installer/HomeLine.iss`**: Inno Setup 6 script producing per-user or admin installs with Start Menu/Desktop shortcuts, optional `HKCU\...\Run` auto-start, optional Firewall rules (when admin), and clean uninstall.

## Building & Testing (Windows 10/11 + .NET 10 SDK)

```powershell
cd HomeLineWin
dotnet test HomeLine.sln --configuration Release
dotnet run --project tools/HomeLine.LoopbackTest/HomeLine.LoopbackTest.csproj --configuration Release

# Build self-contained portable ZIP + Inno Setup .exe (x64, arm64, or both)
.\scripts\build.ps1 -Version 1.0.0 -Arch x64
```
