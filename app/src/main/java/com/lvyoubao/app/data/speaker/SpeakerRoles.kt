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
}
