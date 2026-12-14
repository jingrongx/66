package com.lvyoubao.app.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lvyoubao.app.R
import com.lvyoubao.app.data.KidQuizUi
import com.lvyoubao.app.data.SessionMessage
import com.lvyoubao.app.data.duplex.DoubaoDuplexClient
import com.lvyoubao.app.ui.ChatViewModel
import com.lvyoubao.app.ui.SentImageThumbnails
import kotlinx.coroutines.delay
import java.util.Locale

/** 通话会话流的一条消息：user=识别稿（右侧），assistant=回答（左侧）；streaming=还在收字 */
data class DuplexTurnUi(
    val role: String,
    val text: String,
    val streaming: Boolean = false,
    val speakerName: String? = null,
)

/**
 * 经典串行通话「免按」驱动数据：统一为豆包全双工同款界面（VAD 自动断句、说完自动问；
 * 播报期间与播后静默期不收听——回答绝不可能变成问题；打断只认「插话打断」按钮）。
 * supported=false 时整个免按不可用，通话退回按住说话的降级界面（没配云端 ASR Key 的设备）。
 */
data class HandsFreeUi(
    /** 云端 ASR 就绪（asrKey 非空且没选系统识别）；false 走按住说话降级界面 */
    val supported: Boolean,
    val asrKey: String,
    val dialect: Boolean,
    /** 允许的语音打断灵敏度（0=半双工，1/2=按硬件AEC/耳机自动启用语音打断） */
    val bargeInSensitivity: Int = 1,
    /** 当前声纹识别出的活跃说话人（为空时不额外展示） */
    val activeSpeakerName: String? = null,
    /** 与云端转写并发执行的端侧声纹识别入口 */
    val onIdentifyAudio: (suspend (java.io.File) -> Unit)? = null,
    /** 语义完整性裁决：true=完整 false=不完整 null=判不了（继续等静默预算） */
    val onJudge: suspend (String) -> Boolean?,
    /** 一轮话说完（可能多段拼接，已过过滤与裁决），调用方负责发送 */
    val onTranscript: (String) -> Unit,
    /** 「插话打断」按钮：调用方停 TTS 并取消在途回答 */
    val onInterrupt: () -> Unit,
    /** 这句话没进对话（太弱/转写失败）：界面短时提示，别让用户干等以为没响应 */
    val onNotice: (String) -> Unit = {},
    /** 出题卡等答案窗口：语音直接当答案，不做完整性裁决/碎片词过滤 */
    val isQuizAnswerWindow: () -> Boolean = { false },
    /** 通话 ASR 模型 + 主对话 DeepSeek Key（选 deepseek_asr 时用官方 /v1/tools/asr） */
    val asrModel: String = "",
    val deepSeekKey: String = "",
)

/**
 * 儿童边聊边学的答题卡片：题目大字上屏 + 两个大按钮，说话或点按都能作答。
 * 答错时卡片不消失，继续提示；答对后显示完成态，由通话层延迟撤掉。
 * 横屏小屏（如灵动模式 308×240）改成「左题目 / 右两个选项」的横向排布，别把挂断键顶出屏。
 */
