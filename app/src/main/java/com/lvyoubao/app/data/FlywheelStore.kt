package com.lvyoubao.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import kotlin.math.round

/**
 * 公共信息飞轮 —— 本地脱敏待贡献池。
 *
 * 设计约束：
 * 1) 默认关闭，必须由用户在设置页明示授权（flywheelEnabled = true）才允许入池。
 * 2) 当前版本无公共后端，所有记录仅保存于本机 `flywheel/queue.jsonl`，绝不静默外传。
 * 3) 入池前强制执行脱敏：剔除手机号、身份证号、邮箱、精确坐标（仅保留约 1km 粗网格）。
 */
class FlywheelStore(context: Context) {

    @Serializable
    data class FlywheelEntry(
        val id: String,
        val ts: Long,
        val category: String,      // 路线避坑 / 营业变化 / 交通实况 / 推荐体验
        val summary: String,       // 已脱敏摘要
        val city: String = "",     // 粗粒度城市名
        val coarseLat: Double? = null,
        val coarseLon: Double? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val file = File(File(context.filesDir, "flywheel"), "queue.jsonl")
    private val mutex = Mutex()

    private val _entries = MutableStateFlow<List<FlywheelEntry>>(emptyList())
    val entries: StateFlow<List<FlywheelEntry>> = _entries.asStateFlow()

    init {
        _entries.value = load()
    }

    private fun load(): List<FlywheelEntry> {
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines().filter { it.isNotBlank() }.mapNotNull { line ->
                runCatching { json.decodeFromString<FlywheelEntry>(line) }.getOrNull()
            }
        }.getOrDefault(emptyList()).takeLast(MAX_ENTRIES)
    }

    private fun rewriteFile(list: List<FlywheelEntry>) {
        runCatching {
            if (!file.exists()) file.parentFile?.mkdirs()
            val text = list.joinToString("\n") { json.encodeToString(it) }
            file.writeText(if (text.isEmpty()) "" else text + "\n")
        }
    }

    /**
     * 向本机脱敏待贡献池追加一条记录。
     * @param authorized 用户是否已在设置页明示授权开启公共信息飞轮
     * @return 成功则返回脱敏后的记录，未授权或内容为空则返回 Failure
     */
    suspend fun enqueue(
        authorized: Boolean,
        category: String,
        rawSummary: String,
        lat: Double? = null,
        lon: Double? = null,
        city: String = "",
    ): Result<FlywheelEntry> = mutex.withLock {
        if (!authorized) {
            return@withLock Result.failure(IllegalStateException("请先开启「公共信息飞轮」明示授权开关"))
        }
        val clean = sanitizeText(rawSummary)
        if (clean.length < 4) {
            return@withLock Result.failure(IllegalArgumentException("脱敏后的有效内容至少 4 个字"))
        }
        val coarse = if (lat != null && lon != null && (lat != 0.0 || lon != 0.0)) {
            coarseCoord(lat, lon)
        } else null
        val entry = FlywheelEntry(
            id = UUID.randomUUID().toString(),
            ts = System.currentTimeMillis(),
            category = category.trim().ifBlank { "路线体验" }.take(16),
            summary = clean.take(240),
            city = sanitizeText(city).take(24),
            coarseLat = coarse?.first,
            coarseLon = coarse?.second,
        )
        val next = (_entries.value + entry).takeLast(MAX_ENTRIES)
        _entries.value = next
        runCatching {
            if (!file.exists()) file.parentFile?.mkdirs()
            file.appendText(json.encodeToString(entry) + "\n")
        }
        Result.success(entry)
    }

    suspend fun remove(id: String) = mutex.withLock {
        val next = _entries.value.filterNot { it.id == id }
        _entries.value = next
        rewriteFile(next)
    }

    suspend fun clear() = mutex.withLock {
        _entries.value = emptyList()
        runCatching { file.delete() }
    }

    /** 导出全部脱敏记录为 JSON 文件（供后续接入后端或人工审核分享） */
    fun exportJsonFile(context: Context): File? {
        val list = _entries.value
        if (list.isEmpty()) return null
        return runCatching {
            val dir = File(context.filesDir, "exports").apply { mkdirs() }
            val out = File(dir, "flywheel_sanitized_${System.currentTimeMillis()}.json")
            val pretty = Json { prettyPrint = true }
            out.writeText(pretty.encodeToString(list))
            out
        }.getOrNull()
    }

    companion object {
        const val MAX_ENTRIES = 500
        private val PHONE_REGEX = Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")
        private val ID_CARD_REGEX = Regex("(?<!\\d)\\d{17}[0-9Xx](?!\\d)")
        private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        private val EXACT_COORD_REGEX = Regex("(-?\\d{1,3}\\.\\d{4,})\\s*[,，]\\s*(-?\\d{1,3}\\.\\d{4,})")

        /**
         * 严格脱敏：移除手机号、身份证号、邮箱与精确经纬度字符串。
         */
        fun sanitizeText(raw: String): String = raw
            .trim()
            .replace(ID_CARD_REGEX, "[证件已脱敏]")
            .replace(PHONE_REGEX, "[手机号已脱敏]")
            .replace(EMAIL_REGEX, "[邮箱已脱敏]")
            .replace(EXACT_COORD_REGEX, "[坐标已模糊]")
            .replace(Regex("\\s+"), " ")
            .trim()

        /**
         * 将精确 GPS 坐标量化到 0.01°（约 1 公里）粗网格，保护个人行踪隐私。
         */
        fun coarseCoord(lat: Double, lon: Double): Pair<Double, Double> =
            (round(lat * 100.0) / 100.0) to (round(lon * 100.0) / 100.0)
    }
}
