package com.localcall.app

import com.localcall.app.model.CallQuality
import com.localcall.app.net.AdaptiveJitterBuffer
import com.localcall.app.net.BitrateAdaptationLadder
import com.localcall.app.net.CallQualityMonitor
import com.localcall.app.net.OpusAudioDecoder
import com.localcall.app.net.OpusAudioEncoder
import com.localcall.app.net.OpusCapability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class AdaptiveJitterBufferTest {

    @Test
    fun `v2 constants and RED-lite slot filling work cleanly`() {
        assertEquals(8, AdaptiveJitterBuffer.V2_HEADER_BYTES)
        assertEquals(0x02.toByte(), AdaptiveJitterBuffer.V2_VERSION_BYTE)
        assertEquals(0x52.toByte(), AdaptiveJitterBuffer.RR_PACKET_BYTE)
        assertEquals(60, AdaptiveJitterBuffer.MIN_TARGET_DEPTH_MS)
        assertEquals(200, AdaptiveJitterBuffer.MAX_TARGET_DEPTH_MS)

        val jb = AdaptiveJitterBuffer()
        val f0 = ByteArray(640) { 10 }
        val f1Red = ByteArray(640) { 20 }
        val f2 = ByteArray(640) { 30 }
        val out = ByteArray(1920)

        jb.push(100L, f0, 0, f0.size, arrivalMs = 1000L)
        jb.push(102L, f2, 0, f2.size, arrivalMs = 1040L)
        assertTrue(jb.isSlotMissingOrFuture(101L))
        // Recover missing frame 101 via RED-lite redundancy carried in packet 102
        jb.push(101L, f1Red, 0, f1Red.size, arrivalMs = 1040L, isRedundancy = true)
        assertFalse(jb.isSlotMissingOrFuture(101L))

        assertEquals(640, jb.popFrame(out))
        assertEquals(10.toByte(), out[0])
        assertEquals(640, jb.popFrame(out))
        assertEquals(20.toByte(), out[0])
        assertEquals(640, jb.popFrame(out))
        assertEquals(30.toByte(), out[0])
    }

    @Test
    fun `jitter buffer expands up to 200ms on high jitter and peeks Opus FEC`() {
        val jb = AdaptiveJitterBuffer()
        val meta = AdaptiveJitterBuffer.PoppedSlot()
        val pkt = ByteArray(60) { 0x48 }
        val nextFec = ByteArray(1920)
        val outPkt = ByteArray(1920)

        // Inject high arrival jitter -> buffer depth should adapt above 100 ms up toward 200 ms
        var t = 1000L
        for (seq in 0L..12L) {
            if (seq != 3L) {
                t += if (seq % 2L == 0L) 160L else 10L
                jb.pushPacket(
                    seq = seq,
                    codecByte = AdaptiveJitterBuffer.CODEC_OPUS,
                    source = pkt,
                    offset = 0,
                    length = pkt.size,
                    frameDurationMs = 20,
                    arrivalMs = t
                )
            } else {
                t += 20L
            }
        }
        assertTrue(jb.currentTargetDepthMs() in 80..200)

        // Advance until missing seq 3; verify nextOpusPresent (seq 4) is returned for In-Band FEC
        repeat(3) { jb.popPacket(outPkt, nextFec, meta) }
        jb.popPacket(outPkt, nextFec, meta)
        assertFalse(meta.present)
        assertTrue(meta.nextOpusPresent)
        assertEquals(pkt.size, meta.nextOpusLength)
    }

    @Test
    fun `concentus pure-java Opus supports 20 40 60ms encode decode FEC and PLC`() {
        assertTrue(OpusCapability.isSupported())
        val enc = OpusAudioEncoder()
        val dec = OpusAudioDecoder()
        assertTrue(enc.start(16_000))
        assertTrue(dec.start())
        enc.setExpectedPacketLoss(25)

        for (ms in listOf(20, 40, 60)) {
            val samples = ms * 16
            val pcmIn = ByteArray(samples * 2)
            for (i in 0 until samples) {
                val v = (sin(i * 0.14) * 7000.0).toInt().toShort()
                pcmIn[i * 2] = (v.toInt() and 0xFF).toByte()
                pcmIn[i * 2 + 1] = ((v.toInt() ushr 8) and 0xFF).toByte()
            }
            val encoded = ByteArray(512)
            val encBytes = enc.encodeFrame(pcmIn, 0, samples, encoded)
            assertTrue("Expected non-empty Opus frame for ${ms}ms", encBytes > 0)

            val pcmOut = ByteArray(1920)
            val decBytes = dec.decodeFrame(encoded, 0, encBytes, pcmOut)
            assertEquals(samples * 2, decBytes)

            val fecBytes = dec.decodeFec(encoded, 0, encBytes, samples, pcmOut)
            assertEquals(samples * 2, fecBytes)

            val plcBytes = dec.concealLoss(samples, pcmOut)
            assertEquals(samples * 2, plcBytes)
        }
        enc.stop()
        dec.stop()
    }

    @Test
    fun `quality monitor applies 5s EMA and 3s sustained hysteresis`() {
        val qm = CallQualityMonitor(emaWindowSeconds = 5f, hysteresisMs = 3_000L)
        assertEquals(CallQuality.GOOD, qm.update(0f, 5f, 1_000L))

        assertEquals(CallQuality.GOOD, qm.update(15f, 10f, 2_000L))
        assertEquals(CallQuality.GOOD, qm.update(15f, 10f, 3_000L))

        var label = CallQuality.GOOD
        for (t in 4_000L..12_000L step 1_000L) {
            label = qm.update(15f, 10f, t)
        }
        assertTrue(label == CallQuality.FAIR || label == CallQuality.POOR)
    }

    @Test
    fun `bitrate ladder steps down after 1 bad report and up after 10 good reports`() {
        val ladder = BitrateAdaptationLadder(isOpus = true)
        assertEquals(BitrateAdaptationLadder.Step(24, 20), ladder.currentStep)

        assertEquals(BitrateAdaptationLadder.Step(16, 20), ladder.onReceiverReport(6, 10))
        assertTrue(ladder.shouldEnableRedLite)
        assertEquals(BitrateAdaptationLadder.Step(12, 20), ladder.onReceiverReport(6, 10))
        assertEquals(BitrateAdaptationLadder.Step(8, 20), ladder.onReceiverReport(6, 10))
        assertEquals(BitrateAdaptationLadder.Step(8, 40), ladder.onReceiverReport(6, 10))
        assertEquals(BitrateAdaptationLadder.Step(8, 60), ladder.onReceiverReport(6, 10))

        repeat(9) {
            assertEquals(BitrateAdaptationLadder.Step(8, 60), ladder.onReceiverReport(0, 5))
        }
        assertEquals(BitrateAdaptationLadder.Step(8, 40), ladder.onReceiverReport(0, 5))
    }
}
