import Foundation
import os

public struct AudioQualitySnapshot: Equatable {
    public let quality: CallQuality
    public let packetLossPercent: Float
    public let jitterMs: Float
    public let highestSeqReceived: UInt32
    public let targetDepthMs: Int

    public init(
        quality: CallQuality = .good,
        packetLossPercent: Float = 0,
        jitterMs: Float = 0,
        highestSeqReceived: UInt32 = 0,
        targetDepthMs: Int = 60
    ) {
        self.quality = quality
        self.packetLossPercent = packetLossPercent
        self.jitterMs = jitterMs
        self.highestSeqReceived = highestSeqReceived
        self.targetDepthMs = targetDepthMs
    }
}

/// Fixed-allocation adaptive jitter buffer (60-200 ms) holding encoded Opus or PCM16 payloads,
/// supporting Opus In-Band FEC lookahead peeking (`seq + 1`), RED-lite recovery (`seq - 1`),
/// and smooth frame-duration adaptation across 20/40/60 ms frames.
public final class AdaptiveJitterBuffer {
    public static let sampleRate: Double = 16_000
    public static let sampleRateInt: Int = 16_000
    public static let frameDurationMs: Int = 20
    public static let frameSamples: Int = 320
    public static let frameBytes: Int = 640
    public static let bytesPerMs: Int = 32
    public static let maxPcmFrameSamples: Int = 960 // 60 ms
    public static let maxPcmFrameBytes: Int = 1920 // 60 ms PCM16

    public static let v1HeaderBytes: Int = 4
    public static let v1PacketBytes: Int = v1HeaderBytes + frameBytes // 644 bytes

    public static let v2VersionByte: UInt8 = 0x02
    public static let v2HeaderBytes: Int = 8
    public static let codecPcm16: UInt8 = 0x00
    public static let codecOpus: UInt8 = 0x01
    public static let rrPacketByte: UInt8 = 0x52 // 'R'
    public static let rrPacketBytes: Int = 8

    // Keep legacy aliases used in v1 unit tests
    public static let headerBytes: Int = v1HeaderBytes
    public static let packetBytes: Int = v1PacketBytes

    public static let minTargetDepthMs: Int = 60
    public static let maxTargetDepthMs: Int = 200
    private static let maxBufferHoldMs: Int = 320

    private static let slotCount = 64
    private static let slotMask = slotCount - 1

    public struct PoppedSlot {
        public var present: Bool = false
        public var codecByte: UInt8 = codecPcm16
        public var length: Int = 0
        public var frameDurationMs: Int = AdaptiveJitterBuffer.frameDurationMs
        public var nextOpusPresent: Bool = false
        public var nextOpusLength: Int = 0

        public init() {}
    }

    private var lock = os_unfair_lock_s()
    private var slots: [[UInt8]]
    private var slotLengths: [Int]
    private var slotSeq: [Int64]
    private var slotCodec: [UInt8]
    private var slotDurationMs: [Int]
    private var slotValid: [Bool]

    private var initialized = false
    private var primed = false
    private var nextPlaySeq: UInt32 = 0
    private var highestSeq: UInt32 = 0

    private var targetDepthMs = minTargetDepthMs
    private var smoothedJitterMs: Float = 0
    private var lastArrivalMs: Int64 = -1
    private var lastFrameDurationMs: Int = AdaptiveJitterBuffer.frameDurationMs
    private var stableReportsInRow = 0

    private var windowReceived = 0
    private var windowLost = 0
    private var lastLossPercent: Float = 0

    public init() {
        self.slots = (0..<Self.slotCount).map { _ in [UInt8](repeating: 0, count: Self.maxPcmFrameBytes) }
        self.slotLengths = [Int](repeating: 0, count: Self.slotCount)
        self.slotSeq = [Int64](repeating: -1, count: Self.slotCount)
        self.slotCodec = [UInt8](repeating: Self.codecPcm16, count: Self.slotCount)
        self.slotDurationMs = [Int](repeating: Self.frameDurationMs, count: Self.slotCount)
        self.slotValid = [Bool](repeating: false, count: Self.slotCount)
    }

    public func reset() {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        for i in 0..<Self.slotCount {
            slotSeq[i] = -1
            slotLengths[i] = 0
            slotCodec[i] = Self.codecPcm16
            slotDurationMs[i] = Self.frameDurationMs
            slotValid[i] = false
        }
        initialized = false
        primed = false
        nextPlaySeq = 0
        highestSeq = 0
        targetDepthMs = Self.minTargetDepthMs
        smoothedJitterMs = 0
        lastArrivalMs = -1
        lastFrameDurationMs = Self.frameDurationMs
        stableReportsInRow = 0
        windowReceived = 0
        windowLost = 0
        lastLossPercent = 0
    }

    public func push(
        seq: UInt32,
        payloadPointer: UnsafePointer<UInt8>,
        length: Int,
        arrivalMs: Int64,
        isRedundancy: Bool = false
    ) {
        let inferredDur = min(max(length / Self.bytesPerMs, Self.frameDurationMs), 60)
        pushPacket(
            seq: seq,
            codecByte: Self.codecPcm16,
            payloadPointer: payloadPointer,
            length: length,
            frameDurationMs: inferredDur,
            arrivalMs: arrivalMs,
            isRedundancy: isRedundancy
        )
    }

