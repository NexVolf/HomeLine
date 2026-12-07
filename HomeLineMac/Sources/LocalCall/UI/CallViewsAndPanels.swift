import AppKit
import SwiftUI

public struct IncomingCallView: View {
    public let callerName: String
    public let callerUuid: String
    public var callerAvatarColor: String? = nil
    public var signalBars: Int? = nil
    public var useSlideToAnswer: Bool = false
    public let onDecline: () -> Void
    public let onAccept: () -> Void

    @State private var pulse = false

    public var body: some View {
        VStack(spacing: 0) {
            Spacer().frame(height: 28)

            ZStack {
                Circle()
                    .stroke(LightPalette.green.opacity(0.35), lineWidth: 2)
                    .frame(width: 114, height: 114)
                    .scaleEffect(pulse ? 1.12 : 0.96)
                    .animation(.easeInOut(duration: 1.0).repeatForever(autoreverses: true), value: pulse)

                InitialsAvatar(name: callerName, seed: callerUuid, size: 90, avatarColor: callerAvatarColor)
            }
            .onAppear { pulse = true }

            Spacer().frame(height: 18)

            Text(callerName)
                .font(.system(size: 24, weight: .bold))
                .foregroundColor(LightPalette.textPrimary)
                .lineLimit(2)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 20)

            Spacer().frame(height: 6)

            HStack(spacing: 8) {
                Text("\(AppConstants.appName) Audio")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundColor(LightPalette.textSecondary)
                SignalBarsView(bars: signalBars)
            }

            Spacer()

            if useSlideToAnswer {
                VStack(spacing: 16) {
                    SlideToAnswerMac(onAnswer: onAccept)
                        .padding(.horizontal, 24)

                    RoundCallButton(
                        systemImage: "phone.down",
                        label: "Decline",
                        background: LightPalette.red,
                        foreground: .white,
                        size: 54,
                        action: onDecline
                    )
                }
                .padding(.bottom, 22)
            } else {
                HStack(spacing: 68) {
                    RoundCallButton(
                        systemImage: "phone.down",
                        label: "Decline",
                        background: LightPalette.red,
                        foreground: .white,
                        size: 62,
                        action: onDecline
                    )

                    RoundCallButton(
                        systemImage: "phone",
                        label: "Accept",
                        background: LightPalette.green,
                        foreground: .white,
                        size: 62,
                        action: onAccept
                    )
                }
                .padding(.bottom, 28)
            }
        }
        .frame(width: 360, height: 460)
        .background(LightPalette.background)
        .clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .stroke(LightPalette.hairline, lineWidth: 1)
        )
        .padding(10)
        .preferredColorScheme(.light)
        .accentColor(.primary)
    }
}

public struct SlideToAnswerMac: View {
    public let onAnswer: () -> Void

    @State private var dragX: CGFloat = 0
    @State private var triggered = false
    @State private var shimmerPhase: CGFloat = -0.3

    private let trackHeight: CGFloat = 62
    private let handleSize: CGFloat = 54
    private let paddingInset: CGFloat = 4

