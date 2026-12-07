package com.localcall.app

import com.localcall.app.model.BatteryMode
import com.localcall.app.net.DiscoveryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryPolicyTest {

    @Test
    fun `adaptive heartbeat intervals match battery mode specification`() {
        // Fast mode: always 5s
        assertEquals(5_000L, DiscoveryPolicy.computeHeartbeatIntervalMs(BatteryMode.FAST, true, false, false))
        assertEquals(5_000L, DiscoveryPolicy.computeHeartbeatIntervalMs(BatteryMode.FAST, false, true, false))

        // Balanced mode: 5s screen on, 30s screen off, 60s Doze
        assertEquals(5_000L, DiscoveryPolicy.computeHeartbeatIntervalMs(BatteryMode.BALANCED, true, false, false))
        assertEquals(30_000L, DiscoveryPolicy.computeHeartbeatIntervalMs(BatteryMode.BALANCED, false, false, false))
        assertEquals(60_000L, DiscoveryPolicy.computeHeartbeatIntervalMs(BatteryMode.BALANCED, false, true, false))

        // Eco mode: 60s when screen off / UI closed, 15s while screen on & UI open
        assertEquals(15_000L, DiscoveryPolicy.computeHeartbeatIntervalMs(BatteryMode.ECO, true, false, true))
        assertEquals(60_000L, DiscoveryPolicy.computeHeartbeatIntervalMs(BatteryMode.ECO, false, false, false))
    }

    @Test
    fun `multicast lock held only when screen on or manual refresh active`() {
        assertFalse(DiscoveryPolicy.shouldHoldMulticastLock(BatteryMode.FAST, false, true, false))
        assertTrue(DiscoveryPolicy.shouldHoldMulticastLock(BatteryMode.BALANCED, true, true, false))
        assertFalse(DiscoveryPolicy.shouldHoldMulticastLock(BatteryMode.BALANCED, true, false, false))
        assertTrue(DiscoveryPolicy.shouldHoldMulticastLock(BatteryMode.BALANCED, true, false, true))
        assertFalse(DiscoveryPolicy.shouldHoldMulticastLock(BatteryMode.ECO, true, true, false))
        assertTrue(DiscoveryPolicy.shouldHoldMulticastLock(BatteryMode.ECO, true, true, true))
    }

    @Test
    fun `eco mode runs NSD discovery only when UI open or refreshing`() {
        assertFalse(DiscoveryPolicy.shouldRunNsdDiscovery(BatteryMode.ECO, true, false, false))
        assertTrue(DiscoveryPolicy.shouldRunNsdDiscovery(BatteryMode.ECO, true, true, false))
        assertTrue(DiscoveryPolicy.shouldRunNsdDiscovery(BatteryMode.ECO, true, false, true))
        assertTrue(DiscoveryPolicy.shouldRunNsdDiscovery(BatteryMode.BALANCED, true, false, false))
        assertFalse(DiscoveryPolicy.shouldRunNsdDiscovery(BatteryMode.BALANCED, false, true, true))
    }

    @Test
    fun `peer expiry equals 3x current heartbeat interval`() {
        assertEquals(15_000L, DiscoveryPolicy.computePeerExpiryMs(5_000L))
        assertEquals(90_000L, DiscoveryPolicy.computePeerExpiryMs(30_000L))
        assertEquals(180_000L, DiscoveryPolicy.computePeerExpiryMs(60_000L))
    }
}
