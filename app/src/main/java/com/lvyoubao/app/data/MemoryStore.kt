package com.lvyoubao.app.data

import android.content.Context
import com.lvyoubao.app.data.speaker.SpeakerRoles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 个人信息飞轮 v2（本地）：画像记忆 + 收藏的证据 + 偏好记录。
 * - 会话自动总结：攒够几句用户消息后由 AI 提取长期事实（住址、家人、口味、习惯、常用地点等），
 *   存为画像（PROFILE），提问时注入上下文——越用越懂用户
 * - 用户在回答卡上点「收藏」→ 存为证据（EVIDENCE）
 * - 观测版里标定的事实后续也进入这里
 * - 证据按关键词挑最相关的 3 条注入；画像整体注入
 * - 每条记忆都带 ownerId（机主 / 声纹档案 UUID）与 ownerName 快照：读、写、总结全部按角色隔离。
 *   旧数据没有 owner 字段时默认归「机主」（此前画像一直就是「关于用户」的单人记忆），不会丢。
 * 公共飞轮（匿名贡献公共池）需要用户明示同意，v1 先只做本地层。
 */
class MemoryStore(context: Context) {

    @kotlinx.serialization.Serializable
    data class MemoryEntry(
        val ts: Long,
        val kind: String,
        val title: String,
        val detail: String,
        val source: String = "",
        /** 记忆属于谁：机主 owner / 声纹档案 UUID。名字只用于展示，id 才是归属依据 */
        val ownerId: String = SpeakerRoles.OWNER_ID,
        val ownerName: String = SpeakerRoles.OWNER_NAME,
    ) {
        companion object {
            const val PROFILE = "PROFILE"
            const val EVIDENCE = "EVIDENCE"
            const val PREFERENCE = "PREFERENCE"
        }
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val file = File(context.filesDir, "memory.jsonl")
    private val mutex = Mutex()
    /** 画像总结串行化：普通/大字、灵动、全双工可能同时触发，不能让两路 AI 基于旧快照互相覆盖 */
    private val summaryMutex = Mutex()

    private val _entries = MutableStateFlow<List<MemoryEntry>>(emptyList())
    val entries: StateFlow<List<MemoryEntry>> = _entries.asStateFlow()

    private var lastTs = 0L

    /**
     * 唯一递增时间戳：同毫秒内连写多条（画像总结一次合并十几条）会拿到相同 ts，
     * 而我的记忆页用 ts 做 LazyColumn 的 key，重复 key 直接崩溃——必须保证单调唯一。
     */
    private fun nextTs(): Long {
        var t = System.currentTimeMillis()
        if (t <= lastTs) t = lastTs + 1
        lastTs = t
        return t
    }

    init {
        val loaded = runCatching {
            file.readLines().filter { it.isNotBlank() }
                .mapNotNull { runCatching { json.decodeFromString<MemoryEntry>(it) }.getOrNull() }
        }.getOrDefault(emptyList())
        // 修复历史数据：此前合并画像写入的条目可能带重复 ts（加载后立即重排并回写一次）
        val repaired = dedupeTs(loaded)
        _entries.value = repaired
        if (repaired != loaded) persist()
    }

    /** 重复 ts 依序重排（首个保留原值，后续递增补位），返回修复后的列表 */
    private fun dedupeTs(list: List<MemoryEntry>): List<MemoryEntry> {
        if (list.size < 2) return list
        val counts = HashMap<Long, Int>()
        var max = list.maxOf { it.ts }
        var changed = false
        val out = list.map { e ->
            val c = counts.getOrDefault(e.ts, 0)
            if (c == 0) {
                counts[e.ts] = 1
                e
            } else {
                max += 1
                changed = true
                e.copy(ts = max)
            }
        }
        lastTs = max
        return if (changed) out else list
    }

    suspend fun add(
        kind: String,
        title: String,
        detail: String,
        source: String = "",
        ownerId: String,
        ownerName: String = SpeakerRoles.OWNER_NAME,
    ) = mutex.withLock {
        val cleanOwnerId = SpeakerRoles.normalizeId(ownerId)
        val entry = MemoryEntry(
            ts = nextTs(),
            kind = kind,
            title = title.take(60),
            detail = detail.take(2000),
            source = source,
            ownerId = cleanOwnerId,
            ownerName = SpeakerRoles.normalizeName(ownerName),
        )
        _entries.value = (listOf(entry) + _entries.value).take(MAX_ENTRIES)
        persist()
        entry
    }

    suspend fun remove(ts: Long) = mutex.withLock {
        _entries.value = _entries.value.filter { it.ts != ts }
        persist()
    }

    /**
     * 按与查询的关键词重叠度挑最相关的若干条，拼成注入上下文；可排除已整体注入的 kind（如 PROFILE）避免重复。
     * 只读取 [ownerId] 本人的记忆，其他角色的收藏/证据一条都不注入。
     */
    fun relevantContext(
        query: String,
        ownerId: String,
        ownerName: String = SpeakerRoles.OWNER_NAME,
        limit: Int = 3,
        excludeKinds: Set<String> = emptySet(),
    ): String {
        if (_entries.value.isEmpty() || query.isBlank()) return ""
        val cleanOwnerId = SpeakerRoles.normalizeId(ownerId)
        val cleanOwnerName = SpeakerRoles.normalizeName(ownerName)
        val tokens = tokenize(query)
        if (tokens.isEmpty()) return ""
        val scored = _entries.value
            .filter { it.ownerId == cleanOwnerId }
            .filter { it.kind !in excludeKinds }
            .map { e ->
                val text = e.title + e.detail
                val hits = tokens.count { text.contains(it) }
                e to hits
            }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<MemoryEntry, Int>> { it.second }.thenByDescending { it.first.ts })
            .take(limit)
        if (scored.isEmpty()) return ""
        return buildString {
            appendLine("【${cleanOwnerName}本人的本地记忆/收藏】（以下每一条都属于${cleanOwnerName}，仅用于本次和${cleanOwnerName}的对话，可参考但注意时效）")
            scored.forEach { (e, _) ->
                appendLine("- ${e.title}：${e.detail.take(300)}${e.source.takeIf { it.isNotBlank() }?.let { "（来源：$it）" } ?: ""}")
            }
        }
    }

