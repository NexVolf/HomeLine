# Contributing to HomeLine

Thanks for contributing to **HomeLine**!

## Guidelines

1. **Maintain Android <-> macOS Protocol Compatibility**: Any change to JSON signaling, mDNS (`_homeline._tcp`), ports (`45454` / `45455`), or UDP audio packets must keep `app/` and `HomeLineMac/` interoperable and be documented in [docs/PROTOCOL.md](docs/PROTOCOL.md).
2. **Run Tests Before Opening a PR**:
   - Android: `./gradlew testDebugUnitTest assembleDebug`
   - macOS: `cd HomeLineMac && swift test && ./scripts/build_app.sh`
3. **Preserve Privacy & Hygiene**:
   - Never commit binaries (`*.apk`, `*.dmg`, `*.app/`), build caches, keystores, logs, or personal paths/hostnames.
   - Keep zero force-unwraps (`!`, `try!`, `as!`) in Swift code.
   - Do not add analytics, telemetry, or external internet dependencies outside the explicit foreground GitHub update check.
