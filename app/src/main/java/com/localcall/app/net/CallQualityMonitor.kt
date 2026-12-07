package com.localcall.app.net

import com.localcall.app.model.CallQuality

/**
 * Computes a 5-second Exponential Moving Average of loss & jitter and applies
 * 3-second sustained hysteresis before changing the user-visible quality label.
 */
class CallQualityMonitor(
    private val emaWindowSeconds: Float = 5f,
    private val hysteresisMs: Long = 3_000L
) {
    private var emaInitialized = false
    private var lastUpdateMs = 0L

    var emaLossPercent: Float = 0f
        private set
    var emaJitterMs: Float = 0f
        private set

    var displayedQuality: CallQuality = CallQuality.GOOD
        private set

    private var pendingQuality: CallQuality? = null
    private var pendingSinceMs: Long = 0L

    @Synchronized
    fun reset() {
        emaInitialized = false
        lastUpdateMs = 0L
        emaLossPercent = 0f
        emaJitterMs = 0f
        displayedQuality = CallQuality.GOOD
        pendingQuality = null
        pendingSinceMs = 0L
    }

    @Synchronized
    fun update(lossPercent: Float, jitterMs: Float, nowMs: Long): CallQuality {
        val clampedLoss = lossPercent.coerceIn(0f, 100f)
        val clampedJitter = jitterMs.coerceAtLeast(0f)

        if (!emaInitialized) {
            emaInitialized = true
            lastUpdateMs = nowMs
            emaLossPercent = clampedLoss
            emaJitterMs = clampedJitter
        } else {
            val dtSec = ((nowMs - lastUpdateMs).coerceIn(100L, 5_000L)) / 1000f
            lastUpdateMs = nowMs
            val alpha = (dtSec / emaWindowSeconds).coerceIn(0.05f, 1.0f)
            emaLossPercent += alpha * (clampedLoss - emaLossPercent)
            emaJitterMs += alpha * (clampedJitter - emaJitterMs)
        }

        val rawLabel = classify(emaLossPercent, emaJitterMs)
        if (rawLabel == displayedQuality) {
            pendingQuality = null
        } else if (pendingQuality != rawLabel) {
            pendingQuality = rawLabel
            pendingSinceMs = nowMs
        } else if (nowMs - pendingSinceMs >= hysteresisMs) {
            displayedQuality = rawLabel
            pendingQuality = null
        }

        return displayedQuality
    }

    companion object {
        fun classify(lossPercent: Float, jitterMs: Float): CallQuality {
            return when {
                lossPercent > 10f || jitterMs > 90f -> CallQuality.POOR
                lossPercent >= 3f || jitterMs > 45f -> CallQuality.FAIR
                else -> CallQuality.GOOD
            }
        }
    }
}

/**
 * Adapts sender bitrate (24k -> 16k -> 12k -> 8k) and frame size (20 -> 40 -> 60 ms)
 * from 1s Receiver Reports: fast step-down (1 bad report), slow step-up (10 good reports).
 */
class BitrateAdaptationLadder(private val isOpus: Boolean) {
    data class Step(val bitrateKbps: Int, val frameMs: Int)

    private val steps: List<Step> = if (isOpus) {
        listOf(
            Step(24, 20),
            Step(16, 20),
            Step(12, 20),
            Step(8, 20),
            Step(8, 40),
            Step(8, 60)
        )
    } else {
        listOf(
            Step(256, 20),
            Step(256, 40),
            Step(256, 60)
        )
    }

    private var stepIndex = 0
    private var consecutiveGoodReports = 0

    var lastReportedLossPercent: Int = 0
        private set

    val currentStep: Step
        @Synchronized get() = steps[stepIndex]

    val shouldEnableRedLite: Boolean
        @Synchronized get() = lastReportedLossPercent > 5

    @Synchronized
    fun reset() {
        stepIndex = 0
        consecutiveGoodReports = 0
        lastReportedLossPercent = 0
    }

    @Synchronized
    fun onReceiverReport(lossPercent: Int, jitterMs: Int): Step {
        lastReportedLossPercent = lossPercent.coerceIn(0, 100)
        val isBad = lastReportedLossPercent >= 5 || jitterMs >= 45
        val isGood = lastReportedLossPercent < 2 && jitterMs < 25

        if (isBad) {
            consecutiveGoodReports = 0
            if (stepIndex < steps.lastIndex) {
                stepIndex++
            }
        } else if (isGood) {
            consecutiveGoodReports++
            if (consecutiveGoodReports >= 10) {
                consecutiveGoodReports = 0
                if (stepIndex > 0) {
                    stepIndex--
                }
            }
        } else {
            consecutiveGoodReports = 0
        }
        return steps[stepIndex]
    }
}
