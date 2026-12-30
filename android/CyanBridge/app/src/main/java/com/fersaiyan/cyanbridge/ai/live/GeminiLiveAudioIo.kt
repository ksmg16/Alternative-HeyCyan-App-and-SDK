package com.fersaiyan.cyanbridge.ai.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveProtocol.INPUT_SAMPLE_RATE_HZ
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveProtocol.OUTPUT_SAMPLE_RATE_HZ
import com.fersaiyan.cyanbridge.audio.AudioFocusChange
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.audio.AudioSessionGrant
import com.fersaiyan.cyanbridge.audio.AudioSessionHandle
import com.fersaiyan.cyanbridge.audio.AudioSessionListener
import com.fersaiyan.cyanbridge.audio.PcmRecorder
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungMediaOutputPolicy
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueBleMicrophone
import com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanBleMicrophone
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.mentra.MentraLiveManager
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePolicy
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePreference
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Gemini Live audio I/O: microphone capture (phone AudioRecord, Mentra SDK PCM or EyeVue's BLE
 * Opus stream, see [GeminiLiveInputRoute]), model speech
 * playback, and the Live [AudioSessionRequest.Conversation] session that owns communication
 * routing, audio focus and the microphone slot. Session decisions stay in [GeminiLiveClient];
 * this component reports back only through the constructor callbacks.
 *
 * A spoken prompt (approval, voice question) suspends the conversation like a transient focus
 * loss: [onFocusLostTransiently] pauses capture and [onFocusGained] resumes it afterwards.
 */
