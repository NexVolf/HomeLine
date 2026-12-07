# LocalCall for macOS

Menu bar WiFi voice calling app in Swift & SwiftUI (minimum macOS 13, Universal binary `arm64` + `x86_64`), byte-for-byte interoperable with the LocalCall Android app over the same WiFi network with no internet required.

## Build Without Xcode (Command Line Tools Only)

### Prerequisites
Install Xcode Command Line Tools if not already present:
```bash
xcode-select --install
```

### Build `.app` and `.dmg`
```bash
cd LocalCallMac

# 1. Run unit tests
swift test

# 2. Build Universal binary (arm64 + x86_64), assemble LocalCall.app, ad-hoc sign, and package LocalCall.dmg
chmod +x scripts/build_app.sh
./scripts/build_app.sh
```

Outputs:
- `LocalCallMac/build/LocalCall.app`
- `LocalCallMac/build/LocalCall.dmg`

## First-Run Instructions

1. **Opening an unsigned/ad-hoc signed app**:
   - Drag `LocalCall.app` to `/Applications` (or run from `build/LocalCall.app`).
   - If downloaded from GitHub Actions/internet, clear Gatekeeper quarantine or right-click `LocalCall.app` > **Open**:
     ```bash
     xattr -dr com.apple.quarantine /Applications/LocalCall.app
     ```
2. **Permissions**:
   - **Local Network**: macOS prompts on first discovery (`Test Discovery` in Onboarding). Allow it so Bonjour (`_localcall._tcp`) and UDP broadcast (`45454`) work.
   - **Microphone**: Prompted on Onboarding or first call; verify in **System Settings > Privacy & Security > Microphone**.
   - **Notifications**: Prompted during Onboarding for incoming/missed call banners.
3. **Start at Login**:
   - Toggle **Start at Login** in Onboarding or **Settings** (`SMAppService.mainApp.register()`).

## Idle App Nap & Background Reachability

While idle, `LocalCall` holds zero `IOPMAssertion`s and registers a `.background` `ProcessInfo` activity (`NSActivityBackground`) so macOS can apply App Nap and throttle timers cleanly. Incoming calls still wake the app immediately because:
- `NWListener` on TCP `45455` and the Bonjour registration are managed by kernel sockets / `mDNSResponder`, which deliver incoming connections immediately regardless of App Nap.
- UDP `45454` reads use a kernel-driven `DispatchSourceRead` (no polling loop), and periodic heartbeats use a 15% timer leeway.

## Power Verification

Check RAM, CPU, assertions, and adaptive power logs while running:

```bash
# 1. Find PID
pgrep -x LocalCall

# 2. Inspect RSS memory and CPU (~0% idle, target < 60 MB RSS)
top -pid $(pgrep -x LocalCall)

# 3. Verify zero sleep assertions when idle, and PreventUserIdleSystemSleep during an active call
pmset -g assertions | grep -i -C 2 LocalCall

# 4. Stream live power/heartbeat logs
log stream --predicate 'category == "LocalCallPower"' --info
```

## Cross-Device Testing & Troubleshooting Checklist

- [ ] **Mac -> Android**: Call Android from Mac Contacts; verify Android rings over lock screen, answers, and audio flows both directions.
- [ ] **Android -> Mac**: Call Mac from Android; verify floating borderless incoming call panel appears on the screen with the mouse cursor, rings via system sound, and answers cleanly.
- [ ] **Mac <-> Mac**: Verify Bonjour (`_localcall._tcp`) + UDP `HB` discovery and bidirectional audio + live output switching (Speakers / Headphones / AirPods).
- [ ] **Busy**: Place a second call to a device already in a call; verify `BUSY` response and missed-call log.
- [ ] **Missed Call (30s timeout)**: Let incoming call ring 30s unanswered; verify call stops ringing and posts missed-call notification with **Call Back**.
- [ ] **Do Not Disturb**: Toggle DND on receiver; verify incoming call rejects silently and logs as missed.
- [ ] **Network Change / Sleep-Wake**: Switch WiFi networks or sleep/wake Mac; verify `NWPathMonitor` / `NSWorkspace` tears down and rebuilds discovery cleanly.

### Troubleshooting
- **Devices don't appear**: Turn **OFF** `AP isolation / client isolation` on your WiFi router, or use **Add Manually** with the peer's WiFi IP.
- **Incoming calls blocked on Mac**: Check **System Settings > Network > Firewall** and allow `LocalCall.app` for incoming connections.
- **No discovery after denying prompt**: Toggle **System Settings > Privacy & Security > Local Network > LocalCall** ON.
- **VPN interference**: Disable split/full-tunnel VPNs that intercept local subnet broadcasts or `192.168.x.x` traffic.
