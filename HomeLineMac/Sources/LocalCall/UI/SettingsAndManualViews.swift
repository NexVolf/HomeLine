import AppKit
import SwiftUI
import UniformTypeIdentifiers

public struct SettingsView: View {
    @ObservedObject public var settingsStore: SettingsStore
    @ObservedObject public var discoveryManager: DiscoveryManager
    @ObservedObject public var deviceManager: CoreAudioDeviceManager
    @ObservedObject public var callManager: CallManager
    public let audioEngine: AudioEngineController
    public let ringtonePlayer: RingtonePlayer
    public let powerManager: PowerManager

    public let onOpenAddManual: () -> Void
    public let onOpenDiagnostics: () -> Void
    public let onRequestMicAlert: () -> Void
    public var onOpenRecordings: () -> Void = {}
    public var availableUpdate: AppUpdateInfo? = nil
    public var isCheckingUpdates: Bool = false
    public var updateStatusMessage: String? = nil
    public var onCheckForUpdates: () -> Void = {}
    public var onOpenUpdateUrl: (AppUpdateInfo) -> Void = { _ in }

    @State private var nameDraft: String = ""
    @State private var loginStatusError: String?
    @State private var showQrPopover: Bool = false
    @State private var copiedQrPayload: Bool = false
    @State private var availableRingtones: [RingtoneOption] = []
    @State private var isTestingRingtone: Bool = false
    @State private var isTestingAudio: Bool = false

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text("Settings")
                    .font(.system(size: 28, weight: .bold))
                    .foregroundColor(LightPalette.textPrimary)

                sectionTitle("MY DEVICE")
                LightCard {
                    VStack(spacing: 10) {
                        HStack(spacing: 10) {
                            InitialsAvatar(
                                name: settingsStore.displayName,
                                seed: settingsStore.deviceUUID,
                                size: 44,
                                isOnline: discoveryManager.isLocalNetworkReady,
                                avatarColor: settingsStore.avatarColor
                            )
                            VStack(alignment: .leading, spacing: 4) {
                                TextField("Display Name", text: $nameDraft)
                                    .textFieldStyle(.plain)
                                    .font(.system(size: 13, weight: .medium))
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 5)
                                    .background(Color.white)
                                    .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                                    .overlay(RoundedRectangle(cornerRadius: 7).stroke(LightPalette.hairline, lineWidth: 0.5))
                                    .onSubmit { saveDisplayName() }

                                Text(
                                    discoveryManager.isLocalNetworkReady
                                        ? "Connected on WiFi"
                                        : "No WiFi/Ethernet"
                                )
                                .font(.system(size: 11))
                                .foregroundColor(LightPalette.textSecondary)
                            }

                            Button("Save") { saveDisplayName() }
                                .buttonStyle(.plain)
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundColor(.white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(LightPalette.textPrimary)
                                .clipShape(Capsule())
                        }

                        HStack(spacing: 8) {
                            Text("Avatar Color")
                                .font(.system(size: 11))
                                .foregroundColor(LightPalette.textSecondary)
                            Spacer()
                            ForEach(["#1C1C1E", "#3A3A3C", "#636366", "#34C759", "#48484A", "#F2F2F7"], id: \.self) { hex in
                                let selected = settingsStore.avatarColor.caseInsensitiveCompare(hex) == .orderedSame
                                Button {
                                    settingsStore.avatarColor = hex
                                } label: {
                                    Circle()
                                        .fill(hexColor(hex) ?? LightPalette.secondary)
                                        .frame(width: 18, height: 18)
                                        .overlay(
                                            Circle().stroke(
                                                selected ? LightPalette.green : LightPalette.hairline,
                                                lineWidth: selected ? 2 : 0.6
                                            )
                                        )
                                }
                                .buttonStyle(.plain)
                            }
                        }

                        HairlineDivider()

                        HStack {
                            Button {
                                showQrPopover.toggle()
                            } label: {
                                Label(showQrPopover ? "Hide My QR Code" : "Show My QR Code", systemImage: "qrcode")
                                    .font(.system(size: 12, weight: .medium))
                                    .foregroundColor(LightPalette.textPrimary)
                            }
                            .buttonStyle(.plain)

                            Spacer()

                            Button(action: onOpenAddManual) {
                                Label("Add Manually", systemImage: "person.badge.plus")
                                    .font(.system(size: 12, weight: .medium))
                                    .foregroundColor(LightPalette.textPrimary)
                            }
                            .buttonStyle(.plain)
                        }

                        if showQrPopover {
                            let ip = discoveryManager.localIpAddress ?? "0.0.0.0"
                            let payload = PeerQrCodec.encodeQrPayload(
                                uuid: settingsStore.deviceUUID,
                                name: settingsStore.displayName,
                                ip: ip
                            )
                            VStack(spacing: 8) {
                                CoreImageQRView(payload: payload, size: 150)
                                Button(copiedQrPayload ? "Copied Payload!" : "Copy QR Payload") {
                                    NSPasteboard.general.clearContents()
                                    NSPasteboard.general.setString(payload, forType: .string)
                                    copiedQrPayload = true
                                }
                                .buttonStyle(.plain)
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundColor(LightPalette.textPrimary)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .background(Color.white)
                                .clipShape(Capsule())
                                .overlay(Capsule().stroke(LightPalette.hairline, lineWidth: 0.5))
                            }
                            .padding(.top, 4)
                        }
                    }
                    .padding(12)
                }

