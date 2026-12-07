#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
APP_NAME="HomeLine"
TARGET_NAME="LocalCall"
RAW_VERSION="${VERSION:-1.0.0}"
APP_VERSION="${RAW_VERSION#v}"
APP_VERSION="${APP_VERSION%%-*}"
if [[ -z "$APP_VERSION" ]]; then
  APP_VERSION="1.0.0"
fi
BUILD_DIR="$ROOT_DIR/build"
APP_BUNDLE="$BUILD_DIR/$APP_NAME.app"
DMG_PATH="$BUILD_DIR/$APP_NAME.dmg"
ICONSET_DIR="$BUILD_DIR/AppIcon.iconset"
DMG_STAGING="$BUILD_DIR/dmg-staging"

echo "==> Building Universal release binary (arm64 + x86_64)..."
cd "$ROOT_DIR"
if [[ -z "${SDKROOT:-}" ]] && [[ -d "/Library/Developer/CommandLineTools/SDKs/MacOSX26.5.sdk" ]] && [[ ! -f "/Library/Developer/CommandLineTools/usr/lib/swift/host/plugins/libSwiftUIMacros.dylib" ]]; then
  export SDKROOT="/Library/Developer/CommandLineTools/SDKs/MacOSX26.5.sdk"
fi
swift build -c release --arch arm64 --arch x86_64

BIN_DIR="$(swift build -c release --arch arm64 --arch x86_64 --show-bin-path)"
BINARY_PATH="$BIN_DIR/$TARGET_NAME"
if [[ ! -f "$BINARY_PATH" ]]; then
  echo "Error: Built binary not found at $BINARY_PATH" >&2
  exit 1
fi
echo "==> Built universal binary: $(file "$BINARY_PATH")"

YBRID_FRAMEWORK="$(find "$ROOT_DIR/.build/artifacts" -path "*/YbridOpus.xcframework/macos-arm64_x86_64/YbridOpus.framework" -type d | head -n 1 || true)"
if [[ -z "$YBRID_FRAMEWORK" ]]; then
  echo "Error: YbridOpus.framework not found under .build/artifacts" >&2
  exit 1
fi

echo "==> Generating AppIcon.icns..."
rm -rf "$APP_BUNDLE" "$BUILD_DIR/LocalCall.app" "$BUILD_DIR/LocalCall.dmg" "$ICONSET_DIR" "$DMG_STAGING" "$DMG_PATH"
mkdir -p "$APP_BUNDLE/Contents/MacOS" "$APP_BUNDLE/Contents/Frameworks" "$APP_BUNDLE/Contents/Resources" "$ICONSET_DIR"

ICON_GEN_SWIFT="$BUILD_DIR/gen_icon.swift"
cat > "$ICON_GEN_SWIFT" <<'EOF'
import AppKit
import Foundation

guard CommandLine.arguments.count > 1 else { exit(1) }
let outDir = CommandLine.arguments[1]
let specs: [(String, Int)] = [
    ("icon_16x16.png", 16),
    ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32),
    ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128),
    ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256),
    ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512),
    ("icon_512x512@2x.png", 1024)
]

