import AppKit
import COpusCtl
import Foundation
import os

/// Thread-safe diagnostic logger writing to Unified Logging (`os.Logger`) and rolling files in `~/Library/Logs/LocalCall/`.
/// Also installs ObjC uncaught exception and POSIX fatal signal handlers (SIGSEGV, SIGABRT, SIGILL, SIGBUS).
public final class AppLogger: @unchecked Sendable {
    public static let shared = AppLogger()

    public enum Level: String {
        case info = "I"
        case warn = "W"
        case error = "E"
    }

    private static let maxLogBytes: UInt64 = 1_000_000
    private static let maxRingLines = 250
    private static let maxPopupLines = 100

    private let lock = NSLock()
    private let ioQueue = DispatchQueue(label: "com.localcall.mac.logger", qos: .utility)
    private let osLogger = Logger(subsystem: AppConstants.bundleIdentifier, category: "LocalCall")
    private let popupOsLogger = Logger(subsystem: AppConstants.bundleIdentifier, category: "LocalCallPopup")
    private let formatter: ISO8601DateFormatter

    private let logsDir: URL
    private let currentLogURL: URL
    private let archiveLogURL: URL
    private let crashLogURL: URL

    private var ringLines: [String] = []
    private var popupLines: [String] = []
    private var crashHandlersInstalled = false

    private init() {
        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        self.formatter = iso

        let libraryLogs = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        let dir = libraryLogs.appendingPathComponent("Logs", isDirectory: true)
            .appendingPathComponent(AppConstants.storageDirectoryName, isDirectory: true)
        self.logsDir = dir
        self.currentLogURL = dir.appendingPathComponent("localcall.log")
        self.archiveLogURL = dir.appendingPathComponent("localcall.1.log")
        self.crashLogURL = dir.appendingPathComponent("crash.log")

        ioQueue.async { [dir, currentLogURL] in
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            if !FileManager.default.fileExists(atPath: currentLogURL.path) {
                FileManager.default.createFile(atPath: currentLogURL.path, contents: nil)
            }
        }
    }

    public func logsDirectoryURL() -> URL {
        logsDir
    }

    public func primaryLogFileURL() -> URL {
        currentLogURL
    }

    public func installCrashHandlers() {
        lock.lock()
        guard !crashHandlersInstalled else {
            lock.unlock()
            return
        }
        crashHandlersInstalled = true
        lock.unlock()

        try? FileManager.default.createDirectory(at: logsDir, withIntermediateDirectories: true)

        let crashPath = crashLogURL.path
        crashPath.withCString { cPath in
            lc_install_signal_handlers(cPath)
        }

        NSSetUncaughtExceptionHandler { exception in
            let symbols = exception.callStackSymbols.joined(separator: "\n")
            let entry = """
            \n=== UNCAUGHT NSException ===
            Date: \(ISO8601DateFormatter().string(from: Date()))
            Name: \(exception.name.rawValue)
            Reason: \(exception.reason ?? "Unknown")
            Stack:
            \(symbols)
            === END NSException ===\n
            """
            AppLogger.shared.writeCrashSync(entry)
        }

        i("LocalCallBoot", "Initialized logger & crash handlers (logs=\(logsDir.path))")
    }

    public func i(_ tag: String, _ message: String) {
        log(level: .info, tag: tag, message: message)
    }

    public func w(_ tag: String, _ message: String) {
        log(level: .warn, tag: tag, message: message)
    }

    public func e(_ tag: String, _ message: String) {
        log(level: .error, tag: tag, message: message)
    }

    public func popup(_ message: String, isError: Bool = false) {
        let level: Level = isError ? .error : .info
        let stamp = formatter.string(from: Date())
        let line = "\(stamp) \(level.rawValue)/LocalCallPopup: \(message)"
        if isError {
            popupOsLogger.error("[LocalCallPopup] \(message, privacy: .public)")
        } else {
            popupOsLogger.info("[LocalCallPopup] \(message, privacy: .public)")
        }
        lock.lock()
        popupLines.append(line)
        if popupLines.count > Self.maxPopupLines {
            popupLines.removeFirst(popupLines.count - Self.maxPopupLines)
        }
        ringLines.append(line)
        if ringLines.count > Self.maxRingLines {
            ringLines.removeFirst(ringLines.count - Self.maxRingLines)
        }
        lock.unlock()
        ioQueue.async { [weak self] in
            self?.appendLineToRollingFile(line + "\n")
        }
    }