                sectionTitle("AUDIO TEST")
                LightCard {
                    VStack(alignment: .leading, spacing: 10) {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("Mic & Speaker Check")
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundColor(LightPalette.textPrimary)
                                Text(isTestingAudio ? "Speak to check mic meter • playing chime chime..." : "Verify microphone capture and speaker output before calling.")
                                    .font(.system(size: 11))
                                    .foregroundColor(LightPalette.textSecondary)
                            }
                            Spacer()
                            Button(isTestingAudio ? "Stop Test" : "Test Audio") {
                                toggleAudioTest()
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(isTestingAudio ? LightPalette.red : LightPalette.green)
                            .clipShape(Capsule())
                        }

                        if isTestingAudio {
                            let level = callManager.debugStats.micLevel
                            VStack(alignment: .leading, spacing: 4) {
                                HStack {
                                    Text("Mic Input Level")
                                        .font(.system(size: 11))
                                        .foregroundColor(LightPalette.textSecondary)
                                    Spacer()
                                    Text("\(Int(level * 100))%")
                                        .font(.system(size: 11).monospacedDigit())
                                        .foregroundColor(LightPalette.textSecondary)
                                }
                                GeometryReader { geo in
                                    ZStack(alignment: .leading) {
                                        RoundedRectangle(cornerRadius: 4)
                                            .fill(Color.white)
                                            .overlay(RoundedRectangle(cornerRadius: 4).stroke(LightPalette.hairline, lineWidth: 0.5))
                                        RoundedRectangle(cornerRadius: 4)
                                            .fill(level > 0.02 ? LightPalette.green : LightPalette.offlineDot)
                                            .frame(width: max(4, geo.size.width * CGFloat(min(max(level, 0), 1))))
                                    }
                                }
                                .frame(height: 8)
                            }
                        }

                        if let err = callManager.audioErrorMessage {
                            Text(err)
                                .font(.system(size: 11))
                                .foregroundColor(LightPalette.red)
                        }
                    }
                    .padding(12)
                }

                sectionTitle("RINGTONE & ALERTS")
                LightCard {
                    VStack(spacing: 0) {
                        MinimalToggleRow("Ringtone", isOn: $settingsStore.ringtoneEnabled)

                        HairlineDivider(leadingPadding: 14)

                        HStack(spacing: 8) {
                            Text("Sound")
                                .font(.system(size: 13))
                                .foregroundColor(LightPalette.textPrimary)
                            Spacer()
                            Menu {
                                ForEach(availableRingtones) { option in
                                    Button {
                                        settingsStore.selectedRingtonePath = option.path
                                        settingsStore.selectedRingtoneTitle = option.title
                                    } label: {
                                        HStack {
                                            Text(option.title)
                                            if option.path == settingsStore.selectedRingtonePath {
                                                Image(systemName: "checkmark")
                                            }
                                        }
                                    }
                                }
                                Divider()
                                Button("Choose File...") {
                                    pickCustomRingtoneFile()
                                }
                            } label: {
                                HStack(spacing: 4) {
                                    Text(settingsStore.selectedRingtoneTitle)
                                        .font(.system(size: 12, weight: .medium))
                                        .foregroundColor(LightPalette.textPrimary)
                                        .lineLimit(1)
                                    Image(systemName: "chevron.up.chevron.down")
                                        .font(.system(size: 10))
                                        .foregroundColor(LightPalette.textSecondary)
                                }
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .background(Color.white)
                                .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 7).stroke(LightPalette.hairline, lineWidth: 0.5))
                            }
                            .menuStyle(.borderlessButton)

                            Button("Choose...") {
                                pickCustomRingtoneFile()
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 11, weight: .medium))
                            .foregroundColor(LightPalette.textPrimary)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 5)
                            .background(Color.white)
                            .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                            .overlay(RoundedRectangle(cornerRadius: 7).stroke(LightPalette.hairline, lineWidth: 0.5))
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)

                        HairlineDivider(leadingPadding: 14)

                        HStack(spacing: 10) {
                            Image(systemName: "speaker.wave.2")
                                .font(.system(size: 12))
                                .foregroundColor(LightPalette.textSecondary)
                            Slider(value: $settingsStore.ringtoneVolume, in: 0.05...1.0)
                                .tint(LightPalette.textPrimary)
                            Button(isTestingRingtone ? "Stop" : "Test") {
                                if isTestingRingtone {
                                    ringtonePlayer.stop()
                                    isTestingRingtone = false
                                } else {
                                    isTestingRingtone = true
                                    ringtonePlayer.playTestRingtone(
                                        ringtonePath: settingsStore.selectedRingtonePath,
                                        volume: settingsStore.ringtoneVolume
                                    )
                                }
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(isTestingRingtone ? LightPalette.red : LightPalette.textPrimary)
                            .padding(.horizontal, 9)
                            .padding(.vertical, 4)
                            .background(Color.white)
                            .clipShape(Capsule())
                            .overlay(Capsule().stroke(LightPalette.hairline, lineWidth: 0.5))
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)

                        HairlineDivider(leadingPadding: 14)

                        MinimalToggleRow("Do Not Disturb", subtitle: "Silently decline incoming calls", isOn: $settingsStore.dndEnabled)

                        HairlineDivider(leadingPadding: 14)

                        MinimalToggleRow("Slide to Answer Popup", subtitle: "Use slide gesture on incoming call panel", isOn: $settingsStore.slideToAnswerPopup)

                        HairlineDivider(leadingPadding: 14)

                        MinimalToggleRow("Ask Before Recording", subtitle: "Confirm before starting call recording", isOn: $settingsStore.askBeforeRecording)

                        HairlineDivider(leadingPadding: 14)

                        Button {
                            onOpenRecordings()
                        } label: {
                            HStack {
                                Text("Call Recordings")
                                    .font(.system(size: 13))
                                    .foregroundColor(LightPalette.textPrimary)
                                Spacer()
                                Image(systemName: "chevron.right")
                                    .font(.system(size: 11))
                                    .foregroundColor(LightPalette.textTertiary)
                            }
                            .padding(.horizontal, 14)
                            .padding(.vertical, 10)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)

                        HairlineDivider(leadingPadding: 14)

                        MinimalToggleRow(
                            "Start at Login",
                            isOn: Binding(
                                get: { settingsStore.startAtLoginEnabled },
                                set: { next in
                                    loginStatusError = settingsStore.setStartAtLogin(next)
                                }
                            )
                        )

                        HairlineDivider(leadingPadding: 14)

                        MinimalToggleRow(
                            "Prevent sleep while plugged in",
                            isOn: Binding(
                                get: { settingsStore.preventSleepWhilePluggedIn },
                                set: { newValue in
                                    settingsStore.preventSleepWhilePluggedIn = newValue
                                    powerManager.updatePreventSleepWhilePluggedIn(newValue)
                                }
                            )
                        )

                        if let loginStatusError {
                            Text(loginStatusError)
                                .font(.system(size: 11))
                                .foregroundColor(LightPalette.red)
                                .padding(.horizontal, 14)
                                .padding(.bottom, 10)
                        }
                    }
                }

                sectionTitle("DISCOVERY BATTERY MODE")
                LightCard {
                    VStack(alignment: .leading, spacing: 8) {
                        MinimalSegmentedPicker(
                            options: BatteryMode.allCases.map { ($0.title, $0) },
                            selection: $settingsStore.batteryMode
                        )
                        .onChange(of: settingsStore.batteryMode) { _ in
                            discoveryManager.onIdentityOrSettingsChanged()
                        }

                        Text(settingsStore.batteryMode.subtitle)
                            .font(.system(size: 11))
                            .foregroundColor(LightPalette.textSecondary)
                    }
                    .padding(12)
                }

                sectionTitle("AUDIO DEVICES")
                LightCard {
                    VStack(spacing: 10) {
                        HStack {
                            Text("Microphone")
                                .font(.system(size: 12, weight: .medium))
                                .foregroundColor(LightPalette.textPrimary)
                            Spacer()
                            Menu {
                                ForEach(deviceManager.inputDevices) { dev in
                                    Button {
                                        settingsStore.preferredInputDeviceUID = dev.uid
                                        deviceManager.setDefaultInputDevice(uid: dev.uid)
                                    } label: {
                                        HStack {
                                            Text(dev.name)
                                            if dev.uid == deviceManager.defaultInputDeviceUID {
                                                Image(systemName: "checkmark")
                                            }
                                        }
                                    }
                                }
                            } label: {
                                devicePickerLabel(currentInputName())
                            }
                            .menuStyle(.borderlessButton)
                        }

                        HairlineDivider()

                        HStack {
                            Text("Speaker / Output")
                                .font(.system(size: 12, weight: .medium))
                                .foregroundColor(LightPalette.textPrimary)
                            Spacer()
                            Menu {
                                ForEach(deviceManager.outputDevices) { dev in
                                    Button {
                                        settingsStore.preferredOutputDeviceUID = dev.uid
                                        deviceManager.setDefaultOutputDevice(uid: dev.uid)
                                    } label: {
                                        HStack {
                                            Text(dev.isBluetooth ? "\(dev.name) (BT)" : dev.name)
                                            if dev.uid == deviceManager.defaultOutputDeviceUID {
                                                Image(systemName: "checkmark")
                                            }
                                        }
                                    }
                                }
                            } label: {
                                devicePickerLabel(currentOutputName())
                            }
                            .menuStyle(.borderlessButton)
                        }
                    }
                    .padding(12)
                }

                sectionTitle("DIAGNOSTICS & LOGS")
                LightCard {
                    HStack(spacing: 10) {
                        Button("Diagnostics Window (⌥Click)") {
                            onOpenDiagnostics()
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 12, weight: .medium))
                        .foregroundColor(LightPalette.textPrimary)

                        Spacer()

                        Button("Reveal Logs in Finder") {
                            AppLogger.shared.revealLogsInFinder()
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 12, weight: .medium))
                        .foregroundColor(LightPalette.textSecondary)
                    }
                    .padding(12)
                }

                sectionTitle("UPDATES")
                LightCard {
                    HStack(spacing: 10) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Version \(UpdateChecker.currentAppVersion())")
                                .font(.system(size: 13, weight: .medium))
                                .foregroundColor(LightPalette.textPrimary)
                            let statusLabel: String = {
                                if isCheckingUpdates { return "Checking GitHub Releases..." }
                                if let availableUpdate { return "Version \(availableUpdate.version) available" }
                                if let updateStatusMessage, !updateStatusMessage.isEmpty { return updateStatusMessage }
                                return "Checks GitHub Releases (no personal data sent)"
                            }()
                            Text(statusLabel)
                                .font(.system(size: 11))
                                .foregroundColor(availableUpdate != nil ? LightPalette.green : LightPalette.textSecondary)
                        }

                        Spacer()

                        if let availableUpdate, !isCheckingUpdates {
                            Button("Update") {
                                onOpenUpdateUrl(availableUpdate)
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundColor(LightPalette.green)
                        } else {
                            Button(isCheckingUpdates ? "Checking..." : "Check for Updates") {
                                onCheckForUpdates()
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 12, weight: .medium))
                            .foregroundColor(LightPalette.textPrimary)
                            .disabled(isCheckingUpdates)
                        }
                    }
                    .padding(12)
                }

                HStack(alignment: .top, spacing: 8) {
                    Image(systemName: "info.circle")
                        .foregroundColor(LightPalette.textSecondary)
                        .font(.system(size: 13))
                    Text("Turn OFF AP/client isolation in the router if devices don't appear.")
                        .font(.system(size: 11))
                        .foregroundColor(LightPalette.textSecondary)
                }
                .padding(12)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(LightPalette.secondary)
                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                .overlay(RoundedRectangle(cornerRadius: 10).stroke(LightPalette.hairline, lineWidth: 0.5))
            }
            .padding(16)
        }
        .background(LightPalette.background)
        .onAppear {
            nameDraft = settingsStore.displayName
            deviceManager.refreshDevices()
            settingsStore.refreshLoginItemStatus()
            reloadRingtoneOptions()
            ringtonePlayer.onTestRingtoneFinished = {
                isTestingRingtone = false
            }
        }
        .onDisappear {
            if isTestingRingtone {
                ringtonePlayer.stop()
                isTestingRingtone = false
            }
            if isTestingAudio {
                audioEngine.stopAudioTest()
                isTestingAudio = false
            }
        }
    }

    private func sectionTitle(_ title: String) -> some View {
        Text(title)
            .font(.system(size: 11, weight: .semibold))
            .foregroundColor(LightPalette.textSecondary)
            .padding(.horizontal, 2)
    }

    private func devicePickerLabel(_ title: String) -> some View {
        HStack(spacing: 4) {
            Text(title)
                .font(.system(size: 12))
                .foregroundColor(LightPalette.textPrimary)
                .lineLimit(1)
                .frame(maxWidth: 165, alignment: .trailing)
            Image(systemName: "chevron.up.chevron.down")
                .font(.system(size: 10))
                .foregroundColor(LightPalette.textSecondary)
        }
        .padding(.horizontal, 9)
        .padding(.vertical, 5)
        .background(Color.white)
        .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 7).stroke(LightPalette.hairline, lineWidth: 0.5))
    }

    private func currentInputName() -> String {
        deviceManager.inputDevices.first(where: { $0.uid == deviceManager.defaultInputDeviceUID })?.name ?? "Default"
    }

    private func currentOutputName() -> String {
        if let dev = deviceManager.outputDevices.first(where: { $0.uid == deviceManager.defaultOutputDeviceUID }) {
            return dev.isBluetooth ? "\(dev.name) (BT)" : dev.name
        }
        return "Default"
    }

    private func reloadRingtoneOptions() {
        availableRingtones = RingtonePlayer.availableSystemRingtones() + settingsStore.savedCustomRingtones()
    }

    private func pickCustomRingtoneFile() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        panel.allowedContentTypes = [.audio]
        panel.prompt = "Choose Ringtone"
        NSApp.activate(ignoringOtherApps: true)
        if panel.runModal() == .OK, let url = panel.url {
            if settingsStore.importCustomRingtoneFile(from: url) != nil {
                reloadRingtoneOptions()
            }
        }
    }

    private func toggleAudioTest() {
        if isTestingAudio {
            audioEngine.stopAudioTest()
            isTestingAudio = false
            return
        }
        let status = AudioEngineController.microphoneAuthorizationStatus()
        if status == .denied || status == .restricted {
            onRequestMicAlert()
            return
        }
        AudioEngineController.requestMicrophonePermission { granted in
            guard granted else {
                onRequestMicAlert()
                return
            }
            callManager.clearAudioError()
            isTestingAudio = true
            settingsStore.audioTestCompleted = true
            audioEngine.startAudioTest()
        }
    }

    private func saveDisplayName() {
        let trimmed = nameDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        settingsStore.displayName = trimmed
        discoveryManager.onIdentityOrSettingsChanged()
    }
}

