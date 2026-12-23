package com.lvyoubao.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dataStore by preferencesDataStore(name = "ai_settings")
private val Context.sessionDataStore by preferencesDataStore(name = "session_prefs")

/** 每供应商接口配置存档的 JSON 编解码 */
private val providerJson = Json { ignoreUnknownKeys = true }

class SettingsRepository(private val context: Context) {

    private object Keys {
        val preset = stringPreferencesKey("preset")
        val baseUrl = stringPreferencesKey("base_url")
        val apiKey = stringPreferencesKey("api_key")
        val model = stringPreferencesKey("model")
        val thinking = booleanPreferencesKey("thinking")
        val search = booleanPreferencesKey("search_enabled")
        val safetyCheck = booleanPreferencesKey("safety_check_enabled")
        val answerStyle = stringPreferencesKey("answer_style")
        val themeMode = stringPreferencesKey("theme_mode")
        val amapKey = stringPreferencesKey("amap_key")
        val asrKey = stringPreferencesKey("asr_key")
        val mapMirrorUrl = stringPreferencesKey("map_mirror_url")
        val deviceName = stringPreferencesKey("device_name")
        val dialectMode = booleanPreferencesKey("dialect_mode")
        val asrAutoSendSeconds = intPreferencesKey("asr_auto_send_seconds")
        // 存储键沿用旧名 elder_mode：应用内叫法已改「大字模式」，但用户已保存的开关不丢
        val largeTextMode = booleanPreferencesKey("elder_mode")
        val sparkMode = booleanPreferencesKey("spark_mode")
        val homeAddress = stringPreferencesKey("home_address")
        val autoSpeak = booleanPreferencesKey("auto_speak")
        val keepAliveEnabled = booleanPreferencesKey("keep_alive_enabled")
        val bootStartEnabled = booleanPreferencesKey("boot_start_enabled")
        val robotEnabled = booleanPreferencesKey("robot_enabled")
        val robotHost = stringPreferencesKey("robot_host")
        val screenOrientation = stringPreferencesKey("screen_orientation")
        val ttsReuseSocket = booleanPreferencesKey("tts_reuse_socket")
        val proactiveReminders = booleanPreferencesKey("proactive_reminders")
        val voiceBargeIn = intPreferencesKey("voice_barge_in")
        val wakeWordEnabled = booleanPreferencesKey("wake_word_enabled")
        val largeTextFontScale = floatPreferencesKey("large_text_font_scale")
        val sparkFontScale = floatPreferencesKey("spark_font_scale")
        val sparkScreenOffSec = intPreferencesKey("spark_screen_off_sec")
        val savedProviders = stringPreferencesKey("saved_providers")
        val duplexApiKey = stringPreferencesKey("duplex_api_key")
        val duplexVoice = stringPreferencesKey("duplex_voice")
        val duplexDialect = stringPreferencesKey("duplex_dialect")
        val duplexMusic = booleanPreferencesKey("duplex_music")
        val duplexMaxCallMin = intPreferencesKey("duplex_max_call_min")
        val duplexIdleHangupSec = intPreferencesKey("duplex_idle_hangup_sec")
        val wakeAction = stringPreferencesKey("wake_action")
        val reasoningEffort = stringPreferencesKey("reasoning_effort")
        val savedAddresses = stringPreferencesKey("saved_addresses")
        val voiceAsrModel = stringPreferencesKey("voice_asr_model")
        val voiceLlmModel = stringPreferencesKey("voice_llm_model")
        val voiceTtsModel = stringPreferencesKey("voice_tts_model")
        val asrAutoSendEnabled = booleanPreferencesKey("asr_auto_send_enabled")
        val callEngine = stringPreferencesKey("call_engine")
        val callSpeakerphone = booleanPreferencesKey("call_speakerphone")
        val callAsrModel = stringPreferencesKey("call_asr_model")
        val callLlmModel = stringPreferencesKey("call_llm_model")
        val callTtsModel = stringPreferencesKey("call_tts_model")
        val timeAutoSync = booleanPreferencesKey("time_auto_sync")
        val timeZoneMode = stringPreferencesKey("time_zone_mode")
        val timeSyncIntervalMin = intPreferencesKey("time_sync_interval_min")
        val kidLearningEnabled = booleanPreferencesKey("kid_learning_enabled")
        val kidQuizEvery = intPreferencesKey("kid_quiz_every")
        val kidAgeStage = stringPreferencesKey("kid_age_stage")
        val kidSubjects = stringSetPreferencesKey("kid_subjects")
        val kidCustomTopic = stringPreferencesKey("kid_custom_topic")
        val kidHelpEnabled = booleanPreferencesKey("kid_help_enabled")
        val updateSource = stringPreferencesKey("update_source")
        val speakerIdEnabled = booleanPreferencesKey("speaker_id_enabled")
        val aecMode = stringPreferencesKey("aec_mode")
        val webConfigPassword = stringPreferencesKey("web_config_password")
        val companionMode = stringPreferencesKey("companion_mode")
        val fitnessLevel = stringPreferencesKey("fitness_level")
        val explorationLevel = stringPreferencesKey("exploration_level")
        val flywheelEnabled = booleanPreferencesKey("flywheel_enabled")
        val walkieNodeId = stringPreferencesKey("walkie_node_id")
        val walkieName = stringPreferencesKey("walkie_name")
        val walkieNumber = intPreferencesKey("walkie_number")
        val walkieGroupId = stringPreferencesKey("walkie_group_id")
        val walkieGroupToken = stringPreferencesKey("walkie_group_token")
        val walkieRelayEnabled = booleanPreferencesKey("walkie_relay_enabled")
        val walkieShareLocation = booleanPreferencesKey("walkie_share_location")
        val walkieRelayServerUrl = stringPreferencesKey("walkie_relay_server_url")
        val walkieCameraRotation = intPreferencesKey("walkie_camera_rotation")
        val walkieCameraMirror = booleanPreferencesKey("walkie_camera_mirror")
    }

