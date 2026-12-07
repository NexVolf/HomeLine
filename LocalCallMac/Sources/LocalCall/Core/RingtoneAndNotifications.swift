import AVFoundation
import Foundation
import UserNotifications

/// Handles incoming ringtones (`AVAudioPlayer` from system sounds, Application Support custom file, or synthesized fallback),
/// outgoing/call-waiting ringback tone (generated via `AVAudioSourceNode`), and call-waiting double beep.
@MainActor
public final class RingtonePlayer: NSObject, AVAudioPlayerDelegate {
    private var incomingPlayer: AVAudioPlayer?
    private var beepPlayer: AVAudioPlayer?
    private var isIncomingPlaying = false

    private var ringbackEngine: AVAudioEngine?
    private var ringbackSourceNode: AVAudioSourceNode?
    private var isRingbackPlaying = false

    public var onTestRingtoneFinished: (() -> Void)?

    public override init() {
        super.init()
    }

    public static func availableSystemRingtones() -> [RingtoneOption] {
        var options: [RingtoneOption] = []
        let dirs = ["/System/Library/Sounds", "/Library/Sounds"]
        let exts = Set(["aiff", "aif", "wav", "caf", "m4a", "mp3"])
        var seenTitles = Set<String>()

        for dirPath in dirs {
            guard let items = try? FileManager.default.contentsOfDirectory(atPath: dirPath) else { continue }
            for file in items.sorted() {
                let url = URL(fileURLWithPath: dirPath).appendingPathComponent(file)
                let ext = url.pathExtension.lowercased()
                guard exts.contains(ext) else { continue }
                let title = url.deletingPathExtension().lastPathComponent
                guard !seenTitles.contains(title) else { continue }
                seenTitles.insert(title)
                options.append(RingtoneOption(title: title, path: url.path, isCustom: false))
            }
        }
        return options
    }

    public func startLooping(ringtonePath: String?, volume: Float) {
        stop()
        isIncomingPlaying = true

        guard let url = resolveRingtoneURL(preferredPath: ringtonePath),
              let player = try? AVAudioPlayer(contentsOf: url) else {
            AppLogger.shared.w("LocalCallRing", "Failed to load ringtone player for path=\(ringtonePath ?? "default")")
            return
        }
        player.numberOfLoops = -1
        player.volume = min(max(volume, 0.0), 1.0)
        player.prepareToPlay()
        player.play()
        incomingPlayer = player
        AppLogger.shared.i("LocalCallRing", "Started looping ringtone: \(url.lastPathComponent) vol=\(player.volume)")
    }

    public func playTestRingtone(ringtonePath: String?, volume: Float) {
        stop()
        isIncomingPlaying = true
        guard let url = resolveRingtoneURL(preferredPath: ringtonePath),
              let player = try? AVAudioPlayer(contentsOf: url) else {
            isIncomingPlaying = false
            return
        }
        player.delegate = self
        player.numberOfLoops = 0
        player.volume = min(max(volume, 0.0), 1.0)
        player.prepareToPlay()
        player.play()
        incomingPlayer = player
    }

    public func stop() {
        isIncomingPlaying = false
        incomingPlayer?.stop()
        incomingPlayer = nil
    }

