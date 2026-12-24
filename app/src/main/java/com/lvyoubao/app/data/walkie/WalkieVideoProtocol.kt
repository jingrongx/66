package com.lvyoubao.app.data.walkie

import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Wi-Fi / 公网中转 视频通话房间协议（纯标准 JVM，无平台依赖，可直接单元测试）。
 *
 * 设计要点：
 * - 支持 **单呼 / 多呼 / 群呼**，底层统一采用持久 **房间（Room）模型**：
 *   只要房间内还有设备或处于「常开值守」状态，其他设备可随时加入、随时退出；
 * - **占线识别**：信令与心跳携带 `activeRoomId`，精准区分「空闲 / 同房间 / 占线(其他房间)」；
 * - **低延迟视频分片**：单分片最大 1100 字节（低于以太网/Wi-Fi MTU 1500），避免 IP 分片丢包；
 * - **严格背压**：帧重组器仅保留极少数最新帧，绝不堆积卡顿。
 */
object WalkieVideoProtocol {

    const val VIDEO_UDP_PORT = 49824
    const val VIDEO_SIG_PORT = 49825
    const val MAGIC = "LYBV"
    const val VERSION: Byte = 1

    /** 单片载荷上限（字节），加上固定头后仍远低于 UDP MTU 1500 */
    const val MAX_CHUNK_BYTES = 1100

    /** 单帧允许最大分片数（约 210KB），支持高清清晰画面不丢帧且防异常包 OOM */
    const val MAX_CHUNKS_PER_FRAME = 192

    /** 呼叫模式 */
    const val MODE_SINGLE = "single"
    const val MODE_MULTI = "multi"
    const val MODE_GROUP = "group"

    /** 信令类型 */
    const val SIG_INVITE = "invite"     // 发起呼叫（单呼/多呼/群呼）
    const val SIG_JOIN = "join"         // 加入房间
    const val SIG_LEAVE = "leave"       // 退出房间（不影响其他人继续视频）
    const val SIG_STATE = "state"       // 周期性广播房间存活状态（支持随时加入 & 占线识别）
    const val SIG_BUSY = "busy"         // 被叫回复占线（含所在房间 ID）
    const val SIG_MIC_CTRL = "mic_ctrl" // 房主控麦信令（全员静音 / 解除全员静音 / 单人静音或开麦）

    /** 视频通话麦克风模式 */
    const val MIC_MODE_PTT = "ptt"      // 按住说话（默认，不占麦，可正常呼唤小源问答）
    const val MIC_MODE_VOX = "vox"      // 说话触发（声控免按，开口自动发声）
    const val MIC_MODE_OPEN = "open"    // 麦克风一直开启（常开自由麦）

    /** 房主控麦动作 */
    const val MIC_ACTION_MUTE_ALL = "mute_all"
    const val MIC_ACTION_UNMUTE_ALL = "unmute_all"
    const val MIC_ACTION_MUTE_ONE = "mute_one"
    const val MIC_ACTION_UNMUTE_ONE = "unmute_one"

    /** 占线判断结果 */
    sealed class BusyStatus {
        data object Available : BusyStatus()
        data object SameRoom : BusyStatus()
        data class BusyOtherRoom(val roomId: String, val roomName: String) : BusyStatus()
    }

    /** 房主控麦状态快照 */
    data class MicControlState(
        val allMuted: Boolean = false,
        val mutedIds: Set<String> = emptySet(),
        val unmutedIds: Set<String> = emptySet(),
        val version: Long = 0L,
    )

    /** 活跃视频房间信息 */
    data class VideoRoomInfo(
        val roomId: String,
        val roomName: String,
        val mode: String,
        val permanent: Boolean = false,
        val creatorId: String = "",
        val hostId: String = "",
        val allMuted: Boolean = false,
        val mutedIds: Set<String> = emptySet(),
        val unmutedIds: Set<String> = emptySet(),
        val micVersion: Long = 0L,
        val memberIds: Set<String> = emptySet(),
        val memberNames: Map<String, String> = emptyMap(),
        val updatedAt: Long = System.currentTimeMillis(),
    )

    /** 规范化麦克风模式（未知值回退为按住说话，保证安全不误占麦） */
    fun normalizeMicMode(mode: String): String = when (mode) {
        MIC_MODE_VOX -> MIC_MODE_VOX
        MIC_MODE_OPEN -> MIC_MODE_OPEN
        else -> MIC_MODE_PTT
    }

