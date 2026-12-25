package com.lvyoubao.app.ui.ask

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import com.lvyoubao.app.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.ChatSession
import com.lvyoubao.app.data.LocationContext
import com.lvyoubao.app.data.RuleValidator
import com.lvyoubao.app.data.SessionMessage
import com.lvyoubao.app.data.observation.FatigueBand
import com.lvyoubao.app.data.observation.SensingBus
import com.lvyoubao.app.ui.ChatViewModel
import com.lvyoubao.app.ui.common.AutoSpeakEffect
import com.lvyoubao.app.ui.common.DoubaoCallOverlay
import com.lvyoubao.app.ui.common.HoldTalkFullScreenOverlay
import com.lvyoubao.app.ui.common.KidQuizCard
import com.lvyoubao.app.ui.common.SerialCallOverlay
import com.lvyoubao.app.ui.common.HanziStrokeCard
import com.lvyoubao.app.ui.common.RichContent
import com.lvyoubao.app.ui.common.RichFullscreenHost
import com.lvyoubao.app.ui.common.TtsPlayer
import com.lvyoubao.app.ui.common.HandsFreeUi
import com.lvyoubao.app.ui.common.VoiceCallOverlay
import com.lvyoubao.app.ui.common.WakeHub
import com.lvyoubao.app.ui.common.rememberHoldTalkGestureModifier
import com.lvyoubao.app.ui.common.rememberLongPressHoldTalkModifier
import com.lvyoubao.app.ui.common.CardShareDialog
import com.lvyoubao.app.ui.common.CardShareTipDialog
import com.lvyoubao.app.ui.common.rememberCardShareState
import com.lvyoubao.app.ui.common.rememberDraftValue
import com.lvyoubao.app.ui.common.RoleChipSelector
import com.lvyoubao.app.ui.map.RouteMapCard
import com.lvyoubao.app.ui.update.UpdateReadyDialog
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Suggestions = listOf(
    "附近有啥好吃的？",
    "还要走多久？",
    "附近哪能坐下歇会？",
    "该往回走了吗？",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AskScreen(
    onOpenSettings: () -> Unit,
    onOpenMemory: () -> Unit,
    app: TravelApp,
    updateAvailable: Boolean = false,
    onUpdateClick: () -> Unit = {},
    onOpenObservation: () -> Unit = {},
    onOpenMap: () -> Unit = {},
    onOpenNotes: () -> Unit = {},
    onOpenWalkie: () -> Unit = {},
) {
    val vm: ChatViewModel = viewModel(
        factory = remember { viewModelFactory { initializer { ChatViewModel(app) } } },
    )
    val state by vm.ui.collectAsState()
    val streamState by vm.stream.collectAsState()
    val messages by vm.messages.collectAsState()
    val settings by vm.settings.collectAsState()
    val sessionList by vm.sessionList.collectAsState()
    val currentSessionId by vm.currentSessionId.collectAsState()
    val savedEvidenceTitles by vm.savedEvidenceTitles.collectAsState()
    val autoSendIn by vm.autoSendCountdown.collectAsState()
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    val holdState by vm.holdTalk.state.collectAsState()
    val duplexUi by vm.callController.ui.collectAsState()
    val classicKidQuiz by vm.kidQuiz.collectAsState()
    val liveSpeaker by vm.liveSpeaker.collectAsState()
    val activeRole by vm.activeRole.collectAsState()
    val voiceProfiles by app.voiceprintStore.profiles.collectAsState()
    val voiceEngineState by vm.voiceEngineState.collectAsState()
    var showClassicCall by remember { mutableStateOf(false) }
    val standbyAllowed by WakeHub.standbyAllowed.collectAsState()
    val wakeOneShot by WakeHub.listeningOneShot.collectAsState()
    val ttsState by TtsPlayer.state.collectAsState()

    BackHandler(enabled = drawerState.isOpen || duplexUi.active || showClassicCall) {
        when {
            showClassicCall -> {
                vm.stopAnswering()
                showClassicCall = false
            }
            duplexUi.active -> vm.callController.hangUp()
            drawerState.isOpen -> scope.launch { drawerState.close() }
        }
    }

    LaunchedEffect(Unit) {
        vm.classicCallHangUp.collect {
            vm.stopAnswering()
            showClassicCall = false
        }
    }

    var locationDismissed by remember { mutableStateOf(false) }
    var locationGranted by remember { mutableStateOf(LocationContext.hasPermission(context)) }
    val locationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> locationGranted = granted || LocationContext.hasPermission(context) }
    // 进会话页/刚拿到定位权限就后台预热一次定位：用户提问时位置已是新的，
    // 发送不用等在主动定位上（缓存 2 分钟内有效，重复进页面不会反复定位）
    LaunchedEffect(locationGranted) {
        if (locationGranted) LocationContext.prewarm(context)
    }

    fun handlePicked(uri: android.net.Uri) {
        scope.launch {
            // 解码/压缩放在 IO 线程，失败一定给用户看原因（不再"选完没反应"）
            val result = withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { ChatViewModel.readAttachment(context, uri) }
            }
            result.onSuccess { (attachment, warning) ->
                vm.addAttachment(attachment)
                warning?.let { vm.setTransientError(it) }
            }.onFailure {
                vm.setTransientError("附件读取失败，请重试或换个文件")
            }
        }
    }

    // 相机拍照
    var pendingCameraUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { ok ->
        val uri = pendingCameraUri
        if (ok && uri != null) handlePicked(uri)
    }
    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(ChatViewModel.MAX_PICK_IMAGES),
    ) { uris -> uris.forEach { handlePicked(it) } }
    val fileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri?.let {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            handlePicked(it)
        }
    }

    // ---------- 统一待机唤醒（与大字/灵动共用 WakeHub） ----------
    LaunchedEffect(
        standbyAllowed,
        settings.wakeWordEnabled,
        settings.wakeAction,
        settings.callEngine,
        settings.duplexApiKey,
        settings.asrKey,
        settings.voiceAsrModel,
        settings.dialectMode,
        settings.voiceBargeIn,
        holdState.recording,
        holdState.listening,
        duplexUi.active,
        showClassicCall,
    ) {
        vm.syncStandbyWake(
            context = context,
            settings = settings,
            shouldSuppressHit = { duplexUi.active || showClassicCall },
            onWakeCall = {
                if (settings.callEngine == "doubao") {
                    vm.startDuplexCall(settings)
                } else {
                    showClassicCall = true
                }
            },
            onWakeText = { text, _ ->
                // 与灵动模式同口径：唤醒后听一句话，说完直接答题或提问（不覆盖草稿箱）
                vm.submitVoiceOrQuiz(context, text)
            },
        )
    }
    DisposableEffect(Unit) {
        onDispose {
            WakeHub.stopStandby()
            WakeHub.cancelOneShot()
        }
    }

    // ---------- 统一按住说话（与大字/灵动共用 HoldTalkController） ----------
    var holdTalkAutoSend by remember { mutableStateOf(false) }
    val recordPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            vm.beginHoldTalk(context, settings, autoSend = holdTalkAutoSend, prompt = "说出来，我帮你问") {}
        } else {
            vm.setTransientError("没有录音权限，无法把语音转成文字")
            vm.holdTalk.onPermissionDenied()
        }
    }
    @Composable
    fun holdTalkModifier(autoSend: Boolean): Modifier = rememberHoldTalkGestureModifier(
        key = "ask-hold-$autoSend",
        onBegin = {
            holdTalkAutoSend = autoSend
            vm.beginHoldTalk(
                context = context,
                settings = settings,
                autoSend = autoSend,
                prompt = if (classicKidQuiz != null) "说出你的答案（或点选卡片）" else "说出来，我帮你问",
            ) {
                recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        onCancelStateChange = { vm.setHoldTalkCancelling(it) },
        onRelease = { vm.endHoldTalk(context, settings, autoSend = autoSend) },
        onCancel = { vm.cancelHoldTalk() },
    )
    @Composable
    fun longPressHoldTalkModifier(autoSend: Boolean): Modifier = rememberLongPressHoldTalkModifier(
        key = "ask-lp-hold-$autoSend",
        onBegin = {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
            holdTalkAutoSend = autoSend
            vm.beginHoldTalk(
                context = context,
                settings = settings,
                autoSend = autoSend,
                prompt = if (classicKidQuiz != null) "说出你的答案（或点选卡片）" else "说出来，我帮你问",
            ) {
                recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        onCancelStateChange = { vm.setHoldTalkCancelling(it) },
        onRelease = { vm.endHoldTalk(context, settings, autoSend = autoSend) },
        onCancel = { vm.cancelHoldTalk() },
    )

    // 自动更新就绪弹窗：新版包后台下载完成就弹「安装」，点稍后本轮不再打扰
    val autoUpdateState by com.lvyoubao.app.data.AutoUpdater.state.collectAsState()
    if (autoUpdateState.downloadedApk != null && autoUpdateState.release != null &&
        autoUpdateState.dismissedTag != autoUpdateState.release?.tag_name
    ) {
        UpdateReadyDialog(autoUpdateState)
    }

    var searchQuery by remember { mutableStateOf("") }
    val filteredSessions = remember(searchQuery, sessionList) {
        if (searchQuery.isBlank()) sessionList else sessionList.filter { s ->
            s.title.contains(searchQuery, true) || s.messages.any { it.text.contains(searchQuery, true) }
        }
    }

    // 新消息到达 / 流式内容增长时滚到底部：按 160 字分桶，避免每个 delta 都中断并重启滚动动画
    val streamBucket = (streamState?.answer?.length ?: 0) / 160
    LaunchedEffect(messages.size, state.sending, streamBucket) {
        if (messages.isNotEmpty()) {
            try {
                listState.animateScrollToItem((messages.size + if (state.sending) 1 else 0).coerceAtLeast(0))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // 列表项尚未布局完成等瞬时错误：下一次分桶触发会再滚
            }
        }
    }

    // 自动播报：统一由 AutoSpeakEffect 协调（豆包全双工通话及通话产出的消息不重复播报）
    val lastAssistant = messages.lastOrNull { it.role == "assistant" }
    AutoSpeakEffect(
        vm = vm,
        lastAssistant = lastAssistant,
        autoSpeak = settings.autoSpeak,
        inClassicCall = showClassicCall,
        inDuplexCall = duplexUi.active,
    )

    val isDeepSeek = settings.presetId == "deepseek"

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                ) {
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = {
                            vm.newSession { scope.launch { drawerState.close() } }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("新建会话")
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("搜索对话内容…") },
                        shape = RoundedCornerShape(24.dp),
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }, modifier = Modifier.size(28.dp)) {
                                    Icon(Icons.Default.Close, contentDescription = "清空", modifier = Modifier.size(16.dp))
                                }
                            }
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    var lastGroup = ""
                    filteredSessions.forEach { session ->
                        val group = groupLabel(session.updatedAt)
                        if (group != lastGroup) {
                            lastGroup = group
                            Text(
                                group,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp, start = 4.dp),
                            )
                        }
                        SessionDrawerRow(
                            session = session,
                            selected = session.id == currentSessionId,
                            onClick = {
                                vm.switchSession(session.id) { scope.launch { drawerState.close() } }
                            },
                            onDelete = { vm.deleteSession(session.id) },
                        )
                    }
                    if (filteredSessions.isEmpty()) {
                        Text(
                            if (searchQuery.isBlank()) "还没有会话" else "没有匹配的会话",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    HorizontalDivider()
                    DrawerEntry("离线地图与路线") { onOpenMap() }
                    DrawerEntry("Wi-Fi 对讲机（无网组网）") { onOpenWalkie() }
                    DrawerEntry("随手记与游记") { onOpenNotes() }
                    DrawerEntry("我的记忆（收藏的证据）") { onOpenMemory() }
                    DrawerEntry("感知日志（疲劳观测）") { onOpenObservation() }
                    DrawerEntry("设置") { onOpenSettings() }
                    Spacer(Modifier.height(24.dp))
                }
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 16.dp),
        ) {
            // 顶栏：抽屉 | 状态点 | 新建 | 设置
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { scope.launch { drawerState.open() } }) {
                    Icon(Icons.Default.Menu, contentDescription = "会话列表")
                }
                Spacer(Modifier.weight(1f))
                // 自动播报开关：打开后每条新回答自动朗读
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("播报", style = MaterialTheme.typography.labelMedium)
                    Switch(
                        checked = settings.autoSpeak,
                        onCheckedChange = { vm.setAutoSpeak(it) },
                        modifier = Modifier.scale(0.72f),
                    )
                }
                Spacer(Modifier.width(2.dp))
                val sensingRunning by SensingBus.running.collectAsState()
                val sensingBand by SensingBus.band.collectAsState()
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .then(
                            when {
                                !sensingRunning -> Modifier.border(
                                    2.dp, MaterialTheme.colorScheme.outline, CircleShape,
                                )
                                sensingBand == FatigueBand.AMBER || sensingBand == FatigueBand.RED ->
                                    Modifier.background(Color(sensingBand.argb))
                                else -> Modifier.border(2.dp, Color(sensingBand.argb), CircleShape)
                            }
                        )
                        .clickable { onOpenObservation() },
                )
                Spacer(Modifier.width(6.dp))
                IconButton(onClick = {
                    keyboard?.hide()
                    if (settings.callEngine == "doubao") vm.startDuplexCall(settings)
                    else showClassicCall = true
                }) {
                    Icon(Icons.Default.Phone, contentDescription = "通话")
                }
                IconButton(onClick = { vm.newSession() }) {
                    Icon(Icons.Default.Add, contentDescription = "新建会话")
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(Icons.Default.Settings, contentDescription = "设置")
                }
            }
            // 当前在和谁说话：点按切换对话对象；右侧提供直达「对讲」入口
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoleChipSelector(
                    activeRole = activeRole,
                    profiles = voiceProfiles,
                    onSelect = { vm.selectRole(it) },
                )
                if (settings.speakerIdEnabled) {
                    Spacer(Modifier.width(6.dp))
                    val vpText = when (voiceEngineState) {
                        is com.lvyoubao.app.data.speaker.SpeakerRecognizer.EngineState.Ready -> when {
                            voiceProfiles.isEmpty() -> "未录声纹"
                            liveSpeaker != null -> liveSpeaker!!.hint
                            else -> "声纹就绪"
                        }
                        is com.lvyoubao.app.data.speaker.SpeakerRecognizer.EngineState.Downloading -> "声纹下载中"
                        is com.lvyoubao.app.data.speaker.SpeakerRecognizer.EngineState.Error -> "声纹异常"
                        else -> "声纹未下载"
                    }
                    Text(
                        text = "🎙️ $vpText",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (liveSpeaker?.speakerName != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .clickable { onOpenSettings() }
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            keyboard?.hide()
                            onOpenWalkie()
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_spark_mic),
                            contentDescription = "对讲",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            "对讲",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            if (updateAvailable) {
                Spacer(Modifier.height(8.dp))
                ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("发现新版本", style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = onUpdateClick) { Text("去更新") }
                    }
                }
            }

            if (!locationGranted && !locationDismissed) {
                Spacer(Modifier.height(8.dp))
                ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Default.LocationOn,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "开启定位后，回答自动带上你的位置",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { locationLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION) }) {
                            Text("开启")
                        }
                        IconButton(onClick = { locationDismissed = true }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Close, contentDescription = "关闭提示", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            // 消息区 / 欢迎区
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (messages.isEmpty()) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 72.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(MaterialTheme.colorScheme.primary),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Default.LocationOn,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(32.dp),
                                )
                            }
                            Spacer(Modifier.height(20.dp))
                            Text(
                                greeting(),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "答得短，带数字，能照做。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(28.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Suggestions.forEach { suggestion ->
                                    AssistChip(
                                        onClick = {
                                            vm.updateQuestion(suggestion)
                                            vm.send(context)
                                        },
                                        label = { Text(suggestion) },
                                    )
                                }
                            }
                        }
                    }
                }
                val latestAssistantTs = messages.lastOrNull { it.role == "assistant" }?.ts
                items(messages, key = { it.ts }) { message ->
                    when (message.role) {
                        "user" -> UserBubble(
                            message,
                            onEdit = { vm.editMessage(message) },
                            onResend = { vm.resendMessage(context, message) },
                        )
                        else -> AssistantCard(
                            message = message,
                            savedMemory = vm.evidenceTitle(message) in savedEvidenceTitles,
                            onToggleMemory = { vm.toggleSaveMemory(message) },
                            app = app,
                            autoPlayVoice = message.ts == latestAssistantTs,
                        )
                    }
                }
                if (state.sending) {
                    streamState?.let { st -> item { StreamingCard(st) } }
                    item {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth(0.6f)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .padding(horizontal = 64.dp),
                        )
                    }
                }
            }

            state.error?.let { error ->
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // 边聊边学题目卡片（通话与按住说话共享：卡片出现期间按住说话或点击选项作答）
            classicKidQuiz?.takeIf { !showClassicCall && !(duplexUi.active && duplexUi.uiVisible) }?.let { quiz ->
                KidQuizCard(
                    quiz = quiz,
                    onAnswer = { vm.answerKidQuiz(context, it) },
                    onHelp = if (settings.kidHelpEnabled) ({ vm.requestKidHelp(context) }) else null,
                    onSpeakQuiz = { vm.speakCurrentKidQuiz(context) },
                )
            }

            // 底部合并输入卡（参考官方样式）：输入 + 开关 + 附件 + 语音
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 12.dp),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                border = androidx.compose.foundation.BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                ),
            ) {
                Column(Modifier.padding(horizontal = 12.dp)) {
                    val isVoiceActive = holdState.isRecording || holdState.listening || wakeOneShot
                    val canSend = (state.question.isNotBlank() || state.attachments.isNotEmpty()) && !state.sending
                    // 已选附件直接显示在输入框上方（选中后立刻可见，避免"感觉没加上"）
                    if (state.attachments.isNotEmpty()) {
                        FlowRow(
                            modifier = Modifier.padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            state.attachments.forEach { a ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            painter = painterResource(
                                                if (a.isImage) R.drawable.ic_spark_gallery else R.drawable.ic_spark_chat,
                                            ),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            a.name.take(16),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                        IconButton(onClick = { vm.removeAttachment(a) }, modifier = Modifier.size(28.dp)) {
                                            Icon(Icons.Default.Close, contentDescription = "移除", modifier = Modifier.size(16.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // 光标交给 TextFieldValue 托管：语音从外面追加文字时把光标放到末尾，
                    // 不然识别结果停在原光标处，看着像「跑到最前面」
                    if (state.polishing) {
                        Row(
                            modifier = Modifier.padding(start = 8.dp, top = 6.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                strokeWidth = 1.8.dp,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                            Text(
                                "正在智能纠错… 可以直接点发送，用当前文字发出",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                    }
                    // 语音自动发送倒计时（设置里开启后才出现）：点输入框/再说话/手动编辑都会取消
                    autoSendIn?.let { sec ->
                        Text(
                            "$sec 秒后自动发送，点一下输入框可取消",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.padding(start = 8.dp, top = 4.dp, bottom = 2.dp),
                        )
                    }
                    val draftValue = rememberDraftValue(state.question)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(longPressHoldTalkModifier(autoSend = false)),
                    ) {
                        OutlinedTextField(
                            value = draftValue.value,
                            onValueChange = {
                                draftValue.value = it
                                vm.updateQuestion(it.text)
                            },
                            // 点输入框（获得焦点）= 用户要自己接管，取消语音自动发送
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { if (it.isFocused) vm.cancelAutoSend() },
                            readOnly = isVoiceActive,
                            placeholder = {
                                Text(
                                    when {
                                        holdState.cancelling -> "松手取消本次说话"
                                        holdState.isRecording -> "正在听你说…（${holdState.recordTick}s）"
                                        wakeOneShot -> "唤醒聆听中…"
                                        holdState.listening -> "正在把声音整理成文字…"
                                        else -> "发消息，或长按说话…"
                                    },
                                )
                            },
                            maxLines = 4,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = {
                                keyboard?.hide()
                                vm.send(context)
                            }),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedBorderColor = Color.Transparent,
                                unfocusedBorderColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent,
                                disabledBorderColor = Color.Transparent,
                            ),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 8.dp, end = 4.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(
                            selected = settings.thinking,
                            onClick = { vm.setThinking(!settings.thinking) },
                            label = { Text("深度思考") },
                        )
                        Spacer(Modifier.width(8.dp))
                        FilterChip(
                            selected = settings.searchEnabled,
                            onClick = { vm.setSearchEnabled(!settings.searchEnabled) },
                            label = { Text("联网搜索") },
                        )
                        Spacer(Modifier.weight(1f))
                        var menuOpen by remember { mutableStateOf(false) }
                        Box {
                            Surface(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = !isVoiceActive) { menuOpen = !menuOpen },
                                shape = CircleShape,
                                color = if (menuOpen) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        if (menuOpen) Icons.Default.Close else Icons.Default.Add,
                                        contentDescription = "添加附件",
                                        tint = if (menuOpen) MaterialTheme.colorScheme.onPrimaryContainer
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                            androidx.compose.material3.DropdownMenu(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                            ) {
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text("拍照") },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_spark_camera),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    onClick = {
                                        menuOpen = false
                                        val uri = newCameraImageUri(context)
                                        pendingCameraUri = uri
                                        cameraLauncher.launch(uri)
                                    },
                                )
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text("相册") },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_spark_gallery),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    onClick = {
                                        menuOpen = false
                                        galleryLauncher.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                        )
                                    },
                                )
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text("文件") },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_spark_chat),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    onClick = {
                                        menuOpen = false
                                        fileLauncher.launch(arrayOf("*/*"))
                                    },
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        // 按住说话：与大字模式统一矢量话筒图标与柔和圆底视觉
                        val micBg = when {
                            holdState.cancelling -> MaterialTheme.colorScheme.error
                            holdState.isRecording -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        }
                        val micTint = if (holdState.isRecording || holdState.cancelling) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                        Surface(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .then(holdTalkModifier(autoSend = false)),
                            shape = CircleShape,
                            color = micBg,
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (holdState.listening && !holdState.isRecording) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = micTint,
                                    )
                                } else {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_spark_mic),
                                        contentDescription = "按住说话",
                                        tint = micTint,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                        if (state.question.isNotBlank() || state.attachments.isNotEmpty()) {
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .then(
                                        if (canSend && !isVoiceActive) {
                                            Modifier.clickable {
                                                keyboard?.hide()
                                                vm.send(context)
                                            }
                                        } else Modifier,
                                    ),
                                shape = CircleShape,
                                color = if (canSend && !isVoiceActive) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surfaceVariant,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Send,
                                        contentDescription = "发送",
                                        tint = if (canSend && !isVoiceActive) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 统一通话浮层：豆包全双工 vs 经典串行通话
    if (duplexUi.active && duplexUi.uiVisible) {
        DoubaoCallOverlay(
            state = duplexUi.duplexState,
            turns = duplexUi.turns,
            hint = duplexUi.hint,
            photos = duplexUi.photos,
            onPickCamera = {},
            onPickGallery = {},
            onRemovePhoto = { vm.callController.removePhoto(it) },
            onBargeIn = { vm.callController.bargeIn() },
            onHangUp = { vm.callController.hangUp() },
            showPhotoActions = false,
            startedAtMs = duplexUi.startedAtMs,
            speakerphone = duplexUi.speakerphone,
            onToggleSpeakerphone = { vm.callController.toggleSpeakerphone() },
            kidQuiz = duplexUi.kidQuiz,
            onKidAnswer = { vm.callController.answerKidQuiz(it) },
            onKidHelp = if (settings.kidHelpEnabled) ({ vm.callController.requestKidHelp() }) else null,
            onSpeakQuiz = { vm.callController.speakCurrentKidQuiz() },
            statusTextOverride = duplexUi.kidQuiz?.let { "边聊边学 · 等你回答" },
        )
    } else if (showClassicCall) {
        SerialCallOverlay(
            messages = messages,
            streamState = streamState,
            sending = state.sending,
            attachments = state.attachments,
            ttsSpeaking = ttsState is TtsPlayer.State.Speaking || ttsState is TtsPlayer.State.Loading,
            ttsUnavailable = (ttsState as? TtsPlayer.State.Unavailable)?.reason,
            handsFree = HandsFreeUi(
                supported = settings.isCallHandsFreeSupported(),
                asrKey = settings.asrKey,
                dialect = settings.effectiveCallDialect(),
                bargeInSensitivity = settings.voiceBargeIn,
                activeSpeakerName = if (settings.speakerIdEnabled) liveSpeaker?.speakerName else null,
                onIdentifyAudio = { file -> vm.identifyVoiceFile(file) },
                onJudge = { text -> vm.judgeTurnComplete(text) },
                isQuizAnswerWindow = { vm.isKidQuizAwaiting() },
                asrModel = settings.callAsrModel,
                deepSeekKey = settings.apiKey,
                onTranscript = { text ->
                    // 与按住说话同一套自动纠正（本地热词 + AI 智能纠错）后直发
                    vm.sendCallTurn(context, text)
                },
                onInterrupt = { vm.stopAnswering() },
            ),
            holdModifier = holdTalkModifier(autoSend = true),
            holdState = holdState,
            listening = holdState.listening,
            recordTick = holdState.recordTick,
            onPickCamera = {
                keyboard?.hide()
                val uri = newCameraImageUri(context)
                pendingCameraUri = uri
                cameraLauncher.launch(uri)
            },
            onPickGallery = {
                keyboard?.hide()
                galleryLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
            },
            onRemoveAttachment = { vm.removeAttachment(it) },
            onHangUp = {
                vm.stopAnswering()
                showClassicCall = false
            },
            showPhotoActions = true,
            defaultSpeakerphone = settings.callSpeakerphone,
            kidQuiz = classicKidQuiz,
            onKidAnswer = { vm.answerKidQuiz(context, it) },
            onKidHelp = if (settings.kidHelpEnabled) ({ vm.requestKidHelp(context) }) else null,
            onSpeakQuiz = { vm.speakCurrentKidQuiz(context) },
            onCallActiveChange = { vm.setClassicCallActive(it) },
        )
    } else {
        HoldTalkFullScreenOverlay(
            state = holdState,
            releaseLabel = if (classicKidQuiz != null) "提交答案" else "记下来",
        )

        // 表格/图表全屏查看（屏幕层宿主）
        RichFullscreenHost()
    }
}

private fun greeting(): String {
    val hour = java.time.LocalTime.now().hour
    return when (hour) {
        in 5..10 -> "早上好，今天去哪玩？"
        in 11..13 -> "中午好，想吃点啥？"
        in 14..17 -> "下午好，慢慢逛。"
        in 18..22 -> "晚上好，聊聊明天的行程？"
        else -> "夜深了，早点休息。"
    }
}

private fun groupLabel(ts: Long): String {
    val date = Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalDate()
    val today = LocalDate.now()
    return when {
        date == today -> "今天"
        date == today.minusDays(1) -> "昨天"
        date.isAfter(today.minusDays(7)) -> "近 7 天"
        else -> "更早"
    }
}

@Composable
private fun DrawerEntry(label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.weight(1f))
        Icon(
            Icons.Default.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun SessionDrawerRow(
    session: ChatSession,
    selected: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                else Color.Transparent,
            )
            .clickable { onClick() }
            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                session.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${session.ownerName.ifBlank { "机主" }} · " +
                    (session.messages.lastOrNull()?.text?.take(30) ?: "（空会话）"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
            Icon(
                Icons.Default.Delete,
                contentDescription = "删除",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun UserBubble(message: SessionMessage, onEdit: () -> Unit, onResend: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        message.speakerName?.takeIf { it.isNotBlank() }?.let { who ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 3.dp, end = 4.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                Text(
                    "🎙️ $who",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            androidx.compose.foundation.text.selection.SelectionContainer {
                Surface(
                    shape = RoundedCornerShape(18.dp, 4.dp, 18.dp, 18.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (message.imagePaths.isNotEmpty()) {
                            com.lvyoubao.app.ui.SentImageThumbnails(paths = message.imagePaths, thumbSize = 104.dp)
                        }
                        if (message.text.isNotBlank()) {
                            Text(
                                (if (message.imagePaths.isEmpty() && message.hadImage) "🖼 " else "") + message.text,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                }
            }
        }
        // 编辑/重发：撤回这条及其后的消息——文本图片回输入框改完再发，或原样再问一遍
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(onClick = onEdit, modifier = Modifier.height(30.dp)) {
                Text("✏️ 编辑", style = MaterialTheme.typography.labelMedium)
            }
            TextButton(onClick = onResend, modifier = Modifier.height(30.dp)) {
                Text("🔁 重发", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun StreamingCard(st: ChatViewModel.StreamState) {
    var expanded by remember { mutableStateOf(true) }
    val hasReasoning = st.reasoning.isNotBlank()
    val hasAnswer = st.answer.isNotBlank()
    LaunchedEffect(hasAnswer) {
        if (hasAnswer) expanded = false
    }
    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
        androidx.compose.foundation.text.selection.SelectionContainer {
            Column(Modifier.padding(20.dp)) {
                if (hasReasoning) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { expanded = !expanded }
                            .padding(vertical = 2.dp),
                    ) {
                        Text(
                            if (!hasAnswer) "🤔 思考中…" else (if (expanded) "▼ 已深度思考（点收起）" else "▶ 已深度思考（点展开）"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (expanded || !hasAnswer) {
                        Text(
                            st.reasoning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            lineHeight = 20.sp,
                            modifier = Modifier
                                .heightIn(max = 200.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(top = 6.dp),
                        )
                    }
                    if (hasAnswer) Spacer(Modifier.height(10.dp))
                }
                if (hasAnswer) {
                    // 流式中也走富内容解析：围栏闭合后自动变成图表卡、表格出齐变表格卡
                    RichContent(
                        text = st.answer,
                        fontSize = 20.sp,
                        lineHeight = 30.sp,
                        fontWeight = FontWeight.Medium,
                    )
                } else if (!hasReasoning) {
                    Text("正在思考…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun AssistantCard(
    message: SessionMessage,
    savedMemory: Boolean,
    onToggleMemory: () -> Unit,
    app: TravelApp,
    autoPlayVoice: Boolean = false,
) {
    val context = LocalContext.current
    val ttsState by TtsPlayer.state.collectAsState()
    val ttsText = remember(message.ts) { ChatViewModel.speakableText(message) }
    // 分享：卡片图生成/微信/相册/权限，统一在 CardShareUi 收口
    val shareState = rememberCardShareState(message)
    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp)) {
            // 文字整体可长按选中、自由复制（地图卡和按钮不受影响）
            androidx.compose.foundation.text.selection.SelectionContainer {
                Column {
                    // 富内容：表格/图表自动渲染成可全屏的卡片（RichContent 内文本块保持原样式）
                    RichContent(
                        text = message.text,
                        fontSize = 20.sp,
                        lineHeight = 30.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (message.steps.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        message.steps.forEachIndexed { index, step ->
                            Row(Modifier.padding(vertical = 3.dp)) {
                                Text(
                                    "${index + 1}. ",
                                    fontSize = 18.sp,
                                    lineHeight = 27.sp,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    step,
                                    fontSize = 18.sp,
                                    lineHeight = 27.sp,
                                )
                            }
                        }
                    }
                    message.action?.let { action ->
                        Spacer(Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.LocationOn,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(action, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
            // 问「某字怎么写」时：回答下方给逐笔动画卡
            message.hanziCard?.let { card ->
                Spacer(Modifier.height(10.dp))
                HanziStrokeCard(card = card, largeText = false, autoPlayVoice = autoPlayVoice)
            }
            // 问路线/地点时：回答下方直接给可交互的地图卡
            message.mapCard?.let { card ->
                RouteMapCard(card = card, app = app)
            }
            // 卡片底部操作区：朗读 / 收藏 / 分享（靠左）
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 2.dp),
            ) {
                TextButton(onClick = { TtsPlayer.toggle(context, ttsText) }) {
                    Text(if (ttsState is TtsPlayer.State.Speaking) "停止朗读" else "朗读")
                }
                // 收藏切换：已收藏时文字变色加勾，再点恢复并取消收藏
                TextButton(onClick = onToggleMemory) {
                    if (savedMemory) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        if (savedMemory) "已收藏" else "收藏",
                        color = if (savedMemory) MaterialTheme.colorScheme.tertiary else Color.Unspecified,
                        fontWeight = if (savedMemory) FontWeight.Bold else null,
                    )
                }
                TextButton(onClick = { shareState.open() }) { Text("分享") }
            }
        }
    }
    CardShareDialog(shareState)
    CardShareTipDialog(shareState)
    // 卡片下方只留一行极简检查结果
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, start = 4.dp),
    ) {
        if (message.violations.isEmpty()) {
            Icon(
                Icons.Default.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                RuleValidator.PASS_LABEL,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Icon(
                Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                "提醒：" + message.violations.joinToString("；"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    (ttsState as? TtsPlayer.State.Unavailable)?.let { unavailable ->
        Text(
            unavailable.reason,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(start = 4.dp, top = 2.dp),
        )
    }
}

private fun newCameraImageUri(context: android.content.Context): android.net.Uri {
    val dir = java.io.File(context.cacheDir, "images").apply { mkdirs() }
    val file = java.io.File(dir, "IMG_${System.currentTimeMillis()}.jpg")
    return androidx.core.content.FileProvider.getUriForFile(
        context, "${context.packageName}.fileprovider", file,
    )
}
