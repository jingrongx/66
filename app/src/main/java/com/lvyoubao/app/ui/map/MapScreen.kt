package com.lvyoubao.app.ui.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.LocationContext
import com.lvyoubao.app.data.MapSyncMapInfo
import com.lvyoubao.app.data.NavigationTracker
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ME_ARGB = android.graphics.Color.argb(255, 21, 101, 192)

/** 字节数可读化：进度卡显示 已下载/总量 用 */
private fun fmtSize(bytes: Long): String = when {
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1048576f)
    bytes >= 1L shl 10 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

/** 里程可读化 */
private fun fmtDist(meters: Float): String = when {
    meters >= 1000f -> String.format(java.util.Locale.CHINA, "%.2f 公里", meters / 1000f)
    else -> "${meters.toInt()} 米"
}

/** 快捷打开高德地图搜索/导航 */
private fun openAmapSearchOrNav(context: android.content.Context, keyword: String) {
    val enc = { s: String -> runCatching { java.net.URLEncoder.encode(s, "UTF-8") }.getOrDefault(s) }
    val kw = enc(keyword.trim().ifBlank { "景点" })
    val links = listOf(
        "amapuri://route/plan?sourceApplication=lvyoubao&dname=$kw&dev=0&m=0&t=1",
        "androidamap://poi?sourceApplication=lvyoubao&keywords=$kw&dev=0",
        "https://uri.amap.com/search?keyword=$kw&src=lvyoubao&callnative=1",
    )
    for (link in links) {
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
    android.widget.Toast.makeText(context, "未找到高德地图且无法打开网页版", android.widget.Toast.LENGTH_SHORT).show()
}

/** 分享 GPX 文件 */
private fun shareGpxFile(context: android.content.Context, file: File) {
    runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "application/gpx+xml"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(android.content.Intent.createChooser(intent, "分享 GPX 轨迹"))
    }.onFailure {
        android.widget.Toast.makeText(context, "分享失败：${it.message}", android.widget.Toast.LENGTH_SHORT).show()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MapScreen(onClose: () -> Unit, app: TravelApp) {
    val vm: MapViewModel = viewModel(
        factory = remember { viewModelFactory { initializer { MapViewModel(app.applicationContext, app.settingsRepository, app.trackStore) } } },
    )
    val state by vm.ui.collectAsState()
    val me by NavigationTracker.fix.collectAsState()
    val context = LocalContext.current

    // 地图页可见期间订阅定位：给「我的位置」和实时位置点供数；离开页面时停掉地图同步服务
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            NavigationTracker.stop(context)
            vm.stopSyncServer()
        }
    }
    val scope = rememberCoroutineScope()
    var selectedMap by remember { mutableStateOf<File?>(null) }
    var destination by remember { mutableStateOf("") }
    var customUrl by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf("view") }

    val gpxLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    vm.importGpx(stream)
                }
            }
        }
    }

    BackHandler { onClose() }

    // 选中地图：默认选「当前位置所在的省」；不在任何已下载省里就退回文件名最后一张。
    // 此前一律取最后一张（按文件名排序恰好常是浙江），人在上海打开页面看到的却是浙江底图
    androidx.compose.runtime.LaunchedEffect(state.maps) {
        suspend fun defaultMap(): File? {
            val here = withContext(Dispatchers.IO) {
                if (LocationContext.hasPermission(context)) LocationContext.current(context) else null
            } ?: return state.maps.lastOrNull()
            return state.maps.lastOrNull { m ->
                runCatching {
                    org.mapsforge.map.reader.MapFile(m).mapFileInfo.boundingBox.contains(here.lat, here.lon)
                }.getOrDefault(false)
            } ?: state.maps.lastOrNull()
        }
        if (selectedMap == null) selectedMap = defaultMap()
        if (selectedMap != null && state.maps.none { it.path == selectedMap?.path }) {
            selectedMap = defaultMap()
        }
        if (state.maps.isEmpty()) tab = "download"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Default.ArrowBack, contentDescription = "返回")
            }
            Spacer(Modifier.width(4.dp))
            Text("离线地图", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))

        // 页内切换：地图 / 足迹 / 下载 / 同步（单行清爽排布，不再挤占地图高度）
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(selected = tab == "view", onClick = { tab = "view" }, label = { Text("地图") })
            FilterChip(
                selected = tab == "tracks",
                onClick = { tab = "tracks"; vm.refreshTrack() },
                label = { Text(if (state.trackDays.isEmpty()) "足迹" else "足迹 (${state.trackDays.size}天)") },
            )
            FilterChip(selected = tab == "download", onClick = { tab = "download" }, label = { Text("下载底图") })
            FilterChip(selected = tab == "sync", onClick = { tab = "sync" }, label = { Text("设备同步") })
        }
        Spacer(Modifier.height(6.dp))

        // 已下载省份：只在「地图」页签用单行横向滚动展示，避免多省时把地图压没
        if (tab == "view" && state.maps.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state.maps.forEach { map ->
                    val hasUpdate = state.updatesAvailable.contains(map.name.removeSuffix(".map"))
                    FilterChip(
                        selected = selectedMap?.path == map.path,
                        onClick = { selectedMap = map },
                        label = { Text(MapRegions.displayName(map.name) + if (hasUpdate) " ·新版" else "") },
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
        }

        // 下载进度
        state.downloading?.let { region ->
            ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("正在下载 ${MapRegions.displayName(region)}（省流量建议 Wi-Fi）", style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { vm.cancelDownload() }) { Text("取消") }
                    }
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { state.progress / 100f },
                        modifier = Modifier.fillMaxWidth().height(6.dp),
                    )
                    if (state.totalBytes > 0) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            buildString {
                                append("${fmtSize(state.progressBytes)} / ${fmtSize(state.totalBytes)}")
                                append(" · ${state.speedKbs} KB/s")
                                if (state.speedKbs > 0) {
                                    val remainSec = (state.totalBytes - state.progressBytes) / (state.speedKbs * 1024)
                                    append(" · 剩余约 ")
                                    append(if (remainSec >= 90) "${(remainSec + 59) / 60} 分钟" else "${remainSec.coerceAtLeast(1)} 秒")
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        if (tab == "tracks") {
            // ---------- 多日轨迹与足迹热力图管理 ----------
            val timeFmt = remember { java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick = { gpxLauncher.launch(arrayOf("*/*")) }) { Text("导入 GPX 路书") }
                TextButton(
                    onClick = { vm.exportTrackGpx(context, null)?.let { shareGpxFile(context, it) } },
                    enabled = state.trackDays.isNotEmpty(),
                ) { Text("导出全部") }
                Spacer(Modifier.weight(1f))
                if (state.selectedTrackDay != null) {
                    TextButton(onClick = { vm.selectTrackDay(null); tab = "view" }) { Text("显示全部") }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("地图叠加：", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FilterChip(
                    selected = state.trackDisplayMode == "line",
                    onClick = { vm.setTrackDisplayMode("line") },
                    label = { Text("轨迹线") },
                )
                FilterChip(
                    selected = state.trackDisplayMode == "heatmap",
                    onClick = { vm.setTrackDisplayMode("heatmap") },
                    label = { Text("热力图") },
                )
                FilterChip(
                    selected = state.trackDisplayMode == "hidden",
                    onClick = { vm.setTrackDisplayMode("hidden") },
                    label = { Text("隐藏") },
                )
            }
            Spacer(Modifier.height(8.dp))
            if (state.trackDays.isEmpty()) {
                ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("暂无轨迹记录", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "开启被动感知定位记录后，每天真实的移动轨迹会自动按日期归档在这里，支持切换轨迹线 / 热力图、单日导出 GPX 与删除。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.trackDays, key = { it.dayKey }) { day ->
                        val isSelected = state.selectedTrackDay == day.dayKey
                        ElevatedCard(
                            Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        day.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        fmtDist(day.distanceMeters),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "${day.pointCount} 个记录点 · ${timeFmt.format(java.util.Date(day.startTs))} ~ ${timeFmt.format(java.util.Date(day.endTs))}" +
                                        if (isSelected) " · 当前查看中" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(4.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = {
                                        vm.selectTrackDay(day.dayKey)
                                        vm.setTrackDisplayMode("line")
                                        tab = "view"
                                    }) { Text("看轨迹") }
                                    TextButton(onClick = {
                                        vm.selectTrackDay(day.dayKey)
                                        vm.setTrackDisplayMode("heatmap")
                                        tab = "view"
                                    }) { Text("热力图") }
                                    TextButton(onClick = {
                                        vm.exportTrackGpx(context, day.dayKey)?.let { shareGpxFile(context, it) }
                                    }) { Text("导出") }
                                    Spacer(Modifier.weight(1f))
                                    TextButton(onClick = { vm.deleteTrackDay(day.dayKey) }) {
                                        Text("删除", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else if (tab == "sync") {
            // ---------- 设备间同步：局域网/热点直连，扫码或手动配对，互相同步离线地图 ----------
            var showSyncScanner by remember { mutableStateOf(false) }
            var manualDialog by remember { mutableStateOf(false) }
            var manualHost by remember { mutableStateOf("") }
            var manualPort by remember { mutableStateOf("") }
            var manualToken by remember { mutableStateOf("") }

            Text(
                "两台设备连同一个 Wi-Fi（或一方开热点、另一方连上热点），即可互相同步离线地图；数据新的覆盖旧的，完全离线可用。鸿蒙设备同样支持。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text("我的设备：${state.myDeviceName.ifBlank { "（点「出示二维码」自动生成）" }}", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.startSyncServer() }, enabled = state.syncServerQr == null) { Text("出示二维码") }
                TextButton(onClick = { vm.stopSyncServer() }, enabled = state.syncServerQr != null) { Text("停止出示") }
            }
            state.syncServerQr?.let { qr ->
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    com.lvyoubao.app.ui.sync.QrCodeImage(qr)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "对端点「扫码连接」扫这个码（也可手动填下面三项）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        state.syncServerHint ?: "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { showSyncScanner = true }, enabled = !state.syncBusy) { Text("扫码连接") }
                TextButton(onClick = { manualDialog = true }, enabled = !state.syncBusy) { Text("手动连接") }
            }
            state.syncPeerName?.let { peer ->
                Spacer(Modifier.height(8.dp))
                Text("对端：$peer", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val localDates = state.maps.associate { it.name to it.lastModified() }
                    val peerDates = state.syncPeerMaps.associate { it.file to it.date }
                    val names = (localDates.keys + peerDates.keys).sorted()
                    items(names) { name ->
                        val ld = localDates[name] ?: 0L
                        val pd = peerDates[name] ?: 0L
                        val dir = when {
                            ld == 0L -> "← 从对端接收（本地没有）"
                            pd == 0L -> "→ 发送给对端（对端没有）"
                            ld > pd + 60_000 -> "→ 本地较新，发过去"
                            pd > ld + 60_000 -> "← 对端较新，收过来"
                            else -> "＝ 两边一致"
                        }
                        val fmt: (Long) -> String = { ms ->
                            if (ms <= 0L) "无"
                            else java.text.SimpleDateFormat("MM-dd", java.util.Locale.CHINA).format(java.util.Date(ms))
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.Checkbox(
                                checked = state.syncSelected.contains(name),
                                onCheckedChange = { vm.toggleSyncSelected(name) },
                                enabled = dir != "＝ 两边一致" && !state.syncBusy,
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    MapRegions.displayName(name),
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "$dir · 本地 ${fmt(ld)} / 对端 ${fmt(pd)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Button(
                    onClick = { vm.runMapSync() },
                    enabled = state.syncSelected.isNotEmpty() && !state.syncBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.syncBusy) "同步中…" else "开始同步（已选 ${state.syncSelected.size} 个）")
                }
                state.syncLog?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
            if (showSyncScanner) {
                com.lvyoubao.app.ui.sync.QrScanScreen(
                    onResult = { content ->
                        showSyncScanner = false
                        vm.connectFromQr(content)
                    },
                    onClose = { showSyncScanner = false },
                )
            }
            if (manualDialog) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { manualDialog = false },
                    title = { Text("手动连接") },
                    text = {
                        // 三个输入框在小屏上会顶出弹窗边界（308×240 这台只剩 ~190dp 可用），
                        // 弹窗内容默认不滚动，加窗口高度约束后仍要显式给滚动
                        Column(
                            Modifier
                                .heightIn(max = 170.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "三项都印在对方「出示二维码」界面下方",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedTextField(
                                value = manualHost,
                                onValueChange = { manualHost = it.trim() },
                                label = { Text("IP 地址") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                            )
                            OutlinedTextField(
                                value = manualPort,
                                onValueChange = { manualPort = it.trim() },
                                label = { Text("端口") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                            )
                            OutlinedTextField(
                                value = manualToken,
                                onValueChange = { manualToken = it.trim() },
                                label = { Text("口令") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                            )
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                manualDialog = false
                                vm.connectPeer(manualHost, manualPort.toIntOrNull() ?: 0, manualToken)
                            },
                        ) { Text("连接") }
                    },
                    dismissButton = {
                        TextButton(onClick = { manualDialog = false }) { Text("取消") }
                    },
                )
            }
        } else if (tab == "download" || selectedMap?.exists() != true) {
            // 下载管理
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "下载所在省份的离线地图（约 50–200MB，一次下载永久离线）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                // 地图数据有时效性（OSM 定期更新）：手动触发一次全量检查
                TextButton(onClick = { vm.refreshRemoteList(force = true) }, enabled = !state.loadingRemote) {
                    Text(if (state.loadingRemote) "检查中…" else "检查更新")
                }
            }
            // 镜像源加速（可选）：官方源在德国，把 .map 自托管到 OSS/NAS 等国内可达处后，下载快一个数量级
            var showMirrorEdit by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (state.mirrorUrl.isBlank()) "镜像源加速（可选）：自托管 .map 文件，下载快一个数量级"
                    else "镜像源：$state.mirrorUrl",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = { showMirrorEdit = !showMirrorEdit }) {
                    Text(if (showMirrorEdit) "收起" else if (state.mirrorUrl.isBlank()) "设置" else "修改")
                }
            }
            if (showMirrorEdit) {
                var mirrorDraft by remember(showMirrorEdit) { mutableStateOf(state.mirrorUrl) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = mirrorDraft,
                        onValueChange = { mirrorDraft = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("镜像前缀，如 https://xxx/…/china（末尾省区名.map）") },
                        shape = RoundedCornerShape(14.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    AssistChip(
                        onClick = {
                            vm.setMirror(mirrorDraft)
                            showMirrorEdit = false
                        },
                        label = { Text("保存") },
                    )
                }
                Spacer(Modifier.height(4.dp))
            }
            if (state.updatesAvailable.isNotEmpty()) {
                Text(
                    "有 ${state.updatesAvailable.size} 个已下载省区的底图出了新版，下面点「更新」即可（多段并行下载，中断会续传）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
                Spacer(Modifier.height(4.dp))
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = customUrl,
                    onValueChange = { customUrl = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("或粘贴自定义 .map 链接") },
                    shape = RoundedCornerShape(14.dp),
                )
                Spacer(Modifier.width(8.dp))
                AssistChip(
                    onClick = { if (customUrl.isNotBlank()) vm.download(customUrl.trim()) },
                    label = { Text("下载") },
                )
            }
            Spacer(Modifier.height(8.dp))
            if (state.loadingRemote) {
                Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator(Modifier.size(22.dp))
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(state.remoteList) { region ->
                        val hasUpdate = state.updatesAvailable.contains(region)
                        val hasLocal = state.maps.any { it.name == "$region.map" }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    MapRegions.displayName(region),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (hasUpdate) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                state.remoteDates[region]?.let { date ->
                                    Text(
                                        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                                            .format(java.util.Date(date)) + " 数据" + if (hasUpdate) " · 有新版" else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (hasUpdate) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            AssistChip(
                                onClick = { vm.download(region) },
                                label = {
                                    Text(
                                        when {
                                            hasUpdate -> "更新"
                                            hasLocal -> "重下"
                                            else -> "下载"
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
            }
        } else {
            val map = selectedMap!!
            // 先在 IO 线程校验地图文件：损坏文件（下载中断遗留）不进渲染层，给出明确指引而不是崩溃
            var fileBroken by remember(map.absolutePath) { mutableStateOf<Boolean?>(null) }
            LaunchedEffect(map.absolutePath) {
                fileBroken = withContext(Dispatchers.IO) {
                    runCatching { org.mapsforge.map.reader.MapFile(map).close() }.isFailure
                }
            }
            when (fileBroken) {
                null -> {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) { CircularProgressIndicator(Modifier.size(28.dp)) }
                }
                true -> {
                    ElevatedCard(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                "这个地图文件打不开（多半是下载中断损坏了）。",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Spacer(Modifier.height(8.dp))
                            Row {
                                TextButton(onClick = { vm.deleteMap(map) }) { Text("删除后重新下载") }
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                }
                else -> {
                    // 底图 = 全部已下载地图的叠加；省份 chips 只负责把视野带到该省。
                    // 下载列表变化（新下了一个省）才整体重建地图视图
                    val mapsHash = state.maps.joinToString("|") { it.name }
                    var routeOverlay by remember(mapsHash) { mutableStateOf<org.mapsforge.map.layer.overlay.Polyline?>(null) }
                    var drawnPoints by remember(mapsHash) { mutableStateOf<List<Pair<Double, Double>>>(emptyList()) }
                    var trackOverlay by remember(mapsHash) { mutableStateOf<org.mapsforge.map.layer.overlay.Polyline?>(null) }
                    var drawnTrack by remember(mapsHash) { mutableStateOf<List<Pair<Double, Double>>>(emptyList()) }
                    var heatLayers by remember(mapsHash) { mutableStateOf<List<org.mapsforge.map.layer.Layer>>(emptyList()) }
                    var drawnTrackModeKey by remember(mapsHash) { mutableStateOf("") }
                    var importedTrackOverlay by remember(mapsHash) { mutableStateOf<org.mapsforge.map.layer.overlay.Polyline?>(null) }
                    var drawnImportedTrack by remember(mapsHash) { mutableStateOf<com.lvyoubao.app.data.GpxUtils.GpxTrack?>(null) }
                    var mapViewRef by remember(mapsHash) { mutableStateOf<org.mapsforge.map.android.view.MapView?>(null) }
                    var meMarker by remember(mapsHash) { mutableStateOf<org.mapsforge.map.layer.overlay.Marker?>(null) }
                    var meAccuracyCircle by remember(mapsHash) { mutableStateOf<org.mapsforge.map.layer.overlay.Circle?>(null) }
                    var lastMeDrawn by remember(mapsHash) { mutableStateOf<NavigationTracker.Fix?>(null) }
                    key(mapsHash) {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            AndroidView<org.mapsforge.map.android.view.MapView>(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(16.dp)),
                                factory = { ctx ->
                                    val center = LocationContext.current(ctx)
                                    // 没有定位时默认落在选中省份的中心，别瞎飘
                                    val bb = runCatching {
                                        val mf = org.mapsforge.map.reader.MapFile(map)
                                        try {
                                            mf.mapFileInfo.boundingBox
                                        } finally {
                                            runCatching { mf.close() }
                                        }
                                    }.getOrNull()
                                    val centerLat = center?.lat
                                        ?: bb?.let { b -> (b.minLatitude + b.maxLatitude) / 2 }
                                        ?: 28.0
                                    val centerLon = center?.lon
                                        ?: bb?.let { b -> (b.minLongitude + b.maxLongitude) / 2 }
                                        ?: 116.0
                                    buildOfflineMapViewMulti(
                                        ctx, allValidMaps(ctx), centerLat, centerLon,
                                        if (center != null) 16.toByte() else 11.toByte(),
                                    ).also { mapViewRef = it }
                                },
                                onReset = { _ -> },
                                onRelease = { mapView: org.mapsforge.map.android.view.MapView ->
                                    if (mapViewRef === mapView) mapViewRef = null
                                    runCatching { mapView.destroyAll() }
                                },
                                update = { mapView: org.mapsforge.map.android.view.MapView ->
                                    // 切换省份：底图永远是全量叠加，这里只需把视野带到该省
                                    // （有定位就优先看我自己的位置），不再整体换底图
                                    if (mapView.tag != map.absolutePath) {
                                        mapView.tag = map.absolutePath
                                        val bb = runCatching {
                                            val mf = org.mapsforge.map.reader.MapFile(map)
                                            try {
                                                mf.mapFileInfo.boundingBox
                                            } finally {
                                                runCatching { mf.close() }
                                            }
                                        }.getOrNull()
                                        val meNow = me
                                        val cLat = meNow?.lat ?: bb?.let { b -> (b.minLatitude + b.maxLatitude) / 2 } ?: 28.0
                                        val cLon = meNow?.lon ?: bb?.let { b -> (b.minLongitude + b.maxLongitude) / 2 } ?: 116.0
                                        mapView.model.mapViewPosition.setCenter(
                                            org.mapsforge.core.model.LatLong(cLat, cLon),
                                        )
                                        mapView.model.mapViewPosition.setZoomLevel((if (meNow != null) 16 else 11).toByte())
                                    }
                                    // 实时位置点（有定位就画，切图后自动补上）+ 精度圈
                                    val f = me
                                    if (f != null && f != lastMeDrawn) {
                                        lastMeDrawn = f
                                        val layers = mapView.layerManager.layers
                                        removeLayer(layers, meAccuracyCircle)
                                        removeLayer(layers, meMarker)
                                        if (f.accuracyM > 0f) {
                                            meAccuracyCircle = accuracyCircle(f.lat, f.lon, f.accuracyM)
                                                ?.also { layers.add(it) }
                                        }
                                        meMarker = dotMarker(context, f.lat, f.lon, ME_ARGB, 15)
                                            ?.also { layers.add(it) }
                                    }
                                    val modeKey = "${state.trackDisplayMode}|${state.selectedTrackDay.orEmpty()}|${state.trackPoints.size}|${state.heatCells.size}"
                                    if (modeKey != drawnTrackModeKey || state.trackPoints != drawnTrack) {
                                        trackOverlay?.let { overlay ->
                                            runCatching { mapView.layerManager.layers.remove(overlay) }
                                        }
                                        trackOverlay = null
                                        heatLayers.forEach { layer ->
                                            runCatching { mapView.layerManager.layers.remove(layer) }
                                        }
                                        heatLayers = emptyList()
                                        when (state.trackDisplayMode) {
                                            "line" -> {
                                                trackOverlay = addPolyline(
                                                    mapView.layerManager.layers, state.trackPoints,
                                                    android.graphics.Color.argb(215, 255, 112, 67), 9f,
                                                )
                                            }
                                            "heatmap" -> {
                                                heatLayers = addHeatmapLayers(mapView.layerManager.layers, state.heatCells)
                                            }
                                        }
                                        drawnTrack = state.trackPoints
                                        drawnTrackModeKey = modeKey
                                    }
                                    if (state.routePoints != drawnPoints) {
                                        routeOverlay?.let { overlay ->
                                            runCatching { mapView.layerManager.layers.remove(overlay) }
                                        }
                                        // 白边压底 + 主色在上，与会话地图卡同款描边
                                        addPolyline(
                                            mapView.layerManager.layers, state.routePoints,
                                            android.graphics.Color.WHITE, 22f,
                                        )
                                        routeOverlay = addPolyline(
                                            mapView.layerManager.layers, state.routePoints,
                                            android.graphics.Color.argb(240, 13, 115, 133), 12f,
                                        )
                                        drawnPoints = state.routePoints
                                        // 画完路线自动框住全程（等布局完成再取宽高）
                                        mapView.post {
                                            val pts = state.routePoints.map {
                                                org.mapsforge.core.model.LatLong(it.second, it.first)
                                            }
                                            if (pts.isNotEmpty()) {
                                                mapView.model.mapViewPosition.setCenter(
                                                    org.mapsforge.core.model.LatLong(
                                                        pts.map { it.latitude }.average(),
                                                        pts.map { it.longitude }.average(),
                                                    ),
                                                )
                                                mapView.model.mapViewPosition.setZoomLevel(
                                                    fitZoomLevel(mapView.width, mapView.height, pts),
                                                )
                                            }
                                        }
                                    }
                                    // 外部导入的 GPX 路书轨迹叠加
                                    if (state.importedTrack != drawnImportedTrack) {
                                        importedTrackOverlay?.let { overlay ->
                                            runCatching { mapView.layerManager.layers.remove(overlay) }
                                        }
                                        val trk = state.importedTrack
                                        if (trk != null && trk.points.size >= 2) {
                                            importedTrackOverlay = addPolyline(
                                                mapView.layerManager.layers, trk.points,
                                                android.graphics.Color.argb(230, 142, 36, 170), 10f,
                                            )
                                            mapView.post {
                                                val pts = trk.points.map { org.mapsforge.core.model.LatLong(it.second, it.first) }
                                                if (pts.isNotEmpty()) {
                                                    mapView.model.mapViewPosition.setCenter(
                                                        org.mapsforge.core.model.LatLong(
                                                            pts.map { it.latitude }.average(),
                                                            pts.map { it.longitude }.average(),
                                                        ),
                                                    )
                                                    mapView.model.mapViewPosition.setZoomLevel(
                                                        fitZoomLevel(mapView.width, mapView.height, pts),
                                                    )
                                                }
                                            }
                                        }
                                        drawnImportedTrack = trk
                                    }
                                },
                            )
                            // 右上角：足迹/热力图切换胶囊（仅在有轨迹时显示，干净不挡图）
                            if (state.trackDays.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                                    shadowElevation = 2.dp,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(10.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        val cycleMode = {
                                            when (state.trackDisplayMode) {
                                                "line" -> vm.setTrackDisplayMode("heatmap")
                                                "heatmap" -> vm.setTrackDisplayMode("hidden")
                                                else -> vm.setTrackDisplayMode("line")
                                            }
                                        }
                                        val label = when (state.trackDisplayMode) {
                                            "heatmap" -> "热力图"
                                            "hidden" -> "足迹已隐"
                                            else -> "轨迹线"
                                        }
                                        Text(
                                            label + (state.selectedTrackDay?.let { " · ${it.substring(5)}" } ?: ""),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = if (state.trackDisplayMode == "heatmap") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .clickable { cycleMode() }
                                                .padding(horizontal = 8.dp, vertical = 6.dp),
                                        )
                                        Text(
                                            "管理",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .clickable { tab = "tracks" }
                                                .padding(horizontal = 6.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                            // 导入路书提示标签
                            state.importedTrack?.let { trk ->
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                                    shadowElevation = 2.dp,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.padding(10.dp).align(Alignment.TopStart),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Text("📍 路书：${trk.name}（${trk.points.size}点）", style = MaterialTheme.typography.labelSmall)
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            "清除",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.clickable { vm.clearImportedTrack() },
                                        )
                                    }
                                }
                            }
                            // 右下角控制列：放大 / 缩小 / 我的位置（内置缩放按钮已关，避免遮挡）
                            Column(
                                horizontalAlignment = Alignment.End,
                                verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(10.dp),
                            ) {
                                // 缩放圆钮：44dp 命中区 + 统一线宽矢量绘制，避免文字字符大小不一
                                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clickable { mapViewRef?.model?.mapViewPosition?.zoomIn() },
                                    ) {
                                        Canvas(Modifier.size(18.dp)) {
                                            val stroke = 2.4.dp.toPx()
                                            val color = Color(0xFF1E293B)
                                            drawLine(color, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), strokeWidth = stroke, cap = StrokeCap.Round)
                                            drawLine(color, Offset(size.width / 2f, 0f), Offset(size.width / 2f, size.height), strokeWidth = stroke, cap = StrokeCap.Round)
                                        }
                                    }
                                }
                                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clickable { mapViewRef?.model?.mapViewPosition?.zoomOut() },
                                    ) {
                                        Canvas(Modifier.size(18.dp)) {
                                            val stroke = 2.4.dp.toPx()
                                            val color = Color(0xFF1E293B)
                                            drawLine(color, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), strokeWidth = stroke, cap = StrokeCap.Round)
                                        }
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    shadowElevation = 2.dp,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .clickable {
                                                scope.launch {
                                                    NavigationTracker.start(context)
                                                    val f = NavigationTracker.fix.value
                                                        ?: LocationContext.fresh(context)?.let {
                                                            NavigationTracker.Fix(it.lat, it.lon)
                                                        }
                                                    mapViewRef?.let { mv ->
                                                        f?.let {
                                                            mv.model.mapViewPosition.setCenter(
                                                                org.mapsforge.core.model.LatLong(it.lat, it.lon),
                                                            )
                                                            mv.model.mapViewPosition.setZoomLevel(16.toByte())
                                                        }
                                                    }
                                                }
                                            }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.LocationOn,
                                            contentDescription = "回到我的位置",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(2.dp))
                                        Text("我的位置", fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = destination,
                    onValueChange = { destination = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("输入目的地（优先高德导航）") },
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                )
                Button(
                    onClick = { openAmapSearchOrNav(context, destination) },
                    enabled = destination.isNotBlank(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text("去高德")
                }
                TextButton(
                    onClick = { vm.routeTo(context, destination.trim()) },
                    enabled = !state.routing && destination.isNotBlank(),
                ) {
                    if (state.routing) CircularProgressIndicator(Modifier.size(16.dp)) else Text("离线")
                }
            }
            state.routeSummary?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
        }

        state.message?.let { msg ->
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { vm.clearMessage() }, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "关闭", modifier = Modifier.size(16.dp))
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** 感知足迹折线（日出橙细线）与路线折线统一走 [addPolyline]（描边样式），不再在本文件里各自画 */

