package com.lvyoubao.app.ui.settings

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.LocationContext
import com.lvyoubao.app.data.TravelContextProfile
import com.lvyoubao.app.ui.SettingsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页区块：
 * 1) 群体情境层 + 推荐多样性（同行结构、体力档位、探索意愿）
 * 2) 公共信息飞轮（默认关闭，需明示授权；本地脱敏待贡献池，支持审核、导出与删除）
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ContextAndFlywheelCard(
    state: SettingsViewModel.UiState,
    vm: SettingsViewModel,
    app: TravelApp,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val d = state.draft
    val entries by app.flywheelStore.entries.collectAsState()
    var feedbackText by remember { mutableStateOf("") }
    var feedbackCategory by remember { mutableStateOf("路线避坑") }
    var statusTip by remember { mutableStateOf<String?>(null) }
    var showQueue by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // ---- 群体情境层 + 推荐多样性 ----
        SettingsSectionTitle("同行情境与推荐偏好", SectionAccent.Teal)
        SettingsCard {
            Text("同行结构", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TravelContextProfile.companionOptions.forEach { opt ->
                    FilterChip(
                        selected = d.companionMode == opt.id,
                        onClick = { vm.updateDraft { it.copy(companionMode = opt.id) } },
                        label = { Text(opt.label) },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text("体力档位", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TravelContextProfile.fitnessOptions.forEach { opt ->
                    FilterChip(
                        selected = d.fitnessLevel == opt.id,
                        onClick = { vm.updateDraft { it.copy(fitnessLevel = opt.id) } },
                        label = { Text(opt.label) },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text("探索意愿（推荐多样性）", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TravelContextProfile.explorationOptions.forEach { opt ->
                    FilterChip(
                        selected = d.explorationLevel == opt.id,
                        onClick = { vm.updateDraft { it.copy(explorationLevel = opt.id) } },
                        label = { Text(opt.label) },
                    )
                }
            }
        }

        // ---- 公共信息飞轮（默认关闭，明示授权，本地脱敏待贡献池） ----
        SettingsSectionTitle("公共信息飞轮（脱敏待贡献池）", SectionAccent.Orange)
        SettingsCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("明示授权开启脱敏贡献池", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "默认关闭。开启后仅在主动提交时将内容脱敏存入本机队列（去除手机号/证件/邮箱，坐标仅保留约 1 公里粗网格），不会自动外传",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = d.flywheelEnabled,
                    onCheckedChange = { checked -> vm.updateDraft { it.copy(flywheelEnabled = checked) } },
                )
            }
            if (d.flywheelEnabled) {
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("路线避坑", "营业变化", "交通实况", "推荐体验").forEach { cat ->
                        FilterChip(
                            selected = feedbackCategory == cat,
                            onClick = { feedbackCategory = cat },
                            label = { Text(cat) },
                        )
                    }
                }
                OutlinedTextField(
                    value = feedbackText,
                    onValueChange = { feedbackText = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("例如：东门修路绕行约 10 分钟，南门排队较快") },
                    singleLine = false,
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp),
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = {
                            scope.launch {
                                val loc = withContext(Dispatchers.IO) {
                                    if (LocationContext.hasPermission(context)) LocationContext.current(context) else null
                                }
                                val res = app.flywheelStore.enqueue(
                                    authorized = d.flywheelEnabled,
                                    category = feedbackCategory,
                                    rawSummary = feedbackText,
                                    lat = loc?.lat,
                                    lon = loc?.lon,
                                    city = loc?.description.orEmpty().take(16),
                                )
                                res.fold(
                                    onSuccess = {
                                        feedbackText = ""
                                        statusTip = "已脱敏存入本机待贡献池（当前共 ${app.flywheelStore.entries.value.size} 条）"
                                    },
                                    onFailure = { statusTip = it.message ?: "提交失败" },
                                )
                            }
                        },
                        enabled = feedbackText.trim().length >= 4,
                    ) { Text("脱敏入池") }
                    OutlinedButton(
                        onClick = {
                            val file = app.flywheelStore.exportJsonFile(context)
                            if (file == null) {
                                statusTip = "暂无待贡献记录可导出"
                            } else {
                                runCatching {
                                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                    val intent = Intent(Intent.ACTION_SEND).apply {
                                        type = "application/json"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(Intent.createChooser(intent, "导出脱敏贡献 JSON"))
                                }.onFailure { statusTip = "导出失败：${it.message}" }
                            }
                        },
                        enabled = entries.isNotEmpty(),
                    ) { Text("导出 JSON") }
                    TextButton(
                        onClick = { showQueue = !showQueue },
                        enabled = entries.isNotEmpty(),
                    ) { Text(if (showQueue) "收起(${entries.size})" else "查看(${entries.size})") }
                }
            }
            statusTip?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            if (showQueue && entries.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                entries.reversed().take(10).forEach { e ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("[${e.category}] ${e.summary}", style = MaterialTheme.typography.bodySmall)
                                val locText = if (e.coarseLat != null && e.coarseLon != null) {
                                    "粗网格 ${e.coarseLat}, ${e.coarseLon}"
                                } else "无位置"
                                Text(locText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { scope.launch { app.flywheelStore.remove(e.id) } }) {
                                Text("删", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
                TextButton(onClick = { scope.launch { app.flywheelStore.clear(); showQueue = false } }) {
                    Text("清空全部待贡献记录", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
