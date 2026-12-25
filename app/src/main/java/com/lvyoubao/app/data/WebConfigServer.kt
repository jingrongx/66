package com.lvyoubao.app.data

import android.content.Context
import android.os.Build
import android.util.Base64
import com.lvyoubao.app.KeepAliveService
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.duplex.AecManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.net.URLDecoder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Serializable
data class WebConfigPresetInfo(
    val id: String,
    val label: String,
    val baseUrl: String,
    val defaultModel: String,
    val supportsThinkingToggle: Boolean,
    val apiKeyUrl: String,
)

@Serializable
data class WebConfigDeviceInfo(
    val deviceModel: String,
    val androidRelease: String,
    val lanIp: String,
    val isZhuoyi: Boolean,
    val isLandscapeRobot: Boolean,
    val hwAecDeclared: Boolean,
    val hwAecUnreliable: Boolean,
    val speexNativeReady: Boolean,
    val aecSummary: String,
    val voiceprintCount: Int,
)

@Serializable
data class WebConfigFields(
    val presetId: String = ProviderPresets.first().id,
    val baseUrl: String = ProviderPresets.first().baseUrl,
    val apiKey: String = "",
    val model: String = ProviderPresets.first().defaultModel,
    val thinking: Boolean = false,
    val reasoningEffort: String = "high",
    val searchEnabled: Boolean = true,
    val safetyCheckEnabled: Boolean = true,
    val answerStyle: String = "concise",
    val themeMode: String = "system",
    val amapKey: String = "",
    val asrKey: String = "",
    val mapMirrorUrl: String = "",
    val deviceName: String = "",
    val dialectMode: Boolean = false,
    val asrAutoSendEnabled: Boolean = false,
    val asrAutoSendSeconds: Int = -1,
    val largeTextMode: Boolean = false,
    val largeTextFontScale: Float = 1.0f,
    val sparkMode: Boolean = false,
    val sparkFontScale: Float = 1.0f,
    val sparkScreenOffSec: Int = 30,
    val homeAddress: String = "",
    val autoSpeak: Boolean = false,
    val keepAliveEnabled: Boolean = false,
    val bootStartEnabled: Boolean = false,
    val robotEnabled: Boolean = false,
    val robotHost: String = "",
    val proactiveReminders: Boolean = true,
    val voiceBargeIn: Int = 1,
    val screenOrientation: String = DeviceProfile.defaultOrientation,
    val ttsReuseSocket: Boolean = true,
    val wakeWordEnabled: Boolean = true,
    val wakeAction: String = "chat",
    val savedProviders: Map<String, ProviderCredentials> = emptyMap(),
    val duplexApiKey: String = "",
    val duplexVoice: String = "zh_female_vv_jupiter_bigtts",
    val duplexDialect: String = "",
    val duplexMusic: Boolean = false,
    val duplexMaxCallMin: Int = 0,
    val duplexIdleHangupSec: Int = 0,
    val savedAddresses: List<SavedAddress> = emptyList(),
    val voiceAsrModel: String = "",
    val voiceLlmModel: String = "",
    val voiceTtsModel: String = "",
    val callEngine: String = "doubao",
    val callSpeakerphone: Boolean = true,
    val callAsrModel: String = "",
    val callLlmModel: String = "",
    val callTtsModel: String = "",
    val timeAutoSync: Boolean = true,
    val timeZoneMode: String = "auto",
    val timeSyncIntervalMin: Int = 10,
    val kidLearningEnabled: Boolean = false,
    val kidQuizEvery: Int = 3,
    val kidAgeStage: String = "preschool",
    val kidSubjects: List<String> = listOf("语文", "数学", "英语"),
    val kidCustomTopic: String = "",
    val kidHelpEnabled: Boolean = true,
    val updateSource: String = "gitee",
    val speakerIdEnabled: Boolean = false,
    val aecMode: String = "auto",
    val walkieName: String = "",
    val walkieNumber: Int = 1,
    val walkieGroupId: String = "",
    val walkieGroupToken: String = "",
    val walkieRelayEnabled: Boolean = true,
    val walkieShareLocation: Boolean = true,
    val walkieRelayServerUrl: String = "",
) {
    companion object {
        fun fromSettings(s: AiSettings): WebConfigFields {
            // 确保当前主服务商在 savedProviders 视图中也同步最新 URL/Key/Model，方便网页端 8 家 tab 一致读写
            val syncedProviders = s.savedProviders.toMutableMap().apply {
                if (s.presetId in listOf("deepseek", "doubao", "zhipu", "moonshot", "qwen", "custom")) {
                    put(
                        s.presetId,
                        ProviderCredentials(baseUrl = s.baseUrl, apiKey = s.apiKey, model = s.model),
                    )
                }
            }
            return WebConfigFields(
                presetId = s.presetId,
                baseUrl = s.baseUrl,
                apiKey = s.apiKey,
                model = s.model,
                thinking = s.thinking,
                reasoningEffort = s.reasoningEffort,
                searchEnabled = s.searchEnabled,
                safetyCheckEnabled = s.safetyCheckEnabled,
                answerStyle = s.answerStyle,
                themeMode = s.themeMode,
                amapKey = s.amapKey,
                asrKey = s.asrKey,
                mapMirrorUrl = s.mapMirrorUrl,
                deviceName = s.deviceName,
                dialectMode = s.dialectMode,
                asrAutoSendEnabled = s.asrAutoSendEnabled,
                asrAutoSendSeconds = s.asrAutoSendSeconds,
                largeTextMode = s.largeTextMode,
                largeTextFontScale = s.largeTextFontScale,
                sparkMode = s.sparkMode,
                sparkFontScale = s.sparkFontScale,
                sparkScreenOffSec = s.sparkScreenOffSec,
                homeAddress = s.homeAddress,
                autoSpeak = s.autoSpeak,
                keepAliveEnabled = s.keepAliveEnabled,
                bootStartEnabled = s.bootStartEnabled,
                robotEnabled = s.robotEnabled,
                robotHost = s.robotHost,
                proactiveReminders = s.proactiveReminders,
                voiceBargeIn = s.voiceBargeIn,
                screenOrientation = s.screenOrientation,
                ttsReuseSocket = s.ttsReuseSocket,
                wakeWordEnabled = s.wakeWordEnabled,
                wakeAction = s.wakeAction,
                savedProviders = syncedProviders,
                duplexApiKey = s.duplexApiKey,
                duplexVoice = s.duplexVoice,
                duplexDialect = s.duplexDialect,
                duplexMusic = s.duplexMusic,
                duplexMaxCallMin = s.duplexMaxCallMin,
                duplexIdleHangupSec = s.duplexIdleHangupSec,
                savedAddresses = s.savedAddresses,
                voiceAsrModel = s.voiceAsrModel,
                voiceLlmModel = s.voiceLlmModel,
                voiceTtsModel = s.voiceTtsModel,
                callEngine = s.callEngine,
                callSpeakerphone = s.callSpeakerphone,
                callAsrModel = s.callAsrModel,
                callLlmModel = s.callLlmModel,
                callTtsModel = s.callTtsModel,
                timeAutoSync = s.timeAutoSync,
                timeZoneMode = s.timeZoneMode,
                timeSyncIntervalMin = s.timeSyncIntervalMin,
                kidLearningEnabled = s.kidLearningEnabled,
                kidQuizEvery = s.kidQuizEvery,
                kidAgeStage = s.kidAgeStage,
                kidSubjects = s.kidSubjects.toList(),
                kidCustomTopic = s.kidCustomTopic,
                kidHelpEnabled = s.kidHelpEnabled,
                updateSource = s.updateSource,
                speakerIdEnabled = s.speakerIdEnabled,
                aecMode = s.aecMode,
                walkieName = s.walkieName,
                walkieNumber = s.walkieNumber,
                walkieGroupId = s.walkieGroupId,
                walkieGroupToken = s.walkieGroupToken,
                walkieRelayEnabled = s.walkieRelayEnabled,
                walkieShareLocation = s.walkieShareLocation,
                walkieRelayServerUrl = s.walkieRelayServerUrl,
            )
        }
    }
}

