package com.fersaiyan.cyanbridge.ai.live

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GptRealtimeProtocolTest {
    @Test fun liveCloudTransportRequiresTlsAndRejectsRedirects() {
        val client = LiveCloudTransport.secure(okhttp3.OkHttpClient.Builder()).build()
        assertTrue(client.connectionSpecs.all { it.isTls })
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test fun setupUsesGaPcmAndVoice() {
        val event = GptRealtimeProtocol.sessionUpdate("한국어로 답하세요")
        assertEquals("session.update", event.getString("type"))
        val session = event.getJSONObject("session")
        assertEquals("realtime", session.getString("type"))
        assertEquals("한국어로 답하세요", session.getString("instructions"))
        val audio = session.getJSONObject("audio")
        assertEquals(24000, audio.getJSONObject("input").getJSONObject("format").getInt("rate"))
        assertEquals(24000, audio.getJSONObject("output").getJSONObject("format").getInt("rate"))
        assertEquals("marin", audio.getJSONObject("output").getString("voice"))
        assertTrue(audio.getJSONObject("input").getJSONObject("turn_detection").getBoolean("create_response"))
    }

    @Test fun audioAndImageEventsHaveCorrectShape() {
        assertEquals("AQI=", GptRealtimeProtocol.appendAudio("AQI=").getString("audio"))
        val photo = GptRealtimeProtocol.imageItem("AA==", "사진 설명")
        val item = photo.getJSONObject("item")
        assertEquals("conversation.item.create", photo.getString("type"))
        assertEquals("user", item.getString("role"))
        val parts = item.getJSONArray("content")
        assertEquals("data:image/jpeg;base64,AA==", parts.getJSONObject(0).getString("image_url"))
        assertEquals("사진 설명", parts.getJSONObject(1).getString("text"))
        assertEquals("response.create", GptRealtimeProtocol.createResponse().getString("type"))
    }

    @Test fun resamplesAndRetainsPacketBoundary() {
        val source = ByteArray(1280)
        val output = GptRealtimeProtocol.Resampler().convert(source)
        assertEquals(1920, output.size)
        assertTrue(output.all { it == 0.toByte() })
        val converter = GptRealtimeProtocol.Resampler()
        assertEquals(0, converter.convert(byteArrayOf(0, 0)).size)
        assertEquals(6, converter.convert(byteArrayOf(0, 0)).size)
        val negative = GptRealtimeProtocol.Resampler().convert(byteArrayOf(-1, -1, -1, -1))
        assertTrue(negative.all { it == (-1).toByte() })
    }
}
