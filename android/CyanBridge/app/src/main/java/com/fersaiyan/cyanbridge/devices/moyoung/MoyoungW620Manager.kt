package com.fersaiyan.cyanbridge.devices.moyoung

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.moyoung.glasses.conn.protos.TakePhoto
import com.moyoung.glasses.conn.protos.FlowStatus
import com.fersaiyan.cyanbridge.ai.live.Bv300LiveDiagnostics
import com.moyoung.glasses.conn.listener.CRPAiDialogueListener
import com.fersaiyan.cyanbridge.ai.live.Bv300AiSettings
import com.fersaiyan.cyanbridge.ai.live.GptRealtimeService
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveForegroundService
import com.fersaiyan.cyanbridge.ai.live.GeminiLivePermissionGateActivity
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.moyoung.glasses.CRPBleClient
import com.moyoung.glasses.conn.CRPBleConnection
import com.moyoung.glasses.conn.CRPBleDevice
import com.moyoung.glasses.conn.callback.CRPFileDownloadCallback
import com.moyoung.glasses.conn.listener.CRPBleConnectionStateListener
import com.moyoung.glasses.conn.listener.CRPWifiChangeListener
import com.moyoung.glasses.conn.type.CRPWifiType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException

data class MoyoungW620State(
    val connectionLabel: String = "MoYoung / W620 disconnected",
    val protocolState: String = "DISCONNECTED",
    val deviceAddress: String? = null,
    val deviceName: String? = null,
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val photoCount: Int? = null,
    val videoCount: Int? = null,
    val audioCount: Int? = null,
    val lastError: String? = null,
)

data class MoyoungWifiCredentials(
    val ssid: String,
    val password: String,
)

/** Thin adapter around the published MoYoung Android SDK. */
class MoyoungW620Manager private constructor(context: Context) {
    companion object {
        private const val TAG = "MoyoungW620"
        private const val WIFI_READY_TIMEOUT_MS = 30_000L
        private const val WIFI_CONNECTION_TIMEOUT_MS = 45_000L
        private const val DOWNLOAD_TIMEOUT_MS = 180_000L
        private const val PROBE_TIMEOUT_MS = 25_000L

        @Volatile
        private var instance: MoyoungW620Manager? = null

        fun instanceOrNull(): MoyoungW620Manager? = instance

        fun getInstance(context: Context): MoyoungW620Manager =
            instance ?: synchronized(this) {
                instance ?: MoyoungW620Manager(context.applicationContext).also { instance = it }
            }
    }

    private data class WifiStateEvent(val type: CRPWifiType, val state: Int)
    private data class DownloadFiles(val sourceDirectory: String, val names: List<String>)