@Serializable
data class WebConfigSnapshot(
    val ok: Boolean = true,
    val settings: WebConfigFields,
    val device: WebConfigDeviceInfo,
    val presets: List<WebConfigPresetInfo>,
)

@Serializable
data class WebTestProviderReq(
    val presetId: String = "",
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
)

@Serializable
data class WebTestAmapReq(val amapKey: String = "")

@Serializable
data class WebTestRobotReq(val robotHost: String = "")

@Serializable
data class WebAuthReq(val token: String = "")

@Serializable
data class WebPasswordReq(val password: String = "")

@Serializable
data class WebApiResult(
    val ok: Boolean,
    val message: String = "",
    val models: List<String> = emptyList(),
    /** 通用数据载荷（会话列表/详情、记忆列表等），各接口按约定结构读取 */
    val data: kotlinx.serialization.json.JsonElement? = null,
)

// ---------------- 网页端：历史对话与记忆管理 DTO ----------------

@Serializable
data class WebMessageInfo(
    val ts: Long,
    val role: String,
    val text: String,
    val speakerName: String = "",
    val hadImage: Boolean = false,
    val ownerId: String = "",
    val ownerName: String = "",
)

@Serializable
data class WebSessionInfo(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val messageCount: Int,
    val lastText: String = "",
    val summaryText: String = "",
    val ownerId: String = "",
    val ownerName: String = "",
)

@Serializable
data class WebSessionDetail(
    val id: String,
    val title: String,
    val messages: List<WebMessageInfo>,
    val summaryText: String = "",
    val ownerId: String = "",
    val ownerName: String = "",
)

@Serializable
data class WebMemoryInfo(
    val ts: Long,
    val kind: String,
    val title: String,
    val detail: String,
    val source: String = "",
    val ownerId: String = "",
    val ownerName: String = "",
)

@Serializable
data class WebRelationInfo(
    val name: String,
    val relation: String,
    val note: String = "",
)

@Serializable
data class WebVoiceprintInfo(
    val id: String,
    val name: String,
    val realName: String = "",
    val birthDate: String = "",
    val gender: String = "",
    val personaNote: String = "",
    val sampleCount: Int = 0,
    val relations: List<WebRelationInfo> = emptyList(),
    val isOwner: Boolean = false,
)

@Serializable
data class WebVoiceprintStatus(
    val engineState: String = "",
    val detail: String = "",
    val profiles: List<WebVoiceprintInfo> = emptyList(),
    val liveSpeaker: String = "",
    val ownerName: String = "机主",
    val ownerProfileId: String = "",
)

/**
 * 局部/全量安全合并：仅覆盖请求 JSON 对象中实际存在的字段。
 * 既支持网页端一次性全量提交（允许将字符串清空、将地址列表删空），
 * 也支持仅修改单个字段的局部补丁而不误伤其他未传字段。
 */