    public func popupLinesSnapshot() -> [String] {
        lock.lock()
        let copy = popupLines
        lock.unlock()
        return copy
    }

    public func log(level: Level, tag: String, message: String) {
        let stamp = formatter.string(from: Date())
        let line = "\(stamp) \(level.rawValue)/\(tag): \(message)"

        switch level {
        case .info:
            osLogger.info("[\(tag, privacy: .public)] \(message, privacy: .public)")
        case .warn:
            osLogger.warning("[\(tag, privacy: .public)] \(message, privacy: .public)")
        case .error:
            osLogger.error("[\(tag, privacy: .public)] \(message, privacy: .public)")
        }

        lock.lock()
        ringLines.append(line)
        if ringLines.count > Self.maxRingLines {
            ringLines.removeFirst(ringLines.count - Self.maxRingLines)
        }
        lock.unlock()

        ioQueue.async { [weak self] in
            self?.appendLineToRollingFile(line + "\n")
        }
    }

    public func recentLinesSnapshot() -> [String] {
        lock.lock()
        let copy = ringLines
        lock.unlock()
        return copy
    }

    public func exportCombinedLogsURL() -> URL {
        try? FileManager.default.createDirectory(at: logsDir, withIntermediateDirectories: true)
        let exportURL = logsDir.appendingPathComponent("HomeLine-diagnostics-\(Int(Date().timeIntervalSince1970)).log")
        var combined = "=== HomeLine Diagnostics Log ===\nGenerated: \(Date())\n\n"
        ioQueue.sync {
            if let old = try? String(contentsOf: archiveLogURL, encoding: .utf8), !old.isEmpty {
                combined += "--- Archived Log ---\n" + old + "\n"
            }
            if let cur = try? String(contentsOf: currentLogURL, encoding: .utf8), !cur.isEmpty {
                combined += "--- Current Log ---\n" + cur + "\n"
            }
            if let crash = try? String(contentsOf: crashLogURL, encoding: .utf8), !crash.isEmpty {
                combined += "--- Crash Reports ---\n" + crash + "\n"
            }
        }
        let popupSnapshot = popupLinesSnapshot()
        if !popupSnapshot.isEmpty {
            combined += "\n--- Last 100 LocalCallPopup Logs ---\n" + popupSnapshot.joined(separator: "\n") + "\n"
        }
        if combined.isEmpty {
            combined = recentLinesSnapshot().joined(separator: "\n")
        }
        try? combined.write(to: exportURL, atomically: true, encoding: .utf8)
        return exportURL
    }

    @MainActor
    public func revealLogsInFinder() {
        try? FileManager.default.createDirectory(at: logsDir, withIntermediateDirectories: true)
        if FileManager.default.fileExists(atPath: currentLogURL.path) {
            NSWorkspace.shared.activateFileViewerSelecting([currentLogURL])
        } else {
            NSWorkspace.shared.open(logsDir)
        }
    }

    private func writeCrashSync(_ text: String) {
        try? FileManager.default.createDirectory(at: logsDir, withIntermediateDirectories: true)
        guard let data = text.data(using: .utf8) else { return }
        if !FileManager.default.fileExists(atPath: crashLogURL.path) {
            FileManager.default.createFile(atPath: crashLogURL.path, contents: data)
            return
        }
        if let handle = try? FileHandle(forWritingTo: crashLogURL) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            _ = try? handle.write(contentsOf: data)
        }
    }

    private func appendLineToRollingFile(_ text: String) {
        guard let data = text.data(using: .utf8) else { return }
        if !FileManager.default.fileExists(atPath: logsDir.path) {
            try? FileManager.default.createDirectory(at: logsDir, withIntermediateDirectories: true)
        }
        if let attrs = try? FileManager.default.attributesOfItem(atPath: currentLogURL.path),
           let size = (attrs[.size] as? NSNumber)?.uint64Value,
           size >= Self.maxLogBytes {
            try? FileManager.default.removeItem(at: archiveLogURL)
            try? FileManager.default.moveItem(at: currentLogURL, to: archiveLogURL)
            FileManager.default.createFile(atPath: currentLogURL.path, contents: nil)
        }
        if !FileManager.default.fileExists(atPath: currentLogURL.path) {
            FileManager.default.createFile(atPath: currentLogURL.path, contents: data)
            return
        }
        if let handle = try? FileHandle(forWritingTo: currentLogURL) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            _ = try? handle.write(contentsOf: data)
        }
    }
}