    /** 注入上下文的画像块：只取属于 [ownerId] 的长期事实，明确标注归谁，和证据的按需挑选互补 */
    fun profileContext(
        ownerId: String,
        ownerName: String = SpeakerRoles.OWNER_NAME,
        limit: Int = 10,
    ): String {
        val cleanOwnerId = SpeakerRoles.normalizeId(ownerId)
        val cleanOwnerName = SpeakerRoles.normalizeName(ownerName)
        val facts = _entries.value.filter { it.kind == MemoryEntry.PROFILE && it.ownerId == cleanOwnerId }
        if (facts.isEmpty()) return ""
        return buildString {
            appendLine("【关于${cleanOwnerName}的长期记忆】（每一条都属于${cleanOwnerName}本人，来自与${cleanOwnerName}的历史会话；与问题相关时自然利用，不必点破来源，绝不套用到其他人身上）")
            facts.take(limit).forEach { appendLine("- ${it.title}") }
        }
    }

    /**
     * 画像事实（热词词库的高权重语料：用户亲口说过的人名、地名、习惯叫法）。
     * 不传 ownerId 时返回全部角色（热词词库是全设备识别纠错用，不直接进入模型对话）；
     * 传给 AI 纠错/上下文时必须传该轮角色 id，只取这个人的事实。
     */
    fun profileFacts(ownerId: String? = null): List<String> =
        _entries.value
            .filter { it.kind == MemoryEntry.PROFILE && (ownerId == null || it.ownerId == SpeakerRoles.normalizeId(ownerId)) }
            .map { it.title }

    /** 合并声纹档案后把旧 id 的记忆一并转给新档案，避免记忆变孤儿。 */
    suspend fun reassignOwner(fromId: String, toId: String, toName: String) = mutex.withLock {
        if (fromId == toId) return@withLock
        val next = _entries.value.map { e ->
            if (e.ownerId == fromId) e.copy(ownerId = toId, ownerName = SpeakerRoles.normalizeName(toName)) else e
        }
        if (next != _entries.value) {
            _entries.value = next
            persist()
        }
    }

