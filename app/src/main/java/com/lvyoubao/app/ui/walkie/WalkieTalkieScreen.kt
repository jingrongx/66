package com.lvyoubao.app.ui.walkie

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.Gcj02
import com.lvyoubao.app.data.observation.FatigueEngine
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol
import com.lvyoubao.app.ui.sync.QrCodeImage
import com.lvyoubao.app.ui.sync.QrScanScreen
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.launch

private enum class WalkiePage { CALL, VIDEO, CHAT, RADAR, SETTINGS }

private fun fmtBytes(bytes: Long): String = when {
    bytes >= 1L shl 20 -> String.format(java.util.Locale.CHINA, "%.1f MB", bytes / 1048576f)
    bytes >= 1L shl 10 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

private fun openLocalFile(context: android.content.Context, path: String, mime: String) {
    val file = java.io.File(path)
    if (!file.exists()) {
        Toast.makeText(context, "文件已不存在", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "打开文件"))
    }.onFailure {
        Toast.makeText(context, "无法打开此文件：${it.message}", Toast.LENGTH_SHORT).show()
    }
}

private fun fmtDistance(meters: Float): String =
    if (meters >= 1000f) String.format(java.util.Locale.CHINA, "%.2f km", meters / 1000f)
    else "${meters.toInt()} m"

private fun openPeerInAmap(context: android.content.Context, name: String, lat: Double, lon: Double) {
    val g = Gcj02.fromWgs(lat, lon)
    val enc = { s: String -> runCatching { java.net.URLEncoder.encode(s, "UTF-8") }.getOrDefault(s) }
    val dname = enc(name)
    val links = listOf(
        "amapuri://route/plan?sourceApplication=lvyoubao&dlat=${g.first}&dlon=${g.second}&dname=$dname&dev=0&m=0&t=1",
        "https://uri.amap.com/navigation?to=${g.second},${g.first},$dname&mode=walk&policy=1&src=lvyoubao&coordinate=gaode&callnative=1",
    )
    for (link in links) {
        if (runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
        ) return
    }
    Toast.makeText(context, "未找到高德地图且无法打开网页版", Toast.LENGTH_SHORT).show()
}