    public var body: some View {
        GeometryReader { geo in
            let maxDrag = max(1, geo.size.width - handleSize - paddingInset * 2)
            let progress = min(max(dragX / maxDrag, 0), 1)

            ZStack(alignment: .leading) {
                Capsule()
                    .fill(LightPalette.secondary)
                    .overlay(Capsule().stroke(LightPalette.hairline, lineWidth: 0.75))

                Text("slide to answer")
                    .font(.system(size: 16, weight: .medium))
                    .foregroundColor(LightPalette.textSecondary)
                    .opacity(Double(max(0, 1.0 - progress * 1.6)) * (0.55 + 0.45 * Double(abs(sin(shimmerPhase)))))
                    .frame(maxWidth: .infinity)
                    .padding(.leading, 34)
                    .onAppear {
                        withAnimation(.linear(duration: 1.5).repeatForever(autoreverses: false)) {
                            shimmerPhase = .pi
                        }
                    }

                Circle()
                    .fill(LightPalette.green)
                    .frame(width: handleSize, height: handleSize)
                    .overlay(
                        Image(systemName: "phone")
                            .font(.system(size: 22, weight: .semibold))
                            .foregroundColor(.white)
                    )
                    .offset(x: paddingInset + dragX)
                    .gesture(
                        DragGesture(minimumDistance: 0)
                            .onChanged { value in
                                guard !triggered else { return }
                                dragX = min(max(value.translation.width, 0), maxDrag)
                                if dragX / maxDrag >= 0.80 {
                                    triggered = true
                                    dragX = maxDrag
                                    onAnswer()
                                }
                            }
                            .onEnded { _ in
                                guard !triggered else { return }
                                withAnimation(.spring(response: 0.35, dampingFraction: 0.72)) {
                                    dragX = 0
                                }
                            }
                    )
            }
        }
        .frame(height: trackHeight)
    }
}

public struct ActiveCallView: View {
    @ObservedObject public var callManager: CallManager
    @ObservedObject public var deviceManager: CoreAudioDeviceManager
    @ObservedObject public var localStore: LocalStore
    @ObservedObject public var discoveryManager: DiscoveryManager
    @ObservedObject public var settingsStore: SettingsStore
    @ObservedObject public var linkQualityTracker: LinkQualityTracker

    @State private var showingAddCallPopover = false
    @State private var showAskRecordAlert = false
    @State private var dismissedPeerRecNoticeForCallId: String? = nil

