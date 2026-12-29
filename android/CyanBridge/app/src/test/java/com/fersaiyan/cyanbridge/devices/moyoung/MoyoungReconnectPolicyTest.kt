package com.fersaiyan.cyanbridge.devices.moyoung

import com.fersaiyan.cyanbridge.shared.ui.accessible.GlassesLink
import com.fersaiyan.cyanbridge.shared.ui.accessible.glassesLink
import org.junit.Assert.*
import org.junit.Test

class MoyoungReconnectPolicyTest {
    @Test fun lateAudioCancelAfterAnswerLeavesSessionAlive() {
        val stream = MoyoungDialoguePcm { 0L }
        stream.begin(true)
        stream.offer(byteArrayOf(1, 0))
        stream.finish(cancelled = false)
        assertFalse(Bv300Continuity.cancelSession(stream.isStreaming(), false, false, false))
        stream.begin(true)
        assertTrue(Bv300Continuity.cancelSession(stream.isStreaming(), false, false, false))
        assertFalse(Bv300Continuity.cancelSession(true, false, true, false))
    }

    @Test fun failedReconnectBudgetIsBounded() {
        assertEquals(listOf(3000L, 6000L, 12000L, null), (0..3).map { Bv300Continuity.retryDelay(it) })
    }

    @Test fun headsetCanRecoverAgainWithoutBleDisconnect() {
        val r = Bv300MicRecovery()
        assertFalse(r.shouldSwitch(0, true, true, true))
        assertTrue(r.shouldSwitch(2000, true, true, true))
        assertFalse(r.shouldSwitch(9999, true, true, true))
        assertFalse(r.shouldSwitch(10000, true, true, true))
        assertTrue(r.shouldSwitch(12000, true, true, true))
        assertFalse(r.shouldSwitch(22000, true, true, true))
        assertFalse(r.shouldSwitch(42000, true, true, true))
        assertTrue(r.shouldSwitch(44000, true, true, true))
    }
    @Test fun recoveryWaitsForIdleAndNeverLoopsOnFailedHeadset() {
        val r = Bv300MicRecovery()
        assertFalse(r.shouldSwitch(0, true, true, true))
        assertFalse(r.shouldSwitch(2000, true, true, false))
        assertFalse(r.shouldSwitch(3000, true, true, true))
        assertTrue(r.shouldSwitch(5000, true, true, true))
        assertFalse(r.shouldSwitch(9000, true, true, true))
        assertFalse(r.shouldSwitch(10000, false, true, true))
        assertFalse(r.shouldSwitch(11000, true, true, true))
        assertTrue(r.shouldSwitch(13000, true, true, true))
    }
    @Test fun missingHeadsetNeverSwitchesAwayFromButton() {
        val r = Bv300MicRecovery()
        repeat(10) { assertFalse(r.shouldSwitch(it * 1000L, true, false, true)) }
    }
    @Test fun `BV300 prefixed connected is not disconnected in accessibility mode`() {
        assertEquals(GlassesLink.CONNECTED, glassesLink("MoYoung / W620 connected"))
        assertEquals(GlassesLink.CONNECTED, glassesLink("Connected"))
        assertEquals(GlassesLink.DISCONNECTED, glassesLink("MoYoung / W620 disconnected."))
        assertEquals(GlassesLink.CONNECTING, glassesLink("Connecting to MoYoung / W620"))
        assertEquals(GlassesLink.DISCONNECTED, glassesLink("MoYoung connection failed: BLE timeout"))
    }

    @Test fun `manual and periodic attempts share an in-flight or ready link`() {
        assertTrue(MoyoungReconnectPolicy.reuse("AB:CD", "ab:cd", true, false))
        assertTrue(MoyoungReconnectPolicy.reuse("AB:CD", "ab:cd", false, true))
        assertFalse(MoyoungReconnectPolicy.reuse("AB:CD", "ab:cd", false, false))
        assertFalse(MoyoungReconnectPolicy.reuse("AB:CD", "EF:01", true, false))
        assertEquals(2000L, MoyoungReconnectPolicy.waitForClose(100L, 2100L))
        assertEquals(0L, MoyoungReconnectPolicy.waitForClose(2101L, 2100L))
    }

    @Test fun `only exact address or unambiguous glasses name selects media speaker`() {
        val other = MoyoungMediaOutputPolicy.Peer(1, "AA", "Buds")
        val glasses = MoyoungMediaOutputPolicy.Peer(2, "BB", "BV300")
        assertEquals(2, MoyoungMediaOutputPolicy.select(listOf(other, glasses), "BB", "BV300"))
        assertEquals(2, MoyoungMediaOutputPolicy.select(listOf(other, glasses), "CC", "BV300"))
        assertNull(MoyoungMediaOutputPolicy.select(listOf(other), "CC", "BV300"))
        assertNull(MoyoungMediaOutputPolicy.select(listOf(glasses, glasses.copy(id = 3, address = "DD")), "CC", "BV300"))
    }

    @Test fun transientSdkReadDoesNotReplaceAReadyConnection() {
        val p = MoyoungReconnectPolicy
        assertTrue(p.protectLink("CONNECTED", true, false, 2999))
        assertFalse(p.protectLink("CONNECTED", true, false, 3000))
        assertFalse(p.protectLink("DISCONNECTED", true, false, 1))
        assertFalse(p.protectLink("CONNECTED", false, false, 1))
        assertTrue(p.recoveryDelay(0) > p.SDK_CLOSE_GRACE_MS)
        assertTrue(p.recoveryDelay(2) > p.recoveryDelay(1))
    }
}