    val settings: Flow<AiSettings> = context.dataStore.data.map { p ->
        val defaults = AiSettings()
        AiSettings(
            presetId = p[Keys.preset] ?: defaults.presetId,
            baseUrl = p[Keys.baseUrl] ?: defaults.baseUrl,
            apiKey = p[Keys.apiKey] ?: "",
            model = p[Keys.model] ?: defaults.model,
            thinking = p[Keys.thinking] ?: false,
            searchEnabled = p[Keys.search] ?: defaults.searchEnabled,
            safetyCheckEnabled = p[Keys.safetyCheck] ?: true,
            answerStyle = p[Keys.answerStyle] ?: defaults.answerStyle,
            themeMode = p[Keys.themeMode] ?: defaults.themeMode,
            amapKey = p[Keys.amapKey] ?: "",
            asrKey = p[Keys.asrKey] ?: "",
            mapMirrorUrl = p[Keys.mapMirrorUrl] ?: "",
            deviceName = p[Keys.deviceName] ?: "",
            dialectMode = p[Keys.dialectMode] ?: false,
            asrAutoSendSeconds = p[Keys.asrAutoSendSeconds] ?: defaults.asrAutoSendSeconds,
            largeTextMode = p[Keys.largeTextMode] ?: false,
            sparkMode = p[Keys.sparkMode] ?: false,
            homeAddress = p[Keys.homeAddress] ?: "",
            autoSpeak = p[Keys.autoSpeak] ?: false,
            keepAliveEnabled = p[Keys.keepAliveEnabled] ?: false,
            bootStartEnabled = p[Keys.bootStartEnabled] ?: false,
            robotEnabled = p[Keys.robotEnabled] ?: false,
            robotHost = p[Keys.robotHost] ?: "",
            screenOrientation = p[Keys.screenOrientation] ?: DeviceProfile.defaultOrientation,
            ttsReuseSocket = p[Keys.ttsReuseSocket] ?: true,
            proactiveReminders = p[Keys.proactiveReminders] ?: true,
            voiceBargeIn = p[Keys.voiceBargeIn] ?: 1,
            wakeWordEnabled = p[Keys.wakeWordEnabled] ?: true,
            largeTextFontScale = p[Keys.largeTextFontScale] ?: 1.0f,
            sparkFontScale = p[Keys.sparkFontScale] ?: 1.0f,
            sparkScreenOffSec = p[Keys.sparkScreenOffSec] ?: 30,
            savedProviders = p[Keys.savedProviders]?.let { s ->
                runCatching { providerJson.decodeFromString<Map<String, ProviderCredentials>>(s) }
                    .getOrDefault(emptyMap())
            } ?: emptyMap(),
            duplexApiKey = p[Keys.duplexApiKey] ?: "",
            duplexVoice = p[Keys.duplexVoice] ?: defaults.duplexVoice,
            duplexDialect = p[Keys.duplexDialect] ?: defaults.duplexDialect,
            duplexMusic = p[Keys.duplexMusic] ?: defaults.duplexMusic,
            duplexMaxCallMin = p[Keys.duplexMaxCallMin] ?: defaults.duplexMaxCallMin,
            duplexIdleHangupSec = p[Keys.duplexIdleHangupSec] ?: defaults.duplexIdleHangupSec,
            wakeAction = p[Keys.wakeAction] ?: defaults.wakeAction,
            reasoningEffort = p[Keys.reasoningEffort] ?: "high",
            // 地址列表：新格式优先；旧版只有一个 homeAddress 时迁移成「家」一条，不丢老用户数据
            savedAddresses = p[Keys.savedAddresses]?.let { s ->
                runCatching { providerJson.decodeFromString<List<SavedAddress>>(s) }.getOrDefault(emptyList())
            } ?: p[Keys.homeAddress]?.takeIf { it.isNotBlank() }
                ?.let { listOf(SavedAddress("家", it)) } ?: emptyList(),
            voiceAsrModel = p[Keys.voiceAsrModel] ?: "",
            voiceLlmModel = p[Keys.voiceLlmModel] ?: "",
            voiceTtsModel = p[Keys.voiceTtsModel] ?: "",
            asrAutoSendEnabled = p[Keys.asrAutoSendEnabled] ?: false,
            callEngine = p[Keys.callEngine] ?: "doubao",
            callSpeakerphone = p[Keys.callSpeakerphone] ?: defaults.callSpeakerphone,
            callAsrModel = p[Keys.callAsrModel] ?: "",
            callLlmModel = p[Keys.callLlmModel] ?: "",
            callTtsModel = p[Keys.callTtsModel] ?: "",
            timeAutoSync = p[Keys.timeAutoSync] ?: defaults.timeAutoSync,
            timeZoneMode = p[Keys.timeZoneMode] ?: defaults.timeZoneMode,
            timeSyncIntervalMin = p[Keys.timeSyncIntervalMin] ?: defaults.timeSyncIntervalMin,
            kidLearningEnabled = p[Keys.kidLearningEnabled] ?: defaults.kidLearningEnabled,
            kidQuizEvery = p[Keys.kidQuizEvery] ?: defaults.kidQuizEvery,
            kidAgeStage = p[Keys.kidAgeStage] ?: defaults.kidAgeStage,
            kidSubjects = p[Keys.kidSubjects]?.ifEmpty { defaults.kidSubjects } ?: defaults.kidSubjects,
            kidCustomTopic = p[Keys.kidCustomTopic] ?: defaults.kidCustomTopic,
            kidHelpEnabled = p[Keys.kidHelpEnabled] ?: defaults.kidHelpEnabled,
            updateSource = p[Keys.updateSource] ?: defaults.updateSource,
            speakerIdEnabled = p[Keys.speakerIdEnabled] ?: defaults.speakerIdEnabled,
            aecMode = p[Keys.aecMode] ?: defaults.aecMode,
            webConfigPassword = p[Keys.webConfigPassword] ?: "",
            companionMode = p[Keys.companionMode] ?: defaults.companionMode,
            fitnessLevel = p[Keys.fitnessLevel] ?: defaults.fitnessLevel,
            explorationLevel = p[Keys.explorationLevel] ?: defaults.explorationLevel,
            flywheelEnabled = p[Keys.flywheelEnabled] ?: defaults.flywheelEnabled,
            walkieNodeId = p[Keys.walkieNodeId] ?: "",
            walkieName = p[Keys.walkieName] ?: "",
            walkieNumber = p[Keys.walkieNumber] ?: defaults.walkieNumber,
            walkieGroupId = p[Keys.walkieGroupId] ?: "",
            walkieGroupToken = p[Keys.walkieGroupToken] ?: "",
            walkieRelayEnabled = p[Keys.walkieRelayEnabled] ?: defaults.walkieRelayEnabled,
            walkieShareLocation = p[Keys.walkieShareLocation] ?: defaults.walkieShareLocation,
            walkieRelayServerUrl = p[Keys.walkieRelayServerUrl] ?: "",
            walkieCameraRotation = p[Keys.walkieCameraRotation] ?: defaults.walkieCameraRotation,
            walkieCameraMirror = p[Keys.walkieCameraMirror] ?: defaults.walkieCameraMirror,
        )
    }

