import AppKit
import AVFoundation
import Foundation

/// Mixes 16 kHz mono local capture and remote playout Int16 PCM streams into M4A AAC
/// (with automatic WAV fallback if AAC creation fails) using a serial background queue.
public final class CallRecorder: @unchecked Sendable {
    private static let tag = "LocalCallRec"
    private static let sampleRate: Double = 16_000
    private static let frameSamples = 320
    private static let capacitySamples = 32_000

    private let lock = NSLock()
    private let writerQueue = DispatchQueue(label: "com.localcall.mac.recorder", qos: .utility)

    private var running = false
    private var startedAt = Date()
    private var samplesWritten: Int64 = 0
    private var timer: DispatchSourceTimer?
    private var outputURL: URL?
    private var audioFile: AVAudioFile?
    private var pcmFormat: AVAudioFormat?
    private var writeBuffer: AVAudioPCMBuffer?

    private var localRing = Int16Ring(capacity: capacitySamples)
    private var remoteRing = Int16Ring(capacity: capacitySamples)
    private var localScratch = [Int16](repeating: 0, count: frameSamples)
    private var remoteScratch = [Int16](repeating: 0, count: frameSamples)

    public init() {}

    public var isRecording: Bool {
        lock.lock()
        defer { lock.unlock() }
        return running
    }

    public var elapsedSeconds: Int {
        lock.lock()
        let active = running
        let written = samplesWritten
        let start = startedAt
        lock.unlock()
        guard active else { return 0 }
        let bySamples = Int(written / Int64(Self.sampleRate))
        let byClock = max(0, Int(Date().timeIntervalSince(start)))
        return max(bySamples, byClock)
    }

