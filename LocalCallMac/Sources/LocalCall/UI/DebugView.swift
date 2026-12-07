import AppKit
import SwiftUI

public struct DebugDiagnosticsView: View {
    public let localUuid: String
    @ObservedObject public var callManager: CallManager
    @ObservedObject public var discoveryManager: DiscoveryManager
    @ObservedObject public var linkQualityTracker: LinkQualityTracker

    @State private var logLines: [String] = []
    @State private var popupLines: [String] = []
    @State private var copiedStatus = false

    public var body: some View {
        let stats = callManager.debugStats
        VStack(spacing: 0) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Diagnostics")
                        .font(.system(size: 22, weight: .bold))
                        .foregroundColor(LightPalette.textPrimary)
                    Text("Hold Option (⌥) + click menu icon anytime to inspect live audio & network telemetry")
                        .font(.system(size: 11))
                        .foregroundColor(LightPalette.textSecondary)
                }
                Spacer()
                Button {
                    AppLogger.shared.revealLogsInFinder()
                } label: {
                    Label("Reveal Logs", systemImage: "folder")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundColor(LightPalette.textPrimary)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(LightPalette.secondary)
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(LightPalette.hairline, lineWidth: 0.5))
                }
                .buttonStyle(.plain)

                ShareLogsButton()
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 14)
            .background(Color.white)

            HairlineDivider()

            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    sectionHeader("AUDIO & RTP TELEMETRY")
                    LightCard {
                        metricRow("TX Packets / Bytes", "\(stats.txPackets) pkts (\(stats.txBytes) B)")
                        HairlineDivider(leadingPadding: 14)
                        metricRow("RX Packets / Bytes", "\(stats.rxPackets) pkts (\(stats.rxBytes) B) • Rejected: \(stats.rejectedPackets)")
                        HairlineDivider(leadingPadding: 14)
                        metricRow(
                            "Loss / Jitter",
                            String(format: "%.1f%% loss • %.1f ms (target %d ms)", stats.lossPercent, stats.jitterMs, stats.jitterTargetMs)
                        )
                        HairlineDivider(leadingPadding: 14)
                        metricRow(
                            "FEC / PLC Recovery",
                            "In-Band FEC: \(stats.fecRecoveredPackets) • PLC: \(stats.plcConcealedFrames)"
                        )
                        HairlineDivider(leadingPadding: 14)
                        metricRow(
                            "Codec & Voice Processing",
                            "\(stats.codecName.uppercased()) • \(stats.bitrateKbps) kbps • \(stats.frameMs) ms • RED=\(stats.redEnabled ? "ON" : "OFF") • VP=\(stats.voiceProcessingEnabled ? "ON" : "OFF")"
                        )
                        HairlineDivider(leadingPadding: 14)
                        metricRow(
                            "UDP Audio Socket",
                            stats.localAudioPort > 0
                                ? ":\(stats.localAudioPort) -> \(stats.peerEndpoint.isEmpty ? "idle" : stats.peerEndpoint)"
                                : "Idle (no active socket)"
                        )
                        HairlineDivider(leadingPadding: 14)
                        VStack(alignment: .leading, spacing: 6) {
                            HStack {
                                Text("Mic Input Level")
                                    .font(.system(size: 12, weight: .medium))
                                    .foregroundColor(LightPalette.textPrimary)
                                Spacer()
                                Text("\(Int(stats.micLevel * 100))%")
                                    .font(.system(size: 12, weight: .medium).monospacedDigit())
                                    .foregroundColor(LightPalette.textSecondary)
                            }
                            GeometryReader { geo in
                                ZStack(alignment: .leading) {
                                    RoundedRectangle(cornerRadius: 4)
                                        .fill(LightPalette.hairline)
                                        .frame(height: 8)
                                    RoundedRectangle(cornerRadius: 4)
                                        .fill(stats.micLevel > 0.02 ? LightPalette.green : LightPalette.offlineDot)
                                        .frame(width: max(4, geo.size.width * CGFloat(min(max(stats.micLevel, 0), 1))), height: 8)
                                }
                            }
                            .frame(height: 8)
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)
                    }

                    sectionHeader("NETWORK & DISCOVERY STATE")
                    LightCard {
                        metricRow("Device UUID", localUuid)
                        HairlineDivider(leadingPadding: 14)
                        metricRow("Listener State", discoveryManager.listenerState.label)
                        HairlineDivider(leadingPadding: 14)
                        metricRow("Bonjour Browser", discoveryManager.browserState.label)
                        HairlineDivider(leadingPadding: 14)
                        if discoveryManager.activeInterfaces.isEmpty {
                            metricRow("Active IPv4 Interfaces", "None detected")
                        } else {
                            ForEach(Array(discoveryManager.activeInterfaces.enumerated()), id: \.element.id) { idx, iface in
                                metricRow(
                                    iface.isHotspot ? "\(iface.name) (Hotspot/Bridge)" : iface.name,
                                    iface.ip
                                )
                                if idx < discoveryManager.activeInterfaces.count - 1 {
                                    HairlineDivider(leadingPadding: 14)
                                }
                            }
                        }
                    }

                    let peers = discoveryManager.onlinePeers.values.sorted {
                        $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending
                    }
                    sectionHeader("DISCOVERED PEERS (\(peers.count))")
                    LightCard {
                        if peers.isEmpty {
                            metricRow("Peers", "No live peers discovered")
                        } else {
                            ForEach(Array(peers.enumerated()), id: \.element.uuid) { idx, peer in
                                VStack(alignment: .leading, spacing: 2) {
                                    HStack {
                                        Text(peer.name)
                                            .font(.system(size: 12, weight: .semibold))
                                            .foregroundColor(LightPalette.textPrimary)
                                        Spacer()
                                        Text("\(peer.source.rawValue.uppercased()) • \(peer.networkBadge) • v\(peer.protocolVersion)")
                                            .font(.system(size: 11, weight: .medium))
                                            .foregroundColor(LightPalette.textSecondary)
                                    }
                                    let rssiText = peer.rssiDbm.map { " • \($0) dBm" } ?? ""
                                    let barsText = linkQualityTracker.peerBars[peer.uuid].map { " • \($0) bars" } ?? ""
                                    Text("\(peer.allIps.joined(separator: ", ")):\(peer.port) • id:\(peer.uuid.prefix(8))\(barsText)\(rssiText)")
                                        .font(.system(size: 11, design: .monospaced))
                                        .foregroundColor(LightPalette.textTertiary)
                                }
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                if idx < peers.count - 1 {
                                    HairlineDivider(leadingPadding: 14)
                                }
                            }
                        }
                    }

                    if !popupLines.isEmpty {
                        sectionHeader("LOCALCALLPOPUP TRACE (\(popupLines.count) / 100)")
                        LightCard {
                            VStack(alignment: .leading, spacing: 3) {
                                ForEach(Array(popupLines.enumerated()), id: \.offset) { _, line in
                                    Text(line)
                                        .font(.system(size: 10, design: .monospaced))
                                        .foregroundColor(LightPalette.textSecondary)
                                        .textSelection(.enabled)
                                }
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(12)
                        }
                    }

                    HStack {
                        sectionHeader("RECENT LOGS")
                        Spacer()
                        Button(copiedStatus ? "Copied!" : "Copy") {
                            let dump = AppLogger.shared.recentLinesSnapshot().joined(separator: "\n")
                            NSPasteboard.general.clearContents()
                            NSPasteboard.general.setString(dump, forType: .string)
                            copiedStatus = true
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 11, weight: .medium))
                        .foregroundColor(LightPalette.textPrimary)

                        Button("Refresh") {
                            logLines = AppLogger.shared.recentLinesSnapshot().suffix(40)
                            popupLines = AppLogger.shared.popupLinesSnapshot()
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 11, weight: .medium))
                        .foregroundColor(LightPalette.textPrimary)
                        .padding(.leading, 8)
                    }

                    LightCard {
                        if logLines.isEmpty {
                            metricRow("Logs", "No entries recorded yet")
                        } else {
                            VStack(alignment: .leading, spacing: 3) {
                                ForEach(Array(logLines.enumerated()), id: \.offset) { _, line in
                                    Text(line)
                                        .font(.system(size: 10.5, design: .monospaced))
                                        .foregroundColor(LightPalette.textSecondary)
                                        .textSelection(.enabled)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                }
                            }
                            .padding(12)
                        }
                    }
                }
                .padding(16)
            }
        }
        .frame(width: 520, height: 640)
        .background(LightPalette.background)
        .preferredColorScheme(.light)
        .onAppear {
            logLines = AppLogger.shared.recentLinesSnapshot().suffix(40)
            popupLines = AppLogger.shared.popupLinesSnapshot()
        }
        .onChange(of: callManager.debugStats) { _ in
            logLines = AppLogger.shared.recentLinesSnapshot().suffix(40)
            popupLines = AppLogger.shared.popupLinesSnapshot()
        }
    }

    private func sectionHeader(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 11, weight: .semibold))
            .foregroundColor(LightPalette.textSecondary)
            .padding(.horizontal, 2)
    }

    private func metricRow(_ label: String, _ value: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Text(label)
                .font(.system(size: 12, weight: .medium))
                .foregroundColor(LightPalette.textPrimary)
            Spacer()
            Text(value)
                .font(.system(size: 12).monospacedDigit())
                .foregroundColor(LightPalette.textSecondary)
                .multilineTextAlignment(.trailing)
                .textSelection(.enabled)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 9)
    }
}