    public var body: some View {
        let state = callManager.callState
        let stats = callManager.debugStats

        VStack(spacing: 0) {
            if let errorMsg = callManager.audioErrorMessage {
                HStack(spacing: 8) {
                    Image(systemName: "exclamationmark.triangle")
                        .foregroundColor(LightPalette.red)
                    Text(errorMsg)
                        .font(.system(size: 11, weight: .medium))
                        .foregroundColor(LightPalette.red)
                        .lineLimit(3)
                    Spacer()
                }
                .padding(10)
                .background(LightPalette.redSoft)
                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                .padding(.horizontal, 14)
                .padding(.top, 10)
            }

            if let fwHint = callManager.firewallBlockedHint {
                VStack(alignment: .leading, spacing: 6) {
                    HStack(spacing: 6) {
                        Image(systemName: "shield")
                            .foregroundColor(LightPalette.red)
                        Text(fwHint)
                            .font(.system(size: 11, weight: .medium))
                            .foregroundColor(LightPalette.textPrimary)
                    }
                    Button("Open Firewall Settings") {
                        if let url = URL(string: "x-apple.systempreferences:com.apple.Network-Settings.extension") {
                            NSWorkspace.shared.open(url)
                        } else if let fallback = URL(string: "x-apple.systempreferences:com.apple.preference.security?Firewall") {
                            NSWorkspace.shared.open(fallback)
                        }
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundColor(LightPalette.textPrimary)
                    .padding(.horizontal, 9)
                    .padding(.vertical, 4)
                    .background(Color.white)
                    .clipShape(Capsule())
                    .overlay(Capsule().stroke(LightPalette.hairline, lineWidth: 0.5))
                }
                .padding(10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(LightPalette.redSoft)
                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                .padding(.horizontal, 14)
                .padding(.top, 10)
            }

            Spacer().frame(height: 14)

            switch state {
            case let .outgoing(_, uuid, name, _, _, isRinging, isWaitingOnPeer, isRelayed, isMuted):
                InitialsAvatar(
                    name: name,
                    seed: uuid,
                    size: 84,
                    avatarColor: localStore.resolvedAvatarColor(uuid: uuid)
                )
                Spacer().frame(height: 14)
                Text(name)
                    .font(.system(size: 23, weight: .bold))
                    .foregroundColor(LightPalette.textPrimary)
                Spacer().frame(height: 6)
                HStack(spacing: 8) {
                    Text(
                        isWaitingOnPeer
                            ? "\(name) is on another call"
                            : (isRinging ? "Ringing..." : (isRelayed ? "Connecting via relay..." : "Calling..."))
                    )
                    .font(.system(size: 14, weight: .medium))
                    .foregroundColor(LightPalette.textSecondary)
                    SignalBarsView(bars: linkQualityTracker.peerBars[uuid])
                }

                if isRelayed {
                    Text("Relayed via bridge")
                        .font(.system(size: 11, weight: .medium))
                        .foregroundColor(LightPalette.textSecondary)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 3)
                        .background(LightPalette.secondary)
                        .clipShape(Capsule())
                        .padding(.top, 8)
                }

                Spacer()
                outgoingControlsRow(isMuted: isMuted)

            case let .connected(callId, uuid, name, _, _, _, elapsed, isMuted, isRemoteOnHold, isLocalOnHold, isRelayed, activeCodec, bitrateKbps, frameMs, quality, loss, jitter, waitingCall, heldCall, isRecordingLocal, recElapsed, isPeerRecording, _, confId, isConfHost, confParticipants):
                if let waitingCall {
                    callWaitingBanner(waitingCall)
                        .padding(.horizontal, 14)
                        .padding(.bottom, 8)
                }

                if let heldCall {
                    heldCallBar(heldCall, allowMerge: !isConfHost)
                        .padding(.horizontal, 14)
                        .padding(.bottom, 8)
                }

                if isPeerRecording && dismissedPeerRecNoticeForCallId != callId {
                    HStack(spacing: 8) {
                        Circle()
                            .fill(LightPalette.red)
                            .frame(width: 8, height: 8)
                        Text("This call is being recorded")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(LightPalette.textPrimary)
                        Spacer()
                        Button("OK") {
                            dismissedPeerRecNoticeForCallId = callId
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundColor(LightPalette.textSecondary)
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(LightPalette.redSoft)
                    .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                    .padding(.horizontal, 14)
                    .padding(.bottom, 8)
                }

                InitialsAvatar(
                    name: name,
                    seed: uuid,
                    size: (waitingCall != nil || heldCall != nil || !confParticipants.isEmpty) ? 60 : 76,
                    avatarColor: localStore.resolvedAvatarColor(uuid: uuid)
                )
                Spacer().frame(height: 10)
                Text(name)
                    .font(.system(size: 22, weight: .bold))
                    .foregroundColor(LightPalette.textPrimary)
                    .lineLimit(1)
                Spacer().frame(height: 4)
                HStack(spacing: 8) {
                    if isLocalOnHold || isRemoteOnHold {
                        Text(isLocalOnHold ? "On Hold" : "Placed on Hold")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundColor(LightPalette.red)
                    } else {
                        Text(formatDuration(elapsed))
                            .font(.system(size: 17, weight: .semibold).monospacedDigit())
                            .foregroundColor(LightPalette.textPrimary)
                    }
                    SignalBarsView(bars: linkQualityTracker.peerBars[uuid] ?? {
                        switch quality {
                        case .good: return 4
                        case .fair: return 2
                        case .poor: return 1
                        }
                    }())
                }

                if isRecordingLocal || isPeerRecording {
                    HStack(spacing: 5) {
                        Circle()
                            .fill(LightPalette.red)
                            .frame(width: 7, height: 7)
                        Text(isRecordingLocal ? "Recording \(formatDuration(recElapsed))" : "Recording")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(LightPalette.red)
                    }
                    .padding(.horizontal, 9)
                    .padding(.vertical, 3)
                    .background(LightPalette.redSoft)
                    .clipShape(Capsule())
                    .padding(.top, 6)
                }

                Spacer().frame(height: 8)
                HStack(spacing: 6) {
                    qualityBadge(quality: quality, loss: loss, jitter: jitter)
                    codecBadge(codec: activeCodec, bitrateKbps: bitrateKbps, frameMs: frameMs, isRelayed: isRelayed)
                }

                if !confParticipants.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            ForEach(confParticipants) { member in
                                HStack(spacing: 5) {
                                    Text(member.name)
                                        .font(.system(size: 11, weight: member.isHost ? .semibold : .regular))
                                        .foregroundColor(LightPalette.textPrimary)
                                    SignalBarsView(bars: member.signalBars)
                                    if isConfHost && !member.isHost {
                                        Button {
                                            callManager.removeConferenceParticipant(uuid: member.uuid)
                                        } label: {
                                            Image(systemName: "xmark.circle.fill")
                                                .font(.system(size: 12))
                                                .foregroundColor(LightPalette.red)
                                        }
                                        .buttonStyle(.plain)
                                        .help("Remove \(member.name)")
                                    }
                                }
                                .padding(.horizontal, 8)
                                .padding(.vertical, 4)
                                .background(LightPalette.secondary)
                                .clipShape(Capsule())
                                .overlay(Capsule().stroke(LightPalette.hairline, lineWidth: 0.5))
                            }
                        }
                        .padding(.horizontal, 14)
                    }
                    .padding(.top, 8)
                }

                HStack(spacing: 8) {
                    GeometryReader { geo in
                        ZStack(alignment: .leading) {
                            RoundedRectangle(cornerRadius: 2)
                                .fill(LightPalette.secondary)
                            RoundedRectangle(cornerRadius: 2)
                                .fill(isMuted ? LightPalette.offlineDot : LightPalette.green)
                                .frame(width: max(2, geo.size.width * CGFloat(isMuted ? 0 : min(max(stats.micLevel, 0), 1))))
                        }
                    }
                    .frame(width: 68, height: 4)

                    Text("TX \(stats.txPackets) • RX \(stats.rxPackets)")
                        .font(.system(size: 10, design: .monospaced))
                        .foregroundColor(LightPalette.textTertiary)
                }
                .padding(.top, 6)

                Spacer()

                activeCallControlsGrid(
                    callId: callId,
                    primaryUuid: uuid,
                    isMuted: isMuted,
                    isLocalOnHold: isLocalOnHold,
                    isRecordingLocal: isRecordingLocal,
                    confId: confId,
                    isConfHost: isConfHost,
                    confParticipants: confParticipants,
                    hasHeldCall: heldCall != nil
                )

            case let .ended(uuid, name, reason, _):
                InitialsAvatar(name: name, seed: uuid, size: 88)
                Spacer().frame(height: 16)
                Text(name)
                    .font(.system(size: 24, weight: .bold))
                    .foregroundColor(LightPalette.textPrimary)
                Spacer().frame(height: 6)
                Text(reason.label)
                    .font(.system(size: 15, weight: .medium))
                    .foregroundColor(LightPalette.red)
                Spacer()

            case .idle, .incoming:
                Spacer()
                Text("No active call")
                    .foregroundColor(LightPalette.textSecondary)
                Spacer()
            }
        }
        .frame(width: 380, height: 540)
        .background(LightPalette.background)
        .preferredColorScheme(.light)
        .accentColor(.primary)
        .onAppear { deviceManager.refreshDevices() }
        .alert("Start Recording?", isPresented: $showAskRecordAlert) {
            Button("Cancel", role: .cancel) {}
            Button("Record", role: .destructive) {
                callManager.toggleRecording(confirmed: true)
            }
        } message: {
            Text("The other person will see a Recording indicator.")
        }
    }

