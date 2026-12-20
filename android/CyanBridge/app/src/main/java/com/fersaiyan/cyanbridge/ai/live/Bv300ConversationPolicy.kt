package com.fersaiyan.cyanbridge.ai.live

/** A shared prompt is bound for the lifetime of either selected engine. */
internal object Bv300ConversationPolicy {
    private const val GUARD = "안경 사진을 실제로 받지 않았거나 현재 화면을 확인할 수 없으면 보이지 않는다고 말하세요. 오래된 사진을 현재 화면으로 설명하지 마세요. 사용자가 말을 하지 않으면 먼저 질문하지 말고, 답변 끝에 '다른 건요?', '더 필요한 것은?' 같은 반복적인 후속 질문을 덧붙이지 마세요. 질문에 간결히 답한 뒤 조용히 다음 사용자 발화를 기다리세요. 현재 날씨는 사용자가 도시를 말하면 반드시 phone_task 도구에 task 값을 weather:도시명 형태로 호출하세요. 도시명이 없으면 어느 도시인지 먼저 물으세요. 도구가 반환한 실제 시각과 기온·날씨만 한국어로 답하고, 실패하면 확인할 수 없다고 말하세요. 뉴스 등 다른 실시간 정보도 실제 검색 결과가 없으면 추측하지 마세요."
    fun systemPrompt(custom: String): String = custom.trim().take(4000 - GUARD.length - 1) + "\n" + GUARD
    fun allowTextFallback(isBv300: Boolean): Boolean = !isBv300
}

