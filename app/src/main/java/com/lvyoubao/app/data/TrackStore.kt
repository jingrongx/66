package com.lvyoubao.app.data

import android.content.Context
import com.lvyoubao.app.data.observation.FatigueEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.round

/**
 * 感知轨迹点存储（JSONL，只存本机）：感知服务定位回调按节流规则落点，
 * 支持多日轨迹管理、按日汇总里程、导出 GPX 以及基于真实点位的足迹热力网格聚合。
 */
class TrackStore(context: Context) {

    @Serializable
    data class TrackPoint(val ts: Long, val lat: Double, val lon: Double)

    /** 单日轨迹汇总（由真实轨迹点计算得出） */
    data class TrackDaySummary(
        val dayKey: String,
        val label: String,
        val pointCount: Int,
        val distanceMeters: Float,
        val startTs: Long,
        val endTs: Long,
    )

    /** 热力图网格单元（由真实轨迹点密度聚合得出） */
    data class HeatCell(
        val lat: Double,
        val lon: Double,
        val count: Int,
        val intensity: Float,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val file = File(File(context.filesDir, "observation"), "track.jsonl")
    private val mutex = Mutex()

    private val _points = MutableStateFlow<List<TrackPoint>>(emptyList())
    val points: StateFlow<List<TrackPoint>> = _points.asStateFlow()

    init {
        _points.value = load()
    }

    private fun load(): List<TrackPoint> {
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines().filter { it.isNotBlank() }.mapNotNull { line ->
                runCatching { json.decodeFromString<TrackPoint>(line) }.getOrNull()
            }
        }.getOrDefault(emptyList()).takeLast(MAX_POINTS)
    }

    private fun rewriteFile(list: List<TrackPoint>) {
        runCatching {
            if (!file.exists()) file.parentFile?.mkdirs()
            val content = list.joinToString("\n") { json.encodeToString(it) }
            file.writeText(if (content.isEmpty()) "" else content + "\n")
        }
    }

    /** 追加一个轨迹点（内部已加锁；调用方自行节流） */
    suspend fun append(point: TrackPoint) = mutex.withLock {
        val next = (_points.value + point).takeLast(MAX_POINTS)
        _points.value = next
        runCatching {
            if (!file.exists()) file.parentFile?.mkdirs()
            file.appendText(json.encodeToString(point) + "\n")
        }
    }

    /** 获取某天的全部轨迹点（dayKey 格式 yyyy-MM-dd；null 表示全部） */
    fun pointsForDay(dayKey: String?): List<TrackPoint> {
        val all = _points.value
        if (dayKey.isNullOrBlank()) return all
        return all.filter { dayKeyOf(it.ts) == dayKey }
    }

    /** 删除指定日期的轨迹点并持久化 */
    suspend fun deleteDay(dayKey: String): Int = mutex.withLock {
        val before = _points.value
        val kept = before.filterNot { dayKeyOf(it.ts) == dayKey }
        val removed = before.size - kept.size
        if (removed > 0) {
            _points.value = kept
            rewriteFile(kept)
        }
        removed
    }

    /** 清空全部轨迹 */
    suspend fun clear() = mutex.withLock {
        _points.value = emptyList()
        runCatching { file.delete() }
    }

    companion object {
        const val MAX_POINTS = 15000
        private const val JUMP_FILTER_METERS = 2000f

        fun dayKeyOf(ts: Long): String =
            SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(ts))

        fun dayLabelOf(dayKey: String): String {
            val today = dayKeyOf(System.currentTimeMillis())
            val yesterday = dayKeyOf(System.currentTimeMillis() - 86_400_000L)
            return when (dayKey) {
                today -> "今天 ($dayKey)"
                yesterday -> "昨天 ($dayKey)"
                else -> dayKey
            }
        }

        /** 按日期倒序汇总真实轨迹点（过滤单步 >2km 的 GPS 跳变点，避免里程虚高） */
        fun summarizeByDay(points: List<TrackPoint>): List<TrackDaySummary> {
            if (points.isEmpty()) return emptyList()
            return points
                .groupBy { dayKeyOf(it.ts) }
                .entries
                .sortedByDescending { it.key }
                .map { (key, list) ->
                    val sorted = list.sortedBy { it.ts }
                    var dist = 0f
                    for (i in 1 until sorted.size) {
                        val a = sorted[i - 1]
                        val b = sorted[i]
                        val d = FatigueEngine.haversine(a.lat, a.lon, b.lat, b.lon)
                        if (d in 0f..JUMP_FILTER_METERS) dist += d
                    }
                    TrackDaySummary(
                        dayKey = key,
                        label = dayLabelOf(key),
                        pointCount = sorted.size,
                        distanceMeters = dist,
                        startTs = sorted.first().ts,
                        endTs = sorted.last().ts,
                    )
                }
        }

        /**
         * 基于真实轨迹点计算热力图网格单元。
         * gridSizeDeg 约 0.0005° ≈ 55m（城市街区尺度）。
         */
        fun computeHeatCells(
            points: List<TrackPoint>,
            gridSizeDeg: Double = 0.0005,
        ): List<HeatCell> {
            if (points.isEmpty() || gridSizeDeg <= 0.0) return emptyList()
            val buckets = HashMap<Pair<Long, Long>, Int>()
            points.forEach { p ->
                val gy = round(p.lat / gridSizeDeg).toLong()
                val gx = round(p.lon / gridSizeDeg).toLong()
                val key = gy to gx
                buckets[key] = (buckets[key] ?: 0) + 1
            }
            val maxCount = buckets.values.maxOrNull()?.coerceAtLeast(1) ?: 1
            return buckets.entries
                .sortedBy { it.value } // 低密度先画，高密度压在最上面
                .map { (key, count) ->
                    HeatCell(
                        lat = key.first * gridSizeDeg,
                        lon = key.second * gridSizeDeg,
                        count = count,
                        intensity = (count.toFloat() / maxCount.toFloat()).coerceIn(0f, 1f),
                    )
                }
        }
    }
}
