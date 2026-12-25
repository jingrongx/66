package com.lvyoubao.app.data.walkie

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import com.lvyoubao.app.KeepAliveService
import com.lvyoubao.app.data.AiSettings
import com.lvyoubao.app.data.LogStore
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.FRAME_BYTES
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.Packet
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.PeerInfo
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.SAMPLE_RATE
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.SeenCache
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.TCP_PORT
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.TYPE_AUDIO
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.TYPE_AUDIO_END
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.TYPE_BYE
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.TYPE_HELLO
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.UDP_PORT
import com.lvyoubao.app.ui.common.RnNoise
import com.lvyoubao.app.ui.common.WakeHub
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt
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
 * Wi-Fi 对讲机引擎（无中心 Mesh 自中继）。
 *
 * - 纯标准 Java UDP/TCP Socket，兼容原生 Android（API 21+）与鸿蒙系统（卓易通/HarmonyOS APK）。
 * - 每台设备既是发送端、接收端，也是多跳中继转发节点（TTL + msgId 去重防风暴）。
 * - 开启监听时联动 [KeepAliveService] 后台保活，息屏也能持续收听队友喊话。
 */
class WalkieTalkieEngine(private val context: Context) {

    data class UiState(
        val running: Boolean = false,
        val transmitting: Boolean = false,
        val tailHolding: Boolean = false,      // 松手尾音延录保持中（防早松手吞尾字）
        val muted: Boolean = false,
        val relayEnabled: Boolean = true,
        val voxEnabled: Boolean = false,       // 声控免按（带 320ms 环形预录防吞头字）
        val openMicEnabled: Boolean = false,   // 麦克风一直开启（视频常开自由麦）
        val hostMuted: Boolean = false,        // 是否被视频房主静音
        val postRollMs: Int = DEFAULT_POST_ROLL_MS, // 松手延录毫秒数（0/300/500/800）
        val beepCueEnabled: Boolean = true,    // 麦克风就绪/结束短提示音
        val denoiseEnabled: Boolean = true,    // 降噪精修（高通/低通/软噪声门/RNNoise）
        val antiHowlingEnabled: Boolean = true, // 强力防啸叫（近距离回声抑制 + 啸叫压制）
        val shareLocation: Boolean = true,     // 心跳共享真实 GPS 位置
        val myLat: Double? = null,
        val myLon: Double? = null,
        val myAccuracyM: Float = -1f,
        val myLocSource: String = "",          // "卫星" / "Wi-Fi辅助" / ""
        val wifiRssiHint: String = "",         // 无定位时真实 Wi-Fi 信号估距等级
        val nodeId: String = "",
        val displayName: String = "",
        val groupId: String = "",
        val groupToken: String = "",
        val localIp: String = "",
        val peers: List<PeerInfo> = emptyList(),
        val activeSpeaker: String? = null,
        val activeSpeakerHops: Int = 0,
        val relayedCount: Long = 0,
        val txLevel: Float = 0f,
        val rxLevel: Float = 0f,
        val statusText: String = "未开启",
        val error: String? = null,
    )

    val messageHub = WalkieMessageHub(context)
    val bleRelay = WalkieBleRelay(context) { frame, rssiDbm ->
        onBleLocationFrame(frame, rssiDbm)
    }
    val internetRelay = WalkieInternetRelay { event ->
        onInternetEvent(event)
    }
    val videoEngine by lazy {
        WalkieVideoEngine(
            context = context,
            localBroadcastsProvider = { cachedBroadcasts },
            peerIpsProvider = { peersMap.values.map { it.ip }.distinct() },
            internetRelay = internetRelay,
        ).also { ve ->
            ve.onHostMutedChanged = { muted -> setHostMuted(muted) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val seen = SeenCache(512)
    private val seqGen = AtomicInteger(1)
    private val msgIdBase = AtomicLong(System.currentTimeMillis() shl 16)
    private val peersMap = ConcurrentHashMap<String, PeerInfo>()
    private val tcpNeighbors = ConcurrentHashMap<String, Socket>()
    /** 低延迟音频播放队列：上限 8 帧（320ms），满时丢最老帧保低延迟不堆积 */
    private val rxAudioQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>(8)
    /** 每个远端发送者最近一次收到 Wi-Fi 局域网语音帧的时间戳（用于屏蔽滞后的公网中转重复帧） */
    private val lastWifiAudioAt = ConcurrentHashMap<String, Long>()
    private val audioProcessor = WalkieAudioProcessor(SAMPLE_RATE)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var tcpServer: ServerSocket? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var lastSpeakerAt = 0L
    @Volatile private var lastRxPacketAt = 0L
    @Volatile private var cachedBroadcasts: List<InetAddress> = emptyList()
    @Volatile private var startedKeepAliveByUs = false

    private var udpRxJob: Job? = null
    private var tcpAcceptJob: Job? = null
    private var heartbeatJob: Job? = null
    private var rxPlayJob: Job? = null
    private var txJob: Job? = null
    private var voxJob: Job? = null
    private var openMicJob: Job? = null
    @Volatile private var pttHeld = false
    @Volatile private var tailUntilMs = 0L

    private fun nextMsgId(): Long = msgIdBase.incrementAndGet()

    /** 获取本机可用局域网/热点 IPv4 地址及子网广播地址 */
    fun findLocalNetwork(): Pair<String, List<InetAddress>> {
        var chosenIp = ""
        val broadcasts = LinkedHashSet<InetAddress>()
        runCatching { broadcasts.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress.orEmpty()
                        if (chosenIp.isBlank() || nif.name.contains("wlan", true) || nif.name.contains("ap", true)) {
                            chosenIp = ip
                        }
                        ia.broadcast?.let { broadcasts.add(it) }
                    }
                }
            }
        }
        return chosenIp to broadcasts.toList()
    }

    /** 启动对讲机监听与中继 */
    fun start(settings: AiSettings, extraPeerHost: String? = null) {
        if (_state.value.running) {
            if (!extraPeerHost.isNullOrBlank()) connectTcpPeer(extraPeerHost, TCP_PORT)
            return
        }
        if (settings.walkieGroupId.isBlank() || settings.walkieGroupToken.isBlank()) {
            _state.update { it.copy(error = "请先创建群组或扫码加入配对群组") }
            return
        }
        val (localIp, broadcasts) = findLocalNetwork()
        cachedBroadcasts = broadcasts
        val nodeId = settings.walkieNodeId.ifBlank { WalkieTalkieProtocol.newNodeId() }
        val displayName = WalkieTalkieProtocol.formatLabel(settings.walkieName, settings.walkieNumber)
        seen.clear()
        peersMap.clear()

        _state.update {
            it.copy(
                running = true,
                nodeId = nodeId,
                displayName = displayName,
                groupId = settings.walkieGroupId,
                groupToken = settings.walkieGroupToken,
                relayEnabled = settings.walkieRelayEnabled,
                shareLocation = settings.walkieShareLocation,
                localIp = localIp,
                peers = emptyList(),
                activeSpeaker = null,
                relayedCount = 0,
                statusText = if (settings.walkieRelayEnabled) "监听与中继中" else "仅监听中",
                error = null,
            )
        }

        // 启动前台保活服务，保障息屏/后台仍可接收队友喊话
        if (!settings.keepAliveEnabled) {
            startedKeepAliveByUs = true
        }
        runCatching { KeepAliveService.start(context) }

        startSockets()
        startRxPlayLoop()
        startHeartbeat()
        messageHub.start(
            groupId = settings.walkieGroupId,
            groupToken = settings.walkieGroupToken,
            nodeId = nodeId,
            displayName = displayName,
            relayEnabled = settings.walkieRelayEnabled,
            localIpProvider = { _state.value.localIp },
            peerIpsProvider = { peersMap.values.map { it.ip }.distinct() },
            peerMapProvider = { peersMap.values.associate { it.nodeId to it.ip } },
        )
        bleRelay.start(
            groupId = settings.walkieGroupId,
            nodeId = nodeId,
            relayEnabled = settings.walkieRelayEnabled,
            myLatProvider = { _state.value.myLat },
            myLonProvider = { _state.value.myLon },
            myAccProvider = { _state.value.myAccuracyM },
        )
        internetRelay.start(
            serverUrl = settings.walkieRelayServerUrl,
            groupId = settings.walkieGroupId,
            groupToken = settings.walkieGroupToken,
            nodeId = nodeId,
            displayName = displayName,
        )
        videoEngine.startService(
            groupId = settings.walkieGroupId,
            groupToken = settings.walkieGroupToken,
            nodeId = nodeId,
            displayName = displayName,
        )
        if (!extraPeerHost.isNullOrBlank()) {
            connectTcpPeer(extraPeerHost, TCP_PORT)
        }
        LogStore.log("walkie", "对讲机已启动：$displayName 群组=${settings.walkieGroupId} ip=$localIp")
    }

