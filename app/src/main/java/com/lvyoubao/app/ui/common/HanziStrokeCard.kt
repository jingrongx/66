package com.lvyoubao.app.ui.common

import android.graphics.Paint
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lvyoubao.app.data.HanziCardData
import com.lvyoubao.app.data.HanziGlyph
import com.lvyoubao.app.data.HanziStroke
import com.lvyoubao.app.data.HanziStrokes
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * 笔顺动画卡：问「X 字怎么写」时挂在回答下方，一个格子一次一笔把字写出来。
 *
 * 多字时顶部有字切换（每个字独立播放）；笔尖进度、当前笔画名、整字笔画列表同步高亮，
 * 语音播报稿由 [HanziStrokes.narration] 逐笔生成（在消息层持久化，点「朗读」可重播）。
 */
@Composable
fun HanziStrokeCard(
    card: HanziCardData,
    largeText: Boolean = false,
    mini: Boolean = false,
    /** 是否自动播报（只有最新一条回答为 true；老消息滚回来不自动出声，点重播才念） */
    autoPlayVoice: Boolean = false,
) {
    val context = LocalContext.current
    var glyphs by remember(card.chars) { mutableStateOf<List<HanziGlyph>>(emptyList()) }
    var loading by remember(card.chars) { mutableStateOf(true) }
    var selected by rememberSaveable(card.chars) { mutableStateOf(0) }
    // 用户点过字签/重播后，即使老消息也要出声
    var voiceRequest by remember { mutableIntStateOf(0) }

    LaunchedEffect(card.chars) {
        loading = true
        glyphs = HanziStrokes.loadMany(context, card.chars)
        if (selected >= glyphs.size) selected = 0
        loading = false
    }

    val scheme = MaterialTheme.colorScheme
    val titleSize = if (largeText) 20.sp else 15.sp
    val bodySize = if (largeText) 17.sp else 13.sp
    val chipSize = if (largeText) 15.sp else 12.sp
    // 机器人 308×240px（约 411×320dp）这类小屏：卡片必须收着长，否则一张卡顶满整屏
    val config = LocalConfiguration.current
    // 只有「小屏/横屏矮窗口」才收成 compact；普通手机竖屏即使宽度 <480dp 也要用完整卡（FlowRow 换行）
    val compact = mini || config.screenHeightDp < 420
    val canvasMax = when {
        mini -> minOf(
            config.screenWidthDp - 40,
            (config.screenHeightDp * 0.42f).toInt(),
        ).coerceAtLeast(96).dp
        compact -> minOf(
            config.screenWidthDp - 56,
            (config.screenHeightDp * 0.52f).toInt(),
        ).coerceAtLeast(96).dp
        largeText -> 360.dp
        else -> 280.dp
    }
    val outerPadding = when {
        mini -> 8.dp
        compact -> 10.dp
        largeText -> 18.dp
        else -> 14.dp
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(if (largeText) 20.dp else 16.dp),
        color = scheme.surfaceVariant.copy(alpha = 0.45f),
        border = androidx.compose.foundation.BorderStroke(1.dp, scheme.outline.copy(alpha = 0.25f)),
    ) {
        Column(Modifier.padding(outerPadding)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "笔顺动画",
                    fontSize = titleSize,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface,
                )
                Spacer(Modifier.weight(1f))
                if (!loading && glyphs.isNotEmpty()) {
                    Text(
                        "共 ${glyphs[selected.coerceIn(0, glyphs.size - 1)].strokes.size} 画",
                        fontSize = bodySize,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            if (loading) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(if (largeText) 160.dp else 120.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.width(28.dp).aspectRatio(1f))
                }
                return@Column
            }
            if (glyphs.isEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("这个字的笔顺数据暂时没有", fontSize = bodySize, color = scheme.onSurfaceVariant)
                return@Column
            }

            // 多字：顶部字签切换，每个字独立重播
            if (glyphs.size > 1) {
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    glyphs.forEachIndexed { idx, g ->
                        val active = idx == selected
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) scheme.primary.copy(alpha = 0.16f) else Color.Transparent,
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (active) scheme.primary.copy(alpha = 0.5f) else scheme.outline.copy(alpha = 0.25f),
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    selected = idx
                                    voiceRequest++
                                },
                        ) {
                            Text(
                                "${g.char} · ${g.strokes.size}画",
                                fontSize = chipSize,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                color = if (active) scheme.primary else scheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }

            val glyph = glyphs[selected.coerceIn(0, glyphs.size - 1)]
            StrokeWritingView(
                glyph = glyph,
                largeText = largeText,
                compact = compact,
                showChips = !mini,
                canvasMax = canvasMax,
                bodySize = bodySize,
                chipSize = chipSize,
                autoPlayVoice = autoPlayVoice || voiceRequest > 0,
            )

            if (card.unsupported.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "“${card.unsupported.joinToString("")}”的笔顺数据暂时没有",
                    fontSize = bodySize,
                    color = scheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StrokeWritingView(
    glyph: HanziGlyph,
    largeText: Boolean,
    compact: Boolean,
    showChips: Boolean,
    canvasMax: androidx.compose.ui.unit.Dp,
    bodySize: androidx.compose.ui.unit.TextUnit,
    chipSize: androidx.compose.ui.unit.TextUnit,
    autoPlayVoice: Boolean,
) {
    val scheme = MaterialTheme.colorScheme
    val ink = scheme.onSurface
    val ghost = scheme.onSurface.copy(alpha = 0.12f)
    val grid = scheme.outline.copy(alpha = 0.25f)
    val accent = scheme.primary
    val context = LocalContext.current

    val paths = remember(glyph) {
        glyph.strokes.map { s ->
            runCatching { PathParser().parsePathString(s.path).toPath() }.getOrNull()
        }
    }
    val bounds = remember(glyph) { glyphBounds(glyph) }

    var replay by remember(glyph) { mutableIntStateOf(0) }
    var current by remember(glyph) { mutableIntStateOf(0) }
    var progress by remember(glyph) { mutableFloatStateOf(0f) }
    var finished by remember(glyph) { mutableStateOf(false) }
    var preparing by remember(glyph) { mutableStateOf(false) }
    var voiceOn by remember(glyph) { mutableStateOf(autoPlayVoice) }

    // 消息底部「朗读」走 TtsPlayer 时让出声道，别和逐笔语音叠在一起
    val ttsState by TtsPlayer.state.collectAsState()
    LaunchedEffect(ttsState) {
        if (ttsState is TtsPlayer.State.Speaking || ttsState is TtsPlayer.State.Loading) {
            HanziVoice.stop()
        }
    }

    LaunchedEffect(glyph, replay) {
        finished = false
        current = 0
        progress = 0f
        var token = 0
        try {
            val wantVoice = voiceOn
            var clips: Map<String, File> = emptyMap()
            var durations: Map<String, Long> = emptyMap()
            if (wantVoice) {
                preparing = true
                val intro = HanziStrokes.charIntro(glyph)
                val texts = listOf(intro) + glyph.strokes.map { it.name }
                clips = HanziVoice.prepare(context, texts)
                durations = clips.mapValues { HanziVoice.durationMs(it.value) }
                token = HanziVoice.newSession()
                preparing = false
            }

            if (!wantVoice || clips.isEmpty()) {
                // 没有逐笔音频（离线 / 首选系统 TTS / 合成超时）：退回整段朗读，动画按固定节拍
                if (wantVoice) {
                    TtsPlayer.speak(context, HanziStrokes.narration(listOf(glyph)))
                }
                for (i in glyph.strokes.indices) {
                    current = i
                    progress = 0f
                    animate(0f, 1f, animationSpec = tween(780, easing = LinearEasing)) { v, _ ->
                        progress = v
                    }
                    delay(180)
                }
                finished = true
                return@LaunchedEffect
            }

            // 先念「某字共几画」，再逐笔：画到哪一笔，念哪一笔的名字
            clips[HanziStrokes.charIntro(glyph)]?.let { intro ->
                HanziVoice.play(token, intro)
                delay(100)
            }
            for (i in glyph.strokes.indices) {
                current = i
                progress = 0f
                val stroke = glyph.strokes[i]
                val clip = clips[stroke.name]
                val voiceMs = durations[stroke.name] ?: 0L
                // 单笔时长跟着这句笔画名的音频走：名字念完，这一笔也正好写完
                val drawMs = max(650L, voiceMs + 80L).toInt()
                coroutineScope {
                    if (clip != null) launch { HanziVoice.play(token, clip) }
                    animate(0f, 1f, animationSpec = tween(drawMs, easing = LinearEasing)) { v, _ ->
                        progress = v
                    }
                }
                delay(if (voiceMs > 0) 100 else 180)
            }
            finished = true
        } finally {
            preparing = false
            if (token != 0) HanziVoice.release(token)
        }
    }

    Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // 显式算正方形边长：aspectRatio + fillMaxWidth 在横屏/大字号下可能被父约束改成长方形，
        // 田字格和字就会错位。这里直接用 min(可用宽, 上限) 定死两边。
        val side = minOf(maxWidth, canvasMax)
        Canvas(Modifier.size(side)) {
            // 田字格
            val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 8f))
            drawRect(color = grid, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.2f))
            drawLine(grid, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1f, pathEffect = dash)
            drawLine(grid, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1f, pathEffect = dash)
            drawLine(grid, Offset(0f, 0f), Offset(size.width, size.height), 1f, pathEffect = dash)
            drawLine(grid, Offset(size.width, 0f), Offset(0f, size.height), 1f, pathEffect = dash)

            val gw = max(1f, bounds[2] - bounds[0])
            val gh = max(1f, bounds[3] - bounds[1])
            val scale = min(size.width, size.height) * 0.86f / max(gw, gh)
            val offX = (size.width - gw * scale) / 2f
            val offY = (size.height - gh * scale) / 2f

            withTransform({
                translate(offX, offY)
                // 关键：Compose 的 scale 默认绕画布中心缩放，必须显式指定原点，
                // 否则整字会被推到右下角、跑出田字格
                scale(scale, -scale, pivot = Offset.Zero)
                translate(-bounds[0], -bounds[3]) // bounds[3] = 原始坐标的最大 y（y 向上）
            }) {
                paths.forEachIndexed { i, path ->
                    if (path == null) return@forEachIndexed
                    when {
                        i < current || finished -> drawPath(path, ink)
                        i == current -> {
                            val mask = buildRevealMask(glyph.strokes[i], progress)
                            if (mask != null) {
                                clipPath(mask) { drawPath(path, ink) }
                            }
                        }
                        else -> drawPath(path, ghost)
                    }
                }
            }
        }
    }

    // 当前进度 + 重播
    Row(
        Modifier.fillMaxWidth().padding(top = if (compact) 4.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            when {
                preparing -> "正在准备语音…"
                finished -> "写完了 · 共 ${glyph.strokes.size} 画"
                else -> "第 ${current + 1} 笔 · ${glyph.strokes.getOrNull(current)?.name.orEmpty()}"
            },
            fontSize = bodySize,
            fontWeight = FontWeight.SemiBold,
            color = accent,
            modifier = Modifier.weight(1f),
        )
        if (compact) {
            // 小屏不用 TextButton：48dp 的最小触达高度会把整张卡撑高
            Text(
                if (finished) "再看" else "重播",
                fontSize = chipSize,
                fontWeight = FontWeight.Bold,
                color = accent,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        voiceOn = true
                        replay++
                    }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        } else {
            TextButton(onClick = {
                voiceOn = true
                replay++
            }) {
                Text(if (finished) "再看一遍" else "重播", fontSize = bodySize)
            }
        }
    }

    // 笔画清单：已写的实色、未写的淡色，当前笔高亮。
    // 小屏用单行横滑（17 画的字也不会把卡片顶成三行）。
    val chips: @Composable () -> Unit = {
        glyph.strokes.forEachIndexed { i, s ->
            val active = i == current && !finished
            val done = i < current || finished
            StrokeNameChip(
                label = "${i + 1} ${s.name}",
                active = active,
                done = done,
                chipSize = chipSize,
                accent = accent,
                scheme = scheme,
            )
        }
    }
    if (showChips) {
        if (compact) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) { chips() }
        } else {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) { chips() }
        }
    }
}

