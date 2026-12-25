package com.lvyoubao.app

import com.lvyoubao.app.data.walkie.WalkieTalkieEngine
import com.lvyoubao.app.data.walkie.WalkieTalkieProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkieTalkieProtocolTest {

    @Test
    fun `数据包编码解码往返一致且拒绝错误口令或群组`() {
        val pcm = ByteArray(WalkieTalkieProtocol.FRAME_BYTES) { (it % 127).toByte() }
        val pkt = WalkieTalkieProtocol.Packet(
            type = WalkieTalkieProtocol.TYPE_AUDIO,
            ttl = 3,
            hops = 0,
            groupId = "668899",
            msgId = 123456789L,
            senderId = "nodeA",
            senderName = "山岚-01",
            senderTcpPort = WalkieTalkieProtocol.TCP_PORT,
            seq = 42,
            payload = pcm,
        )
        val encoded = WalkieTalkieProtocol.encode(pkt, "TOKEN123")
        val decoded = WalkieTalkieProtocol.decode(encoded, encoded.size, "668899", "TOKEN123")
        assertNotNull(decoded)
        assertEquals("山岚-01", decoded!!.senderName)
        assertEquals(3, decoded.ttl)
        assertEquals(0, decoded.hops)
        assertEquals(42, decoded.seq)
        assertEquals(pcm.size, decoded.payload.size)

        // 错误口令必须被拒
        assertNull(WalkieTalkieProtocol.decode(encoded, encoded.size, "668899", "WRONGTOK"))
        // 错误群组必须被拒
        assertNull(WalkieTalkieProtocol.decode(encoded, encoded.size, "111222", "TOKEN123"))
    }

    @Test
    fun `Mesh中继判定与TTL跳数递增正确`() {
        val pkt = WalkieTalkieProtocol.Packet(
            type = WalkieTalkieProtocol.TYPE_HELLO,
            ttl = 3,
            hops = 0,
            groupId = "100200",
            msgId = 1L,
            senderId = "A",
            senderName = "青松-01",
            senderTcpPort = 49822,
            seq = 1,
            payload = ByteArray(0),
        )
        assertTrue(WalkieTalkieProtocol.shouldRelay(pkt, relayEnabled = true, isDuplicate = false, isFromSelf = false))
        assertFalse(WalkieTalkieProtocol.shouldRelay(pkt, relayEnabled = false, isDuplicate = false, isFromSelf = false))
        assertFalse(WalkieTalkieProtocol.shouldRelay(pkt, relayEnabled = true, isDuplicate = true, isFromSelf = false))
        assertFalse(WalkieTalkieProtocol.shouldRelay(pkt, relayEnabled = true, isDuplicate = false, isFromSelf = true))

        val r1 = WalkieTalkieProtocol.relayCopy(pkt)
        assertEquals(2, r1.ttl)
        assertEquals(1, r1.hops)
        val r2 = WalkieTalkieProtocol.relayCopy(r1)
        assertEquals(1, r2.ttl)
        assertEquals(2, r2.hops)
        // ttl == 1 到达最后一跳，不再继续转发，防风暴
        assertFalse(WalkieTalkieProtocol.shouldRelay(r2, relayEnabled = true, isDuplicate = false, isFromSelf = false))
    }

    @Test
    fun `去重窗口阻止重复消息ID`() {
        val cache = WalkieTalkieProtocol.SeenCache(maxSize = 3)
        assertTrue(cache.markIfNew(10L))
        assertFalse(cache.markIfNew(10L))
        assertTrue(cache.markIfNew(20L))
        assertTrue(cache.markIfNew(30L))
        assertTrue(cache.markIfNew(40L)) // 挤掉最老的 10L
        assertTrue(cache.markIfNew(10L))
    }

    @Test
    fun `配对二维码编解码与编号冲突避让`() {
        val qr = WalkieTalkieProtocol.buildQr("888999", "ABCD1234", "192.168.1.50", 49822)
        val parsed = WalkieTalkieProtocol.parseQr(qr)
        assertNotNull(parsed)
        assertEquals("888999", parsed!!.groupId)
        assertEquals("ABCD1234", parsed.token)
        assertEquals("192.168.1.50", parsed.host)
        assertEquals(49822, parsed.tcpPort)
        assertNull(WalkieTalkieProtocol.parseQr("lvyoubao://mapsync/?h=1.2.3.4&p=1&t=x"))

        assertEquals(2, WalkieTalkieProtocol.resolveConflictNumber(1, listOf("山岚-01", "青松-03")))
        assertEquals(5, WalkieTalkieProtocol.resolveConflictNumber(5, listOf("山岚-01", "青松-03")))
    }

    @Test
    fun `VOX预录环形缓冲保留最新N帧并按顺序弹出`() {
        val pre = WalkieTalkieEngine.PreRollBuffer(maxFrames = 3)
        pre.push(byteArrayOf(1))
        pre.push(byteArrayOf(2))
        pre.push(byteArrayOf(3))
        pre.push(byteArrayOf(4))
        val out = pre.drain()
        assertEquals(3, out.size)
        assertEquals(2.toByte(), out[0][0])
        assertEquals(3.toByte(), out[1][0])
        assertEquals(4.toByte(), out[2][0])
        assertTrue(pre.drain().isEmpty())
    }

    @Test
    fun `心跳GPS坐标编解码与8方位转换正确`() {
        val encoded = WalkieTalkieProtocol.encodeLocationPayload(31.2304, 121.4737)
        val decoded = WalkieTalkieProtocol.decodeLocationPayload(encoded)
        assertNotNull(decoded)
        assertEquals(31.2304, decoded!!.first, 0.00001)
        assertEquals(121.4737, decoded.second, 0.00001)
        assertNull(WalkieTalkieProtocol.decodeLocationPayload(ByteArray(0)))
        assertNull(WalkieTalkieProtocol.decodeLocationPayload(WalkieTalkieProtocol.encodeLocationPayload(0.0, 0.0)))

        assertEquals("正北", WalkieTalkieProtocol.bearingLabel(0f))
        assertEquals("东北", WalkieTalkieProtocol.bearingLabel(45f))
        assertEquals("正东", WalkieTalkieProtocol.bearingLabel(90f))
        assertEquals("西南", WalkieTalkieProtocol.bearingLabel(225f))
    }

    @Test
    fun `局域网文件消息文件名安全过滤`() {
        val clean = com.lvyoubao.app.data.walkie.WalkieMessageHub.sanitizeFileName("../a:b*c?d<e>f|g.jpg")
        assertFalse(clean.contains("/"))
        assertFalse(clean.contains(":"))
        assertFalse(clean.contains("*"))
        assertFalse(clean.contains("?"))
        assertTrue(clean.endsWith(".jpg"))
    }

    @Test
    fun `定向目标过滤与定位载荷精度及RSSI粗估距正确`() {
        val t1 = com.lvyoubao.app.data.walkie.WalkieMessageHub.parseTargetIds("n1, n2 ,")
        assertEquals(setOf("n1", "n2"), t1)
        assertTrue(com.lvyoubao.app.data.walkie.WalkieMessageHub.isTargetForMe(t1, "n1"))
        assertFalse(com.lvyoubao.app.data.walkie.WalkieMessageHub.isTargetForMe(t1, "n3"))
        assertTrue(com.lvyoubao.app.data.walkie.WalkieMessageHub.isTargetForMe(emptySet(), "anyone"))

        val ext = WalkieTalkieProtocol.encodeLocationPayload(31.2304, 121.4737, 12.5f)
        val parsed = WalkieTalkieProtocol.decodeLocationPayloadExt(ext)
        assertNotNull(parsed)
        assertEquals(12.5f, parsed!!.third, 0.01f)

        assertTrue(WalkieTalkieProtocol.rssiRangeLabel(-45).contains("极近"))
        assertTrue(WalkieTalkieProtocol.rssiRangeLabel(-60).contains("较近"))
        assertTrue(WalkieTalkieProtocol.rssiRangeLabel(-75).contains("较远"))
    }

    @Test
    fun `BLE 22字节紧凑位置接力帧编解码一致且拒绝错群组`() {
        val gHash = WalkieTalkieProtocol.shortHash4("668899")
        val nHash = WalkieTalkieProtocol.shortHash4("node_alpha")
        val frame = WalkieTalkieProtocol.BleRelayFrame(
            groupHash = gHash,
            type = WalkieTalkieProtocol.BLE_TYPE_LOC,
            ttl = 3,
            hops = 1,
            msgId = 987654,
            nodeHash = nHash,
            lat = 31.230416,
            lon = 121.473701,
            accuracyM = 18,
        )
        val encoded = WalkieTalkieProtocol.encodeBleFrame(frame)
        assertEquals(WalkieTalkieProtocol.BLE_FRAME_SIZE, encoded.size)
        val decoded = WalkieTalkieProtocol.decodeBleFrame(encoded, gHash)
        assertNotNull(decoded)
        assertEquals(3, decoded!!.ttl)
        assertEquals(1, decoded.hops)
        assertEquals(987654, decoded.msgId)
        assertEquals(31.230416, decoded.lat, 0.000002)
        assertEquals(121.473701, decoded.lon, 0.000002)
        assertEquals(18, decoded.accuracyM)
        assertNull(WalkieTalkieProtocol.decodeBleFrame(encoded, WalkieTalkieProtocol.shortHash4("000000")))
    }

    @Test
    fun `互联网中转URL规范化正确`() {
        assertEquals("", com.lvyoubao.app.data.walkie.WalkieInternetRelay.normalizeUrl("   "))
        assertEquals("http://1.2.3.4:49830", com.lvyoubao.app.data.walkie.WalkieInternetRelay.normalizeUrl("1.2.3.4:49830/"))
        assertEquals("https://relay.example.com", com.lvyoubao.app.data.walkie.WalkieInternetRelay.normalizeUrl("https://relay.example.com/"))
    }

    @Test
    fun `对讲Socket底层英文异常全部转译为中文提示`() {
        val abortMsg = WalkieTalkieEngine.friendlySocketError(
            java.net.SocketException("recvfrom failed: ECONNABORTED (Software caused connection abort)"),
            "语音监听",
        )
        assertFalse(abortMsg.contains("ECONNABORTED"))
        assertFalse(abortMsg.contains("recvfrom"))
        assertTrue(abortMsg.contains("中断") || abortMsg.contains("切后台"))

        val closedMsg = WalkieTalkieEngine.friendlySocketError(
            java.net.SocketException("Socket closed"),
            "语音监听",
        )
        assertFalse(closedMsg.contains("Socket"))
        assertTrue(closedMsg.contains("失效"))

        val unreachMsg = WalkieTalkieEngine.friendlySocketError(
            java.net.SocketException("sendto failed: ENETUNREACH (Network is unreachable)"),
            "语音监听",
        )
        assertFalse(unreachMsg.contains("ENETUNREACH"))
        assertTrue(unreachMsg.contains("Wi-Fi") || unreachMsg.contains("局域网"))

        val unknownMsg = WalkieTalkieEngine.friendlySocketError(
            RuntimeException("weird native errno 999"),
            "语音监听",
        )
        assertFalse(unknownMsg.contains("weird"))
        assertTrue(unknownMsg.contains("中断"))
    }
}
