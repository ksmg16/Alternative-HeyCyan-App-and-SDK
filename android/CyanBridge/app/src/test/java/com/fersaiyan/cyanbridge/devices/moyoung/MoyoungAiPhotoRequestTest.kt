package com.fersaiyan.cyanbridge.devices.moyoung
import org.junit.Assert.*
import org.junit.Test
class MoyoungAiPhotoRequestTest {
    @Test fun oneRequestOneCallback() {
        val p = MoyoungAiPhotoRequest { 1L }
        val t = requireNotNull(p.begin())
        assertNull(p.begin())
        assertTrue(p.claim(t))
        assertFalse(p.claim(t))
        assertTrue(p.finish(t))
        assertFalse(p.finish(t))
        assertNotNull(p.begin())
    }
    @Test fun timeoutAndStaleCallbackCannotFinishNewRequest() {
        var now=1L
        val p=MoyoungAiPhotoRequest { now }
        val t=requireNotNull(p.begin())
        now+=MoyoungAiPhotoRequest.TIMEOUT_MS
        assertFalse(p.claim(t))
        assertTrue(p.timeout(t))
        val next=requireNotNull(p.begin())
        assertFalse(p.finish(t))
        assertTrue(p.claim(next))
        p.cancel()
        assertFalse(p.finish(next))
    }
}