object WebConfigCodec {

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun applyPatch(current: AiSettings, obj: JsonObject): AiSettings {
        fun str(k: String, fallback: String): String =
            if (k in obj) obj[k]?.jsonPrimitive?.content ?: "" else fallback

        fun bool(k: String, fallback: Boolean): Boolean =
            if (k in obj) obj[k]?.jsonPrimitive?.booleanOrNull ?: fallback else fallback

        fun int(k: String, fallback: Int): Int =
            if (k in obj) obj[k]?.jsonPrimitive?.intOrNull ?: fallback else fallback

        fun float(k: String, fallback: Float): Float =
            if (k in obj) obj[k]?.jsonPrimitive?.floatOrNull ?: fallback else fallback

        val newSavedProviders = if ("savedProviders" in obj) {
            runCatching {
                json.decodeFromJsonElement<Map<String, ProviderCredentials>>(obj["savedProviders"]!!)
            }.getOrDefault(current.savedProviders)
        } else {
            current.savedProviders
        }

        val newAddresses = if ("savedAddresses" in obj) {
            runCatching {
                json.decodeFromJsonElement<List<SavedAddress>>(obj["savedAddresses"]!!)
                    .filter { it.label.isNotBlank() || it.address.isNotBlank() }
                    .take(12)
            }.getOrDefault(current.savedAddresses)
        } else {
            current.savedAddresses
        }

        val newSubjects = if ("kidSubjects" in obj) {
            runCatching {
                obj["kidSubjects"]!!.jsonArray.mapNotNull { it.jsonPrimitive.content.takeIf { s -> s.isNotBlank() } }
                    .toSet()
                    .ifEmpty { setOf("语文") }
            }.getOrDefault(current.kidSubjects)
        } else {
            current.kidSubjects
        }

        val nextPreset = str("presetId", current.presetId)
        val rawBase = str("baseUrl", current.baseUrl)
        val rawKey = str("apiKey", current.apiKey)
        val rawModel = str("model", current.model)

        // 若当前主服务商在 savedProviders 里同时被提交，让两者保持同步
        val activeCred = newSavedProviders[nextPreset]
        val finalBase = if ("baseUrl" in obj) rawBase else (activeCred?.baseUrl ?: rawBase)
        val finalKey = if ("apiKey" in obj) rawKey else (activeCred?.apiKey ?: rawKey)
        val finalModel = if ("model" in obj) rawModel else (activeCred?.model?.ifBlank { rawModel } ?: rawModel)

        val finalProviders = newSavedProviders.toMutableMap().apply {
            if (nextPreset in listOf("deepseek", "doubao", "zhipu", "moonshot", "qwen", "custom")) {
                put(nextPreset, ProviderCredentials(baseUrl = finalBase, apiKey = finalKey, model = finalModel))
            }
        }

        val newLargeMode = bool("largeTextMode", current.largeTextMode)
        var newSparkMode = bool("sparkMode", current.sparkMode)
        if ("largeTextMode" in obj && newLargeMode && !("sparkMode" in obj)) {
            newSparkMode = false
        }
        val finalLargeMode = if ("sparkMode" in obj && newSparkMode) false else newLargeMode

        val newHomeAddress = if ("savedAddresses" in obj) {
            newAddresses.firstOrNull { it.label == "家" }?.address
                ?: newAddresses.firstOrNull()?.address
                ?: ""
        } else {
            str("homeAddress", current.homeAddress)
        }

        val rawVoiceAsr = str("voiceAsrModel", current.voiceAsrModel)
        val newDialect = if ("dialectMode" in obj) {
            bool("dialectMode", current.dialectMode)
        } else if ("voiceAsrModel" in obj) {
            rawVoiceAsr == "telespeech"
        } else {
            current.dialectMode
        }

        return current.copy(
            presetId = nextPreset,
            baseUrl = finalBase.trim(),
            apiKey = finalKey.trim(),
            model = finalModel.trim(),
            thinking = bool("thinking", current.thinking),
            reasoningEffort = str("reasoningEffort", current.reasoningEffort).let {
                if (it in listOf("low", "high", "max")) it else "high"
            },
            searchEnabled = bool("searchEnabled", current.searchEnabled),
            safetyCheckEnabled = bool("safetyCheckEnabled", current.safetyCheckEnabled),
            answerStyle = str("answerStyle", current.answerStyle).let {
                if (it in listOf("concise", "medium", "detailed")) it else "concise"
            },
            themeMode = str("themeMode", current.themeMode).let {
                if (it in listOf("system", "light", "dark")) it else "system"
            },
            amapKey = str("amapKey", current.amapKey).trim(),
            asrKey = str("asrKey", current.asrKey).trim(),
            mapMirrorUrl = str("mapMirrorUrl", current.mapMirrorUrl).trim(),
            deviceName = str("deviceName", current.deviceName).trim(),
            dialectMode = newDialect,
            asrAutoSendEnabled = bool("asrAutoSendEnabled", current.asrAutoSendEnabled),
            asrAutoSendSeconds = int("asrAutoSendSeconds", current.asrAutoSendSeconds),
            largeTextMode = finalLargeMode,
            largeTextFontScale = float("largeTextFontScale", current.largeTextFontScale).coerceIn(0.85f, 3.0f),
            sparkMode = newSparkMode,
            sparkFontScale = float("sparkFontScale", current.sparkFontScale).coerceIn(0.85f, 3.0f),
            sparkScreenOffSec = int("sparkScreenOffSec", current.sparkScreenOffSec).coerceIn(0, 3600),
            homeAddress = newHomeAddress.trim(),
            autoSpeak = bool("autoSpeak", current.autoSpeak),
            keepAliveEnabled = bool("keepAliveEnabled", current.keepAliveEnabled),
            bootStartEnabled = bool("bootStartEnabled", current.bootStartEnabled),
            robotEnabled = bool("robotEnabled", current.robotEnabled),
            robotHost = str("robotHost", current.robotHost).trim(),
            proactiveReminders = bool("proactiveReminders", current.proactiveReminders),
            voiceBargeIn = int("voiceBargeIn", current.voiceBargeIn).coerceIn(0, 2),
            screenOrientation = str("screenOrientation", current.screenOrientation).let {
                if (it in listOf("auto", "landscape", "portrait")) it else DeviceProfile.defaultOrientation
            },
            ttsReuseSocket = bool("ttsReuseSocket", current.ttsReuseSocket),
            wakeWordEnabled = bool("wakeWordEnabled", current.wakeWordEnabled),
            wakeAction = str("wakeAction", current.wakeAction).let {
                if (it in listOf("chat", "call")) it else "chat"
            },
            savedProviders = finalProviders,
            duplexApiKey = str("duplexApiKey", current.duplexApiKey).trim(),
            duplexVoice = str("duplexVoice", current.duplexVoice).ifBlank { "zh_female_vv_jupiter_bigtts" },
            duplexDialect = str("duplexDialect", current.duplexDialect),
            duplexMusic = bool("duplexMusic", current.duplexMusic),
            duplexMaxCallMin = int("duplexMaxCallMin", current.duplexMaxCallMin).coerceIn(0, 120),
            duplexIdleHangupSec = int("duplexIdleHangupSec", current.duplexIdleHangupSec).coerceIn(0, 1200),
            savedAddresses = newAddresses,
            voiceAsrModel = rawVoiceAsr,
            voiceLlmModel = str("voiceLlmModel", current.voiceLlmModel),
            voiceTtsModel = str("voiceTtsModel", current.voiceTtsModel),
            callEngine = str("callEngine", current.callEngine).let {
                if (it in listOf("doubao", "classic")) it else "doubao"
            },
            callSpeakerphone = bool("callSpeakerphone", current.callSpeakerphone),
            callAsrModel = str("callAsrModel", current.callAsrModel),
            callLlmModel = str("callLlmModel", current.callLlmModel),
            callTtsModel = str("callTtsModel", current.callTtsModel),
            timeAutoSync = bool("timeAutoSync", current.timeAutoSync),
            timeZoneMode = str("timeZoneMode", current.timeZoneMode).let {
                if (it in listOf("auto", "beijing", "local", "both")) it else "auto"
            },
            timeSyncIntervalMin = int("timeSyncIntervalMin", current.timeSyncIntervalMin).coerceIn(1, 720),
            kidLearningEnabled = bool("kidLearningEnabled", current.kidLearningEnabled),
            kidQuizEvery = int("kidQuizEvery", current.kidQuizEvery).coerceIn(1, 20),
            kidAgeStage = str("kidAgeStage", current.kidAgeStage).ifBlank { "preschool" },
            kidSubjects = newSubjects,
            kidCustomTopic = str("kidCustomTopic", current.kidCustomTopic).trim(),
            kidHelpEnabled = bool("kidHelpEnabled", current.kidHelpEnabled),
            updateSource = str("updateSource", current.updateSource).let {
                if (it in listOf("gitee", "github", "auto")) it else "gitee"
            },
            speakerIdEnabled = bool("speakerIdEnabled", current.speakerIdEnabled),
            aecMode = AecManager.normalizeMode(str("aecMode", current.aecMode)),
            walkieName = str("walkieName", current.walkieName).trim().take(12),
            walkieNumber = int("walkieNumber", current.walkieNumber).coerceIn(1, 999),
            walkieGroupId = str("walkieGroupId", current.walkieGroupId).trim(),
            walkieGroupToken = str("walkieGroupToken", current.walkieGroupToken).trim(),
            walkieRelayEnabled = bool("walkieRelayEnabled", current.walkieRelayEnabled),
            walkieShareLocation = bool("walkieShareLocation", current.walkieShareLocation),
            walkieRelayServerUrl = str("walkieRelayServerUrl", current.walkieRelayServerUrl).trim(),
        )
    }
}

/**
 * 嵌入式局域网 HTTP 网页配置服务（纯 Socket 实现，零外部 Web 框架依赖，支持 JVM 单测）。
 */