/**
 * Wi-Fi 对讲机（无中心 Mesh 自中继）。
 *
 * 严格等待 DataStore 首帧真实配置就绪后再渲染与写入，杜绝默认值覆盖 largeTextMode/sparkMode。
 * 主视图只保留纯净「通话对讲界面」；设置与队友位置雷达分别独立成子页。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WalkieTalkieScreen(
    onClose: () -> Unit,
    app: TravelApp,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = app.walkieEngine
    val state by engine.state.collectAsState()
    val loadedSettings by app.settingsRepository.settings.collectAsState(initial = null)
    val settings = loadedSettings

    if (settings == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(28.dp))
        }
        return
    }

    var page by remember { mutableStateOf(WalkiePage.CALL) }
    var autoStarted by remember { mutableStateOf(false) }
    var showQrDialog by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var showManualJoin by remember { mutableStateOf(false) }
    var showEditName by remember { mutableStateOf(false) }
    var showVideoDialog by remember { mutableStateOf(false) }
    var tipMessage by remember { mutableStateOf<String?>(null) }

    var editName by remember { mutableStateOf("") }
    var editNumber by remember { mutableStateOf("") }
    var manualGroupId by remember { mutableStateOf("") }
    var manualToken by remember { mutableStateOf("") }
    var manualHost by remember { mutableStateOf("") }
    var chatInput by remember { mutableStateOf("") }
    // 定向发送目标 nodeId 集合（空=群发全员）
    var selectedTargetIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    val chatMessages by engine.messageHub.messages.collectAsState()
    val chatStatus by engine.messageHub.status.collectAsState()
    val bleStatus by engine.bleRelay.status.collectAsState()
    val internetStatus by engine.internetRelay.status.collectAsState()
    val videoState by engine.videoEngine.state.collectAsState()
    var relayUrlInput by remember(settings.walkieRelayServerUrl) { mutableStateOf(settings.walkieRelayServerUrl) }

    // 启动或配置变化时，自动同步已保存的摄像头旋转与镜像设置
    LaunchedEffect(settings.walkieCameraRotation, settings.walkieCameraMirror) {
        engine.videoEngine.applyCameraTransform(settings.walkieCameraRotation, settings.walkieCameraMirror)
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            showVideoDialog = true
        } else {
            Toast.makeText(context, "需要相机权限才能使用视频通话", Toast.LENGTH_SHORT).show()
        }
    }

    val blePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        engine.startBleRelayIfReady()
    }

    val pickImagesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            val lbl = if (selectedTargetIds.isEmpty()) "群发" else state.peers.filter { it.nodeId in selectedTargetIds }.joinToString("、") { it.displayName }.ifBlank { "指定队友" }
            engine.messageHub.sendUris(uris, "image", selectedTargetIds, lbl)
        }
    }
    val pickVideoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) {
            val lbl = if (selectedTargetIds.isEmpty()) "群发" else state.peers.filter { it.nodeId in selectedTargetIds }.joinToString("、") { it.displayName }.ifBlank { "指定队友" }
            engine.messageHub.sendUris(listOf(uri), "video", selectedTargetIds, lbl)
        }
    }
    val pickFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) {
            val lbl = if (selectedTargetIds.isEmpty()) "群发" else state.peers.filter { it.nodeId in selectedTargetIds }.joinToString("、") { it.displayName }.ifBlank { "指定队友" }
            engine.messageHub.sendUris(listOf(uri), "file", selectedTargetIds, lbl)
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) tipMessage = "需要录音权限才能按住说话"
    }

    // 首次进入且真实配置已就绪：补齐本机标识与默认群组，并自动开启监听（仅触发一次）
    LaunchedEffect(Unit) {
        if (autoStarted) return@LaunchedEffect
        autoStarted = true
        val needInitId = settings.walkieNodeId.isBlank() || settings.walkieName.isBlank()
        val needInitGroup = settings.walkieGroupId.isBlank() || settings.walkieGroupToken.isBlank()
        val effective = if (needInitId || needInitGroup) {
            val (defName, defNum) = WalkieTalkieProtocol.generateDeviceLabel()
            val newNodeId = settings.walkieNodeId.ifBlank { WalkieTalkieProtocol.newNodeId() }
            val newName = settings.walkieName.ifBlank { defName }
            val newNum = if (settings.walkieName.isBlank()) defNum else settings.walkieNumber
            val newGroupId = settings.walkieGroupId.ifBlank { WalkieTalkieProtocol.newGroupId() }
            val newToken = settings.walkieGroupToken.ifBlank { WalkieTalkieProtocol.newToken() }
            // 只局部写入 walkie_* 独立字段，绝不触碰任何主配置（API Key / 模式开关等）
            app.settingsRepository.updateWalkie(
                nodeId = newNodeId,
                name = newName,
                number = newNum,
                groupId = newGroupId,
                groupToken = newToken,
            )
            settings.copy(
                walkieNodeId = newNodeId,
                walkieName = newName,
                walkieNumber = newNum,
                walkieGroupId = newGroupId,
                walkieGroupToken = newToken,
            )
        } else {
            settings
        }
        if (!state.running) {
            engine.start(effective)
        }
    }

    // 统一退出视频房间并恢复默认按住说话（确保释放麦克风以便继续呼唤小源，杜绝后台幽灵挂房）
    val leaveVideoRoom: () -> Unit = {
        engine.setOpenMicEnabled(false)
        if (engine.videoEngine.state.value.micMode != com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_MODE_PTT) {
            engine.setVoxEnabled(false)
            engine.videoEngine.setMicMode(com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_MODE_PTT)
        }
        engine.videoEngine.leaveRoom()
        page = WalkiePage.CALL
    }

    BackHandler {
        when (page) {
            WalkiePage.VIDEO -> leaveVideoRoom()
            WalkiePage.CALL -> onClose()
            else -> page = WalkiePage.CALL
        }
    }

    val myLabel = WalkieTalkieProtocol.formatLabel(
        settings.walkieName.ifBlank { "对讲机" },
        settings.walkieNumber,
    )

    if (showScanner) {
        QrScanScreen(
            onResult = { content ->
                showScanner = false
                val invite = WalkieTalkieProtocol.parseQr(content)
                if (invite == null) {
                    tipMessage = "不是有效的 Wi-Fi 对讲机配对码"
                } else {
                    scope.launch {
                        val newNodeId = settings.walkieNodeId.ifBlank { WalkieTalkieProtocol.newNodeId() }
                        app.settingsRepository.updateWalkie(
                            nodeId = newNodeId,
                            groupId = invite.groupId,
                            groupToken = invite.token,
                        )
                        val updated = settings.copy(
                            walkieNodeId = newNodeId,
                            walkieGroupId = invite.groupId,
                            walkieGroupToken = invite.token,
                        )
                        if (state.running) engine.stop(settings.keepAliveEnabled)
                        engine.start(updated, extraPeerHost = invite.host.ifBlank { null })
                        tipMessage = "已加入对讲群组 ${invite.groupId}"
                        page = WalkiePage.CALL
                    }
                }
            },
            onClose = { showScanner = false },
        )
        return
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        val isLandscape = maxWidth > maxHeight || maxHeight < 460.dp
        val isCompactLandscape = isLandscape && maxWidth < 560.dp
        val hideHeaderForTinyVideo = page == WalkiePage.VIDEO && isCompactLandscape
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = if (hideHeaderForTinyVideo) 0.dp else if (isCompactLandscape) 8.dp else 16.dp),
        ) {
            // ---------- 统一顶栏（超小屏视频通话时隐藏，把整屏还给画面） ----------
            if (!hideHeaderForTinyVideo) Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = if (isLandscape) 2.dp else 6.dp, bottom = if (isLandscape) 2.dp else 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        when (page) {
                            WalkiePage.VIDEO -> leaveVideoRoom()
                            WalkiePage.CALL -> onClose()
                            else -> page = WalkiePage.CALL
                        }
                    },
                    modifier = if (isCompactLandscape) Modifier.size(38.dp) else Modifier,
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        when (page) {
                            WalkiePage.CALL -> "Wi-Fi 对讲"
                            WalkiePage.VIDEO -> "多人视频通话"
                            WalkiePage.CHAT -> "文字 / 文件消息"
                            WalkiePage.RADAR -> "队友位置雷达"
                            WalkiePage.SETTINGS -> "对讲机设置"
                        },
                        style = if (isLandscape) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (page == WalkiePage.CALL) {
                        Text(
                            "$myLabel · 群组 ${settings.walkieGroupId.ifBlank { "未配对" }} · ${state.peers.size} 台在线",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (page == WalkiePage.CALL) {
                    TextButton(
                        onClick = {
                            if (videoState.inCall) {
                                page = WalkiePage.VIDEO
                            } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                showVideoDialog = true
                            } else {
                                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                            }
                        },
                        contentPadding = if (isCompactLandscape) PaddingValues(horizontal = 8.dp, vertical = 0.dp) else ButtonDefaults.TextButtonContentPadding,
                        modifier = if (isCompactLandscape) Modifier.heightIn(min = 32.dp) else Modifier,
                    ) {
                        val activeCnt = videoState.activeRooms.size
                        Text(
                            when {
                                videoState.inCall -> "视频中"
                                activeCnt > 0 -> "视频($activeCnt)"
                                else -> "视频"
                            },
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            color = if (videoState.inCall || activeCnt > 0) Color(0xFF16A34A) else MaterialTheme.colorScheme.primary,
                        )
                    }
                    TextButton(
                        onClick = { page = WalkiePage.CHAT },
                        contentPadding = if (isCompactLandscape) PaddingValues(horizontal = 8.dp, vertical = 0.dp) else ButtonDefaults.TextButtonContentPadding,
                        modifier = if (isCompactLandscape) Modifier.heightIn(min = 32.dp) else Modifier,
                    ) {
                        Text(
                            if (chatMessages.isEmpty()) "消息" else "消息(${chatMessages.size})",
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                    IconButton(
                        onClick = { page = WalkiePage.RADAR },
                        modifier = if (isCompactLandscape) Modifier.size(36.dp) else Modifier,
                    ) {
                        Icon(Icons.Default.LocationOn, contentDescription = "队友位置")
                    }
                    IconButton(
                        onClick = { page = WalkiePage.SETTINGS },
                        modifier = if (isCompactLandscape) Modifier.size(36.dp) else Modifier,
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = "对讲机设置")
                    }
                }
            }

        // 全局视频来电横幅（非视频页且未在通话中时随时提示接听）
        videoState.incomingCall?.let { call ->
            if (!videoState.inCall) {
                Surface(
                    color = Color(0xFF0B7285),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${call.callerName} 发起视频邀请",
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                call.roomName + if (call.permanent) " · 常开直播" else "",
                                color = Color(0xFFE0F2FE),
                                fontSize = 11.sp,
                            )
                        }
                        TextButton(onClick = { engine.videoEngine.dismissIncomingCall() }) {
                            Text("忽略", color = Color(0xFFE0F2FE), fontSize = 12.sp)
                        }
                        Button(
                            onClick = {
                                engine.videoEngine.joinRoom(call.roomId, call.roomName, call.mode)
                                page = WalkiePage.VIDEO
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22C55E)),
                        ) {
                            Text("接听", color = Color.White, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // 群组内有进行中的视频房间（含常开直播）时常驻一键加入提示条
        if (!videoState.inCall && page == WalkiePage.CALL && videoState.activeRooms.isNotEmpty()) {
            val firstRoom = videoState.activeRooms.first()
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .clickable {
                        engine.videoEngine.joinRoom(firstRoom.roomId, firstRoom.roomName, firstRoom.mode)
                        page = WalkiePage.VIDEO
                    },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "🎥 ${firstRoom.roomName}（${firstRoom.memberIds.size}人在视频中${if (firstRoom.permanent) " · 常开" else ""}）",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text("随时加入", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }

        when (page) {
            WalkiePage.VIDEO -> {
                WalkieVideoRoomContent(
                    videoState = videoState,
                    myName = myLabel,
                    transmittingAudio = state.transmitting,
                    activeSpeakerName = state.activeSpeaker,
                    onToggleCamera = { engine.videoEngine.toggleCamera() },
                    onSwitchCamera = { engine.videoEngine.switchCamera() },
                    onRotateCamera = {
                        val nextDeg = engine.videoEngine.rotateCameraNext()
                        scope.launch { app.settingsRepository.updateWalkie(cameraRotation = nextDeg) }
                        Toast.makeText(context, "摄像头方向已设为 ${nextDeg}° 并保存", Toast.LENGTH_SHORT).show()
                    },
                    onToggleMirror = {
                        val nextMirror = engine.videoEngine.toggleMirror()
                        scope.launch { app.settingsRepository.updateWalkie(cameraMirror = nextMirror) }
                        Toast.makeText(context, if (nextMirror) "已开启额外水平镜像并保存" else "已恢复默认镜像并保存", Toast.LENGTH_SHORT).show()
                    },
                    onTogglePermanent = { engine.videoEngine.setPermanentMode(it) },
                    onMicModeChange = { nextMode ->
                        if (nextMode != com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_MODE_PTT) {
                            val hasMic = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.RECORD_AUDIO,
                            ) == PackageManager.PERMISSION_GRANTED
                            if (!hasMic) {
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                return@WalkieVideoRoomContent
                            }
                        }
                        engine.videoEngine.setMicMode(nextMode)
                        when (nextMode) {
                            com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_MODE_VOX -> {
                                engine.setOpenMicEnabled(false)
                                engine.setVoxEnabled(true)
                            }
                            com.lvyoubao.app.data.walkie.WalkieVideoProtocol.MIC_MODE_OPEN -> {
                                engine.setVoxEnabled(false)
                                engine.setOpenMicEnabled(true)
                            }
                            else -> {
                                engine.setOpenMicEnabled(false)
                                engine.setVoxEnabled(false)
                            }
                        }
                    },
                    onMuteAll = { engine.videoEngine.muteAllMembers() },
                    onUnmuteAll = { engine.videoEngine.unmuteAllMembers() },
                    onToggleMemberMute = { targetId, muted ->
                        engine.videoEngine.setMemberMicMuted(targetId, muted)
                    },
                    onStartAudioTalk = { engine.startTalk() },
                    onStopAudioTalk = { engine.stopTalk() },
                    onLeaveRoom = leaveVideoRoom,
                )
            }
            // ================= 视图 1：纯净对讲通话主界面（竖屏上下 / 横屏左右分栏） =================
            WalkiePage.CALL -> {
                val isActiveVoice = state.transmitting || state.activeSpeaker != null
                val voiceStatusSection: @Composable () -> Unit = {
                    if (isActiveVoice) {
                        val activeLevel = if (state.transmitting) state.txLevel else state.rxLevel
                        val ringColor = if (state.transmitting) Color(0xFFEF4444) else Color(0xFF10B981)
                        val outerSize = when {
                            isCompactLandscape -> 68.dp
                            isLandscape -> 96.dp
                            else -> 136.dp
                        }
                        val innerSize = when {
                            isCompactLandscape -> 54.dp
                            isLandscape -> 74.dp
                            else -> 100.dp
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(outerSize)
                                .clip(CircleShape)
                                .background(ringColor.copy(alpha = 0.14f + activeLevel * 0.24f)),
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(innerSize)
                                    .clip(CircleShape)
                                    .background(ringColor.copy(alpha = 0.92f)),
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 4.dp)) {
                                    Text(
                                        when {
                                            state.transmitting && state.tailHolding -> "尾音延录"
                                            state.transmitting -> "我正在说"
                                            else -> state.activeSpeaker!!
                                        },
                                        color = Color.White,
                                        fontSize = if (isLandscape) 13.sp else 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        when {
                                            state.transmitting -> "松手延录尾音"
                                            state.activeSpeakerHops > 0 -> "经 ${state.activeSpeakerHops} 跳中继"
                                            else -> "直连"
                                        },
                                        color = Color.White.copy(alpha = 0.9f),
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { activeLevel.coerceIn(0.05f, 1f) },
                            color = ringColor,
                            modifier = Modifier
                                .fillMaxWidth(if (isLandscape) 0.8f else 0.68f)
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                        )
                    } else if (state.muted || state.voxEnabled || !state.running) {
                        Text(
                            when {
                                !state.running -> "对讲已暂停，点右下角开启"
                                state.muted -> "当前已静音（仍在线帮忙中继）"
                                else -> "声控免按已开 · 开口自动发射"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }

                    (tipMessage ?: state.error)?.let { msg ->
                        Spacer(Modifier.height(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                msg,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (state.error != null && state.running) {
                                Text(
                                    "立即重连",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { engine.reconnectNow() }
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }

                val peerListCard: @Composable (Modifier) -> Unit = { cardModifier ->
                    ElevatedCard(
                        modifier = cardModifier,
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Column(
                            Modifier
                                .fillMaxSize()
                                .padding(
                                    horizontal = if (isCompactLandscape) 10.dp else 12.dp,
                                    vertical = if (isCompactLandscape) 8.dp else 10.dp,
                                )
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(if (isCompactLandscape) 6.dp else 8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (isCompactLandscape) "在线队友 (${state.peers.size})" else "在线队友（${state.peers.size} 台）",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = { page = WalkiePage.RADAR },
                                    contentPadding = if (isCompactLandscape) PaddingValues(horizontal = 6.dp, vertical = 0.dp) else ButtonDefaults.TextButtonContentPadding,
                                    modifier = if (isCompactLandscape) Modifier.heightIn(min = 28.dp) else Modifier,
                                ) {
                                    Text(
                                        if (isCompactLandscape) "雷达" else "雷达/方位",
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                            if (state.peers.isEmpty()) {
                                Text(
                                    "暂无同组队友在线。点右上角 ⚙️ 设置 → 出示配对码或扫码加入。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                state.peers.forEach { peer ->
                                    val distAndBearing = if (state.myLat != null && state.myLon != null && peer.lat != null && peer.lon != null) {
                                        val d = FatigueEngine.haversine(state.myLat!!, state.myLon!!, peer.lat, peer.lon)
                                        val b = FatigueEngine.bearingDeg(state.myLat!!, state.myLon!!, peer.lat, peer.lon)
                                        val accText = if (peer.accuracyM > 0f) " ±${peer.accuracyM.toInt()}m" else ""
                                        val srcText = if (peer.locSource.isNotBlank()) "(${peer.locSource})" else ""
                                        "${WalkieTalkieProtocol.bearingLabel(b)} ${fmtDistance(d)}$accText$srcText"
                                    } else if (state.wifiRssiHint.isNotBlank()) {
                                        "无GPS · ${state.wifiRssiHint}"
                                    } else {
                                        "未共享定位"
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (peer.speaking) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = peer.lat != null && peer.lon != null) {
                                                if (peer.lat != null && peer.lon != null) {
                                                    openPeerInAmap(context, peer.displayName, peer.lat, peer.lon)
                                                }
                                            },
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(
                                                horizontal = if (isCompactLandscape) 10.dp else 12.dp,
                                                vertical = if (isCompactLandscape) 8.dp else 10.dp,
                                            ),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(10.dp)
                                                    .clip(CircleShape)
                                                    .background(if (peer.speaking) Color(0xFF10B981) else Color(0xFF0D9488)),
                                            )
                                            Spacer(Modifier.width(10.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    peer.displayName + if (peer.speaking) " · 说话中" else "",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Bold,
                                                )
                                                Text(
                                                    (if (peer.hops <= 0) "直连" else "${peer.hops}跳中继") + " · $distAndBearing",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            if (peer.lat != null && peer.lon != null) {
                                                Text(
                                                    "去高德",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    fontWeight = FontWeight.Bold,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                val pttControlsRow: @Composable () -> Unit = {
                    val sideSize = when {
                        isCompactLandscape -> if (isActiveVoice) 40.dp else 44.dp
                        isLandscape -> 48.dp
                        else -> 58.dp
                    }
                    val pttSize = when {
                        isCompactLandscape -> if (isActiveVoice) 84.dp else 96.dp
                        isLandscape -> 94.dp
                        else -> 116.dp
                    }

                    val muteControl: @Composable () -> Unit = {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Surface(
                                shape = CircleShape,
                                color = if (state.muted) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .size(sideSize)
                                    .clip(CircleShape)
                                    .clickable { engine.setMuted(!state.muted) },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        if (state.muted) "🔇" else "🔊",
                                        fontSize = if (isLandscape) 18.sp else 22.sp,
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (state.muted) "已静音" else "静音",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }

                    val pttButton: @Composable () -> Unit = {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(pttSize)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        !state.running -> MaterialTheme.colorScheme.surfaceVariant
                                        state.transmitting -> Color(0xFFEF4444)
                                        else -> MaterialTheme.colorScheme.primary
                                    },
                                )
                                .pointerInput(state.running) {
                                    if (!state.running) return@pointerInput
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false)
                                        val granted = ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.RECORD_AUDIO,
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (!granted) {
                                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                            waitForUpOrCancellation()
                                            return@awaitEachGesture
                                        }
                                        engine.startTalk()
                                        waitForUpOrCancellation()
                                        engine.stopTalk()
                                    }
                                },
                        ) {
                            Text(
                                when {
                                    !state.running -> "先开启"
                                    state.tailHolding -> "尾音中…"
                                    state.transmitting -> "松手结束"
                                    else -> "按住说话"
                                },
                                color = if (state.running) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = if (isLandscape) 15.sp else 17.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                            )
                        }
                    }

                    val listenControl: @Composable () -> Unit = {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Surface(
                                shape = CircleShape,
                                color = if (state.running) Color(0xFFEF4444).copy(alpha = 0.16f) else MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier
                                    .size(sideSize)
                                    .clip(CircleShape)
                                    .clickable {
                                        if (state.running) {
                                            engine.stop(settings.keepAliveEnabled)
                                        } else {
                                            engine.start(settings)
                                        }
                                    },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        if (state.running) "停" else "开",
                                        fontSize = if (isLandscape) 16.sp else 18.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (state.running) Color(0xFFEF4444) else MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                    )
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (state.running) "停监听" else "开监听",
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }

                    if (isCompactLandscape) {
                        // 超紧凑横屏：主按键居中在上，辅助按钮并排在下，避免横向挤压与文字截断
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(if (isActiveVoice) 10.dp else 16.dp),
                        ) {
                            pttButton()
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(24.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                muteControl()
                                listenControl()
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = if (isLandscape) 6.dp else 16.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            muteControl()
                            pttButton()
                            listenControl()
                        }
                    }
                }

                if (isLandscape) {
                    // 横屏左右分栏：左侧宽敞在线队友列表，右侧清爽对讲状态与 PTT 按键区
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(top = 4.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (isCompactLandscape) 8.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        peerListCard(
                            Modifier
                                .weight(if (isCompactLandscape) 1.12f else 1.15f)
                                .fillMaxSize(),
                        )
                        Column(
                            modifier = Modifier
                                .weight(if (isCompactLandscape) 0.88f else 0.85f)
                                .fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            voiceStatusSection()
                            if (isActiveVoice || state.muted || state.voxEnabled || !state.running || tipMessage != null || state.error != null) {
                                Spacer(Modifier.height(if (isCompactLandscape) 6.dp else 8.dp))
                            }
                            pttControlsRow()
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Spacer(Modifier.height(10.dp))
                        voiceStatusSection()
                        Spacer(Modifier.height(14.dp))
                        peerListCard(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        )
                    }
                    pttControlsRow()
                }
            }

            // ================= 视图 1.5：局域网文字 / 多图 / 视频 / 文件消息 =================
            WalkiePage.CHAT -> {
                val activeTargetLabel = if (selectedTargetIds.isEmpty()) {
                    "群发"
                } else {
                    state.peers.filter { it.nodeId in selectedTargetIds }
                        .joinToString("、") { it.displayName }
                        .ifBlank { "指定队友" }
                }
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) {
                    // 发送对象选择栏：群发 / 单选 / 多选队友
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) {
                        FilterChip(
                            selected = selectedTargetIds.isEmpty(),
                            onClick = { selectedTargetIds = emptySet() },
                            label = { Text("群发全员") },
                        )
                        state.peers.forEach { peer ->
                            val sel = peer.nodeId in selectedTargetIds
                            FilterChip(
                                selected = sel,
                                onClick = {
                                    selectedTargetIds = if (sel) selectedTargetIds - peer.nodeId else selectedTargetIds + peer.nodeId
                                },
                                label = { Text(peer.displayName) },
                            )
                        }
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Spacer(Modifier.height(4.dp))
                        if (chatMessages.isEmpty()) {
                            ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                                Text(
                                    "可向群组或指定队友发送文字、多张图片、视频与任意文件（纯局域网多跳中继，未送达自动重发）。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(14.dp),
                                )
                            }
                        } else {
                            chatMessages.forEach { msg ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = if (msg.fromMe) Arrangement.End else Arrangement.Start,
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = if (msg.fromMe) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                                        modifier = Modifier.clickable(enabled = msg.localPath.isNotBlank()) {
                                            openLocalFile(context, msg.localPath, msg.mimeType)
                                        },
                                    ) {
                                        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                            Text(
                                                (if (msg.fromMe) "我 → ${msg.targetLabel}" else msg.senderName) +
                                                    (if (msg.hops > 0) " · ${msg.hops}跳" else ""),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Spacer(Modifier.height(2.dp))
                                            when (msg.kind) {
                                                "text" -> Text(msg.text, style = MaterialTheme.typography.bodyMedium)
                                                "image" -> Text("🖼️ 图片：${msg.fileName}（${fmtBytes(msg.fileSize)} · 点按查看）", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                                                "video" -> Text("🎬 视频：${msg.fileName}（${fmtBytes(msg.fileSize)} · 点按播放）", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                                                else -> Text("📎 文件：${msg.fileName}（${fmtBytes(msg.fileSize)} · 点按打开）", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                                            }
                                            if (msg.fromMe) {
                                                Spacer(Modifier.height(2.dp))
                                                Row(
                                                    modifier = Modifier.align(Alignment.End),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    if (msg.deliveryState < 2) {
                                                        Text(
                                                            "重发",
                                                            fontSize = 11.sp,
                                                            color = MaterialTheme.colorScheme.primary,
                                                            fontWeight = FontWeight.Bold,
                                                            modifier = Modifier.clickable { engine.messageHub.resend(msg.id) },
                                                        )
                                                    }
                                                    val tickText = when (msg.deliveryState) {
                                                        2 -> "✓✓" + if (msg.deliveredTo.size > 1) " ${msg.deliveredTo.size}" else ""
                                                        1 -> "✓✓"
                                                        else -> "✓"
                                                    }
                                                    val tickColor = if (msg.deliveryState == 2) {
                                                        Color(0xFF10B981) // 绿色双勾：对方已确认送达
                                                    } else {
                                                        Color(0xFF94A3B8) // 灰色单/双勾：发送中或已发出待确认
                                                    }
                                                    Text(
                                                        tickText,
                                                        fontSize = 11.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = tickColor,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                    }

                    chatStatus?.let { tip ->
                        Text(tip, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                        Spacer(Modifier.height(4.dp))
                    }

                    // 附件快捷栏：多图 / 视频 / 文件
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        OutlinedButton(onClick = { pickImagesLauncher.launch("image/*") }) { Text("多张图片") }
                        OutlinedButton(onClick = { pickVideoLauncher.launch("video/*") }) { Text("发视频") }
                        OutlinedButton(onClick = { pickFileLauncher.launch("*/*") }) { Text("发文件") }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = chatInput,
                            onValueChange = { chatInput = it },
                            modifier = Modifier.weight(1f),
                            placeholder = { Text("发送给「$activeTargetLabel」…") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                        )
                        Button(
                            onClick = {
                                val textToSend = chatInput.trim()
                                engine.messageHub.sendText(textToSend, selectedTargetIds, activeTargetLabel)
                                if (internetStatus.connected && textToSend.isNotEmpty()) {
                                    engine.internetRelay.pushEvent(
                                        kind = "text",
                                        msgId = java.util.UUID.randomUUID().toString(),
                                        payloadText = textToSend,
                                    )
                                }
                                chatInput = ""
                            },
                            enabled = chatInput.isNotBlank(),
                        ) { Text("发送") }
                    }
                }
            }

            // ================= 视图 2：队友位置雷达（基于真实 GPS） =================
            WalkiePage.RADAR -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Spacer(Modifier.height(6.dp))
                    val peersWithGps = if (state.myLat != null && state.myLon != null) {
                        state.peers.mapNotNull { p ->
                            if (p.lat != null && p.lon != null) {
                                val dist = FatigueEngine.haversine(state.myLat!!, state.myLon!!, p.lat, p.lon)
                                val bearing = FatigueEngine.bearingDeg(state.myLat!!, state.myLon!!, p.lat, p.lon)
                                Triple(p, dist, bearing)
                            } else null
                        }
                    } else emptyList()
                    val maxRange = (peersWithGps.maxOfOrNull { it.second } ?: 100f).coerceAtLeast(100f)

                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.size(260.dp),
                    ) {
                        Canvas(Modifier.fillMaxSize()) {
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val radius = size.minDimension / 2f - 18f
                            val ringCol = Color(0xFF0D9488).copy(alpha = 0.28f)
                            drawCircle(ringCol, radius, center, style = Stroke(width = 2f))
                            drawCircle(ringCol, radius * 0.66f, center, style = Stroke(width = 1.5f))
                            drawCircle(ringCol, radius * 0.33f, center, style = Stroke(width = 1.5f))
                            drawLine(ringCol, Offset(center.x - radius, center.y), Offset(center.x + radius, center.y), strokeWidth = 1.5f)
                            drawLine(ringCol, Offset(center.x, center.y - radius), Offset(center.x, center.y + radius), strokeWidth = 1.5f)
                            // 本机蓝点
                            drawCircle(Color(0xFF2563EB), 10f, center)
                            // 真实 GPS 队友点（0°=正北，顺时针）
                            peersWithGps.forEach { (peer, dist, bearing) ->
                                val ratio = (dist / maxRange).coerceIn(0.12f, 0.92f)
                                val rad = Math.toRadians(bearing.toDouble() - 90.0)
                                val px = center.x + (cos(rad) * radius * ratio).toFloat()
                                val py = center.y + (sin(rad) * radius * ratio).toFloat()
                                drawCircle(
                                    color = if (peer.speaking) Color(0xFF10B981) else Color(0xFFEA580C),
                                    radius = if (peer.speaking) 14f else 11f,
                                    center = Offset(px, py),
                                )
                            }
                        }
                        Text("北", fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.TopCenter))
                        Text("南", fontSize = 12.sp, modifier = Modifier.align(Alignment.BottomCenter))
                        Text("西", fontSize = 12.sp, modifier = Modifier.align(Alignment.CenterStart))
                        Text("东", fontSize = 12.sp, modifier = Modifier.align(Alignment.CenterEnd))
                    }

                    Text(
                        if (state.myLat != null && state.myLon != null) {
                            "雷达量程：${fmtDistance(maxRange)}（基于真实 GPS 方位与距离，单机 Wi-Fi 不支持测方位角）"
                        } else {
                            "尚未获取本机 GPS 定位，请在设置中确认已开启定位权限与「共享 GPS 位置」"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )

                    state.peers.forEach { peer ->
                        val hasLoc = state.myLat != null && state.myLon != null && peer.lat != null && peer.lon != null
                        ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(peer.displayName, fontWeight = FontWeight.Bold)
                                    val desc = if (hasLoc) {
                                        val d = FatigueEngine.haversine(state.myLat!!, state.myLon!!, peer.lat!!, peer.lon!!)
                                        val b = FatigueEngine.bearingDeg(state.myLat!!, state.myLon!!, peer.lat, peer.lon)
                                        "${WalkieTalkieProtocol.bearingLabel(b)} · ${fmtDistance(d)} · " +
                                            (if (peer.hops <= 0) "直连" else "${peer.hops}跳中继")
                                    } else {
                                        "对方暂未共享 GPS 位置 · " + (if (peer.hops <= 0) "直连" else "${peer.hops}跳中继")
                                    }
                                    Text(desc, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (peer.lat != null && peer.lon != null) {
                                    Button(onClick = { openPeerInAmap(context, peer.displayName, peer.lat, peer.lon) }) {
                                        Text("高德导航")
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }

            // ================= 视图 3：独立对讲机设置子页（排版清晰工整） =================
            WalkiePage.SETTINGS -> {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Spacer(Modifier.height(4.dp))

                    // 1. 我的设备
                    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("我的对讲机：$myLabel", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    Text(
                                        "群组 ${settings.walkieGroupId.ifBlank { "未配对" }} · IP ${state.localIp.ifBlank { "未连接 Wi-Fi/热点" }} · 已中继 ${state.relayedCount} 包",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = {
                                    editName = settings.walkieName
                                    editNumber = settings.walkieNumber.toString()
                                    showEditName = true
                                }) {
                                    Icon(Icons.Default.Edit, contentDescription = "修改名称与编号")
                                }
                            }
                        }
                    }

                    // 2. 组网与配对
                    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("组网与配对", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(onClick = { showQrDialog = true }) { Text("出示配对码") }
                                OutlinedButton(onClick = { showScanner = true }) { Text("扫码加入") }
                                OutlinedButton(onClick = {
                                    manualGroupId = settings.walkieGroupId
                                    manualToken = settings.walkieGroupToken
                                    manualHost = ""
                                    showManualJoin = true
                                }) { Text("手动加入") }
                            }
                        }
                    }

                    // 3. 中继与位置
                    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("中继与位置", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            WalkieSwitchRow("本机作为中继节点（多跳接力）", settings.walkieRelayEnabled) { checked ->
                                engine.setRelayEnabled(checked)
                                scope.launch { app.settingsRepository.updateWalkie(relayEnabled = checked) }
                            }
                            WalkieSwitchRow("共享 GPS 位置给同组队友", settings.walkieShareLocation) { checked ->
                                engine.setShareLocation(checked)
                                scope.launch { app.settingsRepository.updateWalkie(shareLocation = checked) }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("BLE 蓝牙位置接力（离线低功耗）", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                                    Text(
                                        "${bleStatus.hint} · 已接力 ${bleStatus.relayedCount} 包",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                OutlinedButton(onClick = {
                                    if (bleStatus.active) {
                                        engine.bleRelay.stop()
                                    } else if (!engine.bleRelay.hasBlePermissions()) {
                                        val perms = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                                            arrayOf(
                                                Manifest.permission.BLUETOOTH_SCAN,
                                                Manifest.permission.BLUETOOTH_ADVERTISE,
                                                Manifest.permission.BLUETOOTH_CONNECT,
                                            )
                                        } else {
                                            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                                        }
                                        blePermissionLauncher.launch(perms)
                                    } else {
                                        engine.startBleRelayIfReady()
                                    }
                                }) {
                                    Text(if (bleStatus.active) "停 BLE" else "开启")
                                }
                            }
                            WalkieSwitchRow("静音收听（仅在线中继不外放）", state.muted) { checked ->
                                engine.setMuted(checked)
                            }
                        }
                    }

                    // 4. 防吞字与音频（使用 FlowRow，彻底解决 800ms 挤成竖条）
                    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("防吞字与音频精修", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            WalkieSwitchRow("降噪消除沙沙底噪（RNNoise + 滤波噪声门）", state.denoiseEnabled) { checked ->
                                engine.setDenoiseEnabled(checked)
                            }
                            WalkieSwitchRow("强力防啸叫（近距离回声抑制与反馈压制）", state.antiHowlingEnabled) { checked ->
                                engine.setAntiHowlingEnabled(checked)
                            }
                            WalkieSwitchRow("声控免按 VOX（320ms 预录防吞头字）", state.voxEnabled) { checked ->
                                engine.setVoxEnabled(checked)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("松手尾音延录（防早松手吞尾字）", style = MaterialTheme.typography.bodySmall)
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(0, 300, 500, 800).forEach { ms ->
                                        FilterChip(
                                            selected = state.postRollMs == ms,
                                            onClick = { engine.setPostRollMs(ms) },
                                            label = { Text(if (ms == 0) "关" else "${ms}ms") },
                                        )
                                    }
                                }
                            }
                            WalkieSwitchRow("就绪提示音（听到「嘀」再开口）", state.beepCueEnabled) { checked ->
                                engine.setBeepCueEnabled(checked)
                            }
                        }
                    }

                    // 5. 互联网公网中转（第 3 层：永不断线）
                    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("互联网公网中转（远场永不断线）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(
                                "状态：${internetStatus.hint}。超出 Wi-Fi/BLE 范围但有互联网时自动经此中转；留空则仅用局域网与蓝牙。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = relayUrlInput,
                                onValueChange = { relayUrlInput = it.trim() },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text("http://你的服务器IP:49830") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    scope.launch {
                                        app.settingsRepository.updateWalkie(relayServerUrl = relayUrlInput)
                                        engine.applyInternetRelayUrl(relayUrlInput)
                                    }
                                }) { Text("保存并连接") }
                                if (relayUrlInput.isNotBlank()) {
                                    OutlinedButton(onClick = {
                                        relayUrlInput = ""
                                        scope.launch {
                                            app.settingsRepository.updateWalkie(relayServerUrl = "")
                                            engine.applyInternetRelayUrl("")
                                        }
                                    }) { Text("断开清除") }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                }
            }
        }
        }
    }

    // 发起视频通话对话框（单呼 / 多呼 / 群呼 + 占线识别 + 常开模式）
    if (showVideoDialog) {
        WalkieVideoCallDialog(
            peers = state.peers,
            presences = videoState.peerPresences,
            activeRooms = videoState.activeRooms,
            onDismiss = { showVideoDialog = false },
            onStartCall = { mode, targetIds, permanent ->
                engine.videoEngine.startCall(mode, targetIds, permanent)
                if (engine.videoEngine.state.value.inCall) {
                    page = WalkiePage.VIDEO
                }
            },
            onJoinRoom = { roomId, roomName, mode ->
                engine.videoEngine.joinRoom(roomId, roomName, mode)
                page = WalkiePage.VIDEO
            },
        )
    }

    // 对方占线提示对话框（可一键直接加入对方通话房间）
    videoState.busyNotice?.let { notice ->
        AlertDialog(
            onDismissRequest = { engine.videoEngine.clearBusyNotice() },
            title = { Text("对方正在视频通话中") },
            text = { Text(notice) },
            confirmButton = {
                val targetRoom = videoState.busyTargetRoomId
                if (!targetRoom.isNullOrBlank()) {
                    Button(onClick = {
                        engine.videoEngine.joinRoom(targetRoom, videoState.busyTargetRoomName ?: "视频通话")
                        page = WalkiePage.VIDEO
                    }) {
                        Text("加入对方通话")
                    }
                } else {
                    Button(onClick = { engine.videoEngine.clearBusyNotice() }) { Text("知道了") }
                }
            },
            dismissButton = {
                TextButton(onClick = { engine.videoEngine.clearBusyNotice() }) { Text("取消") }
            },
        )
    }

    // 出示配对二维码弹窗
    if (showQrDialog) {
        val (ip, _) = remember { engine.findLocalNetwork() }
        val qrContent = WalkieTalkieProtocol.buildQr(
            groupId = settings.walkieGroupId,
            token = settings.walkieGroupToken,
            host = state.localIp.ifBlank { ip },
            tcpPort = WalkieTalkieProtocol.TCP_PORT,
        )
        AlertDialog(
            onDismissRequest = { showQrDialog = false },
            title = { Text("Wi-Fi 对讲机配对码") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    QrCodeImage(qrContent)
                    Text("群组 ID：${settings.walkieGroupId}", fontWeight = FontWeight.Bold)
                    Text("配对口令：${settings.walkieGroupToken}", fontWeight = FontWeight.Bold)
                    Text(
                        "其他设备（安卓/鸿蒙）在「Wi-Fi 对讲 → 设置 → 扫码加入」扫描即可组网，无需中心服务器。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = { Button(onClick = { showQrDialog = false }) { Text("完成") } },
            dismissButton = {
                TextButton(onClick = {
                    scope.launch {
                        val newGroupId = WalkieTalkieProtocol.newGroupId()
                        val newToken = WalkieTalkieProtocol.newToken()
                        app.settingsRepository.updateWalkie(groupId = newGroupId, groupToken = newToken)
                        val updated = settings.copy(
                            walkieGroupId = newGroupId,
                            walkieGroupToken = newToken,
                        )
                        if (state.running) {
                            engine.stop(settings.keepAliveEnabled)
                            engine.start(updated)
                        }
                    }
                }) { Text("重设新群组") }
            },
        )
    }

    // 手动加入群组弹窗
    if (showManualJoin) {
        AlertDialog(
            onDismissRequest = { showManualJoin = false },
            title = { Text("手动加入群组") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = manualGroupId,
                        onValueChange = { manualGroupId = it.trim() },
                        label = { Text("群组 ID") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = manualToken,
                        onValueChange = { manualToken = it.trim().uppercase() },
                        label = { Text("配对口令") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = manualHost,
                        onValueChange = { manualHost = it.trim() },
                        label = { Text("队友 IP（可选，防广播被路由屏蔽）") },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = manualGroupId.isNotBlank() && manualToken.isNotBlank(),
                    onClick = {
                        showManualJoin = false
                        scope.launch {
                            val newNodeId = settings.walkieNodeId.ifBlank { WalkieTalkieProtocol.newNodeId() }
                            app.settingsRepository.updateWalkie(
                                nodeId = newNodeId,
                                groupId = manualGroupId,
                                groupToken = manualToken,
                            )
                            val updated = settings.copy(
                                walkieNodeId = newNodeId,
                                walkieGroupId = manualGroupId,
                                walkieGroupToken = manualToken,
                            )
                            if (state.running) engine.stop(settings.keepAliveEnabled)
                            engine.start(updated, extraPeerHost = manualHost.ifBlank { null })
                            tipMessage = "已加入群组 $manualGroupId"
                            page = WalkiePage.CALL
                        }
                    },
                ) { Text("加入并监听") }
            },
            dismissButton = { TextButton(onClick = { showManualJoin = false }) { Text("取消") } },
        )
    }

    // 修改本机名称与编号弹窗
    if (showEditName) {
        AlertDialog(
            onDismissRequest = { showEditName = false },
            title = { Text("修改对讲机名称与编号") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = editName,
                        onValueChange = { editName = it.take(12) },
                        label = { Text("设备名称") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = editNumber,
                        onValueChange = { editNumber = it.filter { c -> c.isDigit() }.take(3) },
                        label = { Text("设备编号（1~999）") },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    showEditName = false
                    val num = editNumber.toIntOrNull()?.coerceIn(1, 999) ?: settings.walkieNumber
                    scope.launch {
                        val newName = editName.trim().ifBlank { settings.walkieName }
                        app.settingsRepository.updateWalkie(name = newName, number = num)
                        val updated = settings.copy(
                            walkieName = newName,
                            walkieNumber = num,
                        )
                        if (state.running) {
                            engine.stop(settings.keepAliveEnabled)
                            engine.start(updated)
                        }
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showEditName = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun WalkieSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