    nonisolated public func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            if self.incomingPlayer === player {
                self.isIncomingPlaying = false
                self.incomingPlayer = nil
                self.onTestRingtoneFinished?()
            }
        }
    }

    /// Generates an outgoing/call-waiting US-style 440 + 480 Hz cadence ringback tone (2s ON / 4s OFF) via `AVAudioSourceNode`.
    public func startRingbackLooping() {
        guard !isRingbackPlaying else { return }
        stopRingback()
        isRingbackPlaying = true

        let engine = AVAudioEngine()
        let outFmt = engine.outputNode.outputFormat(forBus: 0)
        let sampleRate = outFmt.sampleRate > 0 ? outFmt.sampleRate : 48_000.0
        guard let renderFmt = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: sampleRate,
            channels: 1,
            interleaved: false
        ) else {
            isRingbackPlaying = false
            return
        }

        var sampleIndex: UInt64 = 0
        let periodSamples = UInt64(sampleRate * 6.0)
        let activeSamples = UInt64(sampleRate * 2.0)
        let fadeSamples = max(1.0, sampleRate * 0.015)
        let twoPiOverSr = (2.0 * Double.pi) / sampleRate

        let source = AVAudioSourceNode(format: renderFmt) { _, _, frameCount, audioBufferList -> OSStatus in
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)
            let n = Int(frameCount)
            guard !abl.isEmpty, let base = abl[0].mData?.assumingMemoryBound(to: Float.self) else {
                return noErr
            }

            for i in 0..<n {
                let phaseIdx = sampleIndex % periodSamples
                if phaseIdx < activeSamples {
                    let env: Double
                    if Double(phaseIdx) < fadeSamples {
                        env = Double(phaseIdx) / fadeSamples
                    } else if Double(activeSamples - phaseIdx) < fadeSamples {
                        env = Double(activeSamples - phaseIdx) / fadeSamples
                    } else {
                        env = 1.0
                    }
                    let t = Double(sampleIndex) * twoPiOverSr
                    let sample = 0.09 * env * (sin(440.0 * t) + sin(480.0 * t))
                    base[i] = Float(sample)
                } else {
                    base[i] = 0
                }
                sampleIndex &+= 1
            }

            if abl.count > 1 {
                for ch in 1..<abl.count {
                    if let chPtr = abl[ch].mData?.assumingMemoryBound(to: Float.self) {
                        chPtr.initialize(from: base, count: n)
                    }
                }
            }
            return noErr
        }

        engine.attach(source)
        engine.connect(source, to: engine.mainMixerNode, format: renderFmt)
        do {
            engine.prepare()
            try engine.start()
            ringbackEngine = engine
            ringbackSourceNode = source
        } catch {
            AppLogger.shared.w("LocalCallRing", "Failed to start AVAudioSourceNode ringback: \(error.localizedDescription)")
            engine.stop()
            isRingbackPlaying = false
        }
    }

    public func stopRingback() {
        isRingbackPlaying = false
        if let engine = ringbackEngine {
            engine.stop()
            engine.reset()
        }
        ringbackSourceNode = nil
        ringbackEngine = nil
    }

    public func playCallWaitingBeep() {
        if let url = ensureCallWaitingBeepURL(), let player = try? AVAudioPlayer(contentsOf: url) {
            player.numberOfLoops = 0
            player.volume = 0.65
            player.prepareToPlay()
            player.play()
            beepPlayer = player
        }
    }

    private func resolveRingtoneURL(preferredPath: String?) -> URL? {
        if let preferredPath, !preferredPath.isEmpty, FileManager.default.fileExists(atPath: preferredPath) {
            return URL(fileURLWithPath: preferredPath)
        }
        let candidates = [
            "/System/Library/Sounds/Glass.aiff",
            "/System/Library/Sounds/Ping.aiff",
            "/System/Library/Sounds/Submarine.aiff"
        ]
        for path in candidates where FileManager.default.fileExists(atPath: path) {
            return URL(fileURLWithPath: path)
        }
        return ensureSynthesizedToneURL()
    }

    private func ensureSynthesizedToneURL() -> URL? {
        let tempUrl = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("localcall_ring.wav")
        if FileManager.default.fileExists(atPath: tempUrl.path) {
            return tempUrl
        }
        let sampleRate = 16000
        let totalSamples = Int(Double(sampleRate) * 1.6)
        var pcm = [Int16](repeating: 0, count: totalSamples)
        for i in 0..<totalSamples {
            let t = Double(i) / Double(sampleRate)
            if t < 0.65 {
                let env = sin(Double.pi * (t / 0.65))
                let s = 0.25 * env * (sin(2.0 * Double.pi * 660.0 * t) + 0.6 * sin(2.0 * Double.pi * 880.0 * t))
                pcm[i] = Int16(max(-32767, min(32767, s * 16000.0)))
            }
        }
        writeMonoPcmWav(samples: pcm, sampleRate: sampleRate, to: tempUrl)
        return tempUrl
    }

    private func ensureCallWaitingBeepURL() -> URL? {
        let tempUrl = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("localcall_cw_beep.wav")
        if FileManager.default.fileExists(atPath: tempUrl.path) {
            return tempUrl
        }
        let sampleRate = 16000
        let totalSamples = Int(Double(sampleRate) * 0.45)
        var pcm = [Int16](repeating: 0, count: totalSamples)
        for i in 0..<totalSamples {
            let t = Double(i) / Double(sampleRate)
            if (t >= 0.0 && t < 0.12) || (t >= 0.20 && t < 0.34) {
                let s = 0.28 * sin(2.0 * Double.pi * 440.0 * t)
                pcm[i] = Int16(max(-32767, min(32767, s * 16000.0)))
            }
        }
        writeMonoPcmWav(samples: pcm, sampleRate: sampleRate, to: tempUrl)
        return tempUrl
    }

    private func writeMonoPcmWav(samples: [Int16], sampleRate: Int, to url: URL) {
        var wav = Data()
        let dataSize = UInt32(samples.count * 2)
        guard let riff = "RIFF".data(using: .ascii),
              let waveFmt = "WAVEfmt ".data(using: .ascii),
              let dataTag = "data".data(using: .ascii) else { return }

        wav.append(riff)
        wav.append(withUnsafeBytes(of: (36 + dataSize).littleEndian) { Data($0) })
        wav.append(waveFmt)
        wav.append(withUnsafeBytes(of: UInt32(16).littleEndian) { Data($0) })
        wav.append(withUnsafeBytes(of: UInt16(1).littleEndian) { Data($0) })
        wav.append(withUnsafeBytes(of: UInt16(1).littleEndian) { Data($0) })
        wav.append(withUnsafeBytes(of: UInt32(sampleRate).littleEndian) { Data($0) })
        wav.append(withUnsafeBytes(of: UInt32(sampleRate * 2).littleEndian) { Data($0) })
        wav.append(withUnsafeBytes(of: UInt16(2).littleEndian) { Data($0) })
        wav.append(withUnsafeBytes(of: UInt16(16).littleEndian) { Data($0) })
        wav.append(dataTag)
        wav.append(withUnsafeBytes(of: dataSize.littleEndian) { Data($0) })
        samples.withUnsafeBytes { wav.append(contentsOf: $0) }
        try? wav.write(to: url, options: .atomic)
    }
}