    private func outgoingControlsRow(isMuted: Bool) -> some View {
        HStack(spacing: 28) {
            RoundCallButton(
                systemImage: isMuted ? "mic.slash" : "mic",
                label: isMuted ? "Muted" : "Mute",
                background: isMuted ? LightPalette.textPrimary : LightPalette.secondary,
                foreground: isMuted ? .white : LightPalette.textPrimary,
                size: 54,
                borderColor: isMuted ? nil : LightPalette.hairline,
                action: { callManager.toggleMute() }
            )

            outputMenuButton

            RoundCallButton(
                systemImage: "phone.down",
                label: "End",
                background: LightPalette.red,
                foreground: .white,
                size: 54,
                action: { callManager.endCall() }
            )
        }
        .padding(.bottom, 22)
    }

    private func activeCallControlsGrid(
        callId: String,
        primaryUuid: String,
        isMuted: Bool,
        isLocalOnHold: Bool,
        isRecordingLocal: Bool,
        confId: String?,
        isConfHost: Bool,
        confParticipants: [ConfParticipantUi],
        hasHeldCall: Bool
    ) -> some View {
        VStack(spacing: 16) {
            HStack(spacing: 28) {
                RoundCallButton(
                    systemImage: isMuted ? "mic.slash" : "mic",
                    label: isMuted ? "Muted" : "Mute",
                    background: isMuted ? LightPalette.textPrimary : LightPalette.secondary,
                    foreground: isMuted ? .white : LightPalette.textPrimary,
                    size: 50,
                    borderColor: isMuted ? nil : LightPalette.hairline,
                    action: { callManager.toggleMute() }
                )

                outputMenuButton

                RoundCallButton(
                    systemImage: "record.circle",
                    label: isRecordingLocal ? "Stop Rec" : "Record",
                    background: isRecordingLocal ? LightPalette.red : LightPalette.secondary,
                    foreground: isRecordingLocal ? .white : LightPalette.red,
                    size: 50,
                    borderColor: isRecordingLocal ? nil : LightPalette.hairline,
                    action: {
                        if !isRecordingLocal && settingsStore.askBeforeRecording {
                            showAskRecordAlert = true
                        } else {
                            callManager.toggleRecording(confirmed: true)
                        }
                    }
                )
            }

            HStack(spacing: 28) {
                let canAdd = confParticipants.count < 4
                VStack(spacing: 6) {
                    Button {
                        if canAdd { showingAddCallPopover.toggle() }
                    } label: {
                        Circle()
                            .fill(LightPalette.secondary)
                            .frame(width: 50, height: 50)
                            .overlay(Circle().stroke(LightPalette.hairline, lineWidth: 0.75))
                            .overlay(
                                Image(systemName: "person.badge.plus")
                                    .font(.system(size: 18, weight: .medium))
                                    .foregroundColor(canAdd ? LightPalette.textPrimary : LightPalette.textTertiary)
                            )
                    }
                    .buttonStyle(.plain)
                    .popover(isPresented: $showingAddCallPopover) {
                        addParticipantPopover(
                            primaryUuid: primaryUuid,
                            existingParticipants: confParticipants,
                            canHoldAndCall: !isConfHost && !hasHeldCall
                        )
                    }

                    Text("Add Call")
                        .font(.system(size: 11, weight: .medium))
                        .foregroundColor(LightPalette.textPrimary)
                }

                RoundCallButton(
                    systemImage: isLocalOnHold ? "play.circle" : "pause.circle",
                    label: isLocalOnHold ? "Resume" : "Hold",
                    background: isLocalOnHold ? LightPalette.textPrimary : LightPalette.secondary,
                    foreground: isLocalOnHold ? .white : LightPalette.textPrimary,
                    size: 50,
                    borderColor: isLocalOnHold ? nil : LightPalette.hairline,
                    action: { callManager.toggleLocalHold() }
                )

                RoundCallButton(
                    systemImage: "phone.down",
                    label: "End",
                    background: LightPalette.red,
                    foreground: .white,
                    size: 50,
                    action: { callManager.endCall() }
                )
            }
        }
        .padding(.bottom, 18)
    }

