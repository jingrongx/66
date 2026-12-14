package com.lvyoubao.app.data.speaker

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * 家庭成员声纹档案库与「当前活跃说话人」状态管理。
 * 所有持久化与识别都在端侧私有目录进行，完全保护家庭隐私。
 */
class VoiceprintStore(context: Context) {

    data class LiveSpeakerStatus(
        val speakerName: String?,
        val personaNote: String = "",
        val score: Float = 0f,
        val isAmbiguous: Boolean = false,
        val hint: String = "",
        val updatedAt: Long = System.currentTimeMillis(),
        /** 稳定声纹档案 id（识别命中时非空；名字仅用于展示） */
        val speakerId: String? = null,
    )

    companion object {
        private const val FILE_NAME = "voiceprints.json"
        /** 同名多声样自动合并：样本越多越稳，上限从 5 提到 8（匹配度偏低的用户可多录几条） */
        const val MAX_SAMPLES_PER_SPEAKER = 8
        const val MAX_SPEAKERS = 12
        /** 多轮对话里若未新识别到其他人或说话太短，保留上次确认身份的时间窗口（10 分钟） */
        private const val ACTIVE_SPEAKER_HOLD_MS = 10 * 60_000L
        private const val ROLE_PREFS = "speaker_roles"
        private const val KEY_ACTIVE_ROLE = "active_role_id"
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val file = File(context.filesDir, FILE_NAME)
    private val rolePrefs = context.applicationContext.getSharedPreferences(ROLE_PREFS, Context.MODE_PRIVATE)
    private val mutex = Mutex()

    private val _profiles = MutableStateFlow<List<VoiceprintProfile>>(emptyList())
    val profiles: StateFlow<List<VoiceprintProfile>> = _profiles.asStateFlow()

    private val _liveSpeaker = MutableStateFlow<LiveSpeakerStatus?>(null)
    val liveSpeaker: StateFlow<LiveSpeakerStatus?> = _liveSpeaker.asStateFlow()

    /**
     * 当前「对话对象」：历史会话、记忆读写、提示词身份都按它隔离。
     * 默认机主；声纹识别命中会切到对应成员，用户也可以手动切换（如手打时或声纹没录全）。
     */
    private val _activeRole = MutableStateFlow(SpeakerRoles.OWNER)
    val activeRole: StateFlow<SpeakerRole> = _activeRole.asStateFlow()

    init {
        _profiles.value = loadFromDisk()
        _activeRole.value = resolveRole(rolePrefs.getString(KEY_ACTIVE_ROLE, null))
    }

    /** 按 id 找角色；只有存在且有效的 id 才会命中，未知/已删除的 id 返回 null。 */
    private fun roleById(id: String?): SpeakerRole? = when {
        id.isNullOrBlank() -> null
        id == SpeakerRoles.OWNER_ID -> SpeakerRoles.OWNER
        else -> _profiles.value.firstOrNull { it.id == id }?.let { SpeakerRole(it.id, it.name) }
    }

    /**
     * 展示/归属兜底：档案还在就取最新名字（改名后历史仍指向同一 id），档案已删除时用快照名，
     * 什么线索都没有才回落到机主。提示词只使用 [selectRole] 校验过的有效角色，不会把快照名当成新角色。
     */
    fun resolveRole(roleId: String?, fallbackName: String? = null): SpeakerRole {
        roleById(roleId)?.let { return it }
        val clean = fallbackName?.trim().orEmpty()
        return if (!roleId.isNullOrBlank() && clean.isNotEmpty()) SpeakerRole(roleId, clean) else SpeakerRoles.OWNER
    }

    /** 有效角色列表：机主 + 已录入声纹的成员（供角色选择器使用）。 */
    fun selectableRoles(): List<SpeakerRole> =
        listOf(SpeakerRoles.OWNER) + _profiles.value.map { SpeakerRole(it.id, it.name) }

    /**
     * 手动切换当前对话对象（持久化）。未知 id 默认回落到机主；
     * 打开「已删除成员」的旧会话时可传 [fallbackName] 临时沿用其归档角色，避免历史被当成机主的。
     */
    fun selectRole(roleId: String, fallbackName: String? = null): SpeakerRole {
        val role = roleById(roleId) ?: run {
            val clean = fallbackName?.trim().orEmpty()
            if (!roleId.isNullOrBlank() && roleId != SpeakerRoles.OWNER_ID && clean.isNotEmpty()) {
                SpeakerRole(roleId, clean)
            } else {
                SpeakerRoles.OWNER
            }
        }
        rolePrefs.edit().putString(KEY_ACTIVE_ROLE, role.id).apply()
        _activeRole.value = role
        return role
    }

    private fun applyActiveRole(roleId: String) {
        roleById(roleId)?.let { role ->
            rolePrefs.edit().putString(KEY_ACTIVE_ROLE, role.id).apply()
            _activeRole.value = role
        }
    }

    private fun loadFromDisk(): List<VoiceprintProfile> = runCatching {
        if (!file.exists()) return emptyList()
        json.decodeFromString<List<VoiceprintProfile>>(file.readText())
    }.getOrDefault(emptyList())

    private fun persistLocked() {
        runCatching {
            file.writeText(json.encodeToString(_profiles.value))
        }
    }

    /**
     * 为指定成员新增或补充一条真实声纹样本（L2 归一化后入库）。
     * 同名（忽略首尾空格）合并至原成员并轮替最旧样本，上限 [MAX_SAMPLES_PER_SPEAKER] 条。
     */
    suspend fun enroll(
        name: String,
        rawEmbedding: FloatArray,
        personaNote: String? = null,
        realName: String? = null,
        birthDate: String? = null,
        gender: String? = null,
    ): Result<VoiceprintProfile> = mutex.withLock {
        val cleanName = name.trim().take(12)
        if (cleanName.isBlank()) return Result.failure(IllegalArgumentException("成员称呼不能为空"))
        val norm = VoiceprintMatcher.l2Normalize(rawEmbedding)
            ?: return Result.failure(IllegalArgumentException("声音特征无效，请重新大声清楚录制"))

        val now = System.currentTimeMillis()
        val vec = norm.toList()
        val cur = _profiles.value.toMutableList()
        // 同名（忽略首尾空格与大小写）合并到同一人；真实姓名相同也算同一人
        val existingIdx = cur.indexOfFirst {
            it.name.equals(cleanName, ignoreCase = true) ||
                (!realName.isNullOrBlank() && it.realName.equals(realName.trim(), ignoreCase = true))
        }
        val updated = if (existingIdx >= 0) {
            val old = cur[existingIdx]
            val mergedEmbs = (old.embeddings + listOf(vec)).takeLast(MAX_SAMPLES_PER_SPEAKER)
            old.copy(
                personaNote = personaNote?.trim()?.take(80) ?: old.personaNote,
                realName = realName?.trim()?.take(20)?.ifBlank { old.realName } ?: old.realName,
                birthDate = birthDate?.trim()?.take(20)?.ifBlank { old.birthDate } ?: old.birthDate,
                gender = gender?.trim()?.take(6)?.ifBlank { old.gender } ?: old.gender,
                embeddings = mergedEmbs,
                updatedAt = now,
            ).also { cur[existingIdx] = it }
        } else {
            if (cur.size >= MAX_SPEAKERS) {
                return Result.failure(IllegalStateException("最多保存 $MAX_SPEAKERS 位成员声纹，请先删除不常用的"))
            }
            VoiceprintProfile(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                personaNote = personaNote?.trim()?.take(80).orEmpty(),
                realName = realName?.trim()?.take(20).orEmpty(),
                birthDate = birthDate?.trim()?.take(20).orEmpty(),
                gender = gender?.trim()?.take(6).orEmpty(),
                embeddings = listOf(vec),
                createdAt = now,
                updatedAt = now,
            ).also { cur.add(0, it) }
        }
        _profiles.value = cur
        persistLocked()
        _liveSpeaker.value = LiveSpeakerStatus(
            speakerName = updated.name,
            speakerId = updated.id,
            personaNote = updated.personaNote,
            score = 1f,
            hint = "已记住声纹：${updated.name}",
            updatedAt = now,
        )
        Result.success(updated)
    }

    /** 维护成员档案：称呼、姓名、生日、性别、偏好、与他人的关系（可多人） */
    suspend fun updateProfile(
        id: String,
        name: String? = null,
        realName: String? = null,
        birthDate: String? = null,
        gender: String? = null,
        personaNote: String? = null,
        relations: List<PersonRelation>? = null,
    ) = mutex.withLock {
        val now = System.currentTimeMillis()
        var changedName: Pair<String, String>? = null
        val previousName = _profiles.value.firstOrNull { it.id == id }?.name
        _profiles.value = _profiles.value.map { p ->
            if (p.id != id) p else {
                val newName = name?.trim()?.take(12)?.ifBlank { p.name } ?: p.name
                if (newName != p.name) changedName = p.name to newName
                p.copy(
                    name = newName,
                    realName = realName?.trim()?.take(20) ?: p.realName,
                    birthDate = birthDate?.trim()?.take(20) ?: p.birthDate,
                    gender = gender?.trim()?.take(6) ?: p.gender,
                    personaNote = personaNote?.trim()?.take(80) ?: p.personaNote,
                    relations = relations?.map {
                        it.copy(
                            name = it.name.trim().take(12),
                            relation = it.relation.trim().take(12),
                            note = it.note.trim().take(40),
                        )
                    }?.filter { it.name.isNotBlank() && it.relation.isNotBlank() } ?: p.relations,
                    updatedAt = now,
                )
            }
        }
        persistLocked()
        // 改名后关系表里指向旧称呼的引用同步更新，避免关系链断裂
        changedName?.let { (old, new) ->
            _profiles.value = _profiles.value.map { p ->
                if (p.id == id) p else p.copy(
                    relations = p.relations.map { r ->
                        if (r.name.equals(old, ignoreCase = true)) r.copy(name = new) else r
                    },
                )
            }
            persistLocked()
        }
        val curLive = _liveSpeaker.value
        val edited = _profiles.value.firstOrNull { it.id == id }
        if (curLive != null && edited != null &&
            (curLive.speakerId == id || (curLive.speakerId == null && curLive.speakerName == previousName))
        ) {
            _liveSpeaker.value = curLive.copy(
                speakerId = id,
                speakerName = edited.name,
                personaNote = edited.personaNote,
            )
        }
        if (edited != null && _activeRole.value.id == id) {
            _activeRole.value = SpeakerRole(edited.id, edited.name)
        }
    }

    suspend fun updatePersonaNote(id: String, note: String) = updateProfile(id, personaNote = note)

    /**
     * 把 source 的声样合并进 target（同名/同人的多条声纹汇总到一个人）。
     * target 的档案字段保留，source 的关系并进去（不覆盖已登记项），合并后删除 source。
     */
    suspend fun mergeProfiles(sourceId: String, targetId: String): Result<VoiceprintProfile> = mutex.withLock {
        if (sourceId == targetId) return Result.failure(IllegalArgumentException("不能合并到同一个成员"))
        val cur = _profiles.value
        val source = cur.firstOrNull { it.id == sourceId }
            ?: return Result.failure(IllegalArgumentException("来源成员不存在"))
        val target = cur.firstOrNull { it.id == targetId }
            ?: return Result.failure(IllegalArgumentException("目标成员不存在"))
        val now = System.currentTimeMillis()
        val mergedEmbeddings = (target.embeddings + source.embeddings).takeLast(MAX_SAMPLES_PER_SPEAKER)
        val relationKeys = target.relations.map { it.name.lowercase() + it.relation }.toSet()
        val mergedRelations = target.relations + source.relations.filter {
            it.name.lowercase() + it.relation !in relationKeys
        }.map { it.copy(name = if (it.name.equals(source.name, ignoreCase = true)) target.name else it.name) }
        val merged = target.copy(
            embeddings = mergedEmbeddings,
            relations = mergedRelations,
            personaNote = listOf(target.personaNote, source.personaNote).filter { it.isNotBlank() }
                .distinct().joinToString("；").take(80),
            realName = target.realName.ifBlank { source.realName },
            birthDate = target.birthDate.ifBlank { source.birthDate },
            gender = target.gender.ifBlank { source.gender },
            updatedAt = now,
        )
        _profiles.value = cur.filter { it.id != sourceId }.map { if (it.id == targetId) merged else it }
        persistLocked()
        if (_activeRole.value.id == sourceId) applyActiveRole(targetId)
        val live = _liveSpeaker.value
        if (live != null && (live.speakerId == sourceId || (live.speakerId == null && live.speakerName == source.name))) {
            _liveSpeaker.value = live.copy(
                speakerId = targetId,
                speakerName = merged.name,
                personaNote = merged.personaNote,
            )
        }
        Result.success(merged)
    }

    suspend fun remove(id: String) = mutex.withLock {
        val target = _profiles.value.firstOrNull { it.id == id }
        _profiles.value = _profiles.value.filter { it.id != id }
        persistLocked()
        if (target != null) {
            val live = _liveSpeaker.value
            if (live != null && (live.speakerId == id || (live.speakerId == null && live.speakerName == target.name))) {
                _liveSpeaker.value = null
            }
            if (_activeRole.value.id == id) applyActiveRole(SpeakerRoles.OWNER_ID)
        }
    }

    suspend fun clearAll() = mutex.withLock {
        _profiles.value = emptyList()
        persistLocked()
        _liveSpeaker.value = null
        applyActiveRole(SpeakerRoles.OWNER_ID)
    }

    /** 用一帧真实采集的特征向量匹配当前说话人，更新实时身份态并给出结果 */
    fun identifyAndApply(rawEmbedding: FloatArray): VoiceprintMatcher.MatchOutcome {
        val list = _profiles.value
        val outcome = VoiceprintMatcher.identify(rawEmbedding, list)
        val now = System.currentTimeMillis()
        when (outcome) {
            is VoiceprintMatcher.MatchOutcome.Identified -> {
                _liveSpeaker.value = LiveSpeakerStatus(
                    speakerName = outcome.profile.name,
                    speakerId = outcome.profile.id,
                    personaNote = outcome.profile.personaNote,
                    score = outcome.score,
                    isAmbiguous = false,
                    hint = "${outcome.profile.name} (${(outcome.score * 100).toInt()}%)",
                    updatedAt = now,
                )
                // 声纹命中即切换当前对话对象：历史会话、记忆、提示词随之切到这个人。
                // Unknown/Ambiguous 不切（保持用户当前选择），避免把没认出的人错记到别人名下。
                if (_activeRole.value.id != outcome.profile.id) {
                    applyActiveRole(outcome.profile.id)
                }
            }
            is VoiceprintMatcher.MatchOutcome.Ambiguous -> {
                _liveSpeaker.value = LiveSpeakerStatus(
                    speakerName = null,
                    speakerId = null,
                    score = outcome.topScore,
                    isAmbiguous = true,
                    hint = "声音接近 ${outcome.topName}/${outcome.secondName}",
                    updatedAt = now,
                )
            }
            is VoiceprintMatcher.MatchOutcome.Unknown -> {
                _liveSpeaker.value = LiveSpeakerStatus(
                    speakerName = null,
                    speakerId = null,
                    score = outcome.bestScore,
                    isAmbiguous = false,
                    hint = if (list.isEmpty()) "尚未录入声纹" else "访客/未匹配 (${(outcome.bestScore * 100).toInt()}%)",
                    updatedAt = now,
                )
            }
        }
        return outcome
    }

    fun clearLiveSpeaker() {
        _liveSpeaker.value = null
    }

    /** 若当前存在有效且未过期的已识别家庭成员，返回其名称（用于 UI 气泡徽章与称呼） */
    fun currentSpeakerName(): String? {
        val live = _liveSpeaker.value ?: return null
        if (System.currentTimeMillis() - live.updatedAt > ACTIVE_SPEAKER_HOLD_MS) return null
        return live.speakerName?.takeIf { it.isNotBlank() }
    }

    /** 若当前存在有效且未过期的已识别家庭成员，返回其稳定档案 id（仅用于展示，不作为归属依据）。 */
    fun currentSpeakerId(): String? {
        val live = _liveSpeaker.value ?: return null
        if (System.currentTimeMillis() - live.updatedAt > ACTIVE_SPEAKER_HOLD_MS) return null
        return live.speakerId
    }

    /** 人物档案关系图：只要建立过档案就注入，不依赖声纹识别开关 */
    fun relationshipContextBlock(): String = PersonGraph.buildBlock(_profiles.value)

    /**
     * 「现在在和谁说话」的提示词块——每个入口每轮都注入，角色来自当前对话对象（不是可能过期的 live 快照）。
     * 明确告诉模型：这个人的身份、此人的长期记忆归属、绝不能把别人的信息混过来。
     * 全家庭关系图另由 [relationshipContextBlock] 提供（可共享的通讯录，不是个人记忆）。
     */
    fun roleContextBlock(roleId: String, fallbackName: String? = null): String {
        val role = resolveRole(roleId, fallbackName)
        if (role.isOwner) {
            return "【当前对话对象】机主（设备默认主用户）\n" +
                "你现在正在和机主本人说话。下面标注属于机主的长期记忆、收藏与偏好只属于机主；" +
                "不要把其他家庭成员的信息安到机主头上，也不要臆造关系。"
        }
        val profile = _profiles.value.firstOrNull { it.id == role.id }
        if (profile == null) {
            return "【当前对话对象】${role.name}（档案已删除，仅保留历史归属名）\n" +
                "你现在正在和 ${role.name} 说话；只依据本次对话作答，不要读取或套用其他家庭成员的个人记忆/档案。"
        }
        return buildString {
            appendLine("【当前对话对象】${profile.name}（已确认身份）")
            append("你正在和${profile.name}说话。")
            if (profile.realName.isNotBlank() || profile.birthDate.isNotBlank() || profile.gender.isNotBlank()) {
                append("（")
                append(listOfNotNull(
                    profile.realName.takeIf { it.isNotBlank() }?.let { "姓名 $it" },
                    profile.birthDate.takeIf { it.isNotBlank() }?.let { "出生 $it" },
                    profile.gender.takeIf { it.isNotBlank() }?.let { "性别 $it" },
                ).joinToString("、"))
                append("）")
            }
            appendLine()
            if (profile.personaNote.isNotBlank()) appendLine("身份备注：${profile.personaNote}")
            val rels = PersonGraph.relationsFor(profile.name, _profiles.value)
            if (rels.isNotEmpty()) {
                appendLine("此人的关系：" + rels.joinToString("；") { "${it.relation}=${it.target}" })
            }
            append(
                "交互指引：你是小源，正在和${profile.name}本人说话。下面标注属于${profile.name}的长期记忆、" +
                    "收藏与偏好只能用于${profile.name}；注意隔离不同家庭成员的个人属性，" +
                    "不要把别的成员的记忆或偏好混到${profile.name}头上；档案之外的人按陌生人处理，不要臆造关系。",
            )
        }.trim()
    }

    /** 最近一次有效声纹识别到的角色块（只用于设置页等展示；对话提示词必须传当前角色 id）。 */
    fun speakerContextBlock(): String {
        val live = _liveSpeaker.value ?: return ""
        if (System.currentTimeMillis() - live.updatedAt > ACTIVE_SPEAKER_HOLD_MS) return ""
        val roleId = live.speakerId ?: return ""
        return roleContextBlock(roleId)
    }

    /** 兼容旧调用：关系图 + 当前对话对象一并给出 */
    fun promptContextBlock(roleId: String = _activeRole.value.id, fallbackName: String? = null): String =
        listOf(relationshipContextBlock(), roleContextBlock(roleId, fallbackName))
            .filter { it.isNotBlank() }.joinToString("\n\n")
}
