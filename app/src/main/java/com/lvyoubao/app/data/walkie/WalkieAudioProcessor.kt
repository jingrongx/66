package com.lvyoubao.app.data.walkie

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 对讲机实时音频 HD 超清晰 DSP 处理器（纯标准 JVM，无平台依赖，可直接单元测试）。
 *
 * 针对三大痛点专项精修：
 * 1. **超清晰通透人声（解决发糊、发闷、听不清）**：
 *    - 级联去直流与高通滤波（~120Hz @ 16kHz），彻底切除轰鸣、喷麦风噪与低频嗡嗡声；
 *    - **人声清晰度增强（Presence Boost）**：适度激励 2kHz~6kHz 辅音/齿音频段，让字头清脆透亮、不再发闷；
 *    - **智能人声自动增益（Speech AGC）**：仅在说话期间将偏小声的设备平滑拉升至清晰目标响度，绝不放大安静底噪；
 *    - 软限幅防爆音，近距离大声说话也不削波破音。
 * 2. **消除“沙沙”底噪**：
 *    - 自适应底噪跟踪 + 软噪声门（快攻击 `0.78` 不吞字头，柔和释放 `0.22` 无抽吸感）。
 * 3. **抑制近距离回声与声学啸叫**：
 *    - 远端播放保护窗口（Echo Tail Guard）+ 动态抬高 VOX 门限；
 *    - 啸叫特征检测（高频高能量持续多帧），命中时瞬时压制增益打破正反馈环路。
 */