    private func addParticipantPopover(
        primaryUuid: String,
        existingParticipants: [ConfParticipantUi],
        canHoldAndCall: Bool
    ) -> some View {
        let excluded = Set([primaryUuid] + existingParticipants.map(\.uuid))
        let candidates = discoveryManager.onlinePeers.values
            .filter { !excluded.contains($0.uuid) }
            .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }

        return VStack(alignment: .leading, spacing: 8) {
            Text("Add to Call")
                .font(.system(size: 14, weight: .bold))
                .foregroundColor(LightPalette.textPrimary)

            if candidates.isEmpty {
                Text("No other online contacts.")
                    .font(.system(size: 12))
                    .foregroundColor(LightPalette.textSecondary)
                    .padding(.vertical, 12)
            } else {
                ForEach(candidates, id: \.uuid) { peer in
                    HStack(spacing: 8) {
                        InitialsAvatar(name: peer.name, seed: peer.uuid, size: 28, isOnline: true, avatarColor: peer.avatarColor)
                        Text(peer.name)
                            .font(.system(size: 12, weight: .medium))
                            .foregroundColor(LightPalette.textPrimary)
                            .lineLimit(1)
                        Spacer()
                        if canHoldAndCall {
                            Button("Hold & Call") {
                                showingAddCallPopover = false
                                callManager.holdAndStartSecondCall(uuid: peer.uuid, name: peer.name, ip: peer.ip, port: peer.port)
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.small)
                        }
                        Button("Add") {
                            showingAddCallPopover = false
                            callManager.addParticipantToConference(uuid: peer.uuid, name: peer.name, ip: peer.ip, port: peer.port)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(LightPalette.green)
                        .controlSize(.small)
                    }
                }
            }
        }
        .padding(14)
        .frame(width: 280)
        .background(LightPalette.background)
        .preferredColorScheme(.light)
    }

