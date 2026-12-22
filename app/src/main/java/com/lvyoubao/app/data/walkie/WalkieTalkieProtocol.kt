package com.lvyoubao.app.data.walkie

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.UUID
import kotlin.random.Random

/**
 * Wi-Fi 对讲机协议（纯标准 JVM，无任何谷歌/私有 API 依赖，兼容安卓 API 21+ 与鸿蒙系统）。
 *
 * 特点：
 * - 无中心服务器，每台设备同时是收发端与 Mesh 中继节点；
 * - 二进制紧凑帧头（16kHz / 16-bit / Mono，40ms 音频帧仅 1280B，低于 UDP MTU 1500 不分片）；
 * - groupId + authTag（SHA-256 截断）防串台；
 * - msgId 去重滑动窗口 + ttl（默认 3 跳）防广播风暴。
 */
object WalkieTalkieProtocol {

    const val MAGIC = "LYBW"
    const val VERSION: Byte = 1
    const val DEFAULT_TTL: Int = 3
    const val MAX_TTL: Int = 5

    const val UDP_PORT = 49821
    const val TCP_PORT = 49822

    const val SAMPLE_RATE = 16000
    const val FRAME_SAMPLES = 640              // 40ms @ 16kHz
    const val FRAME_BYTES = FRAME_SAMPLES * 2  // 1280 bytes PCM16

    const val TYPE_HELLO: Byte = 1
    const val TYPE_AUDIO: Byte = 2
    const val TYPE_AUDIO_END: Byte = 3
    const val TYPE_BYE: Byte = 4

    private const val QR_PREFIX = "lvyoubao://walkie/"

    data class Packet(
        val type: Byte,
        val ttl: Int,
        val hops: Int,
        val groupId: String,
        val msgId: Long,
        val senderId: String,
        val senderName: String,
        val senderTcpPort: Int,
        val seq: Int,
        val payload: ByteArray,
    )

    data class PairInvite(
        val groupId: String,
        val token: String,
        val host: String = "",
        val tcpPort: Int = TCP_PORT,
        val qrContent: String,
    )

    /** 在线队友信息 */
    data class PeerInfo(
        val nodeId: String,
        val displayName: String,
        val ip: String,
        val tcpPort: Int,
        val hops: Int,
        val lastSeenAt: Long,
        val speaking: Boolean = false,
        val lat: Double? = null,
        val lon: Double? = null,
        val accuracyM: Float = -1f,
        val locSource: String = "", // "卫星" / "Wi-Fi辅助" / ""
        val locationAt: Long = 0L,
    )

    /** 定位载荷：20 字节（lat:8 + lon:8 + accuracyM:4），向后兼容旧版 16 字节与空 payload */
    fun encodeLocationPayload(lat: Double?, lon: Double?, accuracyM: Float = -1f): ByteArray {
        if (lat == null || lon == null || (lat == 0.0 && lon == 0.0)) return ByteArray(0)
        return ByteBuffer.allocate(20).putDouble(lat).putDouble(lon).putFloat(accuracyM).array()
    }

    /** 解析定位载荷，返回 Triple(lat, lon, accuracyM) */
    fun decodeLocationPayloadExt(payload: ByteArray): Triple<Double, Double, Float>? {
        if (payload.size < 16) return null
        val buf = ByteBuffer.wrap(payload)
        val lat = buf.double
        val lon = buf.double
        val acc = if (payload.size >= 20) buf.float else -1f
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (lat == 0.0 && lon == 0.0) return null
        return Triple(lat, lon, acc)
    }

    /** 解析心跳 payload 中的真实 GPS 坐标（兼容旧调用） */
    fun decodeLocationPayload(payload: ByteArray): Pair<Double, Double>? =
        decodeLocationPayloadExt(payload)?.let { it.first to it.second }

