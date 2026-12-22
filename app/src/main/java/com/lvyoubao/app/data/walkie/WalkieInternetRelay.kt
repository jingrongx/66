package com.lvyoubao.app.data.walkie

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Wi-Fi 对讲机 —— 第 3 层：互联网公网中转通道（配合 `tools/walkie_relay_server.py`）。
 *
 * 设计原则：
 * - 近场 Wi-Fi / BLE 优先；当配置了公网中转服务器 URL 且设备有互联网时自动拉起长轮询通道；
 * - 默认地址为空，绝不偷连第三方未知服务器；
 * - 按 `groupId + token` 严格分房，支持语音帧/文字消息/位置心跳/ACK 回执远距离互通。
 */
class WalkieInternetRelay(
    private val onRemoteEvent: (JsonObject) -> Unit,
) {

    data class RelayStatus(
        val connected: Boolean = false,
        val serverUrl: String = "",
        val hint: String = "未配置中转地址（仅局域网与 BLE）",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _status = MutableStateFlow(RelayStatus())
    val status: StateFlow<RelayStatus> = _status.asStateFlow()

    @Volatile private var baseUrl = ""
    @Volatile private var groupId = ""
    @Volatile private var groupToken = ""
    @Volatile private var nodeId = ""
    @Volatile private var displayName = ""
    @Volatile private var lastSeq = 0L
    @Volatile private var pollJob: Job? = null

    fun start(
        serverUrl: String,
        groupId: String,
        groupToken: String,
        nodeId: String,
        displayName: String,
    ) {
        val cleanUrl = normalizeUrl(serverUrl)
        if (cleanUrl.isBlank() || groupId.isBlank() || groupToken.isBlank()) {
            stop()
            _status.value = RelayStatus(connected = false, serverUrl = "", hint = "未配置中转地址（仅局域网与 BLE）")
            return
        }
        this.baseUrl = cleanUrl
        this.groupId = groupId
        this.groupToken = groupToken
        this.nodeId = nodeId
        this.displayName = displayName
        stop()
        pollJob = scope.launch {
            while (isActive) {
                val ok = pullOnce()
                if (!ok) {
                    _status.value = RelayStatus(connected = false, serverUrl = cleanUrl, hint = "公网中转重连中…")
                    delay(3000L)
                }
            }
        }
    }

    fun stop() {
        pollJob?.cancel(); pollJob = null
        if (baseUrl.isNotBlank()) {
            _status.value = RelayStatus(connected = false, serverUrl = baseUrl, hint = "已断开")
        }
    }

    private fun pullOnce(): Boolean = runCatching {
        val enc = { s: String -> java.net.URLEncoder.encode(s, "UTF-8") }
        val url = "$baseUrl/api/pull?g=${enc(groupId)}&t=${enc(groupToken)}&node=${enc(nodeId)}&since=$lastSeq"
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching false
            val bodyStr = resp.body?.string().orEmpty()
            val root = json.parseToJsonElement(bodyStr).jsonObject
            val seq = root["seq"]?.jsonPrimitive?.longOrNull ?: lastSeq
            lastSeq = maxOf(lastSeq, seq)
            val events = root["events"]?.jsonArray ?: JsonArray(emptyList())
            events.forEach { el ->
                runCatching { onRemoteEvent(el.jsonObject) }
            }
            _status.value = RelayStatus(connected = true, serverUrl = baseUrl, hint = "已连接公网中转")
            true
        }
    }.getOrDefault(false)

    /** 推送一条事件至公网中转房间 */
    fun pushEvent(kind: String, msgId: String, payloadText: String = "", extra: Map<String, String> = emptyMap()) {
        val url = baseUrl
        if (url.isBlank() || groupId.isBlank() || groupToken.isBlank()) return
        scope.launch {
            runCatching {
                val obj = buildJsonObject {
                    put("g", groupId)
                    put("t", groupToken)
                    put("senderId", nodeId)
                    put("senderName", displayName)
                    put("kind", kind)
                    put("msgId", msgId)
                    put("payload", payloadText)
                    extra.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
                }
                val req = Request.Builder()
                    .url("$url/api/push")
                    .post(obj.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(req).execute().close()
            }
        }
    }

    companion object {
        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isBlank()) return ""
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "http://$trimmed"
        }
    }
}
