package com.fersaiyan.cyanbridge.ai.live

import org.json.JSONArray
import org.json.JSONObject

/** OpenAI Realtime GA wire format; no Gemini-specific event names. */
internal object GptRealtimeProtocol {
    const val MODEL = "gpt-realtime"
    const val URL = "wss://api.openai.com/v1/realtime?model=" + MODEL

    private fun pcmFormat() = JSONObject().put("type", "audio/pcm").put("rate", 24000)

    fun sessionUpdate(prompt: String): JSONObject = JSONObject().put("type", "session.update")
        .put("session", JSONObject().put("type", "realtime")
            .put("instructions", prompt.take(4000))
            .put("output_modalities", JSONArray().put("audio"))
            .put("audio", JSONObject()
                .put("input", JSONObject().put("format", pcmFormat())
                    .put("turn_detection", JSONObject().put("type", "server_vad")
                        .put("threshold", 0.5).put("prefix_padding_ms", 300)
                        .put("silence_duration_ms", 650).put("create_response", true)
                        .put("interrupt_response", true)))
                .put("output", JSONObject().put("format", pcmFormat()).put("voice", "marin"))))

    fun appendAudio(base64: String) = JSONObject().put("type", "input_audio_buffer.append").put("audio", base64)

    fun imageItem(base64: String, prompt: String): JSONObject = JSONObject().put("type", "conversation.item.create")
        .put("item", JSONObject().put("type", "message").put("role", "user")
            .put("content", JSONArray().put(JSONObject().put("type", "input_image")
                .put("image_url", "data:image/jpeg;base64," + base64))
                .put(JSONObject().put("type", "input_text").put("text", prompt.take(1000)))))

    fun createResponse() = JSONObject().put("type", "response.create")

    /** PCM16LE 16 kHz -> 24 kHz, 3 output samples per 2 inputs; retain pair across packets. */
    class Resampler {
        private var pending: Int? = null
        private var previous: Int? = null
        private fun sample(data: ByteArray, index: Int): Int =
            ((data[index].toInt() and 255) or (data[index + 1].toInt() shl 8)).toShort().toInt()

        @Synchronized fun convert(data: ByteArray): ByteArray {
            val out = ByteArray((data.size / 2 + 2) * 3)
            var n = 0
            fun write(v: Int) { out[n++] = v.toByte(); out[n++] = (v shr 8).toByte() }
            var i = 0
            while (i + 1 < data.size) {
                val next = sample(data, i); i += 2
                val a = pending
                if (a == null) { pending = next; continue }
                val before = previous ?: a
                write((before + 2 * a) / 3)
                write(a)
                write((a + 2 * next) / 3)
                previous = next
                pending = null
            }
            return out.copyOf(n)
        }
    }
}
