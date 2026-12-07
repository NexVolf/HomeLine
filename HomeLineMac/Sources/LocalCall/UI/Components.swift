import CoreImage
import CoreImage.CIFilterBuiltins
import SwiftUI

public enum LightPalette {
    // Pure white primary + #F2F2F7 secondary, black/grey text, ONLY green & red accents (NO blue!)
    public static let background = Color.white // #FFFFFF
    public static let secondary = Color(red: 0.949, green: 0.949, blue: 0.969) // #F2F2F7
    public static let surface = Color.white
    public static let searchBg = Color(red: 0.949, green: 0.949, blue: 0.969) // #F2F2F7
    public static let hairline = Color(red: 0.898, green: 0.898, blue: 0.918) // #E5E5EA

    public static let textPrimary = Color(red: 0.067, green: 0.067, blue: 0.075) // #111113
    public static let textSecondary = Color(red: 0.424, green: 0.424, blue: 0.439) // #6C6C70
    public static let textTertiary = Color(red: 0.557, green: 0.557, blue: 0.576) // #8E8E93

    public static let green = Color(red: 0.204, green: 0.780, blue: 0.349) // #34C759
    public static let greenSoft = Color(red: 0.914, green: 0.976, blue: 0.929)
    public static let red = Color(red: 1.0, green: 0.231, blue: 0.188) // #FF3B30
    public static let redSoft = Color(red: 1.0, green: 0.925, blue: 0.918)
    public static let offlineDot = Color(red: 0.682, green: 0.682, blue: 0.698)
}

public func initialsForName(_ name: String) -> String {
    let parts = name.trimmingCharacters(in: .whitespacesAndNewlines)
        .split(whereSeparator: { $0.isWhitespace })
        .map(String.init)
    if parts.isEmpty { return "?" }
    if parts.count == 1, let first = parts.first {
        return String(first.prefix(2)).uppercased()
    }
    let firstChar = parts.first?.prefix(1) ?? ""
    let lastChar = parts.last?.prefix(1) ?? ""
    return "\(firstChar)\(lastChar)".uppercased()
}

public func hexColor(_ raw: String?) -> Color? {
    guard let hex = raw?.trimmingCharacters(in: .whitespacesAndNewlines)
        .replacingOccurrences(of: "#", with: ""),
          hex.count == 6,
          let value = UInt32(hex, radix: 16)
    else { return nil }
    let r = Double((value >> 16) & 0xFF) / 255.0
    let g = Double((value >> 8) & 0xFF) / 255.0
    let b = Double(value & 0xFF) / 255.0
    return Color(red: r, green: g, blue: b)
}

private func isDarkHexColor(_ raw: String?) -> Bool {
    guard let hex = raw?.trimmingCharacters(in: .whitespacesAndNewlines)
        .replacingOccurrences(of: "#", with: ""),
          hex.count == 6,
          let value = UInt32(hex, radix: 16)
    else { return false }
    let r = Double((value >> 16) & 0xFF) / 255.0
    let g = Double((value >> 8) & 0xFF) / 255.0
    let b = Double(value & 0xFF) / 255.0
    let luminance = 0.2126 * r + 0.7152 * g + 0.0722 * b
    return luminance < 0.45
}

public struct InitialsAvatar: View {
    public let name: String
    public let seed: String
    public var size: CGFloat = 42
    public var isOnline: Bool? = nil
    public var avatarColor: String? = nil

    public init(
        name: String,
        seed: String,
        size: CGFloat = 42,
        isOnline: Bool? = nil,
        avatarColor: String? = nil
    ) {
        self.name = name
        self.seed = seed
        self.size = size
        self.isOnline = isOnline
        self.avatarColor = avatarColor
    }

