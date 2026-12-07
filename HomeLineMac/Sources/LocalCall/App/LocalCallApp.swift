import AppKit
import Combine
import SwiftUI

private enum PopoverTab: String, CaseIterable {
    case recents = "Recents"
    case contacts = "Contacts"
    case settings = "Settings"
}

@MainActor
public final class AppCoordinator: ObservableObject {
    public static let shared = AppCoordinator()

    public let settingsStore = SettingsStore()
    public let localStore = LocalStore()
    public let deviceManager = CoreAudioDeviceManager()
    public let audioEngine = AudioEngineController()
    public let powerManager = PowerManager()
    public let ringtonePlayer = RingtonePlayer()
    public let notificationService = NotificationService()
    public let linkQualityTracker = LinkQualityTracker()
    public lazy var discoveryManager = DiscoveryManager(settingsStore: settingsStore, localStore: localStore)
    public lazy var callManager = CallManager(
        settingsStore: settingsStore,
        localStore: localStore,
        discoveryManager: discoveryManager,
        audioEngine: audioEngine,
        powerManager: powerManager,
        ringtonePlayer: ringtonePlayer,
        notifications: notificationService
    )

    private let incomingPanel = IncomingCallPanelController()
    private let callWindow = CallWindowController()
    private let debugWindow = DebugWindowController()
    private var onboardingWindow: NSWindow?
    private var mainWindow: NSWindow?
    private var cancellables = Set<AnyCancellable>()
    private var started = false

    @Published public var availableUpdate: AppUpdateInfo?
    @Published public var isCheckingUpdates: Bool = false
    @Published public var updateStatusMessage: String?

    private init() {
        wireDependencies()
    }

