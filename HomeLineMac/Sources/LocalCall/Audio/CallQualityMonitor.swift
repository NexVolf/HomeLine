import Foundation
import os

/// 5-second EMA of loss & jitter with 3-second sustained hysteresis before label changes.
/// Thread-safe via `os_unfair_lock_s`.
public final class CallQualityMonitor {
    private let emaWindowSeconds: Float
    private let hysteresisSeconds: TimeInterval

    private var lock = os_unfair_lock_s()
    private var emaInitialized = false
    private var lastUpdateTime: TimeInterval = 0

    private var _emaLossPercent: Float = 0
    private var _emaJitterMs: Float = 0
    private var _displayedQuality: CallQuality = .good

    private var pendingQuality: CallQuality?
    private var pendingSince: TimeInterval = 0

    public var emaLossPercent: Float {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        return _emaLossPercent
    }

    public var emaJitterMs: Float {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        return _emaJitterMs
    }

    public var displayedQuality: CallQuality {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        return _displayedQuality
    }

    public init(emaWindowSeconds: Float = 5.0, hysteresisSeconds: TimeInterval = 3.0) {
        self.emaWindowSeconds = emaWindowSeconds
        self.hysteresisSeconds = hysteresisSeconds
    }

    public func reset() {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        emaInitialized = false
        lastUpdateTime = 0
        _emaLossPercent = 0
        _emaJitterMs = 0
        _displayedQuality = .good
        pendingQuality = nil
        pendingSince = 0
    }

    public func update(lossPercent: Float, jitterMs: Float, nowSeconds: TimeInterval) -> CallQuality {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }

        let clampedLoss = min(max(lossPercent, 0), 100)
        let clampedJitter = max(jitterMs, 0)

        if !emaInitialized {
            emaInitialized = true
            lastUpdateTime = nowSeconds
            _emaLossPercent = clampedLoss
            _emaJitterMs = clampedJitter
        } else {
            let dt = Float(min(max(nowSeconds - lastUpdateTime, 0.1), 5.0))
            lastUpdateTime = nowSeconds
            let alpha = min(max(dt / emaWindowSeconds, 0.05), 1.0)
            _emaLossPercent += alpha * (clampedLoss - _emaLossPercent)
            _emaJitterMs += alpha * (clampedJitter - _emaJitterMs)
        }

        let rawLabel = Self.classify(lossPercent: _emaLossPercent, jitterMs: _emaJitterMs)
        if rawLabel == _displayedQuality {
            pendingQuality = nil
        } else if pendingQuality != rawLabel {
            pendingQuality = rawLabel
            pendingSince = nowSeconds
        } else if nowSeconds - pendingSince >= hysteresisSeconds {
            _displayedQuality = rawLabel
            pendingQuality = nil
        }

        return _displayedQuality
    }

    public static func classify(lossPercent: Float, jitterMs: Float) -> CallQuality {
        if lossPercent > 10.0 || jitterMs > 90.0 {
            return .poor
        }
        if lossPercent >= 3.0 || jitterMs > 45.0 {
            return .fair
        }
        return .good
    }
}

/// Adapts sender bitrate (24k -> 16k -> 12k -> 8k) and frame size (20 -> 40 -> 60 ms).
/// Fast step-down after 1 bad report, slow step-up after 10 good reports.
/// Thread-safe via `os_unfair_lock_s`.
public final class BitrateAdaptationLadder {
    public struct Step: Equatable {
        public let bitrateKbps: Int
        public let frameMs: Int

        public init(bitrateKbps: Int, frameMs: Int) {
            self.bitrateKbps = bitrateKbps
            self.frameMs = frameMs
        }
    }

    private let steps: [Step]
    private var lock = os_unfair_lock_s()
    private var stepIndex = 0
    private var goodStreak = 0
    private var _lastLossPercent: Int = 0

    public var currentStep: Step {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        return steps[stepIndex]
    }

    public var shouldEnableRedLite: Bool {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        return _lastLossPercent > 5
    }

    public var lastLossPercent: Int {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        return _lastLossPercent
    }

    public init(isOpus: Bool) {
        if isOpus {
            steps = [
                Step(bitrateKbps: 24, frameMs: 20),
                Step(bitrateKbps: 16, frameMs: 20),
                Step(bitrateKbps: 12, frameMs: 20),
                Step(bitrateKbps: 8, frameMs: 20),
                Step(bitrateKbps: 8, frameMs: 40),
                Step(bitrateKbps: 8, frameMs: 60)
            ]
        } else {
            steps = [
                Step(bitrateKbps: 256, frameMs: 20),
                Step(bitrateKbps: 256, frameMs: 40),
                Step(bitrateKbps: 256, frameMs: 60)
            ]
        }
    }

    public func reset() {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        stepIndex = 0
        goodStreak = 0
        _lastLossPercent = 0
    }

    @discardableResult
    public func onReceiverReport(lossPercent: Int, jitterMs: Int) -> Step {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }

        _lastLossPercent = min(max(lossPercent, 0), 100)
        let isBad = _lastLossPercent >= 5 || jitterMs >= 45
        let isGood = _lastLossPercent < 2 && jitterMs < 25

        if isBad {
            goodStreak = 0
            if stepIndex < steps.count - 1 {
                stepIndex += 1
            }
        } else if isGood {
            goodStreak += 1
            if goodStreak >= 10 {
                goodStreak = 0
                if stepIndex > 0 {
                    stepIndex -= 1
                }
            }
        } else {
            goodStreak = 0
        }
        return steps[stepIndex]
    }
}
