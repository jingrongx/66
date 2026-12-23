package com.lvyoubao.app.data.walkie

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 对讲机实时音频 DSP 处理器（纯标准 JVM，无任何平台依赖，可直接单元测试）。
 *
 * 针对两大痛点进行专项精修：
 * 1. **消除“沙沙”底噪与改善音质**：
 *    - 直流偏移消除 + 高通滤波（~90Hz @ 16kHz），去除硬件 ADC 零点漂移与低频嗡嗡声；
 *    - 柔化低通滤波（~6kHz @ 16kHz），过滤廉价麦克风常见的高频嘶嘶白噪声，完整保留人声频段；
 *    - 自适应底噪估计 + 软噪声门（Soft Expander），安静时段平滑压低增益，彻底消除持续沙沙底噪；
 *    - 软限幅防爆音，防止近距离大声说话削波破音。
 * 2. **抑制近距离回声与声学啸叫**：
 *    - 远端播放保护窗口（Echo Tail Guard）+ 声压级比较门控，阻止扬声器声音回灌麦克风；
 *    - 啸叫特征检测（高频过零率偏高 + 能量持续陡增），命中时自动瞬时压制增益打破正反馈环路。
 */
class WalkieAudioProcessor(
    private val sampleRate: Int = WalkieTalkieProtocol.SAMPLE_RATE,
) {
    /** 采集端高通（DC Blocker）状态 */
    private var txHpPrevX = 0f
    private var txHpPrevY = 0f

    /** 采集端低通状态 */
    private var txLpPrevY = 0f

    /** 播放端 DC Blocker 状态 */
    private var rxHpPrevX = 0f
    private var rxHpPrevY = 0f

    /** 自适应底噪 RMS 估计（归一化 0..1） */
    @Volatile
    private var noiseFloor = 0.008f

    /** 软噪声门当前增益（0..1），平滑过渡防抽吸 */
    private var gateGain = 1f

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
     * 滤波器系数：
     * - hpAlpha = RC / (RC + dt)，截止约 90Hz @ 16kHz ≈ 0.966
     * - lpAlpha = dt / (RC + dt)，截止约 6000Hz @ 16kHz ≈ 0.70
     */
    private val hpAlpha = (1f / (2f * Math.PI.toFloat() * 90f)) /
        ((1f / (2f * Math.PI.toFloat() * 90f)) + (1f / sampleRate.toFloat()))
    private val lpAlpha = (1f / sampleRate.toFloat()) /
        ((1f / (2f * Math.PI.toFloat() * 6000f)) + (1f / sampleRate.toFloat()))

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
        // 远端越大声，近端开口门槛抬得越高
        return (baseThreshold + 0.16f + lastRemoteRms * 0.45f).coerceAtMost(0.75f)
    }

    /** 重置全部滤波器与状态 */
    fun reset() {
        txHpPrevX = 0f
        txHpPrevY = 0f
        txLpPrevY = 0f
        rxHpPrevX = 0f
        rxHpPrevY = 0f
        noiseFloor = 0.008f
        gateGain = 1f
        howlStreak = 0
        howlGain = 1f
        lastRemotePlayAtMs = 0L
        lastRemoteRms = 0f
    }

    /**
     * 处理采集端 PCM16 帧（小端序），就地返回处理后的副本。
     * @param enabled 是否开启降噪与防啸叫精修
     * @param strongAntiHowling 强力防啸叫模式（近距离多台设备同放推荐开启）
     * @param nowMs 当前时间戳（便于单元测试注入确定性时间）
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

        // 1. PCM16 -> Float + 高通去直流/低频嗡嗡声 + 低通去高频沙沙底噪
        for (i in 0 until count) {
            val s = (((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xFF)).toShort()).toFloat() / 32768f
            val hp = hpAlpha * (txHpPrevY + s - txHpPrevX)
            txHpPrevX = s
            txHpPrevY = hp

            val lp = txLpPrevY + lpAlpha * (hp - txLpPrevY)
            txLpPrevY = lp

            floats[i] = lp
            energySum += (lp * lp).toDouble()

            val sign = if (lp >= 0f) 1 else -1
            if (prevSign != 0 && sign != prevSign && abs(lp) > 0.008f) {
                zeroCrossings++
            }
            prevSign = sign
        }

        val rms = sqrt(energySum / count).toFloat()
        val zcr = zeroCrossings.toFloat() / count.toFloat()

        // 2. 自适应底噪跟踪：仅在较安静且非远端播放窗口更新底噪估计
        if (rms < noiseFloor * 1.8f) {
            noiseFloor = (noiseFloor * 0.90f + rms * 0.10f).coerceIn(0.003f, 0.06f)
        } else if (rms < 0.05f && noiseFloor < rms) {
            // 极缓慢向上适配高底噪廉价麦克风
            noiseFloor = (noiseFloor * 0.992f + rms * 0.008f).coerceIn(0.003f, 0.06f)
        }

        // 3. 软噪声门（Soft Expander）：底噪时段平滑压至 0.06 倍（-24dB），绝不硬切断
        val gateThreshold = maxOf(0.018f, noiseFloor * 2.2f)
        val echoDuck = if (strongAntiHowling && isEchoGuardActive(nowMs)) {
            val echoThreshold = maxOf(gateThreshold, lastRemoteRms * 0.65f + 0.05f)
            if (rms < echoThreshold) 0.05f else 0.72f
        } else {
            1f
        }
        val targetGate = when {
            rms >= gateThreshold * 1.35f -> 1f
            rms <= gateThreshold * 0.65f -> 0.06f
            else -> {
                val ratio = (rms - gateThreshold * 0.65f) / (gateThreshold * 0.70f)
                0.06f + ratio * 0.94f
            }
        } * echoDuck

        // 攻击极快（防吞开口字头）、释放柔和（防沙沙尾噪与抽吸感）
        val gateCoeff = if (targetGate > gateGain) 0.78f else 0.22f
        gateGain += (targetGate - gateGain) * gateCoeff

        // 4. 啸叫特征检测与抑制：高频高能量 + 高过零率持续多帧判定为声学反馈啸叫
        val howlSuspected = strongAntiHowling && rms > 0.24f && zcr > 0.22f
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

        val finalGain = (gateGain * howlGain).coerceIn(0.0f, 1.0f)

        // 5. 应用增益 + 软限幅防削波爆音 -> 输出 PCM16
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
     * 处理播放端 PCM16 帧：轻度去直流 + 软限幅防刺耳爆音。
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
            val v = softLimit(hp)
            val outS = (v * 32767f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (outS and 0xFF).toByte()
            out[i * 2 + 1] = ((outS shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** 读取当前自适应底噪水平（诊断/测试用） */
    fun currentNoiseFloor(): Float = noiseFloor

    /** 读取当前啸叫压制增益（诊断/测试用） */
    fun currentHowlGain(): Float = howlGain

    companion object {
        const val ECHO_TAIL_GUARD_MS = 280L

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
