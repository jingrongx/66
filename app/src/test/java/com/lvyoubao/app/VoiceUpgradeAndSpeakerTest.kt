package com.lvyoubao.app

import com.lvyoubao.app.data.LocalCommandRouter
import com.lvyoubao.app.data.speaker.SpeakerIntent
import com.lvyoubao.app.data.speaker.SpeakerRecognizer
import com.lvyoubao.app.data.speaker.SpeakerRole
import com.lvyoubao.app.data.speaker.SpeakerRoles
import com.lvyoubao.app.data.speaker.VoiceprintMatcher
import com.lvyoubao.app.data.speaker.VoiceprintProfile
import kotlinx.serialization.json.Json
import com.lvyoubao.app.ui.common.AudioSegmentFilter
import com.lvyoubao.app.ui.common.SileroVadGate
import com.lvyoubao.app.ui.common.SpeechInput
import com.lvyoubao.app.ui.common.WakeHub
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 经典串行通话优化与端侧声纹识别纯 JVM 单元测试：
 * 覆盖音频质检与头尾裁切、多字语气幻觉拦截、ASR 标签清洗、端侧声纹余弦匹配以及口头建档指令解析。
 */
class VoiceUpgradeAndSpeakerTest {

    private fun sineSamples(ms: Int, ampDb: Float, freqHz: Double = 440.0): ShortArray {
        val n = 16_000 * ms / 1000
        val amp = 32767.0 * Math.pow(10.0, ampDb / 20.0)
        return ShortArray(n) { i ->
            (amp * sin(2.0 * PI * freqHz * i / 16_000.0)).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun concat(vararg arrays: ShortArray): ShortArray {
        val out = ShortArray(arrays.sumOf { it.size })
        var pos = 0
        for (a in arrays) {
            System.arraycopy(a, 0, out, pos, a.size)
            pos += a.size
        }
        return out
    }

    @Test
    fun `音频质检：放行近场说话并精确裁掉冗余首尾静音`() {
        val leadSilence = sineSamples(1_200, -64f)
        val speech = sineSamples(1_000, -18f)
        val tailSilence = sineSamples(1_400, -64f)
        val full = concat(leadSilence, speech, tailSilence)

        val vadCount = full.size / SileroVadGate.WINDOW_SAMPLES
        val vadProbs = FloatArray(vadCount) { idx ->
            val ms = idx * SileroVadGate.WINDOW_SAMPLES * 1000 / 16_000
            if (ms in 1200..2200) 0.88f else 0.05f
        }

        val outcome = AudioSegmentFilter.analyzeAndTrim(
            pcm16 = full,
            noiseFloorDb = -64f,
            vadWindowProbs = vadProbs,
        )
        assertTrue(outcome is AudioSegmentFilter.Outcome.Accepted)
        val accepted = outcome as AudioSegmentFilter.Outcome.Accepted
        // 原长 3600ms，裁掉头尾多余静音后应当落在 1300..1550ms 区间，明显瘦身
        assertTrue(accepted.trimmedDurationMs in 1_300..1_550)
        assertTrue(accepted.metrics.activeSnrDb > 35f)
    }

    @Test
    fun `音频质检：精准拦截单帧杂音脉冲算出的假高SNR与远场低噪广播`() {
        // 场景 A：安静房间内 40ms 撞击突发 -10dB + 长达 2.5 秒纯底噪（旧逻辑会误算出 SNR=55dB）
        val impulse = concat(sineSamples(1_200, -64f), sineSamples(40, -10f), sineSamples(1_300, -64f))
        val resImpulse = AudioSegmentFilter.analyzeAndTrim(impulse, noiseFloorDb = -65f)
        assertTrue(resImpulse is AudioSegmentFilter.Outcome.Rejected)

        // 场景 B：类似现场抓到的远场底音（通篇徘徊在 -34 ~ -40dB，峰值仅 -32dB）
        val farNoise = sineSamples(3_000, -35f)
        val resFar = AudioSegmentFilter.analyzeAndTrim(farNoise, noiseFloorDb = -65f)
        assertTrue(resFar is AudioSegmentFilter.Outcome.Rejected)

        // 场景 C：电量/拍桌刮擦音达 -22dB，但 Silero VAD 判定全段均非人声
        val deskTap = sineSamples(800, -22f)
        val nonSpeechProbs = FloatArray(deskTap.size / SileroVadGate.WINDOW_SAMPLES) { 0.08f }
        val resVad = AudioSegmentFilter.analyzeAndTrim(deskTap, noiseFloorDb = -60f, vadWindowProbs = nonSpeechProbs)
        assertTrue(resVad is AudioSegmentFilter.Outcome.Rejected)
    }

    @Test
    fun `WAV编码与解码无损往返一致`() {
        val raw = sineSamples(300, -20f)
        val wav = AudioSegmentFilter.pcm16ToWav(raw)
        val decoded = AudioSegmentFilter.readWavPcm16(wav)
        assertNotNull(decoded)
        assertArrayEquals(raw, decoded)
    }

    @Test
    fun `语气幻觉过滤：彻底拦截TeleSpeech常见嗯嗯嗯与带标点碎片`() {
        assertTrue(WakeHub.isFragmentUtterance("嗯嗯嗯"))
        assertTrue(WakeHub.isFragmentUtterance("嗯嗯。"))
        assertTrue(WakeHub.isFragmentUtterance("嗯嗯嗯！"))
        assertTrue(WakeHub.isFragmentUtterance("呃呃呃"))
        assertTrue(WakeHub.isFragmentUtterance("啊啊。"))
        assertTrue(WakeHub.isFragmentUtterance("  哦！ "))
        assertTrue(WakeHub.isFragmentUtterance("..."))
        assertFalse(WakeHub.isFragmentUtterance("嗯我问你一个事"))
        assertFalse(WakeHub.isFragmentUtterance("猫喜欢吃玉米吗？"))
    }

    @Test
    fun `ASR文本清洗：清除情绪Emoji与控制标签并保留中文标点`() {
        assertEquals(
            "上海明天会下雨吗？",
            SpeechInput.cleanAsrTranscript("<|zh|><|NEUTRAL|>上海明天会下雨吗？😡"),
        )
        assertEquals(
            "",
            SpeechInput.cleanAsrTranscript("<|zh|> 😊 "),
        )
    }

    @Test
    fun `声纹匹配：精准命中对应成员且拒绝陌生人与歧义混淆`() {
        // 构造三位彼此区分明确的特征方向向量（模拟 4 维简化版）
        val dadVec = VoiceprintMatcher.l2Normalize(floatArrayOf(1f, 0f, 0f, 0f))!!
        val momVec = VoiceprintMatcher.l2Normalize(floatArrayOf(0f, 1f, 0f, 0f))!!

        val profiles = listOf(
            VoiceprintProfile(id = "1", name = "爸爸", embeddings = listOf(dadVec.toList())),
            VoiceprintProfile(id = "2", name = "妈妈", embeddings = listOf(momVec.toList())),
        )

        // 贴近爸爸的带轻微噪声采样 → 稳稳认出爸爸
        val dadQuery = floatArrayOf(0.92f, 0.12f, 0.05f, 0f)
        val hit = VoiceprintMatcher.identify(dadQuery, profiles)
        assertTrue(hit is VoiceprintMatcher.MatchOutcome.Identified)
        assertEquals("爸爸", (hit as VoiceprintMatcher.MatchOutcome.Identified).profile.name)

        // 完全不相关的陌生访客向量（在另一正交子空间）→ 拒识返回 Unknown
        val guestQuery = floatArrayOf(0.1f, 0.1f, 0.98f, 0.1f)
        val guest = VoiceprintMatcher.identify(guestQuery, profiles)
        assertTrue(guest is VoiceprintMatcher.MatchOutcome.Unknown)

        // 介于爸爸与妈妈中间的极其接近分值 → 判 Ambiguous 防张冠李戴
        val betweenQuery = floatArrayOf(0.70f, 0.69f, 0.1f, 0f)
        val amb = VoiceprintMatcher.identify(betweenQuery, profiles)
        assertTrue(amb is VoiceprintMatcher.MatchOutcome.Ambiguous)
    }

    @Test
    fun `声纹特征有效帧抽取：剔除静音仅留清晰发声核心`() {
        val silence1 = FloatArray(16_000) { 0.0005f } // -66dB 静音 1 秒
        val voice = FloatArray(16_000) { 0.15f }     // 活跃声带 1 秒
        val silence2 = FloatArray(16_000) { 0.0005f }
        val combined = silence1 + voice + silence2
        val (active, activeMs) = SpeakerRecognizer.extractActiveSpeechFloats(combined)
        assertEquals(1_000, activeMs)
        assertEquals(16_000, active.size)
    }

    @Test
    fun `口头声纹指令解析与普通对话不冲突`() {
        assertEquals(SpeakerIntent.Action.Enroll("爸爸"), SpeakerIntent.parse("记住我的声音，我是爸爸。"))
        assertEquals(SpeakerIntent.Action.Enroll("小明"), SpeakerIntent.parse("我是小明，请记住我的声音！"))
        assertEquals(SpeakerIntent.Action.Enroll("妈妈"), SpeakerIntent.parse("把我的声音记成妈妈"))
        assertEquals(SpeakerIntent.Action.WhoAmI, SpeakerIntent.parse("你听出我是谁了吗？"))
        assertEquals(SpeakerIntent.Action.WhoAmI, SpeakerIntent.parse("我是谁"))
        assertNull(SpeakerIntent.parse("爸爸今天什么时候回家？"))
        assertNull(SpeakerIntent.parse("帮我记住明天下午三点开会"))
    }

    @Test
    fun `本地确定性快指令快速直通跳过纠错`() {
        assertTrue(LocalCommandRouter.isInstantLocalCommand("现在还有多少电量"))
        assertTrue(LocalCommandRouter.isInstantLocalCommand("大点声！"))
        assertTrue(LocalCommandRouter.isInstantLocalCommand("5分钟后提醒我关火"))
        assertTrue(LocalCommandRouter.isInstantLocalCommand("挂断电话"))
        assertFalse(LocalCommandRouter.isInstantLocalCommand("猫除了吃肉还有哪些蔬菜能接受"))
    }

    @Test
    fun `机主身份标签与消息卡片显示规则正确`() {
        val defaultOwner = SpeakerRoles.OWNER
        val namedOwner = SpeakerRole(SpeakerRoles.OWNER_ID, "爸爸")
        val member = SpeakerRole("mom-uuid", "妈妈")

        // 未开声纹、未配机主且选默认机主 → 保持简洁不显示
        assertNull(
            SpeakerRoles.messageSpeakerLabel(
                role = defaultOwner,
                speakerIdEnabled = false,
                hasConfiguredOwner = false,
            ),
        )
        // 开启声纹后，即使当前是默认机主也会显示身份标签
        assertEquals(
            "机主",
            SpeakerRoles.messageSpeakerLabel(
                role = defaultOwner,
                speakerIdEnabled = true,
                hasConfiguredOwner = false,
            ),
        )
        // 配置了自定义机主称呼或绑定声纹后，卡片明确展示「爸爸（机主）」
        assertEquals(
            "爸爸（机主）",
            SpeakerRoles.messageSpeakerLabel(
                role = namedOwner,
                speakerIdEnabled = false,
                hasConfiguredOwner = true,
            ),
        )
        // 家庭成员始终显示称呼
        assertEquals(
            "妈妈",
            SpeakerRoles.messageSpeakerLabel(
                role = member,
                speakerIdEnabled = true,
                hasConfiguredOwner = true,
            ),
        )
        // 若当轮语音触发了声纹识别但未匹配已知成员，带出明确中文提示
        assertEquals(
            "爸爸（机主） · 未匹配声纹",
            SpeakerRoles.messageSpeakerLabel(
                role = namedOwner,
                speakerIdEnabled = true,
                hasConfiguredOwner = true,
                voiceUnmatchedHint = "未匹配声纹",
            ),
        )
    }

    @Test
    fun `声纹档案isOwner兼容旧数据反序列化且口头设为机主可解析`() {
        val json = Json { ignoreUnknownKeys = true }
        val legacy = json.decodeFromString<VoiceprintProfile>("""{"id":"p1","name":"爸爸"}""")
        assertFalse(legacy.isOwner)
        val ownerProf = json.decodeFromString<VoiceprintProfile>("""{"id":"p2","name":"爸爸","isOwner":true}""")
        assertTrue(ownerProf.isOwner)

        assertEquals(SpeakerIntent.Action.Enroll("机主"), SpeakerIntent.parse("把我的声音设为机主"))
        assertEquals(SpeakerIntent.Action.Enroll("机主"), SpeakerIntent.parse("记住我的声音，我是机主"))
    }
}