internal class GeminiLiveAudioIo(
    context: Context,
    private val scope: CoroutineScope,
    private val onFocusLost: () -> Unit,
    private val onFocusLostTransiently: () -> Unit,
    private val onFocusGained: () -> Unit,
    private val onRouteChanged: () -> Unit,
    private val onCaptureError: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** True while microphone input should be forwarded to Gemini. */
    val captureEnabled = AtomicBoolean(false)

    /** True while the Mentra SDK microphone is the PCM source. */
    @Volatile var mentraMicActive = false
        private set

    /** True while EyeVue's BLE Opus microphone is (or is becoming) the PCM source. */
    @Volatile var glassesMicActive = false
        private set
    private var glassesMic: VendorPcmMicrophone? = null
    private var glassesMicJob: Job? = null

    /**
     * EyeVue's BLE microphone has no echo canceller and the reply plays over A2DP: Gemini's voice
     * is kept out of the microphone stream while it plays ([PlaybackEchoGate]).
     */
    val echoGate = PlaybackEchoGate(SystemClock::elapsedRealtime)

    /** Usage of the current [playback] track (voice communication on SCO, media on A2DP). */
    private var playbackUsage = AudioAttributes.USAGE_VOICE_COMMUNICATION
    private var playbackIdleJob: Job? = null
    private var lastMoyoungOutputCheckAt = Long.MIN_VALUE / 2

    @Volatile private var recorder: PcmRecorder? = null
    internal val signalWatch = Bv300SignalWatch()
    private var recorderJob: Job? = null
    private var playback: AudioTrack? = null

    @Volatile
    private var session: AudioSessionHandle? = null
    private var liveAudioRouteConfigured = false

    private val sessionListener = object : AudioSessionListener {
        override fun onSuspended() {
            Log.i(TAG, "Live microphone suspended for another audio session")
            onFocusLostTransiently()
        }

        override fun onResumed() {
            Log.i(TAG, "Live microphone available again")
            onFocusGained()
        }

        override fun onEnded() = onFocusLost()
    }

    private fun onFocusChange(change: AudioFocusChange) = when (change) {
        AudioFocusChange.LOST -> onFocusLost()
        AudioFocusChange.LOST_TRANSIENTLY -> onFocusLostTransiently()
        AudioFocusChange.GAINED -> onFocusGained()
    }

    /** False while another audio session holds the microphone (capture must wait). */
    val microphoneAvailable: Boolean get() = session?.isActive == true

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onRouteChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onRouteChanged()
    }

    fun registerDeviceCallback() {
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
    }

    fun unregisterDeviceCallback() {
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
    }

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun deviceAudio() = GlassesFamilyProfiles.forClass(DeviceProfileStore.selectedClass(appContext)).audio

    /** True when the selected glasses stream microphone PCM through their SDK (Mentra Live). */
    fun usesVendorPcmInput(): Boolean =
        AudioRoutePolicy.forDevice(AudioRoutePreference.COMMUNICATION_BLUETOOTH_PREFERRED, deviceAudio()) ==
            AudioRoutePreference.DEVICE_SDK

    /** Where Live takes its microphone from now (the vision mode decides for EyeVue). */
    /** Debug builds only: `adb shell setprop debug.cyanbridge.live_mic ble|sco` forces the Live microphone. */
    private fun liveMicOverride(): String {
        if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return ""
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.live_mic"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("")
    }

    /** Only the selected BV300's communication input qualifies; never choose another headset
     * or silently send the handset mic as glasses audio. */
    @Volatile internal var phoneConversation = false
    @Volatile internal var continuousRoute: String? = null

    // Android can expose the SCO output before it registers the corresponding input.
    private fun communicationCandidate(): AudioDeviceInfo? {
        if (android.os.Build.VERSION.SDK_INT < 31 ||
            DeviceProfileStore.selectedClass(appContext) != DeviceClass.MOYOUNG_W620) return null
        val selected = DeviceProfileStore.loadLastSelected(appContext)
        return runCatching {
            audioManager.availableCommunicationDevices.singleOrNull {
                (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                    MoyoungHandsFreePolicy.matches(it.productName.toString(), it.address,
                        selected?.advertisedName, selected?.macAddress)
            }
        }.getOrNull()
    }

    internal fun hasMatchingBv300Input() = phoneConversation || bv300HeadsetInput() != null || communicationCandidate() != null
    internal fun prepareConversationRoute() {
        if (!phoneConversation) communicationCandidate()?.let { configureAudioRoute(it.productName.toString()) }
    }
    internal fun refreshBv300Route() { liveAudioRouteConfigured = false }

    private fun bv300HeadsetInput(): AudioDeviceInfo? {
        if (DeviceProfileStore.selectedClass(appContext) != DeviceClass.MOYOUNG_W620) return null
        val selected = DeviceProfileStore.loadLastSelected(appContext)
        return runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).singleOrNull { input ->
                (input.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    input.type == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                    MoyoungHandsFreePolicy.matches(input.productName.toString(), input.address,
                        selected?.advertisedName, selected?.macAddress)
            }
        }.getOrNull()
    }

    @Volatile var audioOnly = false

    fun inputRoute(): GeminiLiveInput {
        if (audioOnly) return GeminiLiveInput.PHONE_HEADSET
        val deviceClass = DeviceProfileStore.selectedClass(appContext)
        val route = GeminiLiveInputRoute.select(
            deviceClass,
            GeminiLiveVisionPreferences.imageDelaySeconds(appContext),
            vendorPcm = usesVendorPcmInput(),
            override = liveMicOverride(),
            bv300HandsFreeAvailable = deviceClass == DeviceClass.MOYOUNG_W620 && hasMatchingBv300Input(),
            bv300ButtonTurn = deviceClass == DeviceClass.MOYOUNG_W620 &&
                com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.instanceOrNull()?.needsButtonInput() == true,
        )
        val connected = when (deviceClass) {
            DeviceClass.EYEVUE -> EyevueManager.instanceOrNull()?.isConnected() == true
            DeviceClass.HEY_CYAN -> com.oudmon.ble.base.bluetooth.BleOperateManager.getInstance().isConnected
            DeviceClass.TUNEBUDS -> com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager.getInstance(appContext).isConnected()
            else -> false
        }
        val chosen = if (route == GeminiLiveInput.GLASSES_BLE_MIC && !connected && deviceClass != DeviceClass.MOYOUNG_W620) GeminiLiveInput.PHONE_HEADSET else route
        Log.i(TAG, "Live input route=$chosen class=$deviceClass")
        return chosen
    }

    /**
     * EyeVue's BLE Opus microphone as the ONLY input: no SCO and no AudioRecord, so the radio stays
     * free for per-turn AI photos. The reply plays as media (A2DP). When no 0x46 frame arrives
     * within a second, [onUnavailable] runs so the caller can fall back to the headset route.
     */
    fun startGlassesMicInput(onPcm: (ByteArray) -> Unit, onUnavailable: () -> Unit) =
        startGlassesMicInput(onPcm, {}, onUnavailable)

    fun startGlassesMicInput(onPcm: (ByteArray) -> Unit, onTurnEnd: () -> Unit, onUnavailable: () -> Unit) {
        val microphone: VendorPcmMicrophone = when (DeviceProfileStore.selectedClass(appContext)) {
            DeviceClass.MOYOUNG_W620 -> com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.getInstance(appContext).dialogueMicrophone(onTurnEnd)
            DeviceClass.HEY_CYAN -> HeyCyanBleMicrophone()
            DeviceClass.TUNEBUDS -> com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsSppMicrophone(
                com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager.getInstance(appContext),
            )
            else -> EyevueBleMicrophone(EyevueManager.instanceOrNull() ?: return onUnavailable())
        }
        glassesMicOpened = kotlinx.coroutines.CompletableDeferred()
        startPlayback(AudioAttributes.USAGE_MEDIA)
        glassesMic = microphone
        glassesMicActive = true
        glassesMicJob = scope.launch {
            try {
                microphone.open(EYEVUE_OWNER, onPcm)
                glassesMicOpened?.complete(true)
                Log.i(TAG, "Live input: glasses BLE Opus microphone (no SCO); reply audio over A2DP")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                glassesMicOpened?.complete(false)
                Log.w(TAG, "Glasses BLE microphone unavailable (${error.message})")
                microphone.close(EYEVUE_OWNER)
                if (glassesMic === microphone) {
                    glassesMic = null
                    glassesMicActive = false
                    onUnavailable()
                }
            }
        }
    }

    /** Completes when the glasses mic streams (true) or failed (false); null before it was started. */
    @Volatile var glassesMicOpened: kotlinx.coroutines.CompletableDeferred<Boolean>? = null

    fun stopGlassesMicInput() {
        glassesMicJob?.cancel()
        glassesMicJob = null
        glassesMic?.close(EYEVUE_OWNER)
        glassesMic = null
        glassesMicActive = false
    }

    /** Waits (up to [maxMs]) until queued reply audio has played out, before a per-turn photo. */
    suspend fun awaitPlaybackDrained(maxMs: Long) {
        val wait = (echoGate.playbackEndsAt() - SystemClock.elapsedRealtime()).coerceIn(0, maxMs)
        if (wait > 0) {
            Log.i(TAG, "Per-turn photo waits $wait ms for the reply audio to finish")
            delay(wait)
        }
    }

    /**
     * Uses Mentra SDK PCM as the ONLY input. SCO and a second AudioRecord can duplicate audio
     * and force output away from Mentra's Bluetooth media profile.
     */
    fun startMentraInput(onPcm: (ByteArray) -> Unit) {
        val manager = MentraLiveManager.getInstance(appContext)
        if (!manager.connected || !manager.ready) {
            captureEnabled.set(false)
            onCaptureError("Mentra Live is not ready")
            return
        }
        startPlayback()
        mentraMicActive = true
        runCatching { manager.openMicrophone(TAG, onPcm) }.onFailure { error ->
            runCatching { manager.closeMicrophone(TAG) }
            mentraMicActive = false
            captureEnabled.set(false)
            onCaptureError(error.message ?: "Mentra microphone failed")
        }
    }

    /**
     * Mute the headset mic while Gemini's reply plays: HeyCyan's headset link has no working echo
     * cancellation, so Gemini heard itself and answered its own voice (field test 2026-12-01).
     * Debug builds: `debug.cyanbridge.live_echo_gate` = 1 forces it on, 0 off.
     */
    fun headsetEchoGate(): Boolean {
        val override = if (com.fersaiyan.cyanbridge.BuildConfig.DEBUG) runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.live_echo_gate"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("") else ""
        return when (override) {
            "1" -> true
            "0" -> false
            else -> DeviceProfileStore.selectedClass(appContext) == DeviceClass.HEY_CYAN
        }
    }

    /** Debug builds only: `adb shell setprop debug.cyanbridge.<name> 1`. */
    fun debugSwitch(name: String): Boolean {
        if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return false
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.$name"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("") == "1"
    }

    /** Android's own echo canceller and noise suppressor on the Live microphone (headset route). */
    private var echoEffects: List<android.media.audiofx.AudioEffect> = emptyList()

    private fun attachEchoCanceller(sessionId: Int) {
        echoEffects.forEach { runCatching { it.release() } }
        val aec = if (android.media.audiofx.AcousticEchoCanceler.isAvailable())
            runCatching { android.media.audiofx.AcousticEchoCanceler.create(sessionId) }.getOrNull() else null
        val ns = if (android.media.audiofx.NoiseSuppressor.isAvailable())
            runCatching { android.media.audiofx.NoiseSuppressor.create(sessionId) }.getOrNull() else null
        listOfNotNull(aec, ns).forEach { runCatching { it.enabled = true } }
        echoEffects = listOfNotNull(aec, ns)
        Log.i(TAG, "Live echo canceller available=${android.media.audiofx.AcousticEchoCanceler.isAvailable()} " +
            "aec=${aec?.enabled} ns=${ns?.enabled}")
    }

    /**
     * Routes to communication audio and reads 40 ms packets while [keepRunning] and capture are on.
     * [onError] reports a microphone that could not be opened (default: the session's capture error).
     */
    @Synchronized
    fun startPhoneInput(keepRunning: () -> Boolean, onPcm: (ByteArray) -> Unit, onError: (String) -> Unit = onCaptureError) {
        val bv300 = !audioOnly && DeviceProfileStore.selectedClass(appContext) == DeviceClass.MOYOUNG_W620
        val handset = bv300 && phoneConversation
        if (bv300) prepareConversationRoute()
        val preferred = when {
            handset -> audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
            }
            bv300 -> bv300HeadsetInput()
            else -> null
        }
        if (bv300 && preferred == null) {
            captureEnabled.set(false)
            Bv300LiveDiagnostics.mic("BV300 통화 마이크 미연결 · 음성 버튼 경로 필요")
            onError("BV300 통화 마이크가 연결되지 않았습니다.")
            return
        }
        if (!handset) configureAudioRoute(preferred?.productName?.toString())
        startPlayback(if (handset) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION)
        val owner = session
        val newRecorder = try {
            checkNotNull(owner) { "Live audio session is not open" }.openRecorder(
                source = if (handset) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRateHz = INPUT_SAMPLE_RATE_HZ,
                bufferBytes = { minBuffer -> maxOf(minBuffer, INPUT_CHUNK_BYTES * 4) },
                preferredDevice = preferred,
                requirePreferredDevice = bv300,
            )
        } catch (error: PcmRecorder.OpenException) {
            captureEnabled.set(false)
            onError(
                if (error.failure == PcmRecorder.Failure.NO_BUFFER) "Microphone is unavailable"
                else "Microphone could not be initialized",
            )
            return
        } catch (error: IllegalStateException) {
            captureEnabled.set(false)
            onError("Microphone could not be initialized")
            return
        }
        if (!captureEnabled.get()) {
            // Capture was paused while the recorder opened (stopPhoneInput waits for this method).
            owner.closeRecorder(newRecorder)
            return
        }
        recorder = newRecorder
        if (debugSwitch("live_aec")) attachEchoCanceller(newRecorder.audioSessionId)
        recorderJob = scope.launch {
            val buffer = ByteArray(INPUT_CHUNK_BYTES)
            val manager = if (bv300) com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.instanceOrNull() else null
            try {
                if (!newRecorder.start() && bv300) {
                    captureEnabled.set(false)
                    onError("BV300 통화 마이크를 시작할 수 없습니다.")
                    return@launch
                }
                if (bv300) {
                    val deadline = SystemClock.elapsedRealtime() + 3_000
                    while (keepRunning() && captureEnabled.get() &&
                        newRecorder.routedDevice?.id != preferred?.id && SystemClock.elapsedRealtime() < deadline) delay(100)
                    if (!keepRunning() || !captureEnabled.get()) return@launch
                    if (newRecorder.routedDevice?.id != preferred?.id) {
                        captureEnabled.set(false)
                        Bv300LiveDiagnostics.mic("BV300 실제 통화 마이크 경로 미확인 · 음성 전송 중지")
                        onError("BV300 안경 통화 마이크를 확인하지 못했습니다.")
                        return@launch
                    }
                    manager?.handsFreeMicActive = true
                    continuousRoute = if (handset) "휴대폰 마이크" else "안경 통화 마이크"
                    Bv300LiveDiagnostics.mic("$continuousRoute · 연속 듣기")
                }
                val routeGuard = Bv300RouteGuard()
                while (keepRunning() && captureEnabled.get()) {
                    // A stalled blocking read previously prevented the timeout check below.
                    val count = newRecorder.read(buffer, 0, buffer.size, blocking = !bv300)
                    if (!keepRunning() || !captureEnabled.get() || recorder !== newRecorder) break
                    if (bv300 && !routeGuard.accept(SystemClock.elapsedRealtime(), count,
                            count > 0 && !newRecorder.isSilenced && newRecorder.routedDevice?.id == preferred?.id)) {
                        // Discard every unverified packet, including during route negotiation.
                        if (!routeGuard.expired) {
                            delay(if (count == 0) 10L else 20L)
                            continue
                        }
                        captureEnabled.set(false)
                        Bv300LiveDiagnostics.mic(when {
                            count < 0 -> "마이크 읽기 오류"
                            newRecorder.isSilenced -> "Android가 마이크 입력을 차단함"
                            newRecorder.routedDevice?.id != preferred?.id -> "마이크 경로 변경"
                            else -> "마이크 데이터 1.2초 이상 미수신"
                        })
                        onError("BV300 안경 통화 마이크 연결이 끊겼습니다.")
                        break
                    }
                    if (count > 0) {
                        val packet = if (!bv300 && count == buffer.size) buffer else buffer.copyOf(count)
                        if (bv300) {
                            val now = SystemClock.elapsedRealtime()
                            val signal = packet.any { it != 0.toByte() }
                            Bv300LiveDiagnostics.readPacket(now, signal)
                            if (signalWatch.reopen(now, signal, echoGate.playbackEndsAt() >= now)) {
                                Bv300LiveDiagnostics.mic("6.5초 연속 0값 · 마이크 한 번 다시 열기")
                                captureEnabled.set(false)
                                onError("안경 음성 입력 정지")
                                break
                            }
                        }
                        onPcm(packet)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: RuntimeException) {
                if (!bv300) throw failure
                if (recorder === newRecorder && keepRunning() && captureEnabled.compareAndSet(true, false)) {
                    Bv300LiveDiagnostics.mic("마이크 처리 오류 · 재연결 요청")
                    onError("마이크 처리 오류")
                }
            } finally {
                if (recorder === newRecorder) {
                    continuousRoute = null
                    manager?.handsFreeMicActive = false
                }
                if (bv300) owner?.closeRecorder(newRecorder)
            }
        }
    }

    fun stopMentraInput() {
        if (mentraMicActive) {
            mentraMicActive = false
            runCatching {
                MentraLiveManager.getInstance(appContext).apply {
                    closeMicrophone(TAG)
                    setOwnAudioPlaying(false)
                }
            }
        }
    }

    @Synchronized
    fun stopPhoneInput() {
        if (continuousRoute != null) {
            com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.instanceOrNull()?.handsFreeMicActive = false
            continuousRoute = null
        }
        recorderJob?.cancel()
        recorderJob = null
        recorder?.let { active -> session?.closeRecorder(active) ?: active.close() }
        recorder = null
    }

    private fun startPlayback(usage: Int = playbackUsage) {
        if (playback != null && usage == playbackUsage) return
        if (playback != null) {
            // The input route changed (EyeVue BLE <-> SCO): rebuild so the reply follows it.
            Log.i(TAG, "Live playback usage $playbackUsage -> $usage")
            releasePlayback()
        }
        playbackUsage = usage
        val minBuffer = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(OUTPUT_SAMPLE_RATE_HZ / 5)
        playback = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(OUTPUT_SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(minBuffer * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { track ->
                preferMoyoungMediaOutput(track, force = true)
                track.play()
            }
    }

    /** Choose the paired BV300's media output explicitly, not another connected headset. */
    private fun preferMoyoungMediaOutput(track: AudioTrack, force: Boolean = false) {
        if (playbackUsage != AudioAttributes.USAGE_MEDIA || DeviceProfileStore.selectedClass(appContext) != DeviceClass.MOYOUNG_W620) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastMoyoungOutputCheckAt < 1_000L) return
        lastMoyoungOutputCheckAt = now
        val profile = DeviceProfileStore.loadLastSelected(appContext) ?: return
        runCatching {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (android.os.Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
            val id = MoyoungMediaOutputPolicy.select(outputs.map {
                MoyoungMediaOutputPolicy.Peer(it.id, it.address, it.productName.toString())
            }, profile.macAddress, profile.advertisedName)
            val selected = outputs.singleOrNull { it.id == id } ?: return
            if (track.preferredDevice?.id != selected.id) {
                val accepted = track.setPreferredDevice(selected)
                Log.i(TAG, "BV300 media output preference accepted=$accepted")
            }
        }.onFailure { Log.w(TAG, "BV300 media output selection failed") }
    }

    /** Actual Android route, not just setPreferredDevice's requested route. */
    fun bv300PlaybackRouteLabel(): String {
        val routed = runCatching { playback?.routedDevice }.getOrNull()
            ?: return "음성 출력: 아직 미확인"
        val profile = DeviceProfileStore.loadLastSelected(appContext)
            ?: return "음성 출력: 아직 미확인"
        val selected = MoyoungMediaOutputPolicy.select(
            listOf(MoyoungMediaOutputPolicy.Peer(routed.id, routed.address, routed.productName.toString())),
            profile.macAddress, profile.advertisedName,
        )
        return when {
            routed.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || routed.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ->
                "음성 출력: 휴대폰"
            selected == routed.id && (routed.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                routed.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || routed.type == AudioDeviceInfo.TYPE_BLE_HEADSET) ->
                "음성 출력: BV300 안경"
            else -> "음성 출력: 다른 장치 또는 확인 불가"
        }
    }

    /** Blocking write of 24 kHz PCM16; [onWritten] receives each successful write's byte count. */
    fun play(bytes: ByteArray, onWritten: (Int) -> Unit) {
        if (playback == null) startPlayback()
        setMentraOwnAudioPlaying(true)
        val track = playback ?: return
        // The Bluetooth media profile may connect after Live opened its AudioTrack.
        preferMoyoungMediaOutput(track)
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            runCatching { track.play() }
        }
        playbackIdleJob?.cancel()
        echoGate.onPlayback(bytes.size * 1_000L / (OUTPUT_SAMPLE_RATE_HZ * 2))
        var offset = 0
        while (offset < bytes.size) {
            val written = track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) {
                Log.w(TAG, "Live audio playback write failed result=$written remaining=${bytes.size - offset}")
                break
            }
            offset += written
            onWritten(written)
        }
    }

    /** Drops queued model speech after a server interruption; the track stays allocated. */
    fun interruptPlayback() {
        echoGate.onPlaybackFlushed()
        playback?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
        }
    }

    /**
     * The reply ended: on A2DP, pause the track once it has played out, so the Bluetooth output
     * can go to standby instead of streaming silence while a per-turn photo arrives over BLE.
     */
    fun idlePlayback() {
        if (playbackUsage != AudioAttributes.USAGE_MEDIA) return
        playbackIdleJob?.cancel()
        playbackIdleJob = scope.launch {
            delay((echoGate.playbackEndsAt() - SystemClock.elapsedRealtime()).coerceAtLeast(0) + PLAYBACK_IDLE_MARGIN_MS)
            playback?.let { track -> runCatching { track.pause() } }
        }
    }

    /** Tells Mentra glasses whether app audio is playing, when the selected glasses need that signal. */
    fun setMentraOwnAudioPlaying(playing: Boolean) {
        if (AudioRoutePolicy.needsPlaybackSignal(deviceAudio())) {
            runCatching { MentraLiveManager.getInstance(appContext).setOwnAudioPlaying(playing) }
        }
    }

    fun stopPlayback() {
        setMentraOwnAudioPlaying(false)
        releasePlayback()
    }

    private fun releasePlayback() {
        playbackIdleJob?.cancel()
        playbackIdleJob = null
        playback?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
            it.release()
        }
        playback = null
    }

    private fun configureAudioRoute(preferredDeviceName: String? = null) {
        if (liveAudioRouteConfigured) return
        val route = session?.connectRouteNow(preferredDeviceName) ?: return
        liveAudioRouteConfigured = true
        Log.i(TAG, "Live audio route selectedBluetooth=${route.bluetoothActive} device=${route.inputDevice?.productName}")
    }

    /**
     * Opens the Live conversation session on first use and (re)asserts its audio focus. Mentra
     * input leaves phone routing alone. A session that must wait for the microphone reports
     * [microphoneAvailable] false until the blocking session ends.
     */
    fun requestAudioFocus() {
        val current = session ?: synchronized(this) {
            session ?: openSession()?.also { session = it }
        } ?: return
        current.requestFocus(::onFocusChange)
    }

    private fun openSession(): AudioSessionHandle? {
        val route = when {
            phoneConversation -> AudioRoutePreference.SYSTEM_DEFAULT
            DeviceProfileStore.selectedClass(appContext) == DeviceClass.MOYOUNG_W620 ->
                AudioRoutePreference.COMMUNICATION_BLUETOOTH_PREFERRED
            else -> AudioRoutePolicy.forDevice(AudioRoutePreference.COMMUNICATION_BLUETOOTH_PREFERRED, deviceAudio())
        }
        return when (
            val grant = AudioSessionCoordinator.open(appContext, AudioSessionRequest.Conversation(TAG, route), sessionListener)
        ) {
            is AudioSessionGrant.Granted -> grant.handle
            is AudioSessionGrant.Denied -> {
                Log.w(TAG, "Live audio session denied: ${grant.reason}")
                null
            }
        }
    }

    /** Ends the Live session: releases focus, the shared route and the microphone slot. */
    fun endSession() {
        val ended = synchronized(this) { session.also { session = null } }
        liveAudioRouteConfigured = false
        ended?.close()
    }

    private companion object {
        const val TAG = "GeminiLiveClient"
        const val INPUT_CHUNK_BYTES = 1_280 // 40 ms PCM16 mono at 16 kHz; halves WS message rate vs 20 ms.
        const val EYEVUE_OWNER = "GeminiLive"
        const val PLAYBACK_IDLE_MARGIN_MS = 500L
    }
}

