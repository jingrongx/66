package com.lvyoubao.app.ui.map

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.MotionEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.AiSettings
import com.lvyoubao.app.data.ApiException
import com.lvyoubao.app.data.AmapClient
import com.lvyoubao.app.data.LocationContext
import com.lvyoubao.app.data.Gcj02
import com.lvyoubao.app.data.MapCardData
import com.lvyoubao.app.data.MapPoi
import com.lvyoubao.app.data.NavigationTracker
import com.lvyoubao.app.data.RouteMode
import com.lvyoubao.app.data.RoutePlan
import com.lvyoubao.app.data.observation.FatigueEngine
import com.lvyoubao.app.ui.common.TtsPlayer
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ROUTE_ARGB = android.graphics.Color.argb(240, 13, 115, 133)
private val ME_ARGB = android.graphics.Color.argb(255, 21, 101, 192)
private val DEST_ARGB = android.graphics.Color.argb(255, 230, 74, 46)
private val ORIGIN_ARGB = android.graphics.Color.argb(255, 117, 117, 117)
private val POI_ARGB = android.graphics.Color.argb(255, 255, 152, 0)

private val MODE_EMOJI = mapOf(RouteMode.WALK to "🚶", RouteMode.RIDE to "🚴", RouteMode.DRIVE to "🚗", RouteMode.BUS to "🚌")

/** 导航进度：离最近顶点下标 / 当前段 / 下一转弯 / 剩余距离 */
private data class NavState(
    val nearestIdx: Int,
    val currentStep: Int,
    val nextStep: Int,
    val nextStepDistM: Int,
    val remainM: Int,
)

