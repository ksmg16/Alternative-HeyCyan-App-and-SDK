package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidLiveVideoCapture
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidVideoMode
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.VisionFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Feeds visual context only while Gemini Live itself is active.
 * Other Pro models/providers never instantiate or call this controller.
 *
 * Mutable scheduling state is owned by [scope] on the main dispatcher. Audio activity can arrive
 * from an IO coroutine, so it is dispatched onto this scope before touching that state.
 */
class GeminiLiveVisionController(
    context: Context,
    private val client: GeminiLiveClient,
    private val onStatus: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val captureInProgress = AtomicBoolean(false)
    private val encodingInProgress = AtomicBoolean(false)

    @Volatile
    private var active = false
    private var userSpeaking = false
    @Volatile
    private var lastAutomaticStillMs = 0L
    private var lastVideoFrameSentMs = 0L
    private var metaFramePendingForSpeechWindow = false
    private var latestMetaFrame: Bitmap? = null
    private var stillJob: Job? = null
    private var frameJob: Job? = null
    private var metaManager: MetaRaybanManager? = null
    private var startedMetaSession = false
    private var startedMetaStream = false

    /** Live video mode: the newest glasses frame, replaced as frames arrive; taken (owned) when sent. */
    private val latestStreamFrame = AtomicReference<VisionFrame?>(null)
    private var streamJob: Job? = null
    @Volatile private var streamFailed = false

    /** Shared with the physical photo button so two captures never run on the glasses at once. */
    val captureLock = Mutex()
    @Volatile private var lastManualImageMs = 0L
    private var budgetNoticeShown = false
    /** 8x8 grey signature of the last automatic image Gemini received ([sceneChanged]). */
    private var lastSentSignature: IntArray? = null

    val deviceClass: DeviceClass
        get() = DeviceProfileStore.selectedClass(appContext)

    val capabilities: GeminiLiveVisionCapabilities
        get() = GeminiLiveVisionPolicy.forDevice(deviceClass)

    private val automaticRefreshIntervalMs: Long?
        get() = GeminiLiveVisionPreferences.automaticRefreshIntervalMs(appContext)

    private var sceneClose: Job? = null
    @Volatile private var sceneGeneration = 0L
    private var questionVideo = false
    private var allowStillRecovery = false
    fun stopSceneVideo() {
        if (deviceClass != DeviceClass.MOYOUNG_W620) return
        sceneGeneration++
        sceneClose?.cancel()
        sceneClose = null
        streamJob?.cancel()
        streamJob = null
        streamFailed = false
        latestStreamFrame.getAndSet(null)?.bitmap?.recycle()
        Bv300LiveDiagnostics.video("안경 영상 종료 요청")
    }

    private suspend fun prepareSceneVideo(sameTurn: () -> Boolean): String? {
        if (android.os.Build.VERSION.SDK_INT >= 33 && appContext.checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Bv300LiveDiagnostics.video("주변 Wi-Fi 기기 권한 필요")
            return "wifi_permission"
        }
        if (streamJob?.isActive != true || streamFailed) {
            stopSceneVideo()
            startMoyoungStream()
        }
        val ticket = sceneGeneration
        val requestedAt = System.currentTimeMillis()
        sceneClose?.cancel()
        sceneClose = scope.launch {
            delay(65_000L)
            if (ticket == sceneGeneration) stopSceneVideo()
        }
        val manager = com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.getInstance(appContext)
        var stage = ""
        // Wi-Fi starts before VLC. Allow the full connection window and first frame startup.
        repeat(600) {
            if (!sameTurn()) {
                if (ticket == sceneGeneration) stopSceneVideo()
                return "cancelled"
            }
            if (it % 10 == 0 && stage != manager.videoStage) {
                stage = manager.videoStage
                onStatus(stage)
            }
            if (!active || ticket != sceneGeneration) return "cancelled"
            if (streamFailed || streamJob?.isActive != true) return "stream_failed"
            val frame = latestStreamFrame.get()
            if (frame != null && frame.timestampMs >= requestedAt &&
                System.currentTimeMillis() - frame.timestampMs in 0L..STREAM_FRAME_MAX_AGE_MS.toLong()) {
                sceneClose?.cancel()
                sceneClose = scope.launch {
                    delay(30_000L)
                    if (ticket == sceneGeneration) stopSceneVideo()
                }
                return null
            }
            delay(100L)
        }
        Bv300LiveDiagnostics.video("영상 준비 중 · 60초간 새 화면 미수신")
        return "no_frame"
    }

    fun start() {
        if (active) return
        active = true
        if (deviceClass == DeviceClass.MOYOUNG_W620 && client.selectiveScene) {
            questionVideo = Bv300AiSettings.videoOnQuestion(appContext)
            allowStillRecovery = Bv300AiSettings.fallbackStill(appContext)
            onStatus(if (!questionVideo) "장면 질문 시 사진 촬영" else if (allowStillRecovery) "영상 우선 · 영상 미수신 시 사진 1장" else "영상 우선 · 사진 재시도 꺼짐")
            return
        }
        if (deviceClass == DeviceClass.MOYOUNG_W620 &&
            GeminiLiveVisionPreferences.liveVideoEnabled(appContext)
        ) {
            startMoyoungStream()
            return
        }
        val streamMode = liveVideoMode()
        if (streamMode != null) {
            startGlassesStream(streamMode)
            return
        }
        if (automaticRefreshIntervalMs == null) {
            onStatus("Glasses vision: only the initial image; manual AI-photo button remains available")
            return
        }
        when (capabilities.mode) {
            GeminiLiveVisionCapabilities.Mode.LIVE_FRAMES -> startMetaLiveFrames()
            GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL -> {
                onStatus(if (client.selectiveScene) "장면 질문 대기 중" else "Glasses vision: fresh stills on eligible speech turns")
            }
            GeminiLiveVisionCapabilities.Mode.MANUAL_STILL -> {
                onStatus("Glasses vision: manual still images")
            }
            GeminiLiveVisionCapabilities.Mode.NONE -> {
                onStatus("Glasses vision: no compatible live camera source detected")
            }
        }
    }

    fun stop() {
        active = false
        sceneGeneration++
        sceneClose?.cancel()
        sceneClose = null
        userSpeaking = false
        metaFramePendingForSpeechWindow = false
        stillJob?.cancel()
        stillJob = null
        client.cancelDeferredVisualContext()
        frameJob?.cancel()
        frameJob = null
        streamJob?.cancel()
        streamJob = null
        streamFailed = false
        latestStreamFrame.getAndSet(null)?.bitmap?.recycle()
        lastSentSignature = null
        captureInProgress.set(false)
        encodingInProgress.set(false)
        latestMetaFrame = null

        metaManager?.let { manager ->
            if (startedMetaStream) manager.stopStreaming()
            if (startedMetaSession) manager.stopSession()
        }
        startedMetaStream = false
        startedMetaSession = false
        metaManager = null
    }

    fun close() {
        stop()
        scope.cancel()
    }

    suspend fun requestScene(words: String, sameTurn: () -> Boolean): String {
        val photo = Bv300ConversationPolicy.photoRequested(words)
        if (Bv300ConversationPolicy.blockScene(words)) return "cancelled"
        if (!active || deviceClass != DeviceClass.MOYOUNG_W620 || !client.selectiveScene || client.audioOnly) return "inactive"
        if (client.remainingVisualInputs() <= 0) return "limit"
        if ((photo || !questionVideo) && System.currentTimeMillis() - lastManualImageMs < MANUAL_IMAGE_DEDUPE_MS) return "recent"
        if (!captureLock.tryLock()) return "busy"
        try {
            Bv300LiveDiagnostics.beginView()
            val manager = com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.getInstance(appContext)
            if (!manager.isConnected()) {
                onStatus("카메라 제어 재연결 중")
                com.fersaiyan.cyanbridge.ui.AutoPairManager.requestConnect(appContext, "bv300_visual_question")
                val connected = kotlinx.coroutines.withTimeoutOrNull(21000L) {
                    while (active && sameTurn() && !manager.isConnected()) delay(150L)
                    manager.isConnected()
                }
                if (!active || !sameTurn()) return "cancelled"
                if (connected != true) {
                    onStatus("카메라 제어 연결 실패 · BLE")
                    return "ble_off"
                }
            }
            val failure = if (!photo && questionVideo) prepareSceneVideo(sameTurn) else null
            if (failure == "no_frame" || failure == "stream_failed")
                onStatus("영상 미수신 · " + manager.videoStage)
            val recovery = failure != null && Bv300ConversationPolicy.fallbackStill(
                allowStillRecovery, words, failure, active && sameTurn())
            if (failure != null && !recovery) {
                if (failure == "no_frame" || failure == "stream_failed") stopSceneVideo()
                return failure
            }
            val usePhoto = photo || recovery || !questionVideo
            if (photo || recovery) {
                val previous = streamJob
                stopSceneVideo()
                val ticket = sceneGeneration
                if (previous != null && kotlinx.coroutines.withTimeoutOrNull(4000L) { previous.join(); true } != true) return "busy"
                if (!active || ticket != sceneGeneration || !sameTurn()) return "cancelled"
                if (manager.liveVideoActive() || !manager.isConnected()) return "busy"
                if (System.currentTimeMillis() - lastManualImageMs < MANUAL_IMAGE_DEDUPE_MS) return "recent"
                Bv300LiveDiagnostics.viewSource(if (recovery) "영상 미수신 · 안경 사진 1장 요청" else "음성 요청으로 사진 한 장")
            }
            val generation = sceneGeneration
            val jpeg = if (!usePhoto) {
                val frame = latestStreamFrame.getAndSet(null) ?: return "no_frame"
                try {
                    if (System.currentTimeMillis() - frame.timestampMs > STREAM_FRAME_MAX_AGE_MS) return "no_frame"
                    withContext(Dispatchers.Default) { frame.bitmap.toGeminiLiveJpeg() }
                } finally { frame.bitmap.recycle() }
            } else {
                if (!active || !sameTurn()) return "cancelled"
                lastManualImageMs = System.currentTimeMillis()
                manager.captureLiveStill()
            }
            if (!active || generation != sceneGeneration || jpeg.isEmpty()) return "cancelled"
            if (!sameTurn()) return "cancelled"
            Bv300LiveDiagnostics.viewSource(when {
                recovery -> "영상 실패 후 안경 사진 수신"
                usePhoto -> "안경 사진 수신"
                else -> "안경 영상에서 새 화면 추출"
            })
            val sent = client.sendSceneFrame(jpeg, still = usePhoto) {
                active && generation == sceneGeneration && sameTurn()
            }
            if (!active || generation != sceneGeneration || !sameTurn()) return "cancelled"
            if (!sent) return "send_failed"
            onStatus(Bv300LiveDiagnostics.lastView + " · 전송 요청")
            if (!active || generation != sceneGeneration) return "cancelled"
            lastManualImageMs = System.currentTimeMillis()
            return "sent"
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            return "timeout"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return "failed"
        } finally { captureLock.unlock() }
    }

    fun onSpeechActivity(speaking: Boolean) {
        if (deviceClass == DeviceClass.MOYOUNG_W620 && client.selectiveScene) return
        scope.launch {
            if (!active) return@launch
            val changedToSpeaking = speaking && !userSpeaking
            val changedToSilent = !speaking && userSpeaking
            userSpeaking = speaking
            if (photoAtSpeechEnd()) {
                // HeyCyan over its own mic: the glasses drop mic audio while a photo transfers, so the
                // still is taken once the user stops talking. The turn is held from the end of speech;
                // speech that resumes within the debounce cancels the photo and keeps streaming.
                if (changedToSpeaking) {
                    endPhotoJob?.cancel()
                    endPhotoJob = null
                    if (!captureInProgress.get()) client.releaseAudioAfterVisualContext()
                } else if (changedToSilent && (streamJob == null || streamFailed) &&
                    capabilities.mode == GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL
                ) {
                    client.deferAudioForVisualContext()
                    endPhotoJob?.cancel()
                    endPhotoJob = scope.launch {
                        delay(END_PHOTO_DEBOUNCE_MS)
                        Log.i(TAG, "Speech ended ${END_PHOTO_DEBOUNCE_MS} ms ago; taking the turn's photo (glasses mic)")
                        maybeCaptureAutomaticStill()
                        if (!captureInProgress.get()) client.releaseAudioAfterVisualContext()
                    }
                }
                return@launch
            }
            if (!changedToSpeaking) return@launch

            if (streamJob != null && !streamFailed) {
                sendLatestStreamFrame()
                return@launch
            }
            when (capabilities.mode) {
                GeminiLiveVisionCapabilities.Mode.LIVE_FRAMES -> {
                    val now = System.currentTimeMillis()
                    val due = GeminiLiveVisionPolicy.shouldSendVideoFrame(
                        capabilities = capabilities,
                        userSpeaking = true,
                        nowMs = now,
                        lastFrameSentMs = lastVideoFrameSentMs,
                        encodingInProgress = encodingInProgress.get(),
                        refreshIntervalMs = automaticRefreshIntervalMs,
                    )
                    if (due) {
                        metaFramePendingForSpeechWindow = true
                        maybeSendLatestMetaFrame()
                    }
                }
                GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL -> maybeCaptureAutomaticStill()
                else -> Unit
            }
        }
    }

    private var endPhotoJob: Job? = null

    /**
     * Photo at the end of each speech turn instead of its start: HeyCyan Live on its own (BLE) mic,
     * whose audio stops during a photo transfer. Debug builds: `debug.cyanbridge.live_photo_at` =
     * `start` keeps the usual order.
     */
    private fun photoAtSpeechEnd(): Boolean {
        if (deviceClass == DeviceClass.MOYOUNG_W620)
            return (streamJob == null || streamFailed) && client.glassesBleInputActive
        if (deviceClass != DeviceClass.HEY_CYAN || !client.glassesBleInputActive) return false
        if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return true
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.live_photo_at"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("") != "start"
    }

    fun onVisualContextSent() {
        scope.launch {
            val now = System.currentTimeMillis()
            lastAutomaticStillMs = now
            lastVideoFrameSentMs = now
        }
    }

    /** The physical photo button sent an image: automatic images skip the next few seconds. */
    fun onManualImageSent() {
        lastManualImageMs = System.currentTimeMillis()
        onVisualContextSent()
    }

    private fun liveVideoMode(): WalkingAidVideoMode? {
        if (!GeminiLiveVisionPreferences.liveVideoEnabled(appContext)) return null
        return when (deviceClass) {
            DeviceClass.HEY_CYAN -> WalkingAidVideoMode.HEYCYAN_VIDEO
            DeviceClass.EYEVUE -> WalkingAidVideoMode.EYEVUE_VIDEO
            DeviceClass.MENTRA_LIVE -> WalkingAidVideoMode.MENTRA_VIDEO
            DeviceClass.TUNEBUDS -> WalkingAidVideoMode.TUNEBUDS_VIDEO
            else -> null // Meta keeps its DAT stream path (LIVE_FRAMES); others fall back to stills.
        }
    }

    private fun startMoyoungStream() {
        streamFailed = false
        val generation = sceneGeneration
        onStatus("BV300 라이브 영상 연결 시작 · 첫 프레임 대기")
        streamJob = scope.launch {
            try {
                WalkingAidLiveVideoCapture(appContext, featureName = "BV300 Gemini Live").collectMoyoung { frame ->
                    if (!active || generation != sceneGeneration) {
                        frame.bitmap.recycle()
                        return@collectMoyoung
                    }
                    val previous = latestStreamFrame.getAndSet(frame)
                    if (previous == null) {
                        Bv300LiveDiagnostics.video("BV300 안경 RTSP 영상 프레임 수신")
                        onStatus("BV300 안경 영상 수신 · 말로 질문하세요")
                    }
                    previous?.bitmap?.recycle()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation != sceneGeneration) return@launch
                streamFailed = true
                latestStreamFrame.getAndSet(null)?.bitmap?.recycle()
                Bv300LiveDiagnostics.video(if (questionVideo) "안경 영상 미수신" else "BV300 영상 수신 실패 · 자동 촬영 모드로 전환")
                if (active) onStatus(if (questionVideo) "영상 미수신" else "BV300 라이브 영상 실패 · 다음 질문부터 자동 촬영 시도")
                Log.w(TAG, "BV300 live video failed", error)
            }
        }
    }

    /** Keeps the glasses' video open for the session; only the newest frame is kept. */
    private fun startGlassesStream(mode: WalkingAidVideoMode) {
        streamFailed = false
        onStatus("Glasses vision: starting live video; the newest frame goes to Gemini when you speak")
        streamJob = scope.launch {
            try {
                if (mode == WalkingAidVideoMode.TUNEBUDS_VIDEO) {
                    val micFirst = client.awaitGlassesMicBeforeVideo(TUNEBUDS_MIC_BEFORE_VIDEO_MS)
                    Log.i(TAG, "TuneBuds video starts after the glasses mic check (glasses mic streaming=$micFirst)")
                }
                WalkingAidLiveVideoCapture(appContext, featureName = "Gemini Live").collect(mode) { frame ->
                    if (!active) {
                        frame.bitmap.recycle()
                        return@collect
                    }
                    latestStreamFrame.getAndSet(frame)?.bitmap?.recycle()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                streamFailed = true
                latestStreamFrame.getAndSet(null)?.bitmap?.recycle()
                Log.w(TAG, "Live video unavailable; using photos on speech instead", error)
                if (active) onStatus("Glasses vision: live video unavailable (${error.message}); photos on speech instead")
            }
        }
    }

    private fun sendLatestStreamFrame() {
        val frame = latestStreamFrame.getAndSet(null)
        val now = System.currentTimeMillis()
        if (frame == null || now - frame.timestampMs > STREAM_FRAME_MAX_AGE_MS) {
            Log.i(TAG, "Speech turn: no fresh stream frame (newest age=${frame?.let { now - it.timestampMs }} ms)")
            frame?.bitmap?.recycle()
            // The video holds the glasses (no stills while it runs); it is still starting or stalled.
            onStatus("Glasses vision: live video not delivering frames yet")
            if (deviceClass == DeviceClass.MOYOUNG_W620) Bv300LiveDiagnostics.video("BV300 최신 영상 프레임 미수신")
            return
        }
        if (!automaticImageAllowed() || encodingInProgress.get()) {
            frame.bitmap.recycle()
            return
        }
        val signature = frame.bitmap.signature()
        if (deviceClass != DeviceClass.MOYOUNG_W620 && !sceneChanged(signature)) {
            frame.bitmap.recycle()
            onStatus("Glasses vision: same view as the last image; not resent")
            return
        }
        encodingInProgress.set(true)
        frameJob = scope.launch {
            try {
                val jpeg = withContext(Dispatchers.Default) { frame.bitmap.toGeminiLiveJpeg() }
                if (active && jpeg.isNotEmpty() && client.sendVideoFrame(jpeg)) {
                    lastSentSignature = signature
                    lastVideoFrameSentMs = System.currentTimeMillis()
                    Log.i(TAG, "Speech turn: stream frame sent (${jpeg.size} bytes, age ${now - frame.timestampMs} ms)")
                    onStatus("Glasses vision: newest live frame sent")
                    if (deviceClass == DeviceClass.MOYOUNG_W620)
                        Bv300LiveDiagnostics.video("BV300 최신 영상 프레임 Gemini 전송 요청 완료")
                } else if (deviceClass == DeviceClass.MOYOUNG_W620) {
                    Bv300LiveDiagnostics.video("BV300 영상 프레임 AI 전송 실패")
                }
            } finally {
                frame.bitmap.recycle()
                encodingInProgress.set(false)
            }
        }
    }

    /**
     * The physical photo button while live video runs (the video holds the glasses, so no photo can
     * be taken): sends the newest frame at once. False when there is no live frame to send.
     */
    fun sendNewestFrameForButton(): Boolean {
        if (!active || streamJob == null || streamFailed) return false
        val frame = latestStreamFrame.getAndSet(null) ?: return false
        if (System.currentTimeMillis() - frame.timestampMs > STREAM_FRAME_MAX_AGE_MS || client.remainingVisualInputs() <= 0) {
            frame.bitmap.recycle()
            return false
        }
        val signature = frame.bitmap.signature()
        scope.launch {
            try {
                val jpeg = withContext(Dispatchers.Default) { frame.bitmap.toGeminiLiveJpeg() }
                if (active && jpeg.isNotEmpty() && client.sendVideoFrame(jpeg)) {
                    lastSentSignature = signature
                    onManualImageSent()
                    onStatus("Glasses vision: photo button sent the newest live frame")
                }
            } finally {
                frame.bitmap.recycle()
            }
        }
        return true
    }

    /** Free/Economy sessions allow ten images; keep [RESERVED_FOR_MANUAL] for the photo button. */
    private fun automaticImageAllowed(): Boolean {
        if (System.currentTimeMillis() - lastManualImageMs < MANUAL_IMAGE_DEDUPE_MS) return false
        if (client.remainingVisualInputs() <= RESERVED_FOR_MANUAL) {
            if (!budgetNoticeShown) onStatus("Glasses vision: image budget kept for the photo button")
            budgetNoticeShown = true
            return false
        }
        return true
    }

    private fun sceneChanged(signature: IntArray): Boolean {
        val previous = lastSentSignature ?: return true
        val meanDiff = signature.indices.sumOf { abs(signature[it] - previous[it]) } / signature.size
        return meanDiff >= SCENE_CHANGE_THRESHOLD
    }

    private fun Bitmap.signature(): IntArray {
        val small = Bitmap.createScaledBitmap(this, SIGNATURE_EDGE, SIGNATURE_EDGE, true)
        val pixels = IntArray(SIGNATURE_EDGE * SIGNATURE_EDGE)
        small.getPixels(pixels, 0, SIGNATURE_EDGE, 0, 0, SIGNATURE_EDGE, SIGNATURE_EDGE)
        if (small !== this) small.recycle()
        return IntArray(pixels.size) { i ->
            val p = pixels[i]
            (((p shr 16) and 0xff) * 3 + ((p shr 8) and 0xff) * 6 + (p and 0xff)) / 10
        }
    }

    private fun maybeCaptureAutomaticStill() {
        val now = System.currentTimeMillis()
        if (!automaticImageAllowed()) return
        if (!GeminiLiveVisionPolicy.shouldCaptureAutomaticStill(
                capabilities = capabilities,
                nowMs = now,
                lastAutomaticStillMs = lastAutomaticStillMs,
                captureInProgress = captureInProgress.get(),
                refreshIntervalMs = automaticRefreshIntervalMs,
            )
        ) return
        if (!captureLock.tryLock()) return // The photo button is capturing; that image covers this turn.
        if (!captureInProgress.compareAndSet(false, true)) {
            captureLock.unlock()
            return
        }

        // HeyCyan makes an audible shutter sound when the capture command is issued. Start the
        // cooldown on the attempt, not on successful transfer, so a BLE/thumbnail failure cannot
        // make the next utterance immediately trigger another shutter.
        lastAutomaticStillMs = now
        client.deferAudioForVisualContext()
        stillJob = scope.launch {
            client.recordVisionCaptureStarted()
            var captured = false
            var captureError: Throwable? = null
            try {
                onStatus("Glasses vision: capturing a fresh still while you speak")
                // EyeVue over its BLE mic: the reply's tail on A2DP would slow the BLE photo.
                if (client.glassesBleInputActive) client.awaitReplyAudioDrained(REPLY_DRAIN_WAIT_MS)
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        // Live stills arrive while the user speaks: no larger than Clearer, so they land
                        // before the turn ends (Detailed doubles the BLE download).
                        val chosen = ImageQuestionPreferences.thumbnailQuality(appContext)
                        val live = if (chosen.sdkValue > ImageThumbnailQuality.CLEARER.sdkValue) ImageThumbnailQuality.CLEARER else chosen
                        GeminiLiveGlassesImageCapture(appContext).capture(live)
                    }
                }
                result.onSuccess { jpeg ->
                    captured = true
                    if (active) {
                        val sent = if (client.labelledStills()) client.sendLabelledStill(jpeg) else client.sendVideoFrame(jpeg)
                        if (deviceClass == DeviceClass.MOYOUNG_W620)
                            Bv300LiveDiagnostics.photo(if (sent) "자동 촬영 JPEG Gemini 전송 요청 완료" else "자동 촬영 JPEG AI 전송 실패")
                        if (sent) onStatus("Glasses vision: fresh still queued")
                        else onStatus("Glasses vision: image was not queued; Live connection is not ready")
                    }
                }.onFailure { error ->
                    captureError = error
                    if (deviceClass == DeviceClass.MOYOUNG_W620)
                        Bv300LiveDiagnostics.photo("BV300 자동 촬영 또는 전송 실패")
                    if (active) onStatus("Glasses vision: ${error.message ?: "automatic still unavailable"}")
                }
            } finally {
                client.recordVisionCaptureFinished(captured, captureError)
                captureInProgress.set(false)
                captureLock.unlock()
                if (active) client.releaseAudioAfterVisualContext()
                else client.cancelDeferredVisualContext()
            }
        }
    }

    private fun startMetaLiveFrames() {
        val manager = MetaRaybanManager.getInstance(appContext)
        metaManager = manager
        manager.initialize()

        if (manager.isStreaming.value) {
            // MetaRaybanManager currently owns one frame callback for its stream, so stealing an
            // already-active stream would break the feature that started it.
            onStatus("Meta camera is already in use; Gemini Live video sampling is paused")
            return
        }

        manager.checkCameraPermission(
            onGranted = {
                if (!active) return@checkCameraPermission
                val hadSession = manager.deviceSessionState.value.name == "STARTED"
                manager.startSession(
                    onSuccess = {
                        if (!active) return@startSession
                        startedMetaSession = !hadSession
                        manager.startStreaming(
                            onFrame = { frame -> onMetaFrame(frame) },
                            onSuccess = {
                                if (!active) return@startStreaming
                                startedMetaStream = true
                                onStatus("Meta camera live: one fresh frame on each eligible speech turn")
                            },
                            onError = { message ->
                                if (active) onStatus("Meta live camera unavailable: $message")
                            },
                        )
                    },
                    onError = { message ->
                        if (active) onStatus("Meta camera session unavailable: $message")
                    },
                )
            },
            onRequestNeeded = {
                if (active) onStatus("Meta camera permission is required before Live vision can start")
            },
            onError = { message ->
                if (active) onStatus("Meta camera permission check failed: $message")
            },
        )
    }

    private fun onMetaFrame(bitmap: Bitmap) {
        if (!active) return
        latestMetaFrame = bitmap
        if (metaFramePendingForSpeechWindow) maybeSendLatestMetaFrame()
    }

    private fun maybeSendLatestMetaFrame() {
        val frame = latestMetaFrame ?: return
        val now = System.currentTimeMillis()
        val due = GeminiLiveVisionPolicy.shouldSendVideoFrame(
            capabilities = capabilities,
            userSpeaking = userSpeaking,
            nowMs = now,
            lastFrameSentMs = lastVideoFrameSentMs,
            encodingInProgress = encodingInProgress.get(),
            refreshIntervalMs = automaticRefreshIntervalMs,
        )
        if (!due || !automaticImageAllowed()) return
        val signature = frame.signature()
        if (!sceneChanged(signature)) {
            metaFramePendingForSpeechWindow = false
            return
        }
        if (!encodingInProgress.compareAndSet(false, true)) return
        metaFramePendingForSpeechWindow = false

        frameJob = scope.launch {
            val jpeg = withContext(Dispatchers.Default) { frame.toGeminiLiveJpeg() }
            if (active && userSpeaking && jpeg.isNotEmpty()) {
                if (client.sendVideoFrame(jpeg)) {
                    lastVideoFrameSentMs = System.currentTimeMillis()
                    lastSentSignature = signature
                }
            }
            encodingInProgress.set(false)
        }
    }

    private fun Bitmap.toGeminiLiveJpeg(): ByteArray {
        val longest = maxOf(width, height)
        val target = if (longest > MAX_FRAME_EDGE_PX) {
            val scale = MAX_FRAME_EDGE_PX.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                this,
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            this
        }
        return ByteArrayOutputStream().use { output ->
            target.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            if (target !== this) target.recycle()
            output.toByteArray()
        }
    }

    private companion object {
        const val TUNEBUDS_MIC_BEFORE_VIDEO_MS = 12_000L
        const val END_PHOTO_DEBOUNCE_MS = 400L
        const val TAG = "GeminiLiveVision"
        const val MAX_FRAME_EDGE_PX = 768
        const val JPEG_QUALITY = 72
        /** A live frame older than this is stale (stream stalled); a still is taken instead. */
        const val STREAM_FRAME_MAX_AGE_MS = 3_000L
        const val RESERVED_FOR_MANUAL = 2
        /** Longest a per-turn photo waits for the reply audio to finish. */
        const val REPLY_DRAIN_WAIT_MS = 1_500L
        const val MANUAL_IMAGE_DEDUPE_MS = 4_000L
        const val SIGNATURE_EDGE = 8
        /** Mean grey-level change (0-255) over the 8x8 signature that counts as a new view. */
        const val SCENE_CHANGE_THRESHOLD = 6
    }
}

