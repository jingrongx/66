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
    )

    companion object {
        private const val FILE_NAME = "voiceprints.json"
        const val MAX_SAMPLES_PER_SPEAKER = 5
        const val MAX_SPEAKERS = 12
        /** 多轮对话里若未新识别到其他人或说话太短，保留上次确认身份的时间窗口（10 分钟） */
        private const val ACTIVE_SPEAKER_HOLD_MS = 10 * 60_000L
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val file = File(context.filesDir, FILE_NAME)
    private val mutex = Mutex()

    private val _profiles = MutableStateFlow<List<VoiceprintProfile>>(emptyList())
    val profiles: StateFlow<List<VoiceprintProfile>> = _profiles.asStateFlow()

    private val _liveSpeaker = MutableStateFlow<LiveSpeakerStatus?>(null)
    val liveSpeaker: StateFlow<LiveSpeakerStatus?> = _liveSpeaker.asStateFlow()

    init {
        _profiles.value = loadFromDisk()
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
    ): Result<VoiceprintProfile> = mutex.withLock {
        val cleanName = name.trim().take(12)
        if (cleanName.isBlank()) return Result.failure(IllegalArgumentException("成员称呼不能为空"))
        val norm = VoiceprintMatcher.l2Normalize(rawEmbedding)
            ?: return Result.failure(IllegalArgumentException("声音特征无效，请重新大声清楚录制"))

        val now = System.currentTimeMillis()
        val vec = norm.toList()
        val cur = _profiles.value.toMutableList()
        val existingIdx = cur.indexOfFirst { it.name == cleanName }
        val updated = if (existingIdx >= 0) {
            val old = cur[existingIdx]
            val mergedEmbs = (old.embeddings + listOf(vec)).takeLast(MAX_SAMPLES_PER_SPEAKER)
            old.copy(
                personaNote = personaNote?.trim()?.take(80) ?: old.personaNote,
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
                embeddings = listOf(vec),
                createdAt = now,
                updatedAt = now,
            ).also { cur.add(0, it) }
        }
        _profiles.value = cur
        persistLocked()
        _liveSpeaker.value = LiveSpeakerStatus(
            speakerName = updated.name,
            personaNote = updated.personaNote,
            score = 1f,
            hint = "已记住声纹：${updated.name}",
            updatedAt = now,
        )
        Result.success(updated)
    }

    suspend fun updatePersonaNote(id: String, note: String) = mutex.withLock {
        val now = System.currentTimeMillis()
        _profiles.value = _profiles.value.map {
            if (it.id == id) it.copy(personaNote = note.trim().take(80), updatedAt = now) else it
        }
        persistLocked()
        val curLive = _liveSpeaker.value
        val edited = _profiles.value.firstOrNull { it.id == id }
        if (curLive != null && edited != null && curLive.speakerName == edited.name) {
            _liveSpeaker.value = curLive.copy(personaNote = edited.personaNote)
        }
    }

    suspend fun remove(id: String) = mutex.withLock {
        val target = _profiles.value.firstOrNull { it.id == id }
        _profiles.value = _profiles.value.filter { it.id != id }
        persistLocked()
        if (target != null && _liveSpeaker.value?.speakerName == target.name) {
            _liveSpeaker.value = null
        }
    }

    suspend fun clearAll() = mutex.withLock {
        _profiles.value = emptyList()
        persistLocked()
        _liveSpeaker.value = null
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
                    personaNote = outcome.profile.personaNote,
                    score = outcome.score,
                    isAmbiguous = false,
                    hint = "${outcome.profile.name} (${(outcome.score * 100).toInt()}%)",
                    updatedAt = now,
                )
            }
            is VoiceprintMatcher.MatchOutcome.Ambiguous -> {
                _liveSpeaker.value = LiveSpeakerStatus(
                    speakerName = null,
                    score = outcome.topScore,
                    isAmbiguous = true,
                    hint = "声音接近 ${outcome.topName}/${outcome.secondName}",
                    updatedAt = now,
                )
            }
            is VoiceprintMatcher.MatchOutcome.Unknown -> {
                _liveSpeaker.value = LiveSpeakerStatus(
                    speakerName = null,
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

    /** 构造注入大模型的当前说话人上下文说明 */
    fun promptContextBlock(): String {
        val live = _liveSpeaker.value ?: return ""
        val name = live.speakerName?.takeIf { it.isNotBlank() } ?: return ""
        if (System.currentTimeMillis() - live.updatedAt > ACTIVE_SPEAKER_HOLD_MS) return ""
        val pct = (live.score * 100).toInt().coerceIn(50, 99)
        return buildString {
            appendLine("【当前说话人身份】（端侧离线声纹识别，相似度 ${pct}%）")
            if (live.personaNote.isNotBlank()) {
                appendLine("说话人：$name（身份备注：${live.personaNote}）")
            } else {
                appendLine("说话人：$name")
            }
            append(
                "交互指引：请自然贴合当前说话人的身份与称呼作答（如有身份备注请优先遵循语气和深浅）；" +
                    "注意隔离不同家庭成员的个人属性，不要把别的成员的记忆混到 $name 头上。",
            )
        }
    }
}