    /// Launches UI immediately and defers storage, CoreAudio HAL queries, and network discovery to background tasks.
    public func startApp() {
        guard !started else { return }
        started = true

        NSApp.appearance = NSAppearance(named: .aqua)
        AppLogger.shared.installCrashHandlers()

        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.powerManager.startIdleMode(preventSleepWhilePluggedIn: self.settingsStore.preventSleepWhilePluggedIn)
            self.settingsStore.completeDeferredStartupChecks()
            self.deviceManager.initializeAsync(
                preferredInputUID: self.settingsStore.preferredInputDeviceUID,
                preferredOutputUID: self.settingsStore.preferredOutputDeviceUID
            )

            self.localStore.loadInitialDataAsync { [weak self] _, _ in
                guard let self else { return }
                if self.settingsStore.onboardingCompleted {
                    self.discoveryManager.seedCachedPeersAndProbe()
                }
            }

            if self.settingsStore.onboardingCompleted {
                self.discoveryManager.start()
            } else {
                self.showOnboardingWindow()
            }
        }
    }

    public func showMainWindow(initialTab: Int = 0) {
        if let existing = mainWindow {
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }

        let view = MainPopoverContentView(coordinator: self, initialTabIndex: initialTab)
        let hosting = NSHostingController(rootView: view)
        let win = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 376, height: 550),
            styleMask: [.titled, .closable, .miniaturizable],
            backing: .buffered,
            defer: false
        )
        win.title = AppConstants.appName
        win.center()
        win.appearance = NSAppearance(named: .aqua)
        win.isReleasedWhenClosed = false
        win.contentViewController = hosting
        NotificationCenter.default.addObserver(
            forName: NSWindow.willCloseNotification,
            object: win,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                self?.mainWindow?.contentViewController = nil
                self?.mainWindow = nil
            }
        }
        win.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        mainWindow = win
    }

    public func showDebugWindow() {
        debugWindow.show(
            localUuid: settingsStore.deviceUUID,
            callManager: callManager,
            discoveryManager: discoveryManager,
            linkQualityTracker: linkQualityTracker
        )
    }

    public func checkForUpdatesIfDue() {
        guard settingsStore.onboardingCompleted, !isCheckingUpdates else { return }
        let now = Date().timeIntervalSince1970
        if now - settingsStore.lastUpdateCheckTimestamp < UpdateChecker.checkIntervalSeconds {
            return
        }
        settingsStore.lastUpdateCheckTimestamp = now
        isCheckingUpdates = true
        Task { @MainActor [weak self] in
            let found = await UpdateChecker.checkLatestUpdate()
            guard let self else { return }
            self.isCheckingUpdates = false
            if let found {
                self.availableUpdate = found
                self.updateStatusMessage = "Version \(found.version) available"
            }
        }
    }

    public func checkForUpdatesManually() {
        guard !isCheckingUpdates else { return }
        isCheckingUpdates = true
        settingsStore.lastUpdateCheckTimestamp = Date().timeIntervalSince1970
        Task { @MainActor [weak self] in
            let found = await UpdateChecker.checkLatestUpdate()
            guard let self else { return }
            self.isCheckingUpdates = false
            if let found {
                self.availableUpdate = found
                self.settingsStore.dismissedUpdateVersion = ""
                self.updateStatusMessage = "Version \(found.version) available"
            } else {
                self.availableUpdate = nil
                self.updateStatusMessage = "You're up to date"
            }
        }
    }

    public func openUpdateDownload(_ update: AppUpdateInfo) {
        guard let url = URL(string: update.dmgUrl) else { return }
        NSWorkspace.shared.open(url)
    }

    public func dismissUpdate(_ version: String) {
        settingsStore.dismissedUpdateVersion = version
    }

    public func showOnboardingWindow() {
        if let existing = onboardingWindow {
            existing.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }

        let view = OnboardingView(
            settingsStore: settingsStore,
            discoveryManager: discoveryManager,
            notificationService: notificationService
        ) { [weak self] in
            guard let self else { return }
            self.onboardingWindow?.close()
            self.onboardingWindow?.contentViewController = nil
            self.onboardingWindow = nil
            self.discoveryManager.start()
            self.discoveryManager.seedCachedPeersAndProbe()
            self.showMainWindow()
        }

        let hosting = NSHostingController(rootView: view)
        let win = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 460, height: 540),
            styleMask: [.titled, .closable],
            backing: .buffered,
            defer: false
        )
        win.title = "Welcome to \(AppConstants.appName)"
        win.center()
        win.appearance = NSAppearance(named: .aqua)
        win.isReleasedWhenClosed = false
        win.contentViewController = hosting
        NotificationCenter.default.addObserver(
            forName: NSWindow.willCloseNotification,
            object: win,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor in
                self?.onboardingWindow?.contentViewController = nil
                self?.onboardingWindow = nil
            }
        }
        win.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        onboardingWindow = win
    }

    public func showCallWindow() {
        callWindow.show(
            callManager: callManager,
            deviceManager: deviceManager,
            localStore: localStore,
            discoveryManager: discoveryManager,
            settingsStore: settingsStore,
            linkQualityTracker: linkQualityTracker
        )
    }

    public func presentMicPermissionAlert() {
        let alert = NSAlert()
        alert.messageText = "Microphone Permission Needed"
        alert.informativeText = "Open System Settings > Privacy & Security > Microphone and allow \(AppConstants.appName) to place and answer voice calls."
        alert.alertStyle = .warning
        alert.addButton(withTitle: "Open Privacy Settings")
        alert.addButton(withTitle: "OK")
        NSApp.activate(ignoringOtherApps: true)
        if alert.runModal() == .alertFirstButtonReturn,
           let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Microphone") {
            NSWorkspace.shared.open(url)
        }
    }

    private func wireDependencies() {
        callManager.linkQualityTracker = linkQualityTracker
        callManager.findRelayPeer = { [weak self] targetUuid in
            self?.discoveryManager.findRelayCandidate(excluding: targetUuid)
        }
        discoveryManager.onIncomingInvite = { [weak self] session, invite in
            self?.callManager.handleIncomingInvite(session: session, invite: invite)
        }
        discoveryManager.onNetworkLostDuringCall = { [weak self] in
            self?.callManager.handleNetworkOrSleepLoss()
        }
        discoveryManager.onSystemWillSleep = { [weak self] in
            self?.callManager.handleNetworkOrSleepLoss()
        }

        deviceManager.onAudioHardwareChanged = { [weak self] in
            self?.audioEngine.restartAudioGraphForRouteChange()
        }

        callManager.onShowIncomingCallPanel = { [weak self] in
            guard let self,
                  case let .incoming(_, uuid, name, _, _, _) = self.callManager.callState
            else { return }
            self.incomingPanel.show(
                callerName: name,
                callerUuid: uuid,
                callerAvatarColor: self.localStore.resolvedAvatarColor(uuid: uuid),
                signalBars: self.linkQualityTracker.peerBars[uuid],
                useSlideToAnswer: self.settingsStore.slideToAnswerPopup,
                onDecline: { self.callManager.declineIncomingCall() },
                onAccept: { self.callManager.acceptIncomingCall() }
            )
        }
        callManager.onDismissIncomingCallPanel = { [weak self] in
            self?.incomingPanel.dismiss()
        }
        callManager.onShowCallWindow = { [weak self] in
            self?.showCallWindow()
        }
        callManager.onMicPermissionDenied = { [weak self] in
            self?.presentMicPermissionAlert()
        }

        notificationService.onAcceptAction = { [weak self] in
            self?.callManager.acceptIncomingCall()
        }
        notificationService.onDeclineAction = { [weak self] in
            self?.callManager.declineIncomingCall()
        }
        notificationService.onCallBackAction = { [weak self] uuid, name, ip, port in
            self?.callManager.startOutgoingCall(
                peerUuid: uuid,
                peerName: name,
                fallbackIp: ip,
                fallbackPort: port
            )
        }

        callManager.$callState
            .sink { [weak self] state in
                if case .idle = state {
                    self?.callWindow.dismiss()
                    self?.incomingPanel.dismiss()
                }
            }
            .store(in: &cancellables)
    }
}