    public var body: some View {
        let fill = hexColor(avatarColor) ?? LightPalette.secondary
        let fg: Color = isDarkHexColor(avatarColor) ? .white : LightPalette.textPrimary
        ZStack(alignment: .bottomTrailing) {
            Circle()
                .fill(fill)
                .frame(width: size, height: size)
                .overlay(
                    Circle()
                        .stroke(LightPalette.hairline, lineWidth: 0.75)
                )
                .overlay(
                    Text(initialsForName(name))
                        .font(.system(size: size * 0.36, weight: .semibold))
                        .foregroundColor(fg)
                )

            if let isOnline {
                let dotSize = min(max(size * 0.27, 9), 14)
                Circle()
                    .fill(isOnline ? LightPalette.green : LightPalette.offlineDot)
                    .frame(width: dotSize, height: dotSize)
                    .overlay(Circle().stroke(Color.white, lineWidth: 1.8))
            }
        }
    }
}

public struct SignalBarsView: View {
    public let bars: Int?

    public init(bars: Int?) {
        self.bars = bars
    }

    public var body: some View {
        if let bars {
            let clamped = min(max(bars, 0), 4)
            let heights: [CGFloat] = [4, 7, 10, 14]
            let activeColor = Color(red: 0.235, green: 0.235, blue: 0.263).opacity(0.9)
            let inactiveColor = Color(red: 0.820, green: 0.820, blue: 0.839)
            HStack(alignment: .bottom, spacing: 2) {
                ForEach(0..<4, id: \.self) { idx in
                    RoundedRectangle(cornerRadius: 1.2)
                        .fill(idx < clamped ? activeColor : inactiveColor)
                        .frame(width: 2.5, height: heights[idx])
                }
            }
            .frame(height: 14)
            .accessibilityLabel("Link quality \(clamped) of 4 bars")
        } else {
            Text("–")
                .font(.system(size: 13, weight: .medium))
                .foregroundColor(LightPalette.textTertiary)
                .accessibilityLabel("Offline")
        }
    }
}

public struct LightCard<Content: View>: View {
    private let content: Content

    public init(@ViewBuilder content: () -> Content) {
        self.content = content()
    }

    public var body: some View {
        VStack(spacing: 0) {
            content
        }
        .background(LightPalette.secondary)
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(LightPalette.hairline, lineWidth: 0.5)
        )
    }
}

public struct HairlineDivider: View {
    public var leadingPadding: CGFloat = 0

    public init(leadingPadding: CGFloat = 0) {
        self.leadingPadding = leadingPadding
    }

    public var body: some View {
        Rectangle()
            .fill(LightPalette.hairline)
            .frame(height: 0.5)
            .padding(.leading, leadingPadding)
    }
}

/// Custom monochrome segmented selector avoiding AppKit's default blue focus/selection chrome.
public struct MinimalSegmentedPicker<Option: Hashable>: View {
    public let options: [(label: String, value: Option)]
    @Binding public var selection: Option

    public init(options: [(label: String, value: Option)], selection: Binding<Option>) {
        self.options = options
        self._selection = selection
    }

    public var body: some View {
        HStack(spacing: 2) {
            ForEach(Array(options.enumerated()), id: \.offset) { _, option in
                let isSelected = option.value == selection
                Button {
                    selection = option.value
                } label: {
                    Text(option.label)
                        .font(.system(size: 12, weight: isSelected ? .semibold : .medium))
                        .foregroundColor(isSelected ? LightPalette.textPrimary : LightPalette.textSecondary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 6)
                        .background(
                            RoundedRectangle(cornerRadius: 7, style: .continuous)
                                .fill(isSelected ? Color.white : Color.clear)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 7, style: .continuous)
                                .stroke(isSelected ? LightPalette.hairline : Color.clear, lineWidth: 0.5)
                        )
                }
                .buttonStyle(.plain)
            }
        }
        .padding(3)
        .background(LightPalette.secondary)
        .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 9, style: .continuous)
                .stroke(LightPalette.hairline, lineWidth: 0.5)
        )
    }
}

