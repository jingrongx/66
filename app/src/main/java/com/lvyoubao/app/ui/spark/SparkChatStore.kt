package com.lvyoubao.app.ui.spark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.lvyoubao.app.data.speaker.SpeakerRoles
import com.lvyoubao.app.data.LogStore
import com.lvyoubao.app.data.OutMessage
import com.lvyoubao.app.data.SessionMessage
import com.lvyoubao.app.data.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream

/**
 * 灵动模式会话仓库（进程内单例）：
 * 低内存设备上系统重建 Activity/ViewModel 时会话不丢（曾出现按住说话发出去、
 * 界面重建后「聊天」页变空的情况——消息原来挂在 ViewModel 上，一重建就归零）。
 * 进程被杀则随进程消失（灵动模式会话是轻量即时的，不做磁盘持久化）。
 */
object SparkChatStore {

    val messages = MutableStateFlow<List<SparkMessage>>(emptyList())

    // 供 LLM 的完整对话历史（OutMessage），与界面消息分开维护
    private val history = mutableListOf<OutMessage>()

    // 全双工一轮的幂等标记：同一轮被重复下发时只落一次（防「两条重复卡片」）
    private var lastTurnSig: String = ""
    private var lastTurnAt: Long = 0L
    private var lastAnswerText: String = ""
    private var lastAnswerAt: Long = 0L
    private var lastCommittedAsr: String = ""
    private var lastCommittedAt: Long = 0L


    // ---------- 与 SessionStore 打通（三种模式共用同一份会话数据）----------
    // 原则：三种模式只是界面不同，数据必须一致。灵动的历史以前只活在内存里，
    // 换模式看不到、进程一死就没了；现在写穿到 SessionStore 的「当前会话」。
    private var store: SessionStore? = null
    private var sessionId: String? = null
    private var boundOwnerId: String = SpeakerRoles.OWNER_ID
    private var boundOwnerName: String = SpeakerRoles.OWNER_NAME
    private var scope: CoroutineScope? = null
    private var appCtx: Context? = null
    /** 单消费者串行落库队列：严格按内存更新顺序写入 SessionStore，杜绝主线程/IO 线程并发反序 */
    private var persistQueue: Channel<suspend () -> Unit>? = null
    private var persistWorkerJob: Job? = null
    /** 当前这条 assistant 是否已经落库（流式只落一次，之后都是就地更新） */
    @Volatile
    private var assistantPersisted = false
    /** 流式正文写盘节流：每个 delta 都整库重写曾经是灵动模式卡顿与写放大的主因 */
    private var lastStreamPersistAt = 0L
    private var pendingStreamText: String? = null
    private var lastStreamPersistMs = 0L
    /** 每次 bind（换会话或 ViewModel 重建重挂）递增：旧 VM 遗留的阻塞 IO 回调据此全部失效 */
    private var generation: Long = 0L
    /**
     * 落库 worker 的生命周期跟进程走，不跟某个 ViewModel 走：
     * 页面/ViewModel 被系统重建时旧 viewModelScope 取消，但已入队的写盘操作仍会被这里排空。
     */
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 绑定到当前会话：把磁盘上的历史读进来，同时把 LLM 上下文也补齐 */
    @Synchronized
    fun bind(context: Context, sessionStore: SessionStore, sid: String, coroutineScope: CoroutineScope) {
        generation++
        // 换绑前先把旧会话节流窗口里最后一段正文交给旧队列（persistScope 保证它会被排空）
        val prevSid = sessionId
        val prevStore = store
        val prevQueue = persistQueue
        val prevScope = scope
        val pending = pendingStreamText
        if (!pending.isNullOrBlank() && prevSid != null && prevStore != null) {
            val flushOp: suspend () -> Unit = { prevStore.updateLastAssistant(prevSid, pending) }
            if (prevQueue == null || prevQueue.trySend(flushOp).isFailure) {
                prevScope?.launch { flushOp() }
            }
        }
        val sameBinding = prevSid == sid && prevStore === sessionStore
        appCtx = context.applicationContext
        store = sessionStore
        sessionId = sid
        scope = coroutineScope
        val bound = sessionStore.get(sid)
        boundOwnerId = SpeakerRoles.normalizeId(bound?.ownerId)
        boundOwnerName = SpeakerRoles.normalizeName(bound?.ownerName)
        lastStreamPersistAt = 0L
        pendingStreamText = null
        persistQueue?.close()
        // 不取消旧 worker：让已入队的旧会话落库操作（含最后一次回答）先排空再退出，
        // 只关闭 channel。新 worker 负责新会话；旧 worker 的 op 自带旧 sid，不会写错会话。
        val ch = Channel<suspend () -> Unit>(Channel.UNLIMITED)
        persistQueue = ch
        persistWorkerJob = persistScope.launch {
            for (op in ch) {
                runCatching { op() }
            }
        }
        if (sameBinding) {
            // 同一会话重新挂 worker/scope（如 ViewModel 重建）：保留内存里可能比磁盘更新的消息/LLM 历史，
            // 不要用尚未写完整的磁盘快照把刚收到的正文盖回去（pending 已交给旧队列排空）。
            return
        }
        lastStreamPersistMs = 0L
        val loaded = sessionStore.get(sid)?.messages.orEmpty()
        messages.value = loaded.map { it.toSpark() }
        history.clear()
        loaded.forEach { history += OutMessage(role = it.role, text = it.toChatText()) }
        assistantPersisted = loaded.lastOrNull()?.let { it.role == "assistant" && it.text.isNotBlank() } == true
        LogStore.log("spark", "会话已打通：载入 " + loaded.size + " 条历史（session=" + sid.take(8) + "）")
    }

