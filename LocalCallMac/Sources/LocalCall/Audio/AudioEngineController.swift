import AVFoundation
import COpusCtl
import CoreAudio
import Darwin
import Foundation
import os

public struct RemoteConferenceEndpointMac: Equatable, Sendable {
    public let peerUuid: String
    public let peerIp: String
    public let peerAudioPort: UInt16
    public let peerKnownIps: [String]
    public let isV2: Bool
    public let codecName: String

    public init(
        peerUuid: String,
        peerIp: String,
        peerAudioPort: UInt16,
        peerKnownIps: [String] = [],
        isV2: Bool,
        codecName: String
    ) {
        self.peerUuid = peerUuid
        self.peerIp = peerIp
        self.peerAudioPort = peerAudioPort
        self.peerKnownIps = peerKnownIps
        self.isV2 = isV2
        self.codecName = codecName
    }
}

public struct MacAudioRuntimeMetrics: Equatable, Sendable {
    public let quality: CallQuality
    public let packetLossPercent: Float
    public let jitterMs: Float
    public let bitrateKbps: Int
    public let frameMs: Int
}

private final class PlayoutRingBox: @unchecked Sendable {
    let raw: OpaquePointer
    private var activeFlag: UnsafeMutablePointer<Int32>

    init?(capacity: Int32 = 32_768) {
        guard let r = lc_spsc_float_create(capacity) else { return nil }
        self.raw = r
        self.activeFlag = UnsafeMutablePointer<Int32>.allocate(capacity: 1)
        self.activeFlag.initialize(to: 1)
    }

    deinit {
        lc_spsc_float_destroy(raw)
        activeFlag.deallocate()
    }

    func reset() {
        lc_spsc_float_reset(raw)
    }

    func setActive(_ active: Bool) {
        activeFlag.pointee = active ? 1 : 0
    }

    func isActive() -> Bool {
        activeFlag.pointee != 0
    }

    func push(_ src: UnsafePointer<Float>, count: Int) -> Int {
        Int(lc_spsc_float_push(raw, src, Int32(count)))
    }

    func pop(into dst: UnsafeMutablePointer<Float>, count: Int) -> Int {
        Int(lc_spsc_float_pop(raw, dst, Int32(count)))
    }

    func availableRead() -> Int {
        Int(lc_spsc_float_available_read(raw))
    }
}

private final class CaptureRingBox: @unchecked Sendable {
    let raw: OpaquePointer

    init?(capacity: Int32 = 16_384) {
        guard let r = lc_spsc_int16_create(capacity) else { return nil }
        self.raw = r
    }

    deinit {
        lc_spsc_int16_destroy(raw)
    }

    func reset() {
        lc_spsc_int16_reset(raw)
    }

    func push(_ src: UnsafePointer<Int16>, count: Int) -> Int {
        Int(lc_spsc_int16_push(raw, src, Int32(count)))
    }

    func pop(into dst: UnsafeMutablePointer<Int16>, count: Int) -> Int {
        Int(lc_spsc_int16_pop(raw, dst, Int32(count)))
    }

    func availableRead() -> Int {
        Int(lc_spsc_int16_available_read(raw))
    }
}

private final class TapConversionContext: @unchecked Sendable {
    private let wireFormat: AVAudioFormat
    private var cachedSampleRate: Double = 0
    private var monoFormat: AVAudioFormat?
    private var monoBuffer: AVAudioPCMBuffer?
    private var converter: AVAudioConverter?
    private var convertedBuffer: AVAudioPCMBuffer?
    private let captureRing: CaptureRingBox
    private let onMicLevel: (Float) -> Void
    private let isMutedProvider: () -> Bool
    private var loggedMultiChannelOnce = false
    private var preferredNonInterleavedChannel: Int = 0

    init(
        wireFormat: AVAudioFormat,
        captureRing: CaptureRingBox,
        isMutedProvider: @escaping () -> Bool,
        onMicLevel: @escaping (Float) -> Void
    ) {
        self.wireFormat = wireFormat
        self.captureRing = captureRing
        self.isMutedProvider = isMutedProvider
        self.onMicLevel = onMicLevel
    }

    func process(inputBuffer: AVAudioPCMBuffer) {
        let inFmt = inputBuffer.format
        let frameCount = Int(inputBuffer.frameLength)
        guard frameCount > 0, inFmt.sampleRate > 0, inFmt.channelCount > 0 else { return }

        let targetFrames = AVAudioFrameCount(
            ceil(Double(frameCount) * (wireFormat.sampleRate / inFmt.sampleRate)) + 32
        )

        if abs(cachedSampleRate - inFmt.sampleRate) > 0.5 || converter == nil || monoFormat == nil {
            cachedSampleRate = inFmt.sampleRate
            let mono = AVAudioFormat(
                commonFormat: .pcmFormatFloat32,
                sampleRate: inFmt.sampleRate,
                channels: 1,
                interleaved: false
            )
            monoFormat = mono
            if let mono {
                monoBuffer = AVAudioPCMBuffer(pcmFormat: mono, frameCapacity: max(4096, AVAudioFrameCount(frameCount * 2)))
                converter = AVAudioConverter(from: mono, to: wireFormat)
                convertedBuffer = AVAudioPCMBuffer(pcmFormat: wireFormat, frameCapacity: max(2048, targetFrames * 2))
            }
        }

        guard let monoFmt = monoFormat,
              let conv = converter else { return }

        if (monoBuffer?.frameCapacity ?? 0) < AVAudioFrameCount(frameCount) {
            monoBuffer = AVAudioPCMBuffer(pcmFormat: monoFmt, frameCapacity: AVAudioFrameCount(frameCount * 2))
        }
        if (convertedBuffer?.frameCapacity ?? 0) < targetFrames {
            convertedBuffer = AVAudioPCMBuffer(pcmFormat: wireFormat, frameCapacity: targetFrames * 2)
        }

        guard let monoBuf = monoBuffer,
              let outBuf = convertedBuffer,
              let monoDst = monoBuf.floatChannelData?[0] else { return }

        // Handle multi-channel aggregate VP formats safely: inspect active channels rather than diluting with silent AEC reference channels
        if inFmt.commonFormat == .pcmFormatFloat32, let floatChannels = inputBuffer.floatChannelData {
            let chCount = Int(inFmt.channelCount)
            if inFmt.isInterleaved && chCount > 1 {
                let src = floatChannels[0]
                var activeChannels: [Int] = []
                for c in 0..<min(chCount, 16) {
                    var peak: Float = 0
                    for i in stride(from: 0, to: frameCount, by: max(1, frameCount / 32)) {
                        let v = abs(src[i * chCount + c])
                        if v > peak { peak = v }
                    }
                    if peak > 1e-6 {
                        activeChannels.append(c)
                    }
                }
                if activeChannels.isEmpty { activeChannels = [0] }
                let inv = 1.0 / Float(activeChannels.count)
                for i in 0..<frameCount {
                    var sum: Float = 0
                    for c in activeChannels {
                        sum += src[i * chCount + c]
                    }
                    monoDst[i] = sum * inv
                }
            } else if chCount == 1 {
                monoDst.initialize(from: floatChannels[0], count: frameCount)
            } else {
                // Non-interleaved multi-channel buffer (e.g. 5ch / 7ch VPIO aggregate).
                // Pick/average non-silent channels so extra silent AEC channels don't attenuate or mute mic audio.
                var chRms = [Double](repeating: 0, count: min(chCount, 16))
                var bestCh = preferredNonInterleavedChannel < chCount ? preferredNonInterleavedChannel : 0
                var bestRms: Double = 0
                for c in 0..<min(chCount, 16) {
                    let chPtr = floatChannels[c]
                    var sq: Double = 0
                    for i in 0..<frameCount {
                        let s = Double(chPtr[i])
                        sq += s * s
                    }
                    let rms = sqrt(sq / Double(frameCount))
                    chRms[c] = rms
                    if rms > bestRms {
                        bestRms = rms
                        bestCh = c
                    }
                }
                if bestRms > 1e-6 {
                    preferredNonInterleavedChannel = bestCh
                }
                if !loggedMultiChannelOnce && (bestRms > 1e-5 || chCount > 1) {
                    loggedMultiChannelOnce = true
                    let rmsSummary = chRms.enumerated().map { "ch\($0)=\(String(format: "%.5f", $1))" }.joined(separator: ",")
                    AppLogger.shared.i("LocalCallAudio", "Input tap \(inFmt.sampleRate)Hz \(chCount)ch selected=ch\(preferredNonInterleavedChannel) [\(rmsSummary)]")
                }
                monoDst.initialize(from: floatChannels[preferredNonInterleavedChannel], count: frameCount)
            }
        } else if inFmt.commonFormat == .pcmFormatInt16, let int16Channels = inputBuffer.int16ChannelData {
            let src = int16Channels[0]
            let stride = inFmt.isInterleaved ? Int(inFmt.channelCount) : 1
            let scale: Float = 1.0 / 32768.0
            for i in 0..<frameCount {
                monoDst[i] = Float(src[i * stride]) * scale
            }
        } else {
            return
        }
        monoBuf.frameLength = AVAudioFrameCount(frameCount)

        outBuf.frameLength = min(targetFrames, outBuf.frameCapacity)
        var fed = false
        var convErr: NSError?
        let status = conv.convert(to: outBuf, error: &convErr) { _, outStatus in
            if fed {
                outStatus.pointee = .noDataNow
                return nil
            }
            fed = true
            outStatus.pointee = .haveData
            return monoBuf
        }
        if status == .error || convErr != nil {
            conv.reset()
            return
        }

        let sampleCount = Int(outBuf.frameLength)
        guard sampleCount > 0, let int16Ptr = outBuf.int16ChannelData?[0] else { return }

        var sumSq: Double = 0
        for i in 0..<sampleCount {
            let s = Double(int16Ptr[i])
            sumSq += s * s
        }
        let rms = sqrt(sumSq / Double(max(sampleCount, 1))) / 32768.0
        let normalized = Float(min(max(rms * 4.5, 0.0), 1.0))

        if isMutedProvider() {
            onMicLevel(0)
            let zero = [Int16](repeating: 0, count: min(sampleCount, 2048))
            var offset = 0
            while offset < sampleCount {
                let chunk = min(zero.count, sampleCount - offset)
                zero.withUnsafeBufferPointer { buf in
                    if let base = buf.baseAddress {
                        _ = captureRing.push(base, count: chunk)
                    }
                }
                offset += chunk
            }
        } else {
            onMicLevel(normalized)
            _ = captureRing.push(int16Ptr, count: sampleCount)
        }
    }
}

/// Real-time full-duplex UDP voice engine with:
/// - libopus 1.3.1 (VOIP VBR, In-Band FEC, PLC, dynamic bitrate/loss adaptation)
/// - Single UDP IPv4 socket bound to advertised port with SO_REUSEADDR & IP_TOS 0xB8 (DSCP EF)
/// - Relaxed multi-interface peer source IP/port pairing
/// - Wait-free C11 SPSC ring buffers between IO/decode threads and CoreAudio callbacks
/// - Automatic VoiceProcessing aggregate handling + single fallback to VoiceProcessing OFF
public final class AudioEngineController: @unchecked Sendable {
    private static let tag = "LocalCallAudio"

