package com.lvyoubao.app.data.speaker

import com.lvyoubao.app.data.ChatSession
import com.lvyoubao.app.data.SessionStore
import com.lvyoubao.app.data.MemoryStore
import com.lvyoubao.app.data.NoteStore

/**
 * 「角色 ↔ 会话」的唯一映射规则：每个角色有自己的会话串，切换角色就切换到这个人
 * 最近一次使用的会话（没有就新建）。普通/大字与灵动两条链路都走这里，避免口径漂移。
 */
object RoleConversations {

    /**
     * 确保 [currentSessionId] 指向属于 [role] 的会话，并返回该会话 id。
     * 当前会话本来就属于这个角色时原地不动（保留正在聊的内容）；否则优先续上该角色最近的会话。
     */
    suspend fun ensureSession(
        sessions: SessionStore,
        role: SpeakerRole,
        currentSessionId: String?,
    ): String {
        val target = targetSession(sessions.sessions.value, role.id, currentSessionId)
        if (target != null) {
            // 成员改称呼后顺手刷新该角色会话里的展示名快照（归属 id 不变）
            if (target.ownerName != role.name) sessions.updateOwnerName(role.id, role.name)
            if (currentSessionId != target.id) sessions.setCurrent(target.id)
            return target.id
        }
        return sessions.create(role.id, role.name).id
    }

    /**
     * 纯函数版“选哪个会话”：当前会话本来就属于这个角色就原地不动；
     * 否则优先返回该角色最近使用的会话；没有返回 null（调用方负责新建）。
     * 旧会话没有 owner 字段时默认机主（[SpeakerRoles.normalizeId]）。
     */
    internal fun targetSession(
        sessions: List<ChatSession>,
        roleId: String,
        currentSessionId: String?,
    ): ChatSession? {
        val cleanRole = SpeakerRoles.normalizeId(roleId)
        val current = sessions.firstOrNull { it.id == currentSessionId }
        if (current != null && SpeakerRoles.normalizeId(current.ownerId) == cleanRole) return current
        return sessions.filter { SpeakerRoles.normalizeId(it.ownerId) == cleanRole }
            .maxByOrNull { it.updatedAt }
    }

    /**
     * 声纹档案合并后的归属迁移：旧 id 的会话与记忆一并转给目标角色（名字更新为新快照）。
     * 只在合并成功后调用；删除档案不调用（历史保留原归属名，不静默丢数据）。
     */
    suspend fun reassignRoleData(
        sessions: SessionStore,
        memory: MemoryStore,
        notes: NoteStore,
        fromId: String,
        toId: String,
        toName: String,
    ) {
        if (fromId.isBlank() || fromId == toId) return
        sessions.reassignOwner(fromId, toId, toName)
        memory.reassignOwner(fromId, toId, toName)
        notes.reassignOwner(fromId, toId, toName)
    }
}