    /** 当前绑定的会话 / 角色（只读，供角色切换与收藏归属判断） */
    @Synchronized fun boundSessionId(): String? = sessionId
    @Synchronized fun bindGeneration(): Long = generation
    /** 动态取当前会话归属：改名/合并后 SessionStore 已更新，不会被 bind 时的旧缓存带偏 */
    @Synchronized fun boundOwnerId(): String =
        sessionId?.let { sid -> store?.get(sid) }?.let { SpeakerRoles.normalizeId(it.ownerId) } ?: boundOwnerId
    @Synchronized fun boundOwnerName(): String =
        sessionId?.let { sid -> store?.get(sid) }?.let { SpeakerRoles.normalizeName(it.ownerName) } ?: boundOwnerName

    private fun enqueuePersist(op: suspend (SessionStore, String) -> Unit) {
        val sid = sessionId ?: return
        val st = store ?: return
        val ch = persistQueue
        if (ch != null) {
            ch.trySend { op(st, sid) }
        } else {
            scope?.launch { op(st, sid) }
        }
    }

    /** 会话消息 → 灵动界面消息（图片按 1/2 降采样解码，别把内存吃穿） */
    private fun SessionMessage.toSpark(): SparkMessage {
        val bitmaps = imagePaths.mapNotNull { path ->
            runCatching {
                val opt = BitmapFactory.Options().apply { inSampleSize = 2 }
                BitmapFactory.decodeFile(path, opt)
            }.getOrNull()
        }
        return SparkMessage(
            role = role,
            text = text,
            photos = bitmaps,
            mapCard = mapCard,
            hanziCard = hanziCard,
            speakerName = speakerName,
        )
    }

    /** 照片落盘（和普通模式共用 filesDir/sent_images，切模式互相看得到） */
    private fun savePhotos(photos: List<Bitmap>): List<String> {
        val ctx = appCtx ?: return emptyList()
        if (photos.isEmpty()) return emptyList()
        val dir = File(ctx.filesDir, "sent_images").apply { runCatching { mkdirs() } }
        return photos.mapNotNull { bmp ->
            runCatching {
                val f = File(dir, "spark_" + System.currentTimeMillis() + "_" + (0..999).random() + ".jpg")
                FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                f.absolutePath
            }.getOrNull()
        }
    }