    private let engineQueue = DispatchQueue(label: "com.localcall.mac.audio.engine", qos: .userInitiated)
    private let netQueue = DispatchQueue(label: "com.localcall.mac.audio.net", qos: .userInteractive)
    private let decodeQueue = DispatchQueue(label: "com.localcall.mac.audio.decode", qos: .userInteractive)
    private let sendQueue = DispatchQueue(label: "com.localcall.mac.audio.send", qos: .userInteractive)

    private let jitterBuffer = AdaptiveJitterBuffer()
    private let qualityMonitor = CallQualityMonitor()
    private var rateLadder = BitrateAdaptationLadder(isOpus: true)

    private var stateLock = os_unfair_lock_s()
    private var _isRunning = false
    private var _isAudioTestRunning = false
    private var _isMuted = false
    private var _isOnHold = false
    private var _useV2Protocol = true
    private var _activeCodecName = "pcm16"
    private var _voiceProcessingEnabled = false
    private var _activeGeneration: UInt64 = 0

    private var udpSocketFd: Int32 = -1
    private var _localAudioPort: UInt16 = 0
    private var peerSockAddr = sockaddr_in()
    private var peerAudioPort: UInt16 = 0
    private var allowedPeerIpAddrs = Set<UInt32>()
    private var peerEndpointDisplay = ""

    private var _txPackets: UInt64 = 0
    private var _rxPackets: UInt64 = 0
    private var _txBytes: UInt64 = 0
    private var _rxBytes: UInt64 = 0
    private var _rejectedPackets: UInt64 = 0
    private var _fecRecovered: UInt64 = 0
    private var _plcConcealed: UInt64 = 0
    private var _micLevel: Float = 0
    private var _loggedFirstTx = false
    private var _loggedFirstRx = false

    // Audio objects owned exclusively on `engineQueue`
    private var engine: AVAudioEngine?
    private var sourceNode: AVAudioSourceNode?
    private var configObserver: NSObjectProtocol?
    private var configDebounceWork: DispatchWorkItem?
    private var engineStartTime: Date = .distantPast
    private var isBuildingEngine = false
    private var allowVoiceProcessingForSession = true
    private var recentRouteRebuildTimes: [Date] = []
    private var currentPlayoutRing: PlayoutRingBox?
    private var currentCaptureRing: CaptureRingBox?

    // Network/timer sources owned on their respective serial queues
    private var readSource: DispatchSourceRead?
    private var sendTimer: DispatchSourceTimer?
    private var decodeTimer: DispatchSourceTimer?
    private var statsTimer: DispatchSourceTimer?

    // Codec instances (encoder owned on `sendQueue`, decoder owned on `decodeQueue`)
    private var opusEncoder: OpusEncoderWrapper?
    private var opusDecoder: OpusDecoderWrapper?

    // Pre-allocated sender state (`sendQueue` only)
    private var sendPacketBuffer = [UInt8](repeating: 0, count: 1500)
    private var primaryEncoded = [UInt8](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameBytes)
    private var prevEncoded = [UInt8](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameBytes)
    private var prevEncodedLen = 0
    private var sendSeq: UInt32 = 0
    private var txSampleScratch = [Int16](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameSamples)
    private var lastAppliedBitrate = 24
    private var lastAppliedLoss = 5

    // Pre-allocated RX socket staging (`netQueue` only)
    private var recvPacketBuffer = [UInt8](repeating: 0, count: 2048)

    // Pre-allocated decode staging (`decodeQueue` only)
    private var popSlotBytes = [UInt8](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameBytes)
    private var peekNextOpusBytes = [UInt8](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameBytes)
    private var decodedInt16Scratch = [Int16](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameSamples)
    private var lastDecodedSamples = AdaptiveJitterBuffer.frameSamples
    private var playoutResampler: AVAudioConverter?
    private var resamplerRate: Double = 0
    private var wire16kInt16Format: AVAudioFormat?
    private var resamplerOutFormat: AVAudioFormat?
    private var resamplerInBuffer: AVAudioPCMBuffer?
    private var resamplerOutBuffer: AVAudioPCMBuffer?
    private var testTonePhase: Double = 0
    private var testToneTick: Int = 0

    private final class ConfPeerStreamMac: @unchecked Sendable {
        let peerUuid: String
        let isV2: Bool
        let useOpus: Bool
        var destSin: sockaddr_in
        var allowedIps: Set<UInt32>
        var expectedPort: UInt16

        let jitterBuffer = AdaptiveJitterBuffer()
        var rateLadder: BitrateAdaptationLadder
        let encoder: OpusEncoderWrapper?
        let decoder: OpusDecoderWrapper?

        var slotBytes = [UInt8](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameBytes)
        var nextOpusBytes = [UInt8](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameBytes)
        var decodedScratch = [Int16](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameSamples)
        var sampleRing = [Int16](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameSamples * 2)
        var ringRead = 0
        var ringCount = 0
        var lastDecodedSamples = AdaptiveJitterBuffer.frameSamples
        var frame20ms = [Int16](repeating: 0, count: AdaptiveJitterBuffer.frameSamples)

        var packetBuf = [UInt8](repeating: 0, count: 1500)
        var primaryEncoded = [UInt8](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameBytes)
        var prevEncoded = [UInt8](repeating: 0, count: AdaptiveJitterBuffer.maxPcmFrameBytes)
        var prevEncodedLen = 0
        var sendSeq: UInt32 = 0
        var lastAppliedBitrate = 24
        var lastAppliedLoss = 5

        init(ep: RemoteConferenceEndpointMac) {
            self.peerUuid = ep.peerUuid
            self.isV2 = ep.isV2
            self.useOpus = ep.isV2 && ep.codecName == "opus"
            var sin = sockaddr_in()
            sin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            sin.sin_family = sa_family_t(AF_INET)
            sin.sin_port = ep.peerAudioPort.bigEndian
            _ = ep.peerIp.withCString { inet_pton(AF_INET, $0, &sin.sin_addr) }
            self.destSin = sin
            self.expectedPort = ep.peerAudioPort

            var ips = Set<UInt32>()
            if sin.sin_addr.s_addr != 0 { ips.insert(sin.sin_addr.s_addr) }
            for extra in ep.peerKnownIps {
                var a = in_addr()
                if extra.withCString({ inet_pton(AF_INET, $0, &a) }) == 1, a.s_addr != 0 {
                    ips.insert(a.s_addr)
                }
            }
            self.allowedIps = ips

            self.rateLadder = BitrateAdaptationLadder(isOpus: self.useOpus)
            self.encoder = self.useOpus ? OpusEncoderWrapper(sampleRate: 16_000, channels: 1, initialBitrateBps: 24_000) : nil
            self.decoder = OpusDecoderWrapper(sampleRate: 16_000, channels: 1)
        }

        func update(ep: RemoteConferenceEndpointMac) {
            var sin = sockaddr_in()
            sin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            sin.sin_family = sa_family_t(AF_INET)
            sin.sin_port = ep.peerAudioPort.bigEndian
            _ = ep.peerIp.withCString { inet_pton(AF_INET, $0, &sin.sin_addr) }
            self.destSin = sin
            self.expectedPort = ep.peerAudioPort
            if sin.sin_addr.s_addr != 0 { self.allowedIps.insert(sin.sin_addr.s_addr) }
            for extra in ep.peerKnownIps {
                var a = in_addr()
                if extra.withCString({ inet_pton(AF_INET, $0, &a) }) == 1, a.s_addr != 0 {
                    self.allowedIps.insert(a.s_addr)
                }
            }
        }
    }

    private var confLock = os_unfair_lock_s()
    private var _confHostMode = false
    private var confStreams: [ConfPeerStreamMac] = []
    private var confPlayoutFrames: [[Int16]] = []
    private var confMixTotal = [Int32](repeating: 0, count: AdaptiveJitterBuffer.frameSamples)
    private var confLocalFrame = [Int16](repeating: 0, count: AdaptiveJitterBuffer.frameSamples)
    private var confRemoteSum = [Int16](repeating: 0, count: AdaptiveJitterBuffer.frameSamples)
    private var confMixMinus = [Int16](repeating: 0, count: AdaptiveJitterBuffer.frameSamples)
    private weak var callRecorder: CallRecorder?

    public var onRuntimeMetrics: ((MacAudioRuntimeMetrics) -> Void)?
    public var onDebugStats: ((AudioDebugStats) -> Void)?
    public var onAudioError: ((String) -> Void)?

    public var localAudioPort: UInt16 {
        os_unfair_lock_lock(&stateLock)
        defer { os_unfair_lock_unlock(&stateLock) }
        return _localAudioPort
    }

    public init() {
        self.wire16kInt16Format = AVAudioFormat(
            commonFormat: .pcmFormatInt16,
            sampleRate: AdaptiveJitterBuffer.sampleRate,
            channels: 1,
            interleaved: true
        )
    }

    // MARK: - UDP Port Binding (One Socket for Both TX and RX)