class WebConfigServer(
    private val preferredPort: Int = DEFAULT_PORT,
    private val htmlProvider: () -> String,
    private val loadSnapshot: () -> WebConfigSnapshot,
    private val saveConfig: (patch: JsonObject, remoteIp: String) -> WebConfigSnapshot,
    private val testProvider: (WebTestProviderReq) -> WebApiResult = { WebApiResult(false, "未实现") },
    private val testAmap: (String) -> WebApiResult = { WebApiResult(false, "未实现") },
    private val testRobot: (String) -> WebApiResult = { WebApiResult(false, "未实现") },
    private val resetAecHealth: () -> WebConfigDeviceInfo,
    private val loadLogs: () -> List<String> = { emptyList() },
    private val ipResolver: () -> String? = { DeviceEnvTools.lanIpv4() },
    // ---- 历史对话/记忆/声纹管理（默认空实现，保持旧调用与单测无需改动） ----
    private val listSessions: (query: String) -> List<WebSessionInfo> = { emptyList() },
    private val getSession: (id: String) -> WebSessionDetail? = { null },
    private val deleteSessions: (ids: List<String>) -> Int = { 0 },
    private val deleteMessages: (sessionId: String, timestamps: List<Long>) -> Int = { _, _ -> 0 },
    private val summarizeSessions: (ids: List<String>) -> String = { "" },
    private val listMemories: (query: String) -> List<WebMemoryInfo> = { emptyList() },
    private val addMemory: (kind: String, title: String, detail: String, ownerId: String, ownerName: String) -> Boolean =
        { _, _, _, _, _ -> false },
    private val deleteMemories: (timestamps: List<Long>) -> Int = { 0 },
    private val voiceprintStatus: () -> WebVoiceprintStatus = { WebVoiceprintStatus() },
    private val voiceprintDownload: () -> String = { "未实现" },
    private val voiceprintRemoveModel: () -> String = { "未实现" },
    private val voiceprintUpdateProfile: (id: String, patch: JsonObject) -> String = { _, _ -> "未实现" },
    private val voiceprintEnrollWav: (name: String, wavBase64: String, note: String) -> String = { _, _, _ -> "未实现" },
    private val voiceprintMerge: (sourceId: String, targetId: String) -> String = { _, _ -> "未实现" },
    private val voiceprintDelete: (id: String) -> String = { "未实现" },
    private val voiceprintSetOwner: (id: String?, ownerName: String?) -> String = { _, _ -> "未实现" },
    // ---- 固定访问口令：读取已保存口令 / 持久化新口令 / 通知状态刷新（默认空实现，兼容旧调用与单测） ----
    private val loadStoredPassword: () -> String = { "" },
    private val savePassword: (String) -> Unit = {},
    private val onPasswordChanged: (String) -> Unit = {},
) {
    companion object {
        const val DEFAULT_PORT = 18686
        private const val TOKEN_CHARS = "23456789abcdefghjkmnpqrstuvwxyz"
        private const val COOKIE_NAME = "lyb_cfg_token"
        private const val MAX_BODY_BYTES = 512 * 1024
        const val PASSWORD_MIN_LEN = 4
        const val PASSWORD_MAX_LEN = 32

        internal fun generateToken(len: Int = 8): String {
            val rnd = SecureRandom()
            return buildString(len) {
                repeat(len) { append(TOKEN_CHARS[rnd.nextInt(TOKEN_CHARS.length)]) }
            }
        }

        /** 校验并规范化网页访问口令：trim 后 4~32 位，不允许含空白或控制字符；无效返回 null。 */
        internal fun normalizePassword(raw: String): String? {
            val p = raw.trim()
            if (p.length !in PASSWORD_MIN_LEN..PASSWORD_MAX_LEN) return null
            if (p.any { it.isWhitespace() || it.isISOControl() }) return null
            return p
        }
    }

    data class Endpoint(val host: String, val port: Int, val token: String, val url: String)

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    @Volatile
    private var running = false

    @Volatile
    var currentToken: String = ""
        private set

    fun start(): Endpoint? {
        stop()
        val ip = ipResolver() ?: return null
        val ss = try {
            ServerSocket(preferredPort, 16, InetAddress.getByName("0.0.0.0"))
        } catch (_: Exception) {
            try {
                ServerSocket(0, 16, InetAddress.getByName("0.0.0.0"))
            } catch (_: Exception) {
                return null
            }
        }
        // 已保存非空固定口令时沿用固定口令；默认空字符串则保持每次启动随机生成 8 位
        val storedPassword = runCatching { loadStoredPassword() }.getOrNull()
        val token = storedPassword?.let { normalizePassword(it) } ?: generateToken(8)
        currentToken = token
        serverSocket = ss
        running = true
        val pool = Executors.newFixedThreadPool(4)
        workerPool = pool
        acceptThread = Thread({
            while (running) {
                val client = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                pool.execute { handleClient(client) }
            }
        }, "web-config-accept").apply {
            isDaemon = true
            start()
        }
        val port = ss.localPort
        return Endpoint(ip, port, token, "http://$ip:$port/?t=${URLEncoder.encode(token, "UTF-8")}")
    }

    fun stop() {
        running = false
        currentToken = ""
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
        workerPool?.shutdownNow()
        workerPool = null
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 15_000
            client.use { s ->
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.US)
                val fullTarget = parts[1]
                val path = fullTarget.substringBefore('?')
                val query = fullTarget.substringAfter('?', "")

                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase(Locale.US)] =
                            line.substring(idx + 1).trim()
                    }
                }

                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val bodyBytes = if (contentLength > 0 && contentLength <= MAX_BODY_BYTES) {
                    val buf = ByteArray(contentLength)
                    var off = 0
                    while (off < contentLength) {
                        val n = input.read(buf, off, contentLength - off)
                        if (n < 0) break
                        off += n
                    }
                    if (off == contentLength) buf else buf.copyOf(off)
                } else ByteArray(0)
                val body = if (bodyBytes.isNotEmpty()) String(bodyBytes, Charsets.UTF_8) else ""
                val remoteIp = s.inetAddress?.hostAddress ?: "unknown"

                // 每次请求重新读取 currentToken：网页改口令后旧 token/cookie 立即失效，无需重启服务
                val token = currentToken
                val queryToken = parseQueryParam(query, "t")
                val headerToken = headers["x-config-token"]
                val cookieToken = parseCookie(headers["cookie"], COOKIE_NAME)
                // 网页端会 encodeURIComponent 后写入 X-Config-Token，这里兼容编码/明文两种写法
                fun matches(candidate: String?): Boolean =
                    candidate != null && token.isNotEmpty() &&
                        (candidate == token || urlDecode(candidate) == token)
                val authed = matches(queryToken) || matches(headerToken) || matches(cookieToken)

                when {
                    method == "GET" && (path == "/" || path == "/index.html") -> {
                        val extraHeaders = if (matches(queryToken)) {
                            listOf("Set-Cookie: $COOKIE_NAME=${encodeCookieValue(token)}; Path=/; HttpOnly; SameSite=Lax")
                        } else {
                            emptyList()
                        }
                        writeResponse(
                            s = s,
                            status = "200 OK",
                            contentType = "text/html; charset=utf-8",
                            body = htmlProvider().toByteArray(Charsets.UTF_8),
                            extraHeaders = extraHeaders,
                        )
                    }

                    method == "GET" && path == "/favicon.ico" -> {
                        writeResponse(s, "204 No Content", "text/plain", ByteArray(0))
                    }

                    method == "POST" && path == "/api/auth" -> {
                        val req = runCatching { WebConfigCodec.json.decodeFromString<WebAuthReq>(body) }.getOrNull()
                        if (req != null && token.isNotEmpty() && req.token.trim() == token) {
                            writeJson(
                                s = s,
                                status = "200 OK",
                                jsonText = """{"ok":true}""",
                                extraHeaders = listOf("Set-Cookie: $COOKIE_NAME=${encodeCookieValue(token)}; Path=/; HttpOnly; SameSite=Lax"),
                            )
                        } else {
                            writeJson(s, "401 Unauthorized", """{"ok":false,"error":"访问口令不正确"}""")
                        }
                    }

                    !authed -> {
                        writeJson(s, "401 Unauthorized", """{"ok":false,"error":"需要口令校验"}""")
                    }

                    method == "POST" && path == "/api/password" -> {
                        val req = runCatching { WebConfigCodec.json.decodeFromString<WebPasswordReq>(body) }.getOrNull()
                        val newPassword = req?.let { normalizePassword(it.password) }
                        if (newPassword == null) {
                            writeJson(
                                s, "400 Bad Request",
                                """{"ok":false,"error":"访问口令需为 4~32 位，且不能包含空白或控制字符"}""",
                            )
                        } else {
                            val saved = runCatching { savePassword(newPassword) }
                            if (saved.isFailure) {
                                writeJson(s, "500 Internal Server Error", """{"ok":false,"error":"保存访问口令失败，请重试"}""")
                            } else {
                                currentToken = newPassword
                                runCatching { onPasswordChanged(newPassword) }
                                writeJson(
                                    s = s,
                                    status = "200 OK",
                                    jsonText = """{"ok":true}""",
                                    extraHeaders = listOf("Set-Cookie: $COOKIE_NAME=${encodeCookieValue(newPassword)}; Path=/; HttpOnly; SameSite=Lax"),
                                )
                            }
                        }
                    }

                    path == "/api/password" -> {
                        writeJson(
                            s = s,
                            status = "405 Method Not Allowed",
                            jsonText = """{"ok":false,"error":"请使用 POST 修改访问口令"}""",
                            extraHeaders = listOf("Allow: POST"),
                        )
                    }

                    method == "GET" && path == "/api/config" -> {
                        val snapshot = loadSnapshot()
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(snapshot))
                    }

                    method == "POST" && path == "/api/config" -> {
                        val obj = runCatching {
                            WebConfigCodec.json.parseToJsonElement(body).jsonObject
                        }.getOrNull()
                        if (obj == null) {
                            writeJson(s, "400 Bad Request", """{"ok":false,"error":"无效的 JSON 配置载荷"}""")
                        } else {
                            val patchObj = (obj["settings"] as? JsonObject) ?: obj
                            val updated = saveConfig(patchObj, remoteIp)
                            writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(updated))
                        }
                    }

                    method == "POST" && path == "/api/test-provider" -> {
                        val req = runCatching {
                            WebConfigCodec.json.decodeFromString<WebTestProviderReq>(body)
                        }.getOrNull() ?: WebTestProviderReq()
                        val res = testProvider(req)
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(res))
                    }

                    method == "POST" && path == "/api/test-amap" -> {
                        val req = runCatching {
                            WebConfigCodec.json.decodeFromString<WebTestAmapReq>(body)
                        }.getOrNull() ?: WebTestAmapReq()
                        val res = testAmap(req.amapKey)
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(res))
                    }

                    method == "POST" && path == "/api/test-robot" -> {
                        val req = runCatching {
                            WebConfigCodec.json.decodeFromString<WebTestRobotReq>(body)
                        }.getOrNull() ?: WebTestRobotReq()
                        val res = testRobot(req.robotHost)
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(res))
                    }

                    method == "POST" && path == "/api/aec-reset" -> {
                        val dev = resetAecHealth()
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(dev))
                    }

                    method == "GET" && path == "/api/logs" -> {
                        val list = loadLogs()
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(list))
                    }

                    // ---------------- 历史对话管理 ----------------
                    // 每个 provider 调用都包 runCatching：真机上任一环节抛异常也必须写回响应，
                    // 否则会落到最外层 catch 被吞掉、不写任何字节，浏览器 fetch 将永远停在“加载中”。
                    method == "GET" && path == "/api/sessions" -> {
                        val q = parseQueryParam(query, "q").orEmpty()
                        val result = runCatching { listSessions(q) }
                        val json = result.fold(
                            onSuccess = { WebConfigCodec.json.encodeToString(it) },
                            onFailure = { """[]""" },
                        )
                        writeJson(s, "200 OK", json)
                    }

                    method == "GET" && path == "/api/session" -> {
                        val id = parseQueryParam(query, "id").orEmpty()
                        val result = runCatching { getSession(id) }
                        if (result.isFailure) {
                            writeJson(s, "200 OK", """{"ok":false,"error":"读取会话失败"}""")
                        } else if (result.getOrNull() == null) {
                            writeJson(s, "404 Not Found", """{"ok":false,"error":"会话不存在"}""")
                        } else {
                            writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(result.getOrThrow()))
                        }
                    }

                    method == "POST" && path == "/api/sessions/delete" -> {
                        val ids = jsonStringList(body, "ids")
                        val n = runCatching { deleteSessions(ids) }.getOrDefault(0)
                        writeJson(s, "200 OK", """{"ok":true,"message":"已删除 $n 个会话"}""")
                    }

                    method == "POST" && path == "/api/session/messages/delete" -> {
                        val sid = jsonString(body, "sessionId")
                        val ts = jsonLongList(body, "timestamps")
                        val n = runCatching { deleteMessages(sid, ts) }.getOrDefault(0)
                        writeJson(s, "200 OK", """{"ok":true,"message":"已删除 $n 条消息"}""")
                    }

                    method == "POST" && path == "/api/sessions/summarize" -> {
                        val ids = jsonStringList(body, "ids")
                        val summary = runCatching { summarizeSessions(ids) }
                            .getOrElse { "总结失败：${it.message ?: "未知错误"}" }
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(WebApiResult(true, summary)))
                    }

                    // ---------------- 记忆管理 ----------------
                    method == "GET" && path == "/api/memories" -> {
                        val q = parseQueryParam(query, "q").orEmpty()
                        val result = runCatching { listMemories(q) }
                        val json = result.fold(
                            onSuccess = { WebConfigCodec.json.encodeToString(it) },
                            onFailure = { """[]""" },
                        )
                        writeJson(s, "200 OK", json)
                    }

                    method == "POST" && path == "/api/memories/delete" -> {
                        val ts = jsonLongList(body, "timestamps")
                        val n = runCatching { deleteMemories(ts) }.getOrDefault(0)
                        writeJson(s, "200 OK", """{"ok":true,"message":"已删除 $n 条记忆"}""")
                    }

                    method == "POST" && path == "/api/memories/add" -> {
                        val kind = jsonString(body, "kind").ifBlank { "收藏" }
                        val title = jsonString(body, "title")
                        val detail = jsonString(body, "detail")
                        val ownerId = jsonString(body, "ownerId")
                        val ownerName = jsonString(body, "ownerName")
                        val ok = runCatching { addMemory(kind, title, detail, ownerId, ownerName) }.getOrDefault(false)
                        writeJson(s, "200 OK", """{"ok":$ok,"message":"${if (ok) "已保存为记忆" else "保存失败"}"}""")
                    }

                    // ---------------- 声纹档案 ----------------
                    method == "GET" && path == "/api/voiceprints" -> {
                        val json = runCatching { voiceprintStatus() }.fold(
                            onSuccess = { WebConfigCodec.json.encodeToString(it) },
                            onFailure = { WebConfigCodec.json.encodeToString(WebVoiceprintStatus()) },
                        )
                        writeJson(s, "200 OK", json)
                    }

                    method == "POST" && path == "/api/voiceprints/download" -> {
                        val msg = runCatching { voiceprintDownload() }.getOrElse { "下载失败：${it.message ?: "未知错误"}" }
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(WebApiResult(true, msg)))
                    }

                    method == "POST" && path == "/api/voiceprints/remove-model" -> {
                        val msg = runCatching { voiceprintRemoveModel() }.getOrElse { "清除失败：${it.message ?: "未知错误"}" }
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(WebApiResult(true, msg)))
                    }

                    method == "POST" && path == "/api/voiceprints/update" -> {
                        val id = jsonString(body, "id")
                        val patch = runCatching { WebConfigCodec.json.parseToJsonElement(body).jsonObject }.getOrNull()
                            ?: WebConfigCodec.json.parseToJsonElement("{}").jsonObject
                        val msg = runCatching { voiceprintUpdateProfile(id, patch) }.getOrElse { "保存失败：${it.message ?: "未知错误"}" }
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(WebApiResult(true, msg)))
                    }

                    method == "POST" && path == "/api/voiceprints/enroll" -> {
                        val name = jsonString(body, "name")
                        val wav = jsonString(body, "wavBase64")
                        val note = jsonString(body, "note")
                        val msg = runCatching { voiceprintEnrollWav(name, wav, note) }.getOrElse { "录入失败：${it.message ?: "未知错误"}" }
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(WebApiResult(true, msg)))
                    }

                    method == "POST" && path == "/api/voiceprints/merge" -> {
                        val src = jsonString(body, "sourceId")
                        val dst = jsonString(body, "targetId")
                        val msg = runCatching { voiceprintMerge(src, dst) }.getOrElse { "合并失败：${it.message ?: "未知错误"}" }
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(WebApiResult(true, msg)))
                    }

                    method == "POST" && path == "/api/voiceprints/delete" -> {
                        val id = jsonString(body, "id")
                        val msg = runCatching { voiceprintDelete(id) }.getOrElse { "删除失败：${it.message ?: "未知错误"}" }
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(WebApiResult(true, msg)))
                    }

                    method == "POST" && path == "/api/voiceprints/set-owner" -> {
                        val obj = runCatching { WebConfigCodec.json.parseToJsonElement(body).jsonObject }.getOrNull()
                        val hasId = obj != null && "id" in obj
                        val id = if (hasId) obj!!["id"]?.jsonPrimitive?.contentOrNull else null
                        val hasOwnerName = obj != null && "ownerName" in obj
                        val ownerName = if (hasOwnerName) obj!!["ownerName"]?.jsonPrimitive?.contentOrNull else null
                        val msg = runCatching { voiceprintSetOwner(id, ownerName) }
                            .getOrElse { "设置失败：${it.message ?: "未知错误"}" }
                        writeJson(s, "200 OK", WebConfigCodec.json.encodeToString(WebApiResult(true, msg)))
                    }

                    else -> {
                        writeJson(s, "404 Not Found", """{"ok":false,"error":"Not Found"}""")
                    }
                }
            }
        } catch (_: Exception) {
            // 单个客户端异常断开不影响其它浏览器访问
        }
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isEmpty()) return null
        return query.split('&')
            .firstOrNull { it.startsWith("$key=") }
            ?.substring(key.length + 1)
    }

    private fun urlDecode(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)

    private fun encodeCookieValue(token: String): String = URLEncoder.encode(token, "UTF-8")

    private fun jsonString(body: String, key: String): String = runCatching {
        WebConfigCodec.json.parseToJsonElement(body).jsonObject[key]?.jsonPrimitive?.content.orEmpty()
    }.getOrDefault("")

    private fun jsonStringList(body: String, key: String): List<String> = runCatching {
        val arr = WebConfigCodec.json.parseToJsonElement(body).jsonObject[key]?.jsonArray ?: return emptyList()
        arr.mapNotNull { it.jsonPrimitive.content.takeIf { s -> s.isNotBlank() } }
    }.getOrDefault(emptyList())

    private fun jsonLongList(body: String, key: String): List<Long> = runCatching {
        val arr = WebConfigCodec.json.parseToJsonElement(body).jsonObject[key]?.jsonArray ?: return emptyList()
        arr.mapNotNull { it.jsonPrimitive.content.toLongOrNull() }
    }.getOrDefault(emptyList())

    private fun parseCookie(cookieHeader: String?, name: String): String? {
        if (cookieHeader.isNullOrBlank()) return null
        return cookieHeader.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substring(name.length + 1)
    }

    private fun writeJson(
        s: Socket,
        status: String,
        jsonText: String,
        extraHeaders: List<String> = emptyList(),
    ) {
        writeResponse(
            s = s,
            status = status,
            contentType = "application/json; charset=utf-8",
            body = jsonText.toByteArray(Charsets.UTF_8),
            extraHeaders = extraHeaders,
        )
    }

    private fun writeResponse(
        s: Socket,
        status: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: List<String> = emptyList(),
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Cache-Control: no-store\r\n")
        for (h in extraHeaders) {
            sb.append(h).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        s.getOutputStream().apply {
            write(sb.toString().toByteArray(Charsets.UTF_8))
            if (body.isNotEmpty()) write(body)
            flush()
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8 * 1024) return null
        }
        return sb.toString()
    }
}