    @Synchronized
    private fun persistAppend(msg: SparkMessage) {
        // assistant 的空占位不落库：请求失败/被打断时不能给历史留一张空卡
        if (msg.role == "assistant" && msg.text.isBlank()) {
            // 新追加的空占位尚未落库：后续首块正文应 append 新 assistant，而不是覆盖上一条
            assistantPersisted = false
            pendingStreamText = null
            return
        }
        // 追加新的 user/assistant 说明上一轮流式已结束或被新问题顶掉：
        // 遗留的节流正文不能晚些时候再 flush 到这条新消息上（会覆盖别人的回答）
        pendingStreamText = null
        val paths = savePhotos(msg.photos)
        assistantPersisted = msg.role == "assistant"
        val ts = System.currentTimeMillis()
        enqueuePersist { st, sid ->
            st.appendMessage(
                sid,
                SessionMessage(
                    role = msg.role,
                    text = msg.text,
                    hadImage = paths.isNotEmpty(),
                    imagePaths = paths,
                    ts = ts,
                    speakerName = msg.speakerName,
                ),
            )
        }
    }

    /** 流式正文就地更新到最后一条 assistant（没落过库就先落一条） */
    @Synchronized
    private fun persistAssistantText(text: String) {
        if (text.isBlank()) return
        if (assistantPersisted) {
            persistAssistantTextThrottled(text)
        } else {
            assistantPersisted = true
            lastStreamPersistAt = monoMs()
            val ts = System.currentTimeMillis()
            enqueuePersist { st, sid ->
                st.appendMessage(
                    sid,
                    SessionMessage(role = "assistant", text = text, ts = ts),
                )
            }
        }
    }

    /**
     * 流式正文节流落盘：首块立刻落一次（占位/断点可见），之后最多每 [STREAM_PERSIST_INTERVAL_MS]
     * 写一次最新全文；窗口内的中间态只留在内存/磁盘上一次写入里，终稿用 [finalizeLastAssistant] 强制落。
     */
    @Synchronized
    private fun persistAssistantTextThrottled(text: String) {
        val now = monoMs()
        if (now - lastStreamPersistAt < STREAM_PERSIST_INTERVAL_MS) {
            pendingStreamText = text
            return
        }
        lastStreamPersistAt = now
        lastStreamPersistMs++
        pendingStreamText = null
        enqueuePersist { st, sid -> st.updateLastAssistant(sid, text) }
    }

    /** 回答终稿/错误文案：把节流窗口里最后一次正文立刻落库（不丢末段） */
    @Synchronized
    fun finalizeLastAssistant(text: String) {
        val list = messages.value.toMutableList()
        if (list.isNotEmpty() && list.last().role == "assistant") {
            list[list.lastIndex] = list.last().copy(text = text)
            messages.value = list
        }
        if (text.isBlank()) return
        if (assistantPersisted) {
            lastStreamPersistAt = monoMs()
            lastStreamPersistMs++
            pendingStreamText = null
            enqueuePersist { st, sid -> st.updateLastAssistant(sid, text) }
        } else {
            persistAssistantText(text)
        }
    }

    /** 打断/换绑前把节流窗口内最后一段正文立刻交给当前会话的落库队列 */
    @Synchronized
    fun flushPendingAssistant() {
        val text = pendingStreamText ?: return
        pendingStreamText = null
        if (text.isBlank() || !assistantPersisted) return
        lastStreamPersistAt = monoMs()
        enqueuePersist { st, sid -> st.updateLastAssistant(sid, text) }
    }

    /** 把抓拍到的照片挂到最近一条 user 气泡上；若末尾非 user 返回 false 交由调用方先补一条 user */
    @Synchronized
    fun attachPhotosToLastUser(photos: List<Bitmap>): Boolean {
        if (photos.isEmpty()) return false
        val list = messages.value.toMutableList()
        val lastIdx = list.lastIndex
        if (lastIdx < 0 || list[lastIdx].role != "user") return false
        val prev = list[lastIdx]
        list[lastIdx] = prev.copy(photos = prev.photos + photos)
        messages.value = list
        val paths = savePhotos(photos)
        if (paths.isNotEmpty()) {
            enqueuePersist { st, sid ->
                st.attachImageToLastUser(sid, paths)
            }
        }
        return true
    }

    /** 复用或新建末尾助手占位（如 LOOK 抓拍期间“正在观察”复用进最终流式回答） */
    @Synchronized
    fun upsertAssistantPlaceholder(text: String) {
        val list = messages.value.toMutableList()
        val last = list.lastOrNull()
        if (last != null && last.role == "assistant") {
            list[list.lastIndex] = last.copy(text = text)
            messages.value = list
            if (text.isNotBlank()) persistAssistantText(text)
        } else {
            append(SparkMessage("assistant", text))
        }
    }