    public func push(seq: UInt32, data: [UInt8], offset: Int, length: Int, arrivalMs: Int64, isRedundancy: Bool = false) {
        let inferredDur = min(max(length / Self.bytesPerMs, Self.frameDurationMs), 60)
        pushPacket(
            seq: seq,
            codecByte: Self.codecPcm16,
            data: data,
            offset: offset,
            length: length,
            frameDurationMs: inferredDur,
            arrivalMs: arrivalMs,
            isRedundancy: isRedundancy
        )
    }

    public func pushPacket(
        seq: UInt32,
        codecByte: UInt8,
        data: [UInt8],
        offset: Int,
        length: Int,
        frameDurationMs: Int,
        arrivalMs: Int64,
        isRedundancy: Bool = false
    ) {
        guard offset >= 0, length > 0, offset + length <= data.count else { return }
        data.withUnsafeBufferPointer { buf in
            guard let base = buf.baseAddress else { return }
            pushPacket(
                seq: seq,
                codecByte: codecByte,
                payloadPointer: base.advanced(by: offset),
                length: length,
                frameDurationMs: frameDurationMs,
                arrivalMs: arrivalMs,
                isRedundancy: isRedundancy
            )
        }
    }

    public func pushPacket(
        seq: UInt32,
        codecByte: UInt8,
        payloadPointer: UnsafePointer<UInt8>,
        length: Int,
        frameDurationMs: Int,
        arrivalMs: Int64,
        isRedundancy: Bool = false
    ) {
        guard length > 0, length <= Self.maxPcmFrameBytes else { return }
        let safeDur = min(max(frameDurationMs, Self.frameDurationMs), 60)

        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }

        if !isRedundancy {
            if lastArrivalMs >= 0 {
                let arrivalDelta = arrivalMs - lastArrivalMs
                let transitDelta = Float(abs(arrivalDelta - Int64(lastFrameDurationMs)))
                smoothedJitterMs += (transitDelta - smoothedJitterMs) / 16.0
                updateTargetDepthLocked()
            }
            lastArrivalMs = arrivalMs
            lastFrameDurationMs = safeDur
        }

        if !initialized {
            if isRedundancy { return }
            initialized = true
            nextPlaySeq = seq
            highestSeq = seq
        } else {
            let signedDiffFromPlay = Int32(bitPattern: seq &- nextPlaySeq)
            if signedDiffFromPlay < 0 { return }

            let signedDiffFromHigh = Int32(bitPattern: seq &- highestSeq)
            if signedDiffFromHigh > 0 {
                if signedDiffFromHigh > Int32(Self.slotCount) {
                    for i in 0..<Self.slotCount { slotValid[i] = false }
                    nextPlaySeq = seq
                    primed = false
                }
                highestSeq = seq
            }
        }

        let idx = Int(seq) & Self.slotMask
        if isRedundancy && slotValid[idx] && slotSeq[idx] == Int64(seq) {
            return
        }

        slots[idx].withUnsafeMutableBufferPointer { dst in
            if let base = dst.baseAddress {
                base.initialize(from: payloadPointer, count: length)
            }
        }
        slotLengths[idx] = length
        slotSeq[idx] = Int64(seq)
        slotCodec[idx] = codecByte
        slotDurationMs[idx] = safeDur
        slotValid[idx] = true
        if !isRedundancy {
            windowReceived += 1
        }