    suspend fun save(settings: AiSettings) {
        context.dataStore.edit { p ->
            p[Keys.preset] = settings.presetId
            p[Keys.baseUrl] = settings.baseUrl
            p[Keys.apiKey] = settings.apiKey
            p[Keys.model] = settings.model
            p[Keys.thinking] = settings.thinking
            p[Keys.search] = settings.searchEnabled
            p[Keys.safetyCheck] = settings.safetyCheckEnabled
            p[Keys.answerStyle] = settings.answerStyle
            p[Keys.themeMode] = settings.themeMode
            p[Keys.amapKey] = settings.amapKey
            p[Keys.asrKey] = settings.asrKey
            p[Keys.mapMirrorUrl] = settings.mapMirrorUrl
            p[Keys.deviceName] = settings.deviceName
            p[Keys.dialectMode] = settings.dialectMode
            p[Keys.asrAutoSendSeconds] = settings.asrAutoSendSeconds
            p[Keys.largeTextMode] = settings.largeTextMode
            p[Keys.sparkMode] = settings.sparkMode
            p[Keys.homeAddress] = settings.homeAddress
            p[Keys.autoSpeak] = settings.autoSpeak
            p[Keys.keepAliveEnabled] = settings.keepAliveEnabled
            p[Keys.bootStartEnabled] = settings.bootStartEnabled
            p[Keys.robotEnabled] = settings.robotEnabled
            p[Keys.robotHost] = settings.robotHost
            p[Keys.screenOrientation] = settings.screenOrientation
            p[Keys.ttsReuseSocket] = settings.ttsReuseSocket
            p[Keys.proactiveReminders] = settings.proactiveReminders
            p[Keys.voiceBargeIn] = settings.voiceBargeIn
            p[Keys.wakeWordEnabled] = settings.wakeWordEnabled
            p[Keys.largeTextFontScale] = settings.largeTextFontScale
            p[Keys.sparkFontScale] = settings.sparkFontScale
            p[Keys.sparkScreenOffSec] = settings.sparkScreenOffSec
            p[Keys.savedProviders] = providerJson.encodeToString(settings.savedProviders)
            p[Keys.duplexApiKey] = settings.duplexApiKey
            p[Keys.duplexVoice] = settings.duplexVoice
            p[Keys.duplexDialect] = settings.duplexDialect
            p[Keys.duplexMusic] = settings.duplexMusic
            p[Keys.duplexMaxCallMin] = settings.duplexMaxCallMin
            p[Keys.duplexIdleHangupSec] = settings.duplexIdleHangupSec
            p[Keys.wakeAction] = settings.wakeAction
            p[Keys.reasoningEffort] = settings.reasoningEffort
            p[Keys.savedAddresses] = providerJson.encodeToString(settings.savedAddresses)
            // 兼容旧字段：把列表里「家」的地址同步回 homeAddress，老代码（AppTools/ChatViewModel）仍可读
            p[Keys.homeAddress] = settings.savedAddresses.firstOrNull { it.label == "家" }?.address
                ?: settings.savedAddresses.firstOrNull()?.address ?: ""
            p[Keys.voiceAsrModel] = settings.voiceAsrModel
            p[Keys.voiceLlmModel] = settings.voiceLlmModel
            p[Keys.voiceTtsModel] = settings.voiceTtsModel
            p[Keys.asrAutoSendEnabled] = settings.asrAutoSendEnabled
            p[Keys.callEngine] = settings.callEngine
            p[Keys.callSpeakerphone] = settings.callSpeakerphone
            p[Keys.callAsrModel] = settings.callAsrModel
            p[Keys.callLlmModel] = settings.callLlmModel
            p[Keys.callTtsModel] = settings.callTtsModel
            p[Keys.timeAutoSync] = settings.timeAutoSync
            p[Keys.timeZoneMode] = settings.timeZoneMode
            p[Keys.timeSyncIntervalMin] = settings.timeSyncIntervalMin
            p[Keys.kidLearningEnabled] = settings.kidLearningEnabled
            p[Keys.kidQuizEvery] = settings.kidQuizEvery
            p[Keys.kidAgeStage] = settings.kidAgeStage
            p[Keys.kidSubjects] = settings.kidSubjects
            p[Keys.kidCustomTopic] = settings.kidCustomTopic
            p[Keys.kidHelpEnabled] = settings.kidHelpEnabled
            p[Keys.updateSource] = settings.updateSource
            p[Keys.speakerIdEnabled] = settings.speakerIdEnabled
            p[Keys.aecMode] = settings.aecMode
            p[Keys.webConfigPassword] = settings.webConfigPassword
            p[Keys.companionMode] = settings.companionMode
            p[Keys.fitnessLevel] = settings.fitnessLevel
            p[Keys.explorationLevel] = settings.explorationLevel
            p[Keys.flywheelEnabled] = settings.flywheelEnabled
            p[Keys.walkieNodeId] = settings.walkieNodeId
            p[Keys.walkieName] = settings.walkieName
            p[Keys.walkieNumber] = settings.walkieNumber
            p[Keys.walkieGroupId] = settings.walkieGroupId
            p[Keys.walkieGroupToken] = settings.walkieGroupToken
            p[Keys.walkieRelayEnabled] = settings.walkieRelayEnabled
            p[Keys.walkieShareLocation] = settings.walkieShareLocation
            p[Keys.walkieRelayServerUrl] = settings.walkieRelayServerUrl
            p[Keys.walkieCameraRotation] = settings.walkieCameraRotation
            p[Keys.walkieCameraMirror] = settings.walkieCameraMirror
        }
        // 仅在配置含真实有效内容时滚动备份（严禁用空默认配置覆盖本地备份）
        if (hasMeaningfulConfig(settings)) {
            writeBackupAtomic(settings)
        }
        // 时间与回声策略即时生效：不要让校时/音频等下一轮读取设置
        TimeSync.applySettings(settings)
        com.lvyoubao.app.data.duplex.AecManager.setMode(settings.aecMode)
    }

