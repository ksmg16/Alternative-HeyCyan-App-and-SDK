package com.fersaiyan.cyanbridge.devices.moyoung

import java.util.ArrayDeque

/**
 * The SDK's CRPAiDialogueListener delivers decoded 16 kHz, mono, signed little-endian PCM.
 * Only an explicit dialogue start can admit input. The short, bounded startup buffer is
 * memory-only and is cleared when a session closes, a dialogue cancels or the device disconnects.
 * No microphone recording is started here and raw audio is never logged.
 */
internal class MoyoungDialoguePcm(private val clockMs: () -> Long) {
    private val pending = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private var startedAt = 0L
    private var active = false
    private var heard = false
    private var owner: Any? = null
    private var sink: ((ByteArray) -> Unit)? = null

    @Synchronized fun begin(allowed: Boolean) {
        clearPending()
        heard = false
        active = allowed
        startedAt = clockMs()
    }

    @Synchronized fun offer(pcm: ByteArray) {
        if (!active || pcm.isEmpty() || pcm.size % 2 != 0 || pcm.size > MAX_PENDING_BYTES) return
        if (sink == null && expired()) { reset(); return }
        heard = true
        emit(pcm.copyOf())
    }

    @Synchronized fun finish(cancelled: Boolean) {
        if (cancelled) { reset(); return }
        if (!active) return
        // The device stops its stream between turns. Supply 800 ms of silence for server VAD.
        if (heard) repeat(20) { if (active) emit(ByteArray(1280)) }
        active = false
    }

    @Synchronized fun attach(newOwner: Any, onPcm: (ByteArray) -> Unit) {
        check(owner == null || owner === newOwner) { "BV300 microphone already in use" }
        owner = newOwner
        sink = onPcm
        if (expired()) reset()
        while (pending.isNotEmpty()) {
            val frame = pending.removeFirst()
            pendingBytes -= frame.size
            onPcm(frame)
        }
    }

    @Synchronized fun detach(oldOwner: Any) {
        if (owner !== oldOwner) return
        owner = null
        sink = null
        reset()
    }

    @Synchronized fun reset() {
        active = false
        heard = false
        clearPending()
    }

    @Synchronized fun hasAudio(): Boolean = heard

    private fun expired(): Boolean = clockMs() - startedAt > MAX_PENDING_MS

    private fun clearPending() {
        pending.clear()
        pendingBytes = 0
    }

    private fun emit(frame: ByteArray) {
        val callback = sink
        if (callback != null) {
            callback(frame)
        } else if (!expired() && pendingBytes + frame.size <= MAX_PENDING_BYTES) {
            pending.addLast(frame)
            pendingBytes += frame.size
        } else {
            // Don't send a silently truncated first question after a long connection delay.
            reset()
        }
    }

    companion object {
        private const val MAX_PENDING_BYTES = 8 * 16000 * 2
        private const val MAX_PENDING_MS = 15_000L
    }
}
