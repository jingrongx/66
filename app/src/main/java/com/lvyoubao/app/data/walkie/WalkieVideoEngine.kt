package com.lvyoubao.app.data.walkie

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Size
import com.lvyoubao.app.data.LogStore
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.BusyStatus
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.FrameAssembler
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_ACTION_MUTE_ALL
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_ACTION_MUTE_ONE
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_ACTION_UNMUTE_ALL
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_ACTION_UNMUTE_ONE
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_MODE_PTT
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MODE_GROUP
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MODE_MULTI
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MODE_SINGLE
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MicControlState
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.PeerVideoPresence
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.SIG_BUSY
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.SIG_INVITE
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.SIG_JOIN
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.SIG_LEAVE
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.SIG_MIC_CTRL
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.SIG_STATE
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.VIDEO_SIG_PORT
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.VIDEO_UDP_PORT
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.VideoRoomInfo
import com.lvyoubao.app.ui.spark.CameraSnapshotHelper
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Wi-Fi / 公网中转 多人视频通话引擎（低延迟、防卡顿、持久房间模型）。
 *
 * 核心能力：
 * - 单呼 / 多呼 / 群呼统一基于 roomId；
 * - 占线识别：准确判断目标节点空闲、同房间、或正在其他房间通话；
 * - 永久房间 / 常开值守：成员可随时加入、随时退出，退出不影响他人继续视频；
 * - 双通道智能选路：局域网 Wi-Fi（UDP 49824 + TCP 49825）优先，自动协同互联网中转；
 * - 严格背压（Latest-Frame Conflated Buffer）：丢弃过期帧，全流程低延迟不卡顿；
 * - 多画面宫格：维护每位远端成员的实时 Bitmap、通道标签与帧率。
 */