    /** 无论是否为常开房间，只要所有成员都已退出即应销毁该房间 */
    fun shouldRemoveRoom(memberIds: Set<String>): Boolean = memberIds.isEmpty()

    /**
     * 确定房间房主 ID：
     * 1. 若创建房间设备（creatorId）仍在房间内，始终优先保留/恢复其房主权限；
     * 2. 否则原临时房主仍在房间内则保留；
     * 3. 否则按成员 ID 字典序选举临时接任房主，保证多端无中心结果一致。
     */
    fun resolveHostId(
        currentHostId: String,
        memberIds: Set<String>,
        creatorId: String = "",
    ): String {
        if (creatorId.isNotBlank() && creatorId in memberIds) return creatorId
        if (currentHostId.isNotBlank() && currentHostId in memberIds) return currentHostId
        return memberIds.minOrNull().orEmpty()
    }

    /**
     * 判定是否接受远端传来的控麦状态快照（防旧包/乱序包导致静音与非静音疯狂切换）。
     */
    fun shouldAcceptMicControl(
        currentVersion: Long,
        incomingVersion: Long,
        isFromHost: Boolean,
    ): Boolean {
        if (!isFromHost) return false
        if (currentVersion <= 0L) return true
        return incomingVersion >= currentVersion
    }

    /**
     * 判定某位成员当前是否被房主静音：
     * - 房主本人不会被全员静音逻辑锁死；
     * - 在 `unmutedIds`（房主显式允许开麦）中的成员 -> 不静音；
     * - 在 `mutedIds`（房主显式静音）中的成员 -> 静音；
     * - 否则遵循 `allMuted` 全局开关。
     */
    fun isMemberHostMuted(
        hostId: String,
        memberId: String,
        allMuted: Boolean,
        mutedIds: Set<String>,
        unmutedIds: Set<String>,
    ): Boolean {
        if (memberId.isBlank()) return false
        if (hostId.isNotBlank() && memberId == hostId) return false
        if (memberId in unmutedIds) return false
        if (memberId in mutedIds) return true
        return allMuted
    }

    /** 应用一次房主控麦操作，返回新的控麦状态快照（附带单调递增版本号防回退） */
    fun applyMicControl(
        current: MicControlState,
        action: String,
        targetId: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): MicControlState {
        val nextVer = maxOf(current.version + 1L, nowMs)
        return when (action) {
            MIC_ACTION_MUTE_ALL -> MicControlState(
                allMuted = true,
                mutedIds = emptySet(),
                unmutedIds = emptySet(),
                version = nextVer,
            )
            MIC_ACTION_UNMUTE_ALL -> MicControlState(
                allMuted = false,
                mutedIds = emptySet(),
                unmutedIds = emptySet(),
                version = nextVer,
            )
            MIC_ACTION_MUTE_ONE -> if (targetId.isBlank()) current else current.copy(
                mutedIds = current.mutedIds + targetId,
                unmutedIds = current.unmutedIds - targetId,
                version = nextVer,
            )
            MIC_ACTION_UNMUTE_ONE -> if (targetId.isBlank()) current else current.copy(
                mutedIds = current.mutedIds - targetId,
                unmutedIds = current.unmutedIds + targetId,
                version = nextVer,
            )
            else -> current
        }
    }

    /** 远端节点视频状态（用于占线识别与列表展示） */
    data class PeerVideoPresence(
        val nodeId: String,
        val displayName: String,
        val activeRoomId: String,
        val roomName: String,
        val permanent: Boolean,
        val lastSeenAt: Long,
    )

    /** 解码后的单个视频 UDP 分片 */
    data class VideoChunk(
        val groupHash: Int,
        val roomHash: Int,
        val senderHash: Int,
        val frameId: Int,
        val chunkIndex: Int,
        val totalChunks: Int,
        val payload: ByteArray,
    )

    /** 规范化摄像头旋转角为 0 / 90 / 180 / 270 之一 */
    fun normalizeRotationDeg(deg: Int): Int {
        val m = ((deg % 360) + 360) % 360
        return ((m + 45) / 90 * 90) % 360
    }

