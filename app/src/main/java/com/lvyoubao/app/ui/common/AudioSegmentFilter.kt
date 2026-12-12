package com.lvyoubao.app.ui.common

import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 语音段上传前端侧质检与头尾静音精确裁切（纯 Kotlin，可 100% JVM 单测）：
 * 1. 用 20ms 短帧分析电平分布（峰值、90 分位 p90Db、有效近场人声总时长、有效均值信噪比），
 *    杜绝单个噼啪杂音脉冲算出假高 SNR 强行上传长达十几秒静音的问题；
 * 2. 若挂载了端侧 Silero VAD 概率曲线（32ms 窗），同步剔除非人声背景噪声与微弱远场电视声；
 * 3. 对通过质检的片段精确裁剪多余首尾静音（头留 180ms 起音、尾留 220ms 尾音），
 *    直接减小上传体积并避免 ASR 模型在尾段静音上幻觉出「嗯嗯嗯」。
 */
object AudioSegmentFilter {

    const val SAMPLE_RATE = 16_000
    private const val FRAME_MS = 20
    private const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000 // 320

    data class Config(
        /** 最低有效语音总时长（毫秒），小于此值视为噪声脉冲直接拦截 */
        val minActiveSpeechMs: Int = 160,
        /** 近场对话最低峰值电平门槛（dBFS），过滤极弱远场电视/背景呢喃 */
        val minPeakDb: Float = -30.5f,
        /** 第 90 百分位电平门槛（dBFS），过滤单帧噼啪撞击带来的伪高 SNR */
        val minP90Db: Float = -37.5f,
        /** 活跃语音相对底噪的最低平均信噪比（dB） */
        val minMeanSnrDb: Float = 9.0f,
        /** 单帧入选「活跃人声」相对底噪的最小抬升（dB） */
        val frameActiveMarginDb: Float = 10.0f,
        /** 单帧入选「活跃人声」的绝对电平下限（dBFS） */
        val frameActiveFloorDb: Float = -38.5f,
        /** 当提供 Silero VAD 概率数组时，帧必须满足最小 VAD 概率（除非电平极清晰高出底噪） */
        val minVadProb: Float = 0.32f,
        /** Silero VAD 可用时，全段至少要有多少毫秒达到模型语音门槛（拦截机械/刮擦纯噪声） */
        val minVadSpeechMs: Int = 120,
        /** 裁切保留头部前摇静音（毫秒） */
        val leadPadMs: Int = 180,
        /** 裁切保留尾部余音（毫秒） */
        val tailPadMs: Int = 220,
    )

    data class Metrics(
        val durationMs: Int,
        val peakDb: Float,
        val p90Db: Float,
        val activeMs: Int,
        val voicedMeanDb: Float,
        val activeSnrDb: Float,
        val vadMaxProb: Float?,
        val vadSpeechMs: Int?,
    )

    sealed class Outcome {
        data class Accepted(
            val trimmedPcm16: ShortArray,
            val metrics: Metrics,
            val trimmedDurationMs: Int,
        ) : Outcome()

        data class Rejected(
            val reason: String,
            val metrics: Metrics,
        ) : Outcome()
    }