    private var outputMenuButton: some View {
        VStack(spacing: 6) {
            Menu {
                ForEach(deviceManager.outputDevices) { dev in
                    Button {
                        deviceManager.setDefaultOutputDevice(uid: dev.uid)
                    } label: {
                        HStack {
                            Text(dev.isBluetooth ? "\(dev.name) (Bluetooth)" : dev.name)
                            if dev.uid == deviceManager.defaultOutputDeviceUID {
                                Image(systemName: "checkmark")
                            }
                        }
                    }
                }
            } label: {
                Circle()
                    .fill(LightPalette.secondary)
                    .frame(width: 50, height: 50)
                    .overlay(Circle().stroke(LightPalette.hairline, lineWidth: 0.75))
                    .overlay(
                        Image(systemName: currentOutputIcon())
                            .font(.system(size: 18, weight: .medium))
                            .foregroundColor(LightPalette.textPrimary)
                    )
            }
            .menuStyle(.borderlessButton)
            .frame(width: 50, height: 50)

            Text("Output")
                .font(.system(size: 11, weight: .medium))
                .foregroundColor(LightPalette.textPrimary)
        }
    }

    private func currentOutputIcon() -> String {
        if let active = deviceManager.outputDevices.first(where: { $0.uid == deviceManager.defaultOutputDeviceUID }),
           active.isBluetooth {
            return "airpodspro"
        }
        return "speaker.wave.2"
    }

    private func qualityBadge(quality: CallQuality, loss: Float, jitter: Float) -> some View {
        let dotColor: Color
        let bg: Color
        switch quality {
        case .good:
            dotColor = LightPalette.green
            bg = LightPalette.greenSoft
        case .fair:
            dotColor = LightPalette.textSecondary
            bg = LightPalette.secondary
        case .poor:
            dotColor = LightPalette.red
            bg = LightPalette.redSoft
        }
        let text = String(format: "%@ • %.0f ms • %.1f%%", quality.rawValue, jitter, loss)
        return HStack(spacing: 5) {
            Circle()
                .fill(dotColor)
                .frame(width: 7, height: 7)
            Text(text)
                .font(.system(size: 11, weight: .semibold))
                .foregroundColor(quality == .poor ? LightPalette.red : LightPalette.textPrimary)
        }
        .padding(.horizontal, 9)
        .padding(.vertical, 4)
        .background(bg)
        .clipShape(Capsule())
    }