    /** 根据真实 Wi-Fi RSSI（dBm）估算同热点粗略距离等级（不编造精确米数） */
    fun rssiRangeLabel(rssiDbm: Int): String = when {
        rssiDbm >= -50 -> "Wi-Fi极近(<3m)"
        rssiDbm >= -65 -> "Wi-Fi较近(约3~10m)"
        rssiDbm >= -80 -> "Wi-Fi较远(>10m)"
        else -> "Wi-Fi信号弱"
    }

    // ==================== BLE 蓝牙低功耗控制面紧凑帧（22 字节） ====================
    const val BLE_COMPANY_ID = 0xFFFF
    const val BLE_FRAME_SIZE = 22
    const val BLE_TYPE_LOC: Int = 1

    /**
     * BLE 零连接多跳位置接力帧（严格 22 字节，直接放入 Manufacturer Specific Data，
     * 低于 Legacy Advertising 31 字节限制，兼容 Android 5.1+ 与鸿蒙）。
     */
    data class BleRelayFrame(
        val groupHash: Int,
        val type: Int,
        val ttl: Int,
        val hops: Int,
        val msgId: Int,
        val nodeHash: Int,
        val lat: Double,
        val lon: Double,
        val accuracyM: Int, // 0..254 表示米数，255 表示无定位/未知
    )

    fun shortHash4(text: String): Int {
        val d = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return ByteBuffer.wrap(d, 0, 4).int
    }

    fun encodeBleFrame(frame: BleRelayFrame): ByteArray {
        val meta = ((frame.type and 0x03) shl 6) or
            ((frame.ttl.coerceIn(0, 7) and 0x07) shl 3) or
            (frame.hops.coerceIn(0, 7) and 0x07)
        val latE6 = (frame.lat * 1_000_000.0).toInt()
        val lonE6 = (frame.lon * 1_000_000.0).toInt()
        val accByte = frame.accuracyM.coerceIn(0, 255).toByte()
        return ByteBuffer.allocate(BLE_FRAME_SIZE)
            .putInt(frame.groupHash)
            .put(meta.toByte())
            .putInt(frame.msgId)
            .putInt(frame.nodeHash)
            .putInt(latE6)
            .putInt(lonE6)
            .put(accByte)
            .array()
    }

    fun decodeBleFrame(bytes: ByteArray, expectedGroupHash: Int): BleRelayFrame? {
        if (bytes.size < BLE_FRAME_SIZE) return null
        return runCatching {
            val buf = ByteBuffer.wrap(bytes, 0, BLE_FRAME_SIZE)
            val gHash = buf.int
            if (gHash != expectedGroupHash) return@runCatching null
            val meta = buf.get().toInt() and 0xFF
            val type = (meta ushr 6) and 0x03
            val ttl = (meta ushr 3) and 0x07
            val hops = meta and 0x07
            val msgId = buf.int
            val nodeHash = buf.int
            val lat = buf.int / 1_000_000.0
            val lon = buf.int / 1_000_000.0
            val acc = buf.get().toInt() and 0xFF
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return@runCatching null
            BleRelayFrame(
                groupHash = gHash,
                type = type,
                ttl = ttl,
                hops = hops,
                msgId = msgId,
                nodeHash = nodeHash,
                lat = lat,
                lon = lon,
                accuracyM = acc,
            )
        }.getOrNull()
    }

    /** 方位角转 8 方位中文（0°=正北，90°=正东） */
    fun bearingLabel(deg: Float): String {
        val d = ((deg % 360f) + 360f) % 360f
        return when {
            d < 22.5f || d >= 337.5f -> "正北"
            d < 67.5f -> "东北"
            d < 112.5f -> "正东"
            d < 157.5f -> "东南"
            d < 202.5f -> "正南"
            d < 247.5f -> "西南"
            d < 292.5f -> "正西"
            else -> "西北"
        }
    }

    fun newNodeId(): String = UUID.randomUUID().toString().replace("-", "").take(10)

    fun newGroupId(): String = Random.nextInt(100000, 999999).toString()

    fun newToken(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return buildString(8) { repeat(8) { append(chars[Random.nextInt(chars.length)]) } }
    }

