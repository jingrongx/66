package com.lvyoubao.app.data.walkie

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.lvyoubao.app.data.LogStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Wi-Fi 对讲机 —— 局域网文字 / 多图 / 视频 / 文件传输与 Mesh 中继中心。
 *
 * - 独立 TCP 端口 [MSG_PORT]，不与实时音频 UDP 抢占带宽；
 * - 支持群发 / 指定单人 / 指定多人发送（非目标节点仅帮忙中继，不在自己聊天列表展示）；
 * - 支持 WhatsApp 风格双勾 ACK 送达回执 + 未送达自动重发（最多 3 次）与手动一键重发；
 * - 接收的附件保存到 app 内部 `filesDir/walkie_files/`（已在 `file_paths.xml` 声明）。
 */
class WalkieMessageHub(private val context: Context) {

    data class ChatItem(
        val id: String,
        val ts: Long,
        val fromMe: Boolean,
        val senderId: String,
        val senderName: String,
        val kind: String,          // text / image / video / file
        val text: String = "",
        val fileName: String = "",
        val mimeType: String = "",
        val fileSize: Long = 0L,
        val localPath: String = "",
        val hops: Int = 0,
        /** 定向目标 nodeId 集合（空=群发全员） */
        val targetIds: Set<String> = emptySet(),
        val targetLabel: String = "群发",
        /** 送达状态（仅我发出的消息）：0=发送中/未送达(灰✓) / 1=已发出待确认(灰✓✓) / 2=对方已确认送达(绿✓✓) */
        val deliveryState: Int = 0,
        val deliveredTo: Set<String> = emptySet(),
        val retryCount: Int = 0,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val storageDir = File(context.filesDir, "walkie_files").apply { mkdirs() }
    private val seenIds = ConcurrentHashMap.newKeySet<String>()

    private val _messages = MutableStateFlow<List<ChatItem>>(emptyList())
    val messages: StateFlow<List<ChatItem>> = _messages.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptJob: Job? = null
    @Volatile private var retryJob: Job? = null
    @Volatile private var running = false
    @Volatile private var groupId = ""
    @Volatile private var groupToken = ""
    @Volatile private var myNodeId = ""
    @Volatile private var myDisplayName = ""
    @Volatile private var relayEnabled = true
    @Volatile private var peerIpsProvider: () -> List<String> = { emptyList() }
    @Volatile private var peerMapProvider: () -> Map<String, String> = { emptyMap() }
    @Volatile private var localIpProvider: () -> String = { "" }

    fun start(
        groupId: String,
        groupToken: String,
        nodeId: String,
        displayName: String,
        relayEnabled: Boolean,
        localIpProvider: () -> String,
        peerIpsProvider: () -> List<String>,
        peerMapProvider: () -> Map<String, String> = { emptyMap() },
    ) {
        this.groupId = groupId
        this.groupToken = groupToken
        this.myNodeId = nodeId
        this.myDisplayName = displayName
        this.relayEnabled = relayEnabled
        this.localIpProvider = localIpProvider
        this.peerIpsProvider = peerIpsProvider
        this.peerMapProvider = peerMapProvider
        if (running && serverSocket != null && !serverSocket!!.isClosed && acceptJob?.isActive == true) return
        stop()
        running = true
        startAcceptLoop()
        startAutoRetryLoop()
    }

    /** 前台恢复时检查并自愈文字/文件消息监听端口 */
    fun onAppResumed() {
        if (!running) return
        if (serverSocket == null || serverSocket!!.isClosed || acceptJob?.isActive != true) {
            startAcceptLoop()
        }
        if (retryJob?.isActive != true) {
            startAutoRetryLoop()
        }
    }

    private fun startAcceptLoop() {
        acceptJob?.cancel()
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob = scope.launch {
            var failCount = 0
            while (isActive && running) {
                var srv: ServerSocket? = null
                val result = runCatching {
                    srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(MSG_PORT))
                    }
                    serverSocket = srv
                    failCount = 0
                    while (isActive && running && !srv!!.isClosed) {
                        val client = srv!!.accept()
                        scope.launch { handleIncoming(client) }
                    }
                }
                runCatching { srv?.close() }
                if (serverSocket === srv) serverSocket = null
                val err = result.exceptionOrNull()
                if (!isActive || !running) break
                if (err is kotlinx.coroutines.CancellationException) throw err
                failCount++
                LogStore.log("walkie_msg", "消息端口中断（第 $failCount 次），自动恢复中：${err?.message}")
                delay((failCount * 600L).coerceAtMost(5_000L))
            }
        }
    }

    /** 未送达消息自动重发循环：每 8 秒检查一次，最多自动重发 3 次 */
    private fun startAutoRetryLoop() {
        retryJob?.cancel()
        retryJob = scope.launch {
            while (isActive && running) {
                delay(AUTO_RETRY_INTERVAL_MS)
                val now = System.currentTimeMillis()
                val candidates = _messages.value.filter {
                    it.fromMe &&
                        it.deliveryState < 2 &&
                        it.retryCount < MAX_AUTO_RETRIES &&
                        (now - it.ts) >= AUTO_RETRY_INTERVAL_MS
                }
                candidates.forEach { item ->
                    val ips = resolveTargetIps(item.targetIds)
                    if (ips.isNotEmpty()) {
                        dispatchItem(item, ips, isRetry = true)
                    }
                }
            }
        }
    }

    fun updateRelayEnabled(enabled: Boolean) {
        relayEnabled = enabled
    }

    fun stop() {
        running = false
        retryJob?.cancel(); retryJob = null
        acceptJob?.cancel(); acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun resolveTargetIps(targetIds: Set<String>): List<String> {
        val myIp = localIpProvider()
        val peerMap = peerMapProvider()
        return if (targetIds.isEmpty()) {
            peerIpsProvider().filter { it.isNotBlank() && it != myIp }.distinct()
        } else {
            val direct = targetIds.mapNotNull { peerMap[it] }.filter { it.isNotBlank() && it != myIp }
            // 若目标不在直连邻居表中，则广播给在线邻居由 Mesh 中继代转
            (if (direct.isNotEmpty()) direct else peerIpsProvider().filter { it.isNotBlank() && it != myIp }).distinct()
        }
    }

    /** 发送文字消息（targetIds 为空=群发；非空=定向单人/多人） */
    fun sendText(rawText: String, targetIds: Set<String> = emptySet(), targetLabel: String = "群发") {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val id = UUID.randomUUID().toString()
        seenIds.add(id)
        val item = ChatItem(
            id = id,
            ts = System.currentTimeMillis(),
            fromMe = true,
            senderId = myNodeId,
            senderName = myDisplayName,
            kind = "text",
            text = text,
            hops = 0,
            targetIds = targetIds,
            targetLabel = targetLabel.ifBlank { if (targetIds.isEmpty()) "群发" else "指定队友" },
            deliveryState = 0,
        )
        appendMessage(item)
        scope.launch {
            val ips = resolveTargetIps(targetIds)
            if (ips.isEmpty()) {
                _status.value = "当前暂无在线队友，消息将在队友上线后自动重试"
                return@launch
            }
            dispatchItem(item, ips, isRetry = false)
        }
    }

    /** 批量发送图片 / 视频 / 文件（支持一次选择多张图片 + 定向发给单人/多人/群组） */
    fun sendUris(
        uris: List<Uri>,
        fallbackKind: String,
        targetIds: Set<String> = emptySet(),
        targetLabel: String = "群发",
    ) {
        if (uris.isEmpty()) return
        scope.launch {
            uris.forEach { uri ->
                sendSingleUri(uri, fallbackKind, targetIds, targetLabel)
            }
        }
    }

    /** 手动一键重发未送达消息 */
    fun resend(msgId: String) {
        val item = _messages.value.firstOrNull { it.id == msgId && it.fromMe } ?: return
        scope.launch {
            val ips = resolveTargetIps(item.targetIds)
            if (ips.isEmpty()) {
                _status.value = "暂无在线队友，无法重发"
                return@launch
            }
            _status.value = "正在重发…"
            dispatchItem(item, ips, isRetry = true)
        }
    }

    private fun dispatchItem(item: ChatItem, ips: List<String>, isRetry: Boolean) {
        val targetCsv = item.targetIds.joinToString(",")
        var okCount = 0
        if (item.kind == "text") {
            val bytes = item.text.toByteArray(Charsets.UTF_8)
            ips.forEach { ip ->
                if (sendBytesToIp(ip, item.id, "text", "", "text/plain", DEFAULT_TTL, 0, targetCsv, bytes)) okCount++
            }
        } else {
            val file = File(item.localPath)
            if (!file.exists()) {
                _status.value = "本地文件已丢失，无法重发"
                return
            }
            ips.forEach { ip ->
                if (sendFileToIp(ip, item.id, item.kind, item.fileName, item.mimeType, DEFAULT_TTL, 0, targetCsv, file)) okCount++
            }
        }
        _messages.update { list ->
            list.map {
                if (it.id == item.id) {
                    it.copy(
                        deliveryState = if (okCount > 0 && it.deliveryState < 1) 1 else it.deliveryState,
                        retryCount = if (isRetry) it.retryCount + 1 else it.retryCount,
                    )
                } else it
            }
        }
        _status.value = when {
            okCount > 0 -> null
            isRetry -> "重发未成功，稍后可再试"
            else -> "发送失败，将在后台自动重试"
        }
    }

    private fun sendSingleUri(
        uri: Uri,
        fallbackKind: String,
        targetIds: Set<String>,
        targetLabel: String,
    ) {
        runCatching {
            val cr = context.contentResolver
            val mime = cr.getType(uri).orEmpty().ifBlank {
                when (fallbackKind) {
                    "image" -> "image/*"
                    "video" -> "video/*"
                    else -> "application/octet-stream"
                }
            }
            val kind = when {
                mime.startsWith("image/") -> "image"
                mime.startsWith("video/") -> "video"
                else -> fallbackKind.ifBlank { "file" }
            }
            val displayName = queryFileName(uri) ?: "${kind}_${System.currentTimeMillis()}"
            val safeName = sanitizeFileName(displayName)
            val id = UUID.randomUUID().toString()
            val localFile = File(storageDir, "${id.take(8)}_$safeName")
            cr.openInputStream(uri)?.use { input ->
                FileOutputStream(localFile).use { output -> input.copyTo(output) }
            } ?: return@runCatching
            val size = localFile.length()
            if (size <= 0L) {
                localFile.delete()
                return@runCatching
            }
            if (size > MAX_FILE_BYTES) {
                localFile.delete()
                _status.value = "文件「$safeName」超过 ${MAX_FILE_BYTES / (1024 * 1024)}MB 限制"
                return@runCatching
            }
            seenIds.add(id)
            val item = ChatItem(
                id = id,
                ts = System.currentTimeMillis(),
                fromMe = true,
                senderId = myNodeId,
                senderName = myDisplayName,
                kind = kind,
                fileName = safeName,
                mimeType = mime,
                fileSize = size,
                localPath = localFile.absolutePath,
                hops = 0,
                targetIds = targetIds,
                targetLabel = targetLabel.ifBlank { if (targetIds.isEmpty()) "群发" else "指定队友" },
                deliveryState = 0,
            )
            appendMessage(item)
            val ips = resolveTargetIps(targetIds)
            if (ips.isEmpty()) {
                _status.value = "已保存到本机，暂无在线队友"
                return@runCatching
            }
            dispatchItem(item, ips, isRetry = false)
        }.onFailure { e ->
            _status.value = "读取或发送文件失败：${e.message}"
        }
    }

    private fun handleIncoming(sock: Socket) {
        val srcIp = sock.inetAddress?.hostAddress.orEmpty()
        var tempFile: File? = null
        try {
            sock.soTimeout = FILE_SOCKET_TIMEOUT_MS
            val dis = DataInputStream(BufferedInputStream(sock.getInputStream()))
            val magic = dis.readUTF()
            if (magic != MAGIC && magic != LEGACY_MAGIC) return
            val inGroup = dis.readUTF()
            val inToken = dis.readUTF()
            if (inGroup != groupId || inToken != groupToken) return
            val msgId = dis.readUTF()
            val senderId = dis.readUTF()
            val senderName = dis.readUTF()
            val kind = dis.readUTF()
            val rawName = dis.readUTF()
            val mime = dis.readUTF()
            val ttl = dis.readInt()
            val hops = dis.readInt()
            val targetCsv = if (magic == MAGIC) dis.readUTF() else ""
            val payloadSize = dis.readLong()
            if (payloadSize < 0 || payloadSize > MAX_FILE_BYTES) return

            val targetIds = parseTargetIds(targetCsv)
            val isForMe = isTargetForMe(targetIds, myNodeId)
            val isDup = !seenIds.add(msgId) || senderId == myNodeId

            if (kind == "ack") {
                val buf = ByteArray(payloadSize.toInt())
                dis.readFully(buf)
                if (isDup) return
                val ackedMsgId = String(buf, Charsets.UTF_8).trim()
                if (ackedMsgId.isNotBlank()) {
                    markDelivered(ackedMsgId, senderId)
                }
                if (relayEnabled && ttl > 1) {
                    val fwdTargets = peerIpsProvider().filter { it != srcIp && it != localIpProvider() }
                    fwdTargets.forEach { ip ->
                        sendBytesToIp(ip, msgId, "ack", "", "text/plain", ttl - 1, hops + 1, "", buf, senderId, senderName)
                    }
                }
                return
            }
            if (kind == "text") {
                val buf = ByteArray(payloadSize.toInt())
                dis.readFully(buf)
                if (isDup) return
                if (isForMe) {
                    val text = String(buf, Charsets.UTF_8)
                    appendMessage(
                        ChatItem(
                            id = msgId,
                            ts = System.currentTimeMillis(),
                            fromMe = false,
                            senderId = senderId,
                            senderName = senderName,
                            kind = "text",
                            text = text,
                            hops = hops,
                            targetIds = targetIds,
                            targetLabel = if (targetIds.isEmpty()) "群发" else "私聊/定向",
                        ),
                    )
                    sendAck(msgId, srcIp)
                }
                if (relayEnabled && ttl > 1) {
                    val fwdTargets = peerIpsProvider().filter { it != srcIp && it != localIpProvider() }
                    fwdTargets.forEach { ip ->
                        sendBytesToIp(ip, msgId, "text", "", mime, ttl - 1, hops + 1, targetCsv, buf, senderId, senderName)
                    }
                }
            } else {
                val safeName = sanitizeFileName(rawName.ifBlank { "${kind}_${System.currentTimeMillis()}" })
                val dest = File(storageDir, "${msgId.take(8)}_$safeName")
                tempFile = dest
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(16 * 1024)
                    var remain = payloadSize
                    while (remain > 0) {
                        val r = dis.read(buf, 0, minOf(buf.size.toLong(), remain).toInt())
                        if (r <= 0) break
                        out.write(buf, 0, r)
                        remain -= r
                    }
                    if (remain != 0L) {
                        dest.delete()
                        return
                    }
                }
                if (isDup) {
                    dest.delete()
                    return
                }
                if (isForMe) {
                    appendMessage(
                        ChatItem(
                            id = msgId,
                            ts = System.currentTimeMillis(),
                            fromMe = false,
                            senderId = senderId,
                            senderName = senderName,
                            kind = kind,
                            fileName = safeName,
                            mimeType = mime,
                            fileSize = payloadSize,
                            localPath = dest.absolutePath,
                            hops = hops,
                            targetIds = targetIds,
                            targetLabel = if (targetIds.isEmpty()) "群发" else "私聊/定向",
                        ),
                    )
                    sendAck(msgId, srcIp)
                }
                if (relayEnabled && ttl > 1) {
                    val fwdTargets = peerIpsProvider().filter { it != srcIp && it != localIpProvider() }
                    fwdTargets.forEach { ip ->
                        sendFileToIp(ip, msgId, kind, safeName, mime, ttl - 1, hops + 1, targetCsv, dest, senderId, senderName)
                    }
                }
                if (!isForMe) dest.delete()
            }
        } catch (e: Exception) {
            tempFile?.takeIf { !it.exists() || it.length() == 0L }?.delete()
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun sendBytesToIp(
        ip: String,
        msgId: String,
        kind: String,
        fileName: String,
        mime: String,
        ttl: Int,
        hops: Int,
        targetCsv: String,
        bytes: ByteArray,
        senderId: String = myNodeId,
        senderName: String = myDisplayName,
    ): Boolean = runCatching {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(ip, MSG_PORT), 4000)
            sock.soTimeout = 20_000
            val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
            dos.writeUTF(MAGIC)
            dos.writeUTF(groupId)
            dos.writeUTF(groupToken)
            dos.writeUTF(msgId)
            dos.writeUTF(senderId)
            dos.writeUTF(senderName)
            dos.writeUTF(kind)
            dos.writeUTF(fileName)
            dos.writeUTF(mime)
            dos.writeInt(ttl)
            dos.writeInt(hops)
            dos.writeUTF(targetCsv)
            dos.writeLong(bytes.size.toLong())
            dos.write(bytes)
            dos.flush()
        }
        true
    }.getOrDefault(false)

    private fun sendFileToIp(
        ip: String,
        msgId: String,
        kind: String,
        fileName: String,
        mime: String,
        ttl: Int,
        hops: Int,
        targetCsv: String,
        file: File,
        senderId: String = myNodeId,
        senderName: String = myDisplayName,
    ): Boolean = runCatching {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(ip, MSG_PORT), 5000)
            sock.soTimeout = FILE_SOCKET_TIMEOUT_MS
            val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
            dos.writeUTF(MAGIC)
            dos.writeUTF(groupId)
            dos.writeUTF(groupToken)
            dos.writeUTF(msgId)
            dos.writeUTF(senderId)
            dos.writeUTF(senderName)
            dos.writeUTF(kind)
            dos.writeUTF(fileName)
            dos.writeUTF(mime)
            dos.writeInt(ttl)
            dos.writeInt(hops)
            dos.writeUTF(targetCsv)
            dos.writeLong(file.length())
            BufferedInputStream(FileInputStream(file)).use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    dos.write(buf, 0, r)
                }
            }
            dos.flush()
        }
        true
    }.getOrDefault(false)

    private fun sendAck(ackedMsgId: String, preferIp: String) {
        val ackId = UUID.randomUUID().toString()
        seenIds.add(ackId)
        val payload = ackedMsgId.toByteArray(Charsets.UTF_8)
        val targets = (listOf(preferIp) + peerIpsProvider())
            .filter { it.isNotBlank() && it != localIpProvider() }
            .distinct()
        scope.launch {
            targets.forEach { ip ->
                sendBytesToIp(ip, ackId, "ack", "", "text/plain", DEFAULT_TTL, 0, "", payload)
            }
        }
    }

    private fun markSent(msgId: String) {
        _messages.update { list ->
            list.map { if (it.id == msgId && it.deliveryState < 1) it.copy(deliveryState = 1) else it }
        }
    }

    private fun markDelivered(msgId: String, peerNodeId: String) {
        _messages.update { list ->
            list.map {
                if (it.id == msgId && it.fromMe) {
                    it.copy(deliveryState = 2, deliveredTo = it.deliveredTo + peerNodeId)
                } else it
            }
        }
    }

    private fun appendMessage(item: ChatItem) {
        _messages.update { (it + item).takeLast(200) }
    }

    private fun queryFileName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    fun clearStatus() {
        _status.value = null
    }

    /** 接收来自公网中转通道的文字消息（统一去重与展示） */
    fun receiveExternalText(msgId: String, senderId: String, senderName: String, text: String) {
        if (!seenIds.add(msgId) || senderId == myNodeId || text.isBlank()) return
        appendMessage(
            ChatItem(
                id = msgId,
                ts = System.currentTimeMillis(),
                fromMe = false,
                senderId = senderId,
                senderName = "$senderName(公网)",
                kind = "text",
                text = text,
                hops = 0,
                targetLabel = "公网中转",
            ),
        )
    }

    /** 接收来自公网中转通道的送达 ACK 回执 */
    fun receiveExternalAck(ackedMsgId: String, peerNodeId: String) {
        markDelivered(ackedMsgId, peerNodeId)
    }

    companion object {
        const val LEGACY_MAGIC = "LYBM1"
        const val MAGIC = "LYBM2"
        const val MSG_PORT = 49823
        const val DEFAULT_TTL = 3
        const val MAX_FILE_BYTES = 100L * 1024L * 1024L // 单文件上限 100MB
        const val FILE_SOCKET_TIMEOUT_MS = 180_000      // 大文件 3 分钟超时
        const val AUTO_RETRY_INTERVAL_MS = 8_000L
        const val MAX_AUTO_RETRIES = 3

        fun parseTargetIds(csv: String): Set<String> =
            csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        fun isTargetForMe(targetIds: Set<String>, myNodeId: String): Boolean =
            targetIds.isEmpty() || myNodeId in targetIds

        fun sanitizeFileName(raw: String): String = raw
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifBlank { "file.bin" }
            .take(80)
    }
}