public struct AddManualView: View {
    public let onProbePeer: (String, UInt16, @escaping (ManualPeerPayload?) -> Void) -> Void
    public let onSaveContact: (String, String, String, UInt16) -> Void
    public let onSaveAndCall: (String, String, String, UInt16) -> Void
    public let onClose: () -> Void

    @State private var ipText: String = ""
    @State private var portText: String = String(AppConstants.tcpSignalingPort)
    @State private var nameText: String = ""
    @State private var uuidText: String = ""
    @State private var pasteText: String = ""
    @State private var statusMessage: String?
    @State private var isProbing: Bool = false

    private var resolvedPort: UInt16 {
        let val = Int(portText.trimmingCharacters(in: .whitespacesAndNewlines)) ?? Int(AppConstants.tcpSignalingPort)
        return UInt16(min(max(val, 1), 65535))
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Button(action: onClose) {
                    Label("Back", systemImage: "chevron.left")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundColor(LightPalette.textPrimary)
                }
                .buttonStyle(.plain)
                Spacer()
                Text("Add Manually")
                    .font(.system(size: 15, weight: .bold))
                    .foregroundColor(LightPalette.textPrimary)
                Spacer()
                Color.clear.frame(width: 44, height: 1)
            }
            .padding(.horizontal, 16)
            .padding(.top, 14)

            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    LightCard {
                        VStack(alignment: .leading, spacing: 8) {
                            Text("Peer IP Address")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundColor(LightPalette.textPrimary)
                            TextField("e.g. 192.168.1.42", text: $ipText)
                                .textFieldStyle(.plain)
                                .padding(8)
                                .background(Color.white)
                                .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 7).stroke(LightPalette.hairline, lineWidth: 0.5))

