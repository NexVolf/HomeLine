package com.localcall.app.net

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusPacketInfo
import io.github.jaredmdobson.concentus.OpusSignal

/**
 * Pure-Java Concentus Opus wrapper (16 kHz mono, VOIP mode, VBR, In-Band FEC on, DTX off).
 * Works across all Android API levels (26+) and JVM unit tests with zero NDK/MediaCodec quirks.
 */
object OpusCapability {
    fun isSupported(): Boolean = true

    fun localSupportedCodecs(): List<String> = listOf("opus", "pcm16")
}

class OpusAudioEncoder {
    private var encoder: OpusEncoder? = null

    fun start(initialBitrateBps: Int = 24_000): Boolean {
        stop()
        return runCatching {
            val enc = OpusEncoder(
                AdaptiveJitterBuffer.SAMPLE_RATE,
                1,
                OpusApplication.OPUS_APPLICATION_VOIP
            ).apply {
                bitrate = initialBitrateBps
                useVBR = true
                useInbandFEC = true
                useDTX = false
                complexity = 5
                signalType = OpusSignal.OPUS_SIGNAL_VOICE
                packetLossPercent = 5
            }
            encoder = enc
            true
        }.getOrDefault(false)
    }

    fun setBitrate(bps: Int) {
        encoder?.let { enc ->
            runCatching { enc.bitrate = bps.coerceIn(6_000, 64_000) }
        }
    }

    fun setExpectedPacketLoss(lossPercent: Int) {
        encoder?.let { enc ->
            runCatching { enc.packetLossPercent = lossPercent.coerceIn(0, 50) }
        }
    }

    /**
     * Encodes `frameSamples` (320=20ms, 640=40ms, 960=60ms) of 16-bit LE PCM into a single RFC 6716 Opus packet.
     */
    fun encodeFrame(
        pcmBytes: ByteArray,
        pcmOffset: Int,
        frameSamples: Int,
        outOpus: ByteArray
    ): Int {
        val enc = encoder ?: return 0
        return runCatching {
            enc.encode(pcmBytes, pcmOffset, frameSamples, outOpus, 0, outOpus.size)
        }.getOrDefault(0)
    }

    fun stop() {
        encoder = null
    }
}

class OpusAudioDecoder {
    private var decoder: OpusDecoder? = null

    fun start(): Boolean {
        stop()
        return runCatching {
            decoder = OpusDecoder(AdaptiveJitterBuffer.SAMPLE_RATE, 1)
            true
        }.getOrDefault(false)
    }

    /**
     * Decodes a received Opus packet into 16-bit LE PCM bytes. Returns byte count (`samples * 2`).
     */
    fun decodeFrame(opusBytes: ByteArray, offset: Int, length: Int, outPcm: ByteArray): Int {
        val dec = decoder ?: return 0
        val maxSamples = (outPcm.size / 2).coerceAtMost(AdaptiveJitterBuffer.MAX_PCM_FRAME_SAMPLES)
        return runCatching {
            val samples = dec.decode(opusBytes, offset, length, outPcm, 0, maxSamples, false)
            (samples.coerceAtLeast(0) * 2).coerceAtMost(outPcm.size)
        }.getOrDefault(0)
    }

    /**
     * Reconstructs a missing frame using the in-band LBRR/FEC data inside `nextOpusBytes`.
     */
    fun decodeFec(
        nextOpusBytes: ByteArray,
        offset: Int,
        length: Int,
        missingSamples: Int,
        outPcm: ByteArray
    ): Int {
        val dec = decoder ?: return 0
        val targetSamples = missingSamples.coerceIn(
            AdaptiveJitterBuffer.FRAME_SAMPLES,
            AdaptiveJitterBuffer.MAX_PCM_FRAME_SAMPLES
        )
        return runCatching {
            val samples = dec.decode(nextOpusBytes, offset, length, outPcm, 0, targetSamples, true)
            (samples.coerceAtLeast(0) * 2).coerceAtMost(outPcm.size)
        }.getOrDefault(0)
    }

    /**
     * Runs Opus Packet Loss Concealment (PLC) when both the frame and FEC are unavailable.
     */
    fun concealLoss(missingSamples: Int, outPcm: ByteArray): Int {
        val dec = decoder ?: return 0
        val targetSamples = missingSamples.coerceIn(
            AdaptiveJitterBuffer.FRAME_SAMPLES,
            AdaptiveJitterBuffer.MAX_PCM_FRAME_SAMPLES
        )
        return runCatching {
            val samples = dec.decode(null, 0, 0, outPcm, 0, targetSamples, false)
            (samples.coerceAtLeast(0) * 2).coerceAtMost(outPcm.size)
        }.getOrDefault(0)
    }

    fun inferFrameSamples(opusBytes: ByteArray, offset: Int, length: Int, fallback: Int): Int {
        return runCatching {
            OpusPacketInfo.getNumSamples(opusBytes, offset, length, AdaptiveJitterBuffer.SAMPLE_RATE)
                .takeIf { it in 160..AdaptiveJitterBuffer.MAX_PCM_FRAME_SAMPLES } ?: fallback
        }.getOrDefault(fallback)
    }

    fun stop() {
        decoder = null
    }
}