for (filename, px) in specs {
    guard let rep = NSBitmapImageRep(
        bitmapDataPlanes: nil,
        pixelsWide: px,
        pixelsHigh: px,
        bitsPerSample: 8,
        samplesPerPixel: 4,
        hasAlpha: true,
        isPlanar: false,
        colorSpaceName: .deviceRGB,
        bytesPerRow: 0,
        bitsPerPixel: 0
    ) else { continue }
    rep.size = NSSize(width: px, height: px)

    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)

    let rect = NSRect(x: 0, y: 0, width: px, height: px)
    let inset = CGFloat(px) * 0.06
    let cardRect = rect.insetBy(dx: inset, dy: inset)
    let radius = CGFloat(px) * 0.22
    let path = NSBezierPath(roundedRect: cardRect, xRadius: radius, yRadius: radius)

    if let grad = NSGradient(
        starting: NSColor(calibratedRed: 0.204, green: 0.780, blue: 0.349, alpha: 1.0),
        ending: NSColor(calibratedRed: 0.141, green: 0.651, blue: 0.271, alpha: 1.0)
    ) {
        grad.draw(in: path, angle: -90)
    }

    if let symbol = NSImage(systemSymbolName: "phone", accessibilityDescription: nil) {
        let cfg = NSImage.SymbolConfiguration(pointSize: CGFloat(px) * 0.44, weight: .semibold)
        let tinted = (symbol.withSymbolConfiguration(cfg) ?? symbol)
        let img = NSImage(size: NSSize(width: px, height: px), flipped: false) { r in
            NSColor.white.set()
            let s = tinted.size
            let target = NSRect(
                x: (r.width - s.width) / 2.0,
                y: (r.height - s.height) / 2.0,
                width: s.width,
                height: s.height
            )
            tinted.draw(in: target)
            return true
        }
        let finalSym = NSImage(size: NSSize(width: px, height: px), flipped: false) { r in
            img.draw(in: r)
            NSColor.white.set()
            r.fill(using: .sourceAtop)
            return true
        }
        finalSym.draw(in: rect)
    }

    NSGraphicsContext.restoreGraphicsState()
    if let pngData = rep.representation(using: .png, properties: [:]) {
        try? pngData.write(to: URL(fileURLWithPath: "\(outDir)/\(filename)"))
    }
}
EOF

swift "$ICON_GEN_SWIFT" "$ICONSET_DIR"
rm -f "$ICON_GEN_SWIFT"
iconutil -c icns "$ICONSET_DIR" -o "$APP_BUNDLE/Contents/Resources/AppIcon.icns"
rm -rf "$ICONSET_DIR"

echo "==> Assembling $APP_BUNDLE..."
cp "$BINARY_PATH" "$APP_BUNDLE/Contents/MacOS/$APP_NAME"
chmod +x "$APP_BUNDLE/Contents/MacOS/$APP_NAME"
cp -R "$YBRID_FRAMEWORK" "$APP_BUNDLE/Contents/Frameworks/YbridOpus.framework"

if ! otool -l "$APP_BUNDLE/Contents/MacOS/$APP_NAME" | grep -q "@executable_path/../Frameworks"; then
  install_name_tool -add_rpath "@executable_path/../Frameworks" "$APP_BUNDLE/Contents/MacOS/$APP_NAME"
fi

cp "$ROOT_DIR/Resources/Info.plist" "$APP_BUNDLE/Contents/Info.plist"
/usr/libexec/PlistBuddy -c "Set :CFBundleShortVersionString $APP_VERSION" "$APP_BUNDLE/Contents/Info.plist"
/usr/libexec/PlistBuddy -c "Set :CFBundleVersion $APP_VERSION" "$APP_BUNDLE/Contents/Info.plist"
plutil -lint "$APP_BUNDLE/Contents/Info.plist"

for key in NSMicrophoneUsageDescription NSLocalNetworkUsageDescription NSBonjourServices; do
  if ! /usr/libexec/PlistBuddy -c "Print :$key" "$APP_BUNDLE/Contents/Info.plist" >/dev/null 2>&1; then
    echo "Error: Missing required Info.plist key $key" >&2
    exit 1
  fi
done

echo "==> Ad-hoc signing embedded frameworks and app bundle with entitlements..."
codesign --force --sign - "$APP_BUNDLE/Contents/Frameworks/YbridOpus.framework"
codesign --force --deep --sign - --entitlements "$ROOT_DIR/Resources/HomeLine.entitlements" "$APP_BUNDLE"
codesign --verify --deep --strict "$APP_BUNDLE"
codesign -d --entitlements - "$APP_BUNDLE"

echo "==> Creating $DMG_PATH..."
mkdir -p "$DMG_STAGING"
cp -R "$APP_BUNDLE" "$DMG_STAGING/"
ln -s /Applications "$DMG_STAGING/Applications"
hdiutil create -volname "$APP_NAME" -srcfolder "$DMG_STAGING" -ov -format UDZO "$DMG_PATH"
rm -rf "$DMG_STAGING"

echo "==> Done!"
echo "App bundle: $APP_BUNDLE"
echo "Disk image: $DMG_PATH"