    /**
     * 视频双通道滞回仲裁（防角标在 Wi-Fi 与公网中转之间疯狂跳动，同时避免公网旧帧覆盖 Wi-Fi 新帧）：
     * - 收到 `Wi-Fi` 帧时始终接受；
     * - 收到 `公网中转` 帧时，若 `holdMs`（默认 3500ms）内刚刚收到过 `Wi-Fi` 帧，则忽略该重复中转帧。
     */
    fun shouldAcceptVideoFrame(
        channel: String,
        lastWifiFrameAtMs: Long,
        nowMs: Long,
        holdMs: Long = 3_500L,
    ): Boolean {
        if (channel == "Wi-Fi") return true
        return lastWifiFrameAtMs <= 0L || (nowMs - lastWifiFrameAtMs) > holdMs
    }

    /**
     * 判定目标节点是否占线。
     * @param myRoomId 本机当前所在房间（空表示不在通话中）
     * @param peerPresence 目标节点的视频在线状态
     */
    fun checkBusyStatus(
        myRoomId: String,
        peerPresence: PeerVideoPresence?,
        nowMs: Long = System.currentTimeMillis(),
        staleMs: Long = 12_000L,
    ): BusyStatus {
        if (peerPresence == null || peerPresence.activeRoomId.isBlank()) return BusyStatus.Available
        if (nowMs - peerPresence.lastSeenAt > staleMs) return BusyStatus.Available
        return if (myRoomId.isNotBlank() && peerPresence.activeRoomId == myRoomId) {
            BusyStatus.SameRoom
        } else {
            BusyStatus.BusyOtherRoom(peerPresence.activeRoomId, peerPresence.roomName)
        }
    }

    /**
     * 将一帧 JPEG 数据切分为适合 UDP 传输的分片列表。
     */
    fun splitFrame(
        groupId: String,
        roomId: String,
        senderId: String,
        frameId: Int,
        jpegBytes: ByteArray,
    ): List<ByteArray> {
        if (jpegBytes.isEmpty()) return emptyList()
        val totalChunks = (jpegBytes.size + MAX_CHUNK_BYTES - 1) / MAX_CHUNK_BYTES
        if (totalChunks > MAX_CHUNKS_PER_FRAME) return emptyList()
        val gHash = WalkieTalkieProtocol.shortHash4("vg:$groupId")
        val rHash = WalkieTalkieProtocol.shortHash4("vr:$roomId")
        val sHash = WalkieTalkieProtocol.shortHash4(senderId)
        val out = ArrayList<ByteArray>(totalChunks)
        for (i in 0 until totalChunks) {
            val offset = i * MAX_CHUNK_BYTES
            val len = minOf(MAX_CHUNK_BYTES, jpegBytes.size - offset)
            val buf = ByteBuffer.allocate(24 + len)
            buf.put(MAGIC.toByteArray(Charsets.US_ASCII))
            buf.put(VERSION)
            buf.put(i.toByte())
            buf.put(totalChunks.toByte())
            buf.put(0.toByte()) // reserved
            buf.putInt(gHash)
            buf.putInt(rHash)
            buf.putInt(sHash)
            buf.putInt(frameId)
            buf.put(jpegBytes, offset, len)
            out.add(buf.array())
        }
        return out
    }

    /**
     * 解析单个 UDP 视频分片；任何校验失败返回 null。
     */
    fun decodeChunk(bytes: ByteArray, length: Int = bytes.size, expectedGroupId: String): VideoChunk? {
        if (length < 24 || length > bytes.size) return null
        return runCatching {
            val buf = ByteBuffer.wrap(bytes, 0, length)
            val magic = ByteArray(4)
            buf.get(magic)
            if (String(magic, Charsets.US_ASCII) != MAGIC) return@runCatching null
            if (buf.get() != VERSION) return@runCatching null
            val chunkIndex = buf.get().toInt() and 0xFF
            val totalChunks = buf.get().toInt() and 0xFF
            buf.get() // reserved
            if (totalChunks !in 1..MAX_CHUNKS_PER_FRAME || chunkIndex >= totalChunks) return@runCatching null
            val gHash = buf.int
            val expectedGHash = WalkieTalkieProtocol.shortHash4("vg:$expectedGroupId")
            if (gHash != expectedGHash) return@runCatching null
            val rHash = buf.int
            val sHash = buf.int
            val frameId = buf.int
            val payload = ByteArray(buf.remaining())
            buf.get(payload)
            VideoChunk(
                groupHash = gHash,
                roomHash = rHash,
                senderHash = sHash,
                frameId = frameId,
                chunkIndex = chunkIndex,
                totalChunks = totalChunks,
                payload = payload,
            )
        }.getOrNull()
    }

