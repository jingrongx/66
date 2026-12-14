package com.lvyoubao.app.data

import android.content.Context
import com.lvyoubao.app.data.speaker.SpeakerRoles
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** 随手记：一句话 + 记录时间 + 当时位置（个人飞轮的叙事素材） */
@Serializable
data class QuickNote(
    val ts: Long,
    val text: String,
    val place: String = "",
    /** 随手记同样按对话角色归属（旧数据默认归机主）；游记/记忆搜索只取当前角色本人 */
    val ownerId: String = SpeakerRoles.OWNER_ID,
    val ownerName: String = SpeakerRoles.OWNER_NAME,
)

/** 随手记本地存储（JSONL，只存本机） */
class NoteStore(context: Context) {

    private val json = Json { ignoreUnknownKeys = true }
    private val file = File(File(context.filesDir, "notes"), "notes.jsonl")
    private val mutex = Mutex()

    private val _notes = MutableStateFlow<List<QuickNote>>(emptyList())
    val notes: StateFlow<List<QuickNote>> = _notes.asStateFlow()

    private var lastTs = 0L

    /** 唯一递增时间戳：随手记页用 ts 做 LazyColumn key，同毫秒重复 key 会崩 */
    private fun nextTs(): Long {
        var t = System.currentTimeMillis()
        if (t <= lastTs) t = lastTs + 1
        lastTs = t
        return t
    }

    init {
        _notes.value = load()
    }

    private fun load(): List<QuickNote> {
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines().filter { it.isNotBlank() }.mapNotNull { line ->
                runCatching { json.decodeFromString<QuickNote>(line) }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    suspend fun add(
        text: String,
        place: String = "",
        ownerId: String = SpeakerRoles.OWNER_ID,
        ownerName: String = SpeakerRoles.OWNER_NAME,
    ): QuickNote? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val note = QuickNote(
            ts = nextTs(),
            text = trimmed,
            place = place,
            ownerId = SpeakerRoles.normalizeId(ownerId),
            ownerName = SpeakerRoles.normalizeName(ownerName),
        )
        mutex.withLock {
            _notes.value = (_notes.value + note).takeLast(MAX_NOTES)
            runCatching {
                if (!file.exists()) file.parentFile?.mkdirs()
                file.appendText(json.encodeToString(note) + "\n")
            }
        }
        return note
    }

    suspend fun delete(ts: Long) = mutex.withLock {
        _notes.value = _notes.value.filterNot { it.ts == ts }
        rewrite()
    }

    private fun rewrite() {
        runCatching {
            val tmp = File(file.parentFile, "notes.jsonl.tmp")
            tmp.writeText(_notes.value.joinToString("") { json.encodeToString(it) + "\n" })
            tmp.renameTo(file) || (file.delete() && tmp.renameTo(file))
        }
    }

    companion object {
        const val MAX_NOTES = 2000
    }

    /** 合并声纹档案后把旧角色的随手记一并转给新档案 */
    suspend fun reassignOwner(fromId: String, toId: String, toName: String) = mutex.withLock {
        if (fromId == toId) return@withLock
        val next = _notes.value.map {
            if (it.ownerId == fromId) it.copy(ownerId = toId, ownerName = SpeakerRoles.normalizeName(toName)) else it
        }
        if (next != _notes.value) {
            _notes.value = next
            rewrite()
        }
    }
}
