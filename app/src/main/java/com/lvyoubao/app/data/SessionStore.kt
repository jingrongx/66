package com.lvyoubao.app.data

import android.content.Context
import com.lvyoubao.app.data.speaker.SpeakerRoles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** 会话里的一条消息（不持久化图片字节，只标记“带图” */
@kotlinx.serialization.Serializable
data class SessionMessage(
    val role: String,
    val text: String,
    val steps: List<String> = emptyList(),
    val action: String? = null,
    val violations: List<String> = emptyList(),
    val hadImage: Boolean = false,
    // 发送时压缩落盘的图片文件路径（filesDir/sent_images），供缩略图/看大图与下一轮随历史重发；旧消息为空
    val imagePaths: List<String> = emptyList(),
    val mapCard: MapCardData? = null,   // 地图卡：问路线/地点时由工具层捕获，会话里直接渲染
    val hanziCard: HanziCardData? = null, // 笔顺卡：问「某字怎么写」时本地生成，会话里渲染逐笔动画
    val speechText: String? = null,     // 自定义播报稿（如笔顺逐笔念）；为空=按正文/steps 朗读
    val ts: Long,
    // 来自豆包全双工实时语音通话：S2S 已原声播报，切回对话界面后禁止被自动朗读重复播报
    val fromDuplexCall: Boolean = false,
    // 端侧声纹识别出的说话人身份名称（空=未启用或未识别）
    val speakerName: String? = null,
    // 这条消息属于哪位对话角色：用户消息=说话人；助手消息=被答复的人。追加时自动从会话归属补齐。
    val ownerId: String? = null,
    val ownerName: String? = null,
) {
    /** 还原会话上下文中的完整正文（含要点步骤 steps 与行动建议 action，杜绝多轮对话丢失上下文） */
    fun toChatText(): String {
        if (role != "assistant") return text
        val hasSteps = steps.isNotEmpty()
        val hasAction = !action.isNullOrBlank()
        if (!hasSteps && !hasAction) return text
        return buildString {
            append(text.trim())
            if (hasSteps) {
                append("\n")
                steps.forEachIndexed { i, s ->
                    val trimmed = s.trim()
                    if (trimmed.isNotEmpty()) {
                        append("\n${i + 1}. $trimmed")
                    }
                }
            }
            if (hasAction) {
                append("\n\n👉 ${action.trim()}")
            }
        }
    }
}

@kotlinx.serialization.Serializable
data class ChatSession(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val messages: List<SessionMessage> = emptyList(),
    // 长会话滚动摘要（持久化，重启/杀进程不丢失）
    val summaryDroppedCount: Int = 0,
    val summaryText: String = "",
    // 已提取画像事实的用户提问条数（持久化，防重启后第1句就误触发总结）
    val summarizedUserCount: Int = 0,
    // 会话按角色隔离：每个角色各自一串会话，标题、历史、滚动摘要与画像计数都互不混用。
    // 旧会话没有这两个字段 → 默认归机主（此前全部历史/画像本来就被当成「用户」一人的）。
    val ownerId: String = SpeakerRoles.OWNER_ID,
    val ownerName: String = SpeakerRoles.OWNER_NAME,
)

/**
 * 会话存储：新建 / 删除 / 搜索 / 追加消息。
 * 全量 JSONL 持久化（会话量小），内存中维护 StateFlow。
 * “当前会话 ID”存在 SettingsRepository 的 DataStore 里。
 * 联动图片垃圾回收（GC）：删除会话/撤回截断/消息超限时清理对应的 sent_images 文件。
 */