    /**
     * 会话总结：把一段对话交给 AI，提取/合并**这段会话所属角色**的长期事实。
     * 成功返回 true（无论是否有更新）；没配 Key、网络失败或提取不出内容返回 false。
     * AI 负责合并去重删过时；本地加两道保险——明显缩水时只增不删，24 小时内的新记忆不删。
     * 只读写该角色自己的画像：别的成员的事实既不进提示词，也不会被这次总结删改。
     */
    suspend fun updateProfileFromSession(session: ChatSession, settings: AiSettings): Boolean {
        if (settings.apiKey.isBlank()) return false
        val ownerId = SpeakerRoles.normalizeId(session.ownerId)
        val ownerName = SpeakerRoles.normalizeName(session.ownerName)
        val transcript = buildString {
            session.messages.filter { it.text.isNotBlank() }.takeLast(24).forEach { m ->
                when (m.role) {
                    "user" -> appendLine("${ownerName}：" + m.text.take(200))
                    "assistant" -> appendLine("小源：" + m.text.take(120))
                }
            }
        }
        if (transcript.isBlank()) return false

        // 串联所有入口的画像总结：同一角色的多路总结不能各拿旧清单竞态互相覆盖
        return summaryMutex.withLock {
            val existing = _entries.value.filter { it.kind == MemoryEntry.PROFILE && it.ownerId == ownerId }
            val prompt = buildString {
                appendLine("【要维护的记忆对象】${ownerName}（角色 id：${ownerId}）")
                appendLine("下面的对话只属于${ownerName}。你只维护${ownerName}一个人的长期记忆清单，不要混入其他家庭成员的信息。")
                appendLine()
                if (existing.isNotEmpty()) {
                    appendLine("【${ownerName}已有的记忆】")
                    existing.forEach { appendLine("- ${it.title}") }
                    appendLine()
                }
                appendLine("【${ownerName}的新对话】")
                append(transcript)
                appendLine()
                append(
                    "任务：输出更新后的、关于${ownerName}的完整记忆清单。仍成立的旧记忆原样保留，重复的合并，" +
                        "过时或被${ownerName}推翻的删除，对话里体现的新事实加进去。" +
                        "注意：已有记忆中${ownerName}的固定事实（住址城市、家人称呼、身体状况、核心偏好等）" +
                        "若新对话中未涉及，请务必原样保留，绝不要因为新对话没提就漏掉；" +
                        "只有${ownerName}在对话中明确推翻、纠正时才修改或删除。" +
                        "只提取${ownerName}明确表达的长期事实，不要编造、不要存一次性临时信息（比如本次去哪玩、临时问的问题）。" +
                        "每条一句话不超过30字，尽量写明主语是${ownerName}。最多15条。只输出 JSON 字符串数组，不要任何解释。",
                )
            }
            val body = AiClient(settings).chatPlain(
                listOf(
                    OutMessage(
                        "system",
                        "你是${ownerName}的私人记忆管家，只负责从与${ownerName}的对话里维护${ownerName}的长期事实清单，" +
                            "让助手越用越懂${ownerName}。不同角色的记忆必须隔离，只输出 JSON 字符串数组。",
                    ),
                    OutMessage("user", prompt),
                ),
                thinking = false,
            ).getOrElse { return@withLock false }

            val start = body.indexOf('[')
            val end = body.lastIndexOf(']')
            if (start < 0 || end <= start) return@withLock false
            val facts = runCatching { json.decodeFromString<List<String>>(body.substring(start, end + 1)) }
                .getOrNull()
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.take(15)
                ?: return@withLock false
            if (facts.isEmpty()) return@withLock false

            mergeProfile(facts, ownerId, ownerName)
            true
        }
    }

    /** 合并画像：只替换 [ownerId] 的 PROFILE，其他角色原样保留；明显缩水或24小时内太新的不删 */
    private suspend fun mergeProfile(
        facts: List<String>,
        ownerId: String,
        ownerName: String,
    ) = mutex.withLock {
        val now = System.currentTimeMillis()
        val current = _entries.value
        val next = mergeProfileEntries(current, facts, ownerId, ownerName, now) { nextTs() }
        if (next == current) return@withLock
        _entries.value = next
        persist()
    }

