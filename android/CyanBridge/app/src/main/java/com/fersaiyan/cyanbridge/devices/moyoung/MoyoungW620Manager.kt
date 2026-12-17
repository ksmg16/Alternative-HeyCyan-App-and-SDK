package com.fersaiyan.cyanbridge.devices.moyoung

import android.content.Context
import android.util.Log
import android.os.Handler
import android.os.Looper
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
        private const val PROBE_TIMEOUT_MS = 15_000L

        @Volatile
        private var instance: MoyoungW620Manager? = null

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
    private val aiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val koreanImagePrompt = "안경으로 촬영한 사진의 글자와 사물을 분석하고 자연스러운 한국어로 핵심을 설명해 주세요. 외국어는 한국어로 번역하고 불확실하면 알려주세요."
    @Volatile private var receivedDialogueAudio = false
    private val wifiStateEvents = MutableSharedFlow<WifiStateEvent>(extraBufferCapacity = 8)
    private val wifiConnectionEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 8)
    private val _state = MutableStateFlow(MoyoungW620State())

    private var device: CRPBleDevice? = null
    private var connection: CRPBleConnection? = null

    val state: StateFlow<MoyoungW620State> = _state.asStateFlow()

    init {
        com.fersaiyan.cyanbridge.glasses.GlassesLinkState.follow(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.MOYOUNG, _state.map { it.protocolState == "CONNECTED" })
    }

    @Synchronized
    fun connect(address: String, deviceName: String? = null) {
        val normalizedAddress = address.trim()
        if (normalizedAddress.isBlank()) {
            updateError("No MoYoung Bluetooth address was selected")
            return
        }
        if (isConnected() && _state.value.deviceAddress.equals(normalizedAddress, ignoreCase = true)) return

        runCatching { device?.disconnect() }
        _state.value = MoyoungW620State(
            connectionLabel = "Connecting to MoYoung / W620",
            protocolState = "CONNECTING",
            deviceAddress = normalizedAddress,
            deviceName = deviceName,
        )
        try {
            val nextDevice = client.getBleDevice(normalizedAddress)
                ?: throw IOException("MoYoung SDK could not open the selected BLE device")
            val nextConnection = nextDevice.connect()
                ?: throw IOException("MoYoung SDK did not create a BLE connection")
            device = nextDevice
            connection = nextConnection
            installListeners(nextConnection)
            if (nextDevice.isConnected) onConnected(nextConnection)
        } catch (error: Throwable) {
            Log.e(TAG, "MoYoung connection initialization failed", error)
            runCatching { device?.disconnect() }
            connection = null
            device = null
            val cause = generateSequence(error) { it.cause?.takeUnless { next -> next === it } }.take(8).last()
            updateError("MoYoung connection failed: ${cause.javaClass.simpleName}: ${cause.message ?: error.message.orEmpty()}")
        }
    }

    fun disconnect() {
        runCatching { connection?.disableWifi() }
        runCatching { device?.disconnect() }
        device = null
        connection = null
        _state.value = MoyoungW620State()
    }

    fun isConnected(): Boolean = device?.isConnected == true && _state.value.protocolState == "CONNECTED"

    suspend fun probe(address: String, deviceName: String?): Boolean {
        connect(address, deviceName)
        val identified = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            state.filter { it.protocolState == "CONNECTED" }.first()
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
        runCatching { connection?.disableWifi() }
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
            when (newState) {
                CRPBleConnectionStateListener.STATE_CONNECTED -> onConnected(activeConnection)
                CRPBleConnectionStateListener.STATE_CONNECTING -> {
                    _state.value = _state.value.copy(
                        connectionLabel = "Connecting to MoYoung / W620",
                        protocolState = "CONNECTING",
                    )
                }
                else -> {
                    _state.value = _state.value.copy(
                        connectionLabel = "MoYoung / W620 disconnected",
                        protocolState = "DISCONNECTED",
                    )
                }
            }
        }
        activeConnection.setBatteryListener { battery ->
            _state.value = _state.value.copy(
                batteryPercent = battery.lvl.coerceIn(0, 100),
                isCharging = battery.charging,
                lastError = null,
            )
        }
        activeConnection.setMediaFileChangeListener { files ->
            if (files != null) {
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
                Log.i(TAG, "Wi-Fi state type=$type state=$state")
                wifiStateEvents.tryEmit(WifiStateEvent(type, state))
            }

            override fun onWifiConnectionStateChanged(connected: Boolean) {
                Log.i(TAG, "Wi-Fi connected=$connected")
                wifiConnectionEvents.tryEmit(connected)
            }

            override fun onLiveUrlChanged(url: String?) {
                Log.d(TAG, "SDK media/live base URL=${url.orEmpty()}")
            }
        })
    }

    /** Experimental MoYoung AI callback bridge; native audio format is not yet validated. */
    private fun installExperimentalLiveListener(activeConnection: CRPBleConnection) {
        activeConnection.setAiDialogueListener(object : CRPAiDialogueListener {
            override fun onDialogueStart() {
                receivedDialogueAudio = false
                mainHandler.post {
                    if (isSelectedConnection(activeConnection) && !GeminiLiveForegroundService.sessionRunning && !GptRealtimeService.running) {
                        requestKoreanLive()
                    }
                }
            }

            override fun onDialogueAudioChange(data: ByteArray?) {
                if (!receivedDialogueAudio && data != null && data.isNotEmpty()) {
                    receivedDialogueAudio = true
                    Log.i(TAG, "MoYoung native audio arrived; Live uses Bluetooth headset audio")
                }
            }

            override fun onDialogueImageChange(image: File?) {
                if (image == null || !isSelectedConnection(activeConnection)) return
                aiScope.launch {
                    runCatching {
                        check(image.isFile && image.length() in 4L..8_000_000L) { "Invalid MoYoung image size" }
                        val jpeg = image.readBytes()
                        check(jpeg.size >= 4 && (jpeg[0].toInt() and 255) == 255 &&
                            (jpeg[1].toInt() and 255) == 216 &&
                            (jpeg[jpeg.lastIndex - 1].toInt() and 255) == 255 &&
                            (jpeg.last().toInt() and 255) == 217) { "Incomplete JPEG" }
                        val folder = File(appContext.cacheDir, "moyoung-live").apply { mkdirs() }
                        folder.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 3_600_000L }
                            ?.forEach { it.delete() }
                        File.createTempFile("ai-", ".jpg", folder).apply { writeBytes(jpeg) }
                    }.onSuccess { localImage ->
                        mainHandler.post {
                            if (isSelectedConnection(activeConnection)) requestKoreanLive(localImage.absolutePath)
                            else localImage.delete()
                        }
                    }.onFailure { Log.w(TAG, "MoYoung AI photo forwarding failed", it) }
                }
            }

            override fun onDialogueStop(stopped: Boolean) {
                Log.d(TAG, "MoYoung dialogue stop received")
            }
        })
    }

    private fun isSelectedConnection(candidate: CRPBleConnection): Boolean =
        connection === candidate && isConnected() &&
            DeviceProfileStore.selectedClass(appContext) == DeviceClass.MOYOUNG_W620

    private fun requestKoreanLive(imagePath: String? = null) {
        runCatching {
            if (Bv300AiSettings.usesGpt(appContext)) {
                if (GptRealtimeService.running) {
                    if (imagePath != null) GptRealtimeService.start(appContext, imagePath, koreanImagePrompt)
                } else {
                    GeminiLivePermissionGateActivity.launch(appContext, "ko-KR", koreanImagePrompt,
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
                GeminiLivePermissionGateActivity.launch(appContext, "ko-KR", koreanImagePrompt,
                    initialImagePath = imagePath, initialPrompt = imagePath?.let { koreanImagePrompt })
            }
        }.onFailure { Log.w(TAG, "MoYoung Gemini Live start failed", it) }
    }

    private fun onConnected(activeConnection: CRPBleConnection) {
        _state.value = _state.value.copy(
            connectionLabel = "MoYoung / W620 connected",
            protocolState = "CONNECTED",
            lastError = null,
        )
        activeConnection.syncTime()
        activeConnection.queryBattery()
        activeConnection.queryNewMediaFile()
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
