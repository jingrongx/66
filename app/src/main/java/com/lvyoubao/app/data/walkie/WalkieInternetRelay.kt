package com.lvyoubao.app.data.walkie

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Wi-Fi 对讲机 —— 第 3 层：互联网公网中转通道（配合 `tools/walkie_relay_server.py`）。
 *
 * 抗卡顿与稳定性架构：
 * - **三通道发送隔离**：
 *   1. 信令/文本/心跳：立即直发，绝不被音视频堵住；
 *   2. 语音专用有界队列（上限 6 帧，满丢最老帧，单协程串行发送，杜绝并发雪崩）；
 *   3. 视频最新单帧覆盖槽（永远只发最新一帧，上一帧未发完时自动淘汰旧帧，公网再抖也不堆积）。
 * - **独立读写连接池**：pull 长轮询与 push 实时发送互不抢占连接。
 * - 默认地址为空，绝不偷连第三方未知服务器；按 `groupId + token` 严格分房。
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

    /** 长轮询专用客户端 */
    private val pullClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /** 实时发送专用客户端（弱网适度容忍，避免上传稍慢就中断） */
    private val pushClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _status = MutableStateFlow(RelayStatus())
    val status: StateFlow<RelayStatus> = _status.asStateFlow()

    /** 语音专用有界发送队列（上限 6 帧 = 240ms，杜绝并发 HTTP POST 堵死连接池） */
    private val audioTxQueue = LinkedBlockingQueue<String>(6)

    /** 视频最新单帧覆盖槽（永远只发最新一帧） */
    private val videoTxLatest = AtomicReference<String?>(null)

    @Volatile private var baseUrl = ""
    @Volatile private var groupId = ""
    @Volatile private var groupToken = ""
    @Volatile private var nodeId = ""
    @Volatile private var displayName = ""
    @Volatile private var lastSeq = 0L
    @Volatile private var pollJob: Job? = null
    @Volatile private var audioSenderJob: Job? = null
    @Volatile private var videoSenderJob: Job? = null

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
        audioTxQueue.clear()
        videoTxLatest.set(null)

        pollJob = scope.launch {
            while (isActive) {
                val ok = pullOnce()
                if (!ok) {
                    _status.value = RelayStatus(connected = false, serverUrl = cleanUrl, hint = "公网中转重连中…")
                    delay(1500L)
                }
            }
        }
        // 单协程串行发送语音帧（绝不堆积并发）
        audioSenderJob = scope.launch {
            while (isActive) {
                val body = runCatching {
                    audioTxQueue.poll(500, TimeUnit.MILLISECONDS)
                }.getOrNull() ?: continue
                postJsonBlocking(body)
            }
        }
        // 单协程覆盖式发送最新视频帧（永远只发最新一帧）
        videoSenderJob = scope.launch {
            while (isActive) {
                val body = videoTxLatest.getAndSet(null)
                if (body == null) {
                    delay(35L)
                    continue
                }
                postJsonBlocking(body)
            }
        }
    }

    /** 前台恢复时检查公网中转通道是否已失活，必要时立即重连 */
    fun reconnectIfNeeded() {
        val url = baseUrl
        if (url.isBlank() || groupId.isBlank() || groupToken.isBlank()) return
        if (pollJob?.isActive != true || audioSenderJob?.isActive != true || videoSenderJob?.isActive != true) {
            start(url, groupId, groupToken, nodeId, displayName)
        }
    }

    fun stop() {
        pollJob?.cancel(); pollJob = null
        audioSenderJob?.cancel(); audioSenderJob = null
        videoSenderJob?.cancel(); videoSenderJob = null
        audioTxQueue.clear()
        videoTxLatest.set(null)
        if (baseUrl.isNotBlank()) {
            _status.value = RelayStatus(connected = false, serverUrl = baseUrl, hint = "已断开")
        }
    }

    private fun pullOnce(): Boolean = runCatching {
        val enc = { s: String -> java.net.URLEncoder.encode(s, "UTF-8") }
        val url = "$baseUrl/api/pull?g=${enc(groupId)}&t=${enc(groupToken)}&node=${enc(nodeId)}&since=$lastSeq"
        val req = Request.Builder().url(url).get().build()
        pullClient.newCall(req).execute().use { resp ->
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

    private fun postJsonBlocking(jsonBody: String) {
        val url = baseUrl
        if (url.isBlank()) return
        runCatching {
            val req = Request.Builder()
                .url("$url/api/push")
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            pushClient.newCall(req).execute().close()
        }
    }

    /** 推送一条事件至公网中转房间（按类型自动分流到独立车道，彻底防阻塞） */
    fun pushEvent(kind: String, msgId: String, payloadText: String = "", extra: Map<String, String> = emptyMap()) {
        val url = baseUrl
        if (url.isBlank() || groupId.isBlank() || groupToken.isBlank()) return
        val objStr = buildJsonObject {
            put("g", groupId)
            put("t", groupToken)
            put("senderId", nodeId)
            put("senderName", displayName)
            put("kind", kind)
            put("msgId", msgId)
            put("payload", payloadText)
            extra.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
        }.toString()

        when (kind) {
            "video_frame" -> {
                // 最新单帧覆盖，公网再慢也绝不堆积
                videoTxLatest.set(objStr)
            }
            "audio" -> {
                // 语音有界队列：满时淘汰最老帧保证低延迟实时性
                if (!audioTxQueue.offer(objStr)) {
                    audioTxQueue.poll()
                    audioTxQueue.offer(objStr)
                }
            }
            else -> {
                // 信令/文字/心跳/ACK 立即直发
                scope.launch { postJsonBlocking(objStr) }
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isBlank()) return ""
            return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "http://$trimmed"
        }
    }
}