@MainActor
public final class NotificationService: NSObject, UNUserNotificationCenterDelegate {
    private static let incomingCategory = "LOCALCALL_INCOMING"
    private static let missedCategory = "LOCALCALL_MISSED"
    private static let actionAccept = "ACTION_ACCEPT"
    private static let actionDecline = "ACTION_DECLINE"
    private static let actionCallBack = "ACTION_CALLBACK"

    private let isBundledApp = Bundle.main.bundleURL.pathExtension == "app"

    public var onAcceptAction: (() -> Void)?
    public var onDeclineAction: (() -> Void)?
    public var onCallBackAction: ((String, String, String, UInt16) -> Void)?

    public override init() {
        super.init()
        configureCategoriesIfBundled()
    }

    public func requestAuthorization(completion: @escaping (Bool) -> Void) {
        guard isBundledApp else {
            completion(false)
            return
        }
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { granted, _ in
            DispatchQueue.main.async {
                completion(granted)
            }
        }
    }

    public func checkAuthorizationStatus(completion: @escaping (UNAuthorizationStatus) -> Void) {
        guard isBundledApp else {
            completion(.notDetermined)
            return
        }
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            DispatchQueue.main.async {
                completion(settings.authorizationStatus)
            }
        }
    }

    public func postIncomingCallNotification(callId: String, peerName: String, peerUuid: String) {
        guard isBundledApp else { return }
        let content = UNMutableNotificationContent()
        content.title = peerName
        content.body = "\(AppConstants.appName) Audio • Incoming call"
        content.categoryIdentifier = Self.incomingCategory
        content.userInfo = ["callId": callId, "uuid": peerUuid, "name": peerName]
        content.interruptionLevel = .timeSensitive

        let req = UNNotificationRequest(
            identifier: "incoming-\(callId)",
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(req)
    }

    public func clearIncomingCallNotification(callId: String? = nil) {
        guard isBundledApp else { return }
        let center = UNUserNotificationCenter.current()
        if let callId {
            center.removeDeliveredNotifications(withIdentifiers: ["incoming-\(callId)"])
            center.removePendingNotificationRequests(withIdentifiers: ["incoming-\(callId)"])
        } else {
            center.getDeliveredNotifications { delivered in
                let ids = delivered.map(\.request.identifier).filter { $0.hasPrefix("incoming-") }
                DispatchQueue.main.async {
                    UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ids)
                }
            }
        }
    }

    public func postMissedCallNotification(peerUuid: String, peerName: String, peerIp: String, peerPort: UInt16, whileBusy: Bool = false) {
        guard isBundledApp else { return }
        let content = UNMutableNotificationContent()
        content.title = whileBusy ? "Missed call while busy" : "Missed call"
        content.body = "\(peerName) tried to call you on \(AppConstants.appName)"
        content.categoryIdentifier = Self.missedCategory
        content.sound = .default
        content.userInfo = [
            "uuid": peerUuid,
            "name": peerName,
            "ip": peerIp,
            "port": Int(peerPort)
        ]

        let req = UNNotificationRequest(
            identifier: "missed-\(UUID().uuidString)",
            content: content,
            trigger: nil
        )
        UNUserNotificationCenter.current().add(req)
    }

    private func configureCategoriesIfBundled() {
        guard isBundledApp else { return }
        let center = UNUserNotificationCenter.current()
        center.delegate = self

        let accept = UNNotificationAction(
            identifier: Self.actionAccept,
            title: "Accept",
            options: [.foreground]
        )
        let decline = UNNotificationAction(
            identifier: Self.actionDecline,
            title: "Decline",
            options: [.destructive]
        )
        let callBack = UNNotificationAction(
            identifier: Self.actionCallBack,
            title: "Call Back",
            options: [.foreground]
        )

        let incomingCat = UNNotificationCategory(
            identifier: Self.incomingCategory,
            actions: [accept, decline],
            intentIdentifiers: [],
            options: []
        )
        let missedCat = UNNotificationCategory(
            identifier: Self.missedCategory,
            actions: [callBack],
            intentIdentifiers: [],
            options: []
        )
        center.setNotificationCategories([incomingCat, missedCat])
    }

    public nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .list])
    }

    public nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let userInfo = response.notification.request.content.userInfo
        let actionId = response.actionIdentifier
        Task { @MainActor in
            switch actionId {
            case Self.actionAccept:
                self.onAcceptAction?()
            case Self.actionDecline:
                self.onDeclineAction?()
            case Self.actionCallBack, UNNotificationDefaultActionIdentifier:
                if response.notification.request.content.categoryIdentifier == Self.missedCategory {
                    let uuid = (userInfo["uuid"] as? String) ?? ""
                    let name = (userInfo["name"] as? String) ?? "Peer"
                    let ip = (userInfo["ip"] as? String) ?? ""
                    let port = UInt16((userInfo["port"] as? Int) ?? Int(AppConstants.tcpSignalingPort))
                    if !ip.isEmpty || !uuid.isEmpty {
                        self.onCallBackAction?(uuid, name, ip, port)
                    }
                }
            default:
                break
            }
        }
        completionHandler()
    }
}
