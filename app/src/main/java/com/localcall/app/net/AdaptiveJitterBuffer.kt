package com.localcall.app.net

import com.localcall.app.model.CallQuality
import kotlin.math.abs
import kotlin.math.roundToInt

data class AudioQualityStats(
    val quality: CallQuality = CallQuality.GOOD,
    val packetLossPercent: Float = 0f,
    val jitterMs: Float = 0f,
    val highestSeqReceived: Long = 0L,
    val targetDepthMs: Int = 60
)

/**
 * Fixed-allocation adaptive jitter buffer (60..200 ms) holding encoded or PCM16 frames,
 * supporting Opus In-Band FEC lookahead peek and RED-lite missing-slot recovery without
 * artificial jitter spikes when frame durations switch (20 -> 40 -> 60 ms).
 */
class AdaptiveJitterBuffer(
    private val maxSlotBytes: Int = MAX_PCM_FRAME_BYTES,
    private val defaultFrameDurationMs: Int = FRAME_DURATION_MS
) {
    data class PoppedSlot(
        var present: Boolean = false,
        var codecByte: Byte = CODEC_PCM16,
        var length: Int = 0,
        var frameDurationMs: Int = FRAME_DURATION_MS,
        var nextOpusPresent: Boolean = false,
        var nextOpusLength: Int = 0
    )

    private val slots = Array(SLOT_COUNT) { ByteArray(maxSlotBytes) }
    private val slotLengths = IntArray(SLOT_COUNT) { 0 }
    private val slotSeq = LongArray(SLOT_COUNT) { -1L }
    private val slotCodec = ByteArray(SLOT_COUNT) { CODEC_PCM16 }
    private val slotDurationMs = IntArray(SLOT_COUNT) { FRAME_DURATION_MS }
    private val slotValid = BooleanArray(SLOT_COUNT) { false }

    private var initialized = false
    private var primed = false
    private var nextPlaySeq = 0L
    private var highestSeq = -1L

    private var targetDepthMs = MIN_TARGET_DEPTH_MS
    private var smoothedJitterMs = 0f
    private var lastArrivalMs = -1L
    private var lastFrameDurationMs = FRAME_DURATION_MS
    private var stableReportsInRow = 0

    private var windowReceived = 0
    private var windowLost = 0
    private var lastLossPercent = 0f

    @Synchronized
    fun reset() {
        slotSeq.fill(-1L)
        slotLengths.fill(0)
        slotCodec.fill(CODEC_PCM16)
        slotDurationMs.fill(FRAME_DURATION_MS)
        slotValid.fill(false)
        initialized = false
        primed = false
        nextPlaySeq = 0L
        highestSeq = -1L
        targetDepthMs = MIN_TARGET_DEPTH_MS
        smoothedJitterMs = 0f
        lastArrivalMs = -1L
        lastFrameDurationMs = FRAME_DURATION_MS
        stableReportsInRow = 0
        windowReceived = 0
        windowLost = 0
        lastLossPercent = 0f
    }

    @Synchronized
    fun push(
        seq: Long,
        source: ByteArray,
        offset: Int,
        length: Int,
        arrivalMs: Long,
        isRedundancy: Boolean = false
    ) {
        val inferredDur = (length / BYTES_PER_MS).coerceIn(FRAME_DURATION_MS, 60)
        pushPacket(
            seq = seq,
            codecByte = CODEC_PCM16,
            source = source,
            offset = offset,
            length = length,
            frameDurationMs = inferredDur,
            arrivalMs = arrivalMs,
            isRedundancy = isRedundancy
        )
    }

    @Synchronized
    fun pushPacket(
        seq: Long,
        codecByte: Byte,
        source: ByteArray,
        offset: Int,
        length: Int,
        frameDurationMs: Int,
        arrivalMs: Long,
        isRedundancy: Boolean = false
    ) {
        if (seq < 0L || seq > UINT32_MAX || length <= 0 || length > maxSlotBytes) return
        val safeDur = frameDurationMs.coerceIn(FRAME_DURATION_MS, 60)

        if (!isRedundancy) {
            if (lastArrivalMs >= 0L) {
                val arrivalDelta = arrivalMs - lastArrivalMs
                val transitDelta = abs(arrivalDelta - lastFrameDurationMs).toFloat()
                smoothedJitterMs += (transitDelta - smoothedJitterMs) / 16f
                updateTargetDepthLocked()
            }
            lastArrivalMs = arrivalMs
            lastFrameDurationMs = safeDur
        }

        if (!initialized) {
            if (isRedundancy) return
            initialized = true
            nextPlaySeq = seq
            highestSeq = seq
        } else {
            if (seq < nextPlaySeq) return
            if (seq > highestSeq) {
                if (seq - highestSeq > SLOT_COUNT) {
                    slotValid.fill(false)
                    nextPlaySeq = seq
                    primed = false
                }
                highestSeq = seq
            }
        }

        val index = (seq and SLOT_MASK.toLong()).toInt()
        if (isRedundancy && slotValid[index] && slotSeq[index] == seq) {
            return
        }

        System.arraycopy(source, offset, slots[index], 0, length)
        slotLengths[index] = length
        slotSeq[index] = seq
        slotCodec[index] = codecByte
        slotDurationMs[index] = safeDur
        slotValid[index] = true
        if (!isRedundancy) {
            windowReceived++
        }

        if (!primed && bufferedDurationMsLocked() >= targetDepthMs) {
            primed = true
        }
    }

    @Synchronized
    fun isSlotMissingOrFuture(seq: Long): Boolean {
        if (!initialized || seq < nextPlaySeq) return false
        val index = (seq and SLOT_MASK.toLong()).toInt()
        return !(slotValid[index] && slotSeq[index] == seq)
    }

    /**
     * Pops next sequential slot into `outData` (and optionally peeks `seq + 1` Opus bytes into `outNextOpus`
     * so caller can invoke Opus in-band FEC when `present == false`).
     */
    @Synchronized
    fun popPacket(
        outData: ByteArray,
        outNextOpus: ByteArray?,
        metaOut: PoppedSlot
    ) {
        metaOut.present = false
        metaOut.length = 0
        metaOut.nextOpusPresent = false
        metaOut.nextOpusLength = 0

        if (!initialized || !primed) {
            metaOut.frameDurationMs = defaultFrameDurationMs
            return
        }

        val maxBufferedMs = (targetDepthMs + 120).coerceAtMost(MAX_BUFFER_HOLD_MS)
        while (highestSeq > nextPlaySeq && bufferedSpanMsLocked() > maxBufferedMs) {
            val skipIdx = (nextPlaySeq and SLOT_MASK.toLong()).toInt()
            if (slotValid[skipIdx] && slotSeq[skipIdx] == nextPlaySeq) {
                slotValid[skipIdx] = false
            }
            nextPlaySeq++
        }

        val idx = (nextPlaySeq and SLOT_MASK.toLong()).toInt()
        if (slotValid[idx] && slotSeq[idx] == nextPlaySeq) {
            val len = slotLengths[idx].coerceAtMost(outData.size)
            System.arraycopy(slots[idx], 0, outData, 0, len)
            metaOut.present = true
            metaOut.codecByte = slotCodec[idx]
            metaOut.length = len
            metaOut.frameDurationMs = slotDurationMs[idx]
            slotValid[idx] = false
            nextPlaySeq++
        } else {
            metaOut.frameDurationMs = lastFrameDurationMs
            if (highestSeq >= nextPlaySeq) {
                windowLost++
                // Check if seq + 1 carries an Opus packet for In-Band FEC recovery
                val lookSeq = nextPlaySeq + 1L
                val lookIdx = (lookSeq and SLOT_MASK.toLong()).toInt()
                if (outNextOpus != null &&
                    slotValid[lookIdx] &&
                    slotSeq[lookIdx] == lookSeq &&
                    slotCodec[lookIdx] == CODEC_OPUS
                ) {
                    val fLen = slotLengths[lookIdx].coerceAtMost(outNextOpus.size)
                    System.arraycopy(slots[lookIdx], 0, outNextOpus, 0, fLen)
                    metaOut.nextOpusPresent = true
                    metaOut.nextOpusLength = fLen
                }
                nextPlaySeq++
            } else {
                primed = false
            }
        }
    }

    /**
     * Convenience helper preserving compatibility for PCM16-only callers/tests.
     */
    @Synchronized
    fun popFrame(destination: ByteArray): Int {
        val meta = PoppedSlot()
        popPacket(destination, null, meta)
        return if (meta.present) meta.length else 0
    }

    @Synchronized
    fun pop(destination: ByteArray): Boolean = popFrame(destination) > 0

    @Synchronized
    fun currentTargetDepthMs(): Int = targetDepthMs

    @Synchronized
    fun snapshotStats(): AudioQualityStats {
        val total = windowReceived + windowLost
        if (total >= 25) {
            lastLossPercent = (windowLost * 100f) / total.toFloat()
            if (total >= 100) {
                windowReceived /= 2
                windowLost /= 2
            }
        }
        val loss = lastLossPercent
        val jitter = smoothedJitterMs
        val quality = CallQualityMonitor.classify(loss, jitter)
        return AudioQualityStats(
            quality = quality,
            packetLossPercent = loss,
            jitterMs = jitter,
            highestSeqReceived = highestSeq.coerceAtLeast(0L),
            targetDepthMs = targetDepthMs
        )
    }

    private fun updateTargetDepthLocked() {
        val desired = when {
            smoothedJitterMs <= 12f -> 60
            smoothedJitterMs <= 25f -> 80
            smoothedJitterMs <= 42f -> 120
            smoothedJitterMs <= 65f -> 160
            else -> MAX_TARGET_DEPTH_MS
        }.coerceIn(MIN_TARGET_DEPTH_MS, MAX_TARGET_DEPTH_MS)

        if (desired > targetDepthMs) {
            // Expand fast on jitter spike to stop drops
            targetDepthMs = desired
            stableReportsInRow = 0
        } else if (desired < targetDepthMs) {
            // Shrink slowly to prevent oscillation
            stableReportsInRow++
            if (stableReportsInRow >= 40) {
                targetDepthMs = (targetDepthMs - 20).coerceAtLeast(MIN_TARGET_DEPTH_MS)
                stableReportsInRow = 0
            }
        } else {
            stableReportsInRow = 0
        }
    }

    private fun bufferedDurationMsLocked(): Int {
        var ms = 0
        var seq = nextPlaySeq
        while (seq <= highestSeq) {
            val idx = (seq and SLOT_MASK.toLong()).toInt()
            if (slotValid[idx] && slotSeq[idx] == seq) {
                ms += slotDurationMs[idx]
            }
            seq++
        }
        return ms
    }

    private fun bufferedSpanMsLocked(): Int {
        if (highestSeq < nextPlaySeq) return 0
        val count = (highestSeq - nextPlaySeq + 1).toInt().coerceAtMost(SLOT_COUNT)
        return count * lastFrameDurationMs
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_DURATION_MS = 20
        const val FRAME_SAMPLES = 320
        const val FRAME_BYTES = 640
        const val BYTES_PER_MS = 32
        const val MAX_PCM_FRAME_SAMPLES = 960
        const val MAX_PCM_FRAME_BYTES = 1920 // 60 ms @ 16 kHz mono 16-bit

        const val V1_HEADER_BYTES = 4
        const val V1_PACKET_BYTES = V1_HEADER_BYTES + FRAME_BYTES // 644 bytes

        const val V2_VERSION_BYTE: Byte = 0x02
        const val V2_HEADER_BYTES = 8
        const val CODEC_PCM16: Byte = 0x00
        const val CODEC_OPUS: Byte = 0x01
        const val RR_PACKET_BYTE: Byte = 0x52 // 'R'
        const val RR_PACKET_BYTES = 8

        const val UINT32_MAX = 0xFFFFFFFFL

        const val MIN_TARGET_DEPTH_MS = 60
        const val MAX_TARGET_DEPTH_MS = 200
        private const val MAX_BUFFER_HOLD_MS = 360

        private const val SLOT_COUNT = 64
        private const val SLOT_MASK = SLOT_COUNT - 1
    }
}
