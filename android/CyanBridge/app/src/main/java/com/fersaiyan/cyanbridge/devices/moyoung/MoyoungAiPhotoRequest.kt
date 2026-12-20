package com.fersaiyan.cyanbridge.devices.moyoung

/** Correlates an explicitly requested AI photo with its first callback and bounds the wait. */
internal class MoyoungAiPhotoRequest(private val now: () -> Long) {
    private var serial = 0L
    private var ticket: Long? = null
    private var started = 0L
    private var claimed = false
    @Synchronized fun begin(): Long? {
        if (ticket != null) return null
        started = now()
        claimed = false
        return (++serial).also { ticket = it }
    }
    @Synchronized fun currentTicket(): Long? = ticket
    @Synchronized fun isPending(): Boolean = ticket != null
    @Synchronized fun claim(value: Long): Boolean {
        if (ticket != value || claimed || now() - started >= TIMEOUT_MS) return false
        claimed = true
        return true
    }
    @Synchronized fun finish(value: Long): Boolean {
        if (ticket != value) return false
        ticket = null
        claimed = false
        return now() - started < TIMEOUT_MS
    }
    @Synchronized fun timeout(value: Long): Boolean {
        if (ticket != value) return false
        ticket = null
        claimed = false
        return true
    }
    @Synchronized fun cancel() { ticket = null; claimed = false }
    companion object { const val TIMEOUT_MS = 25_000L }
}
