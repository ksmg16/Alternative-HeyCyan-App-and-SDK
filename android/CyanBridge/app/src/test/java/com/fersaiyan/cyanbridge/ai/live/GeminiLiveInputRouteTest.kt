package com.fersaiyan.cyanbridge.ai.live

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class GeminiLiveInputRouteTest {
    @Test fun recoverFlatInputOnceOnlyAfterSignalAndPlayback() {
        val w = Bv300SignalWatch()
        assertFalse(w.reopen(8000L, false, false))
        assertFalse(w.reopen(8100L, true, false))
        assertFalse(w.reopen(16000L, false, true))
        assertFalse(w.reopen(22499L, false, false))
        assertTrue(w.reopen(22500L, false, false))
        assertFalse(w.reopen(23000L, true, false))
        assertFalse(w.reopen(31000L, false, false))
        w.reset()
        assertFalse(w.reopen(32000L, false, false))
    }

    @Test fun nonBlockingPollsDoNotTriggerRecoveryBetweenPackets() {
        val guard = Bv300RouteGuard()
        repeat(200) { n ->
            val t = n * 40L
            assertFalse(guard.accept(t, 0, true))
            assertTrue(guard.accept(t + 20, 640, true))
        }
        assertFalse(guard.accept(8010L, 0, true))
        assertFalse(guard.accept(9210L, 0, true))
        assertTrue(guard.expired)
    }

    @Test fun neverSendUnverifiedAudioDuringRouteHandoff() {
        val guard = Bv300RouteGuard()
        assertFalse(guard.accept(0, 640, false))
        assertFalse(guard.accept(1100, 640, false))
        assertFalse(guard.expired)
        assertTrue(guard.accept(1150, 640, true))
        assertFalse(guard.accept(1200, 640, false))
        assertFalse(guard.expired)
        assertFalse(guard.accept(2400, 640, false))
        assertTrue(guard.expired)
    }

    @Test fun emptyReadsExpireAndDeadRecorderFailsImmediately() {
        val guard = Bv300RouteGuard()
        assertFalse(guard.accept(0, 0, true))
        assertFalse(guard.accept(1200, 0, true))
        assertTrue(guard.expired)
        val dead = Bv300RouteGuard()
        assertFalse(dead.accept(0, -6, true))
        assertTrue(dead.expired)
    }

    @Test fun buttonTurnWinsOverConnectedHeadset() {
        assertEquals(GeminiLiveInput.GLASSES_BLE_MIC, GeminiLiveInputRoute.select(
            DeviceClass.MOYOUNG_W620, 3, vendorPcm = false,
            bv300HandsFreeAvailable = true, bv300ButtonTurn = true))
    }
    @Test
    fun `EyeVue still modes use the BLE mic and live video keeps SCO`() {
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 0, vendorPcm = false))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 2, vendorPcm = false))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 3, vendorPcm = false))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.HEY_CYAN, 2, vendorPcm = false))
        assertEquals(GeminiLiveInput.GLASSES_BLE_MIC, GeminiLiveInputRoute.select(DeviceClass.HEY_CYAN, 3, vendorPcm = false, override = "ble"))
        assertEquals(GeminiLiveInput.GLASSES_BLE_MIC, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 3, vendorPcm = false, override = "ble"))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 2, vendorPcm = false, override = "sco"))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.TUNEBUDS, 0, vendorPcm = false))
        assertEquals(GeminiLiveInput.VENDOR_PCM, GeminiLiveInputRoute.select(DeviceClass.MENTRA_LIVE, 2, vendorPcm = true))
    }

    @Test
    fun `MoYoung retains native decoded audio absent a matching headset`() {
        for (mode in listOf(0, 2, 3)) {
            assertEquals(GeminiLiveInput.GLASSES_BLE_MIC, GeminiLiveInputRoute.select(DeviceClass.MOYOUNG_W620, mode, vendorPcm = false))
            assertEquals(GeminiLiveInput.GLASSES_BLE_MIC, GeminiLiveInputRoute.select(DeviceClass.MOYOUNG_W620, mode, vendorPcm = true, override = "sco"))
        }
    }

    @Test
    fun `MoYoung can choose verified headset route for hands free conversations`() {
        assertEquals(GeminiLiveInput.PHONE_HEADSET,
            GeminiLiveInputRoute.select(DeviceClass.MOYOUNG_W620, 3, vendorPcm = false, bv300HandsFreeAvailable = true))
        assertEquals(GeminiLiveInput.GLASSES_BLE_MIC,
            GeminiLiveInputRoute.select(DeviceClass.MOYOUNG_W620, 3, vendorPcm = false, bv300HandsFreeAvailable = false))
    }

    @Test
    fun `EyeVue defaults to live video only until the user chooses`() {
        assertEquals(3, GeminiLiveVisionPreferences.resolve(null, DeviceClass.EYEVUE))
        assertEquals(2, GeminiLiveVisionPreferences.resolve(null, DeviceClass.HEY_CYAN))
        assertEquals(3, GeminiLiveVisionPreferences.resolve(0, DeviceClass.EYEVUE))
        assertEquals(2, GeminiLiveVisionPreferences.resolve(10, DeviceClass.EYEVUE))
    }

    @Test
    fun `BV300 headset and weather task are bounded to their intended input`() {
        assertTrue(MoyoungHandsFreePolicy.matches("BV300", "01:02", "BV300", "03:04"))
        assertFalse(MoyoungHandsFreePolicy.matches("Other headset", "01:02", "BV300", "03:04"))
        assertEquals("서울", Bv300Weather.cityFromTask("weather:서울"))
        assertNull(Bv300Weather.cityFromTask("weather:https://example.org"))
        assertNull(Bv300Weather.cityFromTask("call:서울"))
        assertEquals("눈", Bv300Weather.weatherDescription(73))
    }

    @Test
    fun `echo gate silences the reply's echo but lets louder speech through`() {
        var now = 0L
        val gate = PlaybackEchoGate(clock = { now })
        val echo = tone(1_000)
        assertArrayEquals(echo, gate.filter(echo)) // Nothing playing.
        gate.onPlayback(durationMs = 1_000)
        assertArrayEquals(ByteArray(echo.size), gate.filter(echo))
        val speech = tone(8_000)
        assertArrayEquals(speech, gate.filter(speech))
        now = 1_000 + 500
        assertArrayEquals(echo, gate.filter(echo)) // Played out plus the tail.
    }

    private fun tone(amplitude: Int) = ByteArray(640) { i -> if (i % 4 < 2) (if (i % 2 == 0) amplitude and 0xFF else amplitude shr 8).toByte() else 0 }
}

