import Foundation
import ServiceManagement

@MainActor
public final class SettingsStore: ObservableObject {
    private enum Keys {
        static let deviceUUID = "localcall.deviceUUID"
        static let displayName = "localcall.displayName"
        static let hasCustomName = "localcall.hasCustomName"
        static let onboardingCompleted = "localcall.onboardingCompleted"
        static let ringtoneEnabled = "localcall.ringtoneEnabled"
        static let ringtonePath = "localcall.ringtonePath"
        static let ringtoneTitle = "localcall.ringtoneTitle"
        static let ringtoneVolume = "localcall.ringtoneVolume"
        static let dndEnabled = "localcall.dndEnabled"
        static let batteryMode = "localcall.batteryMode"
        static let preventSleepPluggedIn = "localcall.preventSleepPluggedIn"
        static let preferredInputUID = "localcall.preferredInputUID"
        static let preferredOutputUID = "localcall.preferredOutputUID"
        static let audioTestCompleted = "localcall.audioTestCompleted"
        static let avatarColor = "localcall.avatarColor"
        static let askBeforeRecording = "localcall.askBeforeRecording"
        static let slideToAnswerPopup = "localcall.slideToAnswerPopup"
        static let lastUpdateCheckTimestamp = "localcall.lastUpdateCheckTimestamp"
        static let dismissedUpdateVersion = "localcall.dismissedUpdateVersion"
    }

    private let defaults: UserDefaults

    public let deviceUUID: String

    @Published public var displayName: String {
        didSet {
            let trimmed = String(displayName.prefix(32))
            if trimmed != displayName {
                displayName = trimmed
                return
            }
            defaults.set(displayName, forKey: Keys.displayName)
            defaults.set(true, forKey: Keys.hasCustomName)
        }
    }

    @Published public var onboardingCompleted: Bool {
        didSet { defaults.set(onboardingCompleted, forKey: Keys.onboardingCompleted) }
    }

    @Published public var ringtoneEnabled: Bool {
        didSet { defaults.set(ringtoneEnabled, forKey: Keys.ringtoneEnabled) }
    }

    @Published public var selectedRingtonePath: String {
        didSet { defaults.set(selectedRingtonePath, forKey: Keys.ringtonePath) }
    }

    @Published public var selectedRingtoneTitle: String {
        didSet { defaults.set(selectedRingtoneTitle, forKey: Keys.ringtoneTitle) }
    }

    @Published public var ringtoneVolume: Float {
        didSet {
            let clamped = min(max(ringtoneVolume, 0.0), 1.0)
            if abs(clamped - ringtoneVolume) > 0.001 {
                ringtoneVolume = clamped
                return
            }
            defaults.set(ringtoneVolume, forKey: Keys.ringtoneVolume)
        }
    }

    @Published public var dndEnabled: Bool {
        didSet { defaults.set(dndEnabled, forKey: Keys.dndEnabled) }
    }

    @Published public var batteryMode: BatteryMode {
        didSet { defaults.set(batteryMode.rawValue, forKey: Keys.batteryMode) }
    }

    @Published public var preventSleepWhilePluggedIn: Bool {
        didSet { defaults.set(preventSleepWhilePluggedIn, forKey: Keys.preventSleepPluggedIn) }
    }

    @Published public var preferredInputDeviceUID: String? {
        didSet { defaults.set(preferredInputDeviceUID, forKey: Keys.preferredInputUID) }
    }

    @Published public var preferredOutputDeviceUID: String? {
        didSet { defaults.set(preferredOutputDeviceUID, forKey: Keys.preferredOutputUID) }
    }

    @Published public var audioTestCompleted: Bool {
        didSet { defaults.set(audioTestCompleted, forKey: Keys.audioTestCompleted) }
    }

    @Published public var avatarColor: String {
        didSet { defaults.set(avatarColor, forKey: Keys.avatarColor) }
    }

    @Published public var askBeforeRecording: Bool {
        didSet { defaults.set(askBeforeRecording, forKey: Keys.askBeforeRecording) }
    }