    /** 把工具带回的地图卡挂到最后一条回答上（内存 + 落库都做，切模式回来也还在） */
    @Synchronized
    fun attachMapCard(card: com.lvyoubao.app.data.MapCardData) {
        val list = messages.value.toMutableList()
        val idx = list.indexOfLast { it.role == "assistant" }
        if (idx < 0) return
        list[idx] = list[idx].copy(mapCard = card)
        messages.value = list
        enqueuePersist { st, sid -> st.attachMapCard(sid, card) }
    }

    @Synchronized
    fun append(msg: SparkMessage) {
        messages.value = (messages.value + msg).takeLast(40) // 上限防照片占内存
        persistAppend(msg)
    }

    /**
     * 通话链路的异步纠错回填：AI 纠错结果回来时，就地改写最后一条 user 气泡。
     * expected = 当时发出去的原稿；期间用户若又问了一句（最后一条 user 已不是那句），
     * 这次纠错就作废，绝不盖到别人的气泡上。
     */
    @Synchronized
    fun updateLastUser(expected: String, text: String) {
        val list = messages.value.toMutableList()
        val idx = list.indexOfLast { it.role == "user" }
        if (idx < 0 || list[idx].text != expected) return
        list[idx] = list[idx].copy(text = text)
        messages.value = list
        enqueuePersist { st, sid -> st.updateLastUser(sid, expected, text) }
    }

    @Synchronized
    fun updateLastAssistant(text: String) {
        val list = messages.value.toMutableList()
        if (list.isNotEmpty() && list.last().role == "assistant") {
            list[list.lastIndex] = list.last().copy(text = text)
            messages.value = list
        }
        persistAssistantText(text)
    }

    /**
     * 清掉历史里空白的 assistant 占位。请求先 append 一条空卡片再流式填字，
     * 若这次请求被新问题顶掉 / 超时没收尾，那条空卡片就永远停在「…」上——
     * 用户看到一串点点，会以为整个界面卡死了。
     */
    @Synchronized
    fun clearStalePlaceholders() {
        val list = messages.value
        if (list.none { it.role == "assistant" && it.text.isBlank() }) return
        messages.value = list.filterNot { it.role == "assistant" && it.text.isBlank() }
    }

    /** 去掉空白再做比较：豆包下发常带尾随空格/换行，直接 == 去不了重 */
    private fun norm(s: String) = s.filterNot { it.isWhitespace() }

    /**
     * 全双工通话的一轮落地（用户识别 + 小源回答）：
     * 通话界面自己没有会话流，挂断后到「聊天」里能回看，LLM 下一轮也带得上。
     *
     * 去重口径（同一个问题出现过两种下发，都会造成两张一样的卡）：
     * 1) 同一轮被整体重发（ASR 二次 final、TextDone 重发）→ 按 (识别|回答) 指纹幂等吞掉；
     * 2) 同一句话又来一条回答（20 秒内同一句识别，模型先垫一句再接正文、回答被拆成两段）
     *    → 并进上一张卡，user 行也不重复落；
     * 3) 除此之外都是新的一轮：user、assistant 成对落，缺一不可。
     *
     * [nowMs] 仅供单元测试注入时间；默认取当前时刻。
     */
    @Synchronized
    fun appendDuplexTurn(
        asr: String,
        answer: String,
        nowMs: Long = System.currentTimeMillis(),
        speakerName: String? = null,
    ) {
        if (asr.isBlank() && answer.isBlank()) return
        val now = nowMs
        val sig = norm(asr) + "\u0001" + norm(answer)
        // 一次性下发会在一两秒内重复到达，6 秒足够覆盖，又不会误吞「真的又问了一遍」
        if (sig == lastTurnSig && now - lastTurnAt < 6_000L) return
        lastTurnSig = sig
        lastTurnAt = now

        // 同一次说话又下发了另一条回答：合成同一张卡，绝不并排出现两张。
        val sameUtterance = asr.isNotBlank() &&
            lastCommittedAsr.isNotEmpty() &&
            lastCommittedAsr == norm(asr) &&
            now - lastCommittedAt < 20_000L

        // user 行只在「回答会并进上一张卡」时才省。以前按「界面最近 3 条里出现过同一句」去重，
        // 可界面气泡不等于历史：本机秒回先落了一张 assistant 卡把窗口挤偏，用户隔一阵把同一句话
        // 再问一遍（「现在几点了」连问三次），user 行被吞、回答照落，LLM 历史里就出现连续两条
        // assistant——之后每次文本问答都被服务商整条拒掉
        // （422 an assistant message should follow a user message），且这段坏历史一直留在会话里。
        if (asr.isNotBlank() && !sameUtterance) {
            append(SparkMessage(role = "user", text = asr, speakerName = speakerName))
            appendHistory(OutMessage(role = "user", text = asr))
        }
        if (answer.isNotBlank()) {
            if (sameUtterance) {
                val merged = mergeText(lastAnswerText, answer)
                lastAnswerText = merged
                lastAnswerAt = now
                replaceLastAssistant(merged)
            } else {
                appendAnswer(answer, now)
            }
            if (asr.isNotBlank()) {
                lastCommittedAsr = norm(asr)
                lastCommittedAt = now
            }
        }
    }

