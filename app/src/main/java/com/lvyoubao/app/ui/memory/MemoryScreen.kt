package com.lvyoubao.app.ui.memory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.MemoryStore
import com.lvyoubao.app.data.speaker.SpeakerRole
import com.lvyoubao.app.data.speaker.SpeakerRoles
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MemoryViewModel(app: TravelApp) : ViewModel() {
    private val store = app.memoryStore

    val entries: StateFlow<List<MemoryStore.MemoryEntry>> = store.entries
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun remove(ts: Long) {
        viewModelScope.launch { store.remove(ts) }
    }
}

@Composable
fun MemoryScreen(onClose: () -> Unit, app: TravelApp) {
    val vm: MemoryViewModel = viewModel(
        factory = remember { viewModelFactory { initializer { MemoryViewModel(app) } } },
    )
    val entries by vm.entries.collectAsState()
    val profiles by app.voiceprintStore.profiles.collectAsState()
    val voiceProfiles = listOf(SpeakerRoles.OWNER) + profiles.map { SpeakerRole(it.id, it.name) }
    var filterRoleId by remember { mutableStateOf("all") }
    // 被选中的声纹档案可能刚被删除：自动回到「全部」，不留下没有选中项的空白列表
    val activeFilter = if (filterRoleId == "all" || voiceProfiles.any { it.id == filterRoleId }) filterRoleId else "all"
    val shownEntries = if (activeFilter == "all") entries else entries.filter { it.ownerId == activeFilter }

    BackHandler { onClose() }
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 20.dp),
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
            Text("记忆 · 按角色", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "每条记忆都标了属于谁：只在和对应角色说话时注入上下文，不会串到其他人身上。数据只存本机，可随时删除。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = activeFilter == "all",
                onClick = { filterRoleId = "all" },
                label = { Text("全部 ${entries.size}") },
            )
            voiceProfiles.forEach { role ->
                val count = entries.count { it.ownerId == role.id }
                FilterChip(
                    selected = activeFilter == role.id,
                    onClick = { filterRoleId = role.id },
                    label = { Text("${if (role.isOwner) "机主" else role.name} $count") },
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        LazyColumn {
            items(shownEntries, key = { it.ts }) { entry ->
                ElevatedCard(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                Text(
                                    profiles.firstOrNull { it.id == entry.ownerId }?.name
                                        ?: entry.ownerName.ifBlank { "机主" },
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                            ) {
                                Text(
                                    if (entry.kind == MemoryStore.MemoryEntry.EVIDENCE) "证据"
                                    else if (entry.kind == MemoryStore.MemoryEntry.PROFILE) "画像" else "偏好",
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                dateFormat.format(Date(entry.ts)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.weight(1f))
                            IconButton(onClick = { vm.remove(entry.ts) }, modifier = Modifier.size(28.dp)) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "删除",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(entry.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        if (entry.detail.isNotBlank() && entry.detail != entry.title) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                entry.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            item {
                if (shownEntries.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 40.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            if (entries.isEmpty()) "还没有记忆。收藏回答或聊够几句后，小源会按角色分别记下来。"
                            else "这个角色还没有记忆。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}
