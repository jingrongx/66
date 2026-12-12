package com.lvyoubao.app.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.speaker.SpeakerRecognizer
import com.lvyoubao.app.data.speaker.VoiceprintProfile
import com.lvyoubao.app.data.speaker.VoiceprintStore
import com.lvyoubao.app.ui.SettingsViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 设置页区块 4.6：用户身份识别（离线声纹管理）。
 * 使用本地 3D-Speaker CAM++ 模型提取说话人声纹（不上传任何声音特征到服务器），
 * 识别结果实时注入助手上下文，区分每位家庭成员的称呼、回答习惯与记忆。
 */
@Composable
internal fun VoicePrintSection(
    app: TravelApp,
    state: SettingsViewModel.UiState,
    vm: SettingsViewModel,
) {
    val p = LocalSettingsPalette.current
    val scope = rememberCoroutineScope()
    val recognizer = app.speakerRecognizer
    val store = app.voiceprintStore

    val engineState by recognizer.engineState.collectAsState()
    val profiles by store.profiles.collectAsState()
    val liveSpeaker by store.liveSpeaker.collectAsState()

    var showEnrollDialog by remember { mutableStateOf(false) }
    var presetNameForEnroll by remember { mutableStateOf("") }
    var presetNoteForEnroll by remember { mutableStateOf("") }
    var noteEditTarget by remember { mutableStateOf<VoiceprintProfile?>(null) }
    var noteDraft by remember { mutableStateOf("") }

    SettingsSectionTitle(
        "用户身份识别（声纹）",
        SectionAccent.Teal,
        badge = {
            SettingsBadge(
                "离线声纹",
                fg = p.accent,
                bg = p.accentSoft,
                border = p.accentSoftBorder,
            )
        },
    )
    SettingsCard {
        ToggleRowWide(
            title = "开启用户身份识别",
            subtitle = "通话或按住说话时自动辨认家庭成员身份，也可以在对话里直接说「记住我的声音，我是爸爸」",
            checked = state.draft.speakerIdEnabled,
            onCheckedChange = { checked ->
                vm.updateDraft { it.copy(speakerIdEnabled = checked) }
                vm.save(onSaved = {})
                if (checked) {
                    if (recognizer.isModelFileValid()) {
                        recognizer.warmUpAsync()
                    } else {
                        scope.launch { recognizer.downloadModel() }
                    }
                }
            },
        )

        if (state.draft.speakerIdEnabled) {
            Spacer(Modifier.height(12.dp))
            CardDivider()
            Spacer(Modifier.height(12.dp))

            // 1. 引擎下载与就绪状态
            when (val eng = engineState) {
                is SpeakerRecognizer.EngineState.NotDownloaded -> {
                    CsNote("需要先下载离线声纹引擎（Alibaba 3D-Speaker 中文模型，约 27 MB）。声纹全程保存在本机，绝不上传云端。")
                    Spacer(Modifier.height(8.dp))
                    PrimaryButton(
                        text = "下载离线声纹引擎（约 27 MB）",
                        onClick = { scope.launch { recognizer.downloadModel() } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is SpeakerRecognizer.EngineState.Downloading -> {
                    CsLabel("正在下载离线声纹模型… ${(eng.progress * 100).toInt()}%")
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { eng.progress.coerceIn(0.02f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = p.accentStrong,
                        trackColor = p.inset,
                    )
                    Spacer(Modifier.height(4.dp))
                    CsHint("已下载 ${"%.1f".format(eng.downloadedMb)} / ${"%.1f".format(eng.totalMb)} MB")
                }
                is SpeakerRecognizer.EngineState.Error -> {
                    Text(
                        "声纹引擎异常：${eng.reason}",
                        color = p.danger,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    PrimaryButton(
                        text = "重试下载声纹模型",
                        onClick = { scope.launch { recognizer.downloadModel() } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is SpeakerRecognizer.EngineState.Ready -> {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(p.inset)
                            .border(1.dp, p.insetBorder, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "✓ 端侧 3D-Speaker 声纹引擎已就绪",
                            color = p.accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "清除模型",
                            color = p.dim,
                            fontSize = 10.sp,
                            modifier = Modifier
                                .clickable { recognizer.removeModelFile() }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }

                    Spacer(Modifier.height(10.dp))

                    // 2. 已录入成员列表
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        CsLabel("家庭成员声纹（${profiles.size}/${VoiceprintStore.MAX_SPEAKERS}）", Modifier.weight(1f))
                        CsHint("每人最多存 ${VoiceprintStore.MAX_SAMPLES_PER_SPEAKER} 条声样")
                    }
                    Spacer(Modifier.height(6.dp))

                    if (profiles.isEmpty()) {
                        CsNote("还没有成员声音档案。点下方按钮按住说几句话录入，或在语音对话中直接说「记住我的声音，我是爸爸」。")
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            profiles.forEach { profile ->
                                MemberVoiceprintRow(
                                    profile = profile,
                                    onAddSample = {
                                        presetNameForEnroll = profile.name
                                        presetNoteForEnroll = profile.personaNote
                                        showEnrollDialog = true
                                    },
                                    onEditNote = {
                                        noteEditTarget = profile
                                        noteDraft = profile.personaNote
                                    },
                                    onDelete = {
                                        scope.launch { store.remove(profile.id) }
                                    },
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    DashedAddButton(
                        text = "+ 录入新成员声纹",
                        onClick = {
                            presetNameForEnroll = ""
                            presetNoteForEnroll = ""
                            showEnrollDialog = true
                        },
                    )

                    // 3. 实时识别状态
                    liveSpeaker?.let { live ->
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(p.insetSoft)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CsHint("最近识别：", color = p.dim)
                            Text(
                                live.hint,
                                color = if (live.speakerName != null) p.accent else p.muted,
                                fontSize = 11.sp,
                                fontWeight = if (live.speakerName != null) FontWeight.Medium else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showEnrollDialog) {
        VoiceprintEnrollDialog(
            recognizer = recognizer,
            initialName = presetNameForEnroll,
            initialNote = presetNoteForEnroll,
            onDismiss = { showEnrollDialog = false },
            onEnrolled = { showEnrollDialog = false },
        )
    }

    noteEditTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { noteEditTarget = null },
            title = { Text("修改「${target.name}」的身份备注") },
            text = {
                Column {
                    Text(
                        "助手识别到「${target.name}」说话时，会自动结合这里的称呼与喜好作答。",
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    SettingsField(
                        value = noteDraft,
                        onValueChange = { noteDraft = it },
                        placeholder = "例如：7岁一年级男孩，喜欢恐龙、回答要趣味简短",
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val editedId = target.id
                    val draft = noteDraft
                    noteEditTarget = null
                    scope.launch { store.updatePersonaNote(editedId, draft) }
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { noteEditTarget = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun MemberVoiceprintRow(
    profile: VoiceprintProfile,
    onAddSample: () -> Unit,
    onEditNote: () -> Unit,
    onDelete: () -> Unit,
) {
    val p = LocalSettingsPalette.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(p.inset)
            .border(1.dp, p.insetBorder, RoundedCornerShape(10.dp))
            .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(p.accentSoft)
                    .border(1.dp, p.accentSoftBorder, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    profile.name.take(1),
                    color = p.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(profile.name, color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "声纹样本 ${profile.embeddings.size}/${VoiceprintStore.MAX_SAMPLES_PER_SPEAKER} 条",
                    color = p.dim,
                    fontSize = 10.sp,
                )
            }
            Text(
                "+ 补录",
                color = p.accent,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onAddSample)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Text(
                "备注",
                color = p.muted,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onEditNote)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
            Text(
                "删除",
                color = p.danger,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onDelete)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }
        if (profile.personaNote.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                "偏好备注：${profile.personaNote}",
                color = p.muted,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceprintEnrollDialog(
    recognizer: SpeakerRecognizer,
    initialName: String,
    initialNote: String,
    onDismiss: () -> Unit,
    onEnrolled: () -> Unit,
) {
    val context = LocalContext.current
    val p = LocalSettingsPalette.current
    val scope = rememberCoroutineScope()

    var name by remember { mutableStateOf(initialName) }
    var note by remember { mutableStateOf(initialNote) }
    var pressing by remember { mutableStateOf(false) }
    var processing by remember { mutableStateOf(false) }
    var amplitude by remember { mutableFloatStateOf(0.08f) }
    var seconds by remember { mutableIntStateOf(0) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var activeRecorder by remember { mutableStateOf<SpeakerRecognizer.EnrollRecorder?>(null) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) errorMsg = "需要麦克风权限才能录声纹"
    }

    DisposableEffect(Unit) {
        onDispose {
            activeRecorder?.stopAndGetPcm16()
            activeRecorder = null
        }
    }

    LaunchedEffect(pressing) {
        if (pressing) {
            seconds = 0
            while (pressing) {
                delay(1_000L)
                seconds++
            }
        }
    }

    val presetChips = listOf("爸爸", "妈妈", "孩子", "爷爷", "奶奶")

    AlertDialog(
        onDismissRequest = {
            if (!pressing && !processing) onDismiss()
        },
        title = {
            Text(if (initialName.isNotBlank()) "为「$initialName」补录声音样本" else "录入新成员声纹")
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                CsFieldLabel("怎么称呼这位成员")
                Spacer(Modifier.height(4.dp))
                SettingsField(
                    value = name,
                    onValueChange = { name = it; errorMsg = null },
                    placeholder = "输入称呼，如：爸爸 / 小明",
                )
                if (initialName.isBlank()) {
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        presetChips.forEach { chip ->
                            val selected = name == chip
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (selected) p.accentStrong else p.inset)
                                    .border(1.dp, if (selected) p.accent else p.insetBorder, RoundedCornerShape(999.dp))
                                    .clickable { name = chip; errorMsg = null }
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    chip,
                                    color = if (selected) p.accentOn else p.muted,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                CsFieldLabel("身份备注（可选，影响对话风格与称呼）")
                Spacer(Modifier.height(4.dp))
                SettingsField(
                    value = note,
                    onValueChange = { note = it },
                    placeholder = "如：7岁一年级，喜欢恐龙、回答简短活泼",
                )

                Spacer(Modifier.height(12.dp))
                CsNote("请本人靠近设备按住下方按钮，用平时聊天的声音念 2~5 秒，例如：「小源小源，我是${name.ifBlank { "某某" }}，请记住我的声音」")
                Spacer(Modifier.height(10.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            when {
                                pressing -> p.accentStrong
                                processing -> p.insetSoft
                                else -> p.accentSoft
                            },
                        )
                        .border(
                            1.5.dp,
                            if (pressing) p.accent else p.accentSoftBorder,
                            RoundedCornerShape(14.dp),
                        )
                        .pointerInput(name, processing) {
                            detectTapGestures(
                                onPress = {
                                    if (processing) return@detectTapGestures
                                    if (name.isBlank()) {
                                        errorMsg = "请先填写成员称呼再录音"
                                        return@detectTapGestures
                                    }
                                    val granted = ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.RECORD_AUDIO,
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (!granted) {
                                        permLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                        return@detectTapGestures
                                    }
                                    errorMsg = null
                                    val rec = SpeakerRecognizer.EnrollRecorder { amp ->
                                        amplitude = amp
                                    }
                                    if (!rec.start()) {
                                        errorMsg = "麦克风打开失败，请关闭其他录音或通话再试"
                                        return@detectTapGestures
                                    }
                                    activeRecorder = rec
                                    pressing = true
                                    tryAwaitRelease()
                                    pressing = false
                                    activeRecorder = null
                                    processing = true
                                    scope.launch {
                                        val pcm = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            rec.stopAndGetPcm16()
                                        }
                                        val res = recognizer.enrollFromPcm16(
                                            name = name.trim(),
                                            pcm16 = pcm,
                                            personaNote = note.trim(),
                                        )
                                        processing = false
                                        res.fold(
                                            onSuccess = { onEnrolled() },
                                            onFailure = { e -> errorMsg = e.message ?: "录入失败，请重录" },
                                        )
                                    }
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val label = when {
                        processing -> "正在提取声纹特征…"
                        pressing -> "正在收音 ${seconds}s · 松手保存声纹（音量 ${(amplitude * 100).toInt()}%）"
                        else -> "按住这里自然说 2~5 秒"
                    }
                    Text(
                        label,
                        color = if (pressing) p.accentOn else p.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                errorMsg?.let { msg ->
                    Spacer(Modifier.height(8.dp))
                    Text(msg, color = p.danger, fontSize = 11.sp, lineHeight = 16.sp)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !pressing && !processing,
                onClick = onDismiss,
            ) { Text("关闭") }
        },
    )
}