private struct ShareLogsButton: NSViewRepresentable {
    func makeNSView(context: Context) -> NSButton {
        let btn = NSButton(title: "Share Logs", target: context.coordinator, action: #selector(Coordinator.share(_:)))
        btn.bezelStyle = .rounded
        btn.controlSize = .small
        return btn
    }

    func updateNSView(_ nsView: NSButton, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator() }

    final class Coordinator: NSObject {
        @objc func share(_ sender: NSView) {
            let fileURL = AppLogger.shared.exportCombinedLogsURL()
            let picker = NSSharingServicePicker(items: [fileURL])
            picker.show(relativeTo: sender.bounds, of: sender, preferredEdge: .minY)
        }
    }
}

@MainActor
public final class DebugWindowController: NSObject, NSWindowDelegate {
    private var window: NSWindow?

    public func show(
        localUuid: String,
        callManager: CallManager,
        discoveryManager: DiscoveryManager,
        linkQualityTracker: LinkQualityTracker
    ) {
        if let existing = window {
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }

        let root = DebugDiagnosticsView(
            localUuid: localUuid,
            callManager: callManager,
            discoveryManager: discoveryManager,
            linkQualityTracker: linkQualityTracker
        )
        let hosting = NSHostingController(rootView: root)
        let win = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 520, height: 640),
            styleMask: [.titled, .closable, .miniaturizable, .resizable],
            backing: .buffered,
            defer: false
        )
        win.title = "\(AppConstants.appName) Diagnostics"
        win.center()
        win.appearance = NSAppearance(named: .aqua)
        win.isReleasedWhenClosed = false
        win.contentViewController = hosting
        win.delegate = self
        win.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        window = win
    }

    public func windowWillClose(_ notification: Notification) {
        window?.contentViewController = nil
        window = nil
    }
}
