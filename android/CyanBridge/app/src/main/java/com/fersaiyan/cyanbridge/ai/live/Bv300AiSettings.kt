package com.fersaiyan.cyanbridge.ai.live

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import com.fersaiyan.cyanbridge.BuildConfig
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Personal BV300 provider settings. Secrets are local, never built into the APK. */
object Bv300AiSettings {
    private const val PREFS = "bv300_ai_secure"
    private const val UPDATE_PAGE = "https://github.com/ksmg16/Alternative-HeyCyan-App-and-SDK/actions/workflows/bv300-android-build.yml"
    const val DEFAULT_PROMPT = "당신은 안경으로 대화하는 한국어 AI 비서입니다. 자연스러운 한국어로 간결하고 정확히 답하세요. 외국어는 요청에 따라 통역하고, 이미지에서 확인할 수 없는 것은 추측하지 마세요."

    private fun prefs(context: Context) = EncryptedSharedPreferences.create(
        context.applicationContext, PREFS,
        MasterKey.Builder(context.applicationContext).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun braveEnabled(context: Context) = runCatching { prefs(context).getBoolean("braveEnabled", false) }.getOrDefault(false)
    fun braveKey(context: Context) = runCatching { prefs(context).getString("braveKey", "").orEmpty() }.getOrDefault("")
    fun usesGpt(context: Context): Boolean = runCatching { prefs(context).getBoolean("gpt", false) }.getOrDefault(false)
    fun apiKey(context: Context): String = runCatching { prefs(context).getString("key", "").orEmpty() }.getOrDefault("")
    fun engineName(context: Context): String = if (usesGpt(context)) "GPT Realtime" else "Gemini Live"
    fun fallbackStill(context: Context) = runCatching {
        prefs(context).getBoolean("sceneFallbackStill", true)
    }.getOrDefault(false)

    private fun routeSummary(context: Context): String {
        val manager = MoyoungW620Manager.instanceOrNull()
        val profile = com.fersaiyan.cyanbridge.devices.DeviceProfileStore.loadLastSelected(context)
        val devices = runCatching {
            (context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager)
                .getDevices(android.media.AudioManager.GET_DEVICES_ALL).filter { d ->
                    d.type in setOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                        MoyoungHandsFreePolicy.matches(d.productName.toString(), d.address, profile?.advertisedName, profile?.macAddress)
                }
        }.getOrDefault(emptyList())
        fun status(found: Boolean) = if (found) "감지" else "미감지"
        return listOf("안경 제어 · " + if (manager?.isConnected() == true) "연결됨" else "미연결",
            "블루투스 마이크 · " + status(devices.any { it.isSource }),
            "블루투스 출력 · " + status(devices.any { it.isSink }),
            "안경 영상 연결 작업 · " + if (manager?.liveVideoActive() == true) "진행 중" else "대기",
            "최근 화면 · " + Bv300LiveDiagnostics.lastView).joinToString("\n")
    }

    fun videoOnQuestion(context: Context) = runCatching { prefs(context).getBoolean("sceneVideo", true) }.getOrDefault(true)
    fun phoneConversation(context: Context) = runCatching {
        prefs(context).getBoolean("bvPhoneConversation", false)
    }.getOrDefault(false)
    fun selective(context: Context) = runCatching { prefs(context).getBoolean("sceneOnly", true) }.getOrDefault(true)
    fun city(context: Context) = runCatching { prefs(context).getString("weatherCity", "").orEmpty() }.getOrDefault("")
    fun livePrompt(context: Context): String = Bv300ConversationPolicy.systemPrompt(prompt(context))
    fun prompt(context: Context): String = runCatching { prefs(context).getString("prompt", DEFAULT_PROMPT).orEmpty() }.getOrDefault(DEFAULT_PROMPT).ifBlank { DEFAULT_PROMPT }

    internal fun pauseMs(context: Context): Int = runCatching {
        GeminiLiveProtocol.bvPause(prefs(context).getInt("bvPauseMs", GeminiLiveProtocol.BV_DEFAULT_PAUSE_MS))
    }.getOrDefault(GeminiLiveProtocol.BV_DEFAULT_PAUSE_MS)

    fun show(activity: Activity) {
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
        }
        val group = RadioGroup(activity)
        val gemini = RadioButton(activity).apply { id = android.view.View.generateViewId(); text = "Gemini Live (기본)" }
        val gpt = RadioButton(activity).apply { id = android.view.View.generateViewId(); text = "GPT Realtime (OpenAI)" }
        group.addView(gemini); group.addView(gpt)
        group.check(if (usesGpt(activity)) gpt.id else gemini.id)
        panel.addView(group)
        val phoneMic = android.widget.CheckBox(activity).apply {
            text = "Gemini · 휴대폰 마이크로 연속 대화 (다음 Live부터 적용, 안경 카메라 유지)"
            isChecked = phoneConversation(activity)
        }
        panel.addView(phoneMic)
        panel.addView(TextView(activity).apply {
            text = "Gemini Live · 말끝 대기 시간\n말이 중간에 잘리면 길게, 답이 늦으면 짧게 설정하세요. 다음 대화부터 적용하며 서버 지정값이 있으면 그 설정을 유지합니다."
        })
        val pauseGroup = RadioGroup(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val chosenPause = pauseMs(activity)
        val pauseChoices = listOf(500 to "0.5초", 1000 to "1초", 1500 to "1.5초").associate { (ms, label) ->
            val choice = RadioButton(activity).apply { id = android.view.View.generateViewId(); text = label }
            pauseGroup.addView(choice)
            if (ms == chosenPause) pauseGroup.check(choice.id)
            choice.id to ms
        }
        panel.addView(pauseGroup)
        val selectiveBox = android.widget.CheckBox(activity).apply {
            text = "Gemini · 장면 질문에만 자동 촬영 요청 (해제하면 기존 방식)"
            isChecked = selective(activity)
        }
        panel.addView(selectiveBox)
        val videoBox = android.widget.CheckBox(activity).apply {
            text = "장면 질문 시 영상 우선 · 새 화면만 분석 (해제 시 사진 사용)"
            isChecked = videoOnQuestion(activity)
        }
        panel.addView(videoBox)
        val recovery = android.widget.CheckBox(activity).apply {
            text = "영상 실패 시 안경 사진 1장으로 재시도 (촬영음 가능)"
            isChecked = fallbackStill(activity)
        }
        fun refreshOptions() {
            phoneMic.isEnabled = !gpt.isChecked
            for (i in 0 until pauseGroup.childCount) pauseGroup.getChildAt(i).isEnabled = !gpt.isChecked
            videoBox.isEnabled = selectiveBox.isChecked && !gpt.isChecked
            recovery.isEnabled = videoBox.isEnabled && videoBox.isChecked
        }
        selectiveBox.setOnCheckedChangeListener { _, _ -> refreshOptions() }
        videoBox.setOnCheckedChangeListener { _, _ -> refreshOptions() }
        group.setOnCheckedChangeListener { _, _ -> refreshOptions() }
        refreshOptions()
        panel.addView(recovery)
        panel.addView(TextView(activity).apply {
            text = "장면 질문만 선택한 경우에 적용됩니다. 저장된 사진 재시도 설정이 없으면 기본 켜짐입니다. 켜면 명확한 장면 질문에서 영상 수신 실패 시에만 안경 사진을 AI에 전송합니다. 새 화면 수신 후 추가 요청이 없으면 30초 뒤 영상이 종료됩니다. 공개 검색어는 기본 Google 또는 선택한 Brave, 날씨 지역은 Android 지오코더 및 Open-Meteo에 전달될 수 있습니다. 시황은 지연될 수 있습니다."
        })
        val cityField = EditText(activity).apply {
            hint = "기본 날씨 지역 (시·군·구, 읍·면·동)"
            setSingleLine(true)
            setText(city(activity))
        }
        panel.addView(cityField)
        val brave = android.widget.CheckBox(activity).apply {
            text = "Gemini 웹·시황 검색에 Brave API 사용 (선택 · 사용량에 따라 과금)"
            isChecked = braveEnabled(activity)
        }
        panel.addView(brave)
        val searchKey = EditText(activity).apply {
            hint = if (braveKey(activity).isBlank()) "Brave Search API 키" else "Brave 키 저장됨 · 변경 시 입력"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            setSingleLine(true)
        }
        panel.addView(searchKey)
        panel.addView(Button(activity).apply {
            text = "Brave 키 삭제 및 기본 검색으로 복귀"
            setOnClickListener {
                if (runCatching { prefs(activity).edit().remove("braveKey").putBoolean("braveEnabled", false).commit() }.getOrDefault(false)) {
                    searchKey.text.clear()
                    searchKey.hint = "Brave Search API 키"
                    brave.isChecked = false
                    Toast.makeText(activity,"Brave 키 삭제 완료",Toast.LENGTH_SHORT).show()
                } else Toast.makeText(activity,"삭제 실패",Toast.LENGTH_SHORT).show()
            }
        })
        val key = EditText(activity).apply {
            hint = if (apiKey(activity).isBlank()) "OpenAI API 키 입력" else "저장됨 — 변경하려면 입력"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        panel.addView(key)
        val promptField = EditText(activity).apply {
            hint = "Gemini / GPT 공통 마스터 프롬프트"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(prompt(activity))
            minLines = 3
            maxLines = 6
        }
        panel.addView(promptField)
        panel.addView(TextView(activity).apply {
            text = "기본 지역을 저장하면 지역명 없이 날씨를 물어볼 수 있습니다(Open-Meteo). 설정은 다음 대화부터 적용됩니다. GPT는 개인 API 키와 별도 API 사용료가 필요합니다. 음성과 사진은 선택한 AI 서버로 전송됩니다. 키는 이 기기의 암호화 저장소에 저장되며 앱에 내장하지 않습니다."
        })
        val routes = TextView(activity).apply { text = routeSummary(activity) }
        panel.addView(routes)
        panel.addView(Button(activity).apply {
            text = "BV300 연결·응답 진단"
            setOnClickListener {
                routes.text = routeSummary(activity)
                val link = com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager.instanceOrNull()?.state?.value
                val ble = link?.connectionLabel ?: "BLE 연결 전"
                val trace = Bv300LiveDiagnostics.history()
                AlertDialog.Builder(activity).setTitle("BV300 실제 연결 상태")
                    .setNeutralButton("대화 진단 복사") { _, _ ->
                        val clipboard = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("BV300", trace))
                        Toast.makeText(activity, "진단 기록만 복사했습니다.", Toast.LENGTH_SHORT).show()
                    }
                    .setMessage("$trace\n\n선택: ${engineName(activity)}\nBLE: $ble\n${routes.text}\n\n${Bv300LiveDiagnostics.summary()}\n\n안경 통화/미디어 연결은 Android 블루투스 설정에서 별도로 확인하세요.")
                    .setPositiveButton("확인", null).show()
            }
        })
        panel.addView(TextView(activity).apply {
            text = "아래 기능은 저장된 AI 엔진과 프롬프트를 사용합니다. 변경한 설정은 먼저 저장하세요."
        })
        panel.addView(Button(activity).apply {
            text = "실시간 AI 대화 시작 (저장된 엔진)"
            setOnClickListener {
                val manager = MoyoungW620Manager.instanceOrNull()
                if (manager?.isConnected() != true) {
                    Toast.makeText(activity, "BV300 안경을 먼저 연결하세요.", Toast.LENGTH_LONG).show()
                } else if (usesGpt(activity) && apiKey(activity).isBlank()) {
                    Toast.makeText(activity, "OpenAI API 키를 먼저 저장하세요.", Toast.LENGTH_LONG).show()
                } else if (GeminiLiveForegroundService.sessionRunning || GptRealtimeService.running) {
                    Toast.makeText(activity, "이미 AI 세션이 실행 중입니다. 안경 AI 버튼을 눌러 말하세요.", Toast.LENGTH_LONG).show()
                } else {
                    manager.startVoiceFromUi(activity)
                }
            }
        })
        panel.addView(Button(activity).apply {
            text = "안경 카메라 사진 질문"
            setOnClickListener {
                val manager = MoyoungW620Manager.instanceOrNull()
                if (manager?.isConnected() != true) {
                    Toast.makeText(activity, "BV300 안경을 먼저 연결하세요.", Toast.LENGTH_LONG).show()
                } else if (usesGpt(activity) && apiKey(activity).isBlank()) {
                    Toast.makeText(activity, "OpenAI API 키를 먼저 저장하세요.", Toast.LENGTH_LONG).show()
                } else if ((usesGpt(activity) && GeminiLiveForegroundService.sessionRunning) ||
                    (!usesGpt(activity) && GptRealtimeService.running)) {
                    Toast.makeText(activity, "다른 AI 세션을 먼저 종료하세요.", Toast.LENGTH_LONG).show()
                } else {
                    manager.takeAiPhotoFromUi(activity)
                }
            }
        })
        panel.addView(Button(activity).apply {
            text = "실시간 AI 대화 종료"
            setOnClickListener {
                if (GeminiLiveForegroundService.sessionRunning) GeminiLiveForegroundService.stop(activity)
                if (GptRealtimeService.running) GptRealtimeService.stop(activity)
                Toast.makeText(activity, "AI 대화 종료 요청을 보냈습니다.", Toast.LENGTH_SHORT).show()
            }
        })
        panel.addView(TextView(activity).apply {
            text = "현재 BV300 버전: ${BuildConfig.VERSION_NAME}\n업데이트는 이 앱 전용 서명 APK만 사용하세요. 기존 앱을 삭제하지 않고 덮어 설치합니다."
        })
        panel.addView(Button(activity).apply {
            text = "BV300 전용 업데이트 확인"
            setOnClickListener {
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UPDATE_PAGE)))
                }.onFailure {
                    Toast.makeText(activity, "브라우저에서 BV300 GitHub 빌드 페이지를 열지 못했습니다.", Toast.LENGTH_LONG).show()
                }
            }
        })
        val dialog = AlertDialog.Builder(activity)
            .setTitle("BV300 AI 엔진 설정")
            .setView(android.widget.ScrollView(activity).apply { addView(panel) })
            .setNegativeButton("취소", null)
            .setNeutralButton("GPT 키 삭제", null)
            .setPositiveButton("저장", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val useGpt = group.checkedRadioButtonId == gpt.id
                val searchToken = searchKey.text.toString().trim().ifBlank { braveKey(activity) }
                if ((brave.isChecked && searchToken.isBlank()) || searchToken.any { it.code !in 33..126 } || searchToken.length > 256) {
                    searchKey.error = "Brave Search API 키를 확인하세요"
                    return@setOnClickListener
                }
                val entered = key.text.toString().trim()
                val stored = entered.ifBlank { apiKey(activity) }
                if (useGpt && stored.isBlank()) {
                    key.error = "개인 OpenAI API 키를 입력하세요"
                    return@setOnClickListener
                }
                runCatching {
                    check(prefs(activity).edit().putBoolean("gpt", useGpt).putString("key", stored)
                        .putBoolean("braveEnabled", brave.isChecked).putString("braveKey", searchToken)
                        .putInt("bvPauseMs", pauseChoices[pauseGroup.checkedRadioButtonId] ?: chosenPause)
                        .putBoolean("bvPhoneConversation", phoneMic.isChecked && !useGpt)
                        .putBoolean("sceneOnly", selectiveBox.isChecked)
                        .putBoolean("sceneVideo", videoBox.isChecked)
                        .putBoolean("sceneFallbackStill", recovery.isChecked && recovery.isEnabled)
                        .putString("weatherCity", cityField.text.toString().trim().take(40))
                        .putString("prompt", promptField.text.toString().take(4000)).commit())
                    if (useGpt && GeminiLiveForegroundService.sessionRunning) GeminiLiveForegroundService.stop(activity)
                    if (!useGpt && GptRealtimeService.running) GptRealtimeService.stop(activity)
                }.onSuccess {
                    Toast.makeText(activity, "저장됨. 다음 안경 AI 버튼 호출에 적용됩니다.", Toast.LENGTH_LONG).show()
                    dialog.dismiss()
                }.onFailure { Toast.makeText(activity, "설정을 저장하지 못했습니다.", Toast.LENGTH_LONG).show() }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                runCatching { check(prefs(activity).edit().remove("key").putBoolean("gpt", false).commit()) }
                    .onSuccess { GptRealtimeService.stop(activity); dialog.dismiss() }
                    .onFailure { Toast.makeText(activity, "키 삭제 실패", Toast.LENGTH_LONG).show() }
            }
        }
        dialog.show()
    }
}
