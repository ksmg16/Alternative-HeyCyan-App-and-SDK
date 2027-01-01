package com.fersaiyan.cyanbridge.ai.live

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveVisionPolicyTest {
    @Test fun bvStillDeliveryRetriesOnlyRejectedStill() = kotlinx.coroutines.runBlocking {
        var calls = 0
        var waits = 0
        suspend fun send(still: Boolean, succeedsOn: Int) = Bv300StillDelivery.enqueue(
            still, { true }, { waits++ }, { ++calls == succeedsOn })
        assertTrue(send(true, 1))
        assertEquals(1, calls)
        assertEquals(0, waits)
        calls = 0
        assertFalse(send(false, 2))
        assertEquals(1, calls)
        calls = 0
        assertTrue(send(true, 2))
        assertEquals(2, calls)
        calls = 0
        assertFalse(send(true, 3))
        assertEquals(2, calls)
        assertEquals(2, waits)
    }
    @Test fun bvStillDeliveryDropsStaleQuestion() = kotlinx.coroutines.runBlocking {
        var current = true
        var calls = 0
        assertFalse(Bv300StillDelivery.enqueue(true, { current }, { current = false }, { calls++; false }))
        assertEquals(1, calls)
        assertFalse(Bv300StillDelivery.enqueue(true, { false }, { }, { calls++; true }))
        assertEquals(1, calls)
    }

    @Test
    fun `meta rayban uses live frames capped at one fps`() {
        val capabilities = GeminiLiveVisionPolicy.forDevice(DeviceClass.META_RAYBAN)

        assertEquals(GeminiLiveVisionCapabilities.Mode.LIVE_FRAMES, capabilities.mode)
        assertEquals(1.0, capabilities.maxVideoFps, 0.0)
        assertTrue(
            GeminiLiveVisionPolicy.shouldSendVideoFrame(
                capabilities = capabilities,
                userSpeaking = true,
                nowMs = 2_000L,
                lastFrameSentMs = 1_000L,
                encodingInProgress = false,
                refreshIntervalMs = 1_000L,
            ),
        )
        assertFalse(
            GeminiLiveVisionPolicy.shouldSendVideoFrame(
                capabilities = capabilities,
                userSpeaking = false,
                nowMs = 3_000L,
                lastFrameSentMs = 1_000L,
                encodingInProgress = false,
                refreshIntervalMs = 1_000L,
            ),
        )
    }

    @Test
    fun `hey cyan still capture is opportunistic and rate limited`() {
        val capabilities = GeminiLiveVisionPolicy.forDevice(DeviceClass.HEY_CYAN)

        assertEquals(GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL, capabilities.mode)
        assertTrue(capabilities.audibleStillCapture)
        assertTrue(
            GeminiLiveVisionPolicy.shouldCaptureAutomaticStill(
                capabilities = capabilities,
                nowMs = 1_000L,
                lastAutomaticStillMs = 0L,
                captureInProgress = false,
                refreshIntervalMs = 10_000L,
            ),
        )
        assertFalse(
            GeminiLiveVisionPolicy.shouldCaptureAutomaticStill(
                capabilities = capabilities,
                nowMs = 10_000L,
                lastAutomaticStillMs = 1_000L,
                captureInProgress = false,
                refreshIntervalMs = 10_000L,
            ),
        )
        assertTrue(
            GeminiLiveVisionPolicy.shouldCaptureAutomaticStill(
                capabilities = capabilities,
                nowMs = 21_000L,
                lastAutomaticStillMs = 1_000L,
                captureInProgress = false,
                refreshIntervalMs = 10_000L,
            ),
        )
    }

    @Test
    fun `only first disables automatic stills and live frames`() {
        assertFalse(
            GeminiLiveVisionPolicy.shouldCaptureAutomaticStill(
                capabilities = GeminiLiveVisionPolicy.forDevice(DeviceClass.HEY_CYAN),
                nowMs = 20_000L,
                lastAutomaticStillMs = 1_000L,
                captureInProgress = false,
                refreshIntervalMs = null,
            ),
        )
        assertFalse(
            GeminiLiveVisionPolicy.shouldSendVideoFrame(
                capabilities = GeminiLiveVisionPolicy.forDevice(DeviceClass.META_RAYBAN),
                userSpeaking = true,
                nowMs = 20_000L,
                lastFrameSentMs = 1_000L,
                encodingInProgress = false,
                refreshIntervalMs = null,
            ),
        )
    }

    @Test
    fun `Eyevue and TuneBuds use speech gated stills`() {
        assertEquals(
            GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL,
            GeminiLiveVisionPolicy.forDevice(DeviceClass.EYEVUE).mode,
        )
        assertEquals(
            GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL,
            GeminiLiveVisionPolicy.forDevice(DeviceClass.TUNEBUDS).mode,
        )
    }

    @Test
    fun `mentra live uses speech gated still images`() {
        val caps = GeminiLiveVisionPolicy.forDevice(DeviceClass.MENTRA_LIVE)
        assertEquals(GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL, caps.mode)
        assertEquals(0.0, caps.maxVideoFps, 0.0)
        assertTrue(caps.supportsAutomaticVision)
    }

    @Test
    fun `unsupported device does not enable automatic vision`() {
        val capabilities = GeminiLiveVisionPolicy.forDevice(DeviceClass.UNKNOWN)
        assertEquals(GeminiLiveVisionCapabilities.Mode.NONE, capabilities.mode)
        assertFalse(capabilities.supportsAutomaticVision)
    }
}