    /**
     * 原子局部更新 Wi-Fi 对讲机独立字段：
     * 直接在 DataStore.edit 中只写入 walkie_* 键，绝不触碰任何 API Key、地址或模式开关。
     */
    suspend fun updateWalkie(
        nodeId: String? = null,
        name: String? = null,
        number: Int? = null,
        groupId: String? = null,
        groupToken: String? = null,
        relayEnabled: Boolean? = null,
        shareLocation: Boolean? = null,
        relayServerUrl: String? = null,
        cameraRotation: Int? = null,
        cameraMirror: Boolean? = null,
    ) {
        context.dataStore.edit { p ->
            nodeId?.let { p[Keys.walkieNodeId] = it }
            name?.let { p[Keys.walkieName] = it }
            number?.let { p[Keys.walkieNumber] = it.coerceIn(1, 999) }
            groupId?.let { p[Keys.walkieGroupId] = it }
            groupToken?.let { p[Keys.walkieGroupToken] = it }
            relayEnabled?.let { p[Keys.walkieRelayEnabled] = it }
            shareLocation?.let { p[Keys.walkieShareLocation] = it }
            relayServerUrl?.let { p[Keys.walkieRelayServerUrl] = it.trim() }
            cameraRotation?.let { p[Keys.walkieCameraRotation] = ((it % 360) + 360) % 360 }
            cameraMirror?.let { p[Keys.walkieCameraMirror] = it }
        }
    }

