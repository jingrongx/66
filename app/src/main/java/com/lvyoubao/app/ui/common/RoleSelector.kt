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
private fun rememberRoles(profiles: List<VoiceprintProfile>): List<SpeakerRole> =
    remember(profiles) { listOf(SpeakerRoles.OWNER) + profiles.map { SpeakerRole(it.id, it.name) } }

@Composable
private fun RoleMenu(
    expanded: Boolean,
    activeRoleId: String,
    profiles: List<VoiceprintProfile>,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val roles = rememberRoles(profiles)
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        roles.forEach { role ->
            DropdownMenuItem(
                text = { Text(if (role.isOwner) "机主（我）" else role.name) },
                onClick = {
                    onDismiss()
                    onSelect(role.id)
                },
                leadingIcon = { Text(if (role.id == activeRoleId) "✓" else "○") },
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
                    "对话对象 · ${if (activeRole.isOwner) "机主（我）" else activeRole.name} ▾",
                    fontWeight = FontWeight.Medium,
                )
            },
        )
        RoleMenu(expanded, activeRole.id, profiles, { expanded = false }, onSelect)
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
            text = "${(if (activeRole.isOwner) "机主" else activeRole.name).take(4)} ▾",
            color = color,
            fontSize = fontSize.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier
                .clickable { expanded = true }
                .padding(horizontal = 5.dp, vertical = 5.dp),
        )
        RoleMenu(expanded, activeRole.id, profiles, { expanded = false }, onSelect)
    }
}
