package com.fersaiyan.cyanbridge.ai.live

import org.json.JSONObject

/** Process-local status only: no API keys, addresses, audio, images or transcript text. */
internal object Bv300LiveDiagnostics {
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
        endMs = if (speaking) -1L else android.os.SystemClock.elapsedRealtime()
        replyTiming = if (speaking) "말씀 듣는 중" else "첫 음성 대기"
    }
    @Synchronized fun firstReply() {
        if (endMs >= 0L) replyTiming = "발화 종료 감지 → 첫 서버 음성 ${android.os.SystemClock.elapsedRealtime() - endMs} ms"
        endMs = -1L
    }
    fun lookupDuration(ms: Long) { lookupTiming = "최근 조회 처리 $ms ms" }
    fun sceneDuration(ms: Long) { sceneTiming = "최근 장면 처리 $ms ms" }
    fun beginSession() {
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
    fun audioQueued() { sentAudio = true }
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
    fun mic(value: String) { microphone = value }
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
    fun summary(): String = listOf(provider, setup, search, microphone, if (sentAudio) "무음 이외 오디오 전송 요청 있음" else "무음 이외 오디오 전송 미확인", image, video, viewHistory(), turn, replyTiming, lookupTiming, sceneTiming).joinToString("\n")
}