    private func codecBadge(codec: String, bitrateKbps: Int, frameMs: Int, isRelayed: Bool) -> some View {
        let label = isRelayed
            ? "\(codec.uppercased()) \(bitrateKbps)k \(frameMs)ms • RELAY"
            : "\(codec.uppercased()) \(bitrateKbps)k \(frameMs)ms"
        return Text(label)
            .font(.system(size: 10, weight: .semibold))
            .foregroundColor(LightPalette.textSecondary)
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(LightPalette.secondary)
            .clipShape(Capsule())
    }

    private func callWaitingBanner(_ notice: WaitingCallNotice) -> some View {
        VStack(spacing: 8) {
            HStack(spacing: 10) {
                InitialsAvatar(name: notice.peerName, seed: notice.peerUuid, size: 32)
                VStack(alignment: .leading, spacing: 2) {
                    Text("Call Waiting")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundColor(LightPalette.green)
                    Text(notice.peerName)
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(LightPalette.textPrimary)
                        .lineLimit(1)
                }
                Spacer()
            }

            HStack(spacing: 8) {
                Button("Decline") {
                    callManager.declineWaitingCall()
                }
                .buttonStyle(.plain)
                .font(.system(size: 11, weight: .semibold))
                .foregroundColor(.white)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 6)
                .background(LightPalette.red)
                .clipShape(Capsule())

                Button("Hold & Accept") {
                    callManager.holdAndAcceptWaitingCall()
                }
                .buttonStyle(.plain)
                .font(.system(size: 11, weight: .semibold))
                .foregroundColor(LightPalette.textPrimary)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 6)
                .background(Color.white)
                .clipShape(Capsule())
                .overlay(Capsule().stroke(LightPalette.hairline, lineWidth: 0.75))

                Button("End & Accept") {
                    callManager.endCurrentAndAcceptWaitingCall()
                }
                .buttonStyle(.plain)
                .font(.system(size: 11, weight: .semibold))
                .foregroundColor(.white)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 6)
                .background(LightPalette.green)
                .clipShape(Capsule())
            }
        }
        .padding(10)
        .background(LightPalette.secondary)
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(LightPalette.hairline, lineWidth: 0.75)
        )
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    private func heldCallBar(_ held: HeldCallNotice, allowMerge: Bool) -> some View {
        HStack(spacing: 6) {
            Circle()
                .fill(LightPalette.textSecondary)
                .frame(width: 7, height: 7)
            Text("Hold: \(held.peerName)")
                .font(.system(size: 12, weight: .semibold))
                .foregroundColor(LightPalette.textPrimary)
                .lineLimit(1)
            Spacer()
            Button("Swap") {
                callManager.swapHeldAndActiveCall()
            }
            .buttonStyle(.plain)
            .font(.system(size: 11, weight: .semibold))
            .foregroundColor(LightPalette.textPrimary)
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(Color.white)
            .clipShape(Capsule())
            .overlay(Capsule().stroke(LightPalette.hairline, lineWidth: 0.5))

            if allowMerge {
                Button("Merge") {
                    callManager.mergeHeldIntoConference()
                }
                .buttonStyle(.plain)
                .font(.system(size: 11, weight: .semibold))
                .foregroundColor(.white)
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(LightPalette.green)
                .clipShape(Capsule())
            }

            Button("End") {
                callManager.endHeldCall()
            }
            .buttonStyle(.plain)
            .font(.system(size: 11, weight: .semibold))
            .foregroundColor(LightPalette.red)
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(LightPalette.redSoft)
            .clipShape(Capsule())
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 7)
        .background(LightPalette.secondary)
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .stroke(LightPalette.hairline, lineWidth: 0.5)
        )
    }
}

private final class NonActivatingCallPanel: NSPanel {
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { false }
}

@MainActor
public final class IncomingCallPanelController {
    private var panel: NSPanel?