    public func start(peerName: String, directory: URL) -> URL? {
        lock.lock()
        if running {
            let cur = outputURL
            lock.unlock()
            return cur
        }
        running = true
        samplesWritten = 0
        startedAt = Date()
        localRing.clear()
        remoteRing.clear()
        lock.unlock()

        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)

        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "_-"))
        let sanitized = peerName.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" }
        let safePeer = String(sanitized).trimmingCharacters(in: CharacterSet(charactersIn: "_")).prefix(28)
        let baseName = safePeer.isEmpty ? "Call" : String(safePeer)
        let df = DateFormatter()
        df.dateFormat = "yyyyMMdd_HHmmss"
        let stamp = df.string(from: Date())

        let m4aURL = directory.appendingPathComponent("HomeLine_\(baseName)_\(stamp).m4a")
        let wavURL = directory.appendingPathComponent("HomeLine_\(baseName)_\(stamp).wav")

        guard let procFmt = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: Self.sampleRate,
            channels: 1,
            interleaved: false
        ),
        let buffer = AVAudioPCMBuffer(pcmFormat: procFmt, frameCapacity: AVAudioFrameCount(Self.frameSamples)) else {
            lock.lock()
            running = false
            lock.unlock()
            return nil
        }

        var chosenURL: URL?
        var createdFile: AVAudioFile?

        let aacSettings: [String: Any] = [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: Self.sampleRate,
            AVNumberOfChannelsKey: 1,
            AVEncoderBitRateKey: 32_000
        ]
        if let aacFile = try? AVAudioFile(
            forWriting: m4aURL,
            settings: aacSettings,
            commonFormat: .pcmFormatFloat32,
            interleaved: false
        ) {
            createdFile = aacFile
            chosenURL = m4aURL
        } else if let wavFile = try? AVAudioFile(
            forWriting: wavURL,
            settings: procFmt.settings,
            commonFormat: .pcmFormatFloat32,
            interleaved: false
        ) {
            try? FileManager.default.removeItem(at: m4aURL)
            createdFile = wavFile
            chosenURL = wavURL
        }

        guard let targetURL = chosenURL, let targetFile = createdFile else {
            lock.lock()
            running = false
            lock.unlock()
            AppLogger.shared.w(Self.tag, "Could not create AVAudioFile for recording")
            return nil
        }

        writerQueue.sync {
            self.outputURL = targetURL
            self.audioFile = targetFile
            self.pcmFormat = procFmt
            self.writeBuffer = buffer

            let t = DispatchSource.makeTimerSource(queue: self.writerQueue)
            t.schedule(deadline: .now() + .milliseconds(20), repeating: .milliseconds(20), leeway: .milliseconds(4))
            t.setEventHandler { [weak self] in
                self?.mixAndWriteTick()
            }
            self.timer = t
            t.resume()
        }

        AppLogger.shared.i(Self.tag, "Started recording -> \(targetURL.lastPathComponent)")
        return targetURL
    }

    public func pushLocal(samples: UnsafePointer<Int16>, count: Int) {
        guard count > 0 else { return }
        lock.lock()
        if running {
            localRing.push(samples, count: count)
        }
        lock.unlock()
    }

    public func pushRemote(samples: UnsafePointer<Int16>, count: Int) {
        guard count > 0 else { return }
        lock.lock()
        if running {
            remoteRing.push(samples, count: count)
        }
        lock.unlock()
    }

    @discardableResult
    public func stop() -> SavedRecordingItem? {
        lock.lock()
        let wasRunning = running
        running = false
        lock.unlock()
        guard wasRunning else { return nil }

        var finalizedURL: URL?
        var writtenCount: Int64 = 0
        var startDate = Date()

        writerQueue.sync {
            self.timer?.cancel()
            self.timer = nil
            self.flushRemainingQueuedFrames()
            self.audioFile = nil
            finalizedURL = self.outputURL
            self.outputURL = nil
            self.writeBuffer = nil
            self.pcmFormat = nil
        }

        lock.lock()
        writtenCount = samplesWritten
        startDate = startedAt
        localRing.clear()
        remoteRing.clear()
        lock.unlock()

        guard let url = finalizedURL else { return nil }
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = (attrs[.size] as? NSNumber)?.int64Value,
              size > 128 else {
            try? FileManager.default.removeItem(at: url)
            return nil
        }

        let dur = max(Int(writtenCount / Int64(Self.sampleRate)), Int(Date().timeIntervalSince(startDate)))
        AppLogger.shared.i(Self.tag, "Saved recording \(url.lastPathComponent) (\(dur)s, \(size)B)")
        return Self.makeItem(url: url, durationOverride: dur)
    }

    private func mixAndWriteTick() {
        lock.lock()
        let isStillRunning = running
        let gotL = localRing.pop(into: &localScratch, maxCount: Self.frameSamples)
        let gotR = remoteRing.pop(into: &remoteScratch, maxCount: Self.frameSamples)
        lock.unlock()

        guard isStillRunning else { return }
        writeMixedFrame(gotL: gotL, gotR: gotR)
    }

    private func flushRemainingQueuedFrames() {
        var safety = 0
        while safety < 64 {
            safety += 1
            lock.lock()
            let gotL = localRing.pop(into: &localScratch, maxCount: Self.frameSamples)
            let gotR = remoteRing.pop(into: &remoteScratch, maxCount: Self.frameSamples)
            lock.unlock()
            if gotL == 0 && gotR == 0 { break }
            writeMixedFrame(gotL: gotL, gotR: gotR)
        }
    }

    private func writeMixedFrame(gotL: Int, gotR: Int) {
        guard let file = audioFile,
              let buf = writeBuffer,
              let floatPtr = buf.floatChannelData?[0] else { return }

        let count = min(max(max(gotL, gotR), Self.frameSamples), Int(buf.frameCapacity))
        let scale: Float = 1.0 / 32768.0

        for i in 0..<count {
            let l = i < gotL ? Int32(localScratch[i]) : 0
            let r = i < gotR ? Int32(remoteScratch[i]) : 0
            let clamped = min(max(l + r, -32768), 32767)
            floatPtr[i] = Float(clamped) * scale
        }
        buf.frameLength = AVAudioFrameCount(count)
        do {
            try file.write(from: buf)
            lock.lock()
            samplesWritten += Int64(count)
            lock.unlock()
        } catch {
            AppLogger.shared.w(Self.tag, "Recording write error: \(error.localizedDescription)")
        }
    }

    // MARK: - Recording File Management

    public static func listRecordings(in directory: URL) -> [SavedRecordingItem] {
        guard let urls = try? FileManager.default.contentsOfDirectory(
            at: directory,
            includingPropertiesForKeys: [.contentModificationDateKey, .fileSizeKey],
            options: [.skipsHiddenFiles]
        ) else {
            return []
        }

        let validExts = Set(["m4a", "wav", "caf", "mp4"])
        return urls
            .filter { validExts.contains($0.pathExtension.lowercased()) }
            .sorted { a, b in
                let da = (try? a.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                let db = (try? b.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                return da > db
            }
            .map { makeItem(url: $0) }
    }

    public static func renameRecording(at url: URL, to newName: String) -> URL? {
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: " ._()-"))
        let cleaned = String(newName.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" })
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .prefix(48)
        guard !cleaned.isEmpty else { return nil }
        let ext = url.pathExtension
        let target = url.deletingLastPathComponent().appendingPathComponent("\(cleaned).\(ext)")
        if target == url { return url }
        guard !FileManager.default.fileExists(atPath: target.path) else { return nil }
        do {
            try FileManager.default.moveItem(at: url, to: target)
            return target
        } catch {
            return nil
        }
    }

    public static func deleteRecording(at url: URL) -> Bool {
        do {
            try FileManager.default.removeItem(at: url)
            return true
        } catch {
            return false
        }
    }

    public static func revealInFinder(url: URL) {
        NSWorkspace.shared.activateFileViewerSelecting([url])
    }

    private static func makeItem(url: URL, durationOverride: Int? = nil) -> SavedRecordingItem {
        let vals = try? url.resourceValues(forKeys: [.contentModificationDateKey, .fileSizeKey])
        let date = vals?.contentModificationDate ?? Date()
        let size = Int64(vals?.fileSize ?? 0)
        let dur: Int
        if let durationOverride {
            dur = durationOverride
        } else if let file = try? AVAudioFile(forReading: url), file.processingFormat.sampleRate > 0 {
            dur = max(0, Int(Double(file.length) / file.processingFormat.sampleRate))
        } else {
            dur = 0
        }
        return SavedRecordingItem(
            fileName: url.lastPathComponent,
            url: url,
            displayName: url.deletingPathExtension().lastPathComponent,
            createdAt: date,
            durationSeconds: dur,
            sizeBytes: size
        )
    }

    private final class Int16Ring {
        private var storage: [Int16]
        private var head = 0
        private var tail = 0
        private(set) var count = 0
        private let capacity: Int

        init(capacity: Int) {
            self.capacity = capacity
            self.storage = [Int16](repeating: 0, count: capacity)
        }

        func clear() {
            head = 0
            tail = 0
            count = 0
        }

        func push(_ src: UnsafePointer<Int16>, count n: Int) {
            for i in 0..<n {
                if count == capacity {
                    head = (head + 1) % capacity
                    count -= 1
                }
                storage[tail] = src[i]
                tail = (tail + 1) % capacity
                count += 1
            }
        }

        func pop(into dst: inout [Int16], maxCount: Int) -> Int {
            let n = min(count, min(maxCount, dst.count))
            for i in 0..<n {
                dst[i] = storage[head]
                head = (head + 1) % capacity
            }
            count -= n
            return n
        }
    }
}
