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

    @Test fun sceneRequiresLiveVisualModeAndExactRequest() {
        assertTrue(Bv300ConversationPolicy.shouldCapture("bv300_scene", true, false, true))
        for (task in listOf("weather:서울", "날씨", "", "bv300_scene please"))
            assertFalse(Bv300ConversationPolicy.shouldCapture(task, true, false, true))
        assertFalse(Bv300ConversationPolicy.shouldCapture("bv300_scene", true, true, true))
        assertFalse(Bv300ConversationPolicy.shouldCapture("bv300_scene", false, false, true))
        assertFalse(Bv300ConversationPolicy.shouldCapture("bv300_scene", true, false, false))
    }
    @Test fun weatherCityIsOptionalAndSelectivePromptIsBounded() {
        val p = Bv300ConversationPolicy.geminiPrompt("x".repeat(5000), true, "서울")
        assertTrue(p.length <= 4000 && p.contains("weather:default") && p.contains("bv300_scene"))
        assertFalse(Bv300ConversationPolicy.geminiPrompt("", false, "").contains("weather:default"))
    }
}