    public func prepareRandomPort(preferredPort: UInt16 = 0) -> UInt16? {
        var resultPort: UInt16?
        netQueue.sync {
            if self.udpSocketFd >= 0 {
                if preferredPort == 0 || self._localAudioPort == preferredPort {
                    Self.configureUdpSocketOptions(fd: self.udpSocketFd)
                    resultPort = self._localAudioPort
                    return
                }
                self.closeSocketLocked()
            }

            let fd = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
            guard fd >= 0 else {
                AppLogger.shared.e(Self.tag, "Failed creating UDP audio socket errno=\(errno)")
                return
            }
            Self.configureUdpSocketOptions(fd: fd)

            var bindOk = false
            if preferredPort > 0 {
                var prefAddr = sockaddr_in()
                prefAddr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                prefAddr.sin_family = sa_family_t(AF_INET)
                prefAddr.sin_port = preferredPort.bigEndian
                prefAddr.sin_addr = in_addr(s_addr: INADDR_ANY)
                bindOk = withUnsafePointer(to: &prefAddr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        Darwin.bind(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size)) == 0
                    }
                }
            }
            if !bindOk {
                var addr = sockaddr_in()
                addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                addr.sin_family = sa_family_t(AF_INET)
                addr.sin_port = 0
                addr.sin_addr = in_addr(s_addr: INADDR_ANY)
                bindOk = withUnsafePointer(to: &addr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        Darwin.bind(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size)) == 0
                    }
                }
            }
            guard bindOk else {
                AppLogger.shared.e(Self.tag, "Failed binding UDP audio socket errno=\(errno)")
                Darwin.close(fd)
                return
            }

            var boundAddr = sockaddr_in()
            var len = socklen_t(MemoryLayout<sockaddr_in>.size)
            let nameOk = withUnsafeMutablePointer(to: &boundAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                    Darwin.getsockname(fd, sa, &len) == 0
                }
            }
            guard nameOk else {
                Darwin.close(fd)
                return
            }

            let boundPort = UInt16(bigEndian: boundAddr.sin_port)
            os_unfair_lock_lock(&self.stateLock)
            self.udpSocketFd = fd
            self._localAudioPort = boundPort
            os_unfair_lock_unlock(&self.stateLock)

            AppLogger.shared.i(Self.tag, "Bound single TX/RX UDP socket port=\(boundPort) SO_REUSEADDR=1 IP_TOS=0xB8")
            resultPort = boundPort
        }
        return resultPort
    }

    private static func configureUdpSocketOptions(fd: Int32) {
        var yes: Int32 = 1
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, socklen_t(MemoryLayout<Int32>.size))
        _ = Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        var tos: Int32 = 0xB8 // DSCP EF (46 << 2)
        if Darwin.setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, socklen_t(MemoryLayout<Int32>.size)) != 0 {
            AppLogger.shared.w(tag, "setsockopt IP_TOS=0xB8 returned errno=\(errno)")
        }
        let flags = Darwin.fcntl(fd, F_GETFL, 0)
        if flags >= 0 {
            _ = Darwin.fcntl(fd, F_SETFL, flags | O_NONBLOCK)
        }
    }

    // MARK: - Call Streaming Lifecycle

    public func start(
        peerIp: String,
        peerAudioPort: UInt16,
        peerKnownIps: [String] = [],
        isV2: Bool,
        codecName: String,
        initialMuted: Bool
    ) {
        engineQueue.async { [weak self] in
            guard let self else { return }
            self.stopInternalOnEngineQueue(keepSocket: true)

            let gen: UInt64
            os_unfair_lock_lock(&self.stateLock)
            self._activeGeneration &+= 1
            gen = self._activeGeneration
            self._isMuted = initialMuted
            self._isOnHold = false
            self._isRunning = true
            self._isAudioTestRunning = false
            self._useV2Protocol = isV2
            self._activeCodecName = (isV2 && codecName == "opus") ? "opus" : "pcm16"
            self._txPackets = 0
            self._rxPackets = 0
            self._txBytes = 0
            self._rxBytes = 0
            self._rejectedPackets = 0
            self._fecRecovered = 0
            self._plcConcealed = 0
            self._micLevel = 0
            self._loggedFirstTx = false
            self._loggedFirstRx = false
            self.peerAudioPort = peerAudioPort
            self.peerEndpointDisplay = "\(peerIp):\(peerAudioPort)"

            var sin = sockaddr_in()
            sin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            sin.sin_family = sa_family_t(AF_INET)
            sin.sin_port = peerAudioPort.bigEndian
            if peerIp.withCString({ inet_pton(AF_INET, $0, &sin.sin_addr) }) == 1 {
                self.peerSockAddr = sin
            }

            var allowed = Set<UInt32>()
            if sin.sin_addr.s_addr != 0 {
                allowed.insert(sin.sin_addr.s_addr)
            }
            for extraIp in peerKnownIps {
                var extraAddr = in_addr()
                if extraIp.withCString({ inet_pton(AF_INET, $0, &extraAddr) }) == 1, extraAddr.s_addr != 0 {
                    allowed.insert(extraAddr.s_addr)
                }
            }
            self.allowedPeerIpAddrs = allowed
            os_unfair_lock_unlock(&self.stateLock)

            self.jitterBuffer.reset()
            self.qualityMonitor.reset()
            self.rateLadder = BitrateAdaptationLadder(isOpus: self.isOpusActive())

            // Ensure socket exists on the advertised port
            if self.currentSocketFd() < 0 {
                _ = self.prepareRandomPort()
            }

            // Prepare codecs
            self.sendQueue.sync {
                self.sendSeq = 0
                self.prevEncodedLen = 0
                self.lastAppliedBitrate = 24
                self.lastAppliedLoss = 5
                if self.isOpusActive() {
                    self.opusEncoder = OpusEncoderWrapper(sampleRate: 16_000, channels: 1, initialBitrateBps: 24_000)
                } else {
                    self.opusEncoder = nil
                }
            }
            self.decodeQueue.sync {
                self.lastDecodedSamples = AdaptiveJitterBuffer.frameSamples
                self.resamplerRate = 0
                self.playoutResampler = nil
                self.opusDecoder = self.isOpusActive() ? OpusDecoderWrapper(sampleRate: 16_000, channels: 1) : nil
            }

            guard let playBox = PlayoutRingBox(capacity: 32_768),
                  let capBox = CaptureRingBox(capacity: 16_384) else {
                self.stopInternalOnEngineQueue(keepSocket: false)
                return
            }
            self.currentPlayoutRing = playBox
            self.currentCaptureRing = capBox
            self.allowVoiceProcessingForSession = true
            self.recentRouteRebuildTimes.removeAll()

            let startedOk = self.buildAndStartAudioEngine(
                generation: gen,
                playBox: playBox,
                capBox: capBox,
                allowVoiceProcessing: self.allowVoiceProcessingForSession
            )
            guard startedOk, self.isGenerationCurrent(gen) else {
                self.stopInternalOnEngineQueue(keepSocket: false)
                return
            }

            self.startUdpReceiverOnNetQueue()
            self.startSendLoopOnSendQueue(generation: gen, capBox: capBox)
            self.startDecodeLoopOnDecodeQueue(generation: gen, playBox: playBox, isAudioTest: false)
            self.startStatsAndRRTimerOnNetQueue(generation: gen)
            self.registerConfigurationObserver()

            AppLogger.shared.i(
                Self.tag,
                "AudioEngine started port=\(self.localAudioPort) -> \(peerIp):\(peerAudioPort) v2=\(isV2) codec=\(self.activeCodecLabel()) VP=\(self.isVoiceProcessingActive()) libopus=\(OpusCapability.libraryVersion())"
            )
        }
    }

    public func updateRemoteEndpoint(peerIp: String, peerAudioPort: UInt16, peerKnownIps: [String] = []) {
        os_unfair_lock_lock(&stateLock)
        self.peerAudioPort = peerAudioPort
        self.peerEndpointDisplay = "\(peerIp):\(peerAudioPort)"
        var sin = sockaddr_in()
        sin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        sin.sin_family = sa_family_t(AF_INET)
        sin.sin_port = peerAudioPort.bigEndian
        if peerIp.withCString({ inet_pton(AF_INET, $0, &sin.sin_addr) }) == 1 {
            self.peerSockAddr = sin
            self.allowedPeerIpAddrs.insert(sin.sin_addr.s_addr)
        }
        for extraIp in peerKnownIps {
            var extraAddr = in_addr()
            if extraIp.withCString({ inet_pton(AF_INET, $0, &extraAddr) }) == 1, extraAddr.s_addr != 0 {
                self.allowedPeerIpAddrs.insert(extraAddr.s_addr)
            }
        }
        os_unfair_lock_unlock(&stateLock)
    }

    public func attachRecorder(_ recorder: CallRecorder?) {
        os_unfair_lock_lock(&stateLock)
        callRecorder = recorder
        os_unfair_lock_unlock(&stateLock)
    }

    public func setConferenceHostEndpoints(_ endpoints: [RemoteConferenceEndpointMac]) {
        let limited = Array(endpoints.prefix(3))
        sendQueue.async { [weak self] in
            guard let self else { return }
            os_unfair_lock_lock(&self.confLock)
            if limited.isEmpty {
                self._confHostMode = false
                self.confStreams.removeAll()
                self.confPlayoutFrames.removeAll()
                os_unfair_lock_unlock(&self.confLock)
                return
            }

            let desiredUuids = Set(limited.map { $0.peerUuid })
            self.confStreams.removeAll { !desiredUuids.contains($0.peerUuid) }
            for ep in limited {
                if let existing = self.confStreams.first(where: { $0.peerUuid == ep.peerUuid }) {
                    existing.update(ep: ep)
                } else {
                    self.confStreams.append(ConfPeerStreamMac(ep: ep))
                }
            }
            self._confHostMode = !self.confStreams.isEmpty
            os_unfair_lock_unlock(&self.confLock)
            AppLogger.shared.i(Self.tag, "Conference Host Mixer active with \(limited.count) remote legs")
        }
    }

    public func setMuted(_ muted: Bool) {
        os_unfair_lock_lock(&stateLock)
        _isMuted = muted
        if muted { _micLevel = 0 }
        os_unfair_lock_unlock(&stateLock)
    }

    public func setOnHold(_ hold: Bool) {
        os_unfair_lock_lock(&stateLock)
        _isOnHold = hold
        os_unfair_lock_unlock(&stateLock)
        currentPlayoutRing?.setActive(!hold)
    }

    // MARK: - Settings Audio Test (Loopback Beep + Live Mic Meter)

    public func startAudioTest() {
        engineQueue.async { [weak self] in
            guard let self else { return }
            self.stopInternalOnEngineQueue(keepSocket: true)

            os_unfair_lock_lock(&self.stateLock)
            self._activeGeneration &+= 1
            let gen = self._activeGeneration
            self._isMuted = false
            self._isOnHold = false
            self._isRunning = true
            self._isAudioTestRunning = true
            self._micLevel = 0
            os_unfair_lock_unlock(&self.stateLock)

            guard let playBox = PlayoutRingBox(capacity: 32_768),
                  let capBox = CaptureRingBox(capacity: 16_384) else {
                self.stopInternalOnEngineQueue(keepSocket: true)
                return
            }
            self.currentPlayoutRing = playBox
            self.currentCaptureRing = capBox
            self.allowVoiceProcessingForSession = true
            self.recentRouteRebuildTimes.removeAll()

            self.decodeQueue.sync {
                self.testTonePhase = 0
                self.testToneTick = 0
                self.resamplerRate = 0
                self.playoutResampler = nil
            }

            let startedOk = self.buildAndStartAudioEngine(
                generation: gen,
                playBox: playBox,
                capBox: capBox,
                allowVoiceProcessing: self.allowVoiceProcessingForSession
            )
            guard startedOk else {
                self.stopInternalOnEngineQueue(keepSocket: true)
                return
            }

            self.startDecodeLoopOnDecodeQueue(generation: gen, playBox: playBox, isAudioTest: true)
            self.startStatsAndRRTimerOnNetQueue(generation: gen)
            self.registerConfigurationObserver()
            AppLogger.shared.i(Self.tag, "Audio self-test started VP=\(self.isVoiceProcessingActive())")
        }
    }

    public func stopAudioTest() {
        stop(keepSocket: true)
    }

    public func restartAudioGraphForRouteChange() {
        engineQueue.async { [weak self] in
            guard let self else { return }
            guard self.isCurrentlyRunning(), !self.isBuildingEngine else { return }
            let gen: UInt64
            os_unfair_lock_lock(&self.stateLock)
            gen = self._activeGeneration
            os_unfair_lock_unlock(&self.stateLock)

            // Guard against VPIO aggregate configuration-change storms: fall back to VP=false if >= 2 rebuilds occur within 8s.
            let now = Date()
            self.recentRouteRebuildTimes.removeAll { now.timeIntervalSince($0) > 8.0 }
            self.recentRouteRebuildTimes.append(now)
            if self.allowVoiceProcessingForSession && self.recentRouteRebuildTimes.count >= 2 {
                self.allowVoiceProcessingForSession = false
                AppLogger.shared.w(Self.tag, "Detected repeated VPIO config changes (\(self.recentRouteRebuildTimes.count) in 8s); switching to VoiceProcessing OFF for stability")
            }

            AppLogger.shared.i(Self.tag, "Rebuilding AVAudioEngine after route/config change (allowVP=\(self.allowVoiceProcessingForSession))")
            self.unregisterConfigurationObserver()
            self.teardownEngineInstanceOnly()

            guard let playBox = self.currentPlayoutRing,
                  let capBox = self.currentCaptureRing,
                  self.isGenerationCurrent(gen) else { return }

            playBox.reset()
            capBox.reset()

            let ok = self.buildAndStartAudioEngine(
                generation: gen,
                playBox: playBox,
                capBox: capBox,
                allowVoiceProcessing: self.allowVoiceProcessingForSession
            )
            if ok && self.isGenerationCurrent(gen) {
                self.registerConfigurationObserver()
            }
        }
    }

    public func stop(keepSocket: Bool = false) {
        engineQueue.async { [weak self] in
            self?.stopInternalOnEngineQueue(keepSocket: keepSocket)
        }
    }

    private func stopInternalOnEngineQueue(keepSocket: Bool) {
        os_unfair_lock_lock(&stateLock)
        _activeGeneration &+= 1
        _isRunning = false
        _isAudioTestRunning = false
        _micLevel = 0
        os_unfair_lock_unlock(&stateLock)

        configDebounceWork?.cancel()
        configDebounceWork = nil
        unregisterConfigurationObserver()
        teardownEngineInstanceOnly()

        sendQueue.sync {
            sendTimer?.cancel()
            sendTimer = nil
            opusEncoder = nil
            prevEncodedLen = 0
        }
        decodeQueue.sync {
            decodeTimer?.cancel()
            decodeTimer = nil
            opusDecoder = nil
            playoutResampler = nil
            resamplerInBuffer = nil
            resamplerOutBuffer = nil
        }
        netQueue.sync {
            statsTimer?.cancel()
            statsTimer = nil
            if !keepSocket {
                closeSocketLocked()
            }
        }

        os_unfair_lock_lock(&confLock)
        _confHostMode = false
        confStreams.removeAll()
        confPlayoutFrames.removeAll()
        os_unfair_lock_unlock(&confLock)

        currentPlayoutRing = nil
        currentCaptureRing = nil
        jitterBuffer.reset()
        qualityMonitor.reset()
    }

    // MARK: - AVAudioEngine Setup (VoiceProcessing First + Aggregate Handling + VP-OFF Fallback)

    private func buildAndStartAudioEngine(
        generation: UInt64,
        playBox: PlayoutRingBox?,
        capBox: CaptureRingBox?,
        allowVoiceProcessing: Bool
    ) -> Bool {
        guard isGenerationCurrent(generation),
              let playBox,
              let capBox,
              let wireFmt = wire16kInt16Format else { return false }

        isBuildingEngine = true
        defer { isBuildingEngine = false }

        let avEngine = AVAudioEngine()
        let inputNode = avEngine.inputNode
        let outputNode = avEngine.outputNode
        let mixerNode = avEngine.mainMixerNode

        var vpEnabled = false
        if allowVoiceProcessing {
            do {
                try inputNode.setVoiceProcessingEnabled(true)
                vpEnabled = true
            } catch {
                AppLogger.shared.w(Self.tag, "setVoiceProcessingEnabled(true) threw: \(error.localizedDescription); falling back to VP OFF")
                return buildAndStartAudioEngine(
                    generation: generation,
                    playBox: playBox,
                    capBox: capBox,
                    allowVoiceProcessing: false
                )
            }
        }

        // Read hardware formats AFTER setting VoiceProcessingEnabled and BEFORE installing taps
        let hwInputFormat = inputNode.outputFormat(forBus: 0)
        let hwOutputFormat = outputNode.outputFormat(forBus: 0)
        let mixerFormat = mixerNode.outputFormat(forBus: 0)

        let outRate = hwOutputFormat.sampleRate > 0
            ? hwOutputFormat.sampleRate
            : (mixerFormat.sampleRate > 0 ? mixerFormat.sampleRate : 48_000.0)

        AppLogger.shared.i(
            Self.tag,
            "Formats VP=\(vpEnabled): in=(\(hwInputFormat.sampleRate)Hz, \(hwInputFormat.channelCount)ch), out=(\(hwOutputFormat.sampleRate)Hz, \(hwOutputFormat.channelCount)ch), chosenRender=\(outRate)Hz"
        )

        guard let renderFormat = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: outRate,
            channels: 1,
            interleaved: false
        ) else {
            return false
        }

        os_unfair_lock_lock(&stateLock)
        _voiceProcessingEnabled = vpEnabled
        os_unfair_lock_unlock(&stateLock)

        decodeQueue.sync {
            if self.resamplerRate != outRate || self.playoutResampler == nil {
                self.resamplerRate = outRate
                self.resamplerOutFormat = renderFormat
                self.playoutResampler = AVAudioConverter(from: wireFmt, to: renderFormat)
                self.resamplerInBuffer = AVAudioPCMBuffer(
                    pcmFormat: wireFmt,
                    frameCapacity: AVAudioFrameCount(AdaptiveJitterBuffer.maxPcmFrameSamples)
                )
                let outCap = AVAudioFrameCount(ceil(Double(AdaptiveJitterBuffer.maxPcmFrameSamples) * (outRate / AdaptiveJitterBuffer.sampleRate))) + 64
                self.resamplerOutBuffer = AVAudioPCMBuffer(pcmFormat: renderFormat, frameCapacity: max(2048, outCap))
            }
        }

        let playNode = AVAudioSourceNode(format: renderFormat) { _, _, frameCount, audioBufferList -> OSStatus in
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)
            let count = Int(frameCount)
            guard count > 0, !abl.isEmpty,
                  let ch0 = abl[0].mData?.assumingMemoryBound(to: Float.self) else {
                return noErr
            }

            if !playBox.isActive() {
                vDSPZero(ch0, count: count)
            } else {
                let popped = playBox.pop(into: ch0, count: count)
                if popped < count {
                    vDSPZero(ch0.advanced(by: popped), count: count - popped)
                }
            }

            if abl.count > 1 {
                for idx in 1..<abl.count {
                    if let other = abl[idx].mData?.assumingMemoryBound(to: Float.self) {
                        other.initialize(from: ch0, count: count)
                    }
                }
            }
            return noErr
        }

        avEngine.attach(playNode)
        avEngine.connect(playNode, to: mixerNode, format: renderFormat)

        let tapContext = TapConversionContext(
            wireFormat: wireFmt,
            captureRing: capBox,
            isMutedProvider: { [weak self] in
                guard let self else { return true }
                return self.isMutedOrHold()
            },
            onMicLevel: { [weak self] level in
                self?.setMicLevel(level)
            }
        )

        let installFmt: AVAudioFormat? = (hwInputFormat.sampleRate > 0 && hwInputFormat.channelCount > 0)
            ? hwInputFormat
            : nil
        inputNode.installTap(onBus: 0, bufferSize: 1024, format: installFmt) { buffer, _ in
            tapContext.process(inputBuffer: buffer)
        }

        do {
            avEngine.prepare()
            try avEngine.start()
            self.engine = avEngine
            self.sourceNode = playNode
            self.engineStartTime = Date()
            return true
        } catch {
            AppLogger.shared.e(Self.tag, "AVAudioEngine.start failed (VP=\(vpEnabled)): \(error.localizedDescription)")
            inputNode.removeTap(onBus: 0)
            avEngine.stop()
            avEngine.reset()

            if allowVoiceProcessing {
                self.allowVoiceProcessingForSession = false
                AppLogger.shared.w(Self.tag, "Retrying AVAudioEngine start once with VoiceProcessing OFF")
                return buildAndStartAudioEngine(
                    generation: generation,
                    playBox: playBox,
                    capBox: capBox,
                    allowVoiceProcessing: false
                )
            }

            let errMsg = "Could not start microphone/speaker audio: \(error.localizedDescription)"
            DispatchQueue.main.async { [weak self] in
                self?.onAudioError?(errMsg)
            }
            return false
        }
    }

    private func teardownEngineInstanceOnly() {
        if let avEngine = engine {
            avEngine.inputNode.removeTap(onBus: 0)
            avEngine.stop()
            avEngine.reset()
        }
        sourceNode = nil
        engine = nil
        os_unfair_lock_lock(&stateLock)
        _voiceProcessingEnabled = false
        os_unfair_lock_unlock(&stateLock)
    }

    private func registerConfigurationObserver() {
        unregisterConfigurationObserver()
        guard let avEngine = engine else { return }
        configObserver = NotificationCenter.default.addObserver(
            forName: .AVAudioEngineConfigurationChange,
            object: avEngine,
            queue: nil
        ) { [weak self] _ in
            guard let self else { return }
            self.engineQueue.async { [weak self] in
                guard let self, self.isCurrentlyRunning(), !self.isBuildingEngine else { return }
                // Give VPIO ~1.5s to settle initial aggregate negotiation without triggering a spurious rebuild
                if Date().timeIntervalSince(self.engineStartTime) < 1.5 {
                    return
                }
                self.configDebounceWork?.cancel()
                let work = DispatchWorkItem { [weak self] in
                    self?.restartAudioGraphForRouteChange()
                }
                self.configDebounceWork = work
                self.engineQueue.asyncAfter(deadline: .now() + 0.45, execute: work)
            }
        }
    }

    private func unregisterConfigurationObserver() {
        configDebounceWork?.cancel()
        configDebounceWork = nil
        if let configObserver {
            NotificationCenter.default.removeObserver(configObserver)
        }
        configObserver = nil
    }

    // MARK: - UDP Receiver & Packet Dispatch (`netQueue`)

    private func startUdpReceiverOnNetQueue() {
        netQueue.async { [weak self] in
            guard let self else { return }
            self.readSource?.cancel()
            self.readSource = nil

            let fd = self.currentSocketFd()
            guard fd >= 0 else { return }

            let source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: self.netQueue)
            source.setEventHandler { [weak self] in
                self?.drainIncomingAudioPackets(fd: fd)
            }
            source.setCancelHandler {
                // Socket close handled explicitly on teardown
            }
            self.readSource = source
            source.resume()
        }
    }

    private func drainIncomingAudioPackets(fd: Int32) {
        var srcAddr = sockaddr_in()
        var addrLen = socklen_t(MemoryLayout<sockaddr_in>.size)

        while isCurrentlyRunning() {
            addrLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let bytesRead = recvPacketBuffer.withUnsafeMutableBytes { rawBuf -> Int in
                guard let base = rawBuf.baseAddress else { return -1 }
                return withUnsafeMutablePointer(to: &srcAddr) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        Darwin.recvfrom(fd, base, rawBuf.count, 0, sa, &addrLen)
                    }
                }
            }
            if bytesRead < 0 {
                if errno == EINTR { continue }
                break
            }
            if bytesRead == 0 { break }

            // Check relaxed matching: Conference multi-leg OR 1:1 peer known IPv4 / port
            let srcIpInt = srcAddr.sin_addr.s_addr
            let srcPort = UInt16(bigEndian: srcAddr.sin_port)

            os_unfair_lock_lock(&confLock)
            let isConf = _confHostMode
            let streamsSnapshot = isConf ? confStreams : []
            os_unfair_lock_unlock(&confLock)

            os_unfair_lock_lock(&stateLock)
            let hold = _isOnHold
            let v2 = _useV2Protocol
            let expectedPort = peerAudioPort
            let ipAllowed = allowedPeerIpAddrs.contains(srcIpInt)
            let portAllowed = expectedPort > 0 && srcPort == expectedPort
            os_unfair_lock_unlock(&stateLock)

            if isConf && !streamsSnapshot.isEmpty {
                if hold { continue }
                let matchedStream = streamsSnapshot.first { $0.allowedIps.contains(srcIpInt) && $0.expectedPort == srcPort }
                    ?? streamsSnapshot.first { $0.allowedIps.contains(srcIpInt) }
                    ?? streamsSnapshot.first { $0.expectedPort > 0 && $0.expectedPort == srcPort }
                guard let targetStream = matchedStream else {
                    os_unfair_lock_lock(&stateLock)
                    _rejectedPackets &+= 1
                    os_unfair_lock_unlock(&stateLock)
                    continue
                }
                if srcIpInt != 0 { targetStream.allowedIps.insert(srcIpInt) }
                routePacket(
                    bytesRead: bytesRead,
                    srcPort: srcPort,
                    v2: targetStream.isV2,
                    jb: targetStream.jitterBuffer,
                    ladder: targetStream.rateLadder
                )
                continue
            }

            let isAllowed = ipAllowed || portAllowed
            if !isAllowed {
                os_unfair_lock_lock(&stateLock)
                _rejectedPackets &+= 1
                os_unfair_lock_unlock(&stateLock)
                continue
            } else if !ipAllowed && srcIpInt != 0 {
                os_unfair_lock_lock(&stateLock)
                allowedPeerIpAddrs.insert(srcIpInt)
                os_unfair_lock_unlock(&stateLock)
            }
            if hold { continue }

            routePacket(bytesRead: bytesRead, srcPort: srcPort, v2: v2, jb: jitterBuffer, ladder: rateLadder)
        }
    }

    private func routePacket(
        bytesRead: Int,
        srcPort: UInt16,
        v2: Bool,
        jb: AdaptiveJitterBuffer,
        ladder: BitrateAdaptationLadder
    ) {
        // 0x52 Receiver Report
        if bytesRead == AdaptiveJitterBuffer.rrPacketBytes &&
            recvPacketBuffer[0] == AdaptiveJitterBuffer.rrPacketByte {
            let loss = Int(recvPacketBuffer[1])
            let jitter = (Int(recvPacketBuffer[2]) << 8) | Int(recvPacketBuffer[3])
            ladder.onReceiverReport(lossPercent: loss, jitterMs: jitter)
            return
        }

        if !v2 {
            guard bytesRead == AdaptiveJitterBuffer.v1PacketBytes else { return }
            os_unfair_lock_lock(&stateLock)
            _rxPackets &+= 1
            _rxBytes &+= UInt64(bytesRead)
            let logFirstRx = !_loggedFirstRx
            if logFirstRx { _loggedFirstRx = true }
            os_unfair_lock_unlock(&stateLock)
            if logFirstRx {
                AppLogger.shared.i(Self.tag, "First RX audio packet received (v1, \(bytesRead)B from port=\(srcPort))")
            }

            let seq: UInt32 = (UInt32(recvPacketBuffer[0]) << 24) |
                (UInt32(recvPacketBuffer[1]) << 16) |
                (UInt32(recvPacketBuffer[2]) << 8) |
                UInt32(recvPacketBuffer[3])
            let nowMs = Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000)
            jb.pushPacket(
                seq: seq,
                codecByte: AdaptiveJitterBuffer.codecPcm16,
                data: recvPacketBuffer,
                offset: AdaptiveJitterBuffer.v1HeaderBytes,
                length: AdaptiveJitterBuffer.frameBytes,
                frameDurationMs: AdaptiveJitterBuffer.frameDurationMs,
                arrivalMs: nowMs,
                isRedundancy: false
            )
            return
        }

        guard bytesRead >= AdaptiveJitterBuffer.v2HeaderBytes,
              recvPacketBuffer[0] == AdaptiveJitterBuffer.v2VersionByte else { return }

        let codecByte = recvPacketBuffer[1]
        let seq: UInt32 = (UInt32(recvPacketBuffer[2]) << 24) |
            (UInt32(recvPacketBuffer[3]) << 16) |
            (UInt32(recvPacketBuffer[4]) << 8) |
            UInt32(recvPacketBuffer[5])
        let payloadLen = (Int(recvPacketBuffer[6]) << 8) | Int(recvPacketBuffer[7])
        let payloadStart = AdaptiveJitterBuffer.v2HeaderBytes
        guard payloadLen > 0, payloadStart + payloadLen <= bytesRead else { return }

        os_unfair_lock_lock(&stateLock)
        _rxPackets &+= 1
        _rxBytes &+= UInt64(bytesRead)
        let logFirstRx = !_loggedFirstRx
        if logFirstRx { _loggedFirstRx = true }
        os_unfair_lock_unlock(&stateLock)
        if logFirstRx {
            AppLogger.shared.i(Self.tag, "First RX audio packet received (v2, \(bytesRead)B codec=\(codecByte) seq=\(seq) from port=\(srcPort))")
        }

        let nowMs = Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000)
        let durationMs = inferDurationMs(codecByte: codecByte, offset: payloadStart, length: payloadLen)
        jb.pushPacket(
            seq: seq,
            codecByte: codecByte,
            data: recvPacketBuffer,
            offset: payloadStart,
            length: payloadLen,
            frameDurationMs: durationMs,
            arrivalMs: nowMs,
            isRedundancy: false
        )

        // RED-lite recovery for seq - 1
        let redStart = payloadStart + payloadLen
        if seq > 0 && bytesRead >= redStart + 2 {
            let redLen = (Int(recvPacketBuffer[redStart]) << 8) | Int(recvPacketBuffer[redStart + 1])
            let redOffset = redStart + 2
            if redLen > 0 && redOffset + redLen <= bytesRead && jb.isSlotMissingOrFuture(seq: seq - 1) {
                let redDur = inferDurationMs(codecByte: codecByte, offset: redOffset, length: redLen)
                jb.pushPacket(
                    seq: seq - 1,
                    codecByte: codecByte,
                    data: recvPacketBuffer,
                    offset: redOffset,
                    length: redLen,
                    frameDurationMs: redDur,
                    arrivalMs: nowMs,
                    isRedundancy: true
                )
            }
        }
    }

    private func inferDurationMs(codecByte: UInt8, offset: Int, length: Int) -> Int {
        if codecByte == AdaptiveJitterBuffer.codecOpus {
            guard offset >= 0, offset + length <= recvPacketBuffer.count else {
                return AdaptiveJitterBuffer.frameDurationMs
            }
            let samples = recvPacketBuffer.withUnsafeBufferPointer { buf -> Int in
                guard let base = buf.baseAddress else { return AdaptiveJitterBuffer.frameSamples }
                return OpusDecoderWrapper.inferFrameSamples(
                    opusBytes: base.advanced(by: offset),
                    length: length,
                    fallback: AdaptiveJitterBuffer.frameSamples
                )
            }
            return min(max(samples / 16, 20), 60)
        }
        return min(max(length / AdaptiveJitterBuffer.bytesPerMs, 20), 60)
    }

    // MARK: - Capture Sender Loop (`sendQueue`)

    private func startSendLoopOnSendQueue(generation: UInt64, capBox: CaptureRingBox) {
        sendQueue.async { [weak self] in
            guard let self, self.isGenerationCurrent(generation) else { return }
            self.sendTimer?.cancel()
            let timer = DispatchSource.makeTimerSource(queue: self.sendQueue)
            timer.schedule(deadline: .now() + .milliseconds(20), repeating: .milliseconds(20), leeway: .milliseconds(2))
            timer.setEventHandler { [weak self] in
                self?.drainCaptureAndTransmit(generation: generation, capBox: capBox)
            }
            self.sendTimer = timer
            timer.resume()
        }
    }

    private func drainCaptureAndTransmit(generation: UInt64, capBox: CaptureRingBox) {
        guard isGenerationCurrent(generation), isCurrentlyRunning() else { return }
        if isOnHoldOnly() {
            var discard = [Int16](repeating: 0, count: 320)
            while capBox.availableRead() >= 320 {
                let popped = discard.withUnsafeMutableBufferPointer { buf -> Int in
                    guard let base = buf.baseAddress else { return 0 }
                    return capBox.pop(into: base, count: 320)
                }
                if popped <= 0 { break }
            }
            return
        }

        os_unfair_lock_lock(&confLock)
        let isConfHost = _confHostMode
        let streams = isConfHost ? confStreams : []
        os_unfair_lock_unlock(&confLock)

        os_unfair_lock_lock(&stateLock)
        let v2 = _useV2Protocol
        let useOpus = _activeCodecName == "opus"
        var destSin = peerSockAddr
        let fd = udpSocketFd
        let recorder = callRecorder
        os_unfair_lock_unlock(&stateLock)

        guard fd >= 0 else { return }

        if isConfHost && !streams.isEmpty {
            let nFrame = AdaptiveJitterBuffer.frameSamples
            while capBox.availableRead() >= nFrame && isGenerationCurrent(generation) {
                let popped = confLocalFrame.withUnsafeMutableBufferPointer { buf -> Int in
                    guard let base = buf.baseAddress else { return 0 }
                    return capBox.pop(into: base, count: nFrame)
                }
                guard popped == nFrame else { break }

                if let recorder {
                    confLocalFrame.withUnsafeBufferPointer { buf in
                        if let base = buf.baseAddress { recorder.pushLocal(samples: base, count: nFrame) }
                    }
                }

                for i in 0..<nFrame {
                    confMixTotal[i] = Int32(confLocalFrame[i])
                }
                for stream in streams {
                    pull20msFromConfStream(stream)
                    for i in 0..<nFrame {
                        confMixTotal[i] += Int32(stream.frame20ms[i])
                    }
                }

                for i in 0..<nFrame {
                    let r = min(max(confMixTotal[i] - Int32(confLocalFrame[i]), -32768), 32767)
                    confRemoteSum[i] = Int16(r)
                }
                if let recorder {
                    confRemoteSum.withUnsafeBufferPointer { buf in
                        if let base = buf.baseAddress { recorder.pushRemote(samples: base, count: nFrame) }
                    }
                }

                os_unfair_lock_lock(&confLock)
                if confPlayoutFrames.count >= 6 {
                    confPlayoutFrames.removeFirst()
                }
                confPlayoutFrames.append(confRemoteSum)
                os_unfair_lock_unlock(&confLock)

                for stream in streams where stream.destSin.sin_port != 0 && stream.destSin.sin_addr.s_addr != 0 {
                    for i in 0..<nFrame {
                        let mm = min(max(confMixTotal[i] - Int32(stream.frame20ms[i]), -32768), 32767)
                        confMixMinus[i] = Int16(mm)
                    }
                    sendConfStream20msFrame(fd: fd, stream: stream, samples: confMixMinus)
                }
            }
            return
        }

        guard destSin.sin_port != 0, destSin.sin_addr.s_addr != 0 else { return }

        let step = rateLadder.currentStep
        let samplesNeeded = v2 ? (step.frameMs / 20) * AdaptiveJitterBuffer.frameSamples : AdaptiveJitterBuffer.frameSamples
        let clampedSamples = min(max(samplesNeeded, AdaptiveJitterBuffer.frameSamples), AdaptiveJitterBuffer.maxPcmFrameSamples)

        while capBox.availableRead() >= clampedSamples && isGenerationCurrent(generation) {
            let popped = txSampleScratch.withUnsafeMutableBufferPointer { buf -> Int in
                guard let base = buf.baseAddress else { return 0 }
                return capBox.pop(into: base, count: clampedSamples)
            }
            guard popped == clampedSamples else { break }

            if let recorder {
                txSampleScratch.withUnsafeBufferPointer { buf in
                    if let base = buf.baseAddress { recorder.pushLocal(samples: base, count: clampedSamples) }
                }
            }

            let seq = sendSeq
            sendSeq &+= 1

            if !v2 {
                sendPacketBuffer[0] = UInt8((seq >> 24) & 0xFF)
                sendPacketBuffer[1] = UInt8((seq >> 16) & 0xFF)
                sendPacketBuffer[2] = UInt8((seq >> 8) & 0xFF)
                sendPacketBuffer[3] = UInt8(seq & 0xFF)
                for i in 0..<clampedSamples {
                    let le = txSampleScratch[i].littleEndian
                    let off = AdaptiveJitterBuffer.v1HeaderBytes + i * 2
                    sendPacketBuffer[off] = UInt8(truncatingIfNeeded: le)
                    sendPacketBuffer[off + 1] = UInt8(truncatingIfNeeded: le >> 8)
                }
                sendUdpDatagram(fd: fd, to: &destSin, length: AdaptiveJitterBuffer.v1PacketBytes)
                continue
            }

            let codecByte: UInt8
            let payloadLen: Int
            if useOpus, let enc = opusEncoder {
                if step.bitrateKbps != lastAppliedBitrate {
                    lastAppliedBitrate = step.bitrateKbps
                    enc.setBitrate(bps: step.bitrateKbps * 1000)
                }
                let loss = rateLadder.lastLossPercent
                if loss != lastAppliedLoss {
                    lastAppliedLoss = loss
                    enc.setExpectedPacketLoss(percent: max(loss, 5))
                }
                codecByte = AdaptiveJitterBuffer.codecOpus
                payloadLen = txSampleScratch.withUnsafeBufferPointer { sBuf -> Int in
                    guard let sBase = sBuf.baseAddress else { return 0 }
                    return primaryEncoded.withUnsafeMutableBufferPointer { dBuf -> Int in
                        guard let dBase = dBuf.baseAddress else { return 0 }
                        return enc.encode(pcmSamples: sBase, sampleCount: clampedSamples, into: dBase, maxBytes: dBuf.count)
                    }
                }
            } else {
                codecByte = AdaptiveJitterBuffer.codecPcm16
                payloadLen = clampedSamples * 2
                for i in 0..<clampedSamples {
                    let le = txSampleScratch[i].littleEndian
                    primaryEncoded[i * 2] = UInt8(truncatingIfNeeded: le)
                    primaryEncoded[i * 2 + 1] = UInt8(truncatingIfNeeded: le >> 8)
                }
            }
            guard payloadLen > 0, payloadLen <= primaryEncoded.count else { continue }

            let includeRed = rateLadder.shouldEnableRedLite ? prevEncodedLen : 0
            let totalLen = buildV2Packet(codecByte: codecByte, seq: seq, primaryLen: payloadLen, includeRed: includeRed)
            prevEncoded.replaceSubrange(0..<payloadLen, with: primaryEncoded[0..<payloadLen])
            prevEncodedLen = payloadLen
            sendUdpDatagram(fd: fd, to: &destSin, length: totalLen)
        }
    }

    private func pull20msFromConfStream(_ stream: ConfPeerStreamMac) {
        if stream.ringCount < AdaptiveJitterBuffer.frameSamples {
            var meta = AdaptiveJitterBuffer.PoppedSlot()
            stream.slotBytes.withUnsafeMutableBufferPointer { slotBuf in
                stream.nextOpusBytes.withUnsafeMutableBufferPointer { nextBuf in
                    guard let sBase = slotBuf.baseAddress else { return }
                    stream.jitterBuffer.popPacket(
                        outData: sBase,
                        maxOutLen: slotBuf.count,
                        outNextOpus: nextBuf.baseAddress,
                        maxNextOpusLen: nextBuf.count,
                        meta: &meta
                    )
                }
            }

            var decCount = 0
            if meta.present {
                if meta.codecByte == AdaptiveJitterBuffer.codecOpus, let dec = stream.decoder {
                    decCount = stream.slotBytes.withUnsafeBufferPointer { sBuf -> Int in
                        guard let sBase = sBuf.baseAddress else { return 0 }
                        return stream.decodedScratch.withUnsafeMutableBufferPointer { dBuf -> Int in
                            guard let dBase = dBuf.baseAddress else { return 0 }
                            return dec.decodeFrame(opusBytes: sBase, length: meta.length, into: dBase, maxSamples: dBuf.count)
                        }
                    }
                } else {
                    let count = min(meta.length / 2, stream.decodedScratch.count)
                    for i in 0..<count {
                        let lo = UInt16(stream.slotBytes[i * 2])
                        let hi = UInt16(stream.slotBytes[i * 2 + 1]) << 8
                        stream.decodedScratch[i] = Int16(bitPattern: lo | hi)
                    }
                    decCount = count
                }
                if decCount > 0 {
                    stream.lastDecodedSamples = min(max(decCount, AdaptiveJitterBuffer.frameSamples), AdaptiveJitterBuffer.maxPcmFrameSamples)
                }
            } else if stream.useOpus, let dec = stream.decoder {
                if meta.nextOpusPresent {
                    decCount = stream.nextOpusBytes.withUnsafeBufferPointer { nBuf -> Int in
                        guard let nBase = nBuf.baseAddress else { return 0 }
                        return stream.decodedScratch.withUnsafeMutableBufferPointer { dBuf -> Int in
                            guard let dBase = dBuf.baseAddress else { return 0 }
                            return dec.decodeFec(
                                nextOpusBytes: nBase,
                                length: meta.nextOpusLength,
                                missingSamples: stream.lastDecodedSamples,
                                into: dBase,
                                maxSamples: dBuf.count
                            )
                        }
                    }
                } else if stream.jitterBuffer.snapshotStats().highestSeqReceived > 0 {
                    decCount = stream.decodedScratch.withUnsafeMutableBufferPointer { dBuf -> Int in
                        guard let dBase = dBuf.baseAddress else { return 0 }
                        return dec.concealLoss(missingSamples: stream.lastDecodedSamples, into: dBase, maxSamples: dBuf.count)
                    }
                }
            }

            if decCount > 0 {
                let cap = stream.sampleRing.count
                let space = cap - stream.ringCount
                let toPush = min(decCount, space)
                for i in 0..<toPush {
                    let pos = (stream.ringRead + stream.ringCount) % cap
                    stream.sampleRing[pos] = stream.decodedScratch[i]
                    stream.ringCount += 1
                }
            }
        }

        let nFrame = AdaptiveJitterBuffer.frameSamples
        if stream.ringCount >= nFrame {
            let cap = stream.sampleRing.count
            for i in 0..<nFrame {
                stream.frame20ms[i] = stream.sampleRing[stream.ringRead]
                stream.ringRead = (stream.ringRead + 1) % cap
                stream.ringCount -= 1
            }
        } else {
            for i in 0..<nFrame {
                stream.frame20ms[i] = 0
            }
        }
    }

    private func sendConfStream20msFrame(fd: Int32, stream: ConfPeerStreamMac, samples: [Int16]) {
        let nFrame = AdaptiveJitterBuffer.frameSamples
        let seq = stream.sendSeq
        stream.sendSeq &+= 1

        if !stream.isV2 {
            stream.packetBuf[0] = UInt8((seq >> 24) & 0xFF)
            stream.packetBuf[1] = UInt8((seq >> 16) & 0xFF)
            stream.packetBuf[2] = UInt8((seq >> 8) & 0xFF)
            stream.packetBuf[3] = UInt8(seq & 0xFF)
            for i in 0..<nFrame {
                let le = samples[i].littleEndian
                let off = AdaptiveJitterBuffer.v1HeaderBytes + i * 2
                stream.packetBuf[off] = UInt8(truncatingIfNeeded: le)
                stream.packetBuf[off + 1] = UInt8(truncatingIfNeeded: le >> 8)
            }
            var sin = stream.destSin
            let sent = stream.packetBuf.withUnsafeBytes { rawBuf -> Int in
                guard let base = rawBuf.baseAddress else { return -1 }
                return withUnsafePointer(to: &sin) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        Darwin.sendto(fd, base, AdaptiveJitterBuffer.v1PacketBytes, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
            if sent > 0 {
                os_unfair_lock_lock(&stateLock)
                _txPackets &+= 1
                _txBytes &+= UInt64(sent)
                os_unfair_lock_unlock(&stateLock)
            }
            return
        }

        let step = stream.rateLadder.currentStep
        let codecByte: UInt8
        let payloadLen: Int
        if stream.useOpus, let enc = stream.encoder {
            if step.bitrateKbps != stream.lastAppliedBitrate {
                stream.lastAppliedBitrate = step.bitrateKbps
                enc.setBitrate(bps: step.bitrateKbps * 1000)
            }
            let loss = stream.rateLadder.lastLossPercent
            if loss != stream.lastAppliedLoss {
                stream.lastAppliedLoss = loss
                enc.setExpectedPacketLoss(percent: max(loss, 5))
            }
            codecByte = AdaptiveJitterBuffer.codecOpus
            payloadLen = samples.withUnsafeBufferPointer { sBuf -> Int in
                guard let sBase = sBuf.baseAddress else { return 0 }
                return stream.primaryEncoded.withUnsafeMutableBufferPointer { dBuf -> Int in
                    guard let dBase = dBuf.baseAddress else { return 0 }
                    return enc.encode(pcmSamples: sBase, sampleCount: nFrame, into: dBase, maxBytes: dBuf.count)
                }
            }
        } else {
            codecByte = AdaptiveJitterBuffer.codecPcm16
            payloadLen = nFrame * 2
            for i in 0..<nFrame {
                let le = samples[i].littleEndian
                stream.primaryEncoded[i * 2] = UInt8(truncatingIfNeeded: le)
                stream.primaryEncoded[i * 2 + 1] = UInt8(truncatingIfNeeded: le >> 8)
            }
        }
        guard payloadLen > 0, payloadLen <= stream.primaryEncoded.count else { return }

        stream.packetBuf[0] = AdaptiveJitterBuffer.v2VersionByte
        stream.packetBuf[1] = codecByte
        stream.packetBuf[2] = UInt8((seq >> 24) & 0xFF)
        stream.packetBuf[3] = UInt8((seq >> 16) & 0xFF)
        stream.packetBuf[4] = UInt8((seq >> 8) & 0xFF)
        stream.packetBuf[5] = UInt8(seq & 0xFF)
        stream.packetBuf[6] = UInt8((payloadLen >> 8) & 0xFF)
        stream.packetBuf[7] = UInt8(payloadLen & 0xFF)
        stream.packetBuf.replaceSubrange(
            AdaptiveJitterBuffer.v2HeaderBytes..<(AdaptiveJitterBuffer.v2HeaderBytes + payloadLen),
            with: stream.primaryEncoded[0..<payloadLen]
        )
        var total = AdaptiveJitterBuffer.v2HeaderBytes + payloadLen
        let includeRed = stream.rateLadder.shouldEnableRedLite ? stream.prevEncodedLen : 0
        if includeRed > 0 && total + 2 + includeRed <= 1400 {
            stream.packetBuf[total] = UInt8((includeRed >> 8) & 0xFF)
            stream.packetBuf[total + 1] = UInt8(includeRed & 0xFF)
            stream.packetBuf.replaceSubrange((total + 2)..<(total + 2 + includeRed), with: stream.prevEncoded[0..<includeRed])
            total += 2 + includeRed
        }
        stream.prevEncoded.replaceSubrange(0..<payloadLen, with: stream.primaryEncoded[0..<payloadLen])
        stream.prevEncodedLen = payloadLen

        var sin = stream.destSin
        let sent = stream.packetBuf.withUnsafeBytes { rawBuf -> Int in
            guard let base = rawBuf.baseAddress else { return -1 }
            return withUnsafePointer(to: &sin) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                    Darwin.sendto(fd, base, total, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }
        if sent > 0 {
            os_unfair_lock_lock(&stateLock)
            _txPackets &+= 1
            _txBytes &+= UInt64(sent)
            os_unfair_lock_unlock(&stateLock)
        }
    }

    private func buildV2Packet(codecByte: UInt8, seq: UInt32, primaryLen: Int, includeRed: Int) -> Int {
        sendPacketBuffer[0] = AdaptiveJitterBuffer.v2VersionByte
        sendPacketBuffer[1] = codecByte
        sendPacketBuffer[2] = UInt8((seq >> 24) & 0xFF)
        sendPacketBuffer[3] = UInt8((seq >> 16) & 0xFF)
        sendPacketBuffer[4] = UInt8((seq >> 8) & 0xFF)
        sendPacketBuffer[5] = UInt8(seq & 0xFF)
        sendPacketBuffer[6] = UInt8((primaryLen >> 8) & 0xFF)
        sendPacketBuffer[7] = UInt8(primaryLen & 0xFF)
        sendPacketBuffer.replaceSubrange(
            AdaptiveJitterBuffer.v2HeaderBytes..<(AdaptiveJitterBuffer.v2HeaderBytes + primaryLen),
            with: primaryEncoded[0..<primaryLen]
        )

        var total = AdaptiveJitterBuffer.v2HeaderBytes + primaryLen
        if includeRed > 0 && total + 2 + includeRed <= 1400 {
            sendPacketBuffer[total] = UInt8((includeRed >> 8) & 0xFF)
            sendPacketBuffer[total + 1] = UInt8(includeRed & 0xFF)
            sendPacketBuffer.replaceSubrange((total + 2)..<(total + 2 + includeRed), with: prevEncoded[0..<includeRed])
            total += 2 + includeRed
        }
        return total
    }

    private func sendUdpDatagram(fd: Int32, to dest: inout sockaddr_in, length: Int) {
        let sent = sendPacketBuffer.withUnsafeBytes { rawBuf -> Int in
            guard let base = rawBuf.baseAddress else { return -1 }
            return withUnsafePointer(to: &dest) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                    Darwin.sendto(fd, base, length, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }
        if sent > 0 {
            os_unfair_lock_lock(&stateLock)
            _txPackets &+= 1
            _txBytes &+= UInt64(sent)
            let logFirstTx = !_loggedFirstTx
            if logFirstTx { _loggedFirstTx = true }
            os_unfair_lock_unlock(&stateLock)
            if logFirstTx {
                AppLogger.shared.i(Self.tag, "First TX audio packet sent (\(sent)B to \(peerEndpointDisplay))")
            }
        }
    }

    // MARK: - Decode & Resample Playout Loop (`decodeQueue` -> `PlayoutRingBox`)

    private func startDecodeLoopOnDecodeQueue(generation: UInt64, playBox: PlayoutRingBox, isAudioTest: Bool) {
        decodeQueue.async { [weak self] in
            guard let self, self.isGenerationCurrent(generation) else { return }
            self.decodeTimer?.cancel()
            let timer = DispatchSource.makeTimerSource(queue: self.decodeQueue)
            timer.schedule(deadline: .now() + .milliseconds(10), repeating: .milliseconds(20), leeway: .milliseconds(2))
            timer.setEventHandler { [weak self] in
                guard let self, self.isGenerationCurrent(generation) else { return }
                if isAudioTest {
                    self.pumpAudioTestLoopbackTone(playBox: playBox)
                } else {
                    self.pumpDecodedAudioToPlayoutRing(playBox: playBox)
                }
            }
            self.decodeTimer = timer
            timer.resume()
        }
    }

    private func pumpAudioTestLoopbackTone(playBox: PlayoutRingBox) {
        let maxFloatBufferSamples = Int((resamplerRate > 0 ? resamplerRate : 48_000.0) * 0.08)
        while playBox.availableRead() < maxFloatBufferSamples {
            let sr = AdaptiveJitterBuffer.sampleRate
            let step = (2.0 * Double.pi * 660.0) / sr
            let isChimeWindow = (testToneTick % 75) < 12 // Short 240 ms chime every 1.5s
            testToneTick += 1
            for i in 0..<AdaptiveJitterBuffer.frameSamples {
                if isChimeWindow {
                    let env = min(Double(i) / 40.0, 1.0)
                    let val = sin(testTonePhase) * 3200.0 * env
                    decodedInt16Scratch[i] = Int16(val)
                    testTonePhase += step
                } else {
                    decodedInt16Scratch[i] = 0
                }
            }
            pushDecoded16kPcmToPlayout(sampleCount: AdaptiveJitterBuffer.frameSamples, playBox: playBox)
        }
    }

    private func pumpDecodedAudioToPlayoutRing(playBox: PlayoutRingBox) {
        if isOnHoldOnly() { return }
        let outRate = resamplerRate > 0 ? resamplerRate : 48_000.0
        let targetLeadFloatSamples = Int(outRate * 0.08) // Keep <= 80 ms queued in playout ring

        os_unfair_lock_lock(&confLock)
        let isConf = _confHostMode
        let nextConfFrame: [Int16]? = (isConf && !confPlayoutFrames.isEmpty) ? confPlayoutFrames.removeFirst() : nil
        os_unfair_lock_unlock(&confLock)

        if isConf {
            var frameOpt = nextConfFrame
            while let frame = frameOpt {
                let count = min(frame.count, decodedInt16Scratch.count)
                for i in 0..<count {
                    decodedInt16Scratch[i] = frame[i]
                }
                pushDecoded16kPcmToPlayout(sampleCount: count, playBox: playBox)
                if playBox.availableRead() >= targetLeadFloatSamples {
                    break
                }
                os_unfair_lock_lock(&confLock)
                frameOpt = !confPlayoutFrames.isEmpty ? confPlayoutFrames.removeFirst() : nil
                os_unfair_lock_unlock(&confLock)
            }
            return
        }

        while playBox.availableRead() < targetLeadFloatSamples {
            var meta = AdaptiveJitterBuffer.PoppedSlot()
            popSlotBytes.withUnsafeMutableBufferPointer { slotBuf in
                peekNextOpusBytes.withUnsafeMutableBufferPointer { nextBuf in
                    guard let sBase = slotBuf.baseAddress else { return }
                    self.jitterBuffer.popPacket(
                        outData: sBase,
                        maxOutLen: slotBuf.count,
                        outNextOpus: nextBuf.baseAddress,
                        maxNextOpusLen: nextBuf.count,
                        meta: &meta
                    )
                }
            }

            var playSamples = 0
            if meta.present {
                if meta.codecByte == AdaptiveJitterBuffer.codecOpus, let dec = opusDecoder {
                    playSamples = popSlotBytes.withUnsafeBufferPointer { sBuf -> Int in
                        guard let sBase = sBuf.baseAddress else { return 0 }
                        return decodedInt16Scratch.withUnsafeMutableBufferPointer { outBuf -> Int in
                            guard let oBase = outBuf.baseAddress else { return 0 }
                            return dec.decodeFrame(opusBytes: sBase, length: meta.length, into: oBase, maxSamples: outBuf.count)
                        }
                    }
                } else {
                    let count = min(meta.length / 2, decodedInt16Scratch.count)
                    for i in 0..<count {
                        let lo = UInt16(popSlotBytes[i * 2])
                        let hi = UInt16(popSlotBytes[i * 2 + 1]) << 8
                        decodedInt16Scratch[i] = Int16(bitPattern: lo | hi)
                    }
                    playSamples = count
                }
                if playSamples > 0 {
                    lastDecodedSamples = min(max(playSamples, AdaptiveJitterBuffer.frameSamples), AdaptiveJitterBuffer.maxPcmFrameSamples)
                }
            } else if isOpusActive(), let dec = opusDecoder {
                // Attempt In-Band FEC if seq + 1 carries Opus, else PLC (data = nil)
                if meta.nextOpusPresent {
                    playSamples = peekNextOpusBytes.withUnsafeBufferPointer { nBuf -> Int in
                        guard let nBase = nBuf.baseAddress else { return 0 }
                        return decodedInt16Scratch.withUnsafeMutableBufferPointer { outBuf -> Int in
                            guard let oBase = outBuf.baseAddress else { return 0 }
                            return dec.decodeFec(
                                nextOpusBytes: nBase,
                                length: meta.nextOpusLength,
                                missingSamples: lastDecodedSamples,
                                into: oBase,
                                maxSamples: outBuf.count
                            )
                        }
                    }
                    if playSamples > 0 {
                        os_unfair_lock_lock(&stateLock)
                        _fecRecovered &+= 1
                        os_unfair_lock_unlock(&stateLock)
                    }
                } else {
                    // Only run PLC if jitterBuffer has already started receiving frames (prevents noise during prebuffer pause)
                    let snap = jitterBuffer.snapshotStats()
                    if snap.highestSeqReceived > 0 {
                        playSamples = decodedInt16Scratch.withUnsafeMutableBufferPointer { outBuf -> Int in
                            guard let oBase = outBuf.baseAddress else { return 0 }
                            return dec.concealLoss(missingSamples: lastDecodedSamples, into: oBase, maxSamples: outBuf.count)
                        }
                        if playSamples > 0 {
                            os_unfair_lock_lock(&stateLock)
                            _plcConcealed &+= 1
                            os_unfair_lock_unlock(&stateLock)
                        }
                    }
                }
            }

            if playSamples <= 0 {
                // Push 20ms silence only when ring is low so jitterBuffer catches up without growing delay
                if playBox.availableRead() >= Int(outRate * 0.025) {
                    break
                }
                let silenceCount = AdaptiveJitterBuffer.frameSamples
                for i in 0..<silenceCount { decodedInt16Scratch[i] = 0 }
                pushDecoded16kPcmToPlayout(sampleCount: silenceCount, playBox: playBox)
                break
            }

            pushDecoded16kPcmToPlayout(sampleCount: playSamples, playBox: playBox)
            os_unfair_lock_lock(&stateLock)
            let rec = callRecorder
            os_unfair_lock_unlock(&stateLock)
            if let rec {
                decodedInt16Scratch.withUnsafeBufferPointer { buf in
                    if let base = buf.baseAddress {
                        rec.pushRemote(samples: base, count: playSamples)
                    }
                }
            }
        }
    }

    private func pushDecoded16kPcmToPlayout(sampleCount: Int, playBox: PlayoutRingBox) {
        guard sampleCount > 0,
              let conv = playoutResampler,
              let inBuf = resamplerInBuffer,
              let outBuf = resamplerOutBuffer,
              let dst16 = inBuf.int16ChannelData?[0] else { return }

        let safeSamples = min(sampleCount, Int(inBuf.frameCapacity))
        decodedInt16Scratch.withUnsafeBufferPointer { srcBuf in
            if let sBase = srcBuf.baseAddress {
                dst16.initialize(from: sBase, count: safeSamples)
            }
        }
        inBuf.frameLength = AVAudioFrameCount(safeSamples)

        let ratio = (resamplerRate > 0 ? resamplerRate : 48_000.0) / AdaptiveJitterBuffer.sampleRate
        let expectedOut = AVAudioFrameCount(ceil(Double(safeSamples) * ratio)) + 16
        outBuf.frameLength = min(expectedOut, outBuf.frameCapacity)

        var fed = false
        var err: NSError?
        let status = conv.convert(to: outBuf, error: &err) { _, outStatus in
            if fed {
                outStatus.pointee = .noDataNow
                return nil
            }
            fed = true
            outStatus.pointee = .haveData
            return inBuf
        }
        guard status != .error, err == nil,
              outBuf.frameLength > 0,
              let outFloatPtr = outBuf.floatChannelData?[0] else {
            conv.reset()
            return
        }
        _ = playBox.push(outFloatPtr, count: Int(outBuf.frameLength))
    }

    // MARK: - Telemetry & Receiver Reports (`netQueue`)

    private func startStatsAndRRTimerOnNetQueue(generation: UInt64) {
        netQueue.async { [weak self] in
            guard let self, self.isGenerationCurrent(generation) else { return }
            self.statsTimer?.cancel()
            let timer = DispatchSource.makeTimerSource(queue: self.netQueue)
            timer.schedule(deadline: .now() + .milliseconds(250), repeating: .milliseconds(250), leeway: .milliseconds(50))
            var tickCount = 0
            var rrBuf = [UInt8](repeating: 0, count: AdaptiveJitterBuffer.rrPacketBytes)

            timer.setEventHandler { [weak self] in
                guard let self, self.isGenerationCurrent(generation), self.isCurrentlyRunning() else { return }
                tickCount += 1

                let snap = self.jitterBuffer.snapshotStats()
                let step = self.rateLadder.currentStep
                let redOn = self.rateLadder.shouldEnableRedLite

                os_unfair_lock_lock(&self.stateLock)
                var debug = AudioDebugStats()
                debug.txPackets = self._txPackets
                debug.rxPackets = self._rxPackets
                debug.txBytes = self._txBytes
                debug.rxBytes = self._rxBytes
                debug.rejectedPackets = self._rejectedPackets
                debug.lossPercent = self.qualityMonitor.emaLossPercent
                debug.jitterMs = self.qualityMonitor.emaJitterMs
                debug.jitterTargetMs = snap.targetDepthMs
                debug.bitrateKbps = step.bitrateKbps
                debug.frameMs = step.frameMs
                debug.codecName = self._activeCodecName
                debug.micLevel = self._micLevel
                debug.redEnabled = redOn
                debug.voiceProcessingEnabled = self._voiceProcessingEnabled
                debug.localAudioPort = self._localAudioPort
                debug.peerEndpoint = self.peerEndpointDisplay
                debug.fecRecoveredPackets = self._fecRecovered
                debug.plcConcealedFrames = self._plcConcealed
                let isTest = self._isAudioTestRunning
                let v2 = self._useV2Protocol
                let fd = self.udpSocketFd
                var destSin = self.peerSockAddr
                os_unfair_lock_unlock(&self.stateLock)

                if tickCount % 4 == 0 && !isTest {
                    let nowSec = Date().timeIntervalSinceReferenceDate
                    let displayed = self.qualityMonitor.update(
                        lossPercent: snap.packetLossPercent,
                        jitterMs: snap.jitterMs,
                        nowSeconds: nowSec
                    )
                    debug.lossPercent = self.qualityMonitor.emaLossPercent
                    debug.jitterMs = self.qualityMonitor.emaJitterMs

                    let metrics = MacAudioRuntimeMetrics(
                        quality: displayed,
                        packetLossPercent: debug.lossPercent,
                        jitterMs: debug.jitterMs,
                        bitrateKbps: step.bitrateKbps,
                        frameMs: step.frameMs
                    )

                    if fd >= 0 {
                        os_unfair_lock_lock(&self.confLock)
                        let isConf = self._confHostMode
                        let streams = isConf ? self.confStreams : []
                        os_unfair_lock_unlock(&self.confLock)

                        if isConf && !streams.isEmpty {
                            for stream in streams where stream.isV2 && stream.destSin.sin_port != 0 && stream.destSin.sin_addr.s_addr != 0 {
                                let legSnap = stream.jitterBuffer.snapshotStats()
                                rrBuf[0] = AdaptiveJitterBuffer.rrPacketByte
                                rrBuf[1] = UInt8(min(max(Int(legSnap.packetLossPercent.rounded()), 0), 100))
                                let jit = min(max(Int(legSnap.jitterMs.rounded()), 0), 65535)
                                rrBuf[2] = UInt8((jit >> 8) & 0xFF)
                                rrBuf[3] = UInt8(jit & 0xFF)
                                let hiSeq = legSnap.highestSeqReceived
                                rrBuf[4] = UInt8((hiSeq >> 24) & 0xFF)
                                rrBuf[5] = UInt8((hiSeq >> 16) & 0xFF)
                                rrBuf[6] = UInt8((hiSeq >> 8) & 0xFF)
                                rrBuf[7] = UInt8(hiSeq & 0xFF)
                                var sSin = stream.destSin
                                rrBuf.withUnsafeBytes { rawBuf in
                                    guard let base = rawBuf.baseAddress else { return }
                                    withUnsafePointer(to: &sSin) { ptr in
                                        ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                                            _ = Darwin.sendto(fd, base, rrBuf.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                                        }
                                    }
                                }
                            }
                        } else if v2 && destSin.sin_port != 0 && destSin.sin_addr.s_addr != 0 {
                            rrBuf[0] = AdaptiveJitterBuffer.rrPacketByte
                            rrBuf[1] = UInt8(min(max(Int(snap.packetLossPercent.rounded()), 0), 100))
                            let jit = min(max(Int(snap.jitterMs.rounded()), 0), 65535)
                            rrBuf[2] = UInt8((jit >> 8) & 0xFF)
                            rrBuf[3] = UInt8(jit & 0xFF)
                            let hiSeq = snap.highestSeqReceived
                            rrBuf[4] = UInt8((hiSeq >> 24) & 0xFF)
                            rrBuf[5] = UInt8((hiSeq >> 16) & 0xFF)
                            rrBuf[6] = UInt8((hiSeq >> 8) & 0xFF)
                            rrBuf[7] = UInt8(hiSeq & 0xFF)
                            rrBuf.withUnsafeBytes { rawBuf in
                                guard let base = rawBuf.baseAddress else { return }
                                withUnsafePointer(to: &destSin) { ptr in
                                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                                        _ = Darwin.sendto(fd, base, rrBuf.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                                    }
                                }
                            }
                        }
                    }

                    DispatchQueue.main.async { [weak self] in
                        self?.onRuntimeMetrics?(metrics)
                    }
                }

                DispatchQueue.main.async { [weak self] in
                    self?.onDebugStats?(debug)
                }
            }
            self.statsTimer = timer
            timer.resume()
        }
    }

    // MARK: - Permissions

    public static func microphoneAuthorizationStatus() -> AVAuthorizationStatus {
        AVCaptureDevice.authorizationStatus(for: .audio)
    }

    public static func requestMicrophonePermission(completion: @escaping (Bool) -> Void) {
        switch AVCaptureDevice.authorizationStatus(for: .audio) {
        case .authorized:
            completion(true)
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .audio) { granted in
                DispatchQueue.main.async { completion(granted) }
            }
        case .denied, .restricted:
            completion(false)
        @unknown default:
            completion(false)
        }
    }

    public static func isMicrophoneAuthorized() -> Bool {
        AVCaptureDevice.authorizationStatus(for: .audio) == .authorized
    }

    // MARK: - Helpers

    private func closeSocketLocked() {
        if let src = readSource {
            let fd = udpSocketFd
            readSource = nil
            os_unfair_lock_lock(&stateLock)
            udpSocketFd = -1
            _localAudioPort = 0
            os_unfair_lock_unlock(&stateLock)
            src.setCancelHandler {
                if fd >= 0 { Darwin.close(fd) }
            }
            src.cancel()
        } else {
            os_unfair_lock_lock(&stateLock)
            let fd = udpSocketFd
            udpSocketFd = -1
            _localAudioPort = 0
            os_unfair_lock_unlock(&stateLock)
            if fd >= 0 { Darwin.close(fd) }
        }
    }

    private func currentSocketFd() -> Int32 {
        os_unfair_lock_lock(&stateLock)
        defer { os_unfair_lock_unlock(&stateLock) }
        return udpSocketFd
    }

    private func isCurrentlyRunning() -> Bool {
        os_unfair_lock_lock(&stateLock)
        defer { os_unfair_lock_unlock(&stateLock) }
        return _isRunning
    }

    private func isGenerationCurrent(_ gen: UInt64) -> Bool {
        os_unfair_lock_lock(&stateLock)
        defer { os_unfair_lock_unlock(&stateLock) }
        return _activeGeneration == gen
    }

    private func isOpusActive() -> Bool {
        os_unfair_lock_lock(&stateLock)
        defer { os_unfair_lock_unlock(&stateLock) }
        return _useV2Protocol && _activeCodecName == "opus"
    }

    private func activeCodecLabel() -> String {
        os_unfair_lock_lock(&stateLock)
        defer { os_unfair_lock_unlock(&stateLock) }
        return _activeCodecName
    }

    private func isVoiceProcessingActive() -> Bool {
        os_unfair_lock_lock(&stateLock)
        defer { os_unfair_lock_unlock(&stateLock) }
        return _voiceProcessingEnabled
    }

    private func isMutedOrHold() -> Bool {
        os_unfair_lock_lock(&stateLock)
        defer { os_unfair_lock_unlock(&stateLock) }
        return _isMuted || _isOnHold
    }

    private func isOnHoldOnly() -> Bool {
        os_unfair_lock_lock(&stateLock)
        defer { os_unfair_lock_unlock(&stateLock) }
        return _isOnHold
    }

    private func setMicLevel(_ level: Float) {
        os_unfair_lock_lock(&stateLock)
        _micLevel = level
        os_unfair_lock_unlock(&stateLock)
    }
}

@inline(__always)
private func vDSPZero(_ ptr: UnsafeMutablePointer<Float>, count: Int) {
    for i in 0..<count {
        ptr[i] = 0
    }
}
