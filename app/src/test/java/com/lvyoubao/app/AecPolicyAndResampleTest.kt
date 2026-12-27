package com.lvyoubao.app

import com.lvyoubao.app.data.duplex.AecManager
import com.lvyoubao.app.data.duplex.SoftwareAec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 验证回声消除（AEC）策略矩阵、多采样率参考降采样以及长队列延迟对齐回声消除效果。
 */
class AecPolicyAndResampleTest {

    @Test
    fun `智能模式决策_原生支持硬件AEC走通信链路`() {
        val plan = AecManager.resolvePlan(
            mode = AecManager.MODE_AUTO,
            isZhuoyi = false,
            isLandscapeRobot = false,
            hasExternalOutput = false,
            speakerphone = true,
            hwDeclared = true,
            hwUnreliable = false,
            isDuplex = false,
        )
        assertTrue(plan.useCommunicationRoute)
        assertTrue(plan.enableHardwareAec)
        assertFalse(plan.enableSoftwareAec)
        assertTrue(plan.allowSpeakerBargeIn)
    }

    @Test
    fun `智能模式决策_硬件AEC失效或未声明自动切媒体外放与软件AEC`() {
        val noHw = AecManager.resolvePlan(
            mode = AecManager.MODE_AUTO,
            isZhuoyi = false,
            isLandscapeRobot = false,
            hasExternalOutput = false,
            speakerphone = true,
            hwDeclared = false,
            hwUnreliable = false,
        )
        assertFalse(noHw.useCommunicationRoute)
        assertFalse(noHw.enableHardwareAec)
        assertTrue(noHw.enableSoftwareAec)
        assertTrue(noHw.allowSpeakerBargeIn)

        val leaked = AecManager.resolvePlan(
            mode = AecManager.MODE_AUTO,
            isZhuoyi = false,
            isLandscapeRobot = false,
            hasExternalOutput = false,
            speakerphone = true,
            hwDeclared = true,
            hwUnreliable = true,
        )
        assertFalse(leaked.useCommunicationRoute)
        assertFalse(leaked.enableHardwareAec)
        assertTrue(leaked.enableSoftwareAec)
        assertTrue(leaked.allowSpeakerBargeIn)

        val robot = AecManager.resolvePlan(
            mode = AecManager.MODE_AUTO,
            isZhuoyi = false,
            isLandscapeRobot = true,
            hasExternalOutput = false,
            speakerphone = true,
            hwDeclared = true,
            hwUnreliable = false,
        )
        assertFalse(robot.useCommunicationRoute)
        assertFalse(robot.enableHardwareAec)
        assertTrue(robot.enableSoftwareAec)
        assertFalse(robot.allowSpeakerBargeIn)
    }

    @Test
    fun `智能模式决策_卓易通免提绕过通信通路启用软件AEC`() {
        val plan = AecManager.resolvePlan(
            mode = AecManager.MODE_AUTO,
            isZhuoyi = true,
            isLandscapeRobot = false,
            hasExternalOutput = false,
            speakerphone = true,
            hwDeclared = true,
            hwUnreliable = false,
            isDuplex = true,
        )
        assertFalse(plan.useCommunicationRoute)
        assertFalse(plan.enableHardwareAec)
        assertTrue(plan.enableSoftwareAec)
        assertTrue(plan.allowSpeakerBargeIn)
    }

    @Test
    fun `强制软件AEC与关闭模式决策准确`() {
        val sw = AecManager.resolvePlan(
            mode = AecManager.MODE_SOFTWARE,
            isZhuoyi = false,
            isLandscapeRobot = false,
            hasExternalOutput = false,
            speakerphone = true,
            hwDeclared = true,
            hwUnreliable = false,
        )
        assertFalse(sw.useCommunicationRoute)
        assertFalse(sw.enableHardwareAec)
        assertTrue(sw.enableSoftwareAec)
        assertTrue(sw.allowSpeakerBargeIn)

        val off = AecManager.resolvePlan(
            mode = AecManager.MODE_OFF,
            isZhuoyi = false,
            isLandscapeRobot = false,
            hasExternalOutput = false,
            speakerphone = true,
            hwDeclared = true,
            hwUnreliable = false,
        )
        assertFalse(off.useCommunicationRoute)
        assertFalse(off.enableHardwareAec)
        assertFalse(off.enableSoftwareAec)
        assertFalse(off.allowSpeakerBargeIn)
    }

    @Test
    fun `听筒与耳机场景策略正确`() {
        val earpiece = AecManager.resolvePlan(
            mode = AecManager.MODE_SOFTWARE,
            isZhuoyi = false,
            isLandscapeRobot = false,
            hasExternalOutput = false,
            speakerphone = false,
            hwDeclared = true,
            hwUnreliable = false,
        )
        assertTrue(earpiece.useCommunicationRoute)
        assertFalse(earpiece.enableSoftwareAec)

        val headset = AecManager.resolvePlan(
            mode = AecManager.MODE_SOFTWARE,
            isZhuoyi = false,
            isLandscapeRobot = false,
            hasExternalOutput = true,
            speakerphone = true,
            hwDeclared = true,
            hwUnreliable = false,
        )
        assertFalse(headset.enableSoftwareAec)
        assertTrue(headset.allowSpeakerBargeIn)
    }

