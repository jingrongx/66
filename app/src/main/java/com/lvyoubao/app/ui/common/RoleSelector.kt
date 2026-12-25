package com.lvyoubao.app.ui.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lvyoubao.app.data.speaker.SpeakerRole
import com.lvyoubao.app.data.speaker.SpeakerRoles
import com.lvyoubao.app.data.speaker.VoiceprintProfile

/**
 * 「现在在和谁说话」角色选择器：小源按这个角色读取历史/记忆，声纹命中也会自动切到这里。
 * 三个模式共用同一份数据与同一套选项（机主 + 已录入声纹的成员）。
 */
@Composable
private fun rememberRoles(profiles: List<VoiceprintProfile>, activeRole: SpeakerRole): List<SpeakerRole> =
    remember(profiles, activeRole) {
        val owner = profiles.firstOrNull { it.isOwner }
            ?.let { SpeakerRole(SpeakerRoles.OWNER_ID, it.name) }
            ?: if (activeRole.isOwner) activeRole else SpeakerRoles.OWNER
        listOf(owner) + profiles.filter { !it.isOwner }.map { SpeakerRole(it.id, it.name) }
    }

@Composable
private fun RoleMenu(
    expanded: Boolean,
    activeRole: SpeakerRole,
    profiles: List<VoiceprintProfile>,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val roles = rememberRoles(profiles, activeRole)
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        roles.forEach { role ->
            DropdownMenuItem(
                text = {
                    val label = if (role.isOwner) {
                        if (role.name == SpeakerRoles.OWNER_NAME) "机主（我）" else "${role.name}（机主）"
                    } else {
                        role.name
                    }
                    Text(label)
                },
                onClick = {
                    onDismiss()
                    onSelect(role.id)
                },
                leadingIcon = { Text(if (role.id == activeRole.id) "✓" else "○") },
            )
        }
        DropdownMenuItem(
            text = {
                Text(
                    "声纹命中会自动切换；也可在这里手动选",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            onClick = {},
            enabled = false,
        )
    }
}

/** 普通/大字模式：胶囊按钮，一眼看见当前对话对象并点按切换 */
@Composable
fun RoleChipSelector(
    activeRole: SpeakerRole,
    profiles: List<VoiceprintProfile>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        AssistChip(
            onClick = { expanded = true },
            label = {
                Text(
                    "对话对象 · ${SpeakerRoles.displayLabel(activeRole)} ▾",
                    fontWeight = FontWeight.Medium,
                )
            },
        )
        RoleMenu(expanded, activeRole, profiles, { expanded = false }, onSelect)
    }
}

/** 灵动模式小屏：用一行小字嵌在顶栏，不占新的垂直空间 */
@Composable
fun RoleInlineSelector(
    activeRole: SpeakerRole,
    profiles: List<VoiceprintProfile>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    fontSize: Int = 11,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        Text(
            // 小屏顶栏空间有限：最长显示 4 个字，避免把左侧状态标题（weight）挤没
            text = "${activeRole.name.ifBlank { SpeakerRoles.OWNER_NAME }.take(4)} ▾",
            color = color,
            fontSize = fontSize.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier
                .clickable { expanded = true }
                .padding(horizontal = 5.dp, vertical = 5.dp),
        )
        RoleMenu(expanded, activeRole, profiles, { expanded = false }, onSelect)
    }
}
