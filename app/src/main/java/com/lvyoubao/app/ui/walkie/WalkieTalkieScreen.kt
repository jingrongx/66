package com.lvyoubao.app.ui.walkie

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.AiSettings
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol
import com.lvyoubao.app.ui.sync.QrCodeImage
import com.lvyoubao.app.ui.sync.QrScanScreen
import kotlinx.coroutines.launch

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
    val settings by app.settingsRepository.settings.collectAsState(initial = AiSettings())

    var showQrDialog by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var showManualJoin by remember { mutableStateOf(false) }
    var showEditName by remember { mutableStateOf(false) }
    var tipMessage by remember { mutableStateOf<String?>(null) }

    var editName by remember { mutableStateOf("") }
    var editNumber by remember { mutableStateOf("") }
    var manualGroupId by remember { mutableStateOf("") }
    var manualToken by remember { mutableStateOf("") }
    var manualHost by remember { mutableStateOf("") }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) tipMessage = "需要录音权限才能按住说话"
    }

    // 首次进入自动生成唯一的 nodeId 与默认名称+编号
    LaunchedEffect(settings.walkieNodeId, settings.walkieName) {
        if (settings.walkieNodeId.isBlank() || settings.walkieName.isBlank()) {
            val (defName, defNum) = WalkieTalkieProtocol.generateDeviceLabel()
            val updated = settings.copy(
                walkieNodeId = settings.walkieNodeId.ifBlank { WalkieTalkieProtocol.newNodeId() },
                walkieName = settings.walkieName.ifBlank { defName },
                walkieNumber = if (settings.walkieName.isBlank()) defNum else settings.walkieNumber,
            )
            app.settingsRepository.save(updated)
        }
    }

    BackHandler { onClose() }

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
                        val updated = settings.copy(
                            walkieNodeId = settings.walkieNodeId.ifBlank { WalkieTalkieProtocol.newNodeId() },
                            walkieGroupId = invite.groupId,
                            walkieGroupToken = invite.token,
                        )
                        app.settingsRepository.save(updated)
                        if (state.running) engine.stop(settings.keepAliveEnabled)
                        engine.start(updated, extraPeerHost = invite.host.ifBlank { null })
                        tipMessage = "已加入对讲群组 ${invite.groupId}"
                    }
                }
            },
            onClose = { showScanner = false },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp),
    ) {
        // 顶栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                "Wi-Fi 对讲机",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = RoundedCornerShape(50),
                color = if (state.running) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    state.statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.running) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(2.dp))

            // 本机与中继信息卡
            ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("我的对讲机：$myLabel", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(
                                "群组：${settings.walkieGroupId.ifBlank { "未配对" }} · IP：${state.localIp.ifBlank { "未连接 Wi-Fi/热点" }} · 已中继 ${state.relayedCount} 包",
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

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "本机作为中继节点（多跳接力）",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = settings.walkieRelayEnabled,
                            onCheckedChange = { checked ->
                                engine.setRelayEnabled(checked)
                                scope.launch {
                                    app.settingsRepository.save(settings.copy(walkieRelayEnabled = checked))
                                }
                            },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "静音收听（仅在线中继不外放）",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = state.muted,
                            onCheckedChange = { engine.setMuted(it) },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "声控免按 VOX（320ms 预录防吞头字）",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = state.voxEnabled,
                            onCheckedChange = { engine.setVoxEnabled(it) },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("松手延录：", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        listOf(0, 300, 500, 800).forEach { ms ->
                            FilterChip(
                                selected = state.postRollMs == ms,
                                onClick = { engine.setPostRollMs(ms) },
                                label = { Text(if (ms == 0) "关" else "${ms}ms") },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "就绪提示音（听到「嘀」再开口）",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = state.beepCueEnabled,
                            onCheckedChange = { engine.setBeepCueEnabled(it) },
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = {
                                if (state.running) {
                                    engine.stop(settings.keepAliveEnabled)
                                } else {
                                    val gId = settings.walkieGroupId.ifBlank { WalkieTalkieProtocol.newGroupId() }
                                    val tok = settings.walkieGroupToken.ifBlank { WalkieTalkieProtocol.newToken() }
                                    scope.launch {
                                        val updated = settings.copy(
                                            walkieNodeId = settings.walkieNodeId.ifBlank { WalkieTalkieProtocol.newNodeId() },
                                            walkieGroupId = gId,
                                            walkieGroupToken = tok,
                                        )
                                        app.settingsRepository.save(updated)
                                        engine.start(updated)
                                    }
                                }
                            },
                            colors = if (state.running) {
                                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                            } else ButtonDefaults.buttonColors(),
                        ) {
                            Text(if (state.running) "停止监听" else "开启监听")
                        }
                        OutlinedButton(onClick = {
                            scope.launch {
                                val gId = settings.walkieGroupId.ifBlank { WalkieTalkieProtocol.newGroupId() }
                                val tok = settings.walkieGroupToken.ifBlank { WalkieTalkieProtocol.newToken() }
                                if (settings.walkieGroupId.isBlank() || settings.walkieGroupToken.isBlank()) {
                                    app.settingsRepository.save(
                                        settings.copy(
                                            walkieNodeId = settings.walkieNodeId.ifBlank { WalkieTalkieProtocol.newNodeId() },
                                            walkieGroupId = gId,
                                            walkieGroupToken = tok,
                                        ),
                                    )
                                }
                                showQrDialog = true
                            }
                        }) { Text("出示配对码") }
                        OutlinedButton(onClick = { showScanner = true }) { Text("扫码加入") }
                        TextButton(onClick = {
                            manualGroupId = settings.walkieGroupId
                            manualToken = settings.walkieGroupToken
                            manualHost = ""
                            showManualJoin = true
                        }) { Text("手动加入") }
                    }
                }
            }

            // 在线队友列表
            ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "在线队友（${state.peers.size} 台）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    if (state.peers.isEmpty()) {
                        Text(
                            "暂无其他同组队友在线。请让其他安卓/鸿蒙设备连同一 Wi-Fi 或热点后扫码加入。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        state.peers.forEach { peer ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (peer.speaking) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(if (peer.speaking) Color(0xFF10B981) else Color(0xFF0D9488)),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            peer.displayName + if (peer.speaking) " · 正在说话" else "",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        Text(
                                            if (peer.hops <= 0) "直连 · ${peer.ip}" else "经 ${peer.hops} 跳中继 · ${peer.ip}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            (tipMessage ?: state.error)?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }

        // 底部大号按住说话 PTT 按钮
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            state.activeSpeaker?.let { spk ->
                val hopText = if (state.activeSpeakerHops > 0) "（经 ${state.activeSpeakerHops} 跳中继）" else "（直连）"
                Text(
                    "正在收听：$spk $hopText",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(6.dp))
            }
            if (state.transmitting) {
                LinearProgressIndicator(
                    progress = { state.txLevel },
                    modifier = Modifier
                        .fillMaxWidth(0.7f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                )
                Spacer(Modifier.height(8.dp))
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(132.dp)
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
                        !state.running -> "先开启监听"
                        state.tailHolding -> "尾音延录中\n防吞字…"
                        state.transmitting -> "正在讲话\n松手结束"
                        else -> "按住说话\n(PTT)"
                    },
                    color = if (state.running) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "已支持后台与息屏收听；安卓与鸿蒙设备同局域网/热点自动多跳中继",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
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
                        "其他设备（安卓/鸿蒙）在「Wi-Fi 对讲机 → 扫码加入」扫描即可自动组网，无需中心服务器。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(onClick = { showQrDialog = false }) { Text("完成") }
            },
            dismissButton = {
                TextButton(onClick = {
                    scope.launch {
                        val updated = settings.copy(
                            walkieGroupId = WalkieTalkieProtocol.newGroupId(),
                            walkieGroupToken = WalkieTalkieProtocol.newToken(),
                        )
                        app.settingsRepository.save(updated)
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
                            val updated = settings.copy(
                                walkieNodeId = settings.walkieNodeId.ifBlank { WalkieTalkieProtocol.newNodeId() },
                                walkieGroupId = manualGroupId,
                                walkieGroupToken = manualToken,
                            )
                            app.settingsRepository.save(updated)
                            if (state.running) engine.stop(settings.keepAliveEnabled)
                            engine.start(updated, extraPeerHost = manualHost.ifBlank { null })
                            tipMessage = "已加入群组 $manualGroupId"
                        }
                    },
                ) { Text("加入并开启") }
            },
            dismissButton = {
                TextButton(onClick = { showManualJoin = false }) { Text("取消") }
            },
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
                Button(
                    onClick = {
                        showEditName = false
                        val num = editNumber.toIntOrNull()?.coerceIn(1, 999) ?: settings.walkieNumber
                        scope.launch {
                            val updated = settings.copy(
                                walkieName = editName.trim().ifBlank { settings.walkieName },
                                walkieNumber = num,
                            )
                            app.settingsRepository.save(updated)
                            if (state.running) {
                                engine.stop(settings.keepAliveEnabled)
                                engine.start(updated)
                            }
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showEditName = false }) { Text("取消") }
            },
        )
    }
}