@Composable
private fun StrokeNameChip(
    label: String,
    active: Boolean,
    done: Boolean,
    chipSize: androidx.compose.ui.unit.TextUnit,
    accent: Color,
    scheme: androidx.compose.material3.ColorScheme,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = when {
            active -> accent.copy(alpha = 0.18f)
            done -> scheme.surface
            else -> Color.Transparent
        },
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (active) accent.copy(alpha = 0.5f) else scheme.outline.copy(alpha = 0.2f),
        ),
    ) {
        Text(
            label,
            fontSize = chipSize,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
            color = when {
                active -> accent
                done -> scheme.onSurface
                else -> scheme.onSurfaceVariant.copy(alpha = 0.7f)
            },
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

/** 字形包围盒：用中线点算（轮廓比中线略宽，外面留了 7% 余量） */
private fun glyphBounds(glyph: HanziGlyph): FloatArray {
    var minX = Float.MAX_VALUE
    var minY = Float.MAX_VALUE
    var maxX = -Float.MAX_VALUE
    var maxY = -Float.MAX_VALUE
    glyph.strokes.forEach { s ->
        var i = 0
        while (i + 1 < s.median.size) {
            val x = s.median[i]
            val y = s.median[i + 1]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            i += 2
        }
    }
    if (minX > maxX) return floatArrayOf(0f, 0f, 1024f, 1024f)
    return floatArrayOf(minX, minY, maxX, maxY)
}

/**
 * 按中线进度造「已写到哪」的裁剪蒙版：中线折线按累计长度截断，
 * 再用 STROKE 画笔扩成有面积的带子（宽度覆盖单笔轮廓），clipPath 只露出写到的部分。
 */
private fun buildRevealMask(stroke: HanziStroke, progress: Float): Path? {
    val pts = stroke.median
    if (pts.size < 2) return null
    val p = progress.coerceIn(0f, 1f)
    if (p <= 0.001f) return null

    val total = buildList {
        var i = 0
        while (i + 3 < pts.size) {
            add(kotlin.math.hypot(pts[i + 2] - pts[i], pts[i + 3] - pts[i + 1]))
            i += 2
        }
    }.sum()
    if (total <= 0.01f) return null
    val target = total * p

    val src = android.graphics.Path()
    src.moveTo(pts[0], pts[1])
    var acc = 0f
    var i = 0
    while (i + 3 < pts.size) {
        val x0 = pts[i]
        val y0 = pts[i + 1]
        val x1 = pts[i + 2]
        val y1 = pts[i + 3]
        val len = kotlin.math.hypot(x1 - x0, y1 - y0)
        if (len <= 0.01f) {
            i += 2
            continue
        }
        if (acc + len <= target) {
            src.lineTo(x1, y1)
            acc += len
        } else {
            val t = ((target - acc) / len).coerceIn(0f, 1f)
            src.lineTo(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t)
            break
        }
        i += 2
    }

    val paint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 170f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    val dst = android.graphics.Path()
    paint.getFillPath(src, dst)
    return dst.asComposePath()
}
