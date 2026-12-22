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

    @Test fun routesPublicQuestionsAndLeavesScenesAndNegationsAlone() {
        assertEquals("weather:default", Bv300ConversationPolicy.fallback("지금 날씨가 어때?"))
        assertEquals("weather:세종", Bv300ConversationPolicy.fallback("세종시 날씨 알려줘"))
        assertEquals("market:코스피 코스닥", Bv300ConversationPolicy.fallback("오늘 주식 시장은 어때"))
        assertTrue(Bv300ConversationPolicy.fallback("인터넷 검색해 줘 삼일절")!!.startsWith("web:"))
        for (q in listOf("검색하지 마", "지금 앞에 뭐가 보여?", "그럼 이건?", "목소리 들려?", "다음 주가 언제야")) {
            assertNull(Bv300ConversationPolicy.fallback(q))
        }
    }
    @Test fun braveRequiresBothOptInAndKey() {
        assertFalse(Bv300ConversationPolicy.useBrave(false, ""))
        assertFalse(Bv300ConversationPolicy.useBrave(false, "example"))
        assertFalse(Bv300ConversationPolicy.useBrave(true, "  "))
        assertTrue(Bv300ConversationPolicy.useBrave(true, "example"))
    }
    @Test fun instructionsIncludeSeparateToolRoutes() {
        val prompt = Bv300ConversationPolicy.geminiPrompt("가".repeat(4200), true, "서울")
        assertTrue(prompt.length <= 4000)
        for (t in listOf("bv300_scene","bv300_camera_off","web:","market:","weather:default")) assertTrue(prompt.contains(t))
    }

    @Test fun regression277() {
        val p = Bv300ConversationPolicy
        for (q in listOf("앞에 화면이 뭐야?", "지금 앞에 뭐가 보여?", "앞에 있는 게 뭐야", "지금 보이는 화면 읽어줘"))
            assertTrue(q, p.explicitScene(q))
        for (q in listOf("주식 수급 설명해줘", "사진 찍지 마", "화면 끄기", "화면 읽지 마", "뭐야", "앞으로 날씨는 어때"))
            assertFalse(q, p.explicitScene(q))
        assertEquals("weather:세종시 장군면", p.fallback("세종시 장군면 날씨 어때"))
        assertEquals("weather:세종시 장군면", p.refine("weather:세종","장군면 날씨"))
        assertTrue(p.fallback("어제 두산에너빌리티 수급 알려줘")!!.startsWith("market:"))
        assertTrue(p.refine("market:두산에너빌리티", "어제 두산에너빌리티 수급").contains("어제"))
        assertNull(p.fallback("물자 수급 설명해줘"))
    }
}