    @Test
    fun `48k和24k立体声降采样到16k采样数与幅值正确`() {
        // 48kHz 单声道 60ms = 2880 samples → 16kHz 960 samples
        val s48 = ByteArray(2880 * 2)
        for (i in 0 until 2880) {
            val v = (sin(2.0 * Math.PI * 500.0 * i / 48000.0) * 10000).toInt().toShort()
            s48[i * 2] = (v.toInt() and 0xFF).toByte()
            s48[i * 2 + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
        }
        val out48 = AecManager.downsampleTo16kShorts(s48, 0, s48.size, 48_000, 1)
        assertEquals(960, out48.size)

        // 24kHz 双声道 30ms = 720 frames → 16kHz 480 samples
        val s24 = ByteArray(720 * 4)
        for (i in 0 until 720) {
            val v = 8000.toShort()
            for (c in 0 until 2) {
                val base = (i * 2 + c) * 2
                s24[base] = (v.toInt() and 0xFF).toByte()
                s24[base + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
            }
        }
        val out24 = AecManager.downsampleTo16kShorts(s24, 0, s24.size, 24_000, 2)
        assertEquals(480, out24.size)
        assertEquals(8000, out24[10].toInt())
    }

    @Test
    fun `带长播放队列与复合语音波形时SoftwareAec正序对齐有效抑制回声`() {
        val aec = SoftwareAec(useNative = false)
        val frame = 320
        val totalFrames = 140
        // 合成多频复合信号（非单频周期波，能检验时间轴方向是否正确）
        val far = ShortArray(frame * totalFrames) { i ->
            val v = sin(2.0 * Math.PI * 310.0 * i / 16000.0) * 6000.0 +
                sin(2.0 * Math.PI * 830.0 * i / 16000.0) * 4500.0 +
                sin(2.0 * Math.PI * 1470.0 * i / 16000.0) * 3500.0
            v.toInt().coerceIn(-32768, 32767).toShort()
        }
        // 模拟 AudioTrack 里排队了 1.6 秒（80 帧）+ 40ms 声学延迟 = 总延迟 82 帧
        val queueFrames = 80
        val totalDelayFrames = 82

        var inRmsSum = 0.0
        var outRmsSum = 0.0
        var count = 0
        for (f in 0 until totalFrames) {
            val ref = far.copyOfRange(f * frame, (f + 1) * frame)
            aec.feedReferenceShorts(ref, frame, queuedSamples = queueFrames * frame, nowMs = f * 20L)

            val mic = ShortArray(frame)
            val src = (f - totalDelayFrames) * frame
            if (src >= 0) {
                for (i in 0 until frame) {
                    mic[i] = (far[src + i] * 0.45).toInt().toShort()
                }
            }
            val out = aec.processShorts(mic, nowMs = f * 20L, forcePassthrough = f < totalDelayFrames + 2)
            if (f >= totalDelayFrames + 25) {
                inRmsSum += rms(mic)
                outRmsSum += rms(out)
                count++
            }
        }
        assertTrue(count > 10)
        assertTrue(
            "长队列延迟对齐后复合波回声应被明显消除 in=$inRmsSum out=$outRmsSum",
            outRmsSum < inRmsSum * 0.45,
        )
    }

    @Test
    fun `硬件AEC连续3次漏音触发自动降级标记且正常发言清零计数`() {
        AecManager.markHardwareAecUnreliable(false)
        assertFalse(AecManager.hwAecMarkedUnreliable)

        AecManager.recordHardwareEchoLeak(usedHardwareAec = true)
        AecManager.recordHardwareEchoLeak(usedHardwareAec = true)
        assertFalse(AecManager.hwAecMarkedUnreliable)

        // 中间收到干净人类说话应重置连续漏音计数
        AecManager.recordCleanHumanSpeech()
        AecManager.recordHardwareEchoLeak(usedHardwareAec = true)
        assertFalse(AecManager.hwAecMarkedUnreliable)

        // 连续三次漏音触发降级
        AecManager.recordHardwareEchoLeak(usedHardwareAec = true)
        AecManager.recordHardwareEchoLeak(usedHardwareAec = true)
        assertTrue(AecManager.hwAecMarkedUnreliable)

        AecManager.markHardwareAecUnreliable(false)
        assertFalse(AecManager.hwAecMarkedUnreliable)
    }

    private fun rms(s: ShortArray): Double {
        var sum = 0.0
        for (v in s) {
            val f = v / 32768.0
            sum += f * f
        }
        return sqrt(sum / s.size)
    }
}