class SessionStore(private val context: Context, private val repo: SettingsRepository) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val file = File(context.filesDir, "sessions.jsonl")
    private val mutex = Mutex()

    private val _sessions = MutableStateFlow<List<ChatSession>>(emptyList())
    val sessions: StateFlow<List<ChatSession>> = _sessions.asStateFlow()

    val currentSessionId: Flow<String?> = repo.currentSessionId

    init {
        val loaded = runCatching {
            file.readLines().filter { it.isNotBlank() }
                .mapNotNull { runCatching { json.decodeFromString<ChatSession>(it) }.getOrNull() }
                .sortedByDescending { it.updatedAt }
        }.getOrDefault(emptyList())
        // 旧导入（DeepSeek 时间戳只到秒）/旧版本可能留下同一会话重复 ts；
        // 会话列表用 ts 做 LazyColumn key，重复会直接崩，加载时像 MemoryStore 一样补齐严格递增。
        _sessions.value = loaded.map { s ->
            val fixed = normalizeMessageTimestamps(s.messages)
            if (fixed === s.messages) s else s.copy(messages = fixed)
        }
    }

    suspend fun create(
        ownerId: String = SpeakerRoles.OWNER_ID,
        ownerName: String = SpeakerRoles.OWNER_NAME,
    ): ChatSession = mutex.withLock {
        val now = System.currentTimeMillis()
        val session = ChatSession(
            id = UUID.randomUUID().toString(),
            title = "新的提问",
            createdAt = now,
            updatedAt = now,
            ownerId = SpeakerRoles.normalizeId(ownerId),
            ownerName = SpeakerRoles.normalizeName(ownerName),
        )
        _sessions.value = (listOf(session) + _sessions.value).take(MAX_SESSIONS)
        persist()
        repo.setCurrentSession(session.id)
        session
    }

    /** 某角色最近一次使用的会话（没有就返回 null）；切换对话对象时优先续上这个人的上次会话 */
    fun latestIdForOwner(ownerId: String): String? {
        val clean = SpeakerRoles.normalizeId(ownerId)
        return _sessions.value.filter { SpeakerRoles.normalizeId(it.ownerId) == clean }
            .maxByOrNull { it.updatedAt }?.id
    }

    /** 成员改了称呼后刷新该角色会话里展示用的名字快照；归属 id 不变，历史不会断链 */
    suspend fun updateOwnerName(ownerId: String, ownerName: String) = mutex.withLock {
        val cleanName = SpeakerRoles.normalizeName(ownerName)
        var changed = false
        _sessions.value = _sessions.value.map { s ->
            if (s.ownerId == ownerId && s.ownerName != cleanName) {
                changed = true
                s.copy(ownerName = cleanName)
            } else s
        }
        if (changed) persist()
    }

    /** 声纹档案合并后，把旧角色 id 的历史会话与其中的消息归属一并转给新档案（id 稳定，名字只更新快照） */
    suspend fun reassignOwner(fromId: String, toId: String, toName: String) = mutex.withLock {
        if (fromId == toId) return@withLock
        var changed = false
        _sessions.value = _sessions.value.map { s ->
            if (s.ownerId != fromId) s
            else {
                changed = true
                s.copy(
                    ownerId = toId,
                    ownerName = SpeakerRoles.normalizeName(toName),
                    messages = s.messages.map { m ->
                        if (m.ownerId == null || m.ownerId == fromId) m.copy(ownerId = toId, ownerName = toName) else m
                    },
                )
            }
        }.sortedByDescending { it.updatedAt }
        if (changed) persist()
    }

    suspend fun updateTitle(sessionId: String, newTitle: String) = mutex.withLock {
        val clean = newTitle.trim().lines().firstOrNull()?.trim()?.take(30).orEmpty()
        if (clean.isBlank()) return@withLock
        _sessions.value = _sessions.value.map { s ->
            if (s.id == sessionId) s.copy(title = clean, updatedAt = System.currentTimeMillis())
            else s
        }.sortedByDescending { it.updatedAt }
        persist()
    }

    suspend fun exportToZip(destFile: File): File = mutex.withLock {
        SessionBackup.exportToZip(context, _sessions.value, destFile)
    }

    suspend fun importFromStream(inputStream: java.io.InputStream): Int = mutex.withLock {
        val importedRaw = SessionBackup.importFromStream(context, inputStream)
        val imported = importedRaw.map { s ->
            val fixed = normalizeMessageTimestamps(s.messages)
            if (fixed === s.messages) s else s.copy(messages = fixed)
        }
        if (imported.isEmpty()) return@withLock 0
        val existingMap = _sessions.value.associateBy { it.id }.toMutableMap()
        imported.forEach { s ->
            val prev = existingMap[s.id]
            if (prev == null || s.messages.size >= prev.messages.size) {
                existingMap[s.id] = s
            }
        }
        _sessions.value = existingMap.values.sortedByDescending { it.updatedAt }.take(MAX_SESSIONS)
        persist()
        imported.size
    }

    suspend fun setCurrent(id: String) {
        repo.setCurrentSession(id)
    }

    suspend fun delete(id: String) = mutex.withLock {
        val target = _sessions.value.firstOrNull { it.id == id }
        val deadImages = target?.messages?.flatMap { it.imagePaths } ?: emptyList()
        _sessions.value = _sessions.value.filter { it.id != id }
        persist()
        repo.clearCurrentSessionIf(id)
        deleteImageFiles(deadImages)
    }

    suspend fun appendMessage(sessionId: String, message: SessionMessage) = mutex.withLock {
        var evictedImages = emptyList<String>()
        _sessions.value = _sessions.value.map { s ->
            if (s.id != sessionId) s
            else {
                // 归属在入口处从会话补齐：任何模式/任何入口追加进来的消息都不会变成「无主」。
                val owned = if (message.ownerId.isNullOrBlank()) {
                    message.copy(
                        ownerId = SpeakerRoles.normalizeId(s.ownerId),
                        ownerName = message.ownerName?.takeIf { it.isNotBlank() } ?: s.ownerName,
                    )
                } else message
                val nextMessages = appendOrdered(s.messages, owned, MAX_MESSAGES)
                if (s.messages.size + 1 > MAX_MESSAGES) {
                    val keptTs = nextMessages.mapTo(HashSet()) { it.ts }
                    evictedImages = s.messages.filter { it.ts !in keptTs }.flatMap { it.imagePaths }
                }
                val title = if (message.role == "user" && s.messages.none { it.role == "user" }) {
                    message.text.lineSequence().firstOrNull()?.take(24)?.ifBlank { "新的提问" } ?: "新的提问"
                } else s.title
                s.copy(messages = nextMessages, title = title, updatedAt = System.currentTimeMillis())
            }
        }.sortedByDescending { it.updatedAt }
        persist()
        deleteImageFiles(evictedImages)
    }

    /**
     * 把刚拍下的照片补充挂载到当前会话最后一条 user 消息上（用于看图提问/灵动同步落库）；
     * 若末尾消息不是 user，返回 false 让调用方在助手回答前先补一条 user 消息。
     */
    suspend fun attachImageToLastUser(sessionId: String, imagePaths: List<String>): Boolean = mutex.withLock {
        if (imagePaths.isEmpty()) return@withLock false
        var attached = false
        _sessions.value = _sessions.value.map { s ->
            if (s.id != sessionId) s
            else {
                val updated = attachImagesToLastUserMessage(s.messages, imagePaths)
                if (updated != null) {
                    attached = true
                    s.copy(messages = updated, updatedAt = System.currentTimeMillis())
                } else {
                    s
                }
            }
        }.sortedByDescending { it.updatedAt }
        if (attached) persist()
        attached
    }

    fun search(query: String): List<ChatSession> {
        val q = query.trim()
        if (q.isEmpty()) return _sessions.value
        return _sessions.value.filter { s ->
            s.title.contains(q, true) || s.messages.any { it.text.contains(q, true) }
        }
    }

    /**
     * 撤回：删除某条消息「及其后」的所有消息（用户消息卡片的编辑/重发用），
     * 按时间戳定位该条，保留它之前的部分。联动清理被丢弃消息附带的图片文件。
     */
    suspend fun truncateFrom(sessionId: String, ts: Long) = mutex.withLock {
        var deadImages = emptyList<String>()
        _sessions.value = _sessions.value.map { s ->
            if (s.id != sessionId) s
            else {
                val idx = s.messages.indexOfFirst { it.ts == ts }
                if (idx < 0) s
                else {
                    val dropped = s.messages.drop(idx)
                    deadImages = dropped.flatMap { it.imagePaths }
                    s.copy(messages = s.messages.take(idx), updatedAt = System.currentTimeMillis())
                }
            }
        }.sortedByDescending { it.updatedAt }
        persist()
        deleteImageFiles(deadImages)
    }

    /**
     * 就地更新最后一条 assistant 的正文（流式过程中会被反复调用）。
     * 灵动模式与普通/大字模式共用同一份会话数据后，流式文本也要落到同一个会话里，
     * 否则切模式回来只能看到半句话或者干脆看不到。
     */
    suspend fun updateLastAssistant(sessionId: String, text: String) = mutex.withLock {
        _sessions.value = _sessions.value.map { s ->
            if (s.id != sessionId) s
            else {
                val idx = s.messages.indexOfLast { it.role == "assistant" }
                if (idx < 0) s
                else s.copy(
                    messages = s.messages.toMutableList().also { it[idx] = it[idx].copy(text = text) },
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
        persist()
    }


    /**
     * 通话链路的异步纠错回填：AI 纠错结果回来时，就地改写最后一条 user 消息的正文。
     *
     * expected = 当时发出去的原稿。只有最后一条 user 的文本仍与之一致才改——期间用户若
     * 已经又问了一句，最后一条早就不是那句了，绝不能把纠错结果盖到别人的气泡上。
     */
    suspend fun updateLastUser(sessionId: String, expected: String, text: String) = mutex.withLock {
        var hit = false
        _sessions.value = _sessions.value.map { s ->
            if (s.id != sessionId) s
            else {
                val idx = s.messages.indexOfLast { it.role == "user" }
                if (idx < 0 || s.messages[idx].text != expected) s
                else {
                    hit = true
                    s.copy(
                        messages = s.messages.toMutableList().also { it[idx] = it[idx].copy(text = text) },
                        updatedAt = System.currentTimeMillis(),
                    )
                }
            }
        }
        if (hit) persist()
    }

    /** 给最后一条 assistant 挂地图卡（灵动模式的工具结果要和普通模式落到同一份数据里） */
    suspend fun attachMapCard(sessionId: String, card: MapCardData) = mutex.withLock {
        _sessions.value = _sessions.value.map { s ->
            if (s.id != sessionId) s
            else {
                val idx = s.messages.indexOfLast { it.role == "assistant" }
                if (idx < 0) s
                else s.copy(
                    messages = s.messages.toMutableList().also { it[idx] = it[idx].copy(mapCard = card) },
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
        persist()
    }

    /** 更新并持久化会话滚动摘要 */
    suspend fun updateSummary(sessionId: String, droppedCount: Int, summaryText: String) = mutex.withLock {        _sessions.value = _sessions.value.map { s ->
            if (s.id == sessionId) s.copy(summaryDroppedCount = droppedCount, summaryText = summaryText) else s
        }
        persist()
    }

    /** 更新并持久化已提取画像事实的用户提问条数 */
    suspend fun updateSummarizedUserCount(sessionId: String, count: Int) = mutex.withLock {
        _sessions.value = _sessions.value.map { s ->
            if (s.id == sessionId) s.copy(summarizedUserCount = count) else s
        }
        persist()
    }

    /** 网页端按时间戳精确删除指定单条/多条消息（不限末尾，联动图片 GC） */
    suspend fun replaceMessages(sessionId: String, messages: List<SessionMessage>) = mutex.withLock {
        val safeMessages = normalizeMessageTimestamps(messages)
        var deadImages = emptyList<String>()
        var changed = false
        _sessions.value = _sessions.value.map { s ->
            if (s.id != sessionId) s else {
                val oldTs = s.messages.map { it.ts }.toSet()
                val keptTs = safeMessages.map { it.ts }.toSet()
                deadImages = s.messages.filter { it.ts !in keptTs }.flatMap { it.imagePaths }
                changed = oldTs != keptTs || s.messages.size != safeMessages.size
                s.copy(messages = safeMessages, updatedAt = System.currentTimeMillis())
            }
        }.sortedByDescending { it.updatedAt }
        if (changed) {
            persist()
            deleteImageFiles(deadImages)
        }
    }

    fun get(id: String?): ChatSession? = _sessions.value.firstOrNull { it.id == id }

    /** 清理孤立图片：遍历 sent_images 目录，删除未被任何存活会话引用的文件 */
    fun cleanOrphanImages() {
        runCatching {
            val dir = File(context.filesDir, "sent_images")
            if (!dir.exists() || !dir.isDirectory) return@runCatching
            val referenced = _sessions.value.asSequence()
                .flatMap { it.messages.asSequence() }
                .flatMap { it.imagePaths.asSequence() }
                .map { File(it).name }
                .toSet()
            val now = System.currentTimeMillis()
            dir.listFiles()?.forEach { f ->
                // 保留 30 分钟内创建的文件（防刚选好还未发送的图片被误删）
                if (f.isFile && f.name !in referenced && (now - f.lastModified() > 30 * 60_000L)) {
                    f.delete()
                }
            }
        }
    }

    private fun deleteImageFiles(paths: List<String>) {
        if (paths.isEmpty()) return
        runCatching {
            paths.forEach { path ->
                val f = File(path)
                if (f.exists()) f.delete()
            }
        }
    }

    // ---------- 持久化：单写者 + 合并写（全量编码/写盘挪出主线程） ----------
    //
    // 以前每次 append/title/updateLastAssistant/updateSummary 都在调用者线程同步全量
    // 编码所有会话并重写 sessions.jsonl——灵动模式流式每个 delta 一次，全落在主线程上，
    // 长会话时直接卡帧；普通模式一轮也要重写 2~5 次。现在内存 StateFlow 仍同步更新（读取
    // 永远是最新），磁盘写由 IO 单写者合并：连续变化只编码写盘最新快照，代价 O(1) 次写。
    // 牺牲最多一次不跨进程的毫秒级落盘窗口；进程被杀前已完成的轮次仍可能已在写盘队列中。
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val persistGate = Any()
    private var persistVersion = 0L
    private var persistScheduled = false

    /** 可在测试/退出时等待落盘；正常链路不调用（写盘不再阻塞用户交互） */
    internal suspend fun awaitPersisted() {
        while (true) {
            val idle = synchronized(persistGate) { !persistScheduled }
            if (idle) return
            kotlinx.coroutines.delay(10)
        }
    }

    private fun persist() {
        synchronized(persistGate) {
            persistVersion++
            if (persistScheduled) return
            persistScheduled = true
        }
        persistScope.launch {
            try {
                while (true) {
                    val (version, snapshot) = synchronized(persistGate) { persistVersion to _sessions.value }
                    writeSnapshot(snapshot)
                    synchronized(persistGate) {
                        if (persistVersion == version) {
                            persistScheduled = false
                            return@launch
                        }
                    }
                }
            } catch (_: Throwable) {
                // 写失败保底：内存状态还在，下一次写操作会重新触发全量写
                synchronized(persistGate) { persistScheduled = false }
            }
        }
    }

    private fun writeSnapshot(sessions: List<ChatSession>) {
        runCatching {
            val text = sessions.joinToString("\n") { json.encodeToString(it) }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }
    }

    internal companion object {
        const val MAX_SESSIONS = 100
        const val MAX_MESSAGES = 200

        /** 按追加顺序合并消息并保证时间戳严格递增、不超过上限 */
        internal fun appendOrdered(
            existing: List<SessionMessage>,
            message: SessionMessage,
            maxMessages: Int = MAX_MESSAGES,
        ): List<SessionMessage> {
            val safeTs = maxOf(message.ts, (existing.lastOrNull()?.ts ?: 0L) + 1L)
            val normalizedMsg = if (safeTs == message.ts) message else message.copy(ts = safeTs)
            return (existing + normalizedMsg).takeLast(maxMessages)
        }

        /** 若最后一条是 user 消息，将新图片附到该条消息中；否则返回 null */
        internal fun attachImagesToLastUserMessage(
            existing: List<SessionMessage>,
            imagePaths: List<String>,
        ): List<SessionMessage>? {
            if (imagePaths.isEmpty()) return null
            val lastIdx = existing.lastIndex
            if (lastIdx < 0 || existing[lastIdx].role != "user") return null
            val updated = existing.toMutableList()
            val prev = updated[lastIdx]
            updated[lastIdx] = prev.copy(
                hadImage = true,
                imagePaths = (prev.imagePaths + imagePaths).distinct(),
            )
            return updated
        }

        /**
         * 会话内消息时间戳保证严格递增唯一：重复/倒退的 ts 顺延补齐（顺序不变）。
         * DeepSeek 导入时间戳只有秒级精度时，同一秒内的 user/assistant 会重复——这里是修复入口。
         */
        internal fun normalizeMessageTimestamps(messages: List<SessionMessage>): List<SessionMessage> {
            if (messages.size < 2) return messages
            var prev = Long.MIN_VALUE
            var changed = false
            val out = ArrayList<SessionMessage>(messages.size)
            for (m in messages) {
                val ts = if (m.ts > prev) m.ts else {
                    changed = true
                    prev + 1
                }
                prev = ts
                out += if (ts == m.ts) m else m.copy(ts = ts)
            }
            return if (changed) out else messages
        }
    }
}
