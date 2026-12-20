package com.fersaiyan.cyanbridge.devices.moyoung

import java.net.URI

/** A camera address must be an RTSP endpoint supplied by the currently selected local device. */
internal object MoyoungLiveUrlPolicy {
    fun usable(value: String): Boolean = runCatching {
        val uri = URI(value)
        val host = uri.host.orEmpty()
        val rawParts = host.split('.')
        val parts = rawParts.mapNotNull(String::toIntOrNull)
        // Allow private IPv4 and link-local only; never connect to a public/embedded-auth URL.
        val local = rawParts.size == 4 && parts.size == 4 && parts.all { it in 0..255 } &&
            (parts[0] == 10 || parts[0] == 192 && parts[1] == 168 ||
                parts[0] == 172 && parts[1] in 16..31 || parts[0] == 169 && parts[1] == 254)
        uri.scheme.equals("rtsp", ignoreCase = true) && local &&
            uri.userInfo == null && uri.fragment == null && (uri.port == -1 || uri.port in 1..65535)
    }.getOrDefault(false)
}
