# LocalCall

Offline local-WiFi voice calling app for Android in Kotlin and Jetpack Compose (Material 3). Makes real-time voice calls between phones on the same WiFi network with no internet, no SIM card, and no external servers.

## Features

- **Zero-Internet Discovery**: mDNS (`NsdManager` `_localcall._tcp`, service name = device UUID, TXT `uuid`/`name`/`port`/`v=1`) with UDP broadcast fallback (`45454`, JSON `{"t":"HB","v":1,"uuid":...,"name":...,"port":45455}`), last-known endpoint caching in Room, and `ConnectivityManager.NetworkCallback` reacting strictly to WiFi without requiring internet validation.
- **Direct TCP Signaling (`45455`)**: Newline-delimited JSON with `"t"` and `"v":1` (`INVITE`, `RINGING`, `ACCEPT`, `REJECT`, `BUSY`, `END`, `PING`/`PONG` with `callId`), 30-second answer timeout, busy handling, Do Not Disturb silent rejection, and 15-second connection-drop detection.
- **Low-Latency Voice Audio**: `AudioRecord` (`VOICE_COMMUNICATION`, 16 kHz mono signed 16-bit LE PCM) -> 20 ms UDP frames (4-byte big-endian `uint32` sequence number + 640-byte payload = 644 bytes, strict peer source-IP check) -> `AudioTrack` with a fixed-allocation adaptive jitter buffer (60–100 ms), `AcousticEchoCanceler` / `NoiseSuppressor` / `AutomaticGainControl`, live packet-loss & jitter quality indicator, speaker/earpiece/Bluetooth routing, and cellular call audio-focus interruption handling.
- **Battery & RAM Disciplined Background**: Idle `CallService` runs as `connectedDevice`, promoting to `microphone|connectedDevice` only while a call is active from a visible Activity. Zero `WakeLock` / `WifiLock` while idle; adaptive heartbeat (`5s` / `30s` / `60s`) across `Fast`, `Balanced`, and `Eco` modes; `MulticastLock` held only while screen is on or refreshing; `BootReceiver` + 15-minute `WorkManager` watchdog.
- **Pure-Kotlin QR & Manual IP Contact Setup**: Generates a local peer QR code (`PureQrEncoder`) in Settings without heavy camera/barcode dependencies, plus manual IP probing (`WHOAMI`/`IAM`) and link/QR payload parsing.

## Build Without Android Studio (CLI Only)

### Prerequisites
- **JDK 17**
- **Android SDK Command-Line Tools** (`sdkmanager`)

### Exact CLI Build Steps

```bash
# 1. Install required Android SDK components (accept licenses once)
yes | sdkmanager --licenses
sdkmanager "platforms;android-34" "build-tools;34.0.0"

# 2. Ensure ANDROID_HOME and JAVA_HOME point to your SDK and JDK 17
export ANDROID_HOME=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk-17

# 3. Make the Gradle wrapper executable
chmod +x gradlew

# 4. Run unit tests
./gradlew testDebugUnitTest

# 5. Build an installable debug APK (uses auto-generated debug keystore)
./gradlew assembleDebug
```

The output APK is written to:
`app/build/outputs/apk/debug/app-debug.apk`

Install directly onto a connected phone via USB debugging:
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
