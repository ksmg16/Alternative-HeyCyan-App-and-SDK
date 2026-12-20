package com.fersaiyan.cyanbridge.devices.moyoung

/** Correlates SDK response-state completion with the same user dialogue; no stale completion. */
internal class MoyoungReplyFlow {
    private var serial = 0L
    private var active: Long? = null
    private var started = false
    private var photo = false
    @Synchronized fun begin(photo: Boolean = false) { active = ++serial; started = false; this.photo = photo }
    @Synchronized fun hasPhoto(): Boolean = active != null && photo
    @Synchronized fun cancelPhoto() { if (photo) cancel() }
    @Synchronized fun startReply(): Long? {
        if (started) return null
        val ticket = active ?: return null
        started = true
        return ticket
    }
    @Synchronized fun finishReply(ticket: Long): Boolean {
        if (active != ticket || !started) return false
        active = null
        started = false
        photo = false
        return true
    }
    @Synchronized fun cancel() { active = null; started = false; photo = false }
}