@Composable
fun KidQuizCard(
    quiz: KidQuizUi,
    onAnswer: (String) -> Unit,
    onHelp: (() -> Unit)? = null,
    onSpeakQuiz: (() -> Unit)? = null,
) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        val landscape = maxWidth > maxHeight && maxHeight < 460.dp
        val compact = maxHeight < 420.dp
        val pad = if (landscape) 10.dp else if (compact) 12.dp else 16.dp
        val onContainer = MaterialTheme.colorScheme.onPrimaryContainer
        // 大模型判题期间：题目保留，只把提示换成「老师想想…」，按钮禁用防重复提交
        val visibleFeedback = if (quiz.thinking) "老师想想…" else quiz.feedback

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(if (compact) 16.dp else 24.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
            shadowElevation = 6.dp,
        ) {
            if (quiz.done) {
                Row(
                    modifier = Modifier.padding(horizontal = pad, vertical = pad),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = if (quiz.helped) onContainer.copy(alpha = 0.6f)
                        else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(if (compact) 26.dp else 34.dp),
                    )
                    Column {
                        Text(
                            if (quiz.helped) "老师已讲解 · 本次不得分" else "答对啦！得到一颗星",
                            fontSize = if (compact) 17.sp else 21.sp,
                            fontWeight = FontWeight.Bold,
                            color = onContainer,
                        )
                        Text(
                            "现在一共有 ${quiz.stars} 颗星 · 我们接着聊",
                            fontSize = if (compact) 12.sp else 14.sp,
                            color = onContainer.copy(alpha = 0.8f),
                        )
                    }
                }
                return@Surface
            }

            if (landscape) {
                Row(
                    modifier = Modifier.padding(pad),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.Star,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                "${quiz.category} · ${quiz.stars}★",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = onContainer.copy(alpha = 0.85f),
                            )
                        }
                        Text(
                            quiz.prompt,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            lineHeight = 22.sp,
                            maxLines = 3,
                            color = onContainer,
                        )
                        visibleFeedback?.let {
                            Text(
                                it,
                                fontSize = 12.sp,
                                lineHeight = 15.sp,
                                maxLines = 2,
                                color = if (quiz.thinking) onContainer.copy(alpha = 0.85f)
                                else if (quiz.correct) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        quiz.options.forEachIndexed { idx, option ->
                            Button(
                                onClick = { if (!quiz.thinking) onAnswer(option) },
                                enabled = !quiz.thinking,
                                modifier = Modifier.height(42.dp).widthIn(min = 104.dp),
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    "${if (idx == 0) "①" else "②"} $option",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                )
                            }
                        }
                        Text(
                            "说①②也行",
                            fontSize = 11.sp,
                            color = onContainer.copy(alpha = 0.7f),
                            modifier = Modifier.align(Alignment.CenterHorizontally),
                        )
                        if (onHelp != null) {
                            Text(
                                "求助 AI（不得分）",
                                fontSize = 11.sp,
                                color = onContainer.copy(alpha = 0.85f),
                                modifier = Modifier
                                    .align(Alignment.CenterHorizontally)
                                    .clickable(enabled = !quiz.thinking) { onHelp() },
                            )
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier.padding(horizontal = pad, vertical = pad),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.Star,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(if (compact) 19.dp else 24.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "小考考你",
                            fontSize = if (compact) 17.sp else 21.sp,
                            fontWeight = FontWeight.Bold,
                            color = onContainer,
                        )
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                        ) {
                            Text(
                                quiz.category,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = onContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        if (onSpeakQuiz != null) {
                            IconButton(
                                onClick = onSpeakQuiz,
                                enabled = !quiz.thinking,
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_lt_speaker),
                                    contentDescription = "朗读题目",
                                    tint = onContainer.copy(alpha = 0.85f),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(
                            "★ ${quiz.stars} 颗星",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = onContainer,
                        )
                    }
                    Text(
                        quiz.prompt,
                        fontSize = if (compact) 20.sp else 26.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = if (compact) 26.sp else 34.sp,
                        color = onContainer,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        quiz.options.forEachIndexed { idx, option ->
                            Button(
                                onClick = { if (!quiz.thinking) onAnswer(option) },
                                enabled = !quiz.thinking,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(if (compact) 48.dp else 66.dp),
                                shape = RoundedCornerShape(16.dp),
                            ) {
                                Text(
                                    "${if (idx == 0) "①" else "②"} $option",
                                    fontSize = if (compact) 16.sp else 19.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    visibleFeedback?.let {
                        Text(
                            it,
                            fontSize = if (compact) 14.sp else 16.sp,
                            color = if (quiz.thinking) onContainer.copy(alpha = 0.85f)
                            else if (quiz.correct) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error,
                        )
                    }
                    Text(
                        if (onHelp != null) "说「第一个 / 第二个」作答 · 说「我不知道」可求助（不得分）"
                        else "说出「第一个」或「第二个」也可以 · 答对才能继续聊天哦",
                        fontSize = 12.sp,
                        color = onContainer.copy(alpha = 0.75f),
                    )
                    if (onHelp != null) {
                        Text(
                            "点这里让 AI 讲解本题（不得分）",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = onContainer,
                            modifier = Modifier.clickable(enabled = !quiz.thinking) { onHelp() },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 全应用共用的豆包全双工通话界面（端到端 S2S）：
 * 普通 / 大字 / 灵动模式统一渲染，按需通过 [showPhotoActions] 控制是否露出拍照挂图栏。
 */
@Composable
fun DoubaoCallOverlay(
    state: DoubaoDuplexClient.State,
    turns: List<DuplexTurnUi>,
    hint: String?,
    photos: List<ChatViewModel.PendingAttachment>,
    onPickCamera: () -> Unit,
    onPickGallery: () -> Unit,
    onRemovePhoto: (Int) -> Unit,
    onBargeIn: () -> Unit,
    onHangUp: () -> Unit,
    showPhotoActions: Boolean = true,
    startedAtMs: Long = 0L,
    speakerphone: Boolean = true,
    onToggleSpeakerphone: () -> Unit = {},
    kidQuiz: KidQuizUi? = null,
    onKidAnswer: (String) -> Unit = {},
    onKidHelp: (() -> Unit)? = null,
    onSpeakQuiz: (() -> Unit)? = null,
    statusTextOverride: String? = null,
) {
    val baseMs = remember(startedAtMs) {
        if (startedAtMs > 0L) startedAtMs else System.currentTimeMillis()
    }
    val seconds = remember { mutableStateOf(0) }
    LaunchedEffect(state, baseMs) {
        while (
            state == DoubaoDuplexClient.State.LISTENING ||
            state == DoubaoDuplexClient.State.SPEAKING ||
            state == DoubaoDuplexClient.State.CONNECTED
        ) {
            delay(1_000)
            seconds.value = ((System.currentTimeMillis() - baseMs) / 1000L).toInt().coerceAtLeast(0)
        }
    }
    val statusText = statusTextOverride ?: when (state) {
        DoubaoDuplexClient.State.CONNECTING -> "正在连接…"
        DoubaoDuplexClient.State.CONNECTED -> "已连接，正在建立会话…"
        DoubaoDuplexClient.State.LISTENING -> "正在听你说"
        DoubaoDuplexClient.State.SPEAKING -> "正在回答 · 可插话"
        DoubaoDuplexClient.State.CLOSING -> "正在挂断…"
        DoubaoDuplexClient.State.ERROR -> "连接出错"
        else -> "语音通话中"
    }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val dotColor = when (state) {
                    DoubaoDuplexClient.State.LISTENING -> Color(0xFF16A34A)
                    DoubaoDuplexClient.State.SPEAKING -> MaterialTheme.colorScheme.primary
                    DoubaoDuplexClient.State.ERROR -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.secondary
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "语音通话中",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Row(
                        modifier = Modifier.padding(start = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "%02d:%02d".format(seconds.value / 60, seconds.value % 60),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        Text(
                            " · ",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.outline,
                        )
                        Text(
                            statusText,
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CallSpeakerToggleChip(
                        speakerphone = speakerphone,
                        onToggle = onToggleSpeakerphone,
                    )
                    Button(
                        onClick = onHangUp,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        shape = RoundedCornerShape(15.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        modifier = Modifier.height(44.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_spark_hangup),
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text("挂断", fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            hint?.let {
                Text(
                    it,
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }

            val listState = rememberLazyListState()
            LaunchedEffect(turns.size, turns.lastOrNull()?.text?.length, turns.lastOrNull()?.streaming) {
                if (turns.isNotEmpty()) listState.animateScrollToItem(turns.lastIndex)
            }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(turns.size) { idx ->
                    val t = turns[idx]
                    val body = if (t.streaming && t.text.isBlank()) "…" else t.text
                    if (t.role == "user") {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.End,
                        ) {
                            t.speakerName?.takeIf { it.isNotBlank() }?.let { who ->
                                Text(
                                    "🎙️ $who",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(end = 6.dp, bottom = 2.dp),
                                )
                            }
                            Surface(
                                color = Color(0xFFD8EEF8),
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.wrapContentWidth(Alignment.End),
                            ) {
                                Text(body, fontSize = 22.sp, color = Color(0xFF0B3A55), modifier = Modifier.padding(16.dp))
                            }
                        }
                    } else {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth().wrapContentWidth(Alignment.Start),
                        ) {
                            Text(body, fontSize = 22.sp, modifier = Modifier.padding(16.dp))
                        }
                    }
                }
            }

            if (kidQuiz != null) {
                KidQuizCard(
                    quiz = kidQuiz,
                    onAnswer = onKidAnswer,
                    onHelp = onKidHelp,
                    onSpeakQuiz = onSpeakQuiz,
                )
            }

            if (photos.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(photos.size) { idx ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_spark_camera),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text("照片 ${idx + 1}", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                IconButton(onClick = { onRemovePhoto(idx) }, modifier = Modifier.size(32.dp)) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "移除照片",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showPhotoActions) {
                    Surface(
                        modifier = Modifier
                            .size(width = 62.dp, height = 64.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(onClick = onPickCamera),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_spark_camera),
                                contentDescription = "拍照",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(Modifier.height(2.dp))
                            Text("拍照", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        modifier = Modifier
                            .size(width = 62.dp, height = 64.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(onClick = onPickGallery),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_spark_gallery),
                                contentDescription = "相册",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(22.dp),
                            )
                            Spacer(Modifier.height(2.dp))
                            Text("相册", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                }
                Button(
                    onClick = onBargeIn,
                    enabled = kidQuiz == null &&
                        (state == DoubaoDuplexClient.State.SPEAKING || state == DoubaoDuplexClient.State.LISTENING),
                    modifier = Modifier.height(64.dp).weight(1f),
                    shape = RoundedCornerShape(22.dp),
                ) { Text("插话打断", fontSize = 19.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}

/**
 * 全应用共用的经典串行通话入口（ASR → LLM → TTS 三段各自独立选模型）。
 *
 * 配了云端 ASR（[HandsFreeUi.supported]）就统一为**豆包全双工同款界面与逻辑**：
 * 全程声控不按按钮——[HandsFreeCallSession] 在后台 VAD 断句、说完自动问、
 * 播报中开口即打断（「插话打断」按钮 = 手动兜底），文字稿复用全双工的气泡样式。
 * 没配 Key 的设备降级为按住说话旧界面（[VoiceCallOverlay]）。
 *
 * 通话期间自动切换到设置里配置的通话 TTS 引擎（`callTtsModel`）并暂停待机唤醒，挂断后恢复。
 */
@Composable
fun SerialCallOverlay(
    messages: List<SessionMessage>,
    streamState: ChatViewModel.StreamState?,
    sending: Boolean,
    attachments: List<ChatViewModel.PendingAttachment>,
    ttsSpeaking: Boolean,
    ttsUnavailable: String?,
    handsFree: HandsFreeUi?,
    holdModifier: Modifier,
    holdState: HoldTalkController.State?,
    listening: Boolean,
    recordTick: Int,
    onPickCamera: () -> Unit,
    onPickGallery: () -> Unit,
    onRemoveAttachment: (ChatViewModel.PendingAttachment) -> Unit,
    onHangUp: () -> Unit,
    showPhotoActions: Boolean = true,
    defaultSpeakerphone: Boolean = true,
    kidQuiz: KidQuizUi? = null,
    onKidAnswer: (String) -> Unit = {},
    onKidHelp: (() -> Unit)? = null,
    onSpeakQuiz: (() -> Unit)? = null,
    onCallActiveChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var speakerphone by remember(defaultSpeakerphone) { mutableStateOf(defaultSpeakerphone) }
    DisposableEffect(Unit) {
        TtsPlayer.stop()
        TtsPlayer.setCallMode(true, context, speakerphone)
        WakeHub.stopStandby()
        onCallActiveChange(true)
        onDispose {
            TtsPlayer.setCallMode(false)
            WakeHub.resumeStandby()
            onCallActiveChange(false)
        }
    }

    val hfSupported = handsFree != null && handsFree.supported
    var hfBrokenMsg by remember { mutableStateOf<String?>(null) }
    var speechPhase by remember { mutableStateOf(CallSpeechPhase.LISTENING) }
    // 「这句话没进对话」的短时提示（太弱/转写失败）：说完没反应是最像 bug 的体验，必须给反馈
    var hfNoticeMsg by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(hfNoticeMsg) {
        if (hfNoticeMsg != null) {
            delay(2_600)
            hfNoticeMsg = null
        }
    }
    val aecRevision by com.lvyoubao.app.data.duplex.AecManager.policyRevision.collectAsState()
    val aecPlan = remember(speakerphone, aecRevision) {
        com.lvyoubao.app.data.duplex.AecManager.currentPlan(
            context = context,
            speakerphone = speakerphone,
            isDuplex = false,
        )
    }
    LaunchedEffect(aecPlan) {
        TtsPlayer.refreshCallAudioRoute()
    }
    val effectiveBargeIn = if (aecPlan.allowSpeakerBargeIn) {
        (handsFree?.bargeInSensitivity ?: 0).coerceAtLeast(0)
    } else {
        0
    }
    // 免按引擎：整场挂在麦上（退出只认挂断），生命周期跟通话界面走
    DisposableEffect(handsFree?.asrKey, handsFree?.dialect, effectiveBargeIn, aecPlan.enableSoftwareAec) {
        hfBrokenMsg = null
        hfNoticeMsg = null
        speechPhase = CallSpeechPhase.LISTENING
        val session = if (hfSupported) {
            HandsFreeCallSession(
                context = context,
                scope = scope,
                asrKey = handsFree.asrKey,
                dialect = handsFree.dialect,
                bargeInSensitivity = effectiveBargeIn,
                enableSoftwareAec = aecPlan.enableSoftwareAec,
                judgeCompleteness = { text -> handsFree.onJudge(text) },
                onIdentifyAudio = handsFree.onIdentifyAudio,
                isQuizAnswerWindow = handsFree.isQuizAnswerWindow,
                asrModel = handsFree.asrModel,
                deepSeekKey = handsFree.deepSeekKey,
                listener = object : HandsFreeCallSession.Listener {
                    override fun onTranscript(text: String) {
                        hfNoticeMsg = null
                        handsFree.onTranscript(text)
                    }

                    override fun onInterrupt() {
                        handsFree.onInterrupt()
                    }

                    override fun onPhase(phase: CallSpeechPhase) {
                        speechPhase = phase
                    }

                    override fun onBroken(message: String) {
                        // 麦克风拿不回来这类硬故障：界面还能挂断，别静默装没事
                        hfBrokenMsg = message
                    }

                    override fun onNotice(message: String) {
                        // 用户那句话被丢了（太弱/转写失败）：告诉他重说，别让他对着空气等
                        hfNoticeMsg = message
                        handsFree.onNotice(message)
                    }
                },
            ).also { it.start() }
        } else {
            null
        }
        onDispose {
            session?.stop()
        }
    }

    if (hfSupported) {
        // ---------- 豆包全双工同款界面：顶栏状态 + 文字稿气泡 + 插话打断 ----------
        val startedAtMs = remember { System.currentTimeMillis() }
        val turns = remember(messages, sending, streamState?.answer?.length) {
            buildList {
                messages.forEach { m ->
                    add(
                        DuplexTurnUi(
                            role = m.role,
                            text = if (m.role == "user") m.text else callTranscriptText(m),
                            speakerName = if (m.role == "user") m.speakerName else null,
                        ),
                    )
                }
                if (sending) {
                    add(DuplexTurnUi("assistant", streamState?.answer.orEmpty(), streaming = true))
                }
            }
        }
        val duplexState = if (sending || ttsSpeaking) {
            DoubaoDuplexClient.State.SPEAKING
        } else {
            DoubaoDuplexClient.State.LISTENING
        }
        val speakerTag = handsFree?.activeSpeakerName?.takeIf { it.isNotBlank() }?.let { "🎙️ $it · " }.orEmpty()
        val serialStatus = speakerTag + when {
            sending -> "正在帮你想…"
            ttsSpeaking -> if (effectiveBargeIn > 0) "正在回答 · 可直接说话打断" else "正在回答…"
            speechPhase == CallSpeechPhase.HEARING -> "正在听你说…"
            speechPhase == CallSpeechPhase.RECOGNIZING -> "正在识别…"
            else -> "正在听你说"
        }
        DoubaoCallOverlay(
            state = duplexState,
            turns = turns,
            hint = ttsUnavailable ?: hfBrokenMsg ?: hfNoticeMsg,
            photos = attachments,
            onPickCamera = onPickCamera,
            onPickGallery = onPickGallery,
            onRemovePhoto = { idx -> attachments.getOrNull(idx)?.let(onRemoveAttachment) },
            onBargeIn = { handsFree?.onInterrupt() },
            onHangUp = onHangUp,
            showPhotoActions = showPhotoActions,
            startedAtMs = startedAtMs,
            speakerphone = speakerphone,
            onToggleSpeakerphone = {
                val next = !speakerphone
                speakerphone = next
                TtsPlayer.setCallSpeakerphone(context, next)
            },
            kidQuiz = kidQuiz,
            onKidAnswer = onKidAnswer,
            onKidHelp = onKidHelp,
            onSpeakQuiz = onSpeakQuiz,
            statusTextOverride = serialStatus,
        )
    } else {
        // ---------- 降级：没配云端 ASR，按住说话旧界面 ----------
        VoiceCallOverlay(
            messages = messages,
            streamState = streamState,
            sending = sending,
            attachments = attachments,
            listening = listening,
            recording = holdState?.recording,
            recordTick = recordTick,
            ttsSpeaking = ttsSpeaking,
            ttsUnavailable = ttsUnavailable,
            holdModifier = holdModifier,
            onPickCamera = onPickCamera,
            onPickGallery = onPickGallery,
            onRemoveAttachment = onRemoveAttachment,
            onHangUp = onHangUp,
            showPhotoActions = showPhotoActions,
            holdState = holdState,
            defaultSpeakerphone = defaultSpeakerphone,
            kidQuiz = kidQuiz,
            onKidAnswer = onKidAnswer,
            onKidHelp = onKidHelp,
            onSpeakQuiz = onSpeakQuiz,
        )
    }
}

/**
 * 按住说话降级版串行通话界面（没配云端 ASR Key 时由 [SerialCallOverlay] 挂载）：
 * 按住说话、松手就问，回答自动朗读。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoiceCallOverlay(
    messages: List<SessionMessage>,
    streamState: ChatViewModel.StreamState?,
    sending: Boolean,
    attachments: List<ChatViewModel.PendingAttachment>,
    listening: Boolean,
    recording: SpeechInput.Recording?,
    recordTick: Int,
    ttsSpeaking: Boolean,
    ttsUnavailable: String?,
    holdModifier: Modifier,
    onPickCamera: () -> Unit,
    onPickGallery: () -> Unit,
    onRemoveAttachment: (ChatViewModel.PendingAttachment) -> Unit,
    onHangUp: () -> Unit,
    showPhotoActions: Boolean = true,
    holdState: HoldTalkController.State? = null,
    defaultSpeakerphone: Boolean = true,
    kidQuiz: KidQuizUi? = null,
    onKidAnswer: (String) -> Unit = {},
    onKidHelp: (() -> Unit)? = null,
    onSpeakQuiz: (() -> Unit)? = null,
    statusTextOverride: String? = null,
) {
    val context = LocalContext.current
    var speakerphone by remember(defaultSpeakerphone) { mutableStateOf(defaultSpeakerphone) }

    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            seconds++
        }
    }
    val transcriptState = rememberLazyListState()
    LaunchedEffect(messages.size, sending, streamState?.answer?.length) {
        if (messages.isNotEmpty()) {
            val target = (messages.size - 1 + if (sending) 1 else 0).coerceAtLeast(0)
            runCatching { transcriptState.animateScrollToItem(target) }
        }
    }
    val isHoldPressing = holdState?.pressing == true || recording != null
    Box(Modifier.fillMaxSize()) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp),
                    ) {
                        Text("语音通话中", fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            formatCallDuration(seconds),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    CallSpeakerToggleChip(
                        speakerphone = speakerphone,
                        onToggle = {
                            val next = !speakerphone
                            speakerphone = next
                            TtsPlayer.setCallSpeakerphone(context, next)
                        },
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                Spacer(Modifier.height(10.dp))
                val status = when {
                    holdState?.cancelling == true -> "松手即可取消本次发言"
                    isHoldPressing -> "正在听你说…（${recordTick}s，说完松手）"
                    listening -> "正在记下来…"
                    sending -> "正在帮你想…"
                    ttsSpeaking -> "正在回答，想插话就按住说话"
                    else -> "按住下面的按钮说话"
                }
            Text(
                status,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            ttsUnavailable?.let {
                Spacer(Modifier.height(6.dp))
                Text(
                    it,
                    fontSize = 17.sp,
                    lineHeight = 24.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
            Spacer(Modifier.height(8.dp))

            LazyColumn(
                state = transcriptState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(messages) { message ->
                    SelectionContainer {
                        if (message.role == "user") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp, 4.dp, 16.dp, 16.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (message.imagePaths.isNotEmpty()) {
                                            SentImageThumbnails(paths = message.imagePaths, thumbSize = 96.dp)
                                        }
                                        if (message.text.isNotBlank()) {
                                            Text(
                                                (if (message.imagePaths.isEmpty() && message.hadImage) "🖼 " else "") + message.text,
                                                fontSize = 22.sp,
                                                lineHeight = 32.sp,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Surface(
                                shape = RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            ) {
                                Text(
                                    callTranscriptText(message),
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    fontSize = 22.sp,
                                    lineHeight = 32.sp,
                                )
                            }
                        }
                    }
                }
                if (sending) {
                    item {
                        SelectionContainer {
                            Surface(
                                shape = RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            ) {
                                Text(
                                    streamState?.answer?.takeIf { it.isNotBlank() }
                                        ?: streamState?.reasoning?.takeIf { it.isNotBlank() }?.let { "（思考中）" + it.takeLast(160) }
                                        ?: "正在帮你想…",
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    fontSize = 22.sp,
                                    lineHeight = 32.sp,
                                    color = if (streamState?.answer?.isNotBlank() == true) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }

            if (kidQuiz != null) {
                KidQuizCard(
                    quiz = kidQuiz,
                    onAnswer = onKidAnswer,
                    onHelp = onKidHelp,
                    onSpeakQuiz = onSpeakQuiz,
                )
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .shadow(elevation = 14.dp, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)),
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                tonalElevation = 3.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    if (attachments.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            attachments.forEach { a ->
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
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
                                        Text(a.name.take(14), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                        IconButton(
                                            onClick = { onRemoveAttachment(a) },
                                            modifier = Modifier.size(30.dp),
                                        ) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = "移除附件",
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (showPhotoActions) {
                            Surface(
                                modifier = Modifier
                                    .size(width = 60.dp, height = 72.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .clickable(onClick = onPickCamera),
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_spark_camera),
                                        contentDescription = "拍照",
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "拍照",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                            }
                            Surface(
                                modifier = Modifier
                                    .size(width = 60.dp, height = 72.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .clickable(onClick = onPickGallery),
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_spark_gallery),
                                        contentDescription = "相册",
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "相册",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                            }
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(72.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .background(
                                    if (isHoldPressing) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.primary,
                                )
                                .then(holdModifier),
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_spark_mic),
                                    contentDescription = null,
                                    tint = if (isHoldPressing) {
                                        MaterialTheme.colorScheme.onError
                                    } else {
                                        MaterialTheme.colorScheme.onPrimary
                                    },
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    when {
                                        holdState?.cancelling == true -> "松手取消"
                                        isHoldPressing -> "松手（${recordTick}s）"
                                        listening -> "正在记录…"
                                        else -> "按住说话"
                                    },
                                    fontSize = 19.sp,
                                    maxLines = 1,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isHoldPressing) {
                                        MaterialTheme.colorScheme.onError
                                    } else {
                                        MaterialTheme.colorScheme.onPrimary
                                    },
                                )
                            }
                        }
                        Button(
                            onClick = onHangUp,
                            modifier = Modifier.height(72.dp),
                            shape = RoundedCornerShape(20.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            contentPadding = PaddingValues(horizontal = 14.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_spark_hangup),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("挂断", fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                }
            }
        }
        }
        if (holdState != null) {
            HoldTalkFullScreenOverlay(state = holdState, releaseLabel = "发出去")
        }
    }
}

/** 通话顶栏操作组中的「免提 / 听筒」等高同圆角切换按钮（豆包全双工与经典串行通话共用） */
@Composable
private fun CallSpeakerToggleChip(
    speakerphone: Boolean,
    onToggle: () -> Unit,
) {
    val bg = if (speakerphone) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surface
    }
    val fg = if (speakerphone) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val borderColor = if (speakerphone) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.38f)
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)
    }
    Surface(
        modifier = Modifier
            .height(44.dp)
            .clip(RoundedCornerShape(15.dp))
            .clickable(onClick = onToggle),
        shape = RoundedCornerShape(15.dp),
        color = bg,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(
                    if (speakerphone) R.drawable.ic_lt_speaker else R.drawable.ic_spark_phone,
                ),
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = if (speakerphone) "免提" else "听筒",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = fg,
                maxLines = 1,
            )
        }
    }
}

private fun formatCallDuration(seconds: Int): String {
    val m = seconds / 60
    val s = seconds % 60
    return "%02d:%02d".format(Locale.CHINA, m, s)
}

/** 通话文字稿的全文：与朗读同一份内容（回答 + 要点 + 建议），只是换成编号换行排版 */
private fun callTranscriptText(message: SessionMessage): String = buildString {
    append(message.text)
    message.steps.forEachIndexed { i, s -> append("\n${i + 1}. $s") }
    message.action?.let { append("\n👉 $it") }
}