    /** 停止对讲机监听与中继 */
    fun stop(keepAliveSetting: Boolean) {
        if (!_state.value.running) return
        stopTalk()
        val st = _state.value
        if (st.groupId.isNotBlank() && st.groupToken.isNotBlank()) {
            val bye = Packet(
                type = TYPE_BYE,
                ttl = WalkieTalkieProtocol.DEFAULT_TTL,
                hops = 0,
                groupId = st.groupId,
                msgId = nextMsgId(),
                senderId = st.nodeId,
                senderName = st.displayName,
                senderTcpPort = TCP_PORT,
                seq = seqGen.incrementAndGet(),
                payload = ByteArray(0),
            )
            val bytes = WalkieTalkieProtocol.encode(bye, st.groupToken)
            scope.launch { broadcastAndForward(bytes, excludeIp = null, excludeSocket = null) }
        }
        heartbeatJob?.cancel(); heartbeatJob = null
        voxJob?.cancel(); voxJob = null
        openMicJob?.cancel(); openMicJob = null
        rxPlayJob?.cancel(); rxPlayJob = null
        rxAudioQueue.clear()
        udpRxJob?.cancel(); udpRxJob = null
        tcpAcceptJob?.cancel(); tcpAcceptJob = null
        messageHub.stop()
        bleRelay.stop()
        videoEngine.stopService()
        internetRelay.stop()
        runCatching { udpSocket?.close() }; udpSocket = null
        runCatching { tcpServer?.close() }; tcpServer = null
        tcpNeighbors.values.forEach { runCatching { it.close() } }
        tcpNeighbors.clear()
        releaseAudioTrack()
        peersMap.clear()
        lastWifiAudioAt.clear()
        _state.update {
            it.copy(
                running = false,
                transmitting = false,
                peers = emptyList(),
                activeSpeaker = null,
                txLevel = 0f,
                statusText = "未开启",
            )
        }
        if (startedKeepAliveByUs && !keepAliveSetting) {
            startedKeepAliveByUs = false
            runCatching { KeepAliveService.stop(context) }
        }
        LogStore.log("walkie", "对讲机已停止")
    }

    fun setMuted(muted: Boolean) {
        _state.update { it.copy(muted = muted) }
    }

    fun setRelayEnabled(enabled: Boolean) {
        _state.update {
            it.copy(
                relayEnabled = enabled,
                statusText = if (it.running) {
                    if (enabled) "监听与中继中" else "仅监听中"
                } else it.statusText,
            )
        }
        messageHub.updateRelayEnabled(enabled)
        bleRelay.updateRelayEnabled(enabled)
    }

    /** 收到 BLE 零连接多跳位置接力帧：若已有同 nodeHash 队友则融合更新位置，否则以蓝牙接力队友展示 */
    private fun onBleLocationFrame(frame: WalkieTalkieProtocol.BleRelayFrame, rssiDbm: Int) {
        val now = System.currentTimeMillis()
        val hasGps = frame.lat != 0.0 || frame.lon != 0.0
        val accM = if (frame.accuracyM < 255) frame.accuracyM.toFloat() else -1f
        val matchedKey = peersMap.keys.firstOrNull { WalkieTalkieProtocol.shortHash4(it) == frame.nodeHash }
        val key = matchedKey ?: "ble_${frame.nodeHash.toUInt().toString(16)}"
        val old = peersMap[key]
        val acceptLoc = hasGps && (
            old?.lat == null ||
                frame.hops <= old.hops ||
                (accM > 0f && (old.accuracyM <= 0f || accM + 10f < old.accuracyM))
            )
        peersMap[key] = PeerInfo(
            nodeId = old?.nodeId ?: key,
            displayName = old?.displayName ?: "蓝牙队友-${frame.nodeHash.toUInt().toString(16).takeLast(4).uppercase()}",
            ip = old?.ip ?: "BLE($rssiDbm dBm)",
            tcpPort = old?.tcpPort ?: TCP_PORT,
            hops = if (old != null && now - old.lastSeenAt < 4000L) minOf(old.hops, frame.hops) else frame.hops,
            lastSeenAt = now,
            speaking = old?.speaking ?: false,
            lat = if (acceptLoc) frame.lat else old?.lat,
            lon = if (acceptLoc) frame.lon else old?.lon,
            accuracyM = if (acceptLoc) accM else (old?.accuracyM ?: -1f),
            locSource = if (acceptLoc) "BLE接力" else (old?.locSource ?: "BLE接力"),
            locationAt = if (acceptLoc) now else (old?.locationAt ?: 0L),
        )
        _state.update { it.copy(peers = peersMap.values.sortedBy { p -> p.displayName }) }
    }

    /** 权限授权后手动重启 BLE 接力 */
    fun startBleRelayIfReady() {
        val st = _state.value
        if (!st.running || st.groupId.isBlank() || st.nodeId.isBlank()) return
        bleRelay.start(
            groupId = st.groupId,
            nodeId = st.nodeId,
            relayEnabled = st.relayEnabled,
            myLatProvider = { _state.value.myLat },
            myLonProvider = { _state.value.myLon },
            myAccProvider = { _state.value.myAccuracyM },
        )
    }

    /** 保存并重连互联网公网中转通道 */
    fun applyInternetRelayUrl(url: String) {
        val st = _state.value
        if (!st.running) return
        internetRelay.start(url, st.groupId, st.groupToken, st.nodeId, st.displayName)
    }