class WalkieVideoEngine(
    private val context: Context,
    private val localBroadcastsProvider: () -> List<InetAddress>,
    private val peerIpsProvider: () -> List<String>,
    private val internetRelay: WalkieInternetRelay,
) {
    /** 单路远端视频流状态 */
    data class RemoteStream(
        val senderId: String,
        val senderName: String,
        val bitmap: Bitmap,
        val channel: String,      // "Wi-Fi" / "公网中转"
        val fps: Int,
        val updatedAt: Long,
        val batteryPct: Int = -1, // 0..100，-1 表示未知/旧版未上报
        val charging: Boolean = false,
        val hostMuted: Boolean = false,
    )

    /** 收到的视频来电邀请 */
    data class IncomingCall(
        val roomId: String,
        val roomName: String,
        val mode: String,
        val callerId: String,
        val callerName: String,
        val permanent: Boolean,
        val ts: Long,
    )

    /** 引擎对外 UI 状态 */
    data class UiState(
        val inCall: Boolean = false,
        val roomId: String = "",
        val roomName: String = "",
        val mode: String = MODE_GROUP,
        val cameraEnabled: Boolean = true,
        val useFrontCamera: Boolean = true,
        val manualRotationDeg: Int = 0,           // 用户手动额外旋转角（0/90/180/270）
        val manualMirror: Boolean = false,        // 用户手动额外水平镜像
        val permanentMode: Boolean = false,       // 常开值守：屏幕常亮，可随时加入退出
        val micMode: String = MIC_MODE_PTT,       // 当前麦克风模式：ptt 按住说话 / vox 说话触发 / open 常开
        val creatorId: String = "",               // 创建该房间的设备 ID（退出重进仍自动恢复房主权限）
        val hostId: String = "",                  // 当前房间房主 ID
        val isHost: Boolean = false,              // 本机是否为房主
        val allMuted: Boolean = false,            // 房主是否开启全员静音
        val hostMutedIds: Set<String> = emptySet(),
        val hostUnmutedIds: Set<String> = emptySet(),
        val micVersion: Long = 0L,                // 控麦状态单调递增版本号（防乱序回退/疯狂切换）
        val hostMutedMe: Boolean = false,         // 本机当前是否被房主静音
        val localFrame: Bitmap? = null,
        val localFps: Int = 0,
        val localBatteryPct: Int = -1,
        val localCharging: Boolean = false,
        val remoteStreams: Map<String, RemoteStream> = emptyMap(),
        val activeRooms: List<VideoRoomInfo> = emptyList(),
        val peerPresences: Map<String, PeerVideoPresence> = emptyMap(),
        val incomingCall: IncomingCall? = null,
        val busyNotice: String? = null,
        val busyTargetRoomId: String? = null,
        val busyTargetRoomName: String? = null,
        val transportHint: String = "Wi-Fi 优先",
        val error: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val assembler = FrameAssembler()
    // 使用时间戳低位作为初始 frameId，避免重开 App/重新加入房间时 frameId 从 1 开始被老设备误丢弃
    private val frameIdGen = AtomicInteger(((System.currentTimeMillis() / 100L) and 0x3FFFFFFFL).toInt())
    private val seenSigIds = ConcurrentHashMap.newKeySet<String>()

    /** 最新待发送 JPEG 帧覆盖槽（绝不排队堆积） */
    private val latestTxJpeg = AtomicReference<ByteArray?>(null)

    /** senderHash -> (senderId, senderName) 映射，便于 UDP 分片极速归属 */
    private val senderHashMap = ConcurrentHashMap<Int, Pair<String, String>>()
    /** 通过局域网 TCP 信令或 UDP 包直接学习到的队友真实局域网 IP（避免 peersMap 被“公网中转”覆盖后错失 Wi-Fi 直连） */
    private val peerLanIps = ConcurrentHashMap<String, String>()
    private val peerPresences = ConcurrentHashMap<String, PeerVideoPresence>()
    private val roomsMap = ConcurrentHashMap<String, VideoRoomInfo>()
    private val streamFpsCounters = ConcurrentHashMap<String, Pair<Long, Int>>() // id -> (windowStart, count)
    /** 远端成员近期离开时间（防迟到 SIG_STATE / video_frame 让已退出房间复活） */
    private val recentlyLeftAt = ConcurrentHashMap<String, Long>()
    /** 本机创建过的房间 ID 集合（退出房间后再次进入仍自动恢复房主权限） */
    private val createdRoomIds = ConcurrentHashMap.newKeySet<String>()
    /** 本机被房主静音状态变化回调，由 WalkieTalkieEngine 联动阻断/恢复采集 */
    var onHostMutedChanged: ((Boolean) -> Unit)? = null
    @Volatile private var lastNotifiedHostMuted = false
    /** 远端设备真实电量与充电状态缓存（senderId -> Pair(batteryPct, charging)） */
    private val peerBatteryMap = ConcurrentHashMap<String, Pair<Int, Boolean>>()
    /** 每个远端发送者最近一次收到 Wi-Fi 直连帧的时间戳（用于通道滞回锁定，防角标疯狂跳动） */
    private val lastWifiFrameAt = ConcurrentHashMap<String, Long>()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    @Volatile private var running = false
    @Volatile private var groupId = ""
    @Volatile private var groupToken = ""
    @Volatile private var nodeId = ""
    @Volatile private var displayName = ""

    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var sigServer: ServerSocket? = null
    private var udpRxJob: Job? = null
    private var sigAcceptJob: Job? = null
    private var stateBroadcastJob: Job? = null
    private var txLoopJob: Job? = null

    // Camera2 相关
    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    @Volatile private var lastCaptureAtMs = 0L
    @Volatile private var txFrameCount = 0
    @Volatile private var txFpsWindowStart = 0L

    private val flippedModels = setOf("visbot")

    fun startService(groupId: String, groupToken: String, nodeId: String, displayName: String) {
        this.groupId = groupId
        this.groupToken = groupToken
        this.nodeId = nodeId
        this.displayName = displayName
        if (running) return
        running = true
        seenSigIds.clear()
        peerPresences.clear()
        peerLanIps.clear()
        roomsMap.clear()
        assembler.clear()
        startSockets()
        startStateBroadcast()
        LogStore.log("walkie_video", "视频通话服务已启动 node=$displayName")
    }

    fun stopService() {
        if (!running) return
        leaveRoom()
        running = false
        udpRxJob?.cancel(); udpRxJob = null
        sigAcceptJob?.cancel(); sigAcceptJob = null
        stateBroadcastJob?.cancel(); stateBroadcastJob = null
        txLoopJob?.cancel(); txLoopJob = null
        runCatching { udpSocket?.close() }; udpSocket = null
        runCatching { sigServer?.close() }; sigServer = null
        peerPresences.clear()
        peerLanIps.clear()
        roomsMap.clear()
        recentlyLeftAt.clear()
        createdRoomIds.clear()
        lastWifiFrameAt.clear()
        assembler.clear()
        notifyHostMutedIfChanged(false)
        _state.value = UiState()
    }

    /**
     * 发起视频呼叫（单呼 / 多呼 / 群呼）。
     * 自动进行占线识别：单呼时若对方已在另一个视频房间中，弹出提示并支持一键「加入对方通话」。
     */
    fun startCall(
        mode: String,
        targetPeerIds: Set<String> = emptySet(),
        permanent: Boolean = false,
        customRoomName: String = "",
    ) {
        if (!running) {
            _state.update { it.copy(error = "请先开启对讲机服务") }
            return
        }
        val st = _state.value
        val curRoomId = st.roomId
        val now = System.currentTimeMillis()

        // 单呼占线识别
        if (mode == MODE_SINGLE && targetPeerIds.size == 1) {
            val tid = targetPeerIds.first()
            val presence = peerPresences[tid]
            when (val busy = WalkieVideoProtocol.checkBusyStatus(curRoomId, presence, now)) {
                is BusyStatus.BusyOtherRoom -> {
                    val peerName = presence?.displayName ?: "对方"
                    _state.update {
                        it.copy(
                            busyNotice = "$peerName 正在「${busy.roomName.ifBlank { "视频通话" }}」中（占线），可直接加入对方通话",
                            busyTargetRoomId = busy.roomId,
                            busyTargetRoomName = busy.roomName,
                        )
                    }
                    return
                }
                is BusyStatus.SameRoom -> {
                    _state.update { it.copy(busyNotice = "对方已经在当前视频房间中") }
                    return
                }
                BusyStatus.Available -> Unit
            }
        }

        val roomId = "v_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        val roomName = customRoomName.ifBlank {
            when (mode) {
                MODE_SINGLE -> "${displayName}的私密视频"
                MODE_MULTI -> "${displayName}的多人视频"
                else -> if (permanent) "${displayName}的常开直播" else "${displayName}的群视频"
            }
        }

        createdRoomIds.add(roomId)
        enterRoom(
            roomId = roomId,
            roomName = roomName,
            mode = mode,
            permanent = permanent,
            initialCreatorId = nodeId,
            initialHostId = nodeId,
            initialMicCtrl = MicControlState(),
        )

        // 发送邀请信令
        val targetsStr = targetPeerIds.joinToString(",")
        broadcastSignal(
            type = SIG_INVITE,
            roomId = roomId,
            roomName = roomName,
            mode = mode,
            permanent = permanent,
            targetIds = targetsStr,
            creatorId = nodeId,
            hostId = nodeId,
            micCtrl = MicControlState(),
        )
    }

    /** 加入指定视频房间（随时加入，也用于点击「加入对方通话」或常开房间） */
    fun joinRoom(roomId: String, roomName: String = "视频房间", mode: String = MODE_GROUP) {
        if (!running || roomId.isBlank()) return
        clearBusyNotice()
        dismissIncomingCall()
        val known = roomsMap[roomId]
        val initCreator = when {
            roomId in createdRoomIds -> nodeId
            !known?.creatorId.isNullOrBlank() -> known!!.creatorId
            else -> known?.hostId.orEmpty().ifBlank { nodeId }
        }
        val initHost = if (initCreator == nodeId) nodeId else known?.hostId.orEmpty().ifBlank { initCreator }
        val initCtrl = if (known != null) {
            MicControlState(known.allMuted, known.mutedIds, known.unmutedIds, known.micVersion)
        } else {
            MicControlState()
        }
        enterRoom(
            roomId = roomId,
            roomName = known?.roomName?.ifBlank { roomName } ?: roomName,
            mode = known?.mode ?: mode,
            permanent = known?.permanent ?: false,
            initialCreatorId = initCreator,
            initialHostId = initHost,
            initialMicCtrl = initCtrl,
        )
        broadcastSignal(
            type = SIG_JOIN,
            roomId = roomId,
            roomName = _state.value.roomName,
            mode = _state.value.mode,
            permanent = _state.value.permanentMode,
            creatorId = _state.value.creatorId,
            hostId = _state.value.hostId,
            micCtrl = currentMicControlState(),
        )
    }

    /** 退出当前视频房间（仅本人离开；若所有成员均已退出则立即销毁房间） */
    fun leaveRoom() {
        val st = _state.value
        if (!st.inCall) return
        val oldRoom = st.roomId
        val oldName = st.roomName
        val oldMode = st.mode
        val now = System.currentTimeMillis()
        stopCamera()
        txLoopJob?.cancel(); txLoopJob = null
        latestTxJpeg.set(null)
        assembler.clear()
        // 立刻把本机从房间成员列表中移除，若已无成员则立即删除房间
        recentlyLeftAt["$oldRoom|$nodeId"] = now
        updateRoomMember(
            roomId = oldRoom,
            roomName = oldName,
            mode = oldMode,
            permanent = st.permanentMode,
            memberId = nodeId,
            memberName = displayName,
            joined = false,
        )
        broadcastSignal(type = SIG_LEAVE, roomId = oldRoom, roomName = oldName, mode = oldMode, permanent = false)
        notifyHostMutedIfChanged(false)
        _state.update {
            it.copy(
                inCall = false,
                roomId = "",
                roomName = "",
                creatorId = "",
                hostId = "",
                isHost = false,
                allMuted = false,
                hostMutedIds = emptySet(),
                hostUnmutedIds = emptySet(),
                micVersion = 0L,
                hostMutedMe = false,
                localFrame = null,
                localFps = 0,
                remoteStreams = emptyMap(),
                error = null,
            )
        }
        refreshRoomsAndPresences(now)
    }

    fun toggleCamera() {
        val next = !_state.value.cameraEnabled
        _state.update { it.copy(cameraEnabled = next, localFrame = if (next) it.localFrame else null, localFps = if (next) it.localFps else 0) }
        if (_state.value.inCall) {
            if (next) startCamera() else stopCamera()
        }
    }

    fun switchCamera() {
        val nextFront = !_state.value.useFrontCamera
        _state.update { it.copy(useFrontCamera = nextFront) }
        if (_state.value.inCall && _state.value.cameraEnabled) {
            stopCamera()
            startCamera()
        }
    }

    /** 同步已保存的摄像头方向与镜像配置（启动或 DataStore 变更时调用） */
    fun applyCameraTransform(rotationDeg: Int, mirror: Boolean) {
        val norm = WalkieVideoProtocol.normalizeRotationDeg(rotationDeg)
        _state.update { it.copy(manualRotationDeg = norm, manualMirror = mirror) }
    }

    /** 手动顺时针旋转 90°（0→90→180→270→0），返回新角度用于持久化保存 */
    fun rotateCameraNext(): Int {
        val next = (_state.value.manualRotationDeg + 90) % 360
        _state.update { it.copy(manualRotationDeg = next) }
        return next
    }

    /** 切换水平镜像，返回新状态用于持久化保存 */
    fun toggleMirror(): Boolean {
        val next = !_state.value.manualMirror
        _state.update { it.copy(manualMirror = next) }
        return next
    }

    fun setPermanentMode(enabled: Boolean) {
        _state.update { it.copy(permanentMode = enabled) }
        val st = _state.value
        if (st.inCall) {
            broadcastSignal(
                SIG_STATE,
                st.roomId,
                st.roomName,
                st.mode,
                enabled,
                creatorId = st.creatorId,
                hostId = st.hostId,
                micCtrl = currentMicControlState(),
            )
        }
    }

    /** 切换本机视频麦克风模式（按住说话 / 说话触发 / 麦克风常开） */
    fun setMicMode(mode: String) {
        val norm = WalkieVideoProtocol.normalizeMicMode(mode)
        _state.update { it.copy(micMode = norm) }
    }

    /** 房主一键全员静音 */
    fun muteAllMembers() = applyAndBroadcastMicControl(MIC_ACTION_MUTE_ALL)

    /** 房主一键解除全员静音 */
    fun unmuteAllMembers() = applyAndBroadcastMicControl(MIC_ACTION_UNMUTE_ALL)

    /** 房主给指定成员静音或开启麦克风 */
    fun setMemberMicMuted(targetId: String, muted: Boolean) {
        if (targetId.isBlank()) return
        applyAndBroadcastMicControl(
            if (muted) MIC_ACTION_MUTE_ONE else MIC_ACTION_UNMUTE_ONE,
            targetId = targetId,
        )
    }

    private fun currentMicControlState(): MicControlState {
        val st = _state.value
        return MicControlState(
            allMuted = st.allMuted,
            mutedIds = st.hostMutedIds,
            unmutedIds = st.hostUnmutedIds,
            version = st.micVersion,
        )
    }

    private fun applyAndBroadcastMicControl(action: String, targetId: String = "") {
        val st = _state.value
        if (!st.inCall || !st.isHost || st.roomId.isBlank()) return
        val now = System.currentTimeMillis()
        val next = WalkieVideoProtocol.applyMicControl(currentMicControlState(), action, targetId, nowMs = now)
        val effectiveCreator = st.creatorId.ifBlank { if (st.roomId in createdRoomIds) nodeId else nodeId }
        val room = roomsMap[st.roomId]
        if (room != null) {
            roomsMap[st.roomId] = room.copy(
                creatorId = room.creatorId.ifBlank { effectiveCreator },
                hostId = nodeId,
                allMuted = next.allMuted,
                mutedIds = next.mutedIds,
                unmutedIds = next.unmutedIds,
                micVersion = next.version,
                updatedAt = now,
            )
        }
        _state.update { cur ->
            val updatedStreams = cur.remoteStreams.mapValues { (sid, stream) ->
                stream.copy(
                    hostMuted = WalkieVideoProtocol.isMemberHostMuted(
                        hostId = nodeId,
                        memberId = sid,
                        allMuted = next.allMuted,
                        mutedIds = next.mutedIds,
                        unmutedIds = next.unmutedIds,
                    ),
                )
            }
            cur.copy(
                allMuted = next.allMuted,
                hostMutedIds = next.mutedIds,
                hostUnmutedIds = next.unmutedIds,
                micVersion = next.version,
                remoteStreams = updatedStreams,
            )
        }
        broadcastSignal(
            type = SIG_MIC_CTRL,
            roomId = st.roomId,
            roomName = st.roomName,
            mode = st.mode,
            permanent = st.permanentMode,
            targetIds = targetId,
            creatorId = room?.creatorId?.ifBlank { effectiveCreator } ?: effectiveCreator,
            hostId = nodeId,
            micAction = action,
            micCtrl = next,
        )
        refreshRoomsAndPresences(now)
    }

    private fun notifyHostMutedIfChanged(muted: Boolean) {
        if (lastNotifiedHostMuted == muted) return
        lastNotifiedHostMuted = muted
        onHostMutedChanged?.invoke(muted)
    }

    fun dismissIncomingCall() {
        _state.update { it.copy(incomingCall = null) }
    }

    fun clearBusyNotice() {
        _state.update { it.copy(busyNotice = null, busyTargetRoomId = null, busyTargetRoomName = null) }
    }

    private fun enterRoom(
        roomId: String,
        roomName: String,
        mode: String,
        permanent: Boolean,
        initialCreatorId: String,
        initialHostId: String,
        initialMicCtrl: MicControlState,
    ) {
        val now = System.currentTimeMillis()
        recentlyLeftAt.remove("$roomId|$nodeId")
        val resolvedCreator = initialCreatorId.ifBlank { if (roomId in createdRoomIds) nodeId else initialHostId.ifBlank { nodeId } }
        val resolvedHost = if (resolvedCreator == nodeId) nodeId else initialHostId.ifBlank { resolvedCreator }
        val hostMutedMe = WalkieVideoProtocol.isMemberHostMuted(
            hostId = resolvedHost,
            memberId = nodeId,
            allMuted = initialMicCtrl.allMuted,
            mutedIds = initialMicCtrl.mutedIds,
            unmutedIds = initialMicCtrl.unmutedIds,
        )
        _state.update {
            it.copy(
                inCall = true,
                roomId = roomId,
                roomName = roomName,
                mode = mode,
                permanentMode = permanent,
                creatorId = resolvedCreator,
                hostId = resolvedHost,
                isHost = resolvedHost == nodeId,
                allMuted = initialMicCtrl.allMuted,
                hostMutedIds = initialMicCtrl.mutedIds,
                hostUnmutedIds = initialMicCtrl.unmutedIds,
                micVersion = initialMicCtrl.version,
                hostMutedMe = hostMutedMe,
                remoteStreams = emptyMap(),
                incomingCall = null,
                busyNotice = null,
                error = null,
            )
        }
        updateRoomMember(
            roomId = roomId,
            roomName = roomName,
            mode = mode,
            permanent = permanent,
            memberId = nodeId,
            memberName = displayName,
            joined = true,
            creatorIdHint = resolvedCreator,
            hostIdHint = resolvedHost,
            micCtrlHint = initialMicCtrl,
        )
        notifyHostMutedIfChanged(hostMutedMe)
        refreshRoomsAndPresences(now)
        startTxLoop()
        if (_state.value.cameraEnabled) startCamera()
    }

    // ==================== 网络监听与信令 ====================

    /** 前台恢复时检查并自愈视频 UDP 与信令监听端口 */
    fun onAppResumed() {
        if (!running) return
        if (udpSocket == null || udpSocket!!.isClosed || udpRxJob?.isActive != true) {
            restartUdpSocket()
        }
        if (sigServer == null || sigServer!!.isClosed || sigAcceptJob?.isActive != true) {
            restartSigServer()
        }
    }

    private fun startSockets() {
        restartUdpSocket()
        restartSigServer()
    }

    private fun restartUdpSocket() {
        udpRxJob?.cancel()
        runCatching { udpSocket?.close() }
        udpSocket = null
        udpRxJob = scope.launch {
            var failCount = 0
            while (isActive && running) {
                var sock: DatagramSocket? = null
                val result = runCatching {
                    sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        bind(InetSocketAddress(VIDEO_UDP_PORT))
                    }
                    udpSocket = sock
                    failCount = 0
                    val buf = ByteArray(2048)
                    while (isActive && running && !sock!!.isClosed) {
                        val dp = DatagramPacket(buf, buf.size)
                        sock!!.receive(dp)
                        val chunk = WalkieVideoProtocol.decodeChunk(dp.data, dp.length, groupId) ?: continue
                        val srcLanIp = dp.address?.hostAddress.orEmpty()
                        val cur = _state.value
                        if (!cur.inCall) continue
                        val myRoomHash = WalkieTalkieProtocol.shortHash4("vr:${cur.roomId}")
                        val mySenderHash = WalkieTalkieProtocol.shortHash4(nodeId)
                        if (chunk.roomHash != myRoomHash || chunk.senderHash == mySenderHash) continue
                        val pair = senderHashMap[chunk.senderHash]
                        if (pair != null && srcLanIp.isNotBlank() && !srcLanIp.startsWith("127.")) {
                            peerLanIps[pair.first] = srcLanIp
                        }
                        val jpeg = assembler.addChunk(chunk) ?: continue
                        val sId = pair?.first ?: "u_${chunk.senderHash.toUInt().toString(16)}"
                        val sName = pair?.second ?: "队友-${sId.takeLast(4).uppercase()}"
                        onRemoteJpegFrame(sId, sName, jpeg, channel = "Wi-Fi")
                    }
                }
                runCatching { sock?.close() }
                if (udpSocket === sock) udpSocket = null
                val err = result.exceptionOrNull()
                if (!isActive || !running) break
                if (err is kotlinx.coroutines.CancellationException) throw err
                failCount++
                LogStore.log("walkie_video", "UDP 视频通道中断（第 $failCount 次），自动恢复中：${err?.message}")
                delay((failCount * 600L).coerceAtMost(5_000L))
            }
        }
    }

    private fun restartSigServer() {
        sigAcceptJob?.cancel()
        runCatching { sigServer?.close() }
        sigServer = null
        sigAcceptJob = scope.launch {
            var failCount = 0
            while (isActive && running) {
                var srv: ServerSocket? = null
                val result = runCatching {
                    srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(VIDEO_SIG_PORT))
                    }
                    sigServer = srv
                    failCount = 0
                    while (isActive && running && !srv!!.isClosed) {
                        val client = srv!!.accept()
                        scope.launch {
                            runCatching {
                                client.soTimeout = 4000
                                val dis = DataInputStream(client.getInputStream())
                                val len = dis.readInt()
                                if (len in 2..16384) {
                                    val raw = ByteArray(len)
                                    dis.readFully(raw)
                                    val srcIp = client.inetAddress?.hostAddress.orEmpty()
                                    val obj = json.parseToJsonElement(String(raw, Charsets.UTF_8)).jsonObject
                                    handleSignalObject(obj, srcLanIp = srcIp)
                                }
                            }
                            runCatching { client.close() }
                        }
                    }
                }
                runCatching { srv?.close() }
                if (sigServer === srv) sigServer = null
                val err = result.exceptionOrNull()
                if (!isActive || !running) break
                if (err is kotlinx.coroutines.CancellationException) throw err
                failCount++
                LogStore.log("walkie_video", "视频信令端口中断（第 $failCount 次），自动恢复中：${err?.message}")
                delay((failCount * 600L).coerceAtMost(5_000L))
            }
        }
    }

    /** 由 WalkieTalkieEngine 转发互联网中转收到的 video_sig / video_frame 事件 */
    fun onInternetEvent(kind: String, obj: JsonObject) {
        if (!running) return
        when (kind) {
            "video_sig" -> {
                val payload = obj["payload"]?.jsonPrimitive?.content.orEmpty()
                runCatching {
                    val sig = json.parseToJsonElement(payload).jsonObject
                    handleSignalObject(sig)
                }
            }
            "video_frame" -> {
                val cur = _state.value
                if (!cur.inCall) return
                val senderId = obj["senderId"]?.jsonPrimitive?.content.orEmpty()
                val senderName = obj["senderName"]?.jsonPrimitive?.content.orEmpty().ifBlank { "远端队友" }
                val roomId = obj["roomId"]?.jsonPrimitive?.content.orEmpty()
                val b64 = obj["payload"]?.jsonPrimitive?.content.orEmpty()
                if (senderId.isBlank() || senderId == nodeId || roomId != cur.roomId || b64.isBlank()) return
                val jpeg = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return
                onRemoteJpegFrame(senderId, senderName, jpeg, channel = "公网中转")
            }
        }
    }

    private fun handleSignalObject(obj: JsonObject, srcLanIp: String = "") {
        val g = obj["g"]?.jsonPrimitive?.content.orEmpty()
        val sigId = obj["sigId"]?.jsonPrimitive?.content.orEmpty()
        val type = obj["type"]?.jsonPrimitive?.content.orEmpty()
        val senderId = obj["senderId"]?.jsonPrimitive?.content.orEmpty()
        val senderName = obj["senderName"]?.jsonPrimitive?.content.orEmpty().ifBlank { "队友" }
        val roomId = obj["roomId"]?.jsonPrimitive?.content.orEmpty()
        val roomName = obj["roomName"]?.jsonPrimitive?.content.orEmpty().ifBlank { "视频通话" }
        val mode = obj["mode"]?.jsonPrimitive?.content.orEmpty().ifBlank { MODE_GROUP }
        val permanent = obj["permanent"]?.jsonPrimitive?.content == "true"
        val targets = obj["targets"]?.jsonPrimitive?.content.orEmpty()
        val sigCreatorId = obj["creatorId"]?.jsonPrimitive?.content.orEmpty()
        val sigHostId = obj["hostId"]?.jsonPrimitive?.content.orEmpty()
        val sigAllMuted = obj["allMuted"]?.jsonPrimitive?.content == "true"
        val sigMutedIds = obj["mutedIds"]?.jsonPrimitive?.content.orEmpty()
            .split(',').filter { it.isNotBlank() }.toSet()
        val sigUnmutedIds = obj["unmutedIds"]?.jsonPrimitive?.content.orEmpty()
            .split(',').filter { it.isNotBlank() }.toSet()
        val sigMicVersion = obj["micVersion"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        val sigHasMicState = obj.containsKey("allMuted") || obj.containsKey("mutedIds") || obj.containsKey("unmutedIds")
        val sigMicCtrl = if (sigHasMicState) {
            MicControlState(
                allMuted = sigAllMuted,
                mutedIds = sigMutedIds,
                unmutedIds = sigUnmutedIds,
                version = sigMicVersion,
            )
        } else null
        val batPct = obj["batteryPct"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
        val isCharging = obj["charging"]?.jsonPrimitive?.content == "true"
        if (g != groupId || senderId.isBlank() || senderId == nodeId) return
        if (srcLanIp.isNotBlank() && !srcLanIp.startsWith("127.")) {
            peerLanIps[senderId] = srcLanIp
        }
        if (batPct in 0..100) {
            peerBatteryMap[senderId] = batPct to isCharging
        }
        if (sigId.isNotBlank() && !seenSigIds.add(sigId)) return
        if (seenSigIds.size > 500) seenSigIds.clear()

        // 注册 hash -> 名称映射
        senderHashMap[WalkieTalkieProtocol.shortHash4(senderId)] = senderId to senderName
        val now = System.currentTimeMillis()
        val cur = _state.value

        when (type) {
            SIG_STATE, SIG_JOIN -> {
                if (roomId.isNotBlank()) {
                    val leftKey = "$roomId|$senderId"
                    val leftAt = recentlyLeftAt[leftKey] ?: 0L
                    // 防迟到的旧 SIG_STATE 让已退出成员/房间复活（SIG_JOIN 代表明确重新加入，清除记录）
                    if (type == SIG_STATE && leftAt > 0L && (now - leftAt) < 5_000L) {
                        return
                    }
                    if (type == SIG_JOIN) {
                        recentlyLeftAt.remove(leftKey)
                        // 新加入/重连成员到达时主动重置其帧重组状态与通道锁，确保老设备立刻能看到新画面
                        assembler.resetSender(
                            WalkieTalkieProtocol.shortHash4("vr:$roomId"),
                            WalkieTalkieProtocol.shortHash4(senderId),
                        )
                        lastWifiFrameAt.remove(senderId)
                    }
                    peerPresences[senderId] = PeerVideoPresence(
                        nodeId = senderId,
                        displayName = senderName,
                        activeRoomId = roomId,
                        roomName = roomName,
                        permanent = permanent,
                        lastSeenAt = now,
                    )
                    val knownRoom = roomsMap[roomId]
                    val knownCreator = knownRoom?.creatorId.orEmpty().ifBlank { sigCreatorId }.ifBlank { cur.creatorId }
                    val trustedHost = knownRoom?.hostId.orEmpty().ifBlank { cur.hostId }
                    val isStateFromHost = senderId == trustedHost ||
                        (knownCreator.isNotBlank() && senderId == knownCreator) ||
                        (trustedHost.isBlank() && sigHostId == senderId)
                    val curMicVer = knownRoom?.micVersion ?: if (cur.inCall && cur.roomId == roomId) cur.micVersion else 0L
                    val acceptMicFromState = type == SIG_STATE &&
                        sigMicCtrl != null &&
                        WalkieVideoProtocol.shouldAcceptMicControl(curMicVer, sigMicCtrl.version, isStateFromHost)
                    updateRoomMember(
                        roomId = roomId,
                        roomName = roomName,
                        mode = mode,
                        permanent = permanent,
                        memberId = senderId,
                        memberName = senderName,
                        joined = true,
                        creatorIdHint = sigCreatorId,
                        hostIdHint = sigHostId,
                        micCtrlHint = if (acceptMicFromState) sigMicCtrl else null,
                    )
                }
            }
            SIG_LEAVE -> {
                peerPresences.remove(senderId)
                lastWifiFrameAt.remove(senderId)
                if (roomId.isNotBlank()) {
                    recentlyLeftAt["$roomId|$senderId"] = now
                    assembler.resetSender(
                        WalkieTalkieProtocol.shortHash4("vr:$roomId"),
                        WalkieTalkieProtocol.shortHash4(senderId),
                    )
                    updateRoomMember(roomId, roomName, mode, permanent, senderId, senderName, joined = false)
                }
                _state.update { it.copy(remoteStreams = it.remoteStreams - senderId) }
            }
            SIG_MIC_CTRL -> {
                if (roomId.isNotBlank() && cur.inCall && cur.roomId == roomId) {
                    val room = roomsMap[roomId]
                    val knownCreator = room?.creatorId.orEmpty().ifBlank { sigCreatorId }.ifBlank { cur.creatorId }
                    val trustedHost = room?.hostId.orEmpty().ifBlank { cur.hostId }
                    // 接受当前房主或创建者发来的控麦指令，且严格校验单调递增版本防回退/乱序
                    val isFromHost = trustedHost.isBlank() ||
                        senderId == trustedHost ||
                        (knownCreator.isNotBlank() && senderId == knownCreator) ||
                        sigHostId == trustedHost
                    val curMicVer = room?.micVersion ?: cur.micVersion
                    val incoming = sigMicCtrl ?: return
                    if (WalkieVideoProtocol.shouldAcceptMicControl(curMicVer, incoming.version, isFromHost)) {
                        val nextHost = knownCreator.takeIf { it in (room?.memberIds ?: emptySet()) }
                            ?: sigHostId.ifBlank { trustedHost.ifBlank { senderId } }
                        if (room != null) {
                            roomsMap[roomId] = room.copy(
                                creatorId = knownCreator,
                                hostId = nextHost,
                                allMuted = incoming.allMuted,
                                mutedIds = incoming.mutedIds,
                                unmutedIds = incoming.unmutedIds,
                                micVersion = incoming.version,
                                updatedAt = now,
                            )
                        }
                        val hostMutedMe = WalkieVideoProtocol.isMemberHostMuted(
                            hostId = nextHost,
                            memberId = nodeId,
                            allMuted = incoming.allMuted,
                            mutedIds = incoming.mutedIds,
                            unmutedIds = incoming.unmutedIds,
                        )
                        _state.update { st ->
                            val updatedStreams = st.remoteStreams.mapValues { (sid, stream) ->
                                stream.copy(
                                    hostMuted = WalkieVideoProtocol.isMemberHostMuted(
                                        hostId = nextHost,
                                        memberId = sid,
                                        allMuted = incoming.allMuted,
                                        mutedIds = incoming.mutedIds,
                                        unmutedIds = incoming.unmutedIds,
                                    ),
                                )
                            }
                            st.copy(
                                creatorId = knownCreator,
                                hostId = nextHost,
                                isHost = nextHost == nodeId,
                                allMuted = incoming.allMuted,
                                hostMutedIds = incoming.mutedIds,
                                hostUnmutedIds = incoming.unmutedIds,
                                micVersion = incoming.version,
                                hostMutedMe = hostMutedMe,
                                remoteStreams = updatedStreams,
                            )
                        }
                        notifyHostMutedIfChanged(hostMutedMe)
                    }
                }
            }
            SIG_INVITE -> {
                if (roomId.isNotBlank()) {
                    recentlyLeftAt.remove("$roomId|$senderId")
                    peerPresences[senderId] = PeerVideoPresence(senderId, senderName, roomId, roomName, permanent, now)
                    updateRoomMember(
                        roomId = roomId,
                        roomName = roomName,
                        mode = mode,
                        permanent = permanent,
                        memberId = senderId,
                        memberName = senderName,
                        joined = true,
                        creatorIdHint = sigCreatorId.ifBlank { senderId },
                        hostIdHint = sigHostId.ifBlank { senderId },
                        micCtrlHint = sigMicCtrl,
                    )
                }
                val targetSet = targets.split(',').filter { it.isNotBlank() }.toSet()
                val isForMe = mode == MODE_GROUP || targetSet.isEmpty() || nodeId in targetSet
                if (!isForMe) return
                // 如果本机已在其他房间占线，自动回复 busy
                if (cur.inCall && cur.roomId != roomId) {
                    broadcastSignal(
                        type = SIG_BUSY,
                        roomId = cur.roomId,
                        roomName = cur.roomName,
                        mode = cur.mode,
                        permanent = cur.permanentMode,
                        targetIds = senderId,
                    )
                    return
                }
                if (!cur.inCall) {
                    _state.update {
                        it.copy(
                            incomingCall = IncomingCall(
                                roomId = roomId,
                                roomName = roomName,
                                mode = mode,
                                callerId = senderId,
                                callerName = senderName,
                                permanent = permanent,
                                ts = now,
                            )
                        )
                    }
                }
            }
            SIG_BUSY -> {
                if (targets == nodeId && cur.inCall && roomId != cur.roomId) {
                    _state.update {
                        it.copy(
                            busyNotice = "$senderName 正在「${roomName}」中（占线）",
                            busyTargetRoomId = roomId,
                            busyTargetRoomName = roomName,
                        )
                    }
                }
            }
        }
        refreshRoomsAndPresences(now)
    }

    private fun updateRoomMember(
        roomId: String,
        roomName: String,
        mode: String,
        permanent: Boolean,
        memberId: String,
        memberName: String,
        joined: Boolean,
        creatorIdHint: String = "",
        hostIdHint: String = "",
        micCtrlHint: MicControlState? = null,
    ) {
        val old = roomsMap[roomId]
        val now = System.currentTimeMillis()
        if (joined) {
            val ids = (old?.memberIds ?: emptySet()) + memberId
            val names = (old?.memberNames ?: emptyMap()) + (memberId to memberName)
            // 一旦确定创建者 ID，后续始终保留，保证创建者退出重进后立刻恢复房主权限
            val resolvedCreator = old?.creatorId.orEmpty()
                .ifBlank { if (roomId in createdRoomIds) nodeId else "" }
                .ifBlank { creatorIdHint }
                .ifBlank { hostIdHint }
                .ifBlank { memberId }
            val resolvedHost = WalkieVideoProtocol.resolveHostId(
                currentHostId = hostIdHint.ifBlank { old?.hostId.orEmpty() },
                memberIds = ids,
                creatorId = resolvedCreator,
            )
            val applyHint = micCtrlHint != null && (old == null || micCtrlHint.version >= old.micVersion)
            roomsMap[roomId] = VideoRoomInfo(
                roomId = roomId,
                roomName = roomName.ifBlank { old?.roomName ?: "视频房间" },
                mode = mode,
                permanent = permanent || (old?.permanent == true),
                creatorId = resolvedCreator,
                hostId = resolvedHost,
                allMuted = if (applyHint) micCtrlHint!!.allMuted else (old?.allMuted == true),
                mutedIds = if (applyHint) micCtrlHint!!.mutedIds else (old?.mutedIds ?: emptySet()),
                unmutedIds = if (applyHint) micCtrlHint!!.unmutedIds else (old?.unmutedIds ?: emptySet()),
                micVersion = if (applyHint) micCtrlHint!!.version else (old?.micVersion ?: 0L),
                memberIds = ids,
                memberNames = names,
                updatedAt = now,
            )
        } else if (old != null) {
            val ids = old.memberIds - memberId
            val names = old.memberNames - memberId
            // 无论是否为常开房间，只要所有成员都已退出就立即销毁
            if (WalkieVideoProtocol.shouldRemoveRoom(ids)) {
                roomsMap.remove(roomId)
            } else {
                val resolvedHost = WalkieVideoProtocol.resolveHostId(old.hostId, ids, old.creatorId)
                roomsMap[roomId] = old.copy(
                    hostId = resolvedHost,
                    memberIds = ids,
                    memberNames = names,
                    updatedAt = now,
                )
            }
        }
    }

    private fun startStateBroadcast() {
        stateBroadcastJob?.cancel()
        stateBroadcastJob = scope.launch {
            while (isActive && running) {
                val cur = _state.value
                if (cur.inCall && cur.roomId.isNotBlank()) {
                    broadcastSignal(
                        type = SIG_STATE,
                        roomId = cur.roomId,
                        roomName = cur.roomName,
                        mode = cur.mode,
                        permanent = cur.permanentMode,
                        creatorId = cur.creatorId,
                        hostId = cur.hostId,
                        micCtrl = currentMicControlState(),
                    )
                }
                refreshRoomsAndPresences(System.currentTimeMillis())
                delay(3000L)
            }
        }
    }

    /** 读取本机真实系统电量百分比与充电状态（严禁假数据，读取失败返回 -1 to false） */
    private fun readLocalBattery(): Pair<Int, Boolean> = runCatching {
        val intent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            ?: return@runCatching (-1 to false)
        val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        val pct = if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else -1
        val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            status == android.os.BatteryManager.BATTERY_STATUS_FULL
        pct to charging
    }.getOrDefault(-1 to false)

    private fun refreshRoomsAndPresences(now: Long) {
        val (myBat, myCharging) = readLocalBattery()
        val curRoomId = _state.value.roomId
        val inCall = _state.value.inCall
        peerPresences.entries.removeIf { now - it.value.lastSeenAt > 12_000L }
        recentlyLeftAt.entries.removeIf { now - it.value > 10_000L }

        // 剔除已离线成员，并对空房间（含常开房间）执行立即销毁
        val toRemove = ArrayList<String>()
        for ((rid, room) in roomsMap) {
            val aliveIds = room.memberIds.filterTo(LinkedHashSet()) { mid ->
                (inCall && rid == curRoomId && mid == nodeId) ||
                    (peerPresences[mid]?.activeRoomId == rid)
            }
            if (WalkieVideoProtocol.shouldRemoveRoom(aliveIds) || (now - room.updatedAt > 15_000L && !(inCall && rid == curRoomId))) {
                toRemove.add(rid)
            } else if (aliveIds.size != room.memberIds.size) {
                val aliveNames = room.memberNames.filterKeys { it in aliveIds }
                roomsMap[rid] = room.copy(
                    hostId = WalkieVideoProtocol.resolveHostId(room.hostId, aliveIds, room.creatorId),
                    memberIds = aliveIds,
                    memberNames = aliveNames,
                )
            }
        }
        toRemove.forEach { roomsMap.remove(it) }

        val activeRoom = if (inCall && curRoomId.isNotBlank()) roomsMap[curRoomId] else null
        val effectiveCreatorId = activeRoom?.creatorId.orEmpty()
            .ifBlank { if (inCall) _state.value.creatorId else "" }
            .ifBlank { if (inCall && curRoomId in createdRoomIds) nodeId else "" }
        val effectiveHostId = activeRoom?.hostId ?: if (inCall) _state.value.hostId.ifBlank { nodeId } else ""
        val effectiveAllMuted = activeRoom?.allMuted ?: if (inCall) _state.value.allMuted else false
        val effectiveMutedIds = activeRoom?.mutedIds ?: if (inCall) _state.value.hostMutedIds else emptySet()
        val effectiveUnmutedIds = activeRoom?.unmutedIds ?: if (inCall) _state.value.hostUnmutedIds else emptySet()
        val effectiveMicVersion = activeRoom?.micVersion ?: if (inCall) _state.value.micVersion else 0L
        val effectiveHostMutedMe = if (inCall) {
            WalkieVideoProtocol.isMemberHostMuted(
                hostId = effectiveHostId,
                memberId = nodeId,
                allMuted = effectiveAllMuted,
                mutedIds = effectiveMutedIds,
                unmutedIds = effectiveUnmutedIds,
            )
        } else false
        notifyHostMutedIfChanged(effectiveHostMutedMe)

        // 清理超时未更新画面的远端视频流：Wi-Fi 直连 6s，互联网公网中转放宽至 15s（防弱网抖动误判掉线）
        val curStreams = _state.value.remoteStreams
        val aliveStreams = curStreams.filterValues { s ->
            val maxAge = if (s.channel == "公网中转") 15_000L else 6_000L
            now - s.updatedAt <= maxAge
        }.mapValues { (sid, s) ->
            val bat = peerBatteryMap[sid]
            val peerMuted = if (inCall) {
                WalkieVideoProtocol.isMemberHostMuted(
                    hostId = effectiveHostId,
                    memberId = sid,
                    allMuted = effectiveAllMuted,
                    mutedIds = effectiveMutedIds,
                    unmutedIds = effectiveUnmutedIds,
                )
            } else false
            s.copy(
                batteryPct = bat?.first ?: s.batteryPct,
                charging = bat?.second ?: s.charging,
                hostMuted = peerMuted,
            )
        }
        val hint = when {
            aliveStreams.values.any { it.channel == "Wi-Fi" } && aliveStreams.values.any { it.channel == "公网中转" } -> "Wi-Fi + 公网混合"
            aliveStreams.values.any { it.channel == "公网中转" } -> "公网中转"
            internetRelay.status.value.connected -> "Wi-Fi 优先 · 公网就绪"
            else -> "Wi-Fi 直连"
        }
        _state.update {
            it.copy(
                localBatteryPct = myBat,
                localCharging = myCharging,
                creatorId = effectiveCreatorId,
                hostId = effectiveHostId,
                isHost = inCall && effectiveHostId == nodeId,
                allMuted = effectiveAllMuted,
                hostMutedIds = effectiveMutedIds,
                hostUnmutedIds = effectiveUnmutedIds,
                micVersion = effectiveMicVersion,
                hostMutedMe = effectiveHostMutedMe,
                activeRooms = roomsMap.values.filter { r -> r.memberIds.isNotEmpty() }.sortedByDescending { r -> r.memberIds.size },
                peerPresences = peerPresences.toMap(),
                remoteStreams = aliveStreams,
                transportHint = hint,
            )
        }
    }

    private fun broadcastSignal(
        type: String,
        roomId: String,
        roomName: String,
        mode: String,
        permanent: Boolean,
        targetIds: String = "",
        creatorId: String = "",
        hostId: String = "",
        micAction: String = "",
        micCtrl: MicControlState? = null,
    ) {
        val (myBat, myCharging) = readLocalBattery()
        val obj = buildJsonObject {
            put("g", groupId)
            put("sigId", UUID.randomUUID().toString().take(12))
            put("type", type)
            put("senderId", nodeId)
            put("senderName", displayName)
            put("roomId", roomId)
            put("roomName", roomName)
            put("mode", mode)
            put("permanent", permanent.toString())
            put("targets", targetIds)
            if (creatorId.isNotBlank()) put("creatorId", creatorId)
            if (hostId.isNotBlank()) put("hostId", hostId)
            if (micAction.isNotBlank()) put("micAction", micAction)
            if (micCtrl != null) {
                put("allMuted", micCtrl.allMuted.toString())
                put("mutedIds", micCtrl.mutedIds.joinToString(","))
                put("unmutedIds", micCtrl.unmutedIds.joinToString(","))
                put("micVersion", micCtrl.version.toString())
            }
            put("batteryPct", myBat.toString())
            put("charging", myCharging.toString())
        }.toString()

        // 1. 局域网 TCP 直连发送给已知邻居（合并学习到的真实 LAN IP，防止公网中转覆盖后丢信令）
        val bytes = obj.toByteArray(Charsets.UTF_8)
        val ips = (peerIpsProvider() + peerLanIps.values)
            .filter { it.isNotBlank() && !it.startsWith("BLE") && it != "公网中转" && !it.startsWith("127.") }
            .distinct()
        scope.launch {
            ips.forEach { ip ->
                runCatching {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(ip, VIDEO_SIG_PORT), 1200)
                        val dos = DataOutputStream(s.getOutputStream())
                        dos.writeInt(bytes.size)
                        dos.write(bytes)
                        dos.flush()
                    }
                }
            }
        }

        // 2. 互联网公网中转同步信令
        if (internetRelay.status.value.connected) {
            internetRelay.pushEvent("video_sig", UUID.randomUUID().toString().take(12), obj)
        }
    }

    // ==================== 视频发送节流与背压 ====================

    private fun startTxLoop() {
        txLoopJob?.cancel()
        txFpsWindowStart = System.currentTimeMillis()
        txFrameCount = 0
        txLoopJob = scope.launch {
            while (isActive && running && _state.value.inCall) {
                val jpeg = latestTxJpeg.getAndSet(null)
                if (jpeg == null) {
                    delay(25L)
                    continue
                }
                sendVideoFrame(jpeg)
                val peerCount = _state.value.remoteStreams.size
                val minIntervalMs = when {
                    internetRelay.status.value.connected && peerIpsProvider().none { it.isNotBlank() && !it.startsWith("BLE") && it != "公网中转" } -> 220L // 纯公网 ~4.5fps 稳定抗抖
                    peerCount >= 3 -> 165L // 4+ 路宫格 6fps
                    peerCount >= 1 -> 125L // 2~3 路 8fps
                    else -> 100L           // 单路 10fps
                }
                delay(minIntervalMs)
            }
        }
    }

    private fun sendVideoFrame(jpeg: ByteArray) {
        val cur = _state.value
        val frameId = frameIdGen.incrementAndGet()
        val sock = udpSocket
        // 1. 局域网 Wi-Fi UDP 分片直发：合并对讲机已知 IP 与视频信令直连学习到的真实局域网 IP
        if (sock != null && !sock.isClosed) {
            val chunks = WalkieVideoProtocol.splitFrame(groupId, cur.roomId, nodeId, frameId, jpeg)
            val bcasts = localBroadcastsProvider()
            val directIps = (peerIpsProvider() + peerLanIps.values)
                .filter { it.isNotBlank() && !it.startsWith("BLE") && it != "公网中转" && !it.startsWith("127.") }
                .distinct()
            for (c in chunks) {
                for (ip in directIps) {
                    runCatching { sock.send(DatagramPacket(c, c.size, InetAddress.getByName(ip), VIDEO_UDP_PORT)) }
                }
                // 当直连 IP 列表为空时广播发现；否则若存在未学习过 LAN IP 的房间成员也补一次子网广播
                val hasUnknownMember = roomsMap[cur.roomId]?.memberIds?.any { it != nodeId && !peerLanIps.containsKey(it) } == true
                if (directIps.isEmpty() || hasUnknownMember) {
                    for (addr in bcasts) {
                        runCatching { sock.send(DatagramPacket(c, c.size, addr, VIDEO_UDP_PORT)) }
                    }
                }
            }
        }
        // 2. 公网中转：当有公网中转连接时，若帧体积 > 22KB 自动生成轻量清晰副本，防止弱网上行打爆导致卡顿掉线
        if (internetRelay.status.value.connected) {
            val relayJpeg = compressForRelayIfLarge(jpeg)
            val b64 = Base64.encodeToString(relayJpeg, Base64.NO_WRAP)
            internetRelay.pushEvent(
                kind = "video_frame",
                msgId = frameId.toString(),
                payloadText = b64,
                extra = mapOf("roomId" to cur.roomId),
            )
        }
    }

    /** 公网中转自适应轻量压缩：局域网继续保留满分高清帧，公网帧过大时自动压至 ~16~24KB 保障不卡顿不断线 */
    private fun compressForRelayIfLarge(jpeg: ByteArray): ByteArray {
        if (jpeg.size <= 22_000) return jpeg
        return runCatching {
            val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@runCatching jpeg
            val maxW = 420
            val scaled = if (src.width > maxW) {
                val h = (src.height * maxW / src.width.toFloat()).toInt().coerceAtLeast(180)
                Bitmap.createScaledBitmap(src, maxW, h, true).also {
                    if (it !== src) src.recycle()
                }
            } else src
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 48, out)
            scaled.recycle()
            val bytes = out.toByteArray()
            if (bytes.size < jpeg.size) bytes else jpeg
        }.getOrDefault(jpeg)
    }

    private fun onRemoteJpegFrame(senderId: String, senderName: String, jpeg: ByteArray, channel: String) {
        val now = System.currentTimeMillis()
        // 通道滞回仲裁：3.5 秒内收到过 Wi-Fi 直连帧时严格锁定 Wi-Fi，丢弃滞后的公网中转重复帧
        // 既彻底消除左上角 Wi-Fi / 公网中转 疯狂跳动，也防止公网旧帧覆盖 Wi-Fi 新帧
        val lastWifi = lastWifiFrameAt[senderId] ?: 0L
        if (!WalkieVideoProtocol.shouldAcceptVideoFrame(channel, lastWifi, now)) {
            return
        }
        if (channel == "Wi-Fi") {
            lastWifiFrameAt[senderId] = now
        }
        val bmp = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull() ?: return
        val counter = streamFpsCounters[senderId]
        val (winStart, cnt) = if (counter == null || now - counter.first >= 1000L) {
            now to 1
        } else {
            counter.first to (counter.second + 1)
        }
        streamFpsCounters[senderId] = winStart to cnt
        val oldFps = _state.value.remoteStreams[senderId]?.fps ?: cnt
        val displayFps = if (now - winStart >= 900L || oldFps == 0) cnt else oldFps

        // 收到公网视频帧也同步刷新该成员的活跃时间，避免心跳偶发抖动导致房间/画面被误判掉线
        if (channel == "公网中转") {
            peerPresences[senderId]?.let { old ->
                peerPresences[senderId] = old.copy(lastSeenAt = now)
            }
            val curRoomId = _state.value.roomId
            if (curRoomId.isNotBlank()) {
                roomsMap[curRoomId]?.let { room ->
                    roomsMap[curRoomId] = room.copy(updatedAt = now)
                }
            }
        }

        _state.update { st ->
            val updated = st.remoteStreams.toMutableMap()
            val bat = peerBatteryMap[senderId]
            // 保留并实时计算该成员的静音状态，彻底修复收到新视频帧把 hostMuted 覆盖为 false 导致疯狂切换
            val peerMuted = if (st.inCall) {
                WalkieVideoProtocol.isMemberHostMuted(
                    hostId = st.hostId,
                    memberId = senderId,
                    allMuted = st.allMuted,
                    mutedIds = st.hostMutedIds,
                    unmutedIds = st.hostUnmutedIds,
                )
            } else false
            updated[senderId] = RemoteStream(
                senderId = senderId,
                senderName = senderName,
                bitmap = bmp,
                channel = channel,
                fps = displayFps,
                updatedAt = now,
                batteryPct = bat?.first ?: -1,
                charging = bat?.second ?: false,
                hostMuted = peerMuted,
            )
            st.copy(remoteStreams = updated)
        }
    }

    // ==================== Camera2 实时低分辨率采集 ====================

    @SuppressLint("MissingPermission")
    private fun startCamera() {
        if (!CameraSnapshotHelper.hasCameraPermission(context)) {
            _state.update { it.copy(error = "缺少相机权限，无法开启视频画面") }
            return
        }
        stopCamera()
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val thread = HandlerThread("WalkieVideoCam").apply { start() }
        val handler = Handler(thread.looper)
        camThread = thread
        camHandler = handler

        runCatching {
            val ids = cm.cameraIdList
            if (ids.isEmpty()) {
                _state.update { it.copy(error = "未检测到可用摄像头") }
                return@runCatching
            }
            val wantFacing = if (_state.value.useFrontCamera) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            val cameraId = ids.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wantFacing
            } ?: ids.first()

            val chars = cm.getCameraCharacteristics(cameraId)
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val isFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val isFlipped = flippedModels.any { Build.MODEL.contains(it, ignoreCase = true) }
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
            // 选用 480x360 ~ 640x480 清晰分辨率，在流畅与高清画质之间取得最佳平衡
            val targetSize = sizes.filter { it.width in 400..640 && it.height in 280..480 }
                .minByOrNull { kotlin.math.abs(it.width - 480) }
                ?: sizes.filter { it.width in 320..640 }
                    .minByOrNull { kotlin.math.abs(it.width - 480) }
                ?: sizes.minByOrNull { it.width * it.height }
                ?: Size(480, 360)

            val reader = ImageReader.newInstance(targetSize.width, targetSize.height, ImageFormat.YUV_420_888, 2)
            imageReader = reader
            reader.setOnImageAvailableListener({ ir ->
                val img = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastCaptureAtMs < 95L) return@setOnImageAvailableListener
                    lastCaptureAtMs = now
                    val rawJpeg = yuv420ToJpeg(img, quality = 68) ?: return@setOnImageAvailableListener
                    val rotated = rotateBitmapIfNeeded(rawJpeg, sensorOrientation, isFront, isFlipped)
                    if (rotated != null) {
                        txFrameCount++
                        val fpsNow = if (now - txFpsWindowStart >= 1000L) {
                            val v = txFrameCount
                            txFrameCount = 0
                            txFpsWindowStart = now
                            v
                        } else _state.value.localFps
                        _state.update { it.copy(localFrame = rotated.first, localFps = fpsNow) }
                        // 仅覆盖最新待发帧，绝不堆积
                        latestTxJpeg.set(rotated.second)
                    }
                } finally {
                    runCatching { img.close() }
                }
            }, handler)

            cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    runCatching {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(reader.surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        }
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                captureSession = session
                                runCatching { session.setRepeatingRequest(req.build(), null, handler) }
                            }
                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                _state.update { it.copy(error = "视频预览配置失败") }
                            }
                        }, handler)
                    }
                }
                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    cameraDevice = null
                    _state.update { it.copy(error = "摄像头启动失败（错误码 $error）") }
                }
            }, handler)
        }.onFailure { e ->
            _state.update { it.copy(error = "打开摄像头异常：${e.message}") }
        }
    }

    private fun stopCamera() {
        runCatching { captureSession?.close() }; captureSession = null
        runCatching { cameraDevice?.close() }; cameraDevice = null
        runCatching { imageReader?.close() }; imageReader = null
        runCatching { camThread?.quitSafely() }; camThread = null
        camHandler = null
    }

    /**
     * 严格遵循 rowStride 与 pixelStride 的 YUV_420_888 -> NV21 转换。
     * 彻底修复 480x360 / 640x480 等分辨率下部分机型带行填充或 UV 交错导致的斜条纹/绿紫花屏！
     */
    private fun yuv420ToJpeg(image: Image, quality: Int): ByteArray? = runCatching {
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val nv21 = ByteArray(width * height + (width * height / 2))

        // 1. 逐行拷贝 Y 分量（正确跳过 rowStride 尾部填充字节）
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var dstPos = 0
        for (row in 0 until height) {
            val rowStart = row * yRowStride
            if (yPixelStride == 1) {
                yBuf.position(rowStart)
                yBuf.get(nv21, dstPos, width)
                dstPos += width
            } else {
                for (col in 0 until width) {
                    nv21[dstPos++] = yBuf.get(rowStart + col * yPixelStride)
                }
            }
        }

        // 2. 逐行逐像素交错写入 VU（NV21 标准布局：V, U, V, U...）
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        val chromaHeight = height / 2
        val chromaWidth = width / 2
        for (row in 0 until chromaHeight) {
            val uRowStart = row * uRowStride
            val vRowStart = row * vRowStride
            for (col in 0 until chromaWidth) {
                nv21[dstPos++] = vBuf.get(vRowStart + col * vPixelStride)
                nv21[dstPos++] = uBuf.get(uRowStart + col * uPixelStride)
            }
        }

        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), quality, out)
        out.toByteArray()
    }.getOrNull()

    private fun rotateBitmapIfNeeded(
        jpegBytes: ByteArray,
        sensorOrientation: Int,
        isFront: Boolean,
        isFlippedModel: Boolean,
    ): Pair<Bitmap, ByteArray>? = runCatching {
        val src = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return@runCatching null
        val curState = _state.value
        val extra = (if (isFlippedModel) 180 else 0) + curState.manualRotationDeg
        val deg = ((sensorOrientation + extra) % 360 + 360) % 360
        // 前摄默认镜像；用户可额外切换 manualMirror 进行翻转矫正
        val doMirror = isFront xor curState.manualMirror
        val bmp = if (deg == 0 && !doMirror) {
            src
        } else {
            val m = Matrix()
            if (deg != 0) m.postRotate(deg.toFloat())
            if (doMirror) m.postScale(-1f, 1f)
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true).also {
                if (it !== src) src.recycle()
            }
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 68, out)
        bmp to out.toByteArray()
    }.getOrNull()
}
