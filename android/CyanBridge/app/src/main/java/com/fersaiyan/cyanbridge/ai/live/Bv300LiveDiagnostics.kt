package com.fersaiyan.cyanbridge.ai.live

import org.json.JSONObject

/** Process-local status only: no API keys, addresses, audio, images or transcript text. */
internal object Bv300LiveDiagnostics {
    // A bounded timeline of fixed events. Never store a question, raw media or device identity.
    private val events = ArrayDeque<String>()
    private var origin = 0L
    private var lastRead = -1L
    private var lastSignal = -1L
    private var lastQueue = -1L
    private var lastAsr = -1L
    private var lastReply = -1L
    private var lastPlayed = -1L
    private var lastSpeech = -1L
    private fun now() = android.os.SystemClock.elapsedRealtime()
    @Synchronized fun event(label: String) {
        if (origin == 0L) return
        val item = "+${(now() - origin) / 1000}s $label"
        if (events.lastOrNull() != item) events.addLast(item)
        while (events.size > 26) events.removeFirst()
    }
    @Synchronized fun readPacket(at: Long, signal: Boolean) {
        lastRead = at
        if (signal) lastSignal = at
    }
    @Synchronized fun recognized() {
        if (lastAsr < lastSpeech || lastAsr < 0 || now() - lastAsr > 2000) event("서버 인식")
        lastAsr = now()
    }
    @Synchronized fun written() {
        if (lastPlayed < lastReply) event("재생 장치에 전달")
        lastPlayed = now()
    }
    @Synchronized fun pulse(): String {
        val t = now()
        return when {
            lastReply > lastPlayed && t - lastReply > 1500 -> "답변 수신 · 재생 전달 미확인"
            lastAsr > lastReply && t - lastAsr >= 4000 -> "음성 인식됨 · 답변 대기"
            lastSpeech > lastAsr && lastSpeech > lastReply && t - lastSpeech >= 3500 ->
                if (lastQueue < lastSpeech) "발화 감지 · 전송 미확인" else "발화 전송 요청 · 서버 인식 미확인"
            lastRead >= 0 && t - lastRead > 2000 -> "마이크 데이터 대기"
            lastRead >= 0 && (lastSignal < 0 || t - lastSignal > 3000) -> "마이크 입력 무음"
            lastPlayed >= 0 && t - lastPlayed < 900 -> "답변 재생 중"
            lastAsr >= 0 && lastAsr > lastReply -> "음성 인식됨"
            lastRead >= 0 -> "마이크 데이터 수신 중"
            else -> "첫 음성 대기"
        }
    }
    @Synchronized fun history(): String = "BV300 2.7.16 · 이번 대화 기록\n" + events.joinToString("\n")
    @Volatile private var provider = "AI 연결 전"
    @Volatile private var setup = "서버 연결 확인 전"
    @Volatile private var search = "검색 설정 확인 전"
    @Volatile private var microphone = "안경 음성 대기"
    @Volatile private var image = "사진 요청 전"
    @Volatile private var video = "라이브 영상 연결 전"
    @Volatile private var turn = "응답 대기"
    @Volatile private var sentAudio = false
    private var endMs = -1L
    @Volatile private var replyTiming = "첫 음성 수신 전"
    @Volatile private var lookupTiming = "검색 전"
    @Volatile private var sceneTiming = "장면 요청 전"
    @Synchronized fun speech(speaking: Boolean) {
        if (speaking) lastSpeech = now()
        event(if (speaking) "발화 감지" else "발화 끝")
        endMs = if (speaking) -1L else android.os.SystemClock.elapsedRealtime()
        replyTiming = if (speaking) "말씀 듣는 중" else "첫 음성 대기"
    }
    @Synchronized fun firstReply() {
        lastReply = now()
        event("서버 음성 답변")
        if (endMs >= 0L) replyTiming = "발화 종료 감지 → 첫 서버 음성 ${android.os.SystemClock.elapsedRealtime() - endMs} ms"
        endMs = -1L
    }
    fun lookupDuration(ms: Long) { lookupTiming = "최근 조회 처리 $ms ms" }
    fun sceneDuration(ms: Long) { sceneTiming = "최근 장면 처리 $ms ms" }
    @Synchronized fun beginSession() {
        origin = now()
        events.clear()
        lastRead = -1L; lastSignal = -1L; lastQueue = -1L; lastAsr = -1L
        lastReply = -1L; lastPlayed = -1L; lastSpeech = -1L
        vadLabel = ""
        event("대화 시작")
        endMs = -1L
        replyTiming = "첫 음성 수신 전"
        lookupTiming = "검색 전"
        sceneTiming = "장면 요청 전"
        provider = "Gemini 연결 요청 중"
        setup = "인증 토큰 대기"
        search = "검색 설정 확인 전"
        microphone = "안경 입력 대기"
        image = "사진 요청 전"
        synchronized(this) { stages.clear(); video = "영상 연결 전" }
        turn = "응답 대기"
        sentAudio = false
    }
    @Synchronized fun audioQueued() {
        if (lastQueue < lastSpeech || lastQueue < 0) event("음성 전송 요청")
        lastQueue = now()
        sentAudio = true
    }
    fun provider(model: String, proxy: Boolean) {
        val safe = model.take(100).replace(Regex("[^A-Za-z0-9_./-]"), "?")
        provider = if (proxy) "Gemini Live · 릴레이 요청 모델: $safe" else "Gemini Live · 직접 요청 모델: $safe"
        setup = "서버 setup 응답 대기"
        search = "검색 설정 확인 전"
        turn = "응답 대기"
    }
    fun gptConnecting() {
        provider = "GPT Realtime · OpenAI"
        setup = "서버 session.updated 대기"
        search = "실시간 검색 미연결"
        turn = "응답 대기"
    }
    @Volatile private var vadLabel = ""
    fun vadSetup(json: String, serverProvided: Boolean) {
        val vad = runCatching { JSONObject(json).getJSONObject("setup")
            .getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection") }.getOrNull()
        val ms = vad?.optInt("silenceDurationMs", -1) ?: -1
        val setting = when {
            vad?.optBoolean("disabled", false) == true -> "자동 감지 꺼짐"
            ms > 0 -> "$ms ms"
            else -> "기본값 미표기"
        }
        vadLabel = (if (serverProvided) "서버 지정" else "앱 요청") + " 말끝 대기 · " + setting
        event(vadLabel)
    }
    fun setupConfirmed() { setup = "서버 세션 설정 응답 확인" }
    fun searchConfigured(json: String) {
        val tools = runCatching { JSONObject(json).optJSONObject("setup")?.optJSONArray("tools") }.getOrNull()
        val declared = (0 until (tools?.length() ?: 0)).any { i ->
            val tool = tools?.optJSONObject(i)
            tool?.has("googleSearch") == true || tool?.has("google_search") == true
        }
        search = if (declared) "전송 설정에 Google 검색 선언 있음 (실행 미확인)" else "전송 설정에 Google 검색 선언 없음"
    }
    fun lookup(value: String) { search = value }
    fun mic(value: String) {
        microphone = value
        if (value != "Gemini 서버 음성 인식 결과 수신") event(value)
    }
    @Volatile var lastView: String = "아직 요청 없음"
        private set
    fun viewSource(label: String) { lastView = label; video(label) }
    private val stages = ArrayDeque<String>()
    @Synchronized fun beginView() { stages.clear(); viewSource("안경 화면 요청 중") }
    @Synchronized fun video(value: String) {
        video = value
        if (value.contains("미수신") || value.contains("권한 필요") || value.contains("미연결")) lastView = value
        if (stages.lastOrNull() != value) stages.addLast(value)
        while (stages.size > 12) stages.removeFirst()
    }
    @Synchronized private fun viewHistory() = stages.joinToString(" → ")
    fun photo(value: String) { image = value }
    fun response(value: String) { turn = value }
    fun sessionError() { turn = "오류로 종료 · 마지막 연결 단계 확인" }
    fun summary(): String = listOf(provider, setup, vadLabel, search, microphone, if (sentAudio) "무음 이외 오디오 전송 요청 있음" else "무음 이외 오디오 전송 미확인", image, video, viewHistory(), turn, replyTiming, lookupTiming, sceneTiming).joinToString("\n")
}

