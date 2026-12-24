package com.lvyoubao.app.ui.walkie

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol.PeerInfo
import com.lvyoubao.app.data.walkie.WalkieVideoEngine
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol

private data class VideoTileData(
    val id: String,
    val title: String,
    val bitmap: android.graphics.Bitmap?,
    val channel: String,
    val fps: Int,
    val isLocal: Boolean,
    val batteryPct: Int = -1,
    val charging: Boolean = false,
    val isSpeaking: Boolean = false,
    val hostMuted: Boolean = false,
)

/**
 * 多画面视频直播宫格界面：
 * - 1 路全屏，2 路双拼，3~4 路 2×2 四宫格，5+ 路可滚动多宫格；
 * - 点击任意画面可放大单看，再点恢复宫格；
 * - 开启「常开值守」时自动保持屏幕常亮，其他人可随时加入/随时退出。
 */
@Composable
fun WalkieVideoRoomContent(
    videoState: WalkieVideoEngine.UiState,
    myName: String,
    transmittingAudio: Boolean,
    activeSpeakerName: String? = null,
    onToggleCamera: () -> Unit,
    onSwitchCamera: () -> Unit,
    onRotateCamera: () -> Unit,
    onToggleMirror: () -> Unit,
    onTogglePermanent: (Boolean) -> Unit,
    onMicModeChange: (String) -> Unit,
    onMuteAll: () -> Unit,
    onUnmuteAll: () -> Unit,
    onToggleMemberMute: (targetId: String, muted: Boolean) -> Unit,
    onStartAudioTalk: () -> Unit,
    onStopAudioTalk: () -> Unit,
    onLeaveRoom: () -> Unit,
) {
    val view = LocalView.current
    // 进入视频房间（尤其是常开值守）保持屏幕常亮
    DisposableEffect(videoState.inCall, videoState.permanentMode) {
        val old = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = old }
    }

    var focusedTileId by remember { mutableStateOf<String?>(null) }

    val tiles = remember(
        videoState.localFrame,
        videoState.localFps,
        videoState.localBatteryPct,
        videoState.localCharging,
        videoState.remoteStreams,
        videoState.cameraEnabled,
        videoState.hostMutedMe,
        videoState.isHost,
        myName,
        transmittingAudio,
        activeSpeakerName,
    ) {
        buildList {
            add(
                VideoTileData(
                    id = "__local__",
                    title = "$myName（本机）",
                    bitmap = if (videoState.cameraEnabled) videoState.localFrame else null,
                    channel = "本机预览",
                    fps = if (videoState.cameraEnabled) videoState.localFps else 0,
                    isLocal = true,
                    batteryPct = videoState.localBatteryPct,
                    charging = videoState.localCharging,
                    isSpeaking = transmittingAudio && !videoState.hostMutedMe,
                    hostMuted = videoState.hostMutedMe,
                )
            )
            videoState.remoteStreams.values.sortedBy { it.senderName }.forEach { s ->
                add(
                    VideoTileData(
                        id = s.senderId,
                        title = s.senderName,
                        bitmap = s.bitmap,
                        channel = s.channel,
                        fps = s.fps,
                        isLocal = false,
                        batteryPct = s.batteryPct,
                        charging = s.charging,
                        isSpeaking = !activeSpeakerName.isNullOrBlank() && s.senderName == activeSpeakerName,
                        hostMuted = s.hostMuted,
                    )
                )
            }
        }
    }

    val focusedTile = tiles.firstOrNull { it.id == focusedTileId }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F1419)),
    ) {
        val isTinyScreen = maxHeight < 420.dp
        if (isTinyScreen) {
            // ==================== 超矮小屏（如 Visbot 308×240）沉浸式视频布局 ====================
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // 极简视频墙：占满约 85% 屏幕高度
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    if (focusedTile != null) {
                        VideoTileCard(
                            tile = focusedTile,
                            canHostControl = videoState.isHost && !focusedTile.isLocal,
                            onToggleMute = { onToggleMemberMute(focusedTile.id, !focusedTile.hostMuted) },
                            modifier = Modifier.fillMaxSize(),
                            onClick = { focusedTileId = null },
                        )
                    } else if (tiles.size == 1) {
                        VideoTileCard(
                            tile = tiles[0],
                            modifier = Modifier.fillMaxSize(),
                            onClick = { },
                        )
                    } else {
                        val cols = if (tiles.size <= 2) tiles.size else 2
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(cols),
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(tiles, key = { it.id }) { tile ->
                                VideoTileCard(
                                    tile = tile,
                                    canHostControl = videoState.isHost && !tile.isLocal,
                                    onToggleMute = { onToggleMemberMute(tile.id, !tile.hostMuted) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(4f / 3f),
                                    onClick = { focusedTileId = tile.id },
                                )
                            }
                        }
                    }
                }

                // 单行超紧凑悬浮控制栏（高 34dp，全功能不裁切）
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (videoState.micMode == WalkieVideoProtocol.MIC_MODE_PTT) {
                        Box(
                            modifier = Modifier
                                .weight(1.5f)
                                .height(34.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    when {
                                        videoState.hostMutedMe -> Color(0xFF475569)
                                        transmittingAudio -> Color(0xFF2E7D32)
                                        else -> Color(0xFF0B7285)
                                    },
                                )
                                .pointerInput(videoState.hostMutedMe) {
                                    if (videoState.hostMutedMe) return@pointerInput
                                    awaitEachGesture {
                                        awaitFirstDown()
                                        onStartAudioTalk()
                                        waitForUpOrCancellation()
                                        onStopAudioTalk()
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = when {
                                    videoState.hostMutedMe -> "被静音"
                                    transmittingAudio -> "松开结束"
                                    else -> "按住说"
                                },
                                color = Color.White,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp,
                                maxLines = 1,
                            )
                        }
                    } else {
                        TinyVideoChip(
                            label = when {
                                videoState.hostMutedMe -> "被静音"
                                videoState.micMode == WalkieVideoProtocol.MIC_MODE_OPEN -> "常开中"
                                else -> "声控中"
                            },
                            bgColor = if (videoState.hostMutedMe) Color(0xFF475569) else Color(0xFF2E7D32),
                            onClick = { onMicModeChange(WalkieVideoProtocol.MIC_MODE_PTT) },
                        )
                    }
                    TinyVideoChip(
                        label = when (videoState.micMode) {
                            WalkieVideoProtocol.MIC_MODE_PTT -> "麦:按"
                            WalkieVideoProtocol.MIC_MODE_VOX -> "麦:触"
                            else -> "麦:开"
                        },
                        bgColor = if (videoState.micMode == WalkieVideoProtocol.MIC_MODE_PTT) Color(0xFF26323E) else Color(0xFF0E7490),
                        onClick = {
                            val next = when (videoState.micMode) {
                                WalkieVideoProtocol.MIC_MODE_PTT -> WalkieVideoProtocol.MIC_MODE_VOX
                                WalkieVideoProtocol.MIC_MODE_VOX -> WalkieVideoProtocol.MIC_MODE_OPEN
                                else -> WalkieVideoProtocol.MIC_MODE_PTT
                            }
                            onMicModeChange(next)
                        },
                    )
                    if (videoState.isHost) {
                        TinyVideoChip(
                            label = if (videoState.allMuted) "全开" else "全静",
                            bgColor = if (videoState.allMuted) Color(0xFFB45309) else Color(0xFF334155),
                            onClick = { if (videoState.allMuted) onUnmuteAll() else onMuteAll() },
                        )
                    }
                    TinyVideoChip(if (videoState.cameraEnabled) "关镜" else "开镜", onClick = onToggleCamera)
                    TinyVideoChip("转${videoState.manualRotationDeg}°", onClick = onRotateCamera)
                    TinyVideoChip("退出", bgColor = Color(0xFFD32F2F), onClick = onLeaveRoom)
                }
            }
            return@BoxWithConstraints
        }

        // ==================== 常规手机/平板舒适卡片布局 ====================
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
        // 顶部房间信息条
        Surface(
            color = Color(0xFF1A232D),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = videoState.roomName.ifBlank { "视频通话房间" },
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${tiles.size} 路画面 · ${videoState.transportHint}" +
                            (if (videoState.isHost) " · 房主" else "") +
                            (if (videoState.permanentMode) " · 常开值守中" else ""),
                        color = Color(0xFF9EB4C8),
                        fontSize = 12.sp,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("常开", color = Color(0xFFD5E2EE), fontSize = 12.sp)
                    Spacer(Modifier.width(4.dp))
                    Switch(
                        checked = videoState.permanentMode,
                        onCheckedChange = onTogglePermanent,
                    )
                }
            }
        }

        if (!videoState.error.isNullOrBlank()) {
            Text(
                text = videoState.error,
                color = Color(0xFFFFB4AB),
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        // 多画面视频墙
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (focusedTile != null) {
                VideoTileCard(
                    tile = focusedTile,
                    canHostControl = videoState.isHost && !focusedTile.isLocal,
                    onToggleMute = { onToggleMemberMute(focusedTile.id, !focusedTile.hostMuted) },
                    modifier = Modifier.fillMaxSize(),
                    onClick = { focusedTileId = null },
                )
            } else {
                val columns = if (tiles.size <= 1) 1 else 2
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(tiles, key = { it.id }) { tile ->
                        VideoTileCard(
                            tile = tile,
                            canHostControl = videoState.isHost && !tile.isLocal,
                            onToggleMute = { onToggleMemberMute(tile.id, !tile.hostMuted) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(if (tiles.size == 1) 3f / 4f else 4f / 3f),
                            onClick = { focusedTileId = tile.id },
                        )
                    }
                }
            }
        }

        // 底部控制栏（摄像头 + 切换 + 按住说话 + 退出）
        Surface(
            color = Color(0xFF1A232D),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = onToggleCamera,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (videoState.cameraEnabled) "关镜头" else "开镜头", fontSize = 13.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onSwitchCamera,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (videoState.useFrontCamera) "切后摄" else "切前摄", fontSize = 13.sp, maxLines = 1)
                    }
                    Button(
                        onClick = onLeaveRoom,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F)),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("退出", color = Color.White, fontSize = 13.sp, maxLines = 1)
                    }
                }

                // 摄像头方向矫正（旋转 90° 与镜像，自动保存配置）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = onRotateCamera,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (videoState.manualRotationDeg == 0) "旋转方向 0°" else "旋转方向 ${videoState.manualRotationDeg}°",
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                    }
                    OutlinedButton(
                        onClick = onToggleMirror,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (videoState.manualMirror) "镜像：翻转" else "镜像：默认",
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                    }
                }

                // 房主一键控麦（仅房主可见：一键全员静音 / 解除全员静音）
                if (videoState.isHost) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { if (videoState.allMuted) onUnmuteAll() else onMuteAll() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (videoState.allMuted) Color(0xFFB45309) else Color(0xFF334155),
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (videoState.allMuted) "已全员静音 · 点击解除全员静音" else "房主控麦：一键全员静音（点成员卡片可单独开麦）",
                                color = Color.White,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // 麦克风模式 3 选 1：按住说话 / 说话触发 / 麦克风常开
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MicModeChip(
                        label = "按住说话",
                        selected = videoState.micMode == WalkieVideoProtocol.MIC_MODE_PTT,
                        onClick = { onMicModeChange(WalkieVideoProtocol.MIC_MODE_PTT) },
                        modifier = Modifier.weight(1f),
                    )
                    MicModeChip(
                        label = "说话触发",
                        selected = videoState.micMode == WalkieVideoProtocol.MIC_MODE_VOX,
                        onClick = { onMicModeChange(WalkieVideoProtocol.MIC_MODE_VOX) },
                        modifier = Modifier.weight(1f),
                    )
                    MicModeChip(
                        label = "一直开启",
                        selected = videoState.micMode == WalkieVideoProtocol.MIC_MODE_OPEN,
                        onClick = { onMicModeChange(WalkieVideoProtocol.MIC_MODE_OPEN) },
                        modifier = Modifier.weight(1f),
                    )
                }

                // 底部麦克风操作条：按当前模式展示
                if (videoState.hostMutedMe) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF475569)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "已被房主静音，等待房主开启麦克风（仍可唤小源）",
                            color = Color(0xFFE2E8F0),
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else when (videoState.micMode) {
                    WalkieVideoProtocol.MIC_MODE_VOX -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (transmittingAudio) Color(0xFF2E7D32) else Color(0xFF0E7490)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (transmittingAudio) "检测到说话 · 正在发送（防啸叫）" else "说话触发中 · 开口自动发声",
                                color = Color.White,
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.sp,
                            )
                        }
                    }
                    WalkieVideoProtocol.MIC_MODE_OPEN -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF15803D)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "麦克风一直开启中（降噪防啸叫）",
                                color = Color.White,
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.sp,
                            )
                        }
                    }
                    else -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (transmittingAudio) Color(0xFF2E7D32) else Color(0xFF0B7285))
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        awaitFirstDown()
                                        onStartAudioTalk()
                                        waitForUpOrCancellation()
                                        onStopAudioTalk()
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (transmittingAudio) "正在说话…（松开结束）" else "按住说话（松开可唤小源问答）",
                                color = Color.White,
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.sp,
                            )
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun TinyVideoChip(
    label: String,
    bgColor: Color = Color(0xFF26323E),
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bgColor)
            .clickable { onClick() }
            .padding(horizontal = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun MicModeChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0xFF0B7285) else Color(0xFF26323E))
            .border(
                width = 1.dp,
                color = if (selected) Color(0xFF38BDF8) else Color(0xFF334155),
                shape = RoundedCornerShape(8.dp),
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else Color(0xFFCBD5E1),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun VideoTileCard(
    tile: VideoTileData,
    modifier: Modifier = Modifier,
    canHostControl: Boolean = false,
    onToggleMute: () -> Unit = {},
    onClick: () -> Unit,
) {
    // 说话人高亮呼吸脉冲动效：仅在真实说话时激活，边框与发光柔和高亮
    val pulseTransition = rememberInfiniteTransition(label = "speaking_pulse")
    val pulse by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 520),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse_alpha",
    )
    val borderColor = when {
        tile.isSpeaking && tile.isLocal -> Color(0xFF38BDF8).copy(alpha = 0.65f + 0.35f * pulse)
        tile.isSpeaking -> Color(0xFF4ADE80).copy(alpha = 0.65f + 0.35f * pulse)
        tile.isLocal -> Color(0xFF38BDF8).copy(alpha = 0.55f)
        else -> Color(0xFF22C55E).copy(alpha = 0.45f)
    }
    val borderWidth = if (tile.isSpeaking) (2.5f + 1.8f * pulse).dp else 1.5.dp

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0A0E13))
            .border(
                width = borderWidth,
                color = borderColor,
                shape = RoundedCornerShape(12.dp),
            )
            .clickable { onClick() },
    ) {
        if (tile.bitmap != null) {
            // 使用 ContentScale.Fit 保持全画幅完整显示，绝不裁剪左右画面
            Image(
                bitmap = tile.bitmap.asImageBitmap(),
                contentDescription = tile.title,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = if (tile.isLocal) "摄像头已关闭" else "等待画面…",
                    color = Color(0xFF94A3B8),
                    fontSize = 13.sp,
                )
            }
        }

        // 左上角通道与帧率角标
        Surface(
            color = Color(0xAA000000),
            shape = RoundedCornerShape(6.dp),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(6.dp),
        ) {
            Text(
                text = if (tile.fps > 0) "${tile.channel} · ${tile.fps}fps" else tile.channel,
                color = Color(0xFFE2E8F0),
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }

        // 右上角真实电量图标（电池内部显示百分比；充电中显示闪电图标+百分比）
        if (tile.batteryPct in 0..100) {
            BatteryBadge(
                batteryPct = tile.batteryPct,
                charging = tile.charging,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp),
            )
        }

        // 底部设备名条（说话中显示醒目呼吸圆点与「正在说话」高亮徽章）
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(
                    if (tile.isSpeaking) {
                        (if (tile.isLocal) Color(0xCC0369A1) else Color(0xCC15803D))
                    } else {
                        Color(0x99000000)
                    },
                )
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (tile.isSpeaking) {
                Box(
                    modifier = Modifier
                        .size((7f + 3f * pulse).dp)
                        .clip(CircleShape)
                        .background(Color(0xFFBBF7D0)),
                )
            }
            Text(
                text = tile.title,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = if (tile.isSpeaking) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (canHostControl) {
                Surface(
                    color = if (tile.hostMuted) Color(0xFFD97706) else Color(0xCC334155),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.clickable { onToggleMute() },
                ) {
                    Text(
                        text = if (tile.hostMuted) "开麦" else "静音",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            } else if (tile.hostMuted) {
                Text(
                    text = "已静音",
                    color = Color(0xFFFDE68A),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            } else if (tile.isSpeaking) {
                Text(
                    text = "说话中",
                    color = Color(0xFFDCFCE7),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 电池电量角标：未充电时在电池内部显示百分比，充电中显示绿色充电图标与百分比 */
@Composable
private fun BatteryBadge(
    batteryPct: Int,
    charging: Boolean,
    modifier: Modifier = Modifier,
) {
    val pct = batteryPct.coerceIn(0, 100)
    val fillColor = when {
        charging -> Color(0xFF22C55E)
        pct <= 20 -> Color(0xFFEF4444)
        pct <= 45 -> Color(0xFFF59E0B)
        else -> Color(0xFF4ADE80)
    }
    Surface(
        color = Color(0xAA000000),
        shape = RoundedCornerShape(6.dp),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .height(16.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .border(1.dp, Color(0xCCFFFFFF), RoundedCornerShape(3.dp))
                    .background(Color(0x44000000)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .fillMaxWidth(pct / 100f)
                        .height(14.dp)
                        .background(fillColor.copy(alpha = 0.78f)),
                )
                // 关闭 includeFontPadding 并显式对齐 lineHeight，让闪电与百分比像素级垂直居中不裁切
                Text(
                    text = if (charging) "⚡$pct" else "$pct%",
                    style = TextStyle(
                        color = Color.White,
                        fontSize = 9.sp,
                        lineHeight = 9.sp,
                        fontWeight = FontWeight.Bold,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                    ),
                    maxLines = 1,
                )
            }
            // 电池正极凸起头
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .height(6.dp)
                    .clip(RoundedCornerShape(topEnd = 1.dp, bottomEnd = 1.dp))
                    .background(Color(0xCCFFFFFF)),
            )
        }
    }
}

/**
 * 单呼 / 多呼 / 群呼 视频发起对话框（含实时占线状态识别）。
 */
@Composable
fun WalkieVideoCallDialog(
    peers: List<PeerInfo>,
    presences: Map<String, WalkieVideoProtocol.PeerVideoPresence>,
    activeRooms: List<WalkieVideoProtocol.VideoRoomInfo>,
    onDismiss: () -> Unit,
    onStartCall: (mode: String, targetIds: Set<String>, permanent: Boolean) -> Unit,
    onJoinRoom: (roomId: String, roomName: String, mode: String) -> Unit,
) {
    var mode by remember { mutableStateOf(WalkieVideoProtocol.MODE_GROUP) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var permanent by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("发起视频通话") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 400.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 模式选择：单呼 / 多呼 / 群呼
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = mode == WalkieVideoProtocol.MODE_GROUP,
                        onClick = { mode = WalkieVideoProtocol.MODE_GROUP },
                        label = { Text("群呼") },
                    )
                    FilterChip(
                        selected = mode == WalkieVideoProtocol.MODE_MULTI,
                        onClick = { mode = WalkieVideoProtocol.MODE_MULTI },
                        label = { Text("多呼") },
                    )
                    FilterChip(
                        selected = mode == WalkieVideoProtocol.MODE_SINGLE,
                        onClick = {
                            mode = WalkieVideoProtocol.MODE_SINGLE
                            if (selectedIds.size > 1) selectedIds = setOf(selectedIds.first())
                        },
                        label = { Text("单呼") },
                    )
                }

                // 常开直播模式开关
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("常开值守模式", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                        Text("屏幕常亮永久开着，队友随时加入/退出", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = permanent, onCheckedChange = { permanent = it })
                }

                // 当前进行中的房间（随时直接加入）
                if (activeRooms.isNotEmpty()) {
                    Text("进行中的视频（点击直接加入）", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                    activeRooms.forEach { room ->
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onJoinRoom(room.roomId, room.roomName, room.mode)
                                    onDismiss()
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(room.roomName, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                                    Text(
                                        "${room.memberIds.size} 人在视频中" + if (room.permanent) " · 常开" else "",
                                        fontSize = 11.sp,
                                    )
                                }
                                Text("加入", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            }
                        }
                    }
                }

                // 在线队友选择与占线状态显示
                if (mode != WalkieVideoProtocol.MODE_GROUP) {
                    Text(
                        if (mode == WalkieVideoProtocol.MODE_SINGLE) "选择 1 位队友" else "勾选多位队友",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (peers.isEmpty()) {
                        Text("当前暂无在线队友，可先开启「常开值守」等待加入", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        peers.forEach { peer ->
                            val pres = presences[peer.nodeId]
                            val isBusy = pres != null && pres.activeRoomId.isNotBlank()
                            val checked = peer.nodeId in selectedIds
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        selectedIds = if (mode == WalkieVideoProtocol.MODE_SINGLE) {
                                            setOf(peer.nodeId)
                                        } else {
                                            if (checked) selectedIds - peer.nodeId else selectedIds + peer.nodeId
                                        }
                                    }
                                    .padding(vertical = 4.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        selectedIds = if (mode == WalkieVideoProtocol.MODE_SINGLE) {
                                            setOf(peer.nodeId)
                                        } else {
                                            if (it) selectedIds + peer.nodeId else selectedIds - peer.nodeId
                                        }
                                    },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(peer.displayName, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    Text(
                                        if (isBusy) "占线中（${pres!!.roomName}）" else "空闲 · ${peer.ip}",
                                        fontSize = 11.sp,
                                        color = if (isBusy) Color(0xFFD97706) else Color(0xFF16A34A),
                                    )
                                }
                                if (isBusy) {
                                    TextButton(onClick = {
                                        onJoinRoom(pres!!.activeRoomId, pres.roomName, WalkieVideoProtocol.MODE_GROUP)
                                        onDismiss()
                                    }) {
                                        Text("加入", fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val targets = if (mode == WalkieVideoProtocol.MODE_GROUP) emptySet() else selectedIds
                    onStartCall(mode, targets, permanent)
                    onDismiss()
                },
                enabled = mode == WalkieVideoProtocol.MODE_GROUP || selectedIds.isNotEmpty() || permanent,
            ) {
                Text(if (permanent) "开启常开视频" else "开始视频")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
