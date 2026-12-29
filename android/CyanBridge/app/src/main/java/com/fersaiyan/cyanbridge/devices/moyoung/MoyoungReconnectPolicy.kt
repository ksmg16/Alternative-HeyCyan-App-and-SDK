package com.fersaiyan.cyanbridge.devices.moyoung

/** Same-device retries must not disconnect an active SDK GATT or interrupt service discovery. */
internal class Bv300MicRecovery {
    private var firstReady: Long? = null
    private var retryAt = 0L
    private var attempts = 0
    fun shouldSwitch(now: Long, connected: Boolean, headset: Boolean, idle: Boolean): Boolean {
        if (!connected || !headset) { firstReady = null; retryAt = 0L; attempts = 0; return false }
        if (now < retryAt || !idle) { firstReady = null; return false }
        val since = firstReady ?: now.also { firstReady = it }
        if (now - since < 2000L) return false
        firstReady = null
        retryAt = now + if (attempts++ == 0) 8000L else 30000L
        return true
    }
}

internal object MoyoungReconnectPolicy {
    const val ATTEMPT_TIMEOUT_MS = 18_000L
    const val SDK_CLOSE_GRACE_MS = 2_000L

    fun protectLink(state: String, hasHandle: Boolean, ready: Boolean, missingMs: Long): Boolean =
        hasHandle && state == "CONNECTED" && (ready || missingMs < 3000L)

    fun recoveryDelay(failures: Int): Long = when (failures) {
        0 -> SDK_CLOSE_GRACE_MS + 500L
        1 -> 5000L
        else -> 15000L
    }

    fun reuse(currentAddress: String?, requestedAddress: String, connecting: Boolean, ready: Boolean): Boolean =
        currentAddress.equals(requestedAddress, ignoreCase = true) && (connecting || ready)

    fun waitForClose(now: Long, closeNotBefore: Long): Long =
        (closeNotBefore - now).coerceAtLeast(0L)
}

/** An address or an unambiguous exact advertising name is required; never choose another headset. */
internal object MoyoungMediaOutputPolicy {
    data class Peer(val id: Int, val address: String, val name: String)

    fun select(peers: List<Peer>, address: String, name: String?): Int? {
        val matchingAddress = peers.filter { address.isNotBlank() && it.address.equals(address, ignoreCase = true) }
        if (matchingAddress.size == 1) return matchingAddress.single().id
        val expectedName = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return peers.filter { it.name.trim().equals(expectedName, ignoreCase = true) }.singleOrNull()?.id
    }
}

internal object Bv300Continuity {
    // A late cancel after the SDK already delivered AudioStop is not a new stop command.
    fun cancelSession(streaming: Boolean, photo: Boolean, handsFree: Boolean, video: Boolean) =
        streaming && !photo && !handsFree && !video

    fun retryDelay(failed: Int): Long? = when (failed) {
        0 -> 3000L
        1 -> 6000L
        2 -> 12000L
        else -> null
    }
}