    /** 处理公网中转收到的数据（文本/语音帧/位置心跳/ACK） */
    private fun onInternetEvent(obj: kotlinx.serialization.json.JsonObject) {
        val st = _state.value
        if (!st.running) return
        val kind = obj["kind"]?.toString()?.trim('"').orEmpty()
        val senderId = obj["senderId"]?.toString()?.trim('"').orEmpty()
        val senderName = obj["senderName"]?.toString()?.trim('"').orEmpty().ifBlank { "远端队友" }
        val payload = obj["payload"]?.toString()?.trim('"').orEmpty()
        if (senderId.isBlank() || senderId == st.nodeId) return
        val now = System.currentTimeMillis()
        when (kind) {
            "hello" -> {
                val lat = obj["lat"]?.toString()?.trim('"')?.toDoubleOrNull()
                val lon = obj["lon"]?.toString()?.trim('"')?.toDoubleOrNull()
                val acc = obj["acc"]?.toString()?.trim('"')?.toFloatOrNull() ?: -1f
                val old = peersMap[senderId]
                peersMap[senderId] = PeerInfo(
                    nodeId = senderId,
                    displayName = senderName,
                    ip = old?.ip ?: "公网中转",
                    tcpPort = old?.tcpPort ?: TCP_PORT,
                    hops = old?.hops ?: 0,
                    lastSeenAt = now,
                    speaking = old?.speaking ?: false,
                    lat = lat ?: old?.lat,
                    lon = lon ?: old?.lon,
                    accuracyM = if (lat != null) acc else (old?.accuracyM ?: -1f),
                    locSource = if (lat != null) "公网中转" else old?.locSource.orEmpty(),
                    locationAt = if (lat != null) now else (old?.locationAt ?: 0L),
                )
                _state.update { it.copy(peers = peersMap.values.sortedBy { p -> p.displayName }) }
            }
            "audio" -> {
                // 1. 严格去重：同一 msgId 已通过 Wi-Fi 局域网收到过则直接丢弃，根治重复播报
                val msgIdLong = obj["msgId"]?.toString()?.trim('"')?.toLongOrNull()
                if (msgIdLong != null && !seen.markIfNew(msgIdLong)) return
                // 2. Wi-Fi 优先滞回锁定：2.5s 内收到过该队友的 Wi-Fi 局域网语音帧时，屏蔽滞后的公网中转重复帧
                val lastWifi = lastWifiAudioAt[senderId] ?: 0L
                if (lastWifi > 0L && (now - lastWifi) <= WIFI_AUDIO_HOLD_MS) return
                val pcm = runCatching { android.util.Base64.decode(payload, android.util.Base64.DEFAULT) }.getOrNull() ?: return
                lastSpeakerAt = now
                val rxLvl = computeRmsLevel(pcm)
                _state.update {
                    it.copy(
                        activeSpeaker = senderName,
                        activeSpeakerHops = 0,
                        rxLevel = rxLvl,
                    )
                }
                if (!st.muted && !st.transmitting) playPcmFrame(pcm)
            }
            "text" -> {
                val msgId = obj["msgId"]?.toString()?.trim('"').orEmpty().ifBlank { java.util.UUID.randomUUID().toString() }
                messageHub.receiveExternalText(msgId, senderId, senderName, payload)
                internetRelay.pushEvent("ack", java.util.UUID.randomUUID().toString(), msgId)
            }
            "ack" -> {
                if (payload.isNotBlank()) messageHub.receiveExternalAck(payload, senderId)
            }
            "video_sig", "video_frame" -> {
                videoEngine.onInternetEvent(kind, obj)
            }
        }
    }

    /** 手动触发立即重连（也可在界面提示恢复失败时点击，无需停监听或重启应用） */
    fun reconnectNow() {
        if (!_state.value.running) return
        _state.update { it.copy(error = null) }
        onAppResumed()
    }

    /**
     * 应用从后台回到前台时调用：自愈鸿蒙/安卓后台可能被系统静默冻结的 AudioTrack 与 Socket。
     */
    fun onAppResumed() {
        val st = _state.value
        if (!st.running) return
        scope.launch {
            val (ip, broadcasts) = findLocalNetwork()
            cachedBroadcasts = broadcasts
            if (ip.isNotBlank() && ip != st.localIp) {
                _state.update { it.copy(localIp = ip) }
            }
            // 1. 强制检测并恢复播放音轨（鸿蒙后台常静默暂停/销毁 AudioTrack）
            val track = audioTrack
            if (track == null || track.state != AudioTrack.STATE_INITIALIZED || track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                releaseAudioTrack()
                ensureAudioTrack()
            }
            // 2. 确保播放线程存活
            if (rxPlayJob?.isActive != true) startRxPlayLoop()
            // 3. 若 UDP / TCP socket 被系统回收、挂起报错或超过 10 秒无收包，自动重建并清除瞬断报错
            val now = System.currentTimeMillis()
            val udpDead = udpSocket == null || udpSocket!!.isClosed || (udpRxJob?.isActive != true)
            val udpStale = lastRxPacketAt > 0L && now - lastRxPacketAt > 10_000L
            if (udpDead || udpStale || st.error != null) {
                restartUdpSocket()
            }
            val tcpDead = tcpServer == null || tcpServer!!.isClosed || (tcpAcceptJob?.isActive != true)
            if (tcpDead) {
                restartTcpServer()
            }
            // 4. 联动自愈文字消息、视频通道与公网中转
            messageHub.onAppResumed()
            videoEngine.onAppResumed()
            internetRelay.reconnectIfNeeded()
            // 5. 等待 socket 绑定后补发一条 HELLO 刷新路由表
            delay(150)
            val cur = _state.value
            if (cur.running && cur.groupId.isNotBlank() && cur.groupToken.isNotBlank()) {
                val locPayload = if (cur.shareLocation && cur.myLat != null && cur.myLon != null) {
                    WalkieTalkieProtocol.encodeLocationPayload(cur.myLat, cur.myLon)
                } else ByteArray(0)
                val hello = Packet(
                    type = TYPE_HELLO,
                    ttl = WalkieTalkieProtocol.DEFAULT_TTL,
                    hops = 0,
                    groupId = cur.groupId,
                    msgId = nextMsgId(),
                    senderId = cur.nodeId,
                    senderName = cur.displayName,
                    senderTcpPort = TCP_PORT,
                    seq = seqGen.incrementAndGet(),
                    payload = locPayload,
                )
                seen.markIfNew(hello.msgId)
                broadcastAndForward(WalkieTalkieProtocol.encode(hello, cur.groupToken), null, null)
            }
            LogStore.log("walkie", "前台恢复自愈完成 ip=${_state.value.localIp}")
        }
    }

    private fun startRxPlayLoop() {
        rxPlayJob?.cancel()
        rxPlayJob = scope.launch {
            while (isActive && _state.value.running) {
                val frame = runCatching {
                    rxAudioQueue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                }.getOrNull() ?: continue
                writePcmWithRecovery(frame)
            }
        }
    }

    fun setPostRollMs(ms: Int) {
        _state.update { it.copy(postRollMs = ms.coerceIn(0, 1200)) }
    }

    fun setBeepCueEnabled(enabled: Boolean) {
        _state.update { it.copy(beepCueEnabled = enabled) }
    }

    fun setDenoiseEnabled(enabled: Boolean) {
        _state.update { it.copy(denoiseEnabled = enabled) }
        if (!enabled) audioProcessor.reset()
    }

    fun setAntiHowlingEnabled(enabled: Boolean) {
        _state.update { it.copy(antiHowlingEnabled = enabled) }
    }

    fun setShareLocation(enabled: Boolean) {
        _state.update { it.copy(shareLocation = enabled) }
    }

    /** 开启/关闭声控免按（VOX）：带 320ms 环形预录缓冲，开口自动带上头音、停顿自动收尾 */
    fun setVoxEnabled(enabled: Boolean) {
        if (enabled && _state.value.openMicEnabled) {
            setOpenMicEnabled(false)
        }
        _state.update { it.copy(voxEnabled = enabled) }
        if (enabled && _state.value.running && !_state.value.hostMuted) {
            startVoxLoop()
        } else {
            voxJob?.cancel()
            voxJob = null
            if (!_state.value.transmitting && !_state.value.openMicEnabled) {
                runCatching { WakeHub.setStandbyAllowed(true) }
            }
        }
    }