    /** 同一条事实判断：去标点空白后相等，或短的被长的完整包含（"用户住在抚州" vs "用户住在抚州市临川区"） */
    private fun sameFact(a: String, b: String): Boolean = sameFactText(a, b)

    private fun tokenize(query: String): List<String> {
        val cleaned = query.replace(Regex("[？?！!，,。.\\s（）()\"']"), " ")
        val words = cleaned.split(' ').filter { it.length >= 2 && it !in STOP_WORDS }.toMutableList()
        // 中文无空格分词：滑窗 2-gram 兜底
        val compact = cleaned.replace(" ", "")
        if (compact.length >= 2 && words.size < 3) {
            val grams = (0..compact.length - 2)
                .map { compact.substring(it, it + 2) }
                .filter { it !in STOP_WORDS }
            words.addAll(grams)
        }
        return words.distinct().take(20)
    }

    internal companion object {
        const val MAX_ENTRIES = 500
        const val PROFILE_MAX = 60
        const val DAY_MS = 24 * 3600_000L
        val STOP_WORDS = setOf(
            "这个", "那个", "什么", "怎么", "哪里", "还有", "可以", "我们", "你们", "他们",
            "现在", "时候", "应该", "可能", "就是", "但是", "然后", "如果", "因为", "所以",
            "附近", "大概", "多少", "一个", "一下", "不了", "没有", "是不是", "怎么样",
            "我想", "告诉", "知道", "请问", "帮我", "看看", "查询",
        )

        /** 同一条事实判断（纯函数，供单测）：去标点空白后相等，或短的被长的完整包含 */
        internal fun sameFactText(a: String, b: String): Boolean {
            val na = a.replace(Regex("[\\s，。、,.]"), "")
            val nb = b.replace(Regex("[\\s，。、,.]"), "")
            if (na == nb) return true
            return if (na.length <= nb.length) na.isNotEmpty() && nb.contains(na) else nb.isNotEmpty() && na.contains(nb)
        }

        /**
         * 纯函数版画像合并：只改 [ownerId] 的 PROFILE 条目，其他角色/收藏/证据原样保留。
         * 这里没有任何 Android 依赖，单测可直接验证“改爸爸的画像不会动妈妈”。
         */
        internal fun mergeProfileEntries(
            all: List<MemoryEntry>,
            facts: List<String>,
            ownerId: String,
            ownerName: String,
            now: Long,
            nextTs: () -> Long,
        ): List<MemoryEntry> {
            val existing = all.filter { it.kind == MemoryEntry.PROFILE && it.ownerId == ownerId }
            val onlyAdd = existing.size >= 4 && facts.size * 2 < existing.size
            val kept = existing.filter { e ->
                onlyAdd || (now - e.ts <= DAY_MS) || facts.any { sameFactText(it, e.title) }
            }
            val keptTitles = kept.map { it.title }
            val toAdd = facts.asSequence()
                .filter { f -> keptTitles.none { sameFactText(f, it) } }
                .distinct()
                .map {
                    MemoryEntry(
                        ts = nextTs(),
                        kind = MemoryEntry.PROFILE,
                        title = it.take(60),
                        detail = "",
                        source = "会话自动总结",
                        ownerId = ownerId,
                        ownerName = ownerName,
                    )
                }
                .toList()
            if (toAdd.isEmpty() && kept.size == existing.size) return all
            val untouched = all.filterNot { it.kind == MemoryEntry.PROFILE && it.ownerId == ownerId }
            val mergedOwnerProfiles = (kept + toAdd).sortedByDescending { it.ts }.take(PROFILE_MAX)
            return (untouched + mergedOwnerProfiles).sortedByDescending { it.ts }.take(MAX_ENTRIES)
        }
    }

    private fun persist() {
        runCatching {
            file.writeText(_entries.value.joinToString("\n") { json.encodeToString(it) })
        }
    }
}