    /** 生成友好的默认设备名称 + 两位编号（如：山岚-07） */
    fun generateDeviceLabel(): Pair<String, Int> {
        val prefixes = listOf("山岚", "青松", "云帆", "松风", "溪行", "远山", "晴川", "清泉", "星途", "林间")
        val name = prefixes[Random.nextInt(prefixes.size)]
        val num = Random.nextInt(1, 100)
        return name to num
    }

    fun formatLabel(name: String, number: Int): String {
        val clean = name.trim().ifBlank { "对讲机" }.take(12)
        val n = number.coerceIn(1, 999)
        return if (n < 10) "$clean-0$n" else "$clean-$n"
    }

    /** 若同组在线队友已占用本机编号，建议一个不冲突的最小编号 */
    fun resolveConflictNumber(preferred: Int, existingLabels: Collection<String>): Int {
        val used = existingLabels.mapNotNull { lbl ->
            lbl.substringAfterLast('-', "").toIntOrNull()
        }.toSet()
        if (preferred !in used) return preferred.coerceIn(1, 999)
        for (i in 1..99) {
            if (i !in used) return i
        }
        return preferred.coerceIn(1, 999)
    }

    /** 生成配对二维码内容 */
    fun buildQr(groupId: String, token: String, host: String = "", tcpPort: Int = TCP_PORT): String {
        val g = groupId.trim()
        val t = token.trim()
        val base = "$QR_PREFIX?g=$g&t=$t&p=$tcpPort"
        return if (host.isNotBlank()) "$base&h=$host" else base
    }

