package com.localcall.app

import com.localcall.app.net.LinkQualityTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkQualityTrackerTest {

    @Test
    fun `raw score follows RTT and probe loss penalties accurately`() {
        assertEquals(4, LinkQualityTracker.scoreProbeSample(rttMs = 15L, lossPercent = 0f, consecutiveMisses = 0))
        assertEquals(3, LinkQualityTracker.scoreProbeSample(rttMs = 65L, lossPercent = 0f, consecutiveMisses = 0))
        assertEquals(2, LinkQualityTracker.scoreProbeSample(rttMs = 180L, lossPercent = 0f, consecutiveMisses = 0))
        assertEquals(1, LinkQualityTracker.scoreProbeSample(rttMs = 340L, lossPercent = 0f, consecutiveMisses = 0))

        // Loss over last 10 probes: >10% = -1, >30% = -2 total
        assertEquals(3, LinkQualityTracker.scoreProbeSample(rttMs = 20L, lossPercent = 15f, consecutiveMisses = 0))
        assertEquals(2, LinkQualityTracker.scoreProbeSample(rttMs = 20L, lossPercent = 35f, consecutiveMisses = 0))

        // 2 consecutive missed replies -> 0 bars (offline)
        assertEquals(0, LinkQualityTracker.scoreProbeSample(rttMs = null, lossPercent = 20f, consecutiveMisses = 2))
    }

    @Test
    fun `hysteresis prevents sudden bar drop until sustained for 3 seconds`() {
        var now = 1_000L
        val tracker = LinkQualityTracker(
            clockMs = { now },
            emaAlpha = 1.0f, // isolate hysteresis behavior cleanly
            hysteresisMs = 3_000L
        )

        // Initial probe sets bars immediately
        assertEquals(4, tracker.recordProbeSample("p1", rttMs = 18L, nowMs = now))

        // Sudden bad sample at t=2s starts hysteresis timer without immediate flicker
        now = 2_000L
        assertEquals(4, tracker.recordProbeSample("p1", rttMs = 320L, nowMs = now))

        // Still under 3s -> retains 4
        now = 4_500L
        assertEquals(4, tracker.recordProbeSample("p1", rttMs = 320L, nowMs = now))

        // At >= 3s sustained (5000 - 2000 == 3000ms) -> drops to 1
        now = 5_000L
        assertEquals(1, tracker.recordProbeSample("p1", rttMs = 320L, nowMs = now))

        // 2 consecutive missed replies force 0 immediately
        now = 6_000L
        tracker.recordProbeSample("p1", rttMs = null, nowMs = now)
        now = 7_000L
        assertEquals(0, tracker.recordProbeSample("p1", rttMs = null, nowMs = now))
    }

    @Test
    fun `active call RR metrics override idle probes safely`() {
        var now = 10_000L
        val tracker = LinkQualityTracker(
            clockMs = { now },
            emaAlpha = 1.0f,
            hysteresisMs = 3_000L
        )
        assertEquals(4, tracker.updateFromActiveCall("p2", lossPercent = 0.5f, jitterMs = 10f, nowMs = now))

        now = 11_000L
        assertEquals(4, tracker.updateFromActiveCall("p2", lossPercent = 18f, jitterMs = 80f, nowMs = now))

        now = 14_100L
        val degraded = tracker.updateFromActiveCall("p2", lossPercent = 18f, jitterMs = 80f, nowMs = now)
        assertTrue("Expected degraded call bars <= 2, got $degraded", degraded <= 2)
    }
}