    @Published public var slideToAnswerPopup: Bool {
        didSet { defaults.set(slideToAnswerPopup, forKey: Keys.slideToAnswerPopup) }
    }

    @Published public var lastUpdateCheckTimestamp: TimeInterval {
        didSet { defaults.set(lastUpdateCheckTimestamp, forKey: Keys.lastUpdateCheckTimestamp) }
    }

    @Published public var dismissedUpdateVersion: String {
        didSet { defaults.set(dismissedUpdateVersion, forKey: Keys.dismissedUpdateVersion) }
    }

    @Published public private(set) var startAtLoginEnabled: Bool = false

    public init(defaults: UserDefaults = .standard) {
        self.defaults = defaults

        if let existing = defaults.string(forKey: Keys.deviceUUID), !existing.isEmpty {
            self.deviceUUID = existing
        } else {
            let created = UUID().uuidString.lowercased()
            defaults.set(created, forKey: Keys.deviceUUID)
            self.deviceUUID = created
        }

        // Fast non-blocking startup: do NOT call Host.current().localizedName or SMAppService.status on init!
        self.displayName = defaults.string(forKey: Keys.displayName) ?? "My Mac"
        self.onboardingCompleted = defaults.bool(forKey: Keys.onboardingCompleted)
        self.ringtoneEnabled = defaults.object(forKey: Keys.ringtoneEnabled) as? Bool ?? true
        self.selectedRingtonePath = defaults.string(forKey: Keys.ringtonePath) ?? "/System/Library/Sounds/Glass.aiff"
        self.selectedRingtoneTitle = defaults.string(forKey: Keys.ringtoneTitle) ?? "Glass"
        self.ringtoneVolume = (defaults.object(forKey: Keys.ringtoneVolume) as? NSNumber)?.floatValue ?? 0.85
        self.dndEnabled = defaults.bool(forKey: Keys.dndEnabled)
        self.batteryMode = BatteryMode(rawValue: defaults.string(forKey: Keys.batteryMode) ?? "") ?? .balanced
        self.preventSleepWhilePluggedIn = defaults.bool(forKey: Keys.preventSleepPluggedIn)
        self.preferredInputDeviceUID = defaults.string(forKey: Keys.preferredInputUID)
        self.preferredOutputDeviceUID = defaults.string(forKey: Keys.preferredOutputUID)
        self.audioTestCompleted = defaults.bool(forKey: Keys.audioTestCompleted)
        self.askBeforeRecording = defaults.bool(forKey: Keys.askBeforeRecording)
        self.slideToAnswerPopup = defaults.bool(forKey: Keys.slideToAnswerPopup)
        self.lastUpdateCheckTimestamp = defaults.double(forKey: Keys.lastUpdateCheckTimestamp)
        self.dismissedUpdateVersion = defaults.string(forKey: Keys.dismissedUpdateVersion) ?? ""

        let storedColor = defaults.string(forKey: Keys.avatarColor)
        if let storedColor, Self.isValidHexColor(storedColor) {
            self.avatarColor = storedColor.uppercased()
        } else {
            let palette = ["#1C1C1E", "#3A3A3C", "#636366", "#34C759", "#48484A"]
            let idx = abs(self.deviceUUID.hashValue) % palette.count
            let chosen = palette[idx]
            defaults.set(chosen, forKey: Keys.avatarColor)
            self.avatarColor = chosen
        }
    }