                            HStack(spacing: 8) {
                                TextField("Name (optional)", text: $nameText)
                                    .textFieldStyle(.plain)
                                    .padding(8)
                                    .background(Color.white)
                                    .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                                    .overlay(RoundedRectangle(cornerRadius: 7).stroke(LightPalette.hairline, lineWidth: 0.5))

                                TextField("Port", text: $portText)
                                    .textFieldStyle(.plain)
                                    .padding(8)
                                    .background(Color.white)
                                    .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                                    .overlay(RoundedRectangle(cornerRadius: 7).stroke(LightPalette.hairline, lineWidth: 0.5))
                                    .frame(width: 74)
                            }

                            Button {
                                let ip = ipText.trimmingCharacters(in: .whitespacesAndNewlines)
                                guard PeerQrCodec.isValidIPv4(ip) else {
                                    statusMessage = "Enter a valid IPv4 address first."
                                    return
                                }
                                isProbing = true
                                statusMessage = nil
                                onProbePeer(ip, resolvedPort) { payload in
                                    isProbing = false
                                    if let payload {
                                        nameText = payload.name
                                        uuidText = payload.uuid ?? ""
                                        portText = String(payload.port)
                                        statusMessage = "Found \"\(payload.name)\"!"
                                    } else {
                                        statusMessage = "No instant reply on \(ip):\(resolvedPort). You can still save and call directly."
                                    }
                                }
                            } label: {
                                HStack {
                                    if isProbing {
                                        ProgressView().controlSize(.small)
                                    } else {
                                        Image(systemName: "magnifyingglass")
                                    }
                                    Text("Probe IP")
                                }
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundColor(LightPalette.textPrimary)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 8)
                                .background(Color.white)
                                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 8).stroke(LightPalette.hairline, lineWidth: 0.5))
                            }
                            .buttonStyle(.plain)
                            .disabled(isProbing)

                            if let statusMessage {
                                Text(statusMessage)
                                    .font(.system(size: 11))
                                    .foregroundColor(LightPalette.textSecondary)
                            }
                        }
                        .padding(12)
                    }

                    LightCard {
                        VStack(alignment: .leading, spacing: 6) {
                            Text("Or Paste QR / Link Data")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundColor(LightPalette.textPrimary)
                            TextField("Paste QR JSON or homeline://peer?...", text: $pasteText)
                                .textFieldStyle(.plain)
                                .padding(8)
                                .background(Color.white)
                                .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 7).stroke(LightPalette.hairline, lineWidth: 0.5))
                                .onChange(of: pasteText) { raw in
                                    if let parsed = PeerQrCodec.parsePayload(raw) {
                                        ipText = parsed.ip
                                        portText = String(parsed.port)
                                        nameText = parsed.name
                                        uuidText = parsed.uuid ?? ""
                                        statusMessage = "Parsed \(parsed.name) (\(parsed.ip))"
                                    }
                                }
                        }
                        .padding(12)
                    }

                    HStack(spacing: 10) {
                        Button("Save Contact") {
                            submit(andCall: false)
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(LightPalette.textPrimary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 9)
                        .background(LightPalette.secondary)
                        .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 9).stroke(LightPalette.hairline, lineWidth: 0.5))

                        Button("Save & Call") {
                            submit(andCall: true)
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(.white)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 9)
                        .background(LightPalette.green)
                        .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
                    }
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 16)
            }
        }
        .background(LightPalette.background)
    }

    private func submit(andCall: Bool) {
        let ip = ipText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard PeerQrCodec.isValidIPv4(ip) else {
            statusMessage = "Please enter a valid IPv4 address."
            return
        }
        let port = resolvedPort
        let trimmedUuid = uuidText.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedName = nameText.trimmingCharacters(in: .whitespacesAndNewlines)
        let uuid = trimmedUuid.isEmpty ? "manual-\(ip)-\(port)" : trimmedUuid
        let name = trimmedName.isEmpty ? ip : trimmedName
        if andCall {
            onSaveAndCall(uuid, name, ip, port)
        } else {
            onSaveContact(uuid, name, ip, port)
        }
    }
}