/**
 * 进程级网页配置管理器：挂在应用全局生命周期上，关闭设置页后仍可继续在电脑/手机浏览器修改配置，
 * 直到用户主动关闭开关或退出应用。
 */
object WebConfigManager {

    data class Status(
        val running: Boolean = false,
        val url: String? = null,
        val token: String = "",
        val port: Int = 0,
        val error: String? = null,
        val lastSavedNote: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private var server: WebConfigServer? = null
    private var cachedHtml: String? = null

    fun setEnabled(app: TravelApp, enabled: Boolean) {
        if (enabled) start(app) else stop()
    }

    @Synchronized
    fun start(app: TravelApp) {
        if (server != null && _status.value.running) return
        _status.value = Status(running = false, error = null)
        scope.launch {
            val html = cachedHtml ?: runCatching {
                app.assets.open("web_config.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrNull()?.also { cachedHtml = it }
            if (html.isNullOrBlank()) {
                _status.value = Status(running = false, error = "缺少内置网页配置页面资源")
                return@launch
            }
            val srv = WebConfigServer(
                preferredPort = WebConfigServer.DEFAULT_PORT,
                htmlProvider = { html },
                loadSnapshot = { buildSnapshot(app) },
                saveConfig = { patch, remoteIp ->
                    val (current, updated) = mutateSettings(app) { WebConfigCodec.applyPatch(it, patch) }
                    if (updated.keepAliveEnabled != current.keepAliveEnabled) {
                        if (updated.keepAliveEnabled) KeepAliveService.start(app)
                        else KeepAliveService.stop(app)
                    }
                    val nowLabel = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date())
                    val note = "最近保存：$nowLabel 来自 $remoteIp"
                    _status.value = _status.value.copy(lastSavedNote = note)
                    LogStore.log("webcfg", "网页端保存配置成功（$remoteIp）")
                    buildSnapshot(app, updated)
                },
                testProvider = { req -> runTestProvider(req) },
                testAmap = { key -> runTestAmap(key) },
                testRobot = { host -> runTestRobot(host) },
                resetAecHealth = {
                    AecManager.markHardwareAecUnreliable(false)
                    buildDeviceInfo(app)
                },
                loadLogs = { LogStore.recentLines(80) },
                listSessions = { q -> buildSessionList(app, q) },
                getSession = { id -> buildSessionDetail(app, id) },
                deleteSessions = { ids -> runBlocking { ids.forEach { app.sessionStore.delete(it) } }; ids.size },
                deleteMessages = { sid, ts -> runBlocking { deleteSessionMessages(app, sid, ts) } },
                summarizeSessions = { ids -> runBlocking { summarizeSessions(app, ids) } },
                listMemories = { q -> buildMemoryList(app, q) },
                addMemory = { kind, title, detail, ownerId, ownerName ->
                    runBlocking {
                        val role = if (ownerId.isBlank()) {
                            app.voiceprintStore.activeRole.value
                        } else {
                            app.voiceprintStore.selectableRoles().firstOrNull { it.id == ownerId }
                        } ?: app.voiceprintStore.resolveRole(ownerId, ownerName)
                        app.memoryStore.add(
                            kind, title, detail,
                            ownerId = role.id,
                            ownerName = role.name,
                        )
                        true
                    }
                },
                deleteMemories = { ts -> runBlocking { ts.forEach { app.memoryStore.remove(it) } }; ts.size },
                voiceprintStatus = { buildVoiceprintStatus(app) },
                voiceprintDownload = { runBlocking { downloadVoiceModel(app) } },
                voiceprintRemoveModel = {
                    app.speakerRecognizer.removeModelFile()
                    "已清除离线声纹模型"
                },
                voiceprintUpdateProfile = { id, patch -> runBlocking { updateVoiceprintProfile(app, id, patch) } },
                voiceprintEnrollWav = { name, wavB64, note -> runBlocking { enrollVoiceprintWav(app, name, wavB64, note) } },
                voiceprintMerge = { src, dst ->
                    val r = runBlocking { app.voiceprintStore.mergeProfiles(src, dst) }
                    r.fold(
                        {
                            runBlocking {
                                com.lvyoubao.app.data.speaker.RoleConversations.reassignRoleData(
                                    app.sessionStore, app.memoryStore, app.noteStore, src, dst, it.name,
                                )
                            }
                            "已合并到「${it.name}」，现有 ${it.embeddings.size} 条声样（历史与记忆已一并转入）"
                        },
                        { it.message ?: "合并失败" },
                    )
                },
                voiceprintDelete = { id -> runBlocking { app.voiceprintStore.remove(id); "已删除" } },
                voiceprintSetOwner = { id, ownerName ->
                    runBlocking {
                        if (ownerName != null) {
                            app.voiceprintStore.setCustomOwnerName(ownerName)
                            "已将机主称呼设为「${app.voiceprintStore.ownerRole().name}」"
                        } else if (id.isNullOrBlank()) {
                            app.voiceprintStore.setOwnerProfile(null)
                            "已取消机主声纹绑定"
                        } else {
                            val bound = app.voiceprintStore.setOwnerProfile(id)
                            if (bound != null) {
                                com.lvyoubao.app.data.speaker.RoleConversations.reassignRoleData(
                                    app.sessionStore,
                                    app.memoryStore,
                                    app.noteStore,
                                    bound.id,
                                    com.lvyoubao.app.data.speaker.SpeakerRoles.OWNER_ID,
                                    bound.name,
                                )
                                "已将「${bound.name}」设为机主"
                            } else {
                                "未找到该成员档案"
                            }
                        }
                    }
                },
                loadStoredPassword = {
                    runBlocking { app.settingsRepository.settings.first().webConfigPassword }
                },
                savePassword = { newPassword ->
                    mutateSettings(app) { it.copy(webConfigPassword = newPassword) }
                },
                onPasswordChanged = { newPassword ->
                    val cur = _status.value
                    val newUrl = cur.url?.substringBefore("?t=")?.let {
                        "$it?t=${URLEncoder.encode(newPassword, "UTF-8")}"
                    } ?: cur.url
                    _status.value = cur.copy(token = newPassword, url = newUrl)
                    LogStore.log("webcfg", "网页端已更新访问口令")
                },
            )
            val endpoint = srv.start()
            if (endpoint == null) {
                _status.value = Status(
                    running = false,
                    error = "未能获取到可用的 Wi-Fi 局域网地址，请先连接同一 Wi-Fi 或手机热点后再试。",
                )
            } else {
                synchronized(this@WebConfigManager) {
                    server?.stop()
                    server = srv
                }
                _status.value = Status(
                    running = true,
                    url = endpoint.url,
                    token = endpoint.token,
                    port = endpoint.port,
                    error = null,
                    lastSavedNote = null,
                )
                LogStore.log("webcfg", "HTTP 网页配置服务已开启：${endpoint.url}")
            }
        }
    }

    @Synchronized
    fun stop() {
        val had = server != null
        server?.stop()
        server = null
        _status.value = Status()
        if (had) LogStore.log("webcfg", "HTTP 网页配置服务已关闭")
    }

    /** 串行化网页配置保存与访问口令保存，避免读改写竞态互相覆盖（尤其是 webConfigPassword 字段）。 */
    private val settingsWriteLock = Any()

    private fun mutateSettings(app: TravelApp, transform: (AiSettings) -> AiSettings): Pair<AiSettings, AiSettings> =
        synchronized(settingsWriteLock) {
            runBlocking {
                val current = app.settingsRepository.settings.first()
                val updated = transform(current)
                app.settingsRepository.save(updated)
                current to updated
            }
        }

    private fun buildSnapshot(app: TravelApp, settingsOverride: AiSettings? = null): WebConfigSnapshot {
        val s = settingsOverride ?: runBlocking { app.settingsRepository.settings.first() }
        return WebConfigSnapshot(
            ok = true,
            settings = WebConfigFields.fromSettings(s),
            device = buildDeviceInfo(app),
            presets = ProviderPresets.map {
                WebConfigPresetInfo(
                    id = it.id,
                    label = it.label,
                    baseUrl = it.baseUrl,
                    defaultModel = it.defaultModel,
                    supportsThinkingToggle = it.supportsThinkingToggle,
                    apiKeyUrl = it.apiKeyUrl,
                )
            },
        )
    }

    private fun buildDeviceInfo(app: TravelApp): WebConfigDeviceInfo = WebConfigDeviceInfo(
        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
        androidRelease = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        lanIp = DeviceEnvTools.lanIpv4().orEmpty(),
        isZhuoyi = DeviceProfile.isZhuoyiContainer(app),
        isLandscapeRobot = DeviceProfile.isLandscapeRobot,
        hwAecDeclared = AecManager.isHardwareAecDeclared(),
        hwAecUnreliable = AecManager.hwAecMarkedUnreliable,
        speexNativeReady = AecManager.isSpeexNativeReady(),
        aecSummary = AecManager.diagnosticSummary(app),
        voiceprintCount = app.voiceprintStore.profiles.value.size,
    )

    // ---------------------------------------------------------------------
    // 网页端数据管理：历史对话 / 记忆 / 声纹档案
    // ---------------------------------------------------------------------

    private fun buildSessionList(app: TravelApp, query: String): List<WebSessionInfo> {
        val q = query.trim()
        val all = app.sessionStore.sessions.value
        val matched = if (q.isEmpty()) all else all.filter { s ->
            s.title.contains(q, true) || s.messages.any { it.text.contains(q, true) }
        }
        return matched.sortedByDescending { it.updatedAt }.map { s ->
            WebSessionInfo(
                id = s.id,
                title = s.title,
                createdAt = s.createdAt,
                updatedAt = s.updatedAt,
                messageCount = s.messages.size,
                lastText = s.messages.lastOrNull()?.text?.take(140).orEmpty(),
                summaryText = s.summaryText,
                ownerId = s.ownerId,
                ownerName = app.voiceprintStore.resolveRole(s.ownerId, s.ownerName).name,
            )
        }
    }

    private fun buildSessionDetail(app: TravelApp, id: String): WebSessionDetail? {
        val s = app.sessionStore.get(id) ?: return null
        return WebSessionDetail(
            id = s.id,
            title = s.title,
            summaryText = s.summaryText,
            ownerId = s.ownerId,
            ownerName = app.voiceprintStore.resolveRole(s.ownerId, s.ownerName).name,
            messages = s.messages.map { m ->
                WebMessageInfo(
                    ts = m.ts,
                    role = m.role,
                    text = m.toChatText(),
                    speakerName = m.speakerName.orEmpty(),
                    hadImage = m.hadImage,
                    ownerId = m.ownerId.orEmpty(),
                    ownerName = m.ownerName.orEmpty(),
                )
            },
        )
    }

    /** 删除会话内指定的单条/多条消息（按时间戳定位） */
    private suspend fun deleteSessionMessages(app: TravelApp, sessionId: String, timestamps: List<Long>): Int {
        val target = app.sessionStore.get(sessionId) ?: return 0
        val keep = target.messages.filter { it.ts !in timestamps }
        if (keep.size == target.messages.size) return 0
        val changed = target.copy(messages = keep, updatedAt = System.currentTimeMillis())
        // SessionStore 没有整段替换接口：用多次截尾实现会破坏非尾部消息。
        // 这里直接走持久化文件同目录的 JSONL 改写由 store 提供的新方法完成。
        app.sessionStore.replaceMessages(sessionId, keep)
        return target.messages.size - keep.size
    }

    /** 对选中的会话生成总结文本（本地拼对话，调用用户配置的大模型） */
    private suspend fun summarizeSessions(app: TravelApp, ids: List<String>): String {
        if (ids.isEmpty()) return "请先勾选要总结的会话"
        val settings = app.settingsRepository.settings.first()
        if (settings.apiKey.isBlank()) return "尚未配置大模型 API Key，无法总结；请在「8家服务商密钥」里先填 Key"
        val transcript = buildString {
            ids.forEach { id ->
                val s = app.sessionStore.get(id) ?: return@forEach
                appendLine("=== 会话：${s.title}（属于：${s.ownerName.ifBlank { "机主" }}）===")
                if (s.summaryText.isNotBlank()) appendLine("已有摘要：${s.summaryText}")
                s.messages.takeLast(60).forEach { m ->
                    // 每条 user 用该会话所属角色的称呼，不再笼统叫「用户」，避免多人信息被揉成同一个人
                    val who = if (m.role == "user") s.ownerName.ifBlank { "机主" } else "助手"
                    appendLine("$who：${m.text.take(300)}")
                }
                appendLine()
            }
        }
        if (transcript.isBlank()) return "选中的会话没有可总结的内容"
        return runCatching {
            AiClient(settings).chatPlain(
                listOf(
                    OutMessage(
                        "system",
                        "你是会话总结助手。把用户与助手的对话整理成一份简洁的中文总结：\n" +
                            "1. 先用 1~2 句话概括整体主题；\n" +
                            "2. 再分条列出关键结论、重要事实与待办（没有就写「无」）；\n" +
                            "3. 涉及人名/地名/时间时原样保留；\n" +
                            "4. 只输出总结正文，不要解释你在做什么，不超过 500 字。",
                    ),
                    OutMessage("user", transcript.take(12_000)),
                ),
                thinking = false,
                maxTokens = 900,
            ).getOrElse { return "总结失败：${it.message}" }
        }.getOrElse { return "总结失败：${it.message}" }
    }

    private fun buildMemoryList(app: TravelApp, query: String): List<WebMemoryInfo> {
        val q = query.trim()
        val all = app.memoryStore.entries.value.sortedByDescending { it.ts }
        val matched = if (q.isEmpty()) all else all.filter { e ->
            e.title.contains(q, true) || e.detail.contains(q, true) || e.source.contains(q, true)
        }
        return matched.map {
            WebMemoryInfo(
                ts = it.ts,
                kind = it.kind,
                title = it.title,
                detail = it.detail,
                source = it.source,
                ownerId = it.ownerId,
                ownerName = app.voiceprintStore.resolveRole(it.ownerId, it.ownerName).name,
            )
        }
    }

    private fun buildVoiceprintStatus(app: TravelApp): WebVoiceprintStatus {
        val st = app.speakerRecognizer.engineState.value
        val (state, detail) = when (st) {
            is com.lvyoubao.app.data.speaker.SpeakerRecognizer.EngineState.NotDownloaded ->
                "未下载" to "端侧声纹模型尚未下载（约 27 MB，全程只存本机）"
            is com.lvyoubao.app.data.speaker.SpeakerRecognizer.EngineState.Downloading ->
                "下载中" to "正在下载离线声纹模型 ${(st.progress * 100).toInt()}%（${"%.1f".format(st.downloadedMb)}/${"%.1f".format(st.totalMb)} MB）"
            is com.lvyoubao.app.data.speaker.SpeakerRecognizer.EngineState.Ready ->
                "就绪" to "端侧 3D-Speaker 声纹引擎已就绪"
            is com.lvyoubao.app.data.speaker.SpeakerRecognizer.EngineState.Error ->
                "异常" to (st.reason.ifBlank { "声纹引擎异常" })
        }
        return WebVoiceprintStatus(
            engineState = state,
            detail = detail,
            profiles = app.voiceprintStore.profiles.value.map { p ->
                WebVoiceprintInfo(
                    id = p.id,
                    name = p.name,
                    realName = p.realName,
                    birthDate = p.birthDate,
                    gender = p.gender,
                    personaNote = p.personaNote,
                    sampleCount = p.embeddings.size,
                    relations = p.relations.map { WebRelationInfo(it.name, it.relation, it.note) },
                    isOwner = p.isOwner,
                )
            },
            liveSpeaker = app.voiceprintStore.liveSpeaker.value?.hint.orEmpty(),
            ownerName = app.voiceprintStore.ownerRole().name,
            ownerProfileId = app.voiceprintStore.ownerProfile()?.id.orEmpty(),
        )
    }

    private suspend fun downloadVoiceModel(app: TravelApp): String {
        val ok = app.speakerRecognizer.downloadModel()
        return if (ok) "声纹模型已就绪" else "下载未完成，请稍后刷新状态查看进度或错误原因"
    }

    private suspend fun updateVoiceprintProfile(app: TravelApp, id: String, patch: JsonObject): String {
        fun str(k: String): String? =
            if (k in patch) patch[k]?.jsonPrimitive?.content.orEmpty() else null
        val relations = runCatching {
            patch["relations"]?.jsonArray?.mapNotNull { el ->
                val o = el.jsonObject
                com.lvyoubao.app.data.speaker.PersonRelation(
                    name = o["name"]?.jsonPrimitive?.content.orEmpty(),
                    relation = o["relation"]?.jsonPrimitive?.content.orEmpty(),
                    note = o["note"]?.jsonPrimitive?.content.orEmpty(),
                ).takeIf { it.name.isNotBlank() && it.relation.isNotBlank() }
            }
        }.getOrNull()
        app.voiceprintStore.updateProfile(
            id = id,
            name = str("name"),
            realName = str("realName"),
            birthDate = str("birthDate"),
            gender = str("gender"),
            personaNote = str("personaNote"),
            relations = relations,
        )
        return "档案已保存"
    }

    private suspend fun enrollVoiceprintWav(app: TravelApp, name: String, wavBase64: String, note: String): String {
        if (name.isBlank()) return "请先填写成员称呼"
        if (wavBase64.isBlank()) return "没有收到录音数据"
        val wav = runCatching { Base64.decode(wavBase64, Base64.DEFAULT) }
            .getOrElse { return "录音数据格式错误" }
        val pcm = com.lvyoubao.app.ui.common.AudioSegmentFilter.readWavPcm16(wav)
            ?: return "录音不是有效的 WAV 格式，请用浏览器录音后重试"
        val r = app.speakerRecognizer.enrollFromPcm16(name.trim(), pcm, note.trim().ifBlank { null })
        return r.fold(
            onSuccess = { "已录入「${it.name}」，现有 ${it.embeddings.size} 条声样（同名声样自动合并）" },
            onFailure = { it.message ?: "录入失败" },
        )
    }

    private fun runTestProvider(req: WebTestProviderReq): WebApiResult {
        val base = req.baseUrl.trim().trimEnd('/')
        val key = req.apiKey.trim()
        if (base.isBlank()) return WebApiResult(false, "还没填接口地址（Base URL）")
        if (key.isBlank()) return WebApiResult(false, "还没填 API Key")
        val probe = AiSettings(
            presetId = req.presetId.ifBlank { "custom" },
            baseUrl = base,
            apiKey = key,
            model = req.model.trim(),
        )
        val res = runBlocking { AiClient(probe).listModels() }
        return res.fold(
            onSuccess = { models ->
                WebApiResult(
                    ok = true,
                    message = if (models.isEmpty()) "连接成功，但服务端没有返回模型列表"
                    else "连接成功，可用模型：${models.joinToString("、")}",
                    models = models,
                )
            },
            onFailure = { e -> WebApiResult(false, "连接失败：${e.message}") },
        )
    }

    private fun runTestAmap(rawKey: String): WebApiResult {
        val key = rawKey.trim()
        if (key.isBlank()) return WebApiResult(false, "还没填高德 Web 服务 Key")
        return runCatching {
            val url = "https://restapi.amap.com/v3/geocode/geo?address=" +
                URLEncoder.encode("杭州市西湖区文三路", "UTF-8") + "&key=$key"
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val status = Regex("\"status\":\"(\\d)\"").find(body)?.groupValues?.get(1)
                val info = Regex("\"info\":\"([^\"]*)\"").find(body)?.groupValues?.get(1).orEmpty()
                if (status == "1") WebApiResult(true, "高德 Key 可用 ✓ 已返回坐标")
                else WebApiResult(false, "高德 Key 不可用：$info")
            }
        }.getOrElse { WebApiResult(false, "高德 Key 测试失败：${it.message}") }
    }

    private fun runTestRobot(rawHost: String): WebApiResult {
        val target = RobotClient.normalizeHost(rawHost) ?: "127.0.0.1"
        val res = runBlocking { RobotClient(target).ping() }
        return res.fold(
            onSuccess = { name -> WebApiResult(true, "✓ 已连接：$name ($target)") },
            onFailure = { e -> WebApiResult(false, "✗ 连接失败：${e.message ?: "连不上"}") },
        )
    }
}
