package com.lvyoubao.app.data.speaker

/**
 * 对话角色 = 此刻在和小源说话的人。
 *
 * - 稳定主键 [id]：机主固定为 [SpeakerRoles.OWNER_ID]；家庭成员用声纹档案的 UUID。
 *   名字只用于展示，改了称呼也不会断开历史/记忆的归属。
 * - [name] 是当前展示名快照。数据里另存 ownerName，便于档案被删除后仍能看懂旧记忆属于谁。
 */
data class SpeakerRole(
    val id: String,
    val name: String,
) {
    val isOwner: Boolean get() = id == SpeakerRoles.OWNER_ID
}

object SpeakerRoles {
    /** 默认主用户：手打/没有声纹（或关闭声纹开关）时使用的角色，也是所有旧数据的归属。 */
    const val OWNER_ID = "owner"
    const val OWNER_NAME = "机主"

    val OWNER = SpeakerRole(OWNER_ID, OWNER_NAME)

    fun ofProfile(profile: VoiceprintProfile): SpeakerRole = SpeakerRole(profile.id, profile.name)

    /** 空归属一律视为机主（旧数据没有 owner 字段时保持默认行为，不丢记忆）。 */
    fun normalizeId(roleId: String?): String =
        roleId?.takeIf { it.isNotBlank() } ?: OWNER_ID

    fun normalizeName(ownerName: String?): String =
        ownerName?.takeIf { it.isNotBlank() } ?: OWNER_NAME

    /**
     * 展示给用户的角色全称（如已配置机主叫「爸爸」，返回「爸爸（机主）」；未配置则返回「机主」）。
     */
    fun displayLabel(role: SpeakerRole): String = when {
        !role.isOwner -> role.name
        role.name == OWNER_NAME -> OWNER_NAME
        else -> "${role.name}（$OWNER_NAME）"
    }

    /**
     * 计算消息卡片上显示的说话人身份标签：
     * - 家庭成员（非机主）：始终显示成员称呼；
     * - 机主：当开启了声纹识别、配置了自定义机主身份，或本轮通过声纹命中时，显示机主身份（不再隐藏为 null）；
     * - 若最近一次声纹识别未匹配或存疑（[voiceUnmatchedHint] 非空），明确标出以便用户排查。
     */
    fun messageSpeakerLabel(
        role: SpeakerRole,
        speakerIdEnabled: Boolean,
        hasConfiguredOwner: Boolean,
        liveMatchedByVoice: Boolean = false,
        voiceUnmatchedHint: String? = null,
    ): String? {
        if (!voiceUnmatchedHint.isNullOrBlank()) {
            val base = displayLabel(role)
            return "$base · $voiceUnmatchedHint"
        }
        if (!role.isOwner) return role.name
        if (!speakerIdEnabled && !hasConfiguredOwner && !liveMatchedByVoice) return null
        return displayLabel(role)
    }
}