    // ==================== 本地自动备份与一键恢复（双份滚动备份） ====================

    private val backupDir: java.io.File
        get() = java.io.File(context.filesDir, "backups").apply { mkdirs() }
    private val backupFile: java.io.File
        get() = java.io.File(backupDir, "settings_backup.json")
    private val backupPrevFile: java.io.File
        get() = java.io.File(backupDir, "settings_backup_prev.json")

    private fun writeBackupAtomic(settings: AiSettings) {
        runCatching {
            val encoded = providerJson.encodeToString(settings)
            val tmp = java.io.File(backupDir, "settings_backup.json.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (backupFile.exists()) {
                runCatching {
                    backupFile.copyTo(backupPrevFile, overwrite = true)
                }
            }
            if (!tmp.renameTo(backupFile)) {
                backupFile.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    /** 若已有有效配置但尚无备份，启动时静默补建一份本地自动备份 */
    suspend fun ensureBackupExists(current: AiSettings) {
        if (!backupFile.exists() && hasMeaningfulConfig(current)) {
            writeBackupAtomic(current)
        }
    }

    /** 读取最近一份可用的本地自动备份摘要（无备份返回 null） */
    fun backupSummary(): String? {
        val target = listOf(backupFile, backupPrevFile).firstOrNull { it.exists() && it.length() > 2 }
            ?: return null
        val decoded = runCatching {
            providerJson.decodeFromString<AiSettings>(target.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        val timeStr = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date(target.lastModified()))
        val keyCount = countConfiguredKeys(decoded)
        return "最近备份：$timeStr（含 $keyCount 项密钥/地址）"
    }

    /** 从本地自动备份恢复配置（主备份损坏则自动回退上一份备份） */
    suspend fun restoreFromBackup(): Result<AiSettings> {
        val candidates = listOf(backupFile, backupPrevFile).filter { it.exists() && it.length() > 2 }
        if (candidates.isEmpty()) {
            return Result.failure(IllegalStateException("本机暂无可用的配置自动备份"))
        }
        for (file in candidates) {
            val parsed = runCatching {
                providerJson.decodeFromString<AiSettings>(file.readText(Charsets.UTF_8))
            }.getOrNull()
            if (parsed != null && hasMeaningfulConfig(parsed)) {
                save(parsed)
                return Result.success(parsed)
            }
        }
        return Result.failure(IllegalStateException("本地自动备份已损坏或为空，无法恢复"))
    }

    companion object {
        /** 判断配置是否含用户真实的密钥、服务商存档、常用地址或非默认模式（避免空默认覆盖备份） */
        fun hasMeaningfulConfig(s: AiSettings): Boolean =
            s.apiKey.isNotBlank() ||
                s.amapKey.isNotBlank() ||
                s.asrKey.isNotBlank() ||
                s.duplexApiKey.isNotBlank() ||
                s.savedProviders.any { it.value.apiKey.isNotBlank() } ||
                s.savedAddresses.isNotEmpty() ||
                s.homeAddress.isNotBlank()

        fun countConfiguredKeys(s: AiSettings): Int {
            var n = 0
            if (s.apiKey.isNotBlank()) n++
            if (s.amapKey.isNotBlank()) n++
            if (s.asrKey.isNotBlank()) n++
            if (s.duplexApiKey.isNotBlank()) n++
            if (s.savedAddresses.isNotEmpty() || s.homeAddress.isNotBlank()) n++
            return n
        }
    }

    // 会话相关偏好挂在同一个仓库门面下，避免多个 DataStore 实例
    private val currentSessionKey = stringPreferencesKey("current_session_id")

    val currentSessionId: Flow<String?> = context.sessionDataStore.data.map { it[currentSessionKey] }

    suspend fun setCurrentSession(id: String) {
        context.sessionDataStore.edit { it[currentSessionKey] = id }
    }

    suspend fun clearCurrentSessionIf(id: String) {
        context.sessionDataStore.edit { prefs ->
            if (prefs[currentSessionKey] == id) prefs.remove(currentSessionKey)
        }
    }
}