    /**
     * 低延迟视频帧重组器（线程安全）：
     * - 按 `(senderHash, roomHash)` 独立重组；
     * - 一旦收到更高序号的 `frameId` 且旧帧尚未收齐，立刻丢弃旧帧，确保画面绝不卡顿堆积。
     */
    class FrameAssembler {
        private class PendingFrame(
            val frameId: Int,
            val totalChunks: Int,
            val chunks: Array<ByteArray?> = arrayOfNulls(totalChunks),
            var received: Int = 0,
            val createdAt: Long = System.currentTimeMillis(),
        )

        private val pendingBySender = ConcurrentHashMap<Long, PendingFrame>()
        private val lastCompletedFrameId = ConcurrentHashMap<Long, Int>()
        private val lastCompletedAtMs = ConcurrentHashMap<Long, Long>()

        /** 主动重置指定发送者在某房间的重组与帧号状态（新加入/重连/退出时调用） */
        fun resetSender(roomHash: Int, senderHash: Int) {
            val key = (roomHash.toLong() shl 32) or (senderHash.toLong() and 0xFFFFFFFFL)
            synchronized(this) {
                pendingBySender.remove(key)
                lastCompletedFrameId.remove(key)
                lastCompletedAtMs.remove(key)
            }
        }

        /**
         * 喂入一个分片。若本分片正好收齐一整帧，返回完整 JPEG 字节数组；否则返回 null。
         * 支持重连/重启设备后 frameId 归零自动恢复（超过 2.5s 无帧视为新会话）。
         */
        fun addChunk(chunk: VideoChunk, nowMs: Long = System.currentTimeMillis()): ByteArray? {
            val key = (chunk.roomHash.toLong() shl 32) or (chunk.senderHash.toLong() and 0xFFFFFFFFL)
            synchronized(this) {
                val lastTime = lastCompletedAtMs[key] ?: 0L
                val isStaleSession = lastTime > 0L && (nowMs - lastTime) > SESSION_RESET_MS
                if (isStaleSession) {
                    // 超过 2.5s 无新帧，视为新加入/重连会话：立刻清空旧帧号与旧时间戳，防止后续分片重复重建 PendingFrame
                    lastCompletedFrameId.remove(key)
                    lastCompletedAtMs.remove(key)
                }
                val lastDone = lastCompletedFrameId[key]
                if (lastDone != null && chunk.frameId <= lastDone && (lastDone - chunk.frameId) < 10000) {
                    return null // 活跃会话内的过时分片才丢弃
                }
                val cur = pendingBySender[key]
                val pf = if (
                    cur == null ||
                    isStaleSession ||
                    (nowMs - cur.createdAt) > SESSION_RESET_MS ||
                    chunk.frameId > cur.frameId ||
                    (cur.frameId - chunk.frameId) > 10000
                ) {
                    PendingFrame(frameId = chunk.frameId, totalChunks = chunk.totalChunks, createdAt = nowMs).also {
                        pendingBySender[key] = it
                    }
                } else if (cur.frameId == chunk.frameId) {
                    cur
                } else {
                    return null
                }
                if (chunk.chunkIndex >= pf.chunks.size) return null
                if (pf.chunks[chunk.chunkIndex] == null) {
                    pf.chunks[chunk.chunkIndex] = chunk.payload
                    pf.received++
                }
                if (pf.received >= pf.totalChunks) {
                    pendingBySender.remove(key)
                    lastCompletedFrameId[key] = pf.frameId
                    lastCompletedAtMs[key] = nowMs
                    var totalSize = 0
                    for (c in pf.chunks) totalSize += c?.size ?: 0
                    val full = ByteArray(totalSize)
                    var pos = 0
                    for (c in pf.chunks) {
                        if (c != null) {
                            System.arraycopy(c, 0, full, pos, c.size)
                            pos += c.size
                        }
                    }
                    return full
                }
                return null
            }
        }

        fun clear() {
            synchronized(this) {
                pendingBySender.clear()
                lastCompletedFrameId.clear()
                lastCompletedAtMs.clear()
            }
        }

        companion object {
            /** 超过 2.5 秒无新帧视为新加入/重连会话，允许 frameId 重新计数 */
            const val SESSION_RESET_MS = 2_500L
        }
    }
}