    /** 解析配对二维码内容 */
    fun parseQr(content: String): PairInvite? {
        if (!content.startsWith(QR_PREFIX)) return null
        val query = content.substringAfter('?', "")
        var g = ""
        var t = ""
        var h = ""
        var p = TCP_PORT
        query.split('&').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) return@forEach
            val k = pair.substring(0, idx)
            val v = pair.substring(idx + 1)
            when (k) {
                "g" -> g = v
                "t" -> t = v
                "h" -> h = v
                "p" -> p = v.toIntOrNull()?.takeIf { it in 1..65535 } ?: TCP_PORT
            }
        }
        if (g.isBlank() || t.isBlank()) return null
        return PairInvite(groupId = g, token = t, host = h, tcpPort = p, qrContent = content)
    }

    private fun groupHash(groupId: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest("g:$groupId".toByteArray(Charsets.UTF_8)).copyOf(8)

    private fun authTag(groupId: String, token: String, msgId: Long, type: Byte, seq: Int): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(groupId.toByteArray(Charsets.UTF_8))
        md.update(':'.code.toByte())
        md.update(token.toByteArray(Charsets.UTF_8))
        md.update(':'.code.toByte())
        md.update(msgId.toString().toByteArray(Charsets.UTF_8))
        md.update(':'.code.toByte())
        md.update(type)
        md.update(seq.toString().toByteArray(Charsets.UTF_8))
        return md.digest().copyOf(8)
    }

    /** 编码为二进制字节数组 */
    fun encode(packet: Packet, token: String): ByteArray {
        val senderIdBytes = packet.senderId.toByteArray(Charsets.UTF_8).let { if (it.size > 32) it.copyOf(32) else it }
        val senderNameBytes = packet.senderName.toByteArray(Charsets.UTF_8).let { if (it.size > 48) it.copyOf(48) else it }
        val gHash = groupHash(packet.groupId)
        val tag = authTag(packet.groupId, token, packet.msgId, packet.type, packet.seq)
        val payload = packet.payload
        val total = 4 + 1 + 1 + 1 + 1 + 8 + 8 + 8 + 1 + senderIdBytes.size + 1 + senderNameBytes.size + 2 + 4 + 2 + payload.size
        val buf = ByteBuffer.allocate(total)
        buf.put(MAGIC.toByteArray(Charsets.US_ASCII))
        buf.put(VERSION)
        buf.put(packet.type)
        buf.put(packet.ttl.coerceIn(0, MAX_TTL).toByte())
        buf.put(packet.hops.coerceIn(0, 127).toByte())
        buf.put(gHash)
        buf.put(tag)
        buf.putLong(packet.msgId)
        buf.put(senderIdBytes.size.toByte())
        buf.put(senderIdBytes)
        buf.put(senderNameBytes.size.toByte())
        buf.put(senderNameBytes)
        buf.putShort(packet.senderTcpPort.toShort())
        buf.putInt(packet.seq)
        buf.putShort(payload.size.toShort())
        buf.put(payload)
        return buf.array()
    }

    /**
     * 解码并校验群组 ID 与认证标签。
     * 任何魔数不符、版本不符、群组不匹配、口令错误、长度越界的包一律返回 null。
     */
    fun decode(bytes: ByteArray, length: Int = bytes.size, expectedGroupId: String, token: String): Packet? {
        if (length < 40 || length > bytes.size) return null
        return runCatching {
            val buf = ByteBuffer.wrap(bytes, 0, length)
            val magic = ByteArray(4)
            buf.get(magic)
            if (String(magic, Charsets.US_ASCII) != MAGIC) return@runCatching null
            val ver = buf.get()
            if (ver != VERSION) return@runCatching null
            val type = buf.get()
            val ttl = buf.get().toInt() and 0xFF
            val hops = buf.get().toInt() and 0xFF
            val gHash = ByteArray(8)
            buf.get(gHash)
            if (!gHash.contentEquals(groupHash(expectedGroupId))) return@runCatching null
            val tag = ByteArray(8)
            buf.get(tag)
            val msgId = buf.long
            val sidLen = buf.get().toInt() and 0xFF
            if (sidLen > buf.remaining()) return@runCatching null
            val sidBytes = ByteArray(sidLen)
            buf.get(sidBytes)
            val snameLen = buf.get().toInt() and 0xFF
            if (snameLen > buf.remaining()) return@runCatching null
            val snameBytes = ByteArray(snameLen)
            buf.get(snameBytes)
            if (buf.remaining() < 8) return@runCatching null
            val tcpPort = buf.short.toInt() and 0xFFFF
            val seq = buf.int
            val payloadLen = buf.short.toInt() and 0xFFFF
            if (payloadLen > buf.remaining()) return@runCatching null
            val payload = ByteArray(payloadLen)
            buf.get(payload)
            val expectedTag = authTag(expectedGroupId, token, msgId, type, seq)
            if (!tag.contentEquals(expectedTag)) return@runCatching null
            Packet(
                type = type,
                ttl = ttl,
                hops = hops,
                groupId = expectedGroupId,
                msgId = msgId,
                senderId = String(sidBytes, Charsets.UTF_8),
                senderName = String(snameBytes, Charsets.UTF_8),
                senderTcpPort = tcpPort,
                seq = seq,
                payload = payload,
            )
        }.getOrNull()
    }

    /** 是否应作为中继节点继续转发（避免广播风暴：ttl > 1 且开启中继） */
    fun shouldRelay(packet: Packet, relayEnabled: Boolean, isDuplicate: Boolean, isFromSelf: Boolean): Boolean =
        relayEnabled && !isDuplicate && !isFromSelf && packet.ttl > 1

    /** 生成中继副本：TTL 减 1、跳数加 1 */
    fun relayCopy(packet: Packet): Packet =
        packet.copy(ttl = (packet.ttl - 1).coerceAtLeast(0), hops = packet.hops + 1)

    /** 线程安全的去重滑动窗口 */
    class SeenCache(private val maxSize: Int = 512) {
        private val map = object : LinkedHashMap<Long, Boolean>(maxSize, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?): Boolean =
                size > maxSize
        }

        /** 若是首次见到该 msgId 返回 true 并记录；已见过返回 false */
        @Synchronized
        fun markIfNew(msgId: Long): Boolean {
            if (map.containsKey(msgId)) return false
            map[msgId] = true
            return true
        }

        @Synchronized
        fun clear() {
            map.clear()
        }
    }
}