    /** 开启/关闭麦克风一直开启（常开自由麦，视频通话中可选择此模式） */
    fun setOpenMicEnabled(enabled: Boolean) {
        if (enabled && _state.value.voxEnabled) {
            voxJob?.cancel()
            voxJob = null
            _state.update { it.copy(voxEnabled = false) }
        }
        _state.update { it.copy(openMicEnabled = enabled) }
        if (enabled && _state.value.running && !_state.value.hostMuted) {
            startOpenMicLoop()
        } else {
            openMicJob?.cancel()
            openMicJob = null
            if (!pttHeld && !_state.value.voxEnabled) {
                _state.update { it.copy(transmitting = false, tailHolding = false, txLevel = 0f) }
                runCatching { WakeHub.setStandbyAllowed(true) }
            }
        }
    }

    /** 房主控麦状态同步：被静音时立刻停录并阻断发声；解除静音后按所选模式自动恢复 */
    fun setHostMuted(muted: Boolean) {
        val prev = _state.value.hostMuted
        if (prev == muted) return
        _state.update { it.copy(hostMuted = muted) }
        if (muted) {
            pttHeld = false
            tailUntilMs = 0L
            txJob?.cancel(); txJob = null
            voxJob?.cancel(); voxJob = null
            openMicJob?.cancel(); openMicJob = null
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            audioRecord = null
            _state.update { it.copy(transmitting = false, tailHolding = false, txLevel = 0f) }
            // 被房主静音后释放麦克风，允许继续呼唤小源问答
            runCatching { WakeHub.setStandbyAllowed(true) }
        } else if (_state.value.running) {
            when {
                _state.value.openMicEnabled -> startOpenMicLoop()
                _state.value.voxEnabled -> startVoxLoop()
            }
        }
    }

    /** 手动补充连接一个直连 TCP 邻居（用于路由器隔离 UDP 广播时的跨跳中继） */
    fun connectTcpPeer(host: String, port: Int = TCP_PORT) {
        val h = host.trim()
        if (h.isBlank() || h == _state.value.localIp) return
        if (tcpNeighbors.containsKey(h)) return
        scope.launch {
            runCatching {
                val sock = Socket()
                sock.connect(InetSocketAddress(h, port), 3000)
                sock.tcpNoDelay = true
                tcpNeighbors[h] = sock
                sendHelloOnce(sock)
                readTcpLoop(h, sock)
            }.onFailure {
                tcpNeighbors.remove(h)
            }
        }
    }

    private fun startSockets() {
        restartUdpSocket()
        restartTcpServer()
    }

