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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import com.lvyoubao.app.ui.common.WakeHub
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
    val ownerCustomName by store.ownerCustomName.collectAsState()
    val boundOwner = profiles.firstOrNull { it.isOwner }

    var showEnrollDialog by remember { mutableStateOf(false) }
    var presetNameForEnroll by remember { mutableStateOf("") }
    var presetNoteForEnroll by remember { mutableStateOf("") }
    var enrollAsOwner by remember { mutableStateOf(false) }
    var ownerNameInput by remember(boundOwner?.name, ownerCustomName) {
        mutableStateOf(boundOwner?.name ?: ownerCustomName)
    }
    var ownerSavedHint by remember { mutableStateOf<String?>(null) }
    var editTarget by remember { mutableStateOf<VoiceprintProfile?>(null) }
    var mergeTarget by remember { mutableStateOf<VoiceprintProfile?>(null) }
    var mergeSource by remember { mutableStateOf("") }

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

        // 机主是谁：随时可配置称呼，声纹引擎就绪后也可直接录制/绑定为机主声纹
        Spacer(Modifier.height(12.dp))
        CardDivider()
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            CsLabel("机主身份配置（当前机主：${store.ownerRole().name}）", Modifier.weight(1f))
            if (boundOwner != null) {
                SettingsBadge(
                    "已绑声纹 · ${boundOwner.embeddings.size}条",
                    fg = p.accent,
                    bg = p.accentSoft,
                    border = p.accentSoftBorder,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        CsHint("设置机主是谁后，消息卡片会显示机主身份；绑定机主声纹后，无论之前切到了哪位家人，机主一开口就会自动切回机主会话与记忆。")
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.weight(1f)) {
                SettingsField(
                    value = ownerNameInput,
                    onValueChange = { ownerNameInput = it; ownerSavedHint = null },
                    placeholder = "输入机主称呼，如 爸爸 / 李明（留空=机主）",
                )
            }
            Text(
                "保存",
                color = p.accentOn,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.accentStrong)
                    .clickable {
                        scope.launch {
                            store.setCustomOwnerName(ownerNameInput)
                            ownerSavedHint = "已将机主设为「${store.ownerRole().name}」"
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        if (state.draft.speakerIdEnabled && engineState is SpeakerRecognizer.EngineState.Ready) {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (boundOwner != null) "🎙️ 为机主补录声纹" else "🎙️ 录入机主本人声纹",
                    color = p.accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(p.accentSoft)
                        .border(1.dp, p.accentSoftBorder, RoundedCornerShape(8.dp))
                        .clickable {
                            presetNameForEnroll = ownerNameInput.trim().ifBlank { "机主" }
                            presetNoteForEnroll = boundOwner?.personaNote.orEmpty()
                            enrollAsOwner = true
                            showEnrollDialog = true
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
                if (boundOwner != null) {
                    Text(
                        "取消机主绑定",
                        color = p.muted,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(p.inset)
                            .border(1.dp, p.insetBorder, RoundedCornerShape(8.dp))
                            .clickable {
                                scope.launch {
                                    store.setOwnerProfile(null)
                                    ownerSavedHint = "已取消机主声纹绑定，保留原档案"
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
        ownerSavedHint?.let { hint ->
            Spacer(Modifier.height(4.dp))
            Text(hint, color = p.accent, fontSize = 11.sp)
        }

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
                                        enrollAsOwner = profile.isOwner
                                        showEnrollDialog = true
                                    },
                                    onToggleOwner = {
                                        scope.launch {
                                            if (profile.isOwner) {
                                                store.setOwnerProfile(null)
                                                ownerSavedHint = "已取消「${profile.name}」的机主绑定"
                                            } else {
                                                val bound = store.setOwnerProfile(profile.id)
                                                if (bound != null) {
                                                    com.lvyoubao.app.data.speaker.RoleConversations.reassignRoleData(
                                                        app.sessionStore,
                                                        app.memoryStore,
                                                        app.noteStore,
                                                        bound.id,
                                                        com.lvyoubao.app.data.speaker.SpeakerRoles.OWNER_ID,
                                                        bound.name,
                                                    )
                                                    ownerSavedHint = "已将「${bound.name}」设为机主（原会话与记忆已合并）"
                                                }
                                            }
                                        }
                                    },
                                    onEditProfile = { editTarget = profile },
                                    onMerge = {
                                        mergeTarget = profile
                                        mergeSource = ""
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
                            enrollAsOwner = false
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
            markAsOwner = enrollAsOwner,
            onDismiss = { showEnrollDialog = false },
            onEnrolled = { showEnrollDialog = false },
        )
    }

    editTarget?.let { target ->
        ProfileEditDialog(
            profile = target,
            allProfiles = profiles,
            onDismiss = { editTarget = null },
            onSave = { name, realName, birthDate, gender, note, relations ->
                editTarget = null
                scope.launch {
                    store.updateProfile(
                        id = target.id,
                        name = name,
                        realName = realName,
                        birthDate = birthDate,
                        gender = gender,
                        personaNote = note,
                        relations = relations,
                    )
                }
            },
        )
    }

    mergeTarget?.let { target ->
        val others = profiles.filter { it.id != target.id }
        AlertDialog(
            onDismissRequest = { mergeTarget = null },
            title = { Text("合并到「${target.name}」") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("选择另一份声纹档案，把它的所有声样和关系并入「${target.name}」。常用于同一人换了称呼重复建档。", fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    if (others.isEmpty()) {
                        Text("当前没有其他可合并的档案。", color = p.muted, fontSize = 11.sp)
                    } else {
                        others.forEach { other ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (mergeSource == other.id) p.accentSoft else p.inset)
                                    .clickable { mergeSource = other.id }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "${other.name}（${other.embeddings.size} 条声样）",
                                    color = if (mergeSource == other.id) p.accent else p.muted,
                                    fontSize = 11.sp,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = mergeSource.isNotBlank(),
                    onClick = {
                        val src = mergeSource
                        val dst = target.id
                        mergeTarget = null
                        scope.launch {
                            val result = store.mergeProfiles(src, dst)
                            result.getOrNull()?.let { merged ->
                                // 合并成功后，旧档案名下的会话与长期记忆一并转给保留的成员，不能变成孤儿
                                com.lvyoubao.app.data.speaker.RoleConversations.reassignRoleData(
                                    app.sessionStore, app.memoryStore, app.noteStore, src, dst, merged.name,
                                )
                            }
                        }
                    },
                ) { Text("合并") }
            },
            dismissButton = { TextButton(onClick = { mergeTarget = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun MemberVoiceprintRow(
    profile: VoiceprintProfile,
    onAddSample: () -> Unit,
    onToggleOwner: () -> Unit,
    onEditProfile: () -> Unit,
    onMerge: () -> Unit,
    onDelete: () -> Unit,
) {
    val p = LocalSettingsPalette.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(p.inset)
            .border(1.dp, if (profile.isOwner) p.accentSoftBorder else p.insetBorder, RoundedCornerShape(10.dp))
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
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(profile.identityLabel(), color = p.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    if (profile.isOwner) {
                        Text(
                            "机主",
                            color = p.accent,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(p.accentSoft)
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    "声纹样本 ${profile.embeddings.size}/${VoiceprintStore.MAX_SAMPLES_PER_SPEAKER} 条" +
                        if (profile.relations.isEmpty()) "" else " · 关系 ${profile.relations.size} 人",
                    color = p.dim,
                    fontSize = 10.sp,
                )
            }
            Text(
                if (profile.isOwner) "取消机主" else "设为机主",
                color = if (profile.isOwner) p.muted else p.accent,
                fontSize = 10.sp,
                fontWeight = if (profile.isOwner) FontWeight.Normal else FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onToggleOwner)
                    .padding(horizontal = 5.dp, vertical = 4.dp),
            )
            Text(
                "+ 补录",
                color = p.accent,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onAddSample)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
            Text(
                "档案",
                color = p.accent,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onEditProfile)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
            Text(
                "合并",
                color = p.muted,
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onMerge)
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
        val idParts = buildList {
            profile.realName.takeIf { it.isNotBlank() && it != profile.name }?.let { add("姓名 $it") }
            profile.birthDate.takeIf { it.isNotBlank() }?.let { add("生日 $it") }
            profile.gender.takeIf { it.isNotBlank() }?.let { add("性别 $it") }
        }
        if (idParts.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(idParts.joinToString(" · "), color = p.muted, fontSize = 10.sp)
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
        if (profile.relations.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                "关系：" + profile.relations.joinToString("；") { "${it.relation}=${it.name}" },
                color = p.muted,
                fontSize = 10.sp,
                lineHeight = 15.sp,
            )
        }
    }
}

/** 成员完整档案编辑：称呼/姓名/生日/性别/偏好/与多人的关系（未填的一律陌生人） */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileEditDialog(
    profile: VoiceprintProfile,
    allProfiles: List<VoiceprintProfile>,
    onDismiss: () -> Unit,
    onSave: (
        name: String, realName: String, birthDate: String, gender: String,
        personaNote: String, relations: List<com.lvyoubao.app.data.speaker.PersonRelation>,
    ) -> Unit,
) {
    val p = LocalSettingsPalette.current
    var name by remember { mutableStateOf(profile.name) }
    var realName by remember { mutableStateOf(profile.realName) }
    var birthDate by remember { mutableStateOf(profile.birthDate) }
    var gender by remember { mutableStateOf(profile.gender) }
    var note by remember { mutableStateOf(profile.personaNote) }
    var rels by remember {
        mutableStateOf(profile.relations.toMutableList())
    }
    var relName by remember { mutableStateOf("") }
    var relType by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("维护「${profile.name}」的档案") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text("档案信息会让助手在对话里使用正确称呼与身份；关系没填的人，助手一律当陌生人。", color = p.muted, fontSize = 11.sp)
                Spacer(Modifier.height(8.dp))
                CsFieldLabel("称呼（识别到此人时怎么叫他）")
                SettingsField(value = name, onValueChange = { name = it }, placeholder = "爸爸 / 小明")
                Spacer(Modifier.height(8.dp))
                CsFieldLabel("姓名（可选）")
                SettingsField(value = realName, onValueChange = { realName = it }, placeholder = "真实姓名")
                Spacer(Modifier.height(8.dp))
                CsFieldLabel("出生年月日（可选）")
                SettingsField(value = birthDate, onValueChange = { birthDate = it }, placeholder = "如 2018-05-20")
                Spacer(Modifier.height(8.dp))
                CsFieldLabel("性别（可选）")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("", "男", "女", "其他").forEach { g ->
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (gender == g) p.accentStrong else p.inset)
                                .border(1.dp, if (gender == g) p.accent else p.insetBorder, RoundedCornerShape(999.dp))
                                .clickable { gender = g }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(if (g.isEmpty()) "不填" else g, color = if (gender == g) p.accentOn else p.muted, fontSize = 11.sp)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                CsFieldLabel("特征与偏好（可选，影响回答风格）")
                SettingsField(value = note, onValueChange = { note = it }, placeholder = "7岁一年级，喜欢恐龙、回答简短活泼")
                Spacer(Modifier.height(12.dp))

                CsFieldLabel("与他人的关系（可加多人，未加的视为陌生人）")
                if (rels.isEmpty()) {
                    Text("尚未登记关系。", color = p.dim, fontSize = 11.sp)
                } else {
                    rels.forEachIndexed { idx, r ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${r.relation} → ${r.name}",
                                color = p.textSecondary,
                                fontSize = 11.sp,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "删",
                                color = p.danger,
                                fontSize = 11.sp,
                                modifier = Modifier
                                    .clickable { rels = rels.toMutableList().also { it.removeAt(idx) } }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        SettingsField(value = relName, onValueChange = { relName = it }, placeholder = "对方称呼，如 妈妈/小明")
                    }
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.weight(1f)) {
                        SettingsField(value = relType, onValueChange = { relType = it }, placeholder = "关系，如 妻子/儿子")
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "+ 添加",
                        color = p.accent,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .clickable {
                                if (relName.isNotBlank() && relType.isNotBlank()) {
                                    rels = rels.toMutableList().also {
                                        it.add(com.lvyoubao.app.data.speaker.PersonRelation(relName.trim(), relType.trim()))
                                    }
                                    relName = ""
                                    relType = ""
                                }
                            }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
                val suggestions = allProfiles.filter { it.id != profile.id && it.name !in rels.map { r -> r.name } }
                if (suggestions.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text("已有成员快捷添加：", color = p.dim, fontSize = 10.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        suggestions.forEach { other ->
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(p.inset)
                                    .border(1.dp, p.insetBorder, RoundedCornerShape(999.dp))
                                    .clickable {
                                        rels = rels.toMutableList().also {
                                            it.add(com.lvyoubao.app.data.speaker.PersonRelation(other.name, "家人"))
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            ) {
                                Text("+ ${other.name}", color = p.muted, fontSize = 10.sp)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(name.trim(), realName.trim(), birthDate.trim(), gender.trim(), note.trim(), rels)
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceprintEnrollDialog(
    recognizer: SpeakerRecognizer,
    initialName: String,
    initialNote: String,
    markAsOwner: Boolean = false,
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
            // 录音期间停了待机唤醒（让麦）；弹窗被系统收起也要把耳朵还给唤醒
            WakeHub.resumeStandby()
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
            // 弹窗内部内容较长（称呼、预设、备注、提示、录音按钮、错误），小屏/大字体时必须能上下滚动
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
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
                                    // Android 8.1 同一时刻只给一个 AudioRecord 供声：设置页的待机唤醒
                                    // (WakeHub/KWS) 还在占着麦，这里直接再开录音只能读到 -38、0 个样本，
                                    // 说多久都报「有效发声太短（仅 0ms）」。录音前先让麦，结束/失败再恢复。
                                    WakeHub.stopStandby()
                                    val rec = SpeakerRecognizer.EnrollRecorder { amp ->
                                        amplitude = amp
                                    }
                                    if (!rec.start()) {
                                        WakeHub.resumeStandby()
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
                                            markAsOwner = if (markAsOwner) true else null,
                                        )
                                        processing = false
                                        WakeHub.resumeStandby()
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
