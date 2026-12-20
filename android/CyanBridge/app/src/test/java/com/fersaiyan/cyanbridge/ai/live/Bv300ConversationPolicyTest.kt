package com.fersaiyan.cyanbridge.ai.live
import org.junit.Assert.*
import org.junit.Test
class Bv300ConversationPolicyTest {
    @Test fun promptGuardDoesNotLoseUserPreference() {
        val p = Bv300ConversationPolicy.systemPrompt("한국어로 설명")
        assertTrue(p.contains("한국어로 설명"))
        assertTrue(p.contains("다른 건요?"))
        assertTrue(p.contains("오래된 사진"))
    }
    @Test fun promptBoundAndPhotoFailureDoesNotBecomeText() {
        assertTrue(Bv300ConversationPolicy.systemPrompt("x".repeat(5000)).length <= 4000)
        assertFalse(Bv300ConversationPolicy.allowTextFallback(true))
        assertTrue(Bv300ConversationPolicy.allowTextFallback(false))
    }
}