    /**
     * 执行音频段质量检测与头尾裁切。
     * @param pcm16 16kHz 单声道 PCM16 原始采样
     * @param noiseFloorDb 进入本段语音时测量到的环境底噪 dBFS
     * @param vadWindowProbs 可选：Silero VAD 512 点（32ms）每窗输出概率
     * @param vadWindowSamples 概率窗大小（默认 512）
     */
    fun analyzeAndTrim(
        pcm16: ShortArray,
        noiseFloorDb: Float,
        vadWindowProbs: FloatArray? = null,
        vadWindowSamples: Int = SileroVadGate.WINDOW_SAMPLES,
        config: Config = Config(),
    ): Outcome {
        val totalFrames = pcm16.size / FRAME_SAMPLES
        val durationMs = (pcm16.size * 1000L / SAMPLE_RATE).toInt()
        if (totalFrames < 4) {
            val emptyMetrics = Metrics(durationMs, -120f, -120f, 0, -120f, 0f, null, null)
            return Outcome.Rejected("录音过短(${durationMs}ms)", emptyMetrics)
        }

        val frameDbs = FloatArray(totalFrames)
        var peakDb = -120f
        for (f in 0 until totalFrames) {
            val db = frameDb(pcm16, f * FRAME_SAMPLES, FRAME_SAMPLES)
            frameDbs[f] = db
            if (db > peakDb) peakDb = db
        }

        val sorted = frameDbs.sortedArray()
        val p90Idx = ((sorted.size - 1) * 0.90f).roundToInt().coerceIn(0, sorted.lastIndex)
        val p90Db = sorted[p90Idx]

        // 将 32ms VAD 窗概率映射到每个 20ms 能量帧中心点
        val hasVad = vadWindowProbs != null && vadWindowProbs.isNotEmpty()
        fun vadAtFrame(frameIdx: Int): Float {
            if (!hasVad) return 1f
            val centerSample = frameIdx * FRAME_SAMPLES + FRAME_SAMPLES / 2
            val wIdx = (centerSample / vadWindowSamples).coerceIn(0, vadWindowProbs!!.lastIndex)
            return vadWindowProbs[wIdx]
        }

        val activeGateDb = maxOf(noiseFloorDb + config.frameActiveMarginDb, config.frameActiveFloorDb)
        val trimGateDb = maxOf(noiseFloorDb + 7f, config.frameActiveFloorDb - 3.5f)

        var activeFrames = 0
        var activeEnergyDbSum = 0f
        var vadSpeechFrames = 0
        var vadMaxProb = if (hasVad) 0f else -1f
        var firstKeep = -1
        var lastKeep = -1

        for (f in 0 until totalFrames) {
            val db = frameDbs[f]
            val prob = if (hasVad) vadAtFrame(f) else 1f
            if (hasVad && prob > vadMaxProb) vadMaxProb = prob
            if (hasVad && prob >= config.minVadProb && db >= trimGateDb) {
                vadSpeechFrames++
            }
            // 活跃帧必须满足能量抬头，且（无 VAD 模型或 VAD 认可人声或超高近场电平）
            val energyHit = db >= activeGateDb
            val vadHit = !hasVad || prob >= config.minVadProb || db >= noiseFloorDb + 28f
            if (energyHit && vadHit) {
                activeFrames++
                activeEnergyDbSum += db
            }
            if (db >= trimGateDb && (!hasVad || prob >= 0.25f || db >= activeGateDb)) {
                if (firstKeep < 0) firstKeep = f
                lastKeep = f
            }
        }

        val activeMs = activeFrames * FRAME_MS
        val voicedMeanDb = if (activeFrames > 0) activeEnergyDbSum / activeFrames else peakDb
        val effectiveNoise = noiseFloorDb.coerceIn(-90f, -15f)
        val activeSnrDb = (voicedMeanDb - effectiveNoise).coerceAtLeast(0f)
        val vadSpeechMs = if (hasVad) vadSpeechFrames * FRAME_MS else null

        val metrics = Metrics(
            durationMs = durationMs,
            peakDb = peakDb,
            p90Db = p90Db,
            activeMs = activeMs,
            voicedMeanDb = voicedMeanDb,
            activeSnrDb = activeSnrDb,
            vadMaxProb = if (hasVad) vadMaxProb else null,
            vadSpeechMs = vadSpeechMs,
        )

        val failReason = when {
            peakDb < config.minPeakDb -> "音量过弱(peak=${peakDb.toInt()}dB)"
            p90Db < config.minP90Db -> "有效声占比过低(p90=${p90Db.toInt()}dB)"
            activeMs < config.minActiveSpeechMs -> "有效发音太短(${activeMs}ms)"
            activeSnrDb < config.minMeanSnrDb -> "活跃信噪比不足(${activeSnrDb.toInt()}dB)"
            hasVad && (vadSpeechMs ?: 0) < config.minVadSpeechMs -> "VAD未检出人声(${vadSpeechMs}ms,max=${String.format("%.2f", vadMaxProb)})"
            firstKeep < 0 || lastKeep < firstKeep -> "未定位到有效语音边界"
            else -> null
        }

        if (failReason != null) {
            return Outcome.Rejected(failReason, metrics)
        }

        val leadFrames = (config.leadPadMs / FRAME_MS).coerceAtLeast(0)
        val tailFrames = (config.tailPadMs / FRAME_MS).coerceAtLeast(0)
        val startFrame = (firstKeep - leadFrames).coerceAtLeast(0)
        val endFrame = (lastKeep + tailFrames).coerceAtMost(totalFrames - 1)
        val startSample = startFrame * FRAME_SAMPLES
        val endSampleExclusive = ((endFrame + 1) * FRAME_SAMPLES).coerceAtMost(pcm16.size)
        val trimmed = pcm16.copyOfRange(startSample, endSampleExclusive)
        val trimmedMs = (trimmed.size * 1000L / SAMPLE_RATE).toInt()
        return Outcome.Accepted(trimmed, metrics, trimmedMs)
    }

