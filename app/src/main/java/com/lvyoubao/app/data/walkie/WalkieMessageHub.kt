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
 * - 纯标准 Java Socket，兼容原生 Android 与鸿蒙系统（卓易通 / HarmonyOS APK）；
 * - 每条消息带 msgId 去重与 ttl 多跳转发，无中心服务器，每台设备都可自动中继；
 * - 接收的附件保存到 app 内部 `filesDir/walkie_files/`，不申请外部存储大权限。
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
        /** 送达状态（仅我发出的消息）：0=发送中/仅本机(灰✓) / 1=已发出待确认(灰✓✓) / 2=对方已确认送达(绿✓✓) */
        val deliveryState: Int = 0,
        val deliveredTo: Set<String> = emptySet(),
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
    @Volatile private var running = false
    @Volatile private var groupId = ""
    @Volatile private var groupToken = ""
    @Volatile private var myNodeId = ""
    @Volatile private var myDisplayName = ""
    @Volatile private var relayEnabled = true
    @Volatile private var peerIpsProvider: () -> List<String> = { emptyList() }
    @Volatile private var localIpProvider: () -> String = { "" }

    fun start(
        groupId: String,
        groupToken: String,
        nodeId: String,
        displayName: String,
        relayEnabled: Boolean,
        localIpProvider: () -> String,
        peerIpsProvider: () -> List<String>,
    ) {
        this.groupId = groupId
        this.groupToken = groupToken
        this.myNodeId = nodeId
        this.myDisplayName = displayName
        this.relayEnabled = relayEnabled
        this.localIpProvider = localIpProvider
        this.peerIpsProvider = peerIpsProvider
        if (running && serverSocket != null && !serverSocket!!.isClosed) return
        stop()
        running = true
        acceptJob = scope.launch {
            runCatching {
                val srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(MSG_PORT))
                }
                serverSocket = srv
                while (isActive && running && !srv.isClosed) {
                    val client = srv.accept()
                    scope.launch { handleIncoming(client) }
                }
            }.onFailure { e ->
                if (running) LogStore.log("walkie_msg", "消息端口监听失败：${e.message}")
            }
        }
    }

    fun updateRelayEnabled(enabled: Boolean) {
        relayEnabled = enabled
    }

    fun stop() {
        running = false
        acceptJob?.cancel(); acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    /** 发送文字消息给所有同组在线队友 */
    fun sendText(rawText: String) {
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
            deliveryState = 0,
        )
        appendMessage(item)
        scope.launch {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val targets = peerIpsProvider().filter { it.isNotBlank() && it != localIpProvider() }
            if (targets.isEmpty()) {
                _status.value = "当前暂无在线队友，消息仅保存在本机"
                return@launch
            }
            var okCount = 0
            targets.forEach { ip ->
                if (sendBytesToIp(ip, id, "text", "", "text/plain", DEFAULT_TTL, 0, bytes)) okCount++
            }
            if (okCount > 0) markSent(id)
            _status.value = if (okCount > 0) null else "发送失败：无法连接队友"
        }
    }

    /** 批量发送图片 / 视频 / 文件（支持一次选择多张图片） */
    fun sendUris(uris: List<Uri>, fallbackKind: String) {
        if (uris.isEmpty()) return
        scope.launch {
            uris.forEach { uri ->
                sendSingleUri(uri, fallbackKind)
            }
        }
    }

    private fun sendSingleUri(uri: Uri, fallbackKind: String) {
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
                deliveryState = 0,
            )
            appendMessage(item)
            val targets = peerIpsProvider().filter { it.isNotBlank() && it != localIpProvider() }
            var okCount = 0
            targets.forEach { ip ->
                if (sendFileToIp(ip, id, kind, safeName, mime, DEFAULT_TTL, 0, localFile)) okCount++
            }
            if (okCount > 0) markSent(id)
            _status.value = if (targets.isEmpty()) "已保存到本机，暂无在线队友" else if (okCount == 0) "附件「$safeName」发送失败" else null
        }.onFailure { e ->
            _status.value = "读取或发送文件失败：${e.message}"
        }
    }

    private fun handleIncoming(sock: Socket) {
        val srcIp = sock.inetAddress?.hostAddress.orEmpty()
        var tempFile: File? = null
        try {
            sock.soTimeout = 30_000
            val dis = DataInputStream(BufferedInputStream(sock.getInputStream()))
            val magic = dis.readUTF()
            if (magic != MAGIC) return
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
            val payloadSize = dis.readLong()
            if (payloadSize < 0 || payloadSize > MAX_FILE_BYTES) return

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
                        sendBytesToIp(ip, msgId, "ack", "", "text/plain", ttl - 1, hops + 1, buf, senderId, senderName)
                    }
                }
                return
            }
            if (kind == "text") {
                val buf = ByteArray(payloadSize.toInt())
                dis.readFully(buf)
                if (isDup) return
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
                    ),
                )
                // 回发真实送达回执（ACK）给来源与邻居（支持中继回传）
                sendAck(msgId, srcIp)
                if (relayEnabled && ttl > 1) {
                    val fwdTargets = peerIpsProvider().filter { it != srcIp && it != localIpProvider() }
                    fwdTargets.forEach { ip ->
                        sendBytesToIp(ip, msgId, "text", "", mime, ttl - 1, hops + 1, buf, senderId, senderName)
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
                    ),
                )
                // 完整落盘后才回发真实送达回执（ACK）
                sendAck(msgId, srcIp)
                if (relayEnabled && ttl > 1) {
                    val fwdTargets = peerIpsProvider().filter { it != srcIp && it != localIpProvider() }
                    fwdTargets.forEach { ip ->
                        sendFileToIp(ip, msgId, kind, safeName, mime, ttl - 1, hops + 1, dest, senderId, senderName)
                    }
                }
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
        bytes: ByteArray,
        senderId: String = myNodeId,
        senderName: String = myDisplayName,
    ): Boolean = runCatching {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(ip, MSG_PORT), 4000)
            sock.soTimeout = 15_000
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
        file: File,
        senderId: String = myNodeId,
        senderName: String = myDisplayName,
    ): Boolean = runCatching {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(ip, MSG_PORT), 4000)
            sock.soTimeout = 60_000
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
                sendBytesToIp(ip, ackId, "ack", "", "text/plain", DEFAULT_TTL, 0, payload)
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

    companion object {
        const val MAGIC = "LYBM1"
        const val MSG_PORT = 49823
        const val DEFAULT_TTL = 3
        const val MAX_FILE_BYTES = 100L * 1024L * 1024L // 单文件上限 100MB

        fun sanitizeFileName(raw: String): String = raw
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifBlank { "file.bin" }
            .take(80)
    }
}