        if !primed && bufferedDurationMsLocked() >= targetDepthMs {
            primed = true
        }
    }

    public func isSlotMissingOrFuture(seq: UInt32) -> Bool {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        guard initialized else { return false }
        let diff = Int32(bitPattern: seq &- nextPlaySeq)
        guard diff >= 0 else { return false }
        let idx = Int(seq) & Self.slotMask
        return !(slotValid[idx] && slotSeq[idx] == Int64(seq))
    }

    /// Pops next sequential slot into `outData` and optionally peeks `seq + 1` Opus bytes
    /// into `outNextOpus` so caller can run Opus In-Band FEC when `meta.present == false`.
    public func popPacket(
        outData: UnsafeMutablePointer<UInt8>,
        maxOutLen: Int,
        outNextOpus: UnsafeMutablePointer<UInt8>?,
        maxNextOpusLen: Int,
        meta: inout PoppedSlot
    ) {
        meta.present = false
        meta.length = 0
        meta.nextOpusPresent = false
        meta.nextOpusLength = 0

        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }

        guard initialized && primed else {
            meta.frameDurationMs = Self.frameDurationMs
            return
        }

        let maxBufferedMs = min(targetDepthMs + 120, Self.maxBufferHoldMs)
        while Int32(bitPattern: highestSeq &- nextPlaySeq) > 0 && bufferedSpanMsLocked() > maxBufferedMs {
            let skipIdx = Int(nextPlaySeq) & Self.slotMask
            if slotValid[skipIdx] && slotSeq[skipIdx] == Int64(nextPlaySeq) {
                slotValid[skipIdx] = false
            }
            nextPlaySeq &+= 1
        }

        let idx = Int(nextPlaySeq) & Self.slotMask
        if slotValid[idx] && slotSeq[idx] == Int64(nextPlaySeq) {
            let len = min(slotLengths[idx], maxOutLen)
            if len > 0 {
                slots[idx].withUnsafeBufferPointer { src in
                    if let base = src.baseAddress {
                        outData.initialize(from: base, count: len)
                    }
                }
            }
            meta.present = true
            meta.codecByte = slotCodec[idx]
            meta.length = len
            meta.frameDurationMs = slotDurationMs[idx]
            slotValid[idx] = false
            nextPlaySeq &+= 1
        } else {
            meta.frameDurationMs = lastFrameDurationMs
            let diffHigh = Int32(bitPattern: highestSeq &- nextPlaySeq)
            if diffHigh >= 0 {
                windowLost += 1
                let lookSeq = nextPlaySeq &+ 1
                let lookIdx = Int(lookSeq) & Self.slotMask
                if let outNextOpus,
                   maxNextOpusLen > 0,
                   slotValid[lookIdx],
                   slotSeq[lookIdx] == Int64(lookSeq),
                   slotCodec[lookIdx] == Self.codecOpus {
                    let fLen = min(slotLengths[lookIdx], maxNextOpusLen)
                    if fLen > 0 {
                        slots[lookIdx].withUnsafeBufferPointer { src in
                            if let base = src.baseAddress {
                                outNextOpus.initialize(from: base, count: fLen)
                            }
                        }
                        meta.nextOpusPresent = true
                        meta.nextOpusLength = fLen
                    }
                }
                nextPlaySeq &+= 1
            } else {
                primed = false
            }
        }
    }

    /// Pops next PCM16 frame into `dest`. Returns byte length (>0), or 0 if not ready/lost.
    public func popFrame(into dest: UnsafeMutablePointer<UInt8>, maxBytes: Int = AdaptiveJitterBuffer.maxPcmFrameBytes) -> Int {
        var meta = PoppedSlot()
        popPacket(outData: dest, maxOutLen: maxBytes, outNextOpus: nil, maxNextOpusLen: 0, meta: &meta)
        return meta.present ? meta.length : 0
    }

    public func pop(into dest: UnsafeMutablePointer<UInt8>) -> Bool {
        popFrame(into: dest) > 0
    }

    public func currentTargetDepthMs() -> Int {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }
        return targetDepthMs
    }

    public func snapshotStats() -> AudioQualitySnapshot {
        os_unfair_lock_lock(&lock)
        defer { os_unfair_lock_unlock(&lock) }

        let total = windowReceived + windowLost
        if total >= 25 {
            lastLossPercent = (Float(windowLost) * 100.0) / Float(total)
            if total >= 100 {
                windowReceived /= 2
                windowLost /= 2
            }
        }
        let loss = lastLossPercent
        let jitter = smoothedJitterMs
        let quality = CallQualityMonitor.classify(lossPercent: loss, jitterMs: jitter)
        return AudioQualitySnapshot(
            quality: quality,
            packetLossPercent: loss,
            jitterMs: jitter,
            highestSeqReceived: highestSeq,
            targetDepthMs: targetDepthMs
        )
    }

    private func updateTargetDepthLocked() {
        let desired: Int
        if smoothedJitterMs >= 90.0 || lastLossPercent >= 20.0 {
            desired = 200
        } else if smoothedJitterMs >= 55.0 || lastLossPercent >= 12.0 {
            desired = 160
        } else if smoothedJitterMs >= 32.0 || lastLossPercent >= 6.0 {
            desired = 120
        } else if smoothedJitterMs >= 16.0 || lastLossPercent >= 3.0 {
            desired = 80
        } else {
            desired = Self.minTargetDepthMs
        }

        if desired > targetDepthMs {
            targetDepthMs = min(desired, Self.maxTargetDepthMs)
            stableReportsInRow = 0
        } else if desired < targetDepthMs {
            stableReportsInRow += 1
            if stableReportsInRow >= 40 {
                stableReportsInRow = 0
                targetDepthMs = max(targetDepthMs - 20, Self.minTargetDepthMs)
            }
        } else {
            stableReportsInRow = 0
        }
    }

    private func bufferedDurationMsLocked() -> Int {
        var totalMs = 0
        var seq = nextPlaySeq
        while Int32(bitPattern: highestSeq &- seq) >= 0 {
            let idx = Int(seq) & Self.slotMask
            if slotValid[idx] && slotSeq[idx] == Int64(seq) {
                totalMs += slotDurationMs[idx]
            }
            seq &+= 1
        }
        return totalMs
    }

    private func bufferedSpanMsLocked() -> Int {
        guard Int32(bitPattern: highestSeq &- nextPlaySeq) >= 0 else { return 0 }
        let spanCount = Int(min(UInt32(Self.slotCount), highestSeq &- nextPlaySeq &+ 1))
        return spanCount * max(lastFrameDurationMs, Self.frameDurationMs)
    }
}