    public func show(
        callerName: String,
        callerUuid: String,
        callerAvatarColor: String? = nil,
        signalBars: Int? = nil,
        useSlideToAnswer: Bool = false,
        onDecline: @escaping () -> Void,
        onAccept: @escaping () -> Void
    ) {
        let startNs = DispatchTime.now().uptimeNanoseconds
        dismiss()

        let view = IncomingCallView(
            callerName: callerName,
            callerUuid: callerUuid,
            callerAvatarColor: callerAvatarColor,
            signalBars: signalBars,
            useSlideToAnswer: useSlideToAnswer,
            onDecline: onDecline,
            onAccept: onAccept
        )
        let hosting = NSHostingController(rootView: view)
        let size = NSSize(width: 380, height: 480)

        let targetScreen = NSScreen.screens.first {
            NSMouseInRect(NSEvent.mouseLocation, $0.frame, false)
        } ?? NSScreen.main ?? NSScreen.screens.first

        let origin: NSPoint
        if let screen = targetScreen {
            let vf = screen.visibleFrame
            origin = NSPoint(
                x: vf.midX - size.width / 2.0,
                y: vf.midY - size.height / 2.0
            )
        } else {
            origin = NSPoint(x: 400, y: 400)
        }

        let newPanel = NonActivatingCallPanel(
            contentRect: NSRect(origin: origin, size: size),
            styleMask: [.borderless, .nonactivatingPanel],
            backing: .buffered,
            defer: false
        )
        newPanel.isFloatingPanel = true
        newPanel.hidesOnDeactivate = false
        newPanel.becomesKeyOnlyIfNeeded = true
        newPanel.worksWhenModal = true
        newPanel.level = .screenSaver
        newPanel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .ignoresCycle]
        newPanel.isOpaque = false
        newPanel.backgroundColor = .clear
        newPanel.hasShadow = false
        newPanel.isMovableByWindowBackground = true
        newPanel.appearance = NSAppearance(named: .aqua)
        newPanel.contentViewController = hosting
        newPanel.orderFrontRegardless()

        let showMs = (DispatchTime.now().uptimeNanoseconds &- startNs) / 1_000_000
        AppLogger.shared.popup(
            "Floating NSPanel presented for \(callerName) screen=\(targetScreen?.localizedName ?? "fallback") " +
                "level=\(newPanel.level.rawValue) visible=\(newPanel.isVisible) slide=\(useSlideToAnswer) latency=\(showMs)ms"
        )
        panel = newPanel
    }

    public func dismiss() {
        panel?.contentViewController = nil
        panel?.orderOut(nil)
        panel = nil
    }
}

@MainActor
public final class CallWindowController: NSObject, NSWindowDelegate {
    private var window: NSWindow?

    public func show(
        callManager: CallManager,
        deviceManager: CoreAudioDeviceManager,
        localStore: LocalStore,
        discoveryManager: DiscoveryManager,
        settingsStore: SettingsStore,
        linkQualityTracker: LinkQualityTracker
    ) {
        if let existing = window {
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }

        let root = ActiveCallView(
            callManager: callManager,
            deviceManager: deviceManager,
            localStore: localStore,
            discoveryManager: discoveryManager,
            settingsStore: settingsStore,
            linkQualityTracker: linkQualityTracker
        )
        let hosting = NSHostingController(rootView: root)
        let win = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 380, height: 540),
            styleMask: [.titled, .closable, .miniaturizable],
            backing: .buffered,
            defer: false
        )
        win.title = AppConstants.appName
        win.center()
        win.isReleasedWhenClosed = false
        win.appearance = NSAppearance(named: .aqua)
        win.contentViewController = hosting
        win.delegate = self
        win.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        window = win
    }

    public func dismiss() {
        window?.contentViewController = nil
        window?.orderOut(nil)
        window = nil
    }

    public func windowWillClose(_ notification: Notification) {
        window?.contentViewController = nil
        window = nil
    }
}