/**
 * 会话内的地图卡：问「怎么走 / 在哪」时直接嵌在回答下方。
 * - 内嵌小图：双指缩放、拖动（已处理与会话列表的滑动冲突），一键全屏
 * - 全屏地图（点「全屏」/ 开始导航自动进入）：铺满整屏，右侧 缩放+/−、罗盘、我的位置，
 *   底部悬浮面板放方式切换/方案/指引/导航操作，像高德地图那样整屏操作
 * - 路线卡 + 地点卡 + 导航（跟图/语音播报可静音/偏航重规划/到达判定）+ 跳高德传目的地
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RouteMapCard(
    card: MapCardData,
    app: TravelApp,
    largeText: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by app.settingsRepository.settings.collectAsState(initial = AiSettings())

    // 仅在用户主动展开离线预览后才触发选图检查；不再进入对话就静默自动下载离线底图，
    // 避免对话流里卡片频繁空白或打扰流量
    var mapVersion by remember(card) { mutableStateOf(0) }
    var selection by remember(card) { mutableStateOf<MapSelection?>(null) }
    var showOfflinePreview by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(card, mapVersion, showOfflinePreview, expanded) {
        if (!showOfflinePreview && !expanded) return@LaunchedEffect
        selection = withContext(Dispatchers.IO) {
            pickMapSelection(
                context,
                listOf(card.fromLon to card.fromLat, card.toLon to card.toLat) +
                    card.points.map { p -> (p.getOrNull(0) ?: 0.0) to (p.getOrNull(1) ?: 0.0) },
            )
        }
    }
    val mapFiles = selection?.files.orEmpty()

    // 缺省就地补下载：哪个省在下/进度/失败原因；成功后 mapVersion+1 触发选图与底图重建。
    // 省文件存在但关键点探不到数据（残缺/只盖到邻省一角）时强制重下，正好治坏文件
    var quickDlProvince by remember(card) { mutableStateOf<String?>(null) }
    var quickDlPercent by remember(card) { mutableStateOf(0) }
    var quickDlError by remember(card) { mutableStateOf<String?>(null) }
    fun startQuickDownload(province: String) {
        if (quickDlProvince != null) return
        quickDlProvince = province
        quickDlError = null
        quickDlPercent = 0
        scope.launch {
            runCatching {
                val slug = MapRegions.slugOf(province)
                val fileExists = slug != null &&
                    java.io.File(java.io.File(context.filesDir, "maps"), "$slug.map").exists()
                MapQuickDownload.downloadProvince(context, province, settings.mapMirrorUrl, force = fileExists) { done, total ->
                    if (total > 0) quickDlPercent = ((done * 100) / total).toInt().coerceIn(0, 100)
                }
            }.onSuccess {
                quickDlProvince = null
                mapVersion++
            }.onFailure { e ->
                quickDlError = e.message ?: "下载失败，请检查网络"
                quickDlProvince = null
            }
        }
    }

    // 缺底图时不自动后台下载，由用户在展开离线预览后主动点「下载」补图
    var autoRedownloaded by remember(card) { mutableStateOf<Set<String>>(emptySet()) }

    // ---- 目的地（地点卡可换选）与路线方案 ----
    var dest by remember(card) { mutableStateOf(card.toLon to card.toLat) }   // (经度, 纬度)
    var selectedPoi by remember(card) { mutableStateOf<MapPoi?>(card.pois.firstOrNull()) }
    var plans by remember(card) { mutableStateOf<Map<RouteMode, List<RoutePlan>>>(emptyMap()) }
    // 卡片自带初始出行方式（跨城"回家"这类长距离生成时就是驾车），旧卡片没有该字段默认步行
    val cardMode = remember(card) { runCatching { RouteMode.valueOf(card.mode) }.getOrDefault(RouteMode.WALK) }
    var mode by remember(card) { mutableStateOf(cardMode) }
    var planIndex by remember(card) { mutableStateOf(0) }
    var loading by remember(card) { mutableStateOf(false) }
    var error by remember(card) { mutableStateOf<String?>(null) }

    var navigating by rememberSaveable { mutableStateOf(false) }
    var voiceOn by rememberSaveable { mutableStateOf(true) }
    var poisExpanded by remember { mutableStateOf(false) }       // 地点卡候选列表展开（默认只露 3 条）
    var panelFull by rememberSaveable { mutableStateOf(false) }  // 全屏底部面板展开（默认收起，不再占半屏）
    var showSteps by remember { mutableStateOf(false) }
    var lastAnnouncedStep by remember { mutableStateOf(-1) }
    var lastReplanAt by remember { mutableStateOf(0L) }
    var replanning by remember { mutableStateOf(false) }
    var panelHeightPx by remember { mutableStateOf(0) }
    var userDragging by remember { mutableStateOf(false) }

    val cardPlan = remember(card) {
        if (card.kind != "route" || card.points.size < 2) null
        else RoutePlan(
            mode = cardMode,
            distanceM = card.distanceM,
            durationMin = card.durationMin,
            points = card.points.map { p -> (p.getOrNull(0) ?: 0.0) to (p.getOrNull(1) ?: 0.0) },
            steps = card.steps,
        )
    }
    val currentPlan: RoutePlan? = plans[mode]?.getOrNull(planIndex)
        ?: cardPlan.takeIf { mode == cardMode && dest == (card.toLon to card.toLat) }

    val me by NavigationTracker.fix.collectAsState()

    // 地图视图与叠加层（内嵌/全屏共用一套状态，切换时地图重建会自动重画）
    var mapViewRef by remember { mutableStateOf<org.mapsforge.map.android.view.MapView?>(null) }
    var routeLayer by remember { mutableStateOf<org.mapsforge.map.layer.overlay.Polyline?>(null) }
    var routeCasingLayer by remember { mutableStateOf<org.mapsforge.map.layer.overlay.Polyline?>(null) }
    var originMarker by remember { mutableStateOf<org.mapsforge.map.layer.overlay.Marker?>(null) }
    var destMarker by remember { mutableStateOf<org.mapsforge.map.layer.overlay.Marker?>(null) }
    var meMarker by remember { mutableStateOf<org.mapsforge.map.layer.overlay.Marker?>(null) }
    var meAccuracyCircle by remember { mutableStateOf<org.mapsforge.map.layer.overlay.Circle?>(null) }
    var lastDrawKey by remember { mutableStateOf("") }
    var lastMeDrawn by remember { mutableStateOf<NavigationTracker.Fix?>(null) }
    var followZoomed by remember { mutableStateOf(false) }

    val big = largeText

    // ---- 路线查询 ----
    suspend fun resolveFrom(): Pair<Double, Double> {
        NavigationTracker.fix.value?.let { return it.lon to it.lat }
        // fresh：缓存过期就主动定位，起点别拿旧位置
        val place = LocationContext.fresh(context) ?: throw ApiException("没有位置信息，请授权定位")
        return place.lon to place.lat
    }

    fun fetchPlans(m: RouteMode, announce: Boolean = false) {
        if (loading) return
        loading = true
        error = null
        scope.launch {
            try {
                val from = runCatching { resolveFrom() }.getOrElse { e ->
                    error = e.message ?: "没有位置信息"
                    return@launch
                }
                val key = settings.amapKey
                if (key.isBlank()) throw ApiException("查路线需要高德 Key：请到「设置」里填写（lbs.amap.com 免费申请）")
                val list = withContext(Dispatchers.IO) {
                    AmapClient(key).routePlans(m, from.first, from.second, dest.first, dest.second)
                }
                if (list.isEmpty()) {
                    error = "没查到${m.label}路线，换一种出行方式试试"
                } else {
                    plans = plans + (m to list)
                    planIndex = 0
                    if (announce) {
                        val r = list[0]
                        TtsPlayer.speak(
                            context,
                            "${m.label}前往${AmapClient.cleanPlaceName(card.title)}，全程${MapCardData.distanceText(r.distanceM)}，${MapCardData.durationText(r.durationMin)}",
                        )
                    }
                }
            } catch (e: Exception) {
                error = e.message ?: "路线查询失败"
            } finally {
                loading = false
            }
        }
    }

    fun switchMode(m: RouteMode) {
        if (m == mode && plans[m] != null) return
        mode = m
        planIndex = 0
        if (plans[m] == null) fetchPlans(m)
    }

    /** 地点卡：选中一个候选点作为目的地，立即算路并展示路线 */
    fun selectPoi(poi: MapPoi) {
        selectedPoi = poi
        dest = poi.lon to poi.lat
        plans = emptyMap()
        planIndex = 0
        error = null
        fetchPlans(mode)
    }

    // 首次进入：卡片若无路线方案（如地点卡进入默认显示走路），自动触发查询当前选中方式路线
    LaunchedEffect(card, dest) {
        if (currentPlan == null && !loading && error == null) {
            fetchPlans(mode)
        }
    }

    fun replan(announce: Boolean) {
        if (replanning) return
        replanning = true
        scope.launch {
            try {
                val from = runCatching { resolveFrom() }.getOrNull() ?: return@launch
                val key = settings.amapKey
                if (key.isBlank()) return@launch
                val list = withContext(Dispatchers.IO) {
                    AmapClient(key).routePlans(mode, from.first, from.second, dest.first, dest.second)
                }
                if (list.isNotEmpty()) {
                    plans = plans + (mode to list)
                    planIndex = 0
                    if (announce) TtsPlayer.speak(context, "已按当前位置重新规划路线")
                }
            } catch (_: Exception) {
            } finally {
                replanning = false
            }
        }
    }

    // ---- 导航 ----
    fun startNavigation() {
        navigating = true
        followZoomed = false
        userDragging = false
        lastAnnouncedStep = -1
        NavigationTracker.start(context)
        expanded = true   // 导航直接进全屏，像高德一样整屏跟图
        fetchPlans(mode)
        val plan = currentPlan
        if (voiceOn && plan != null) {
            TtsPlayer.speak(
                context,
                "开始导航，全程${MapCardData.distanceText(plan.distanceM)}，${MapCardData.durationText(plan.durationMin)}。请留意语音提示",
            )
        }
    }

    fun stopNavigation(announceArrival: Boolean = false) {
        if (!navigating) return
        navigating = false
        followZoomed = false
        NavigationTracker.stop(context)
        if (announceArrival) {
            if (voiceOn) TtsPlayer.speak(context, "已到达目的地附近，导航结束")
        } else {
            TtsPlayer.stop()
        }
    }

    DisposableEffect(card) {
        onDispose { NavigationTracker.stop(context) }
    }

    // 导航进度计算
    val nav: NavState? = remember(me, currentPlan) {
        val m = me
        val plan = currentPlan
        if (m == null || plan == null || plan.points.isEmpty()) null
        else {
            val idx = NavigationTracker.nearestIndex(m.lat, m.lon, plan.points)
            var remain = FatigueEngine.haversine(
                m.lat, m.lon, plan.points[idx].second, plan.points[idx].first,
            ).toDouble()
            for (i in idx until plan.points.size - 1) {
                remain += FatigueEngine.haversine(
                    plan.points[i].second, plan.points[i].first,
                    plan.points[i + 1].second, plan.points[i + 1].first,
                ).toDouble()
            }
            var cur = -1
            plan.stepStarts.forEachIndexed { i, s -> if (s <= idx) cur = i }
            val next = plan.stepStarts.indexOfFirst { it > idx }
            val nextDist = if (next >= 0) {
                val p = plan.points[plan.stepStarts[next]]
                FatigueEngine.haversine(m.lat, m.lon, p.second, p.first).toInt()
            } else -1
            NavState(idx, cur, next, nextDist, remain.toInt())
        }
    }

    // 接近下一转弯 → 播报那条指引
    LaunchedEffect(nav?.nextStepDistM, navigating, voiceOn) {
        val plan = currentPlan ?: return@LaunchedEffect
        val n = nav ?: return@LaunchedEffect
        if (!navigating || !voiceOn) return@LaunchedEffect
        if (n.nextStep >= 0 && n.nextStepDistM in 1..45 && lastAnnouncedStep != n.nextStep) {
            lastAnnouncedStep = n.nextStep
            TtsPlayer.speak(context, "前方，" + (plan.steps.getOrNull(n.nextStep) ?: "继续前进"))
        }
    }

    // 偏航重规划：按出行方式智能自适应（驾车车速快响应更灵敏，步行适当宽容避免频繁晃动误报）
    LaunchedEffect(me) {
        val m = me ?: return@LaunchedEffect
        val plan = currentPlan ?: return@LaunchedEffect
        if (!navigating || plan.points.isEmpty()) return@LaunchedEffect
        val off = NavigationTracker.distanceToPolylineM(m.lat, m.lon, plan.points)
        val (thresholdM, cooldownMs) = when (mode) {
            RouteMode.DRIVE -> 45 to 10_000L
            RouteMode.RIDE -> 50 to 12_000L
            RouteMode.WALK -> 60 to 18_000L
            RouteMode.BUS -> 80 to 20_000L
        }
        if (off > thresholdM && System.currentTimeMillis() - lastReplanAt > cooldownMs) {
            lastReplanAt = System.currentTimeMillis()
            if (voiceOn) TtsPlayer.speak(context, "偏航了，正在重新规划路线")
            replan(announce = false)
        }
    }

    // 到达判定
    LaunchedEffect(nav?.remainM) {
        val n = nav ?: return@LaunchedEffect
        if (navigating && n.remainM in 0..40) stopNavigation(announceArrival = true)
    }

    // ---- 摘要文本（地点卡未查路线时显示选中点的距离，不显示"0 米"） ----
    val summaryText: String = run {
        val distM = currentPlan?.distanceM ?: selectedPoi?.distanceM ?: card.distanceM
        val durMin = currentPlan?.durationMin ?: card.durationMin
        buildString {
            append(MapCardData.distanceText(distM))
            if (durMin > 0) append(" · ").append(MapCardData.durationText(durMin))
        }
    }

    // ---- 地图视图（内嵌与全屏共用；重建时自动重画所有图层） ----
    @Composable
    fun CardMap(modifier: Modifier) {
        Box(modifier) {
            if (selection == null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(if (expanded) 0.dp else 14.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("底图检查中…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else if (mapFiles.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(20.dp)) {
                        Text("这一片还没下载离线地图", style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "点上方「下载」就地补图（摘要与跳高德不受影响）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                key(mapVersion) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(if (expanded) 0.dp else 14.dp))
                            // 手势锁只给会话列表里的内嵌小图：AndroidView 互操作层不把「已被消费」的
                            // 事件喂给地图 View，此前全屏也套同一把锁导致地图完全拖不动/缩不了。
                            // 全屏是独立 Dialog 没有列表竞争，直接放开——mapsforge 原生的单指拖动、
                            // 双指缩放、双击放大全部生效；内嵌小图用定向锁：横向拖动与双指捏合放行
                            // 给地图平移/缩放，纵向拖动消费掉保护会话列表不误滚
                            .then(
                                if (expanded) {
                                    Modifier
                                } else {
                                    Modifier.pointerInput(Unit) {
                                        awaitEachGesture {
                                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                            do {
                                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                                val drag = event.changes.firstOrNull()
                                                val horizontal = drag != null &&
                                                    kotlin.math.abs(drag.positionChange().x) >=
                                                    kotlin.math.abs(drag.positionChange().y)
                                                if (!horizontal && event.changes.size == 1) {
                                                    event.changes.forEach { it.consume() }
                                                }
                                            } while (event.changes.any { it.pressed })
                                        }
                                    }
                                },
                            ),
            factory = { ctx ->
                // place 卡是「目的地附近」，不拿 from 取景——from 可能是生成卡片那天的旧位置
                //（人在上海、卡还框着江西），整个视野被拖到千里外；route 卡才用起终点中点
                val useFrom = card.hasOrigin && card.kind == "route"
                val centerLat = if (useFrom) (card.fromLat + dest.second) / 2 else dest.second
                val centerLon = if (useFrom) (card.fromLon + dest.first) / 2 else dest.first
                buildOfflineMapViewMulti(ctx, mapFiles, centerLat, centerLon, 14.toByte())
                    .also { mv ->
                        mapViewRef = mv
                        lastDrawKey = ""      // 重建后强制重画图层
                        lastMeDrawn = null
                        // 手动看图时暂停自动跟图（事件已在 Compose 层锁给地图，这里不再需要防父容器拦截）
                        mv.setOnTouchListener { _, ev ->
                            if (ev.actionMasked == MotionEvent.ACTION_DOWN && navigating) {
                                userDragging = true
                            }
                            false   // 事件继续交给地图自己处理
                        }
                    }
            },
            onRelease = { mv ->
                runCatching { mv.destroyAll() }
                if (mapViewRef === mv) mapViewRef = null
                routeLayer = null; routeCasingLayer = null
                originMarker = null; destMarker = null; meMarker = null; meAccuracyCircle = null
                lastDrawKey = ""
            },
            update = { mv ->
                val plan = currentPlan
                val key = listOf(
                    mode.name, planIndex, plan?.distanceM ?: -1, plan?.points?.size ?: 0,
                    dest.first, dest.second, selectedPoi?.name.orEmpty(), navigating, expanded,
                ).joinToString("|")
                if (key != lastDrawKey) {
                    lastDrawKey = key
                    val layers = mv.layerManager.layers
                    removeLayer(layers, routeLayer)
                    removeLayer(layers, routeCasingLayer)
                    // 白边压底 + 主色在上：专业地图的路线描边画法，弱化底图干扰
                    routeCasingLayer = addPolyline(layers, plan?.points.orEmpty(), android.graphics.Color.WHITE, 22f)
                    routeLayer = addPolyline(layers, plan?.points.orEmpty(), ROUTE_ARGB, 12f)
                    removeLayer(layers, originMarker)
                    removeLayer(layers, destMarker)
                    val originPt = plan?.points?.firstOrNull() ?: (card.fromLon to card.fromLat)
                    // 若起点与当前定位点很近（< 50米），说明路线从当前位置出发，不画重复的灰色原点
                    val isOriginNearMe = me?.let { FatigueEngine.haversine(it.lat, it.lon, originPt.second, originPt.first) < 50 } ?: false
                    originMarker = if (card.hasOrigin && !isOriginNearMe) {
                        dotMarker(context, originPt.second, originPt.first, ORIGIN_ARGB, 12)
                            ?.also { layers.add(it) }
                    } else null
                    val destPt = plan?.points?.lastOrNull() ?: dest
                    destMarker = dotMarker(context, destPt.second, destPt.first, DEST_ARGB, 15)
                        ?.also { layers.add(it) }
                    if (card.kind == "place") {
                        card.pois.forEach { poi ->
                            val sel = poi == selectedPoi
                            dotMarker(context, poi.lat, poi.lon, if (sel) DEST_ARGB else POI_ARGB, if (sel) 15 else 11)
                                ?.also { layers.add(it) }
                        }
                    }
                    // 等布局完成后自动框住全程
                    mv.post {
                        val pts = plan?.points?.map { org.mapsforge.core.model.LatLong(it.second, it.first) }
                            ?: listOf(org.mapsforge.core.model.LatLong(dest.second, dest.first))
                        val all = if (card.hasOrigin && card.kind == "route") {
                            pts + org.mapsforge.core.model.LatLong(card.fromLat, card.fromLon)
                        } else pts
                        if (all.isNotEmpty()) {
                            val minLat = all.minOf { it.latitude }
                            val maxLat = all.maxOf { it.latitude }
                            val minLon = all.minOf { it.longitude }
                            val maxLon = all.maxOf { it.longitude }
                            // 几何外包矩形中心点（彻底解决 average() 在折线密集处使中心严重偏移的问题）
                            val geoCenterLat = (minLat + maxLat) / 2.0
                            val geoCenterLon = (minLon + maxLon) / 2.0

                            // 避让底部悬浮面板：扣除面板高度，保证路线完整展示在可视区域
                            val effectiveHeight = (mv.height - panelHeightPx).coerceAtLeast(100)
                            val zoom = fitZoomLevel(mv.width, effectiveHeight, all)

                            // 视场垂直偏移补偿：面板遮挡下半区，中心纬度适当下移（地图向上抬），路线居于屏幕上半部
                            val panelRatio = (panelHeightPx.toFloat() / mv.height.coerceAtLeast(1).toFloat()).coerceIn(0f, 0.45f)
                            val latSpan = maxLat - minLat
                            val adjustedCenterLat = geoCenterLat - (latSpan * panelRatio * 0.5)

                            mv.model.mapViewPosition.setCenter(
                                org.mapsforge.core.model.LatLong(adjustedCenterLat, geoCenterLon),
                            )
                            mv.model.mapViewPosition.setZoomLevel(zoom)
                        }
                    }
                }
                // 实时位置点 + 导航跟图
                val f = me
                if (f != null && f != lastMeDrawn) {
                    lastMeDrawn = f
                    val layers = mv.layerManager.layers
                    removeLayer(layers, meAccuracyCircle)
                    removeLayer(layers, meMarker)
                    // 精度圈垫在蓝点下面：误差多大一眼可见（专业地图标配）；0=未知不画
                    if (f.accuracyM > 0f) {
                        meAccuracyCircle = accuracyCircle(f.lat, f.lon, f.accuracyM)?.also { layers.add(it) }
                    }
                    // 导航中：朝向箭头（Google 步行导航样式，箭头指向运动方向）；平时蓝点
                    meMarker = if (navigating && plan != null && plan.points.size >= 2) {
                        val idx = NavigationTracker.nearestIndex(f.lat, f.lon, plan.points)
                        val segBearing = FatigueEngine.bearingDeg(
                            plan.points[idx].second, plan.points[idx].first,
                            plan.points[(idx + 1).coerceAtMost(plan.points.size - 1)].second,
                            plan.points[(idx + 1).coerceAtMost(plan.points.size - 1)].first,
                        )
                        val heading = if (f.speedMps >= 1f) f.bearingDeg else segBearing
                        arrowMarker(context, f.lat, f.lon, ME_ARGB, heading, 26)
                    } else {
                        dotMarker(context, f.lat, f.lon, ME_ARGB, 15)
                    }?.also { layers.add(it) }
                    if (navigating && !userDragging) {
                        // 平滑前视镜头：中心取"当前位置沿路线前方 ~60 米"，人落在屏幕下三分之一，
                        // 配合 animateTo 的补间动画，镜头像高德一样连续滑动而不是跳格子
                        val look = if (plan != null && plan.points.isNotEmpty()) {
                            lookaheadPoint(plan.points, NavigationTracker.nearestIndex(f.lat, f.lon, plan.points), 60.0)
                        } else null
                        mv.model.mapViewPosition.animateTo(
                            org.mapsforge.core.model.LatLong(
                                (look?.second ?: f.lat) * 0.7 + f.lat * 0.3,
                                (look?.first ?: f.lon) * 0.7 + f.lon * 0.3,
                            ),
                        )
                        if (!followZoomed) {
                            mv.model.mapViewPosition.setZoomLevel(17.toByte())
                            followZoomed = true
                        }
                    }
                }
            },
            )
            }
            }
            // 底图缺口提示条：盖在地图上方，自动补下载中显示进度（失败可手动重试）
            val sel = selection
            if (sel != null && sel.missingProvinces.isNotEmpty()) {
                MissingMapHint(
                    provinces = sel.missingProvinces,
                    downloading = quickDlProvince,
                    percent = quickDlPercent,
                    error = quickDlError,
                    onDownload = { startQuickDownload(sel.missingProvinces.first()) },                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 8.dp),
                )
            }
        }
    }

    // ---- 胶囊控制列（白胶囊 + 细分隔线 + 48dp 命中区）里的专业图标按钮 ----
    @Composable
    fun MapControlIcon(desc: String, onClick: () -> Unit, content: @Composable () -> Unit) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(48.dp)
                .semantics { contentDescription = desc }
                .clickable(onClick = onClick),
        ) {
            content()
        }
    }

    @Composable
    fun ControlDivider() {
        // 固定宽：在 wrap 宽度的胶囊里用 fillMaxWidth 会跟父级互相撑（实机撑成半屏大白卡）
        Box(
            Modifier
                .width(28.dp)
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        )
    }

    fun locateMe() {
        scope.launch {
            val f = NavigationTracker.fix.value
                ?: LocationContext.fresh(context)?.let { NavigationTracker.Fix(it.lat, it.lon) }
            if (f != null) {
                userDragging = false   // 点"我的位置"恢复自动跟图
                NavigationTracker.start(context)
                mapViewRef?.let { mv ->
                    mv.model.mapViewPosition.setCenter(org.mapsforge.core.model.LatLong(f.lat, f.lon))
                    mv.model.mapViewPosition.setZoomLevel(16.toByte())
                }
            }
        }
    }

    // ---- 信息面板（标题/方式/方案/指引/操作），内嵌与全屏共用 ----
    // compact=true（全屏默认收起态）：只留标题/摘要/方式/错误/操作，
    // 候选点列表、方案切换、分步指引这些"长内容"展开后才出现——不再一进全屏就占半屏
    // onOpenInAmap 非空（内嵌态）时整面板可点直达高德（route=路线规划 / place=周边搜索）——
    // 「看+去」分工：面板内子按钮各自消费点击不冒泡，空白处点击即走
    @Composable
    fun InfoPanel(modifier: Modifier, compact: Boolean = false, onOpenInAmap: (() -> Unit)? = null) {
        Column(
            modifier.then(
                if (onOpenInAmap != null) Modifier.clickable { onOpenInAmap() } else Modifier,
            ),
        ) {
            // 导航横幅（全屏时顶部另有精简横幅，这里导航中只显示操作行）
            if (!(expanded && navigating && nav != null)) {
                if (navigating && nav != null) {
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                            val headline = when {
                                nav.remainM in 0..40 -> "马上就到目的地"
                                nav.currentStep >= 0 && currentPlan != null ->
                                    currentPlan.steps.getOrNull(nav.currentStep) ?: "沿当前道路前进"
                                else -> "沿路线前进"
                            }
                            Text(
                                headline,
                                fontSize = if (big) 24.sp else 17.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val speedText = me?.takeIf { it.speedMps >= 0.5f }?.let {
                                " · 时速 ${(it.speedMps * 3.6).toInt()} 公里"
                            } ?: ""
                            Text(
                                "剩余 ${MapCardData.distanceText(nav.remainM)}" + (if (nav.nextStepDistM > 0) " · ${nav.nextStepDistM} 米后转弯" else "") + speedText,
                                fontSize = if (big) 19.sp else 13.sp,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }

            // 标题 + 摘要（+ 去高德提示：内嵌态整面板可点直达，导航中不提示）
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (card.kind == "place") "「${AmapClient.cleanPlaceName(card.title)}」附近" else AmapClient.cleanPlaceName(card.title),
                    style = if (big) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${MODE_EMOJI[mode] ?: ""} $summaryText",
                    style = if (big) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
                if (onOpenInAmap != null && !navigating) {
                    Text(
                        "去高德 ›",
                        fontSize = if (big) 17.sp else 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }

            // 地点卡候选点列表：默认最多露 3 条，多则折叠（此前一进全屏就被整列占半屏且收不起来）
            if (card.kind == "place" && card.pois.isNotEmpty() && !compact) {
                Spacer(Modifier.height(6.dp))
                val shownPois = if (poisExpanded) card.pois else card.pois.take(3)
                shownPois.forEach { poi ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { selectPoi(poi) }
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                poi.name,
                                fontSize = if (big) 20.sp else 15.sp,
                                fontWeight = if (poi == selectedPoi) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (poi.address.isNotBlank()) {
                                Text(
                                    poi.address,
                                    fontSize = if (big) 16.sp else 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "约 ${MapCardData.distanceText(poi.distanceM)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        TextButton(onClick = {
                            selectedPoi = poi
                            dest = poi.lon to poi.lat
                            openInAmapApp(context, card, mode, poi.lon to poi.lat, poi.name)
                        }) {
                            Text("高德导航", fontSize = if (big) 17.sp else 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                if (card.pois.size > 3) {
                    TextButton(onClick = { poisExpanded = !poisExpanded }) {
                        Text(
                            if (poisExpanded) "收起候选列表" else "展开全部 ${card.pois.size} 个候选点（已显示 ${shownPois.size} 个）",
                            fontSize = if (big) 18.sp else 14.sp,
                        )
                    }
                }
            }

            // 出行方式：专业地图的胶囊样式（选中=主色填充+白字加粗），FlowRow 挤不下自动换行
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                RouteMode.entries.forEach { m ->
                    val selected = mode == m
                    Surface(
                        onClick = { switchMode(m) },
                        shape = RoundedCornerShape(50),
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.dp,
                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        ),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .heightIn(min = if (big) 44.dp else 38.dp)
                                .padding(horizontal = 13.dp, vertical = 6.dp),
                        ) {
                            Text(
                                "${MODE_EMOJI[m]} ${m.label}",
                                fontSize = if (big) 17.sp else 14.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
                if (loading) {
                    Spacer(Modifier.width(6.dp))
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }

            // 多方案切换：横向方案卡（标签 + 时长 + 距离），收起态也显示——
            // 这是选路的依据，学高德「距离短 7分钟 2.4公里」那种卡片。
            // 只有一个方案也显示（专业地图始终给一张「智能路线」卡，用户知道当前走的是哪条）
            val planList = plans[mode]
            if (planList != null && planList.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                ) {
                    planList.forEachIndexed { i, p ->
                        val selected = i == planIndex
                        Surface(
                            onClick = { planIndex = i },
                            shape = RoundedCornerShape(12.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                        ) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                                Text(
                                    p.tag.ifBlank { "方案${i + 1}" },
                                    fontSize = if (big) 15.sp else 11.sp,
                                    color = if (selected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    MapCardData.durationText(p.durationMin),
                                    fontSize = if (big) 20.sp else 16.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    MapCardData.distanceText(p.distanceM),
                                    fontSize = if (big) 15.sp else 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 分步指引
            val steps = currentPlan?.steps.orEmpty()
            if (!compact && steps.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = { showSteps = !showSteps }) {
                    Text(if (showSteps) "收起分步指引" else "查看分步指引（${steps.size} 步）", fontSize = if (big) 18.sp else 14.sp)
                }
                if (showSteps) {
                    steps.forEachIndexed { index, step ->
                        Row(Modifier.padding(vertical = 2.dp)) {
                            Text(
                                "${index + 1}. ",
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold,
                                fontSize = if (big) 20.sp else 15.sp,
                            )
                            Text(step, fontSize = if (big) 20.sp else 15.sp, lineHeight = if (big) 30.sp else 22.sp)
                        }
                    }
                }
            }

            error?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall)
            }

            // 操作区：默认将「高德地图导航」作为最醒目的主按钮，一键直达专业导航；
            // 自研离线预览与简图导航退居次选，按需展开
            Spacer(Modifier.height(10.dp))
            if (!navigating) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (card.kind == "place" && selectedPoi == null) {
                                openAroundInAmap(context, card.title, card.fromLon to card.fromLat)
                            } else {
                                openInAmapApp(context, card, mode, dest, selectedPoi?.name)
                            }
                        },
                        // 主按钮统一 48dp（大字模式 56dp），方便行进中单手按到
                        modifier = Modifier.weight(1f).height(if (big) 56.dp else 48.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text(
                            if (card.kind == "place" && selectedPoi == null) "打开高德看周边" else "高德地图导航",
                            fontSize = if (big) 20.sp else 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                    if (!expanded) {
                        OutlinedButton(
                            onClick = { showOfflinePreview = !showOfflinePreview },
                            modifier = Modifier.height(if (big) 56.dp else 48.dp),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text(
                                if (showOfflinePreview) "收起地图" else "离线预览",
                                fontSize = if (big) 18.sp else 14.sp,
                                maxLines = 1,
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = { startNavigation() },
                            enabled = currentPlan != null || card.kind == "place",
                            modifier = Modifier.height(if (big) 56.dp else 48.dp),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text("本机简图", fontSize = if (big) 18.sp else 14.sp, maxLines = 1)
                        }
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (voiceOn) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        onClick = { voiceOn = !voiceOn },
                    ) {
                        Text(
                            if (voiceOn) "🔊 播报中" else "🔇 已静音",
                            fontSize = if (big) 20.sp else 15.sp,
                            // 高度与同排 48dp 按钮对齐（大字模式 56dp），不再靠 padding 拼出 38dp 矮按钮
                            modifier = Modifier
                                .heightIn(min = if (big) 56.dp else 48.dp)
                                .padding(horizontal = 14.dp)
                                .wrapContentHeight(Alignment.CenterVertically),
                        )
                    }
                    OutlinedButton(
                        onClick = { replan(announce = voiceOn) },
                        modifier = Modifier.height(if (big) 56.dp else 48.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("重新规划", fontSize = if (big) 20.sp else 15.sp) }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = { stopNavigation() },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.height(if (big) 56.dp else 48.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("退出导航", fontSize = if (big) 20.sp else 15.sp) }
                }
            }
        }
    }

    // ---- 内嵌卡片（默认展示专业简洁的高德导航卡；仅用户点「离线预览」才渲染 mapsforge 地图） ----
    if (!expanded) Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.padding(top = 10.dp),
    ) {
        Column(Modifier.padding(12.dp)) {
            if (showOfflinePreview) {
                Box {
                    CardMap(
                        Modifier
                            .fillMaxWidth()
                            .height(if (big) 240.dp else 200.dp),
                    )
                    if (mapFiles.isNotEmpty()) {
                        // 右下角：全屏 + 我的位置，纵向排开互不遮挡
                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = MaterialTheme.colorScheme.primary,
                                shadowElevation = 2.dp,
                            ) {
                                Text(
                                    "⛶ 全屏",
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clickable { expanded = true }
                                        .padding(horizontal = 14.dp, vertical = 9.dp),
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = MaterialTheme.colorScheme.surface,
                                shadowElevation = 2.dp,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .clickable { locateMe() }
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Icon(
                                        Icons.Default.LocationOn,
                                        contentDescription = "回到我的位置",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(2.dp))
                                    Text("我的位置", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            // 默认主操作就是高德地图导航，方便单手直接按到
            InfoPanel(
                Modifier.fillMaxWidth(),
                onOpenInAmap = {
                    if (card.kind == "place") openAroundInAmap(context, card.title, card.fromLon to card.fromLat)
                    else openInAmapApp(context, card, mode, dest, selectedPoi?.name)
                },
            )
        }
    }

    // ---- 全屏地图（像高德一样整屏操作） ----
    if (expanded) {
        val azimuth by CompassSensor.azimuth
        // 全屏 Dialog 是独立 window，部分系统 insets 派发不给力（实机三键导航栏盖住面板底行，
        // 「开始导航/高德地图」只露上半）——在 activity 侧读一次导航栏高度，Dialog 内手动垫
        val navBarBottomDp = with(LocalDensity.current) {
            WindowInsets.navigationBars.getBottom(this).toDp()
        }
        DisposableEffect(Unit) {
            CompassSensor.start(context)
            onDispose { CompassSensor.stop(context) }
        }
        androidx.activity.compose.BackHandler { expanded = false }
        Dialog(
            onDismissRequest = { expanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize()) {
                    CardMap(Modifier.fillMaxSize())

                    // 顶部：返回 + 导航横幅
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .safeDrawingPadding()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
                            Box(Modifier.clickable { expanded = false }.padding(10.dp)) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "退出全屏",
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        if (navigating && nav != null) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.95f),
                                modifier = Modifier.weight(1f),
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                                    val headline = when {
                                        nav.remainM in 0..40 -> "马上就到目的地"
                                        nav.currentStep >= 0 && currentPlan != null ->
                                            currentPlan.steps.getOrNull(nav.currentStep) ?: "沿当前道路前进"
                                        else -> "沿路线前进"
                                    }
                                    Text(
                                        headline,
                                        // 与内嵌导航横幅同规格（17/13，大字模式 24/19），同一信息两处一个口径
                                        fontSize = if (big) 24.sp else 17.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "剩余 ${MapCardData.distanceText(nav.remainM)}" + (if (nav.nextStepDistM > 0) " · ${nav.nextStepDistM} 米后转弯" else ""),
                                        fontSize = if (big) 19.sp else 13.sp,
                                    )
                                }
                            }
                        }
                    }

                    // 右侧竖排控制列：放大 / 缩小 / 罗盘 / 我的位置
                    // 专业地图的样式：四个控制收进一个白色胶囊（圆角 26dp），控制之间细线分隔，
                    // 不再是四颗散落的圆球；胶囊整体仍避让底部面板（上移面板高的一半）
                    Surface(
                        shape = RoundedCornerShape(26.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                        shadowElevation = 4.dp,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 12.dp)
                            .graphicsLayer { translationY = -panelHeightPx / 2f },
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            MapControlIcon("放大地图", onClick = {
                                val mv = mapViewRef
                                if (mv != null) mv.model.mapViewPosition.zoomIn()
                            }) {
                                Canvas(Modifier.size(18.dp)) {
                                    val stroke = 2.4.dp.toPx()
                                    val color = Color(0xFF1E293B)
                                    drawLine(color, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), strokeWidth = stroke, cap = StrokeCap.Round)
                                    drawLine(color, Offset(size.width / 2f, 0f), Offset(size.width / 2f, size.height), strokeWidth = stroke, cap = StrokeCap.Round)
                                }
                            }
                            ControlDivider()
                            MapControlIcon("缩小地图", onClick = {
                                val mv = mapViewRef
                                if (mv != null) mv.model.mapViewPosition.zoomOut()
                            }) {
                                Canvas(Modifier.size(18.dp)) {
                                    val stroke = 2.4.dp.toPx()
                                    val color = Color(0xFF1E293B)
                                    drawLine(color, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), strokeWidth = stroke, cap = StrokeCap.Round)
                                }
                            }
                            ControlDivider()
                            // 专业罗盘指北针（红白双色菱形指针 + 刻度环，告别粗糙纯黑正三角形）
                            MapControlIcon("罗盘指北", onClick = {
                                val plan = currentPlan
                                if (plan != null && plan.points.isNotEmpty()) {
                                    mapViewRef?.post {
                                        val all = plan.points.map { org.mapsforge.core.model.LatLong(it.second, it.first) }
                                        val minLat = all.minOf { it.latitude }
                                        val maxLat = all.maxOf { it.latitude }
                                        val minLon = all.minOf { it.longitude }
                                        val maxLon = all.maxOf { it.longitude }
                                        mapViewRef?.model?.mapViewPosition?.setCenter(
                                            org.mapsforge.core.model.LatLong((minLat + maxLat) / 2.0, (minLon + maxLon) / 2.0),
                                        )
                                    }
                                }
                            }) {
                                Box(
                                    Modifier.size(24.dp).graphicsLayer { rotationZ = azimuth },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Canvas(Modifier.fillMaxSize()) {
                                        val w = size.width
                                        val h = size.height
                                        val cx = w / 2f
                                        val cy = h / 2f
                                        // 罗盘刻度外环
                                        drawCircle(Color(0xFFCBD5E1), radius = w * 0.46f, style = Stroke(width = 1.2.dp.toPx()))
                                        // 北指针（鲜红菱形尖端）
                                        val northPath = Path().apply {
                                            moveTo(cx, h * 0.08f)
                                            lineTo(cx + w * 0.18f, cy)
                                            lineTo(cx - w * 0.18f, cy)
                                            close()
                                        }
                                        drawPath(northPath, Color(0xFFDC2626))
                                        // 南指针（银灰菱形尖端）
                                        val southPath = Path().apply {
                                            moveTo(cx, h * 0.92f)
                                            lineTo(cx + w * 0.18f, cy)
                                            lineTo(cx - w * 0.18f, cy)
                                            close()
                                        }
                                        drawPath(southPath, Color(0xFF94A3B8))
                                        // 轴心
                                        drawCircle(Color.White, radius = w * 0.11f)
                                        drawCircle(Color(0xFF334155), radius = w * 0.055f)
                                    }
                                }
                            }
                            ControlDivider()
                            // 专业我的位置瞄准图标（圆形刻度 + 中心原点 + 四向准星）
                            MapControlIcon("回到我的位置", onClick = {
                                locateMe()
                            }) {
                                Canvas(Modifier.size(20.dp)) {
                                    val w = size.width
                                    val h = size.height
                                    val cx = w / 2f
                                    val cy = h / 2f
                                    val color = Color(0xFF0D7385)
                                    val stroke = 1.8.dp.toPx()
                                    // 准星外环
                                    drawCircle(color, radius = w * 0.35f, style = Stroke(width = stroke))
                                    // 中心实心圆点
                                    drawCircle(color, radius = w * 0.16f)
                                    // 四向十字准星刻度线
                                    val tickLen = w * 0.18f
                                    drawLine(color, Offset(cx, 0f), Offset(cx, tickLen), strokeWidth = stroke, cap = StrokeCap.Round)
                                    drawLine(color, Offset(cx, h - tickLen), Offset(cx, h), strokeWidth = stroke, cap = StrokeCap.Round)
                                    drawLine(color, Offset(0f, cy), Offset(tickLen, cy), strokeWidth = stroke, cap = StrokeCap.Round)
                                    drawLine(color, Offset(w - tickLen, cy), Offset(w, cy), strokeWidth = stroke, cap = StrokeCap.Round)
                                }
                            }
                        }
                    }

                    // 底部悬浮面板（高度变化实时回传给控制列做避让）
                    // 默认收起：只留标题/摘要/方式/操作，点「展开面板」才显示候选点与分步指引；
                    // 底部垫上 activity 侧读到的导航栏高度——三键虚拟导航不再盖住「开始导航/高德地图」
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                        shadowElevation = 8.dp,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .onSizeChanged { panelHeightPx = it.height },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = if (panelFull) (if (big) 470.dp else 380.dp) else Dp.Unspecified)
                                .verticalScroll(rememberScrollState())
                                .padding(bottom = navBarBottomDp)
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            // 面板头部：拖拽把手 + 展开/收起提示，整行可点（专业地图底部面板的标配样式）
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { panelFull = !panelFull }
                                    .padding(bottom = 4.dp),
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(3.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    modifier = Modifier.size(width = 52.dp, height = 5.dp),
                                ) {}
                                Text(
                                    if (panelFull) "收起面板" else "展开候选点 / 分步指引",
                                    fontSize = if (big) 15.sp else 12.sp,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                            InfoPanel(Modifier.fillMaxWidth(), compact = !panelFull)
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            }
        }
    }
}

/** 从折线第 idx 个点起，沿路线往前走 distM 米后的坐标（导航前视取景用） */
private fun lookaheadPoint(points: List<Pair<Double, Double>>, idx: Int, distM: Double): Pair<Double, Double>? {
    if (idx < 0 || idx >= points.size) return points.lastOrNull()
    var remain = distM
    var cur = points[idx]
    for (i in idx until points.size - 1) {
        val a = points[i]
        val b = points[i + 1]
        val seg = FatigueEngine.haversine(a.second, a.first, b.second, b.first).toDouble()
        if (remain <= seg) {
            val f = if (seg > 0) remain / seg else 1.0
            return (a.first + (b.first - a.first) * f) to (a.second + (b.second - a.second) * f)
        }
        remain -= seg
        cur = b
    }
    return cur
}

/** 设备朝向（0°=北，顺时针），罗盘徽章用；地图库本身不支持底图旋转，这里只做指示 */
private object CompassSensor {
    private val _azimuth = mutableFloatStateOf(0f)
    val azimuth: State<Float> get() = _azimuth

    private var listener: SensorEventListener? = null

    fun start(context: Context) {
        if (listener != null) return
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val sensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ORIENTATION)
            ?: return
        val l = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val deg = when (event.sensor.type) {
                    Sensor.TYPE_ROTATION_VECTOR -> {
                        val r = FloatArray(9)
                        SensorManager.getRotationMatrixFromVector(r, event.values)
                        val o = FloatArray(3)
                        SensorManager.getOrientation(r, o)
                        Math.toDegrees(o[0].toDouble()).toFloat()
                    }
                    else -> event.values[0]
                }
                _azimuth.value = ((deg % 360f) + 360f) % 360f
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        listener = l
        runCatching { sm.registerListener(l, sensor, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop(context: Context) {
        listener?.let { l ->
            (context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.unregisterListener(l)
        }
        listener = null
    }
}

/**
 * 把目的地传给高德：三级尝试，任一成功即返回。
 * 1) amapuri://route/plan（新版深链，参数直达规划页，目的地已填好）
 * 2) androidamap://route（官方 URI API，老版高德）
 * 3) uri.amap.com 网页导航链接（没装高德时开网页；callnative=1 装了高德会自动拉起）
 * 「看+去」分工：行动一律交给高德（交通方式/限行限速/实时路况都是高德本职）。
 * 目的地坐标缺失（历史卡片/数据不全）时退纯关键词版：深链只带 dname，高德自行搜索填充，
 * 网页兜底退搜索页。目的地名过一遍 cleanPlaceName：历史会话的卡片标题可能是整句话
 * （"大会岭有什么特色"），原样传给高德会填满目的地输入框；地点卡选中的候选点优先用它的正式名称。
 */
private fun openInAmapApp(
    context: android.content.Context,
    card: MapCardData,
    mode: RouteMode,
    dest: Pair<Double, Double>?,
    destName: String? = null,
) {
    val t = when (mode) {
        RouteMode.DRIVE -> "0"
        RouteMode.WALK -> "1"
        RouteMode.BUS -> "2"
        RouteMode.RIDE -> "3"
    }
    val enc = { s: String -> runCatching { java.net.URLEncoder.encode(s, "UTF-8") }.getOrDefault(s) }
    val dname = enc(AmapClient.cleanPlaceName(destName ?: card.title.ifBlank { "目的地" }))
    val hasDest = dest != null && (dest.first != 0.0 || dest.second != 0.0)
    // App 内坐标统一是 WGS-84（离线底图/GPS），高德 App 要 GCJ-02（dev=0）
    val g = dest?.takeIf { hasDest }?.let { Gcj02.fromWgs(it.second, it.first) }
    val deepLinks = if (g != null) listOf(
        "amapuri://route/plan?sourceApplication=lvyoubao&dlat=${g.first}&dlon=${g.second}&dname=$dname&dev=0&m=0&t=$t",
        "androidamap://route?sourceApplication=lvyoubao&lat=${g.first}&lon=${g.second}&dname=$dname&dev=0&m=0&t=$t&sname=${enc("我的位置")}",
    ) else listOf(
        "amapuri://route/plan?sourceApplication=lvyoubao&dname=$dname&dev=0&m=0&t=$t",
        "androidamap://route?sourceApplication=lvyoubao&dname=$dname&dev=0&m=0&t=$t&sname=${enc("我的位置")}",
    )
    for (link in deepLinks) {
        if (runCatching {
                context.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
        ) {
            return
        }
    }
    val web = if (g != null) {
        val webMode = when (mode) {
            RouteMode.DRIVE -> "car"
            RouteMode.RIDE -> "ride"
            RouteMode.BUS -> "bus"
            RouteMode.WALK -> "walk"
        }
        "https://uri.amap.com/navigation?to=${g.second},${g.first},$dname&mode=$webMode&policy=1&src=lvyoubao&coordinate=gaode&callnative=1"
    } else {
        "https://uri.amap.com/search?keyword=$dname&src=lvyoubao&callnative=1"
    }
    runCatching {
        context.startActivity(
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(web))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure {
        android.widget.Toast.makeText(context, "没有找到高德地图，网页版也打不开", android.widget.Toast.LENGTH_SHORT).show()
    }
}

/**
 * 周边搜索交给高德：arroundpoi 深链直达高德的周边列表（筛选/排序/地图浏览是高德本职）。
 * 失败退 uri.amap.com 网页搜索页，再失败 toast。中心坐标缺失时省略 lat/lon，高德用自身定位补中心。
 */
private fun openAroundInAmap(
    context: android.content.Context,
    keyword: String,
    centerLonLat: Pair<Double, Double>?,
) {
    val enc = { s: String -> runCatching { java.net.URLEncoder.encode(s, "UTF-8") }.getOrDefault(s) }
    val kw = enc(AmapClient.cleanPlaceName(keyword).ifBlank { "周边" })
    val g = centerLonLat
        ?.takeIf { it.first != 0.0 || it.second != 0.0 }
        // App 内坐标统一 WGS-84，高德要 GCJ-02（dev=0）
        ?.let { Gcj02.fromWgs(it.second, it.first) }
    val deepLinks = buildList {
        if (g != null) add("androidamap://arroundpoi?sourceApplication=lvyoubao&keywords=$kw&lat=${g.first}&lon=${g.second}&dev=0")
        add("androidamap://arroundpoi?sourceApplication=lvyoubao&keywords=$kw&dev=0")
    }
    for (link in deepLinks) {
        if (runCatching {
                context.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.isSuccess
        ) {
            return
        }
    }
    runCatching {
        context.startActivity(
            android.content.Intent(
                android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse("https://uri.amap.com/search?keyword=$kw&src=lvyoubao&callnative=1"),
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure {
        android.widget.Toast.makeText(context, "没有找到高德地图，网页版也打不开", android.widget.Toast.LENGTH_SHORT).show()
    }
}

/** 底图缺口提示条：哪省没下载 + 一键补下载（下载中显示进度，失败显示原因可重试） */
@Composable
private fun MissingMapHint(
    provinces: List<String>,
    downloading: String?,
    percent: Int,
    error: String?,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
        tonalElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val label = when {
                downloading != null -> "「$downloading」地图下载中 $percent%"
                error != null -> "$error，点「下载」重试"
                else -> "「${provinces.first()}」这一片没有离线底图，显示空白"
            }
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Button(
                onClick = onDownload,
                enabled = downloading == null,
                modifier = Modifier.height(32.dp),
            ) {
                Text(if (downloading != null) "下载中…" else "下载", fontSize = 13.sp)
            }
        }
    }
}