/// Custom monochrome/green toggle switch with zero default macOS blue tint.
public struct MinimalToggleRow: View {
    public let title: String
    public var subtitle: String? = nil
    @Binding public var isOn: Bool

    public init(_ title: String, subtitle: String? = nil, isOn: Binding<Bool>) {
        self.title = title
        self.subtitle = subtitle
        self._isOn = isOn
    }

    public var body: some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                    .font(.system(size: 13, weight: .regular))
                    .foregroundColor(LightPalette.textPrimary)
                if let subtitle {
                    Text(subtitle)
                        .font(.system(size: 11))
                        .foregroundColor(LightPalette.textSecondary)
                }
            }
            Spacer()
            MinimalSwitch(isOn: $isOn)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
    }
}

public struct MinimalSwitch: View {
    @Binding public var isOn: Bool

    public init(isOn: Binding<Bool>) {
        self._isOn = isOn
    }

    public var body: some View {
        Button {
            withAnimation(.easeInOut(duration: 0.16)) {
                isOn.toggle()
            }
        } label: {
            ZStack(alignment: isOn ? .trailing : .leading) {
                Capsule()
                    .fill(isOn ? LightPalette.green : LightPalette.hairline)
                    .frame(width: 38, height: 22)
                Circle()
                    .fill(Color.white)
                    .frame(width: 18, height: 18)
                    .overlay(Circle().stroke(Color.black.opacity(0.08), lineWidth: 0.5))
                    .padding(2)
            }
        }
        .buttonStyle(.plain)
        .accessibilityValue(isOn ? "On" : "Off")
    }
}

public struct RoundCallButton: View {
    public let systemImage: String
    public let label: String
    public let background: Color
    public let foreground: Color
    public var size: CGFloat = 56
    public var borderColor: Color? = nil
    public let action: () -> Void

    public var body: some View {
        VStack(spacing: 7) {
            Button(action: action) {
                Circle()
                    .fill(background)
                    .frame(width: size, height: size)
                    .overlay(
                        Circle()
                            .stroke(borderColor ?? .clear, lineWidth: borderColor == nil ? 0 : 0.75)
                    )
                    .overlay(
                        Image(systemName: systemImage)
                            .font(.system(size: size * 0.36, weight: .medium))
                            .foregroundColor(foreground)
                    )
            }
            .buttonStyle(.plain)

            Text(label)
                .font(.system(size: 12, weight: .medium))
                .foregroundColor(LightPalette.textPrimary)
                .lineLimit(1)
        }
    }
}

public struct CoreImageQRView: View {
    public let payload: String
    public var size: CGFloat = 170

    private let context = CIContext()

    public var body: some View {
        if let cgImage = generateQR() {
            Image(nsImage: NSImage(cgImage: cgImage, size: NSSize(width: size, height: size)))
                .interpolation(.none)
                .resizable()
                .scaledToFit()
                .frame(width: size, height: size)
                .padding(10)
                .background(Color.white)
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .stroke(LightPalette.hairline, lineWidth: 0.75)
                )
        }
    }

    private func generateQR() -> CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(payload.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 8, y: 8))
        return context.createCGImage(scaled, from: scaled.extent)
    }
}

public func formatDuration(_ seconds: Int) -> String {
    let s = max(0, seconds)
    return String(format: "%02d:%02d", s / 60, s % 60)
}

public func formatCallTimestamp(_ date: Date) -> String {
    let cal = Calendar.current
    let timeFormatter = DateFormatter()
    timeFormatter.dateFormat = "HH:mm"
    if cal.isDateInToday(date) {
        return timeFormatter.string(from: date)
    }
    if cal.isDateInYesterday(date) {
        return "Yesterday, \(timeFormatter.string(from: date))"
    }
    let full = DateFormatter()
    full.dateFormat = "MMM d, HH:mm"
    return full.string(from: date)
}
