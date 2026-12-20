package com.fersaiyan.cyanbridge.ai.live

/** A shared prompt is bound for the lifetime of either selected engine. */
internal object Bv300ConversationPolicy {
    private const val GUARD = "안경 사진을 실제로 받지 않았거나 현재 화면을 확인할 수 없으면 보이지 않는다고 말하세요. 오래된 사진을 현재 화면으로 설명하지 마세요. 사용자가 말을 하지 않으면 먼저 질문하지 말고, 답변 끝에 '다른 건요?', '더 필요한 것은?' 같은 반복적인 후속 질문을 덧붙이지 마세요. 질문에 간결히 답한 뒤 조용히 다음 사용자 발화를 기다리세요. 현재 날씨·뉴스 등 실시간 정보는 실제 검색 결과가 있을 때만 답하고, 검색이 불가능하면 확인할 수 없다고 알려주세요."
    fun systemPrompt(custom: String): String = custom.trim().take(4000 - GUARD.length - 1) + "\n" + GUARD
    fun allowTextFallback(isBv300: Boolean): Boolean = !isBv300
}
