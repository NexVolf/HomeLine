import COpusCtl
import Foundation

/// Thread-safe libopus wrapper (via element-hq/opus-swift 0.8.4 YbridOpus + COpusCtl).
/// Supports 16 kHz mono VOIP encoding (20/40/60 ms, 6-64 kbps VBR, In-Band FEC on, DTX off)
/// and stateful decoding with In-Band FEC (`decode_fec = 1`) and Packet Loss Concealment (PLC).
public enum OpusCapability {
    public static func isSupported() -> Bool {
        true
    }

    public static func localSupportedCodecs() -> [String] {
        ["opus", "pcm16"]
    }

    public static func libraryVersion() -> String {
        String(cString: lc_opus_version())
    }
}

public final class OpusEncoderWrapper {
    private var handle: UnsafeMutableRawPointer?
    private var currentBitrateBps: Int32 = 24_000
    private var currentLossPerc: Int32 = 5

    public init?(sampleRate: Int32 = 16_000, channels: Int32 = 1, initialBitrateBps: Int = 24_000) {
        let clampedBitrate = Int32(min(max(initialBitrateBps, 6_000), 64_000))
        guard let enc = lc_opus_encoder_create(sampleRate, channels, clampedBitrate, 5) else {
            return nil
        }
        self.handle = enc
        self.currentBitrateBps = clampedBitrate
        self.currentLossPerc = 5
    }

    deinit {
        if let handle {
            lc_opus_encoder_destroy(handle)
        }
    }

    public func setBitrate(bps: Int) {
        guard let handle else { return }
        let clamped = Int32(min(max(bps, 6_000), 64_000))
        guard clamped != currentBitrateBps else { return }
        currentBitrateBps = clamped
        _ = lc_opus_encoder_set_bitrate(handle, clamped)
    }

    public func setExpectedPacketLoss(percent: Int) {
        guard let handle else { return }
        let clamped = Int32(min(max(percent, 0), 50))
        guard clamped != currentLossPerc else { return }
        currentLossPerc = clamped
        _ = lc_opus_encoder_set_packet_loss(handle, clamped)
    }

    /// Encodes `sampleCount` (320=20ms, 640=40ms, 960=60ms) 16-bit PCM samples into `outBytes`.
    public func encode(
        pcmSamples: UnsafePointer<Int16>,
        sampleCount: Int,
        into outBytes: UnsafeMutablePointer<UInt8>,
        maxBytes: Int
    ) -> Int {
        guard let handle, sampleCount > 0, maxBytes > 0 else { return 0 }
        let encoded = lc_opus_encode(handle, pcmSamples, Int32(sampleCount), outBytes, Int32(maxBytes))
        return encoded > 0 ? Int(encoded) : 0
    }
}

public final class OpusDecoderWrapper {
    private var handle: UnsafeMutableRawPointer?

    public init?(sampleRate: Int32 = 16_000, channels: Int32 = 1) {
        guard let dec = lc_opus_decoder_create(sampleRate, channels) else {
            return nil
        }
        self.handle = dec
    }

    deinit {
        if let handle {
            lc_opus_decoder_destroy(handle)
        }
    }

    /// Decodes a normal Opus packet (`decode_fec = 0`). Returns decoded PCM16 sample count.
    public func decodeFrame(
        opusBytes: UnsafePointer<UInt8>,
        length: Int,
        into outSamples: UnsafeMutablePointer<Int16>,
        maxSamples: Int
    ) -> Int {
        guard let handle, length > 0, maxSamples > 0 else { return 0 }
        let decoded = lc_opus_decode(handle, opusBytes, Int32(length), outSamples, Int32(maxSamples), 0)
        return decoded > 0 ? Int(decoded) : 0
    }

    /// Recovers a missing frame using In-Band FEC (`decode_fec = 1`) carried by `nextOpusBytes`.
    /// Returns recovered PCM16 sample count.
    public func decodeFec(
        nextOpusBytes: UnsafePointer<UInt8>,
        length: Int,
        missingSamples: Int,
        into outSamples: UnsafeMutablePointer<Int16>,
        maxSamples: Int
    ) -> Int {
        guard let handle, length > 0, maxSamples > 0 else { return 0 }
        let target = min(max(missingSamples, 160), min(maxSamples, AdaptiveJitterBuffer.maxPcmFrameSamples))
        let decoded = lc_opus_decode(handle, nextOpusBytes, Int32(length), outSamples, Int32(target), 1)
        return decoded > 0 ? Int(decoded) : 0
    }

    /// Generates Packet Loss Concealment (PLC) samples (`data = nil`) when neither packet nor FEC is present.
    public func concealLoss(
        missingSamples: Int,
        into outSamples: UnsafeMutablePointer<Int16>,
        maxSamples: Int
    ) -> Int {
        guard let handle, maxSamples > 0 else { return 0 }
        let target = min(max(missingSamples, 160), min(maxSamples, AdaptiveJitterBuffer.maxPcmFrameSamples))
        let decoded = lc_opus_decode(handle, nil, 0, outSamples, Int32(target), 0)
        return decoded > 0 ? Int(decoded) : 0
    }

    public static func inferFrameSamples(opusBytes: UnsafePointer<UInt8>, length: Int, fallback: Int) -> Int {
        guard length > 0 else { return fallback }
        let n = Int(lc_opus_packet_get_nb_samples(opusBytes, Int32(length), Int32(AdaptiveJitterBuffer.sampleRate)))
        if (160...AdaptiveJitterBuffer.maxPcmFrameSamples).contains(n) {
            return n
        }
        return fallback
    }
}
