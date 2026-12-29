package com.fersaiyan.cyanbridge.ai.live
import org.junit.Assert.*
import org.junit.Test
class Bv300ConversationPolicyTest {
    @Test fun yesterdaySurvivesToolAndFallback() {
        val p = Bv300ConversationPolicy
        for (q in listOf("어제 주식 현황", "어제 주식시장은 어땠어?", "어저께 국내 증시 알려줘")) {
            assertEquals("market:어제 코스피 코스닥", p.fallback(q))
            assertEquals("market:어제 코스피 코스닥", p.refine("web:한국 증시", q))
            assertEquals("market:어제 코스피 코스닥", p.refine("market:코스피", q))
        }
        assertEquals("어제 코스닥", p.priorIndexRequest("어제 코스닥 종가"))
        for (q in listOf("어제 미국 주식시장", "어제 코스피 수급", "어제 두산에너빌리티 주식 현황","어제 주식 검색하지 마"))
            assertNull(p.priorIndexRequest(q))
    }
    @Test fun screenUtteranceWithParticles() {
        assertTrue(Bv300ConversationPolicy.explicitScene("지금 보이는 화면이 뭐냐고?"))
        assertFalse(Bv300ConversationPolicy.explicitScene("화면 보지 마"))
    }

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
        assertEquals("weather:세종시", Bv300ConversationPolicy.fallback("세종시 날씨 알려줘"))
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
        assertEquals("weather:세종시 장군면", p.refine("weather:세종","세종시 장군면 날씨"))
        assertTrue(p.fallback("어제 두산에너빌리티 수급 알려줘")!!.startsWith("market:"))
        assertTrue(p.refine("market:두산에너빌리티", "어제 두산에너빌리티 수급").contains("어제"))
        assertNull(p.fallback("물자 수급 설명해줘"))
    }

    @Test fun domesticLocationsPreserveDistricts() {
        val p = Bv300ConversationPolicy
        for (name in listOf("서울 은평구 진관동","부산 해운대구","대구 달성군","인천 강화군","광주 북구","대전 유성구",
            "울산 울주군","세종시 장군면","경기도 양평군 용문면","강원도 평창군 대관령면","충북 보은군",
            "충남 태안군 안면읍","전북 군산시","전남 신안군 흑산면","경북 울릉군 울릉읍","경남 통영시","제주 제주시 애월읍")) {
            assertEquals("weather:" + name, p.fallback("지금 " + name + " 날씨 어때?"))
            assertEquals("weather:" + name, p.refine("weather:" + name.substringBefore(" "), name + " 현재 기온"))
        }
        assertEquals("세종장군면", p.normalizedRegion("대한민국 세종특별자치시 장군면"))
        assertEquals("weather:장군면", p.fallback("장군면 날씨"))
        assertEquals("weather:중구", p.fallback("중구 날씨"))
    }

    @Test fun spokenScreenRequestsAndPrivacy() {
        for (q in listOf("앞에 보이는 화면이 뭐야?", "앞에 있는 화면 좀 읽어줘", "지금 앞에 화면에 뭐가 떠 있어", "앞에 보이는 화면이 보여?"))
            assertTrue(q, Bv300ConversationPolicy.explicitScene(q))
        for (q in listOf("앞에 화면 읽지 마", "카메라 꺼 줘", "날씨 좀 알려줘", "앞에 화면 촬영하지 마"))
            assertFalse(q, Bv300ConversationPolicy.explicitScene(q))
    }

    @Test fun weatherComparisonAndVoicePhoto() {
        val p = Bv300ConversationPolicy
        assertEquals("weather:세종시 장군면",p.fallback("세종시 장군면 오늘 날씨, 어제 날씨 대비해서 오늘 날씨가 어때"))
        assertEquals("weather:서울",p.refine("web:서울 기온", "서울 어제보다 오늘 날씨 어때"))
        assertEquals("weather:default",p.fallback("어제보다 오늘 더 추워?"))
        assertEquals(-3.4,p.deltaC(-1.2,2.2),0.001)
        assertTrue(p.explicitScene("앞에 어떤 화면이 보이냐?"))
        assertTrue(p.photoRequested("사진으로 확인해 줘"))
        assertFalse(p.photoRequested("사진으로 확인해 줘 하지 마"))
        assertFalse(p.photoRequested("앞에 어떤 화면이 보여"))
    }

    @Test fun oneShotRecoveryRequiresExplicitIntentConsentAndSameTurn() {
        val p = Bv300ConversationPolicy
        val screen = "앞에 보이는 화면이 뭐야?"
        assertTrue(p.fallbackStill(true, screen, "no_frame", true))
        assertTrue(p.fallbackStill(true, screen, "stream_failed", true))
        assertFalse(p.fallbackStill(false, screen, "no_frame", true))
        assertFalse(p.fallbackStill(true, screen, "no_frame", false))
        for (reason in listOf("cancelled","limit","busy","wifi_permission","ble_off","send_failed","sent"))
            assertFalse(p.fallbackStill(true, screen, reason, true))
        for (words in listOf("사진으로 확인해 줘","서울 날씨 어때","카메라 꺼 줘","사진 찍지 마","오늘 뉴스", ""))
            assertFalse(p.fallbackStill(true, words, "no_frame", true))
        assertTrue(p.blockScene("사진 찍지 말아 줘"))
        assertTrue(p.blockScene("어제와 오늘 날씨를 비교해 줘"))
        assertFalse(p.blockScene("화면에 보이는 날씨 읽어줘"))
    }
}
