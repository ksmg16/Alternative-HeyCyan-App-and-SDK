package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.ai.router.UrlConnectionHttpTransport
import com.fersaiyan.cyanbridge.network.InternetRoute
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.ConnectionSpec

/**
 * The one OkHttp client of every Live session: its WebSocket and its relay calls (token, renewal,
 * usage, vision diagnostics, end). It shares the app's relay connection pool and dispatcher, and is
 * built once per process so its socket factory and DNS stay the same objects: OkHttp only reuses a
 * pooled connection for the same address, which includes the DNS. A new session's token request
 * can then reuse the TLS connection of the previous session's calls.
 */
internal object GeminiLiveHttp {
    @Volatile private var client: OkHttpClient? = null

    fun client(context: Context): OkHttpClient = client ?: synchronized(this) {
        client ?: build(context.applicationContext).also { client = it }
    }

    private fun build(appContext: Context): OkHttpClient = LiveCloudTransport.secure(UrlConnectionHttpTransport.client.newBuilder())
        // Live video binds the process to the glasses' Wi-Fi Direct network (no internet): the
        // websocket, token and relay reports must still use the phone's internet network.
        .socketFactory(InternetRoute.socketFactory(appContext))
        .dns(InternetRoute.dns(appContext))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
}

/** The glasses' local media server is HTTP. Cloud AI must never use that exception:
 * don't send prompts, audio, images or authentication over cleartext or through redirects.
 * Default platform TLS certificate and hostname verification remain enabled.
 */
internal object LiveCloudTransport {
    fun secure(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .followRedirects(false)
        .followSslRedirects(false)
}