private struct MainPopoverContentView: View {
    @ObservedObject var coordinator: AppCoordinator
    @ObservedObject private var discovery: DiscoveryManager
    @ObservedObject private var settings: SettingsStore
    @ObservedObject private var callManager: CallManager

    @State private var selectedTab: PopoverTab
    @State private var showingAddManual: Bool = false
    @State private var showingRecordings: Bool = false
    @State private var contactDetailSeed: ContactDetailSeed? = nil
    @State private var isUiVisible: Bool = false

    init(coordinator: AppCoordinator, initialTabIndex: Int = 0) {
        self.coordinator = coordinator
        self.discovery = coordinator.discoveryManager
        self.settings = coordinator.settingsStore
        self.callManager = coordinator.callManager
        let tab = PopoverTab.allCases.indices.contains(initialTabIndex) ? PopoverTab.allCases[initialTabIndex] : .recents
        _selectedTab = State(initialValue: tab)
    }

    var body: some View {
        VStack(spacing: 0) {
            if showingRecordings {
                RecordingsView(
                    directoryURL: coordinator.settingsStore.recordingsDirectoryURL(),
                    onBack: { showingRecordings = false }
                )
            } else if showingAddManual {
                AddManualView(
                    onProbePeer: { ip, port, done in
                        coordinator.discoveryManager.sendDirectHeartbeat(to: ip)
                        SignalingClient.probePeer(ip: ip, port: port) { payload in
                            DispatchQueue.main.async {
                                done(payload)
                            }
                        }
                    },
                    onSaveContact: { uuid, name, ip, port in
                        coordinator.localStore.saveOrToggleStar(
                            uuid: uuid,
                            name: name,
                            ip: ip,
                            port: port,
                            starred: false,
                            isManual: true
                        )
                        showingAddManual = false
                    },
                    onSaveAndCall: { uuid, name, ip, port in
                        coordinator.localStore.saveOrToggleStar(
                            uuid: uuid,
                            name: name,
                            ip: ip,
                            port: port,
                            starred: false,
                            isManual: true
                        )
                        showingAddManual = false
                        coordinator.callManager.startOutgoingCall(
                            peerUuid: uuid,
                            peerName: name,
                            fallbackIp: ip,
                            fallbackPort: port
                        )
                    },
                    onClose: { showingAddManual = false }
                )
            } else {
                // Header bar
                HStack(spacing: 8) {
                    Text(AppConstants.appName)
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(LightPalette.textPrimary)

                    Circle()
                        .fill(discovery.isLocalNetworkReady ? LightPalette.green : LightPalette.red)
                        .frame(width: 7, height: 7)

                    Text(discovery.isLocalNetworkReady ? "Connected" : "Offline")
                        .font(.system(size: 11))
                        .foregroundColor(LightPalette.textSecondary)

                    Spacer()

                    if settings.dndEnabled {
                        Text("DND")
                            .font(.system(size: 10, weight: .bold))
                            .foregroundColor(LightPalette.red)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(LightPalette.redSoft)
                            .clipShape(Capsule())
                    }

                    Menu {
                        Button("Open Window") {
                            coordinator.showMainWindow(initialTab: PopoverTab.allCases.firstIndex(of: selectedTab) ?? 0)
                        }
                        Toggle("Do Not Disturb", isOn: $settings.dndEnabled)
                        Button("Settings") {
                            selectedTab = .settings
                        }
                        Button("Check for Updates") {
                            selectedTab = .settings
                            coordinator.checkForUpdatesManually()
                        }
                        Divider()
                        Button("Diagnostics (⌥Click)") {
                            coordinator.showDebugWindow()
                        }
                        Button("Reveal Logs in Finder") {
                            AppLogger.shared.revealLogsInFinder()
                        }
                        Divider()
                        Button("Quit \(AppConstants.appName)") {
                            NSApplication.shared.terminate(nil)
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                            .font(.system(size: 16))
                            .foregroundColor(LightPalette.textSecondary)
                    }
                    .menuStyle(.borderlessButton)
                    .frame(width: 24, height: 24)
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(LightPalette.background)

                if let update = coordinator.availableUpdate,
                   !update.version.isEmpty,
                   update.version != settings.dismissedUpdateVersion {
                    HStack(spacing: 8) {
                        Text("Version \(update.version) available")
                            .font(.system(size: 12, weight: .medium))
                            .foregroundColor(LightPalette.textPrimary)
                            .lineLimit(1)
                        Spacer()
                        Button("Update") {
                            coordinator.openUpdateDownload(update)
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundColor(LightPalette.green)

                        Button {
                            coordinator.dismissUpdate(update.version)
                        } label: {
                            Image(systemName: "xmark")
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundColor(LightPalette.textTertiary)
                                .frame(width: 20, height: 20)
                        }
                        .buttonStyle(.plain)
                        .help("Dismiss")
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 7)
                    .background(LightPalette.secondary)
                    .overlay(
                        Rectangle()
                            .frame(height: 0.5)
                            .foregroundColor(LightPalette.hairline),
                        alignment: .bottom
                    )
                }

                if callManager.callState.isInCall {
                    Button {
                        coordinator.showCallWindow()
                    } label: {
                        HStack {
                            Image(systemName: "phone")
                                .foregroundColor(.white)
                            Text("Return to active call")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundColor(.white)
                            Spacer()
                            Image(systemName: "chevron.right")
                                .font(.system(size: 11))
                                .foregroundColor(.white.opacity(0.85))
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(LightPalette.green)
                    }
                    .buttonStyle(.plain)
                }

                HairlineDivider()

                Group {
                    switch selectedTab {
                    case .recents:
                        HistoryView(
                            discoveryManager: coordinator.discoveryManager,
                            localStore: coordinator.localStore,
                            linkQualityTracker: coordinator.linkQualityTracker,
                            onCallBack: { entry in
                                let saved = coordinator.localStore.savedContacts.first(where: { $0.uuid == entry.peerUuid })
                                let live = coordinator.discoveryManager.onlinePeers[entry.peerUuid]
                                let name = saved?.effectiveDisplayName(networkName: live?.name ?? entry.peerName)
                                    ?? live?.name ?? entry.peerName
                                coordinator.callManager.startOutgoingCall(
                                    peerUuid: entry.peerUuid,
                                    peerName: name,
                                    fallbackIp: live?.ip ?? entry.peerIp,
                                    fallbackPort: live?.port ?? entry.peerPort
                                )
                            },
                            onOpenContactDetail: { seed in
                                contactDetailSeed = seed
                            },
                            onOpenRecordings: { showingRecordings = true }
                        )
                    case .contacts:
                        ContactsView(
                            discoveryManager: coordinator.discoveryManager,
                            localStore: coordinator.localStore,
                            linkQualityTracker: coordinator.linkQualityTracker,
                            onCallPeer: { uuid, name, ip, port in
                                coordinator.callManager.startOutgoingCall(
                                    peerUuid: uuid,
                                    peerName: name,
                                    fallbackIp: ip,
                                    fallbackPort: port
                                )
                            },
                            onOpenContactDetail: { seed in
                                contactDetailSeed = seed
                            },
                            onOpenAddManual: { showingAddManual = true }
                        )
                    case .settings:
                        SettingsView(
                            settingsStore: coordinator.settingsStore,
                            discoveryManager: coordinator.discoveryManager,
                            deviceManager: coordinator.deviceManager,
                            callManager: coordinator.callManager,
                            audioEngine: coordinator.audioEngine,
                            ringtonePlayer: coordinator.ringtonePlayer,
                            powerManager: coordinator.powerManager,
                            onOpenAddManual: { showingAddManual = true },
                            onOpenDiagnostics: { coordinator.showDebugWindow() },
                            onRequestMicAlert: { coordinator.presentMicPermissionAlert() },
                            onOpenRecordings: { showingRecordings = true },
                            availableUpdate: coordinator.availableUpdate,
                            isCheckingUpdates: coordinator.isCheckingUpdates,
                            updateStatusMessage: coordinator.updateStatusMessage,
                            onCheckForUpdates: { coordinator.checkForUpdatesManually() },
                            onOpenUpdateUrl: { coordinator.openUpdateDownload($0) }
                        )
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)

                HairlineDivider()

                // iOS-style bottom tab bar: Recents (default) | Contacts | Settings
                HStack(spacing: 0) {
                    bottomTabButton(.recents, icon: "clock")
                    bottomTabButton(.contacts, icon: "person.2")
                    bottomTabButton(.settings, icon: "gearshape")
                }
                .padding(.top, 6)
                .padding(.bottom, 8)
                .background(LightPalette.background)
            }
        }
        .frame(width: 376, height: 550)
        .background(LightPalette.background)
        .preferredColorScheme(.light)
        .accentColor(.primary)
        .tint(LightPalette.textPrimary)
        .sheet(item: $contactDetailSeed) { seed in
            ContactDetailSheet(
                seed: seed,
                discoveryManager: coordinator.discoveryManager,
                localStore: coordinator.localStore,
                linkQualityTracker: coordinator.linkQualityTracker,
                onCall: { uuid, name, ip, port in
                    coordinator.callManager.startOutgoingCall(
                        peerUuid: uuid,
                        peerName: name,
                        fallbackIp: ip,
                        fallbackPort: port
                    )
                }
            )
        }
        .onAppear {
            isUiVisible = true
            let optionHeld = NSEvent.modifierFlags.contains(.option) ||
                (NSApp.currentEvent?.modifierFlags.contains(.option) == true)
            if optionHeld {
                coordinator.showDebugWindow()
            }
            if !coordinator.settingsStore.onboardingCompleted {
                coordinator.showOnboardingWindow()
            } else {
                coordinator.discoveryManager.setUiVisible(true)
                coordinator.linkQualityTracker.updateEnvironment(
                    uiVisible: true,
                    networkReady: discovery.isLocalNetworkReady,
                    peers: discovery.onlinePeers
                )
                coordinator.checkForUpdatesIfDue()
            }
        }
        .onDisappear {
            isUiVisible = false
            coordinator.discoveryManager.setUiVisible(false)
            coordinator.linkQualityTracker.updateEnvironment(
                uiVisible: false,
                networkReady: discovery.isLocalNetworkReady,
                peers: discovery.onlinePeers
            )
        }
        .onChange(of: discovery.onlinePeers) { peers in
            coordinator.linkQualityTracker.updateEnvironment(
                uiVisible: isUiVisible,
                networkReady: discovery.isLocalNetworkReady,
                peers: peers
            )
        }
        .onChange(of: discovery.isLocalNetworkReady) { ready in
            coordinator.linkQualityTracker.updateEnvironment(
                uiVisible: isUiVisible,
                networkReady: ready,
                peers: discovery.onlinePeers
            )
        }
    }

    private func bottomTabButton(_ tab: PopoverTab, icon: String) -> some View {
        let isSelected = selectedTab == tab
        return Button {
            selectedTab = tab
        } label: {
            VStack(spacing: 3) {
                Image(systemName: icon)
                    .font(.system(size: 16, weight: isSelected ? .semibold : .regular))
                    .foregroundColor(isSelected ? LightPalette.textPrimary : LightPalette.textTertiary)
                Text(tab.rawValue)
                    .font(.system(size: 10, weight: isSelected ? .semibold : .medium))
                    .foregroundColor(isSelected ? LightPalette.textPrimary : LightPalette.textTertiary)
            }
            .frame(maxWidth: .infinity)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

public final class AppDelegate: NSObject, NSApplicationDelegate {
    public func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.appearance = NSAppearance(named: .aqua)
        AppCoordinator.shared.startApp()
    }

    public func applicationWillTerminate(_ notification: Notification) {
        AppCoordinator.shared.callManager.handleNetworkOrSleepLoss()
        AppCoordinator.shared.discoveryManager.stop()
    }
}

@main
public struct LocalCallMacApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @StateObject private var coordinator = AppCoordinator.shared
    @StateObject private var discovery = AppCoordinator.shared.discoveryManager

    public init() {}

    public var body: some Scene {
        MenuBarExtra {
            MainPopoverContentView(coordinator: coordinator)
        } label: {
            Image(nsImage: makeMenuBarIcon(hasOnlinePeers: !discovery.onlinePeers.isEmpty))
        }
        .menuBarExtraStyle(.window)
    }

    private func makeMenuBarIcon(hasOnlinePeers: Bool) -> NSImage {
        let size = NSSize(width: 22, height: 18)
        let image = NSImage(size: size, flipped: false) { rect in
            if let symbol = NSImage(systemSymbolName: "phone", accessibilityDescription: AppConstants.appName) {
                let config = NSImage.SymbolConfiguration(pointSize: 13.5, weight: .semibold)
                let configured = symbol.withSymbolConfiguration(config) ?? symbol
                let symSize = configured.size
                let drawRect = NSRect(
                    x: (rect.width - symSize.width) / 2.0 - (hasOnlinePeers ? 2.0 : 0),
                    y: (rect.height - symSize.height) / 2.0,
                    width: symSize.width,
                    height: symSize.height
                )
                configured.draw(in: drawRect)
            }

            if hasOnlinePeers {
                let dotRect = NSRect(x: rect.width - 6.0, y: 2.5, width: 5.0, height: 5.0)
                NSColor.black.setFill()
                NSBezierPath(ovalIn: dotRect).fill()
            }
            return true
        }
        image.isTemplate = true
        return image
    }
}