class WalkieAudioProcessor(
    private val sampleRate: Int = WalkieTalkieProtocol.SAMPLE_RATE,
) {
    /** 采集端两级高通（去直流 + 去低频闷音）状态 */
    private var txHp1PrevX = 0f
    private var txHp1PrevY = 0f
    private var txHp2PrevX = 0f
    private var txHp2PrevY = 0f

    /** 采集端清晰度增强（Pre-emphasis / Presence Boost）状态 */
    private var txEmphPrevX = 0f

    /** 播放端高通去闷与清晰度增强状态 */
    private var rxHpPrevX = 0f
    private var rxHpPrevY = 0f
    private var rxEmphPrevX = 0f

    /** 自适应底噪 RMS 估计（归一化 0..1） */
    @Volatile
    private var noiseFloor = 0.008f

    /** 软噪声门当前增益（0..1），平滑过渡防抽吸 */
    private var gateGain = 1f

    /** 智能人声 AGC 当前增益（0.5..3.2） */
    private var agcGain = 1.0f

    /** 啸叫连续命中帧计数 */
    private var howlStreak = 0

    /** 啸叫压制当前增益（0..1） */
    private var howlGain = 1f

    /** 最近一次检测到远端播放的时间戳（毫秒） */
    @Volatile
    private var lastRemotePlayAtMs = 0L

    /** 最近一次远端播放帧的 RMS（0..1） */
    @Volatile
    private var lastRemoteRms = 0f

    /**
     * 一阶高通系数：cutoff ≈ 120Hz @ 16kHz（切除直流、喷麦风噪与低频发闷能量）
     */
    private val hpAlpha = (1f / (2f * Math.PI.toFloat() * 120f)) /
        ((1f / (2f * Math.PI.toFloat() * 120f)) + (1f / sampleRate.toFloat()))

    /** 通知处理器本机刚播放了一帧远端语音（用于回声尾音抑制与 VOX 门限抬高） */
    fun markRemotePlayback(remotePcm: ByteArray, nowMs: Long = System.currentTimeMillis()) {
        lastRemotePlayAtMs = nowMs
        lastRemoteRms = computeRms(remotePcm)
    }

    /** 当前是否处于远端播放回声保护窗口内 */
    fun isEchoGuardActive(nowMs: Long = System.currentTimeMillis(), tailMs: Long = ECHO_TAIL_GUARD_MS): Boolean =
        lastRemotePlayAtMs > 0L && (nowMs - lastRemotePlayAtMs) in 0..tailMs

    /**
     * 根据远端播放状态动态返回当前 VOX 触发门限：
     * 远端正在发声或处于尾音窗口时大幅提高触发门槛，防止外放声音误触发自发自收啸叫。
     */
    fun effectiveVoxThreshold(
        baseThreshold: Float = WalkieTalkieEngine.VOX_THRESHOLD,
        nowMs: Long = System.currentTimeMillis(),
    ): Float {
        if (!isEchoGuardActive(nowMs, tailMs = 420L)) return baseThreshold
        return (baseThreshold + 0.16f + lastRemoteRms * 0.45f).coerceAtMost(0.75f)
    }

    /** 重置全部滤波器与状态 */
    fun reset() {
        txHp1PrevX = 0f
        txHp1PrevY = 0f
        txHp2PrevX = 0f
        txHp2PrevY = 0f
        txEmphPrevX = 0f
        rxHpPrevX = 0f
        rxHpPrevY = 0f
        rxEmphPrevX = 0f
        noiseFloor = 0.008f
        gateGain = 1f
        agcGain = 1.0f
        howlStreak = 0
        howlGain = 1f
        lastRemotePlayAtMs = 0L
        lastRemoteRms = 0f
    }

    /**
     * 处理采集端 PCM16 帧（小端序），返回超清晰处理后的 PCM 副本。
     */
    fun processTx(
        pcm: ByteArray,
        enabled: Boolean = true,
        strongAntiHowling: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): ByteArray {
        val count = pcm.size / 2
        if (count <= 0 || !enabled) return pcm.copyOf()

        val floats = FloatArray(count)
        var energySum = 0.0
        var zeroCrossings = 0
        var prevSign = 0

        // 1. 级联高通去闷（~120Hz）+ 轻量高频清晰度激励（Presence Boost）
        for (i in 0 until count) {
            val s = (((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xFF)).toShort()).toFloat() / 32768f

            val hp1 = hpAlpha * (txHp1PrevY + s - txHp1PrevX)
            txHp1PrevX = s
            txHp1PrevY = hp1

            val hp2 = hpAlpha * (txHp2PrevY + hp1 - txHp2PrevX)
            txHp2PrevX = hp1
            txHp2PrevY = hp2

            // 适度提升辅音清晰度（0.32 系数在 2~6kHz 带来约 +3dB~+4.5dB 清脆通透感）
            val bright = hp2 + TX_CLARITY_BOOST * (hp2 - txEmphPrevX)
            txEmphPrevX = hp2

            floats[i] = bright
            energySum += (bright * bright).toDouble()

            val sign = if (bright >= 0f) 1 else -1
            if (prevSign != 0 && sign != prevSign && abs(bright) > 0.008f) {
                zeroCrossings++
            }
            prevSign = sign
        }

        val rms = sqrt(energySum / count).toFloat()
        val zcr = zeroCrossings.toFloat() / count.toFloat()

        // 2. 自适应底噪跟踪
        if (rms < noiseFloor * 1.8f) {
            noiseFloor = (noiseFloor * 0.90f + rms * 0.10f).coerceIn(0.003f, 0.055f)
        } else if (rms < 0.045f && noiseFloor < rms) {
            noiseFloor = (noiseFloor * 0.992f + rms * 0.008f).coerceIn(0.003f, 0.055f)
        }

        // 3. 软噪声门（安静时段压低底噪，绝不硬切断）
        val gateThreshold = maxOf(0.018f, noiseFloor * 2.2f)
        val echoDuck = if (strongAntiHowling && isEchoGuardActive(nowMs)) {
            val echoThreshold = maxOf(gateThreshold, lastRemoteRms * 0.65f + 0.05f)
            if (rms < echoThreshold) 0.05f else 0.78f
        } else {
            1f
        }
        val targetGate = when {
            rms >= gateThreshold * 1.35f -> 1f
            rms <= gateThreshold * 0.65f -> 0.05f
            else -> {
                val ratio = (rms - gateThreshold * 0.65f) / (gateThreshold * 0.70f)
                0.05f + ratio * 0.95f
            }
        } * echoDuck

        // 攻击极快（防吞开口字头）、释放柔和（防沙沙尾噪与抽吸感）
        val gateCoeff = if (targetGate > gateGain) 0.78f else 0.22f
        gateGain += (targetGate - gateGain) * gateCoeff

        // 4. 啸叫特征检测与抑制
        val howlSuspected = strongAntiHowling && rms > 0.26f && zcr > 0.24f
        if (howlSuspected) {
            howlStreak = (howlStreak + 1).coerceAtMost(20)
            if (howlStreak >= 2) {
                howlGain = (howlGain * 0.28f).coerceAtLeast(0.04f)
            }
        } else {
            howlStreak = (howlStreak - 1).coerceAtLeast(0)
            if (howlStreak == 0) {
                howlGain = (howlGain + 0.08f).coerceAtMost(1f)
            }
        }

        // 5. 智能人声 AGC：仅在确定有人声且无啸叫时平滑补偿响度，小声设备也能听得清清楚楚
        val speakingClearly = rms >= gateThreshold * 1.35f && !howlSuspected && howlStreak == 0
        if (speakingClearly) {
            val desired = (TARGET_SPEECH_RMS / rms.coerceAtLeast(0.02f)).coerceIn(MIN_AGC_GAIN, MAX_AGC_GAIN)
            val rate = if (desired < agcGain) 0.35f else 0.14f // 大声快压防爆，小声稳拉防抽吸
            agcGain += (desired - agcGain) * rate
        } else if (rms < gateThreshold * 0.7f) {
            // 安静时缓慢回到 1.0，绝不放大纯底噪
            agcGain += (1.0f - agcGain) * 0.05f
        }

        val finalGain = (gateGain * agcGain * howlGain).coerceIn(0.0f, MAX_AGC_GAIN)

        // 6. 应用增益 + 软限幅防削波爆音 -> 输出 PCM16
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = softLimit(floats[i] * finalGain)
            val s = (v * 32767f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    /**
     * 处理播放端 PCM16 帧：去闷 + 轻微清晰度增强 + 音量饱满补偿 + 软限幅。
     */
    fun processRx(pcm: ByteArray, enabled: Boolean = true): ByteArray {
        val count = pcm.size / 2
        if (count <= 0 || !enabled) return pcm.copyOf()
        val out = ByteArray(count * 2)
        for (i in 0 until count) {
            val s = (((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xFF)).toShort()).toFloat() / 32768f
            val hp = hpAlpha * (rxHpPrevY + s - rxHpPrevX)
            rxHpPrevX = s
            rxHpPrevY = hp
            // 接收端轻度清晰度提亮 + 1.18 倍清晰响度余量，听起来干净通透不发闷
            val bright = (hp + RX_CLARITY_BOOST * (hp - rxEmphPrevX)) * 1.18f
            rxEmphPrevX = hp
            val v = softLimit(bright)
            val outS = (v * 32767f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (outS and 0xFF).toByte()
            out[i * 2 + 1] = ((outS shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun currentNoiseFloor(): Float = noiseFloor
    fun currentHowlGain(): Float = howlGain
    fun currentAgcGain(): Float = agcGain

    companion object {
        const val ECHO_TAIL_GUARD_MS = 280L
        const val TARGET_SPEECH_RMS = 0.24f
        const val MIN_AGC_GAIN = 0.55f
        const val MAX_AGC_GAIN = 3.2f
        const val TX_CLARITY_BOOST = 0.32f
        const val RX_CLARITY_BOOST = 0.16f

        /** 软限幅函数：0.78 以下线性无失真，超过部分平滑压缩绝不硬削波 */
        fun softLimit(x: Float): Float {
            val a = abs(x)
            if (a <= 0.78f) return x
            val sign = if (x >= 0f) 1f else -1f
            val excess = a - 0.78f
            return sign * (0.78f + 0.21f * (excess / (excess + 0.22f)))
        }

        fun computeRms(pcm: ByteArray): Float {
            val count = pcm.size / 2
            if (count <= 0) return 0f
            var sum = 0.0
            var i = 0
            while (i + 1 < pcm.size) {
                val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble() / 32768.0
                sum += s * s
                i += 2
            }
            return sqrt(sum / count).toFloat().coerceIn(0f, 1f)
        }
    }
}
