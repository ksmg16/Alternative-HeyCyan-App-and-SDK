package com.fersaiyan.cyanbridge.devices.moyoung

import com.fersaiyan.cyanbridge.media.rtsp.GlassesLiveConnection
import kotlinx.coroutines.flow.first
import java.io.IOException

/** Camera stream owned by the selected MoYoung device for the duration of an AI session. */
internal class MoyoungLiveConnection(private val manager: MoyoungW620Manager) : GlassesLiveConnection {
    private val owner = Any()
    override suspend fun open(onStatus: (String, String) -> Unit): String =
        manager.openLiveVideo(owner, onStatus)
    override suspend fun close() = manager.closeLiveVideo(owner)
    override suspend fun awaitFailure(): Throwable {
        manager.state.first { it.protocolState != "CONNECTED" }
        return IOException("BV300 BLE 연결이 끊겨 영상 세션을 종료합니다.")
    }
}
