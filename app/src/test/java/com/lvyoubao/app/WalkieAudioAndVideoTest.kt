package com.lvyoubao.app

import com.lvyoubao.app.data.walkie.WalkieAudioProcessor
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.BusyStatus
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.FrameAssembler
import com.lvyoubao.app.data.walkie.WalkieVideoProtocol.PeerVideoPresence
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkieAudioAndVideoTest {

    private fun pcmFromFloats(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = (samples[i] * 32767f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sineWave(freqHz: Double, amp: Float, samples: Int = WalkieTalkieProtocol.FRAME_SAMPLES, dcOffset: Float = 0f): ByteArray {
        val arr = FloatArray(samples) { i ->
            dcOffset + amp * sin(2.0 * PI * freqHz * i / WalkieTalkieProtocol.SAMPLE_RATE).toFloat()
        }
        return pcmFromFloats(arr)
    }

    @Test
    fun `软噪声门显著压制微弱沙沙底噪并保留正常人声`() {
        val proc = WalkieAudioProcessor()
        val lowNoise = sineWave(freqHz = 2500.0, amp = 0.008f)
        var lastNoiseRms = 1f
        repeat(6) {
            val processed = proc.processTx(lowNoise, enabled = true, strongAntiHowling = true, nowMs = 1000L + it * 40L)
            lastNoiseRms = WalkieAudioProcessor.computeRms(processed)
        }
        val origNoiseRms = WalkieAudioProcessor.computeRms(lowNoise)
        assertTrue("底噪应被软噪声门大幅压低 orig=$origNoiseRms after=$lastNoiseRms", lastNoiseRms < origNoiseRms * 0.45f)

        val speech = sineWave(freqHz = 600.0, amp = 0.35f)
        val outSpeech = proc.processTx(speech, enabled = true, strongAntiHowling = true, nowMs = 2000L)
        val speechRms = WalkieAudioProcessor.computeRms(outSpeech)
        assertTrue("正常人声能量应清晰保留 rms=$speechRms", speechRms > 0.16f)
    }

    @Test
    fun `远端播放保护窗口抬高VOX门槛并有效抑制近端回声`() {
        val proc = WalkieAudioProcessor()
        val base = proc.effectiveVoxThreshold(0.18f, nowMs = 1000L)
        assertEquals(0.18f, base, 0.001f)

        val remote = sineWave(freqHz = 500.0, amp = 0.4f)
        proc.markRemotePlayback(remote, nowMs = 2000L)
        assertTrue(proc.isEchoGuardActive(nowMs = 2150L))
        val guarded = proc.effectiveVoxThreshold(0.18f, nowMs = 2150L)
        assertTrue("远端发声时 VOX 门限必须抬高以防啸叫 base=$base guarded=$guarded", guarded > base + 0.2f)

        // 过期后恢复正常门槛
        val recovered = proc.effectiveVoxThreshold(0.18f, nowMs = 3000L)
        assertEquals(0.18f, recovered, 0.001f)
    }

    @Test
    fun `高频啸叫持续多帧时触发增益压制`() {
        val proc = WalkieAudioProcessor()
        val howl = sineWave(freqHz = 3200.0, amp = 0.65f)
        repeat(5) {
            proc.processTx(howl, enabled = true, strongAntiHowling = true, nowMs = 5000L + it * 40L)
        }
        assertTrue("啸叫检测命中后增益应显著压低 gain=${proc.currentHowlGain()}", proc.currentHowlGain() < 0.3f)
    }

    @Test
    fun `软限幅避免超过0_99的硬削波爆音`() {
        val over = WalkieAudioProcessor.softLimit(2.5f)
        val under = WalkieAudioProcessor.softLimit(-2.5f)
        assertTrue(over in 0.90f..0.995f)
        assertTrue(under in -0.995f..-0.90f)
        assertEquals(0.42f, WalkieAudioProcessor.softLimit(0.42f), 0.0001f)
    }

    @Test
    fun `视频通话占线判定区分空闲同房间占线和过期状态`() {
        val now = 100_000L
        assertTrue(WalkieVideoProtocol.checkBusyStatus("", null, now) is BusyStatus.Available)

        val peerBusy = PeerVideoPresence("p1", "山岚-01", "roomA", "营地直播", true, now - 1000L)
        val busyRes = WalkieVideoProtocol.checkBusyStatus("", peerBusy, now)
        assertTrue(busyRes is BusyStatus.BusyOtherRoom)
        assertEquals("roomA", (busyRes as BusyStatus.BusyOtherRoom).roomId)

        val sameRes = WalkieVideoProtocol.checkBusyStatus("roomA", peerBusy, now)
        assertTrue(sameRes is BusyStatus.SameRoom)

        val stalePeer = peerBusy.copy(lastSeenAt = now - 20_000L)
        assertTrue(WalkieVideoProtocol.checkBusyStatus("", stalePeer, now) is BusyStatus.Available)
    }

    @Test
    fun `视频帧分片乱序重组完整且拒绝其他群组并丢弃过期残帧`() {
        val frame1 = ByteArray(2800) { (it % 251).toByte() }
        val chunks1 = WalkieVideoProtocol.splitFrame("668899", "room1", "nodeA", frameId = 1, jpegBytes = frame1)
        assertEquals(3, chunks1.size)

        // 群组不匹配必须被拒
        assertNull(WalkieVideoProtocol.decodeChunk(chunks1[0], expectedGroupId = "000000"))

        val assembler = FrameAssembler()
        // 故意乱序投递分片
        val c0 = WalkieVideoProtocol.decodeChunk(chunks1[0], expectedGroupId = "668899")!!
        val c1 = WalkieVideoProtocol.decodeChunk(chunks1[1], expectedGroupId = "668899")!!
        val c2 = WalkieVideoProtocol.decodeChunk(chunks1[2], expectedGroupId = "668899")!!
        assertNull(assembler.addChunk(c2))
        assertNull(assembler.addChunk(c0))
        val assembled1 = assembler.addChunk(c1)
        assertNotNull(assembled1)
        assertArrayEquals(frame1, assembled1)

        // 模拟帧 2 丢片后，帧 3 直接到达并完成重组，旧帧 2 分片不再污染
        val frame2 = ByteArray(2400) { 2 }
        val frame3 = ByteArray(1500) { 3 }
        val chunks2 = WalkieVideoProtocol.splitFrame("668899", "room1", "nodeA", frameId = 2, jpegBytes = frame2)
        val chunks3 = WalkieVideoProtocol.splitFrame("668899", "room1", "nodeA", frameId = 3, jpegBytes = frame3)
        assertNull(assembler.addChunk(WalkieVideoProtocol.decodeChunk(chunks2[0], expectedGroupId = "668899")!!))
        assertNull(assembler.addChunk(WalkieVideoProtocol.decodeChunk(chunks3[0], expectedGroupId = "668899")!!))
        val assembled3 = assembler.addChunk(WalkieVideoProtocol.decodeChunk(chunks3[1], expectedGroupId = "668899")!!)
        assertNotNull(assembled3)
        assertArrayEquals(frame3, assembled3)
    }

    @Test
    fun `摄像头旋转角度规范化与双通道WiFi锁定防跳动`() {
        assertEquals(0, WalkieVideoProtocol.normalizeRotationDeg(0))
        assertEquals(90, WalkieVideoProtocol.normalizeRotationDeg(90))
        assertEquals(180, WalkieVideoProtocol.normalizeRotationDeg(180))
        assertEquals(270, WalkieVideoProtocol.normalizeRotationDeg(-90))
        assertEquals(0, WalkieVideoProtocol.normalizeRotationDeg(360))
        assertEquals(90, WalkieVideoProtocol.normalizeRotationDeg(88))

        // 无 Wi-Fi 帧时允许走公网中转
        assertTrue(WalkieVideoProtocol.shouldAcceptVideoFrame("公网中转", lastWifiFrameAtMs = 0L, nowMs = 10_000L))
        // 刚刚收到 Wi-Fi 帧（3.5s 内）必须屏蔽公网中转重复帧，防角标跳动
        assertEquals(false, WalkieVideoProtocol.shouldAcceptVideoFrame("公网中转", lastWifiFrameAtMs = 10_000L, nowMs = 11_500L))
        // 超过 3.5s 未收到 Wi-Fi 帧时平滑回退到公网中转
        assertTrue(WalkieVideoProtocol.shouldAcceptVideoFrame("公网中转", lastWifiFrameAtMs = 10_000L, nowMs = 14_000L))
        // Wi-Fi 帧始终无条件接受
        assertTrue(WalkieVideoProtocol.shouldAcceptVideoFrame("Wi-Fi", lastWifiFrameAtMs = 10_000L, nowMs = 10_100L))
    }

    @Test
    fun `智能人声AGC拉升小声人声且清晰度增强保留通透中高频`() {
        val proc = WalkieAudioProcessor()
        // 偏小声的 1kHz 人声（amp=0.06）
        val quietSpeech = sineWave(freqHz = 1000.0, amp = 0.06f)
        val origRms = WalkieAudioProcessor.computeRms(quietSpeech)
        var outRms = 0f
        repeat(8) {
            val out = proc.processTx(quietSpeech, enabled = true, strongAntiHowling = true, nowMs = 1000L + it * 40L)
            outRms = WalkieAudioProcessor.computeRms(out)
        }
        assertTrue("智能人声 AGC 应明显拉升偏小声人声 orig=$origRms out=$outRms", outRms > origRms * 1.6f)
        assertTrue("AGC 增益应大于 1.5 gain=${proc.currentAgcGain()}", proc.currentAgcGain() > 1.5f)

        // 对比 60Hz 低频轰鸣与 2500Hz 人声辅音清晰度
        val proc2 = WalkieAudioProcessor()
        val lowRumble = sineWave(freqHz = 60.0, amp = 0.25f)
        val crispConsonant = sineWave(freqHz = 2500.0, amp = 0.25f)
        var lowOut = 0f
        var highOut = 0f
        repeat(3) {
            lowOut = WalkieAudioProcessor.computeRms(proc2.processRx(lowRumble, enabled = true))
        }
        val proc3 = WalkieAudioProcessor()
        repeat(3) {
            highOut = WalkieAudioProcessor.computeRms(proc3.processRx(crispConsonant, enabled = true))
        }
        assertTrue("低频轰鸣应明显弱于中高频人声清晰度 low=$lowOut high=$highOut", highOut > lowOut * 1.4f)
    }

    @Test
    fun `新加入或重启设备frameId归零时老设备能立刻正常出画面`() {
        val assembler = FrameAssembler()
        val highFrame = ByteArray(1500) { 9 }
        val highChunks = WalkieVideoProtocol.splitFrame("668899", "room1", "nodeNew", frameId = 500, jpegBytes = highFrame)
        assertNull(assembler.addChunk(WalkieVideoProtocol.decodeChunk(highChunks[0], expectedGroupId = "668899")!!, nowMs = 10_000L))
        assertNotNull(assembler.addChunk(WalkieVideoProtocol.decodeChunk(highChunks[1], expectedGroupId = "668899")!!, nowMs = 10_010L))

        // 模拟设备重启/新加入房间，frameId 从 1 重新开始
        val newFrame = ByteArray(1500) { 7 }
        val newChunks = WalkieVideoProtocol.splitFrame("668899", "room1", "nodeNew", frameId = 1, jpegBytes = newFrame)

        // 1) 未收到 join 重置且在活跃期内（<2.5s），防乱序丢弃旧帧
        assertNull(assembler.addChunk(WalkieVideoProtocol.decodeChunk(newChunks[0], expectedGroupId = "668899")!!, nowMs = 10_500L))

        // 2) 收到 SIG_JOIN 主动 resetSender 后，frameId=1 立刻正常重组出画面
        assembler.resetSender(
            WalkieTalkieProtocol.shortHash4("vr:room1"),
            WalkieTalkieProtocol.shortHash4("nodeNew"),
        )
        assertNull(assembler.addChunk(WalkieVideoProtocol.decodeChunk(newChunks[0], expectedGroupId = "668899")!!, nowMs = 10_600L))
        val afterJoin = assembler.addChunk(WalkieVideoProtocol.decodeChunk(newChunks[1], expectedGroupId = "668899")!!, nowMs = 10_610L)
        assertNotNull("SIG_JOIN 重置后新设备画面必须立刻可见", afterJoin)
        assertArrayEquals(newFrame, afterJoin)

        // 3) 即使没有收到 SIG_JOIN，超过 2.5s 无帧后再次出现 frameId=1 也会自动作为新会话接受
        val reconnectChunks = WalkieVideoProtocol.splitFrame("668899", "room1", "nodeNew", frameId = 1, jpegBytes = newFrame)
        assertNull(assembler.addChunk(WalkieVideoProtocol.decodeChunk(reconnectChunks[0], expectedGroupId = "668899")!!, nowMs = 14_000L))
        val afterTimeout = assembler.addChunk(WalkieVideoProtocol.decodeChunk(reconnectChunks[1], expectedGroupId = "668899")!!, nowMs = 14_010L)
        assertNotNull("超时重连后新设备画面必须自动恢复", afterTimeout)
        assertArrayEquals(newFrame, afterTimeout)
    }

    @Test
    fun `所有成员退出后无论是否常开房间都必须立即销毁`() {
        assertTrue(WalkieVideoProtocol.shouldRemoveRoom(emptySet()))
        assertEquals(false, WalkieVideoProtocol.shouldRemoveRoom(setOf("nodeA")))
        assertEquals(false, WalkieVideoProtocol.shouldRemoveRoom(setOf("nodeA", "nodeB")))
    }

    @Test
    fun `房主控麦支持一键全员静音解除全员静音及给指定人开麦`() {
        val host = "host_1"
        val p1 = "peer_1"
        val p2 = "peer_2"

        // 1. 房主自动选举：原房主在则保留；退出后按字典序选举
        assertEquals(host, WalkieVideoProtocol.resolveHostId(host, setOf(host, p1, p2)))
        assertEquals(p1, WalkieVideoProtocol.resolveHostId(host, setOf(p1, p2)))
        assertEquals("", WalkieVideoProtocol.resolveHostId(host, emptySet()))

        // 2. 初始无静音
        var ctrl = WalkieVideoProtocol.MicControlState()
        assertEquals(false, WalkieVideoProtocol.isMemberHostMuted(host, p1, ctrl.allMuted, ctrl.mutedIds, ctrl.unmutedIds))

        // 3. 房主一键全员静音：房主本人不被锁死，其他成员全部静音
        ctrl = WalkieVideoProtocol.applyMicControl(ctrl, WalkieVideoProtocol.MIC_ACTION_MUTE_ALL)
        assertEquals(false, WalkieVideoProtocol.isMemberHostMuted(host, host, ctrl.allMuted, ctrl.mutedIds, ctrl.unmutedIds))
        assertTrue(WalkieVideoProtocol.isMemberHostMuted(host, p1, ctrl.allMuted, ctrl.mutedIds, ctrl.unmutedIds))
        assertTrue(WalkieVideoProtocol.isMemberHostMuted(host, p2, ctrl.allMuted, ctrl.mutedIds, ctrl.unmutedIds))

        // 4. 全员静音状态下给指定人 p1 开麦：仅 p1 可发言，p2 仍静音
        ctrl = WalkieVideoProtocol.applyMicControl(ctrl, WalkieVideoProtocol.MIC_ACTION_UNMUTE_ONE, p1)
        assertEquals(false, WalkieVideoProtocol.isMemberHostMuted(host, p1, ctrl.allMuted, ctrl.mutedIds, ctrl.unmutedIds))
        assertTrue(WalkieVideoProtocol.isMemberHostMuted(host, p2, ctrl.allMuted, ctrl.mutedIds, ctrl.unmutedIds))

        // 5. 再对 p1 单独静音
        ctrl = WalkieVideoProtocol.applyMicControl(ctrl, WalkieVideoProtocol.MIC_ACTION_MUTE_ONE, p1)
        assertTrue(WalkieVideoProtocol.isMemberHostMuted(host, p1, ctrl.allMuted, ctrl.mutedIds, ctrl.unmutedIds))

        // 6. 解除全员静音：所有成员恢复可发言
        ctrl = WalkieVideoProtocol.applyMicControl(ctrl, WalkieVideoProtocol.MIC_ACTION_UNMUTE_ALL)
        assertEquals(false, WalkieVideoProtocol.isMemberHostMuted(host, p1, ctrl.allMuted, ctrl.mutedIds, ctrl.unmutedIds))
        assertEquals(false, WalkieVideoProtocol.isMemberHostMuted(host, p2, ctrl.allMuted, ctrl.mutedIds, ctrl.unmutedIds))

        // 7. 麦克风模式规范化（未知值安全回退为按住说话，保障小源可唤醒）
        assertEquals(WalkieVideoProtocol.MIC_MODE_PTT, WalkieVideoProtocol.normalizeMicMode("ptt"))
        assertEquals(WalkieVideoProtocol.MIC_MODE_VOX, WalkieVideoProtocol.normalizeMicMode("vox"))
        assertEquals(WalkieVideoProtocol.MIC_MODE_OPEN, WalkieVideoProtocol.normalizeMicMode("open"))
        assertEquals(WalkieVideoProtocol.MIC_MODE_PTT, WalkieVideoProtocol.normalizeMicMode("unknown"))
    }

    @Test
    fun `创建房间的设备退出再进入后自动恢复房主权限且拒绝旧控麦版本覆盖`() {
        val creator = "creator_1"
        val p1 = "peer_1"
        val p2 = "peer_2"

        // 1. 创建者在场时，创建者是房主
        assertEquals(creator, WalkieVideoProtocol.resolveHostId(creator, setOf(creator, p1, p2), creatorId = creator))

        // 2. 创建者临时退出房间，按字典序选举 p1 临时接任房主
        val tempHost = WalkieVideoProtocol.resolveHostId(creator, setOf(p1, p2), creatorId = creator)
        assertEquals(p1, tempHost)

        // 3. 创建者再次进入房间，必须立刻恢复为房主权限
        assertEquals(creator, WalkieVideoProtocol.resolveHostId(tempHost, setOf(creator, p1, p2), creatorId = creator))

        // 4. 控麦版本单调递增且严格拒绝过期/非房主包（彻底防静音与非静音疯狂切换）
        var ctrl = WalkieVideoProtocol.MicControlState()
        ctrl = WalkieVideoProtocol.applyMicControl(ctrl, WalkieVideoProtocol.MIC_ACTION_MUTE_ONE, p1, nowMs = 1000L)
        assertEquals(1000L, ctrl.version)
        val v1 = ctrl.version
        ctrl = WalkieVideoProtocol.applyMicControl(ctrl, WalkieVideoProtocol.MIC_ACTION_UNMUTE_ONE, p1, nowMs = 1000L)
        assertTrue("同毫秒操作版本仍必须严格递增", ctrl.version > v1)

        // 旧版本 / 无版本号旧包不得覆盖新状态
        assertEquals(false, WalkieVideoProtocol.shouldAcceptMicControl(ctrl.version, 0L, isFromHost = true))
        assertEquals(false, WalkieVideoProtocol.shouldAcceptMicControl(ctrl.version, v1, isFromHost = true))
        // 非房主不得覆盖房主控麦状态
        assertEquals(false, WalkieVideoProtocol.shouldAcceptMicControl(ctrl.version, ctrl.version + 10L, isFromHost = false))
        // 房主发来的同版本或新版本可以接受
        assertTrue(WalkieVideoProtocol.shouldAcceptMicControl(ctrl.version, ctrl.version, isFromHost = true))
        assertTrue(WalkieVideoProtocol.shouldAcceptMicControl(ctrl.version, ctrl.version + 1L, isFromHost = true))
    }
}