    private val appContext = context.applicationContext
    private val client = CRPBleClient.create(appContext)
    private val mediaMutex = Mutex()
    private val liveUrlEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    // Only one Wi-Fi operation can own the SDK's connection. Never interfere with media sync.
    @Volatile private var liveOwner: Any? = null
    @Volatile private var liveConnection: CRPBleConnection? = null
    private data class AutomaticPhoto(val ticket: Long, val result: CompletableDeferred<ByteArray>)
    @Volatile private var automaticPhoto: AutomaticPhoto? = null
    @Volatile private var ignoreLateAutomaticPhotoUntil = 0L
    @Volatile internal var handsFreeMicActive = false
    @Volatile internal var videoStage = "영상 시작 대기"
        private set
    internal fun liveVideoActive(): Boolean = liveOwner != null
    private val aiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val koreanImagePrompt = "안경으로 촬영한 사진의 글자와 사물을 분석하고 자연스러운 한국어로 핵심을 설명해 주세요. 외국어는 한국어로 번역하고 불확실하면 알려주세요."
    private val photoRequest = MoyoungAiPhotoRequest { SystemClock.elapsedRealtime() }
    private var lastVoiceLaunchAt = Long.MIN_VALUE / 2
    private val dialoguePcm = MoyoungDialoguePcm { SystemClock.elapsedRealtime() }
    private val dialogueGeneration = java.util.concurrent.atomic.AtomicLong()
    private val replyFlow = MoyoungReplyFlow()
    internal fun needsButtonInput(): Boolean = dialoguePcm.needsButtonInput()
    fun hasDialogueAudio(): Boolean = dialoguePcm.hasAudio()
    fun clearDialogueAudio() = dialoguePcm.reset()
    private fun hasMicPermission() = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun dialogueMicrophone(onTurnEnd: () -> Unit = {}): VendorPcmMicrophone = object : VendorPcmMicrophone {
        override val sampleRateHz = 16000
        private val token = Any()
        private var closed = false
        override suspend fun open(owner: String, onPcm: (ByteArray) -> Unit) {
            synchronized(this) {
                check(!closed && isConnected() && hasMicPermission() &&
                    DeviceProfileStore.selectedClass(appContext) == DeviceClass.MOYOUNG_W620) { "BV300 microphone unavailable" }
                dialoguePcm.attachWithEnd(token, onPcm, onTurnEnd)
            }
        }
        override fun close(owner: String) = synchronized(this) {
            closed = true
            dialoguePcm.detach(token)
        }
    }
    private val wifiStateEvents = MutableSharedFlow<WifiStateEvent>(extraBufferCapacity = 8)
    private val wifiConnectionEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 8)
    private val _state = MutableStateFlow(MoyoungW620State())

    @Volatile private var device: CRPBleDevice? = null
    @Volatile private var connection: CRPBleConnection? = null
    // The vendor SDK stores one process-wide BluetoothGatt; all connect/close work is serialized on main.
    private var missingSince = -1L
    private var readyAt = -1L
    private var shortDrops = 0
    private var recoveryAddress: String? = null
    private var failedRejoins = 0

    private fun retryLostLink(address: String) {
        if (!address.equals(recoveryAddress, true)) return
        val wait = Bv300Continuity.retryDelay(failedRejoins) ?: return
        failedRejoins++
        val epoch = connectEpoch
        mainHandler.postDelayed({
            if (epoch == connectEpoch && connection == null && address.equals(recoveryAddress, true) &&
                DeviceProfileStore.selectedClass(appContext) == DeviceClass.MOYOUNG_W620 &&
                DeviceProfileStore.loadLastSelected(appContext)?.macAddress.equals(address, true)) {
                com.fersaiyan.cyanbridge.ui.AutoPairManager.requestConnect(appContext, "bv300_retry_lost")
            }
        }, wait)
    }
    private var connectEpoch = 0L
    private var cleanupNotBefore = 0L
    private var pendingConnect: Runnable? = null
    private var attemptTimeout: Runnable? = null

    val state: StateFlow<MoyoungW620State> = _state.asStateFlow()

    init {
        com.fersaiyan.cyanbridge.glasses.GlassesLinkState.follow(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.MOYOUNG, _state.map { it.protocolState == "CONNECTED" })
    }

    fun connect(address: String, deviceName: String? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { connect(address, deviceName) }
            return
        }
        val normalizedAddress = address.trim().uppercase()
        if (!android.bluetooth.BluetoothAdapter.checkBluetoothAddress(normalizedAddress)) {
            updateError("MoYoung connection failed: invalid Bluetooth address")
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            updateError("BV300 Bluetooth permission required")
            return
        }
        if (!normalizedAddress.equals(recoveryAddress, true)) recoveryAddress = null
        val previous = _state.value
        val ready = isConnected()
        val now = SystemClock.elapsedRealtime()
        if (ready || previous.protocolState != "CONNECTED") missingSince = -1L
        else if (missingSince < 0L) missingSince = now
        val protectedLink = MoyoungReconnectPolicy.protectLink(previous.protocolState, connection != null,
            ready, now - missingSince)
        if (MoyoungReconnectPolicy.reuse(previous.deviceAddress, normalizedAddress,
                previous.protocolState == "CONNECTING", protectedLink)) {
            if (!ready && protectedLink) {
                val epoch = connectEpoch
                mainHandler.postDelayed({
                    if (epoch == connectEpoch && !isConnected() && _state.value.protocolState == "CONNECTED" &&
                        DeviceProfileStore.selectedClass(appContext) == DeviceClass.MOYOUNG_W620)
                        com.fersaiyan.cyanbridge.ui.AutoPairManager.requestConnect(appContext, "bv300_link_recheck")
                }, 3100L)
            }
            return
        }

        cancelConnectWork()
        val epoch = ++connectEpoch
        // Do not make a new GATT while the SDK's asynchronous close still owns its global GATT.
        if (device != null) closeCurrentLink()
        dialoguePcm.reset()
        _state.value = MoyoungW620State(
            connectionLabel = "Connecting to MoYoung / W620",
            protocolState = "CONNECTING",
            deviceAddress = normalizedAddress,
            deviceName = deviceName,
        )
        val task = Runnable {
            if (epoch == connectEpoch) {
                pendingConnect = null
                openLink(epoch, normalizedAddress)
            }
        }
        pendingConnect = task
        mainHandler.postDelayed(task, MoyoungReconnectPolicy.waitForClose(SystemClock.elapsedRealtime(), cleanupNotBefore))
    }

    private fun openLink(epoch: Long, address: String) {
        try {
            check(client.isBluetoothEnable) { "Bluetooth is off" }
            val nextDevice = client.getBleDevice(address)
                ?: throw IOException("MoYoung SDK could not open the selected BLE device")
            // Store the device before connect() so a partial initialization can be closed.
            device = nextDevice
            val nextConnection = nextDevice.connect()
                ?: throw IOException("MoYoung SDK did not create a BLE connection")
            connection = nextConnection
            installListeners(nextConnection)
            // Android's getConnectionState may still see the old GATT; only the SDK's
            // service/descriptor/MTU-ready callback proves this new session is usable.
            val timeout = Runnable {
                if (epoch == connectEpoch && connection === nextConnection &&
                    _state.value.protocolState == "CONNECTING") {
                    closeCurrentLink()
                    updateError("MoYoung connection failed: BLE connection timed out. Tap Reconnect.")
                    retryLostLink(address)
                }
            }
            attemptTimeout = timeout
            mainHandler.postDelayed(timeout, MoyoungReconnectPolicy.ATTEMPT_TIMEOUT_MS)
        } catch (error: Throwable) {
            Log.e(TAG, "MoYoung connection initialization failed", error)
            closeCurrentLink()
            val cause = generateSequence(error) { it.cause?.takeUnless { next -> next === it } }.take(8).last()
            updateError("MoYoung connection failed: ${cause.javaClass.simpleName}")
            retryLostLink(address)
        }
    }

    private fun cancelConnectWork() {
        pendingConnect?.let { mainHandler.removeCallbacks(it) }
        attemptTimeout?.let { mainHandler.removeCallbacks(it) }
        pendingConnect = null
        attemptTimeout = null
    }

    private fun closeCurrentLink() {
        cancelConnectWork()
        val previous = device
        connection = null
        device = null
        dialoguePcm.reset()
        automaticPhoto?.result?.completeExceptionally(IOException("BV300 BLE 연결 끊김"))
        photoRequest.cancel()
        replyFlow.cancel()
        if (previous != null) {
            cleanupNotBefore = maxOf(cleanupNotBefore, SystemClock.elapsedRealtime() + MoyoungReconnectPolicy.SDK_CLOSE_GRACE_MS)
            runCatching { previous.disconnect() }
        }
    }

    fun disconnect() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { disconnect() }
            return
        }
        recoveryAddress = null
        ++connectEpoch
        runCatching { connection?.disableWifi() }
        closeCurrentLink()
        _state.value = MoyoungW620State()
    }

    fun isConnected(): Boolean = _state.value.protocolState == "CONNECTED" &&
        runCatching { device?.isConnected == true }.getOrDefault(false)

    suspend fun probe(address: String, deviceName: String?): Boolean {
        connect(address, deviceName)
        val identified = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            state.filter { it.protocolState == "CONNECTED" && it.deviceAddress.equals(address.trim(), ignoreCase = true) }.first()
            true
        } == true
        if (!identified) disconnect()
        return identified
    }

    fun requestBattery() {
        connectedOrNull()?.queryBattery()
    }

    fun requestMediaCount() {
        connectedOrNull()?.queryNewMediaFile()
    }

    fun stopMediaSync() {
        if (liveOwner == null) runCatching { connection?.disableWifi() }
    }

    /** MoYoung's documented LIVE Wi-Fi mode yields a device-provided RTSP URL.
     * Keep the lease until the player closes; Android may show its normal Wi-Fi join dialog.
     */
    internal suspend fun openLiveVideo(owner: Any, onStatus: (String, String) -> Unit): String =
        withContext(Dispatchers.Main.immediate) {
            videoStage = "Wi-Fi 사용 확인"
            check(mediaMutex.tryLock(owner)) { "다른 안경 Wi-Fi 작업이 진행 중입니다." }
            liveOwner = owner
            try {
                val active = connectedOrNull()?.takeIf(::isSelectedConnection)
                    ?: throw IOException("BV300 BLE 연결이 필요합니다.")
                liveConnection = active
                val url = coroutineScope {
                    val address = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(WIFI_READY_TIMEOUT_MS + WIFI_CONNECTION_TIMEOUT_MS) {
                            liveUrlEvents.first { MoyoungLiveUrlPolicy.usable(it) }
                        }
                    }
                    val ready = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(WIFI_READY_TIMEOUT_MS) {
                            wifiStateEvents.first {
                                it.type == CRPWifiType.LIVE && it.state == CRPWifiChangeListener.STATE_SUCCESS
                            }
                        }
                    }
                    val connected = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(WIFI_CONNECTION_TIMEOUT_MS) { wifiConnectionEvents.first { it } }
                    }
                    videoStage = "안경 LIVE 모드 승인 대기"
                    Bv300LiveDiagnostics.video("안경 LIVE Wi-Fi 시작 요청")
                    onStatus("BV300 영상 연결", "안경 LIVE Wi-Fi 응답 대기")
                    active.enableWifi(CRPWifiType.LIVE)
                    ready.await()
                    videoStage = "안경 Wi-Fi 연결 대기"
                    Bv300LiveDiagnostics.video("안경 LIVE 모드 승인")
                    check(isSelectedConnection(active)) { "BV300 BLE 연결 끊김" }
                    // The official SDK sample connects Wi-Fi after the mode has settled.
                    delay(5_000L)
                    Bv300LiveDiagnostics.video("안경 LIVE 모드 응답 · Wi-Fi 연결 대기")
                    onStatus("BV300 영상 연결", "Android Wi-Fi 연결 대기")
                    if (!connected.isCompleted) active.connectWifi()
                    connected.await()
                    videoStage = "영상 주소 수신 대기"
                    Bv300LiveDiagnostics.video("안경 Wi-Fi 연결 확인 · RTSP 주소 대기")
                    address.await()
                }
                check(isSelectedConnection(active)) { "BV300 BLE 연결 끊김" }
                videoStage = "첫 영상 화면 수신 대기"
                Bv300LiveDiagnostics.video("안경 RTSP 주소 수신 · 첫 영상 프레임 대기")
                url
            } catch (error: Throwable) {
                withContext(NonCancellable) { closeLiveVideo(owner) }
                Bv300LiveDiagnostics.video("안경 LIVE 연결 실패 또는 취소 · 영상 미수신")
                throw error
            }
        }

    internal suspend fun closeLiveVideo(owner: Any): Unit = withContext(Dispatchers.Main.immediate) {
        if (liveOwner !== owner) return@withContext
        val active = liveConnection
        liveConnection = null
        try {
            if (active != null && connection === active) {
                runCatching { active.stopLive() }
                runCatching { active.disableWifi() }
            }
        } finally {
            liveOwner = null
            mediaMutex.unlock(owner)
        }
    }

    /** Automatic still capture for the active question, without starting a second AI turn. */
    internal suspend fun captureLiveStill(): ByteArray = withContext(Dispatchers.Main.immediate) {
        check(liveOwner == null) { "안경 라이브 영상이 사용 중입니다." }
        val active = connectedOrNull()?.takeIf(::isSelectedConnection)
            ?: throw IOException("BV300 BLE 연결이 필요합니다.")
        val ticket = photoRequest.begin() ?: throw IOException("안경 사진 수신 대기 중")
        val pending = AutomaticPhoto(ticket, CompletableDeferred())
        automaticPhoto = pending
        try {
            Bv300LiveDiagnostics.photo("시각 질문 자동 촬영 명령 · SDK 응답 대기")
            active.takePhoto(TakePhoto.PhotoMode.ModeAIRecognition)
            withTimeout(12_000L) { pending.result.await() }
        } finally {
            if (automaticPhoto === pending) automaticPhoto = null
            ignoreLateAutomaticPhotoUntil = SystemClock.elapsedRealtime() + (if (pending.result.isCompleted) 1_000L else 13_000L)
            photoRequest.finish(ticket)
        }
    }

    suspend fun downloadMedia(
        targetDirectory: File,
        wifiCredentials: MoyoungWifiCredentials,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): List<File> = mediaMutex.withLock {
        val activeConnection = connectedOrNull()
            ?: throw IOException("Connect MoYoung / W620 glasses before syncing media")
        targetDirectory.mkdirs()
        val sdkCacheDirectory = File(appContext.filesDir, "moyoung/wifi/media_res")
        val filesBeforeDownload = sdkCacheDirectory.listFiles()
            ?.filter(File::isFile)
            ?.map(File::getName)
            ?.toSet()
            .orEmpty()
        val downloadStartedAt = System.currentTimeMillis()

        try {
            coroutineScope {
                val wifiReady = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(WIFI_READY_TIMEOUT_MS) {
                        wifiStateEvents
                            .filter { it.type == CRPWifiType.FILE && it.state == CRPWifiChangeListener.STATE_SUCCESS }
                            .first()
                    }
                }
                activeConnection.enableWifi(
                    CRPWifiType.FILE,
                    wifiCredentials.ssid,
                    wifiCredentials.password,
                )
                wifiReady.await()

                // The SDK example waits for file-sync mode to settle before requesting Android's join prompt.
                delay(5_000L)
                val wifiConnected = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(WIFI_CONNECTION_TIMEOUT_MS) {
                        wifiConnectionEvents.filter { it }.first()
                    }
                }
                activeConnection.connectWifi()
                wifiConnected.await()
            }

            val downloaded = awaitSdkDownload(activeConnection, onProgress)
            copyDownloadedFiles(
                downloaded = downloaded,
                targetDirectory = targetDirectory,
                sdkCacheDirectory = sdkCacheDirectory,
                filesBeforeDownload = filesBeforeDownload,
                downloadStartedAt = downloadStartedAt,
            )
        } finally {
            runCatching { activeConnection.disableWifi() }
        }
    }

    private fun installListeners(activeConnection: CRPBleConnection) {
        installExperimentalLiveListener(activeConnection)
        activeConnection.setConnectionStateListener { newState ->
            mainHandler.post {
                if (connection !== activeConnection) return@post
                when (newState) {
                    CRPBleConnectionStateListener.STATE_CONNECTED -> {
                        attemptTimeout?.let { mainHandler.removeCallbacks(it) }
                        attemptTimeout = null
                        if (_state.value.protocolState != "CONNECTED") onConnected(activeConnection)
                    }
                    CRPBleConnectionStateListener.STATE_CONNECTING -> {
                        if (_state.value.protocolState != "CONNECTED") {
                            _state.value = _state.value.copy(connectionLabel = "Connecting to MoYoung / W620", protocolState = "CONNECTING")
                        }
                    }
                    else -> {
                        val wasReady = _state.value.protocolState == "CONNECTED"
                        val lostAddress = _state.value.deviceAddress
                        // SDK itself closes this GATT asynchronously after the disconnect callback.
                        cancelConnectWork()
                        connection = null
                        device = null
                        cleanupNotBefore = maxOf(cleanupNotBefore, SystemClock.elapsedRealtime() + MoyoungReconnectPolicy.SDK_CLOSE_GRACE_MS)
                        dialoguePcm.reset()
                        automaticPhoto?.result?.completeExceptionally(IOException("BV300 BLE 연결 끊김"))
                        photoRequest.cancel()
                        replyFlow.cancel()
                        _state.value = _state.value.copy(
                            connectionLabel = "MoYoung / W620 disconnected",
                            protocolState = "DISCONNECTED",
                            batteryPercent = null,
                        )
                        if (!wasReady && lostAddress != null) retryLostLink(lostAddress)
                        if (wasReady && lostAddress != null) {
                            recoveryAddress = lostAddress
                            failedRejoins = 0
                            val epoch = connectEpoch
                            if (SystemClock.elapsedRealtime() - readyAt >= 30000L) shortDrops = 0
                            val retryMs = MoyoungReconnectPolicy.recoveryDelay(shortDrops++)
                            Bv300LiveDiagnostics.mic("안경 BLE 끊김 · 재연결 대기")
                            mainHandler.postDelayed({
                                if (epoch == connectEpoch && connection == null &&
                                    DeviceProfileStore.selectedClass(appContext) == DeviceClass.MOYOUNG_W620 &&
                                    DeviceProfileStore.loadLastSelected(appContext)?.macAddress.equals(lostAddress, true))
                                    com.fersaiyan.cyanbridge.ui.AutoPairManager.requestConnect(appContext, "bv300_link_lost")
                            }, retryMs)
                        }
                    }
                }
            }
        }
        activeConnection.setBatteryListener { battery ->
            if (connection !== activeConnection) return@setBatteryListener
            _state.value = _state.value.copy(
                batteryPercent = battery.lvl.coerceIn(0, 100),
                isCharging = battery.charging,
                lastError = null,
            )
        }
        activeConnection.setMediaFileChangeListener { files ->
            if (connection === activeConnection && files != null) {
                _state.value = _state.value.copy(
                    photoCount = files.photoCount,
                    videoCount = files.videoCount,
                    audioCount = files.audioCount,
                    lastError = null,
                )
            }
        }
        activeConnection.setWifiListener(object : CRPWifiChangeListener {
            override fun onWifiStateChange(type: CRPWifiType, state: Int) {
                if (connection !== activeConnection) return
                Log.i(TAG, "Wi-Fi state type=$type state=$state")
                wifiStateEvents.tryEmit(WifiStateEvent(type, state))
            }

            override fun onWifiConnectionStateChanged(connected: Boolean) {
                if (connection !== activeConnection) return
                Log.i(TAG, "Wi-Fi connected=$connected")
                wifiConnectionEvents.tryEmit(connected)
            }

            override fun onLiveUrlChanged(url: String?) {
                if (connection === activeConnection && liveConnection === activeConnection && !url.isNullOrBlank()) {
                    // Do not store or log a local network address.
                    val candidate = url.trim()
                    if (MoyoungLiveUrlPolicy.usable(candidate)) liveUrlEvents.tryEmit(candidate)
                    else Bv300LiveDiagnostics.video("지원되지 않는 안경 영상 주소 형식")
                }
            }
        })
    }

    /** Home voice always uses the BV300-selected Live engine, never the legacy phone assistant. */
    fun startVoiceFromUi(context: Context) {
        if (!isConnected()) {
            toast("BV300 안경을 먼저 연결하세요.")
            return
        }
        toast("${Bv300AiSettings.engineName(appContext)} · 홈에서 마이크 연결 상태를 확인하세요.")
        requestKoreanLive(launchContext = context)
    }

    /** An explicit user tap requests the SDK's AI-recognition photo, not a phone camera frame. */
    fun takeAiPhotoFromUi(context: Context = appContext) {
        if (!isConnected()) { toast("BV300 안경을 먼저 연결하세요."); return }
        if (!GeminiLiveForegroundService.sessionRunning && !GptRealtimeService.running) {
            // Open the foreground permission gate while the user is visibly tapping the app.
            GeminiLivePermissionGateActivity.launch(context, "ko-KR", koreanImagePrompt,
                useGpt = Bv300AiSettings.usesGpt(appContext), requestBv300Photo = true)
        } else requestAiPhoto()
    }

    internal fun requestAiPhoto() {
        if (liveVideoActive()) {
            toast("실시간 영상 사용 중입니다. 눈앞의 장면에 대해 말로 질문하세요.")
            return
        }
        val active = connection
        if (active == null || !isSelectedConnection(active)) {
            toast("BV300 안경을 먼저 연결하세요.")
            return
        }
        val ticket = photoRequest.begin()
        if (ticket == null) {
            toast("이미 안경 사진을 기다리고 있습니다.")
            return
        }
        replyFlow.begin(photo = true)
        Bv300LiveDiagnostics.photo("촬영 명령 전송 · SDK 사진 대기")
        toast("BV300 안경 카메라 촬영 요청 · 사진 수신 대기")
        runCatching { active.takePhoto(TakePhoto.PhotoMode.ModeAIRecognition) }.onFailure {
            photoRequest.finish(ticket)
            replyFlow.cancelPhoto()
            Bv300LiveDiagnostics.photo("촬영 명령 실패")
            toast("BV300 사진 촬영 명령 실패")
            return
        }
        mainHandler.postDelayed({
            if (photoRequest.timeout(ticket)) {
                replyFlow.cancelPhoto()
                Bv300LiveDiagnostics.photo("SDK 사진 콜백 시간 초과")
                toast("BV300 사진 수신 시간 초과 · 사진 없이 답변하지 않습니다.")
            }
        }, MoyoungAiPhotoRequest.TIMEOUT_MS)
    }

    private fun toast(message: String) {
        mainHandler.post { Toast.makeText(appContext, message, Toast.LENGTH_LONG).show() }
    }

    /** SDK dialogue callbacks: the Jieli decoder delivers 16 kHz mono PCM, not compressed Opus. */
    private fun installExperimentalLiveListener(activeConnection: CRPBleConnection) {
        activeConnection.setAiDialogueListener(object : CRPAiDialogueListener {
            override fun onDialogueStart() {
                if (!isSelectedConnection(activeConnection)) return
                val generation = dialogueGeneration.incrementAndGet()
                val fromPhotoRequest = photoRequest.isPending()
                if (!fromPhotoRequest) replyFlow.begin()
                Bv300LiveDiagnostics.mic("안경 AI 버튼 음성 시작")
                dialoguePcm.begin(hasMicPermission())
                mainHandler.post {
                    if (generation == dialogueGeneration.get() && isSelectedConnection(activeConnection) && !fromPhotoRequest && !photoRequest.isPending() && !GeminiLiveForegroundService.sessionRunning && !GptRealtimeService.running) {
                        requestKoreanLive()
                    }
                }
            }

            override fun onDialogueAudioChange(data: ByteArray?) {
                if (!isSelectedConnection(activeConnection) || data == null) return
                if (!hasMicPermission()) { dialoguePcm.reset(); return }
                if (!dialoguePcm.hasAudio()) Bv300LiveDiagnostics.mic("안경 PCM 수신")
                dialoguePcm.offer(data)
            }

            override fun onDialogueImageChange(image: File?) {
                if (image == null || !isSelectedConnection(activeConnection)) return
                // Capture the explicit command's ticket before asynchronous file I/O.
                val ticket = photoRequest.currentTicket()
                if (ticket == null && SystemClock.elapsedRealtime() < ignoreLateAutomaticPhotoUntil) return
                if (ticket != null && !photoRequest.claim(ticket)) return
                val pending = automaticPhoto?.takeIf { it.ticket == ticket }
                if (pending != null) {
                    Bv300LiveDiagnostics.photo("자동 촬영 SDK 사진 수신 · JPEG 검사 중")
                    aiScope.launch {
                        runCatching { Bv300PhotoEncoder.encode(image) }
                            .onSuccess { jpeg ->
                                if (automaticPhoto === pending && isSelectedConnection(activeConnection)) {
                                    Bv300LiveDiagnostics.photo("자동 촬영 JPEG 확인 · 현재 음성 질문 연결")
                                    pending.result.complete(jpeg)
                                }
                            }.onFailure { pending.result.completeExceptionally(it) }
                    }
                    return
                }
                Bv300LiveDiagnostics.photo("SDK 사진 파일 콜백 수신")
                val sourceGeneration = dialogueGeneration.get()
                aiScope.launch {
                    runCatching {
                        val jpeg = Bv300PhotoEncoder.encode(image)
                        val folder = File(appContext.cacheDir, "moyoung-live").apply { mkdirs() }
                        folder.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 3_600_000L }
                            ?.forEach { it.delete() }
                        File.createTempFile("ai-", ".jpg", folder).apply { writeBytes(jpeg) }
                    }.onSuccess { localImage ->
                        mainHandler.post {
                            val fresh = if (ticket != null) photoRequest.finish(ticket) else
                                sourceGeneration == dialogueGeneration.get()
                            if (fresh && isSelectedConnection(activeConnection)) {
                                Bv300LiveDiagnostics.photo("JPEG 검증 완료 · AI 전달 대기")
                                toast("BV300 안경 사진 수신 완료 · ${Bv300AiSettings.engineName(appContext)} 분석")
                                requestKoreanLive(localImage.absolutePath)
                            } else localImage.delete()
                        }
                    }.onFailure {
                        if (ticket != null && photoRequest.finish(ticket)) replyFlow.cancelPhoto()
                        Bv300LiveDiagnostics.photo("사진 JPEG 검증 실패")
                        toast("BV300 사진 수신 또는 검증 실패 · 사진 없이 답변하지 않습니다.")
                        Log.w(TAG, "MoYoung AI photo forwarding failed", it)
                    }
                }
            }

            override fun onDialogueStop(stopped: Boolean) {
                if (!isSelectedConnection(activeConnection)) return
                val wasStreaming = dialoguePcm.isStreaming()
                dialoguePcm.finish(cancelled = stopped)
                // AudioCancel belongs to the audio stream. Do not invalidate a separately requested
                // photo while the SDK is still assembling its BLE image frames.
                val explicitPhotoPending = photoRequest.isPending() || replyFlow.hasPhoto()
                Bv300LiveDiagnostics.mic(if (stopped) "안경 음성 취소" else "안경 음성 종료")
                if (stopped && !explicitPhotoPending) replyFlow.cancel()
                Log.d(TAG, "MoYoung dialogue ended; cancelled=$stopped")
                val endedGeneration = if (stopped) dialogueGeneration.incrementAndGet() else dialogueGeneration.get()
                if (stopped && Bv300Continuity.cancelSession(wasStreaming, explicitPhotoPending, handsFreeMicActive, liveVideoActive())) mainHandler.post {
                    if (endedGeneration == dialogueGeneration.get() && isSelectedConnection(activeConnection) && !handsFreeMicActive && !liveVideoActive()) {
                        if (GeminiLiveForegroundService.sessionRunning) GeminiLiveForegroundService.stop(appContext)
                        if (GptRealtimeService.running) GptRealtimeService.stop(appContext)
                    }
                }
            }
        })
    }

    /** Reply flow signals are sent only for the current hardware dialogue/photo, not stale turns. */
    internal fun modelReplyStarted(): Long? {
        val active = connectedOrNull() ?: return null
        if (!isSelectedConnection(active)) return null
        val ticket = replyFlow.startReply() ?: return null
        runCatching { active.sendAIDialogueState(FlowStatus.FlowStatusType.FlowStatusStart) }
            .onFailure { Log.w(TAG, "MoYoung response-start status failed") }
        return ticket
    }

    internal fun modelReplyFinished(ticket: Long, interrupted: Boolean = false) {
        val active = connectedOrNull() ?: return
        if (!isSelectedConnection(active) || !replyFlow.finishReply(ticket)) return
        runCatching { active.sendAIDialogueState(if (interrupted) FlowStatus.FlowStatusType.FlowStatusInterrupt else FlowStatus.FlowStatusType.FlowStatusComplete) }
            .onFailure { Log.w(TAG, "MoYoung response-end status failed") }
    }

    private fun isSelectedConnection(candidate: CRPBleConnection): Boolean =
        connection === candidate && isConnected() &&
            DeviceProfileStore.selectedClass(appContext) == DeviceClass.MOYOUNG_W620

    private fun requestKoreanLive(imagePath: String? = null, launchContext: Context = appContext) {
        if (imagePath == null) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastVoiceLaunchAt < 2500L) return
            lastVoiceLaunchAt = now
        }
        runCatching {
            if (Bv300AiSettings.usesGpt(appContext)) {
                if (GptRealtimeService.running) {
                    if (imagePath != null) GptRealtimeService.start(appContext, imagePath, koreanImagePrompt)
                } else {
                    GeminiLivePermissionGateActivity.launch(launchContext, "ko-KR", koreanImagePrompt,
                        initialImagePath = imagePath, initialPrompt = imagePath?.let { koreanImagePrompt }, useGpt = true)
                }
                return@runCatching
            }
            if (GeminiLiveForegroundService.sessionRunning) {
                if (imagePath != null) {
                    GeminiLiveForegroundService.start(appContext, "ko-KR", koreanImagePrompt,
                        initialImagePath = imagePath, initialPrompt = koreanImagePrompt)
                }
            } else {
                // Respect Android microphone permissions and background-start restrictions.
                GeminiLivePermissionGateActivity.launch(launchContext, "ko-KR", koreanImagePrompt,
                    initialImagePath = imagePath, initialPrompt = imagePath?.let { koreanImagePrompt })
            }
        }.onFailure {
            toast("BV300 AI 세션을 시작하지 못했습니다. 앱 화면에서 다시 시도하세요.")
            Log.w(TAG, "MoYoung Live start failed", it)
        }
    }

    private fun onConnected(activeConnection: CRPBleConnection) {
        recoveryAddress = null
        readyAt = SystemClock.elapsedRealtime()
        missingSince = -1L
        _state.value = _state.value.copy(
            connectionLabel = "Connected",
            protocolState = "CONNECTED",
            lastError = null,
        )
        runCatching { activeConnection.syncTime() }.onFailure { Log.w(TAG, "MoYoung time sync failed") }
        runCatching { activeConnection.queryBattery() }.onFailure { Log.w(TAG, "MoYoung battery query failed") }
        runCatching { activeConnection.queryNewMediaFile() }.onFailure { Log.w(TAG, "MoYoung media count query failed") }
    }

    private suspend fun awaitSdkDownload(
        activeConnection: CRPBleConnection,
        onProgress: (Int, Int) -> Unit,
    ): DownloadFiles {
        val success = CompletableDeferred<Unit>()
        val files = CompletableDeferred<DownloadFiles>()
        activeConnection.downloadMediaFile(object : CRPFileDownloadCallback {
            override fun onStart() = onProgress(0, 100)

            override fun onProgress(current: Int) = onProgress(current, 100)

            override fun onProgress(current: Int, total: Int) = onProgress(current, total)

            override fun onDownloadFile(sourceDirectory: String?, names: MutableList<String>?) {
                if (!files.isCompleted) {
                    files.complete(DownloadFiles(sourceDirectory.orEmpty(), names.orEmpty().toList()))
                }
            }

            override fun onSuccess() {
                if (!success.isCompleted) success.complete(Unit)
            }

            override fun onFail(code: Int) {
                val error = IOException("MoYoung SDK media download failed with code $code")
                if (!success.isCompleted) success.completeExceptionally(error)
                if (!files.isCompleted) files.completeExceptionally(error)
            }
        })
        return withTimeout(DOWNLOAD_TIMEOUT_MS) {
            success.await()
            files.await()
        }
    }

    private fun copyDownloadedFiles(
        downloaded: DownloadFiles,
        targetDirectory: File,
        sdkCacheDirectory: File,
        filesBeforeDownload: Set<String>,
        downloadStartedAt: Long,
    ): List<File> {
        val reportedDirectory = downloaded.sourceDirectory.takeIf(String::isNotBlank)?.let(::File)
        val names = downloaded.names.ifEmpty {
            val scanDirectory = reportedDirectory ?: sdkCacheDirectory
            scanDirectory.listFiles()
                ?.filter { file ->
                    file.isFile && if (reportedDirectory != null) {
                        file.lastModified() >= downloadStartedAt
                    } else {
                        file.name !in filesBeforeDownload || file.lastModified() >= downloadStartedAt
                    }
                }
                ?.map(File::getName)
                .orEmpty()
        }
        return names.mapNotNull { value ->
            val listed = File(value)
            val source = when {
                listed.isAbsolute -> listed
                reportedDirectory != null -> File(reportedDirectory, value)
                else -> File(sdkCacheDirectory, value)
            }
            if (!source.isFile) {
                Log.w(TAG, "SDK-reported media file is missing: ${source.absolutePath}")
                return@mapNotNull null
            }
            val safeName = source.name.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val target = File(targetDirectory, safeName)
            source.copyTo(target, overwrite = true)
            target
        }
    }

    private fun connectedOrNull(): CRPBleConnection? = connection?.takeIf { isConnected() }

    private fun updateError(message: String) {
        Log.w(TAG, message)
        _state.value = _state.value.copy(
            connectionLabel = message,
            protocolState = "ERROR",
            lastError = message,
        )
    }
}