    /** 两段回答合成一张卡：后者是前者的延续就取后者，否则换行接上 */
    private fun mergeText(prev: String, next: String): String {
        val p = norm(prev)
        val n = norm(next)
        return when {
            p.isEmpty() -> next
            n.startsWith(p) -> next
            p.startsWith(n) -> prev
            else -> prev.trimEnd() + "\n" + next.trimStart()
        }
    }

    private fun appendAnswer(answer: String, now: Long) {
        val na = norm(answer)
        // 只跟「本轮刚落的回答」合并，避免把上一轮的回答误补全
        val recent = now - lastAnswerAt < 8_000L
        val prev = if (recent) norm(lastAnswerText) else ""
        when {
            recent && prev.isNotEmpty() && prev == na -> Unit            // 完全重复：只留一张卡
            recent && prev.isNotEmpty() && prev.startsWith(na) -> Unit   // 新的是旧的前缀：丢弃
            recent && prev.isNotEmpty() && na.startsWith(prev) -> {      // 分段下发：就地补全
                lastAnswerText = answer
                lastAnswerAt = now
                replaceLastAssistant(answer)
            }
            else -> {
                lastAnswerText = answer
                lastAnswerAt = now
                append(SparkMessage(role = "assistant", text = answer))
                appendHistory(OutMessage(role = "assistant", text = answer))
            }
        }
    }

    private fun replaceLastAssistant(text: String) {
        val list = messages.value.toMutableList()
        val idx = list.indexOfLast { it.role == "assistant" }
        if (idx < 0) return
        list[idx] = list[idx].copy(text = text)
        messages.value = list
        if (assistantPersisted) {
            lastStreamPersistAt = monoMs()
            pendingStreamText = null
            enqueuePersist { st, sid -> st.updateLastAssistant(sid, text) }
        } else {
            persistAssistantText(text)
        }
    }

    @Synchronized
    fun appendHistory(msg: OutMessage) {
        history.add(msg)
    }

    /** 从尾部往前按字符预算挑历史（48,000 字符），头两条必带 */
    @Synchronized
    fun historyBudget(budget: Int): List<OutMessage> {
        if (history.isEmpty()) return emptyList()
        var used = 0
        var count = 0
        for (msg in history.asReversed()) {
            val cost = msg.text.length + 100 + msg.images.size * 2000
            if (count >= 2 && used + cost > budget) break
            used += cost
            count++
        }
        return history.takeLast(count)
    }

    /** 单元测试专用：清空进程内状态（界面消息 / LLM 历史 / 去重标记），生产代码不要调 */
    @Synchronized
    internal fun resetForTest() {
        messages.value = emptyList()
        history.clear()
        lastTurnSig = ""
        lastTurnAt = 0L
        lastAnswerText = ""
        lastAnswerAt = 0L
        lastCommittedAsr = ""
        lastCommittedAt = 0L
        assistantPersisted = false
        lastStreamPersistAt = 0L
        lastStreamPersistMs = 0L
        pendingStreamText = null
    }

    private const val STREAM_PERSIST_INTERVAL_MS = 280L

    /** 单调时钟（纯 JVM 可用，单测不依赖 Android SystemClock） */
    private fun monoMs(): Long = System.nanoTime() / 1_000_000L
}