    private static func isValidHexColor(_ raw: String) -> Bool {
        raw.range(of: #"^#[0-9A-Fa-f]{6}$"#, options: .regularExpression) != nil
    }

    public func completeDeferredStartupChecks() {
        let hasName = defaults.string(forKey: Keys.displayName) != nil
        DispatchQueue.global(qos: .utility).async { [weak self] in
            var resolvedHost: String?
            if !hasName {
                resolvedHost = Host.current().localizedName?
                    .replacingOccurrences(of: ".local", with: "")
                    .trimmingCharacters(in: .whitespacesAndNewlines)
            }
            let loginEnabled: Bool
            if Bundle.main.bundleURL.pathExtension == "app" {
                loginEnabled = SMAppService.mainApp.status == .enabled
            } else {
                loginEnabled = false
            }

            Task { @MainActor [weak self] in
                guard let self else { return }
                self.startAtLoginEnabled = loginEnabled
                if !hasName,
                   !self.defaults.bool(forKey: Keys.hasCustomName),
                   let host = resolvedHost,
                   !host.isEmpty {
                    let next = String(host.prefix(32))
                    self.displayName = next
                    self.defaults.set(false, forKey: Keys.hasCustomName)
                }
            }
        }
    }

    public func refreshLoginItemStatus() {
        guard isRunningInAppBundle() else {
            startAtLoginEnabled = false
            return
        }
        startAtLoginEnabled = SMAppService.mainApp.status == .enabled
    }

    public func setStartAtLogin(_ enabled: Bool) -> String? {
        guard isRunningInAppBundle() else {
            startAtLoginEnabled = false
            return "Build and open HomeLine.app to enable Start at Login."
        }
        do {
            if enabled {
                try SMAppService.mainApp.register()
            } else {
                try SMAppService.mainApp.unregister()
            }
            refreshLoginItemStatus()
            return nil
        } catch {
            refreshLoginItemStatus()
            return error.localizedDescription
        }
    }

    public func customRingtoneDirectory() -> URL {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        let dir = appSupport.appendingPathComponent(AppConstants.storageDirectoryName, isDirectory: true)
            .appendingPathComponent("Ringtones", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    public func recordingsDirectoryURL() -> URL {
        if let music = FileManager.default.urls(for: .musicDirectory, in: .userDomainMask).first {
            let preferred = music.appendingPathComponent("HomeLine Recordings", isDirectory: true)
            let legacy = music.appendingPathComponent("LocalCall Recordings", isDirectory: true)
            if FileManager.default.fileExists(atPath: legacy.path),
               !FileManager.default.fileExists(atPath: preferred.path) {
                try? FileManager.default.moveItem(at: legacy, to: preferred)
            }
            if (try? FileManager.default.createDirectory(at: preferred, withIntermediateDirectories: true)) != nil,
               FileManager.default.isWritableFile(atPath: preferred.path) {
                return preferred
            }
        }
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        let fallback = appSupport.appendingPathComponent(AppConstants.storageDirectoryName, isDirectory: true)
            .appendingPathComponent("Recordings", isDirectory: true)
        try? FileManager.default.createDirectory(at: fallback, withIntermediateDirectories: true)
        return fallback
    }

    public func savedCustomRingtones() -> [RingtoneOption] {
        let dir = customRingtoneDirectory()
        guard let files = try? FileManager.default.contentsOfDirectory(atPath: dir.path) else { return [] }
        return files.sorted().compactMap { name -> RingtoneOption? in
            let path = dir.appendingPathComponent(name).path
            guard !name.hasPrefix(".") else { return nil }
            let title = URL(fileURLWithPath: path).deletingPathExtension().lastPathComponent
            return RingtoneOption(title: "\(title) (Custom)", path: path, isCustom: true)
        }
    }

    @discardableResult
    public func importCustomRingtoneFile(from sourceURL: URL) -> RingtoneOption? {
        let destDir = customRingtoneDirectory()
        let fileName = sourceURL.lastPathComponent
        let destURL = destDir.appendingPathComponent(fileName)
        do {
            if FileManager.default.fileExists(atPath: destURL.path) {
                try FileManager.default.removeItem(at: destURL)
            }
            try FileManager.default.copyItem(at: sourceURL, to: destURL)
            let title = destURL.deletingPathExtension().lastPathComponent
            let opt = RingtoneOption(title: "\(title) (Custom)", path: destURL.path, isCustom: true)
            selectedRingtonePath = opt.path
            selectedRingtoneTitle = opt.title
            return opt
        } catch {
            AppLogger.shared.e("SettingsStore", "Failed copying ringtone file: \(error.localizedDescription)")
            return nil
        }
    }

    public func isRunningInAppBundle() -> Bool {
        Bundle.main.bundleURL.pathExtension == "app"
    }
}