    private fun restartUdpSocket() {
        udpRxJob?.cancel()
        runCatching { udpSocket?.close() }
        udpSocket = null
        udpRxJob = scope.launch {
            var failCount = 0
            while (isActive && _state.value.running) {
                var sock: DatagramSocket? = null
                val result = runCatching {
                    sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        bind(InetSocketAddress(UDP_PORT))
                    }
                    udpSocket = sock
                    failCount = 0
                    // 绑定监听成功，清除此前因后台挂起/网络闪断留下的提示
                    _state.update { cur ->
                        if (cur.error != null) cur.copy(error = null) else cur
                    }
                    val buf = ByteArray(4096)
                    while (isActive && _state.value.running && !sock!!.isClosed) {
                        val dp = DatagramPacket(buf, buf.size)
                        sock!!.receive(dp)
                        val srcIp = dp.address?.hostAddress.orEmpty()
                        handleIncomingBytes(dp.data, dp.length, srcIp, null)
                    }
                }
                runCatching { sock?.close() }
                if (udpSocket === sock) udpSocket = null
                val err = result.exceptionOrNull()
                if (!isActive || !_state.value.running) break
                if (err is kotlinx.coroutines.CancellationException) throw err
                failCount++
                LogStore.log("walkie", "UDP 通道中断（第 $failCount 次），自动恢复中：${err?.message}")
                if (failCount >= 2) {
                    val friendly = friendlySocketError(err, "语音监听")
                    _state.update { it.copy(error = "$friendly，正在自动重连…") }
                }
                val backoffMs = when (failCount) {
                    1 -> 350L
                    2 -> 800L
                    3 -> 1_500L
                    4 -> 3_000L
                    else -> 5_000L
                }
                delay(backoffMs)
            }
        }
    }

    private fun restartTcpServer() {
        tcpAcceptJob?.cancel()
        runCatching { tcpServer?.close() }
        tcpServer = null
        tcpAcceptJob = scope.launch {
            var failCount = 0
            while (isActive && _state.value.running) {
                var srv: ServerSocket? = null
                val result = runCatching {
                    srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(TCP_PORT))
                    }
                    tcpServer = srv
                    failCount = 0
                    while (isActive && _state.value.running && !srv!!.isClosed) {
                        val client = srv!!.accept()
                        val ip = client.inetAddress?.hostAddress.orEmpty()
                        client.tcpNoDelay = true
                        tcpNeighbors[ip] = client
                        scope.launch { readTcpLoop(ip, client) }
                    }
                }
                runCatching { srv?.close() }
                if (tcpServer === srv) tcpServer = null
                val err = result.exceptionOrNull()
                if (!isActive || !_state.value.running) break
                if (err is kotlinx.coroutines.CancellationException) throw err
                failCount++
                LogStore.log("walkie", "TCP 中继端口中断（第 $failCount 次），自动重连中：${err?.message}")
                delay((failCount * 600L).coerceAtMost(5_000L))
            }
        }
    }

    private fun readTcpLoop(ip: String, sock: Socket) {
        runCatching {
            val dis = DataInputStream(sock.getInputStream())
            while (_state.value.running && !sock.isClosed) {
                val len = dis.readInt()
                if (len !in 40..4096) break
                val data = ByteArray(len)
                dis.readFully(data)
                handleIncomingBytes(data, len, ip, sock)
            }
        }
        tcpNeighbors.remove(ip, sock)
        runCatching { sock.close() }
    }

    /**
     * 室外卫星 GPS + 室内/城市 Wi-Fi/网络辅助定位融合优选：
     * 取 2 分钟内最新、精度最高的真实系统定位（严禁编造坐标）。
     */
    @SuppressLint("MissingPermission")
    private fun bestFusedLocation(): Triple<Double, Double, Pair<Float, String>>? {
        if (!com.lvyoubao.app.data.LocationContext.hasPermission(context)) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
        val now = System.currentTimeMillis()
        val gpsLoc = runCatching { lm?.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER) }.getOrNull()
        val netLoc = runCatching { lm?.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER) }.getOrNull()
        val candidates = listOfNotNull(
            gpsLoc?.let { it to "卫星" },
            netLoc?.let { it to "Wi-Fi辅助" },
        ).filter { (loc, _) -> now - loc.time <= 120_000L }
        val picked = if (candidates.size == 2) {
            val (gLoc, gSrc) = candidates[0]
            val (nLoc, nSrc) = candidates[1]
            // GPS 足够新且精度优于网络时优先卫星；否则按更准/更新者选取
            if (gLoc.accuracy <= nLoc.accuracy + 15f && now - gLoc.time <= 60_000L) gLoc to gSrc
            else if (nLoc.time > gLoc.time + 30_000L && nLoc.accuracy < 120f) nLoc to nSrc
            else gLoc to gSrc
        } else {
            candidates.firstOrNull()
        }
        if (picked != null) {
            return Triple(picked.first.latitude, picked.first.longitude, picked.first.accuracy to picked.second)
        }
        return runCatching { com.lvyoubao.app.data.LocationContext.current(context) }.getOrNull()?.let {
            Triple(it.lat, it.lon, -1f to "缓存定位")
        }
    }

    /** 读取当前 Wi-Fi 信号强度粗略距离等级（仅用于无 GPS 时的参考，不编造方位） */
    private fun currentWifiRssiHint(): String = runCatching {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        @Suppress("DEPRECATION")
        val rssi = wm?.connectionInfo?.rssi ?: -127
        if (rssi in -100..-1) WalkieTalkieProtocol.rssiRangeLabel(rssi) else ""
    }.getOrDefault("")

    private fun startHeartbeat() {
        heartbeatJob = scope.launch {
            while (isActive && _state.value.running) {
                val st = _state.value
                val (ip, broadcasts) = findLocalNetwork()
                cachedBroadcasts = broadcasts
                val fused = if (st.shareLocation) bestFusedLocation() else null
                val rssiHint = currentWifiRssiHint()
                _state.update {
                    it.copy(
                        localIp = if (ip.isNotBlank()) ip else it.localIp,
                        myLat = fused?.first ?: it.myLat,
                        myLon = fused?.second ?: it.myLon,
                        myAccuracyM = fused?.third?.first ?: it.myAccuracyM,
                        myLocSource = fused?.third?.second ?: it.myLocSource,
                        wifiRssiHint = rssiHint,
                    )
                }
                val locPayload = if (st.shareLocation) {
                    WalkieTalkieProtocol.encodeLocationPayload(fused?.first, fused?.second, fused?.third?.first ?: -1f)
                } else ByteArray(0)
                val hello = Packet(
                    type = TYPE_HELLO,
                    ttl = WalkieTalkieProtocol.DEFAULT_TTL,
                    hops = 0,
                    groupId = st.groupId,
                    msgId = nextMsgId(),
                    senderId = st.nodeId,
                    senderName = st.displayName,
                    senderTcpPort = TCP_PORT,
                    seq = seqGen.incrementAndGet(),
                    payload = locPayload,
                )
                seen.markIfNew(hello.msgId)
                broadcastAndForward(WalkieTalkieProtocol.encode(hello, st.groupToken), null, null)

                // 清理超过 15 秒未见心跳的离线队友
                val now = System.currentTimeMillis()
                peersMap.entries.removeIf { now - it.value.lastSeenAt > 15_000L }
                val speakerExpired = st.activeSpeaker != null && now - lastSpeakerAt > 1500L
                _state.update {
                    it.copy(
                        peers = peersMap.values.sortedBy { p -> p.displayName },
                        activeSpeaker = if (speakerExpired) null else it.activeSpeaker,
                        activeSpeakerHops = if (speakerExpired) 0 else it.activeSpeakerHops,
                    )
                }
                delay(4000)
            }
        }
    }

    private fun sendHelloOnce(sock: Socket) {
        val st = _state.value
        if (!st.running) return
        val hello = Packet(
            type = TYPE_HELLO,
            ttl = WalkieTalkieProtocol.DEFAULT_TTL,
            hops = 0,
            groupId = st.groupId,
            msgId = nextMsgId(),
            senderId = st.nodeId,
            senderName = st.displayName,
            senderTcpPort = TCP_PORT,
            seq = seqGen.incrementAndGet(),
            payload = ByteArray(0),
        )
        seen.markIfNew(hello.msgId)
        sendTcpBytes(sock, WalkieTalkieProtocol.encode(hello, st.groupToken))
    }

    private fun handleIncomingBytes(data: ByteArray, length: Int, srcIp: String, srcSocket: Socket?) {
        val st = _state.value
        if (!st.running) return
        val pkt = WalkieTalkieProtocol.decode(data, length, st.groupId, st.groupToken) ?: return
        val isFromSelf = pkt.senderId == st.nodeId
        val isNew = seen.markIfNew(pkt.msgId)
        if (!isNew || isFromSelf) return

        // 更新队友表（保留跳数最小的路径信息）
        val now = System.currentTimeMillis()
        lastRxPacketAt = now
        when (pkt.type) {
            TYPE_BYE -> {
                peersMap.remove(pkt.senderId)
                _state.update { it.copy(peers = peersMap.values.sortedBy { p -> p.displayName }) }
            }
            TYPE_HELLO -> {
                val loc = WalkieTalkieProtocol.decodeLocationPayloadExt(pkt.payload)
                val old = peersMap[pkt.senderId]
                // 位置新鲜度与精度优先：避免绕了多跳的旧包回溯覆盖更新/更准的坐标
                val acceptNewLoc = loc != null && (
                    old?.lat == null ||
                        pkt.hops <= (old.hops + 1) ||
                        (loc.third > 0f && (old.accuracyM <= 0f || loc.third + 10f < old.accuracyM))
                    )
                peersMap[pkt.senderId] = PeerInfo(
                    nodeId = pkt.senderId,
                    displayName = pkt.senderName,
                    ip = srcIp,
                    tcpPort = pkt.senderTcpPort,
                    hops = if (old != null && now - old.lastSeenAt < 3000L) minOf(old.hops, pkt.hops) else pkt.hops,
                    lastSeenAt = now,
                    speaking = false,
                    lat = if (acceptNewLoc) loc!!.first else old?.lat,
                    lon = if (acceptNewLoc) loc!!.second else old?.lon,
                    accuracyM = if (acceptNewLoc) loc!!.third else (old?.accuracyM ?: -1f),
                    locSource = if (acceptNewLoc) {
                        if (loc!!.third in 0.1f..25f) "卫星" else "Wi-Fi辅助"
                    } else old?.locSource.orEmpty(),
                    locationAt = if (acceptNewLoc) now else (old?.locationAt ?: 0L),
                )
                _state.update { it.copy(peers = peersMap.values.sortedBy { p -> p.displayName }) }
            }
            TYPE_AUDIO -> {
                lastSpeakerAt = now
                lastWifiAudioAt[pkt.senderId] = now
                val old = peersMap[pkt.senderId]
                val rxLvl = if (pkt.payload.isNotEmpty()) computeRmsLevel(pkt.payload) else 0f
                peersMap[pkt.senderId] = PeerInfo(
                    nodeId = pkt.senderId,
                    displayName = pkt.senderName,
                    ip = srcIp,
                    tcpPort = pkt.senderTcpPort,
                    hops = pkt.hops,
                    lastSeenAt = now,
                    speaking = true,
                    lat = old?.lat,
                    lon = old?.lon,
                    locationAt = old?.locationAt ?: 0L,
                )
                _state.update {
                    it.copy(
                        activeSpeaker = pkt.senderName,
                        activeSpeakerHops = pkt.hops,
                        rxLevel = rxLvl,
                        peers = peersMap.values.sortedBy { p -> p.displayName },
                    )
                }
                if (!st.muted && !st.transmitting && pkt.payload.isNotEmpty()) {
                    playPcmFrame(pkt.payload)
                }
            }
            TYPE_AUDIO_END -> {
                peersMap[pkt.senderId]?.let { old ->
                    peersMap[pkt.senderId] = old.copy(speaking = false, lastSeenAt = now)
                }
                _state.update {
                    it.copy(
                        activeSpeaker = if (it.activeSpeaker == pkt.senderName) null else it.activeSpeaker,
                        activeSpeakerHops = if (it.activeSpeaker == pkt.senderName) 0 else it.activeSpeakerHops,
                        rxLevel = 0f,
                        peers = peersMap.values.sortedBy { p -> p.displayName },
                    )
                }
            }
        }

        // Mesh 无中心自动中继转发：只要 ttl > 1 且本机开启中继，就减跳数转发给其他邻居；
        // 控制面/心跳包增加 50~220ms 随机抖动退避，防止多机同时回传造成广播风暴
        if (WalkieTalkieProtocol.shouldRelay(pkt, st.relayEnabled, isDuplicate = false, isFromSelf = false)) {
            val forwarded = WalkieTalkieProtocol.relayCopy(pkt)
            val fwdBytes = WalkieTalkieProtocol.encode(forwarded, st.groupToken)
            if (pkt.type == TYPE_AUDIO) {
                broadcastAndForward(fwdBytes, excludeIp = srcIp, excludeSocket = srcSocket)
            } else {
                scope.launch {
                    delay(kotlin.random.Random.nextLong(50L, 220L))
                    if (_state.value.running) {
                        broadcastAndForward(fwdBytes, excludeIp = srcIp, excludeSocket = srcSocket)
                    }
                }
            }
            _state.update { it.copy(relayedCount = it.relayedCount + 1) }
        }
    }

    private fun broadcastAndForward(bytes: ByteArray, excludeIp: String?, excludeSocket: Socket?) {
        val sock = udpSocket
        if (sock != null && !sock.isClosed) {
            // 使用缓存的广播地址列表，严禁在 40ms 音频帧热路径遍历网卡导致卡顿断声
            val bcasts = cachedBroadcasts
            if (bcasts.isNotEmpty()) {
                bcasts.forEach { addr ->
                    runCatching { sock.send(DatagramPacket(bytes, bytes.size, addr, UDP_PORT)) }
                }
            } else {
                runCatching { sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName("255.255.255.255"), UDP_PORT)) }
            }
            // 对已知直连邻居额外单播，增强部分路由器/鸿蒙热点广播被抑制时的可达率
            peersMap.values.forEach { p ->
                if (p.hops == 0 && p.ip.isNotBlank() && p.ip != excludeIp && p.ip != _state.value.localIp) {
                    runCatching { sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(p.ip), UDP_PORT)) }
                }
            }
        }
        // TCP 备用邻居转发
        tcpNeighbors.forEach { (ip, s) ->
            if (s !== excludeSocket && ip != excludeIp && !s.isClosed) {
                sendTcpBytes(s, bytes)
            }
        }
    }

    private fun sendTcpBytes(sock: Socket, bytes: ByteArray) {
        runCatching {
            synchronized(sock) {
                val dos = DataOutputStream(sock.getOutputStream())
                dos.writeInt(bytes.size)
                dos.write(bytes)
                dos.flush()
            }
        }.onFailure {
            runCatching { sock.close() }
        }
    }

    /** 创建最优音频采集器：优先 VOICE_COMMUNICATION（硬件回声消除/降噪友好），失败自动回退 MIC */
    @SuppressLint("MissingPermission")
    private fun createWalkieAudioRecord(): Pair<AudioRecord, Triple<AcousticEchoCanceler?, NoiseSuppressor?, AutomaticGainControl?>>? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(FRAME_BYTES * 2)
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
        )
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf,
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                val sid = rec.audioSessionId
                val aec = runCatching {
                    if (AcousticEchoCanceler.isAvailable()) {
                        AcousticEchoCanceler.create(sid)?.apply { enabled = true }
                    } else null
                }.getOrNull()
                val ns = runCatching {
                    if (NoiseSuppressor.isAvailable()) {
                        NoiseSuppressor.create(sid)?.apply { enabled = true }
                    } else null
                }.getOrNull()
                val agc = runCatching {
                    if (AutomaticGainControl.isAvailable()) {
                        AutomaticGainControl.create(sid)?.apply { enabled = true }
                    } else null
                }.getOrNull()
                LogStore.log(
                    "walkie",
                    "麦克风已启用 source=${if (src == MediaRecorder.AudioSource.VOICE_COMMUNICATION) "VOICE_COMM" else "MIC"} " +
                        "hwAEC=${aec?.enabled == true} hwNS=${ns?.enabled == true} hwAGC=${agc?.enabled == true}",
                )
                return rec to Triple(aec, ns, agc)
            } else {
                runCatching { rec?.release() }
            }
        }
        return null
    }

    private fun releaseAudioEffects(effects: Triple<AcousticEchoCanceler?, NoiseSuppressor?, AutomaticGainControl?>) {
        runCatching { effects.first?.release() }
        runCatching { effects.second?.release() }
        runCatching { effects.third?.release() }
    }

    /** 对 16kHz PCM16 字节数组执行 RNNoise 神经降噪（可选，失败/超慢自动降级） */
    private fun applyRnNoise(session: RnNoise.Session?, pcm: ByteArray): ByteArray {
        if (session == null || !session.active || pcm.size < 320) return pcm
        val count = pcm.size / 2
        // RNNoise 按 10ms = 160 采样 @ 16kHz 处理
        val valid = (count / 160) * 160
        if (valid <= 0) return pcm
        val shorts = ShortArray(valid)
        for (i in 0 until valid) {
            shorts[i] = ((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xFF)).toShort()
        }
        val vad = session.processInPlace(shorts, SAMPLE_RATE)
        if (vad < 0f) return pcm
        val out = pcm.copyOf()
        for (i in 0 until valid) {
            val s = shorts[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** 按住说话开始（支持就绪提示音 + 硬件/RNNoise/DSP 降噪防啸叫 + 松手尾音延录） */
    @SuppressLint("MissingPermission")
    fun startTalk() {
        val st = _state.value
        if (!st.running) return
        if (st.hostMuted) {
            _state.update { it.copy(error = "已被房主静音，等待房主开启麦克风") }
            return
        }
        pttHeld = true
        tailUntilMs = 0L
        if (st.transmitting) {
            _state.update { it.copy(tailHolding = false) }
            return
        }
        // 立刻丢弃未播完的远端残余音频，避免松手→按下瞬间把外放尾音录回造成啸叫
        rxAudioQueue.clear()
        // 让出待机唤醒麦克风，避免 Android 8.1/部分机型 AudioRecord 冲突
        runCatching { WakeHub.setStandbyAllowed(false) }
        _state.update { it.copy(transmitting = true, tailHolding = false, txLevel = 0f, error = null) }

        txJob = scope.launch {
            val created = createWalkieAudioRecord()
            if (created == null) {
                pttHeld = false
                _state.update { it.copy(transmitting = false, tailHolding = false, error = "麦克风启动失败，请检查录音权限") }
                if (!_state.value.voxEnabled) runCatching { WakeHub.setStandbyAllowed(true) }
                return@launch
            }
            val (rec, effects) = created
            audioRecord = rec
            // 若设备已启用硬件 NoiseSuppressor，不再叠加 RNNoise 的 3x 线性重采样，防止双重降噪导致声音发闷发糊
            val hasHwNs = effects.second?.enabled == true
            val rnSession = if (_state.value.denoiseEnabled && !hasHwNs) RnNoise.createSession() else null
            runCatching {
                rec.startRecording()
                // 麦克风真正开始采集后发出短「嘀」，提示用户现在开口不会切头字
                if (_state.value.beepCueEnabled) playCueTone(freqHz = 960.0, durationMs = 75)
                val buf = ByteArray(FRAME_BYTES)
                while (isActive && _state.value.running) {
                    val now = System.currentTimeMillis()
                    if (!pttHeld && now >= tailUntilMs) break
                    val read = rec.read(buf, 0, buf.size)
                    if (read > 0) {
                        val raw = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                        val cur = _state.value
                        val denoised = if (cur.denoiseEnabled) applyRnNoise(rnSession, raw) else raw
                        val payload = audioProcessor.processTx(
                            pcm = denoised,
                            enabled = cur.denoiseEnabled,
                            strongAntiHowling = cur.antiHowlingEnabled,
                            nowMs = now,
                        )
                        val level = computeRmsLevel(payload)
                        _state.update { it.copy(txLevel = level) }
                        emitAudioFrame(payload)
                    }
                }
            }
            runCatching { rnSession?.close() }
            runCatching { rec.stop() }
            runCatching { rec.release() }
            releaseAudioEffects(effects)
            audioRecord = null
            emitAudioEnd()
            if (_state.value.beepCueEnabled) playCueTone(freqHz = 620.0, durationMs = 55)
            _state.update { it.copy(transmitting = false, tailHolding = false, txLevel = 0f) }
            if (!_state.value.voxEnabled && !_state.value.openMicEnabled) {
                runCatching { WakeHub.setStandbyAllowed(true) }
            }
        }
    }

    /** 松手停止说话（按 postRollMs 延录尾音，防早松手吞尾字） */
    fun stopTalk() {
        pttHeld = false
        if (!_state.value.transmitting) return
        val hold = _state.value.postRollMs
        if (hold <= 0) {
            tailUntilMs = 0L
            _state.update { it.copy(transmitting = false, tailHolding = false, txLevel = 0f) }
        } else {
            tailUntilMs = System.currentTimeMillis() + hold
            _state.update { it.copy(tailHolding = true) }
        }
    }

    /** 声控免按（VOX）监听循环：带 320ms 环形预录缓冲 + 动态回声门限 + 降噪防啸叫 */
    @SuppressLint("MissingPermission")
    private fun startVoxLoop() {
        voxJob?.cancel()
        voxJob = scope.launch {
            runCatching { WakeHub.setStandbyAllowed(false) }
            val created = createWalkieAudioRecord()
            if (created == null) {
                _state.update { it.copy(voxEnabled = false, error = "声控启动失败，请检查录音权限") }
                runCatching { WakeHub.setStandbyAllowed(true) }
                return@launch
            }
            val (rec, effects) = created
            audioRecord = rec
            val hasHwNs = effects.second?.enabled == true
            val rnSession = if (_state.value.denoiseEnabled && !hasHwNs) RnNoise.createSession() else null
            val preRoll = PreRollBuffer(maxFrames = 8) // 8 × 40ms = 320ms 预录缓冲
            val buf = ByteArray(FRAME_BYTES)
            var speaking = false
            var lastVoiceAt = 0L
            runCatching {
                rec.startRecording()
                while (isActive && _state.value.running && _state.value.voxEnabled && !_state.value.hostMuted) {
                    if (pttHeld) {
                        delay(40)
                        continue
                    }
                    val read = rec.read(buf, 0, buf.size)
                    if (read <= 0) continue
                    val raw = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                    val now = System.currentTimeMillis()
                    val cur = _state.value
                    val denoised = if (cur.denoiseEnabled) applyRnNoise(rnSession, raw) else raw
                    val frame = audioProcessor.processTx(
                        pcm = denoised,
                        enabled = cur.denoiseEnabled,
                        strongAntiHowling = cur.antiHowlingEnabled,
                        nowMs = now,
                    )
                    val level = computeRmsLevel(frame)
                    // 远端正在播放或刚播完尾音时自动抬高 VOX 门槛，彻底阻止外放回灌触发啸叫
                    val threshold = if (cur.antiHowlingEnabled) {
                        audioProcessor.effectiveVoxThreshold(VOX_THRESHOLD, now)
                    } else VOX_THRESHOLD
                    val activeSpeech = level >= threshold
                    if (!speaking) {
                        preRoll.push(frame)
                        if (activeSpeech) {
                            speaking = true
                            lastVoiceAt = now
                            rxAudioQueue.clear()
                            _state.update { it.copy(transmitting = true, tailHolding = false, txLevel = level) }
                            // 把开口前 320ms 的真实预录帧一并补发，杜绝吞头字
                            preRoll.drain().forEach { emitAudioFrame(it) }
                        }
                    } else {
                        _state.update { it.copy(txLevel = level) }
                        emitAudioFrame(frame)
                        if (activeSpeech) {
                            lastVoiceAt = now
                            _state.update { it.copy(tailHolding = false) }
                        } else if (now - lastVoiceAt > VOX_HANGOVER_MS) {
                            speaking = false
                            emitAudioEnd()
                            _state.update { it.copy(transmitting = false, tailHolding = false, txLevel = 0f) }
                        } else {
                            _state.update { it.copy(tailHolding = true) }
                        }
                    }
                }
            }
            if (speaking) emitAudioEnd()
            runCatching { rnSession?.close() }
            runCatching { rec.stop() }
            runCatching { rec.release() }
            releaseAudioEffects(effects)
            if (audioRecord === rec) audioRecord = null
            _state.update { it.copy(transmitting = false, tailHolding = false, txLevel = 0f) }
        }
    }

    /** 麦克风一直开启（常开自由麦）循环：持续采集并走硬件 AEC/NS + 降噪防啸叫发送 */
    @SuppressLint("MissingPermission")
    private fun startOpenMicLoop() {
        openMicJob?.cancel()
        openMicJob = scope.launch {
            runCatching { WakeHub.setStandbyAllowed(false) }
            val created = createWalkieAudioRecord()
            if (created == null) {
                _state.update { it.copy(openMicEnabled = false, error = "常开麦克风启动失败，请检查录音权限") }
                if (!_state.value.voxEnabled) runCatching { WakeHub.setStandbyAllowed(true) }
                return@launch
            }
            val (rec, effects) = created
            audioRecord = rec
            val hasHwNs = effects.second?.enabled == true
            val rnSession = if (_state.value.denoiseEnabled && !hasHwNs) RnNoise.createSession() else null
            val buf = ByteArray(FRAME_BYTES)
            var sentAny = false
            runCatching {
                rec.startRecording()
                _state.update { it.copy(transmitting = true, tailHolding = false, error = null) }
                while (isActive && _state.value.running && _state.value.openMicEnabled && !_state.value.hostMuted) {
                    val read = rec.read(buf, 0, buf.size)
                    if (read <= 0) continue
                    val raw = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                    val now = System.currentTimeMillis()
                    val cur = _state.value
                    val denoised = if (cur.denoiseEnabled) applyRnNoise(rnSession, raw) else raw
                    val frame = audioProcessor.processTx(
                        pcm = denoised,
                        enabled = cur.denoiseEnabled,
                        strongAntiHowling = cur.antiHowlingEnabled,
                        nowMs = now,
                    )
                    val level = computeRmsLevel(frame)
                    _state.update { it.copy(transmitting = true, txLevel = level) }
                    emitAudioFrame(frame)
                    sentAny = true
                }
            }
            if (sentAny) emitAudioEnd()
            runCatching { rnSession?.close() }
            runCatching { rec.stop() }
            runCatching { rec.release() }
            releaseAudioEffects(effects)
            if (audioRecord === rec) audioRecord = null
            if (!pttHeld) {
                _state.update { it.copy(transmitting = false, tailHolding = false, txLevel = 0f) }
            }
            if (!_state.value.voxEnabled && !_state.value.openMicEnabled) {
                runCatching { WakeHub.setStandbyAllowed(true) }
            }
        }
    }

    private fun emitAudioFrame(payload: ByteArray) {
        val cur = _state.value
        val pkt = Packet(
            type = TYPE_AUDIO,
            ttl = WalkieTalkieProtocol.DEFAULT_TTL,
            hops = 0,
            groupId = cur.groupId,
            msgId = nextMsgId(),
            senderId = cur.nodeId,
            senderName = cur.displayName,
            senderTcpPort = TCP_PORT,
            seq = seqGen.incrementAndGet(),
            payload = payload,
        )
        seen.markIfNew(pkt.msgId)
        broadcastAndForward(WalkieTalkieProtocol.encode(pkt, cur.groupToken), null, null)
        if (internetRelay.status.value.connected) {
            val b64 = android.util.Base64.encodeToString(payload, android.util.Base64.NO_WRAP)
            internetRelay.pushEvent("audio", pkt.msgId.toString(), b64)
        }
    }

    private fun emitAudioEnd() {
        val cur = _state.value
        if (!cur.running) return
        val endPkt = Packet(
            type = TYPE_AUDIO_END,
            ttl = WalkieTalkieProtocol.DEFAULT_TTL,
            hops = 0,
            groupId = cur.groupId,
            msgId = nextMsgId(),
            senderId = cur.nodeId,
            senderName = cur.displayName,
            senderTcpPort = TCP_PORT,
            seq = seqGen.incrementAndGet(),
            payload = ByteArray(0),
        )
        seen.markIfNew(endPkt.msgId)
        broadcastAndForward(WalkieTalkieProtocol.encode(endPkt, cur.groupToken), null, null)
    }

    /** 合成极短轻柔正弦波提示音（就绪「嘀」/ 收尾「哒」） */
    private fun playCueTone(freqHz: Double, durationMs: Int) {
        val samples = (SAMPLE_RATE * durationMs / 1000).coerceAtLeast(160)
        val pcm = ByteArray(samples * 2)
        val fade = (samples / 6).coerceAtLeast(1)
        for (i in 0 until samples) {
            val env = minOf(1.0, i.toDouble() / fade, (samples - i).toDouble() / fade)
            val s = (kotlin.math.sin(2.0 * kotlin.math.PI * freqHz * i / SAMPLE_RATE) * 0.22 * env * 32767.0).toInt()
                .coerceIn(-32768, 32767)
            pcm[i * 2] = (s and 0xFF).toByte()
            pcm[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        playPcmFrame(pcm)
    }

    /** 真实音频环形预录缓冲区（纯队列，保存最近 maxFrames 帧真实 PCM 数据） */
    class PreRollBuffer(private val maxFrames: Int = 8) {
        private val deque = ArrayDeque<ByteArray>(maxFrames)

        @Synchronized
        fun push(frame: ByteArray) {
            if (deque.size >= maxFrames) deque.removeFirst()
            deque.addLast(frame)
        }

        @Synchronized
        fun drain(): List<ByteArray> {
            val out = deque.toList()
            deque.clear()
            return out
        }
    }

    companion object {
        const val DEFAULT_POST_ROLL_MS = 500
        const val VOX_THRESHOLD = 0.18f
        const val VOX_HANGOVER_MS = 720L
        /** Wi-Fi 音频通道锁定保持时间（ms）：在此期间忽略滞后的公网中转重复语音帧 */
        const val WIFI_AUDIO_HOLD_MS = 2_500L

        /**
         * 将系统底层英文 Socket 异常转译为用户可读的简体中文说明（绝不直接把 recvfrom/ECONNABORTED 暴露到界面）。
         */
        internal fun friendlySocketError(err: Throwable?, channel: String = "网络通道"): String {
            val raw = err?.message.orEmpty()
            return when {
                raw.contains("ECONNABORTED", ignoreCase = true) ||
                    raw.contains("connection abort", ignoreCase = true) ->
                    "${channel}被系统暂停（切后台或网络切换）"
                raw.contains("EBADF", ignoreCase = true) ||
                    raw.contains("Bad file descriptor", ignoreCase = true) ||
                    raw.contains("Socket closed", ignoreCase = true) ||
                    raw.contains("Socket is closed", ignoreCase = true) ->
                    "${channel}连接已失效"
                raw.contains("ENETUNREACH", ignoreCase = true) ||
                    raw.contains("EHOSTUNREACH", ignoreCase = true) ||
                    raw.contains("Network is unreachable", ignoreCase = true) ->
                    "当前暂无可用 Wi-Fi 或局域网"
                raw.contains("EADDRINUSE", ignoreCase = true) ||
                    raw.contains("Address already in use", ignoreCase = true) ->
                    "${channel}端口被临时占用"
                raw.contains("EACCES", ignoreCase = true) ||
                    raw.contains("Permission denied", ignoreCase = true) ->
                    "缺少局域网访问权限，请检查系统网络设置"
                raw.contains("ETIMEDOUT", ignoreCase = true) ||
                    raw.contains("timed out", ignoreCase = true) ->
                    "${channel}连接超时"
                raw.contains("ECONNRESET", ignoreCase = true) ||
                    raw.contains("Connection reset", ignoreCase = true) ->
                    "${channel}连接被重置"
                else -> "${channel}连接暂时中断"
            }
        }
    }

    private fun computeRmsLevel(pcm: ByteArray): Float {
        val count = pcm.size / 2
        if (count <= 0) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble() / 32768.0
            sum += s * s
            i += 2
        }
        return (sqrt(sum / count).toFloat() * 4f).coerceIn(0f, 1f)
    }

    private fun ensureAudioTrack(): AudioTrack? {
        audioTrack?.let {
            if (it.state == AudioTrack.STATE_INITIALIZED) {
                if (it.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    runCatching { it.play() }
                }
                return it
            }
        }
        return runCatching {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(FRAME_BYTES * 4) // 160ms 低延迟缓冲，兼顾抗抖动与实时性
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA) // 兼容鸿蒙卓易通外放与原生安卓
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            AudioTrack(attrs, fmt, minBuf, AudioTrack.MODE_STREAM, android.media.AudioManager.AUDIO_SESSION_ID_GENERATE).also {
                it.play()
                audioTrack = it
            }
        }.getOrNull()
    }

    /** 接收线程仅入队，不阻塞网络线程；队列满时丢最老帧保低延迟，并记录远端播放时间戳防回声 */
    private fun playPcmFrame(pcm: ByteArray) {
        val processed = audioProcessor.processRx(pcm, enabled = _state.value.denoiseEnabled)
        audioProcessor.markRemotePlayback(processed)
        if (!rxAudioQueue.offer(processed)) {
            rxAudioQueue.poll()
            rxAudioQueue.offer(processed)
        }
    }

    /** 独立播放线程写入 AudioTrack，遇后台被系统回收/暂停时自动重建恢复 */
    private fun writePcmWithRecovery(pcm: ByteArray) {
        val written = runCatching { ensureAudioTrack()?.write(pcm, 0, pcm.size) ?: -1 }.getOrDefault(-1)
        if (written < 0) {
            releaseAudioTrack()
            runCatching { ensureAudioTrack()?.write(pcm, 0, pcm.size) }
        }
    }

    private fun releaseAudioTrack() {
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null
    }
}
