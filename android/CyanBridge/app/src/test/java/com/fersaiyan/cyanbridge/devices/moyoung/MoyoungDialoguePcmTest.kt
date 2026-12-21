package com.fersaiyan.cyanbridge.devices.moyoung

import org.junit.Assert.*
import org.junit.Test

class MoyoungDialoguePcmTest {
    @Test fun preserveButtonChoiceUntilBufferedQuestionIsDelivered() {
        var time = 1L
        val mic = MoyoungDialoguePcm { time }
        mic.begin(true)
        assertTrue(mic.needsButtonInput())
        mic.offer(byteArrayOf(3, 4))
        mic.finish(false)
        assertTrue(mic.needsButtonInput())
        val owner = Any()
        val events = mutableListOf<Int>()
        mic.attachWithEnd(owner, { if (it[0].toInt() != 0) events.add(it[0].toInt()) }, { events.add(-1) })
        assertEquals(listOf(3, -1), events)
        assertFalse(mic.needsButtonInput())
        mic.detach(owner)
        mic.begin(true)
        mic.finish(true)
        assertFalse(mic.needsButtonInput())
        mic.begin(true)
        time += 20_000
        assertFalse(mic.needsButtonInput())
    }
    @Test fun `only explicit allowed dialogue sends audio in original order`() {
        val mic = MoyoungDialoguePcm { 0L }
        val received = mutableListOf<ByteArray>()
        val owner = Any()
        mic.offer(byteArrayOf(9, 9))
        mic.begin(false)
        mic.offer(byteArrayOf(9, 9))
        mic.begin(true)
        val first = byteArrayOf(1, 2)
        mic.offer(first)
        first.fill(99)
        mic.attach(owner) { received.add(it) }
        mic.offer(byteArrayOf(3, 4))
        mic.offer(byteArrayOf(5))
        mic.finish(cancelled = false)
        mic.offer(byteArrayOf(6, 7))
        assertEquals(22, received.size)
        assertArrayEquals(byteArrayOf(1, 2), received[0])
        assertArrayEquals(byteArrayOf(3, 4), received[1])
        assertTrue(received.drop(2).all { it.size == 1280 && it.all { b -> b == 0.toByte() } })
        assertTrue(mic.hasAudio())
    }

    @Test fun `cancel expiry overflow and detach do not leak pending utterances`() {
        var now = 0L
        val mic = MoyoungDialoguePcm { now }
        val received = mutableListOf<ByteArray>()
        val owner = Any()
        mic.begin(true)
        mic.offer(byteArrayOf(1, 2))
        mic.finish(cancelled = true)
        mic.begin(true)
        mic.offer(byteArrayOf(3, 4))
        now = 15_001L
        mic.attach(owner, { received.add(it) })
        assertTrue(received.isEmpty())
        mic.detach(owner)
        mic.begin(true)
        mic.offer(ByteArray(256_000))
        mic.offer(byteArrayOf(5, 6))
        mic.finish(cancelled = false)
        mic.attach(owner, { received.add(it) })
        assertTrue(received.isEmpty())
        mic.begin(true)
        mic.offer(byteArrayOf(7, 8))
        mic.detach(owner)
        mic.offer(byteArrayOf(9, 10))
        mic.attach(Any(), { received.add(it) })
        assertEquals(1, received.size)
        assertArrayEquals(byteArrayOf(7, 8), received.single())
    }

    @Test fun `a second engine cannot steal the active microphone`() {
        val mic = MoyoungDialoguePcm { 0L }
        val owner = Any()
        val received = mutableListOf<ByteArray>()
        mic.attach(owner, { received.add(it) })
        assertTrue(runCatching { mic.attach(Any()) {} }.isFailure)
        mic.detach(Any())
        mic.begin(true)
        mic.offer(byteArrayOf(1, 2))
        assertEquals(1, received.size)
    }
    @Test fun `normal device stop is delivered once and after buffered audio`() {
        val mic = MoyoungDialoguePcm { 0L }
        val events = mutableListOf<String>()
        mic.begin(true)
        mic.offer(byteArrayOf(1, 2))
        mic.finish(cancelled = false)
        mic.attachWithEnd(Any(), { events.add("pcm") }, { events.add("end") })
        assertEquals(21, events.count { it == "pcm" })
        assertEquals("end", events.last())
        mic.finish(cancelled = false)
        assertEquals(1, events.count { it == "end" })
    }

    @Test fun `cancel does not emit an end for an abandoned utterance`() {
        val mic = MoyoungDialoguePcm { 0L }
        var ends = 0
        mic.begin(true)
        mic.offer(byteArrayOf(1, 2))
        mic.finish(cancelled = true)
        mic.attachWithEnd(Any(), {}, { ends++ })
        assertEquals(0, ends)
        mic.begin(true)
        mic.offer(byteArrayOf(3, 4))
        mic.finish(cancelled = false)
        assertEquals(1, ends)
    }
}
