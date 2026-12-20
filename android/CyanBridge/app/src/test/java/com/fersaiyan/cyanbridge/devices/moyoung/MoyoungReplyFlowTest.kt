package com.fersaiyan.cyanbridge.devices.moyoung
import org.junit.Test
import org.junit.Assert.*
class MoyoungReplyFlowTest {
    @Test fun onlyActualReplyCanFinish() {
        val flow = MoyoungReplyFlow()
        assertNull(flow.startReply())
        flow.begin()
        val ticket = requireNotNull(flow.startReply())
        assertNull(flow.startReply())
        assertTrue(flow.finishReply(ticket))
        assertFalse(flow.finishReply(ticket))
    }
    @Test fun staleCompletionCannotFinishNewHardwareDialogue() {
        val flow = MoyoungReplyFlow()
        flow.begin()
        val old = requireNotNull(flow.startReply())
        flow.begin()
        val current = requireNotNull(flow.startReply())
        assertFalse(flow.finishReply(old))
        flow.cancel()
        assertFalse(flow.finishReply(current))
    }
    @Test fun photoRemainsActiveUntilItsOwnReplyCompletes() {
        val flow = MoyoungReplyFlow()
        flow.begin(photo = true)
        assertTrue(flow.hasPhoto())
        val photo = requireNotNull(flow.startReply())
        assertTrue(flow.finishReply(photo))
        assertFalse(flow.hasPhoto())
        flow.begin()
        flow.cancelPhoto()
        assertNotNull(flow.startReply())
    }
}