    /** 将 16kHz ShortArray 编码为带标准 44 字节 WAV 头的数据 */
    fun pcm16ToWav(pcm16: ShortArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val byteCount = pcm16.size * 2
        val total = 36 + byteCount
        val out = ByteArray(44 + byteCount)
        fun le32(off: Int, v: Int) {
            out[off] = (v and 0xFF).toByte()
            out[off + 1] = (v ushr 8 and 0xFF).toByte()
            out[off + 2] = (v ushr 16 and 0xFF).toByte()
            out[off + 3] = (v ushr 24 and 0xFF).toByte()
        }
        fun le16(off: Int, v: Int) {
            out[off] = (v and 0xFF).toByte()
            out[off + 1] = (v ushr 8 and 0xFF).toByte()
        }
        out[0] = 'R'.code.toByte(); out[1] = 'I'.code.toByte(); out[2] = 'F'.code.toByte(); out[3] = 'F'.code.toByte()
        le32(4, total)
        out[8] = 'W'.code.toByte(); out[9] = 'A'.code.toByte(); out[10] = 'V'.code.toByte(); out[11] = 'E'.code.toByte()
        out[12] = 'f'.code.toByte(); out[13] = 'm'.code.toByte(); out[14] = 't'.code.toByte(); out[15] = ' '.code.toByte()
        le32(16, 16)
        le16(20, 1)
        le16(22, 1)
        le32(24, sampleRate)
        le32(28, sampleRate * 2)
        le16(32, 2)
        le16(34, 16)
        out[36] = 'd'.code.toByte(); out[37] = 'a'.code.toByte(); out[38] = 't'.code.toByte(); out[39] = 'a'.code.toByte()
        le32(40, byteCount)
        var pos = 44
        for (s in pcm16) {
            val v = s.toInt()
            out[pos++] = (v and 0xFF).toByte()
            out[pos++] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    /** 从标准 16bit PCM WAV 字节流中读出 ShortArray（自动跳过扩展 chunk 查找 data 块） */
    fun readWavPcm16(wavBytes: ByteArray): ShortArray? {
        if (wavBytes.size < 44) return null
        if (wavBytes[0] != 'R'.code.toByte() || wavBytes[1] != 'I'.code.toByte() ||
            wavBytes[2] != 'F'.code.toByte() || wavBytes[3] != 'F'.code.toByte()
        ) return null
        var offset = 12
        while (offset + 8 <= wavBytes.size) {
            val id = String(wavBytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = (wavBytes[offset + 4].toInt() and 0xFF) or
                ((wavBytes[offset + 5].toInt() and 0xFF) shl 8) or
                ((wavBytes[offset + 6].toInt() and 0xFF) shl 16) or
                ((wavBytes[offset + 7].toInt() and 0xFF) shl 24)
            offset += 8
            if (id == "data") {
                val safeBytes = chunkSize.coerceAtLeast(0).coerceAtMost(wavBytes.size - offset)
                val count = safeBytes / 2
                return ShortArray(count) { i ->
                    val lo = wavBytes[offset + i * 2].toInt() and 0xFF
                    val hi = wavBytes[offset + i * 2 + 1].toInt()
                    ((hi shl 8) or lo).toShort()
                }
            }
            offset += chunkSize + (chunkSize and 1)
        }
        return null
    }

    private fun frameDb(pcm: ShortArray, start: Int, len: Int): Float {
        var sum = 0.0
        for (i in start until start + len) {
            val v = pcm[i].toDouble()
            sum += v * v
        }
        val rms = sqrt(sum / len)
        return (20.0 * log10(rms / 32768.0 + 1e-6)).toFloat()
    }
}
