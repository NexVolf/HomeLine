import SwiftUI
import UserNotifications

public struct OnboardingView: View {
    @ObservedObject public var settingsStore: SettingsStore
    @ObservedObject public var discoveryManager: DiscoveryManager
    public let notificationService: NotificationService
    public let onComplete: () -> Void

    @State private var step: Int = 0
    @State private var nameDraft: String = ""
    @State private var micGranted: Bool = AudioEngineController.isMicrophoneAuthorized()
    @State private var notifGranted: Bool = false
    @State private var testedDiscovery: Bool = false
    @State private var loginError: String?

    public var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 6) {
                ForEach(0..<5, id: \.self) { idx in
                    Capsule()
                        .fill(idx <= step ? LightPalette.textPrimary : LightPalette.hairline)
                        .frame(height: 3)
                }
            }
            .padding(.horizontal, 24)
            .padding(.top, 20)
            .padding(.bottom, 12)

            ScrollView {
                VStack(spacing: 16) {
                    switch step {
                    case 0: welcomeStep
                    case 1: nameStep
                    case 2: permissionsStep
                    case 3: keepRunningStep
                    default: doneStep
                    }
                }
                .padding(.horizontal, 24)
                .padding(.vertical, 12)
            }

            HairlineDivider()

            HStack {
                if step > 0 && step < 4 {
                    Button("Back") { step -= 1 }
                        .buttonStyle(.plain)
                        .font(.system(size: 13, weight: .medium))
                        .foregroundColor(LightPalette.textSecondary)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(LightPalette.secondary)
                        .clipShape(Capsule())
                }
                Spacer()
                if step == 3 {
                    Button("Skip") { step = 4 }
                        .buttonStyle(.plain)
                        .font(.system(size: 13))
                        .foregroundColor(LightPalette.textSecondary)
                        .padding(.trailing, 8)
                }
                let canContinue = !(step == 1 && nameDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                Button(step == 0 ? "Get Started" : (step == 4 ? "Finish Setup" : "Continue")) {
                    advanceStep()
                }
                .buttonStyle(.plain)
                .font(.system(size: 13, weight: .semibold))
                .foregroundColor(.white)
                .padding(.horizontal, 18)
                .padding(.vertical, 8)
                .background(canContinue ? (step == 4 ? LightPalette.green : LightPalette.textPrimary) : LightPalette.offlineDot)
                .clipShape(Capsule())
                .disabled(!canContinue)
            }
            .padding(.horizontal, 24)
            .padding(.vertical, 14)
            .background(LightPalette.background)
        }
        .frame(width: 460, height: 540)
        .background(LightPalette.background)
        .preferredColorScheme(.light)
        .accentColor(.primary)
        .onAppear {
            nameDraft = settingsStore.displayName
            micGranted = AudioEngineController.isMicrophoneAuthorized()
            notificationService.checkAuthorizationStatus { status in
                notifGranted = status == .authorized || status == .provisional
            }
        }
    }

    private var welcomeStep: some View {
        VStack(spacing: 14) {
            ZStack {
                Circle()
                    .fill(LightPalette.secondary)
                    .frame(width: 92, height: 92)
                Circle()
                    .fill(LightPalette.green)
                    .frame(width: 60, height: 60)
                    .overlay(
                        Image(systemName: "phone")
                            .font(.system(size: 26, weight: .medium))
                            .foregroundColor(.white)
                    )
            }
            .padding(.top, 8)

            Text("Welcome to \(AppConstants.appName)")
                .font(.system(size: 26, weight: .bold))
                .foregroundColor(LightPalette.textPrimary)

            Text("Real-time voice calls between Macs and Android phones on the same WiFi — zero internet, zero accounts.")
                .font(.system(size: 13))
                .foregroundColor(LightPalette.textSecondary)
                .multilineTextAlignment(.center)

            LightCard {
                VStack(spacing: 0) {
                    infoRow(icon: "wifi", title: "Same WiFi Network", sub: "Automatic Bonjour + local subnet broadcast discovery")
                    HairlineDivider(leadingPadding: 48)
                    infoRow(icon: "bell", title: "Floating Ring Screen", sub: "Shows caller card over any space + menu bar status")
                    HairlineDivider(leadingPadding: 48)
                    infoRow(icon: "bolt", title: "Tiny Idle Footprint", sub: "App Nap friendly with zero audio engine while idle")
                }
            }
        }
    }

    private var nameStep: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("Your Display Name")
                .font(.system(size: 24, weight: .bold))
                .foregroundColor(LightPalette.textPrimary)
            Text("Nearby phones and Macs see this name when you call them.")
                .font(.system(size: 13))
                .foregroundColor(LightPalette.textSecondary)

            LightCard {
                VStack(alignment: .leading, spacing: 10) {
                    Text("Name")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundColor(LightPalette.textSecondary)
                    TextField("e.g., Alex's MacBook", text: $nameDraft)
                        .textFieldStyle(.plain)
                        .padding(8)
                        .background(Color.white)
                        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                        .overlay(RoundedRectangle(cornerRadius: 8).stroke(LightPalette.hairline, lineWidth: 0.5))
                    Text("Device UUID: \(settingsStore.deviceUUID)")
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundColor(LightPalette.textTertiary)
                        .lineLimit(1)
                }
                .padding(14)
            }
        }
    }

    private var permissionsStep: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("Permissions & Local Network")
                .font(.system(size: 24, weight: .bold))
                .foregroundColor(LightPalette.textPrimary)
            Text("Grant microphone, notification, and Local Network access so calls work in both directions.")
                .font(.system(size: 13))
                .foregroundColor(LightPalette.textSecondary)

            LightCard {
                VStack(spacing: 0) {
                    HStack {
                        infoRow(icon: "mic", title: "Microphone", sub: "Required to send your voice")
                        Spacer()
                        if micGranted {
                            Text("Allowed")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundColor(LightPalette.green)
                                .padding(.trailing, 12)
                        } else {
                            Button("Allow") {
                                AudioEngineController.requestMicrophonePermission { ok in
                                    micGranted = ok
                                }
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 5)
                            .background(LightPalette.textPrimary)
                            .clipShape(Capsule())
                            .padding(.trailing, 12)
                        }
                    }

                    HairlineDivider(leadingPadding: 48)

                    HStack {
                        infoRow(icon: "bell", title: "Notifications", sub: "Incoming & missed call banners")
                        Spacer()
                        if notifGranted {
                            Text("Allowed")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundColor(LightPalette.green)
                                .padding(.trailing, 12)
                        } else {
                            Button("Allow") {
                                notificationService.requestAuthorization { ok in
                                    notifGranted = ok
                                }
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 5)
                            .background(LightPalette.textPrimary)
                            .clipShape(Capsule())
                            .padding(.trailing, 12)
                        }
                    }

                    HairlineDivider(leadingPadding: 48)

                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            infoRow(
                                icon: "network",
                                title: "Local Network Discovery",
                                sub: "macOS asks once to discover devices on WiFi"
                            )
                            Spacer()
                            Button(testedDiscovery ? "Retest" : "Test Discovery") {
                                discoveryManager.start()
                                discoveryManager.setUiVisible(true)
                                discoveryManager.triggerManualRefresh()
                                testedDiscovery = true
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(LightPalette.textPrimary)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 5)
                            .background(Color.white)
                            .clipShape(Capsule())
                            .overlay(Capsule().stroke(LightPalette.hairline, lineWidth: 0.5))
                            .padding(.trailing, 12)
                        }
                        if testedDiscovery {
                            let ipText = discoveryManager.localIpAddress ?? "No IP"
                            let count = discoveryManager.onlinePeers.count
                            Text("Local IP: \(ipText) • Discovered peers: \(count)")
                                .font(.system(size: 11, weight: .medium))
                                .foregroundColor(LightPalette.green)
                                .padding(.leading, 48)
                                .padding(.bottom, 10)
                        }
                    }
                }
            }
        }
    }

    private var keepRunningStep: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("Keep Running Quietly")
                .font(.system(size: 24, weight: .bold))
                .foregroundColor(LightPalette.textPrimary)
            Text("Configure startup and sleep preferences so people on WiFi can reach your Mac.")
                .font(.system(size: 13))
                .foregroundColor(LightPalette.textSecondary)

            LightCard {
                VStack(spacing: 0) {
                    MinimalToggleRow(
                        "Start \(AppConstants.appName) at Login",
                        isOn: Binding(
                            get: { settingsStore.startAtLoginEnabled },
                            set: { loginError = settingsStore.setStartAtLogin($0) }
                        )
                    )

                    HairlineDivider(leadingPadding: 14)

                    MinimalToggleRow("Prevent sleep while plugged in", isOn: $settingsStore.preventSleepWhilePluggedIn)

                    if let loginError {
                        Text(loginError)
                            .font(.system(size: 11))
                            .foregroundColor(LightPalette.red)
                            .padding(.horizontal, 14)
                            .padding(.bottom, 10)
                    }
                }
            }

            Text("Note: When running on battery, your Mac may still sleep when the lid is closed to protect battery life.")
                .font(.system(size: 12))
                .foregroundColor(LightPalette.textSecondary)
        }
    }

    private var doneStep: some View {
        VStack(spacing: 14) {
            Spacer(minLength: 24)
            Image(systemName: "checkmark.circle")
                .font(.system(size: 56, weight: .light))
                .foregroundColor(LightPalette.green)
            Text("All Set, \(settingsStore.displayName)")
                .font(.system(size: 22, weight: .bold))
                .foregroundColor(LightPalette.textPrimary)
            Text("\(AppConstants.appName) lives in your menu bar (look for the phone icon at the top right).")
                .font(.system(size: 13))
                .foregroundColor(LightPalette.textSecondary)
                .multilineTextAlignment(.center)
            Spacer()
        }
    }

    private func infoRow(icon: String, title: String, sub: String) -> some View {
        HStack(spacing: 10) {
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .fill(Color.white)
                .frame(width: 30, height: 30)
                .overlay(RoundedRectangle(cornerRadius: 8).stroke(LightPalette.hairline, lineWidth: 0.5))
                .overlay(Image(systemName: icon).font(.system(size: 13)).foregroundColor(LightPalette.textPrimary))
            VStack(alignment: .leading, spacing: 1) {
                Text(title)
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(LightPalette.textPrimary)
                Text(sub)
                    .font(.system(size: 11))
                    .foregroundColor(LightPalette.textSecondary)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
    }

    private func advanceStep() {
        switch step {
        case 1:
            let trimmed = nameDraft.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { return }
            settingsStore.displayName = trimmed
            discoveryManager.onIdentityOrSettingsChanged()
            step = 2
        case 4:
            settingsStore.onboardingCompleted = true
            onComplete()
        default:
            step += 1
        }
    }
}
