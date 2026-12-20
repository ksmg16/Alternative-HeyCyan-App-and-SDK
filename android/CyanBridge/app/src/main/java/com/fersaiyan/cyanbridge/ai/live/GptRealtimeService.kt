package com.fersaiyan.cyanbridge.ai.live

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.network.InternetRoute
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Personal-use GPT Realtime session for BV300. No API key in source or APK. */
class GptRealtimeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manager by lazy { getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    // Keep the internet WebSocket off the glasses-only Wi-Fi Direct network.
    // Lazy initialization waits until the Android Service has an attached context.
    private val httpDelegate = lazy {
        LiveCloudTransport.secure(OkHttpClient.Builder())
            .socketFactory(InternetRoute.socketFactory(applicationContext))
            .dns(InternetRoute.dns(applicationContext))
            .connectTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
    private val http by httpDelegate
    private val resampler = GptRealtimeProtocol.Resampler()
    private val playEpoch = AtomicInteger()
    private data class Playback(val epoch: Int, val bytes: ByteArray, val completionTicket: Long? = null)
    private val playback = Channel<Playback>(128)
    private val photos = ArrayDeque<Pair<ByteArray, String>>()
    private lateinit var audio: GeminiLiveAudioIo
    private var wake: PowerManager.WakeLock? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready = false
    private var started = false
    private var responding = false
    private var speechActive = false
    @Volatile private var finishing = false
    private var startTimeout: Job? = null
    private var routeTimeout: Job? = null
    private var pendingPhotos = 0
    private var outputRouteLastReported = ""
    private var replyTicket: Long? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "BV300 GPT Realtime", NotificationManager.IMPORTANCE_DEFAULT))
        audio = GeminiLiveAudioIo(applicationContext, audioScope,
            onFocusLost = { scope.launch { finishSession("오디오 연결 종료") } },
            onFocusLostTransiently = { scope.launch { pauseInput() } },
            onFocusGained = { scope.launch { if (ready) startInput() } },
            onRouteChanged = {},
            onCaptureError = { reason -> scope.launch { finishSession(reason) } })
        audio.echoGate.minBargeInRms = Double.MAX_VALUE
        audio.echoGate.tailMs = 650
        audioScope.launch {
            for (packet in playback) {
                if (packet.epoch == playEpoch.get() && ready) {
                    runCatching {
                        val completion = packet.completionTicket
                        if (completion != null) {
                            audio.awaitPlaybackDrained(15_000L)
                            scope.launch {
                                if (packet.epoch == playEpoch.get()) com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.instanceOrNull()?.modelReplyFinished(completion)
                            }
                            return@runCatching
                        }
                        audio.play(packet.bytes) {}
                        val route = audio.bv300PlaybackRouteLabel()
                        scope.launch {
                            if (ready && !finishing && route != outputRouteLastReported) {
                                outputRouteLastReported = route
                                manager.notify(ID, notification("GPT 대화 중"))
                            }
                        }
                    }.onFailure { scope.launch { finishSession("GPT 음성 출력 오류") } }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == STOP) { finishSession(null); return START_NOT_STICKY }
        if (finishing) return START_NOT_STICKY
        if (!started) {
            started = true
            running = true
            Bv300LiveDiagnostics.gptConnecting()
            if (!runCatching {
                ServiceCompat.startForeground(this, ID, notification("GPT 연결 중"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            }.isSuccess) {
                finishSession("마이크 권한 또는 백그라운드 실행 제한")
                return START_NOT_STICKY
            }
            val key = Bv300AiSettings.apiKey(this)
            if (key.isBlank()) { finishSession("설정에서 OpenAI API 키를 입력하세요"); return START_NOT_STICKY }
            if (GeminiLiveForegroundService.sessionRunning) { finishSession("Gemini 세션을 먼저 종료하세요"); return START_NOT_STICKY }
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "bv300:gpt").apply { setReferenceCounted(false); acquire(15 * 60_000L) }
            scope.launch { delay(15 * 60_000L); finishSession("15분 세션 종료") }
            startTimeout = scope.launch { delay(30_000L); if (!ready) finishSession("GPT 연결 시간 초과") }
            connect(key)
        }
        if (intent.getBooleanExtra(REQUEST_PHOTO, false)) {
            com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.instanceOrNull()?.requestAiPhoto()
        }
        intent.getStringExtra(IMAGE)?.let { enqueuePhoto(it, intent.getStringExtra(PROMPT).orEmpty()) }
        return START_NOT_STICKY
    }

    private fun connect(key: String) {
        val request = Request.Builder().url(GptRealtimeProtocol.URL)
            .header("Authorization", "Bearer " + key).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (!ws.send(GptRealtimeProtocol.sessionUpdate(Bv300AiSettings.livePrompt(this@GptRealtimeService)).toString())) {
                    scope.launch { finishSession("GPT 세션 설정 전송 실패") }
                }
            }
            override fun onMessage(ws: WebSocket, text: String) {
                scope.launch {
                    if (finishing || ws !== socket) return@launch
                    runCatching { handle(JSONObject(text)) }
                        .onFailure { finishSession("GPT 응답 처리 오류") }
                }
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                scope.launch { if (!finishing) finishSession("GPT 연결 실패" + (response?.code?.let { " (HTTP " + it + ")" } ?: "")) }
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                scope.launch { if (!finishing) finishSession("GPT 연결 종료 (" + code + ")") }
            }
        })
    }

    private fun handle(event: JSONObject) {
        when (event.optString("type")) {
            "session.updated" -> if (!ready) {
                ready = true
                Bv300LiveDiagnostics.setupConfirmed()
                startTimeout?.cancel()
                manager.notify(ID, notification("GPT 연결됨 · 안경 마이크 확인 중"))
                startInput()
                sendNextPhoto()
            }
            "input_audio_buffer.speech_started" -> {
                speechActive = true
                replyTicket?.let { com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.instanceOrNull()?.modelReplyFinished(it, true) }
                replyTicket = null
                playEpoch.incrementAndGet()
                audio.interruptPlayback()
            }
            "input_audio_buffer.speech_stopped" -> { speechActive = false; responding = true }
            "response.created" -> responding = true
            "response.output_audio.delta" -> {
                Bv300LiveDiagnostics.response("GPT 서버 음성 응답 수신")
                val bytes = Base64.decode(event.optString("delta"), Base64.DEFAULT)
                if (bytes.isNotEmpty() && replyTicket == null) replyTicket = com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.instanceOrNull()?.modelReplyStarted()
                if (bytes.isNotEmpty() && !playback.trySend(Playback(playEpoch.get(), bytes)).isSuccess) finishSession("GPT 음성 버퍼 초과")
            }
            "response.done" -> {
                replyTicket?.let { if (!playback.trySend(Playback(playEpoch.get(), ByteArray(0), it)).isSuccess) finishSession("GPT 음성 버퍼 초과") }
                replyTicket = null
                responding = false; sendNextPhoto()
            }
            "error" -> {
                val code = event.optJSONObject("error")?.optString("code").orEmpty()
                if (code == "conversation_already_has_active_response") {
                    responding = true
                } else {
                    // Do not log server messages that may contain sensitive prompt/credential data.
                    finishSession("GPT 오류: " + code.ifBlank { "API 요청 실패" })
                }
            }
        }
    }

    private fun hasGlassesAudio(): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val type = audioManager.communicationDevice?.type
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn
        }
    }.getOrDefault(false)

    private fun startInput() {
        if (!ready || finishing || !audio.captureEnabled.compareAndSet(false, true)) return
        if (!audio.hasRecordPermission()) { finishSession("마이크 권한 필요"); return }
        audio.requestAudioFocus()
        if (!audio.microphoneAvailable) { audio.captureEnabled.set(false); return }
        if (com.fersaiyan.cyanbridge.devices.DeviceProfileStore.selectedClass(applicationContext) ==
            com.fersaiyan.cyanbridge.shared.devices.DeviceClass.MOYOUNG_W620) {
            routeTimeout?.cancel()
            manager.notify(ID, notification("GPT 연결됨 · BV300 AI 버튼으로 말하기"))
            audio.startGlassesMicInput(onPcm = { pcm ->
                if (ready && !finishing && audio.captureEnabled.get()) sendInputPcm(pcm)
            }, onUnavailable = { scope.launch { finishSession("BV300 안경 마이크 연결 실패") } })
            return
        }
        audio.startPhoneInput(keepRunning = { ready && !finishing }, onPcm = { pcm ->
            // Never silently send the phone's built-in mic when glasses HFP is absent.
            if (ready && hasGlassesAudio()) sendInputPcm(pcm)
        })
        routeTimeout?.cancel()
        routeTimeout = scope.launch {
            var missing = 0
            while (ready && !finishing && audio.captureEnabled.get()) {
                if (hasGlassesAudio()) {
                    if (missing > 0) manager.notify(ID, notification("GPT 대화 중 · 블루투스 마이크"))
                    missing = 0
                } else {
                    missing++
                    if (missing >= 8) { finishSession("안경 블루투스 통화 오디오 연결 필요"); break }
                }
                delay(1000L)
            }
        }
    }

    private fun sendInputPcm(pcm: ByteArray) {
        val data = resampler.convert(audio.echoGate.filter(pcm))
        if (data.isNotEmpty()) {
            val ws = socket
            if (ws != null && ws.queueSize() < 2_000_000L) {
                if (!ws.send(GptRealtimeProtocol.appendAudio(Base64.encodeToString(data, Base64.NO_WRAP)).toString())) {
                    scope.launch { finishSession("GPT 음성 전송 실패") }
                }
            } else if (ws != null) scope.launch { finishSession("GPT 네트워크 지연") }
        }
    }

    private fun pauseInput() {
        audio.captureEnabled.set(false)
        routeTimeout?.cancel()
        audio.stopPhoneInput()
        audio.stopGlassesMicInput()
    }

    private fun enqueuePhoto(path: String, prompt: String) {
        if (pendingPhotos + photos.size >= 4) return
        pendingPhotos++
        scope.launch {
            val data = withContext(Dispatchers.IO) {
                runCatching {
                    val f = File(path)
                    val root = File(cacheDir, "moyoung-live").canonicalFile
                    check(f.canonicalFile.parentFile == root && f.isFile && f.length() in 4L..8_000_000L)
                    prepareJpeg(f)
                }.getOrNull()
            }
            pendingPhotos--
            if (data != null && !finishing) {
                Bv300LiveDiagnostics.photo("JPEG 검증 완료 · GPT 전송 대기")
                photos.add(data to prompt.ifBlank { "안경으로 찍은 사진을 한국어로 설명해 주세요." })
                manager.notify(ID, notification("BV300 안경 사진 수신 완료"))
                sendNextPhoto()
            } else if (!finishing) {
                Bv300LiveDiagnostics.photo("GPT 사진 검증 실패")
                manager.notify(ID, notification("BV300 사진 검증 실패 · 사진 없이 답변하지 않음"))
            }
        }
    }

    private fun prepareJpeg(file: File): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0 &&
            bounds.outWidth.toLong() * bounds.outHeight.toLong() <= 60_000_000L) { "Invalid photo dimensions" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2560) sample *= 2
        val bitmap = checkNotNull(BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }))
        var current = bitmap
        try {
            for (maxEdge in listOf(1600, 1200, 800)) {
                val edge = maxOf(current.width, current.height)
                if (edge > maxEdge) {
                    val scale = maxEdge.toFloat() / edge
                    val resized = Bitmap.createScaledBitmap(current, maxOf(1, (current.width * scale).toInt()),
                        maxOf(1, (current.height * scale).toInt()), true)
                    if (current !== bitmap && current !== resized) current.recycle()
                    current = resized
                }
                for (quality in listOf(88, 72, 55)) {
                    val result = ByteArrayOutputStream().use {
                        check(current.compress(Bitmap.CompressFormat.JPEG, quality, it))
                        it.toByteArray()
                    }
                    if (result.size <= 600_000) return result
                }
            }
            error("Photo is too large")
        } finally {
            if (current !== bitmap) current.recycle()
            bitmap.recycle()
        }
    }

    private fun sendNextPhoto() {
        if (!ready || finishing || responding || speechActive || photos.isEmpty()) return
        val ws = socket ?: return
        val (bytes, prompt) = photos.removeFirst()
        val payload = GptRealtimeProtocol.imageItem(Base64.encodeToString(bytes, Base64.NO_WRAP), prompt)
        responding = true
        if (!ws.send(payload.toString()) || !ws.send(GptRealtimeProtocol.createResponse().toString())) {
            Bv300LiveDiagnostics.photo("GPT 사진 전송 실패")
            finishSession("GPT 사진 전송 실패")
        } else Bv300LiveDiagnostics.photo("GPT 사진 및 response.create 전송 요청 완료")
    }

    private fun notification(detail: String): android.app.Notification {
        val stop = PendingIntent.getService(this, ID, Intent(this, GptRealtimeService::class.java).setAction(STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val detailWithRoute = detail + "\n" + audio.bv300PlaybackRouteLabel()
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("BV300 · GPT Realtime").setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detailWithRoute)).setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true).addAction(0, "종료", stop).build()
    }

    private fun finishSession(reason: String?) {
        if (finishing) return
        finishing = true; ready = false; running = false
        replyTicket?.let { com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.instanceOrNull()?.modelReplyFinished(it, true) }
        replyTicket = null
        if (reason != null) {
            Bv300LiveDiagnostics.sessionError()
            Log.i("BV300GPT", reason)
            runCatching { manager.notify(ERROR_ID, NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher).setContentTitle("BV300 GPT 세션 종료")
                .setContentText(reason).setAutoCancel(true).build()) }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        finishing = true; ready = false; running = false
        startTimeout?.cancel()
        routeTimeout?.cancel()
        if (::audio.isInitialized) {
            pauseInput()
            playback.close()
            audio.interruptPlayback()
            audio.stopPlayback()
            audio.endSession()
        }
        socket?.close(1000, "session ended"); socket = null
        wake?.let { if (it.isHeld) it.release() }
        audioScope.cancel(); scope.cancel()
        if (httpDelegate.isInitialized()) {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "bv300_gpt_live"
        private const val ID = 7318
        private const val ERROR_ID = 7319
        private const val STOP = "bv300.gpt.stop"
        private const val REQUEST_PHOTO = "bv300.gpt.request_photo"
        private const val IMAGE = "bv300.gpt.image"
        private const val PROMPT = "bv300.gpt.prompt"
        @Volatile var running = false
            private set

        fun start(context: Context, imagePath: String? = null, prompt: String? = null, requestBv300Photo: Boolean = false) {
            val intent = Intent(context, GptRealtimeService::class.java).putExtra(IMAGE, imagePath).putExtra(PROMPT, prompt).putExtra(REQUEST_PHOTO, requestBv300Photo)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GptRealtimeService::class.java))
        }
    }
}
