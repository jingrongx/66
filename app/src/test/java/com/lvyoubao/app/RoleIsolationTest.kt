package com.lvyoubao.app

import com.lvyoubao.app.data.ChatSession
import com.lvyoubao.app.data.MemoryStore
import com.lvyoubao.app.data.MemoryStore.MemoryEntry
import com.lvyoubao.app.data.SessionMessage
import com.lvyoubao.app.data.SessionStore
import com.lvyoubao.app.data.speaker.RoleConversations
import com.lvyoubao.app.data.speaker.SpeakerRoles
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 角色隔离（纯 JVM）：
 * - 旧数据没有 owner 字段 → 默认归机主，不丢也不变成无主；
 * - 画像合并只改当前角色那一份，别的角色的画像/收藏一条都不动；
 * - 角色 → 会话映射：当前会话属于该角色就原地不动，否则续上该角色最近会话，没有返回 null。
 */
class RoleIsolationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `旧记忆缺 owner 字段默认归机主`() {
        val legacy = json.decodeFromString<MemoryEntry>(
            """{"ts":1,"kind":"PROFILE","title":"住在北京","detail":""}""",
        )
        assertEquals(SpeakerRoles.OWNER_ID, legacy.ownerId)
        assertEquals(SpeakerRoles.OWNER_NAME, legacy.ownerName)
    }

    @Test
    fun `旧会话缺角色字段默认归机主`() {
        val legacy = json.decodeFromString<ChatSession>(
            """{"id":"s1","title":"旧会话","createdAt":1,"updatedAt":2}""",
        )
        assertEquals(SpeakerRoles.OWNER_ID, legacy.ownerId)
        assertEquals(SpeakerRoles.OWNER_NAME, legacy.ownerName)
        // 旧消息没有归属时保持 null（append 时由所属会话自动补齐），不会在反序列化时误判他人
        val msg = json.decodeFromString<SessionMessage>("""{"role":"user","text":"旧消息","ts":1}""")
        assertNull(msg.ownerId)
    }

    @Test
    fun `画像合并只替换目标角色的 PROFILE 其他角色的画像和收藏不动`() {
        val dad = "dad-uuid"
        val mom = "mom-uuid"
        val all = listOf(
            MemoryEntry(3_000, MemoryEntry.PROFILE, "爸爸爱吃辣", "", "会话自动总结", dad, "爸爸"),
            MemoryEntry(2_000, MemoryEntry.PROFILE, "妈妈不吃辣", "", "会话自动总结", mom, "妈妈"),
            MemoryEntry(1_000, MemoryEntry.EVIDENCE, "爸爸收藏的证据", "内容", "AI 回答", dad, "爸爸"),
        )
        var ts = 10_000L
        val next = MemoryStore.mergeProfileEntries(
            all = all,
            facts = listOf("爸爸住在北京", "爸爸爱吃辣"),
            ownerId = dad,
            ownerName = "爸爸",
            now = 100_000_000L,
            nextTs = { ts++ },
        )

        // 爸爸的新事实写入且带上 owner；旧事实仍保留
        assertTrue(next.any { it.ownerId == dad && it.title == "爸爸住在北京" })
        assertTrue(next.any { it.ownerId == dad && it.title == "爸爸爱吃辣" })
        // 妈妈的画像与爸爸的证据原样保留（对象相等）
        assertTrue(next.contains(all[1]))
        assertTrue(next.contains(all[2]))
        // 不会把爸爸之外的人或收藏当成画像
        assertFalse(next.any { it.kind == MemoryEntry.PROFILE && it.ownerId == mom && it.title == "爸爸住在北京" })
        assertEquals(all.count { it.kind == MemoryEntry.PROFILE && it.ownerId == mom },
            next.count { it.kind == MemoryEntry.PROFILE && it.ownerId == mom })
    }

    @Test
    fun `一个角色画像明显缩水时也不会删别人的旧画像`() {
        val dad = "dad-uuid"
        val mom = "mom-uuid"
        val all = listOf(
            MemoryEntry(1, MemoryEntry.PROFILE, "爸爸A", "", "", dad, "爸爸"),
            MemoryEntry(2, MemoryEntry.PROFILE, "爸爸B", "", "", dad, "爸爸"),
            MemoryEntry(3, MemoryEntry.PROFILE, "爸爸C", "", "", dad, "爸爸"),
            MemoryEntry(4, MemoryEntry.PROFILE, "爸爸D", "", "", dad, "爸爸"),
            MemoryEntry(5, MemoryEntry.PROFILE, "妈妈重要旧事", "", "", mom, "妈妈"),
        )
        // 爸爸画像从 4 条骤降到 1 条：只在爸爸内触发 onlyAdd 保护；妈妈的旧画像不受影响
        val next = MemoryStore.mergeProfileEntries(
            all, listOf("爸爸A"), dad, "爸爸", now = 1_000_000_000L, nextTs = { 20L },
        )
        assertEquals(4, next.count { it.kind == MemoryEntry.PROFILE && it.ownerId == dad })
        assertTrue(next.contains(all[4]))
    }

    @Test
    fun `目标角色当前会话原地不动 换角色续上最近会话 没有则返回 null`() {
        val ownerA = ChatSession("o1", "机主的会话", 1, 10, ownerId = SpeakerRoles.OWNER_ID)
        val ownerB = ChatSession("o2", "机主的新会话", 2, 30, ownerId = SpeakerRoles.OWNER_ID)
        val dadOld = ChatSession("d1", "爸爸旧会话", 3, 20, ownerId = "dad-uuid", ownerName = "爸爸")
        val dadNew = ChatSession("d2", "爸爸新会话", 4, 40, ownerId = "dad-uuid", ownerName = "爸爸")
        val all = listOf(ownerA, ownerB, dadOld, dadNew)

        // 当前会话属于当前角色 → 不换
        assertSame(dadNew, RoleConversations.targetSession(all, "dad-uuid", "d2"))
        // 当前会话是机主的，要切到爸爸 → 选爸爸最近一条
        assertSame(dadNew, RoleConversations.targetSession(all, "dad-uuid", "o1"))
        // 机主同理
        assertSame(ownerB, RoleConversations.targetSession(all, SpeakerRoles.OWNER_ID, "d2"))
        // 没有这个角色任何会话 → null（调用方新建）
        assertNull(RoleConversations.targetSession(all, "unknown-id", "o1"))
    }

    @Test
    fun `角色 id 与名字归一化`() {
        assertEquals(SpeakerRoles.OWNER_ID, SpeakerRoles.normalizeId(null))
        assertEquals(SpeakerRoles.OWNER_ID, SpeakerRoles.normalizeId(""))
        assertEquals("dad-uuid", SpeakerRoles.normalizeId("dad-uuid"))
        assertEquals(SpeakerRoles.OWNER_NAME, SpeakerRoles.normalizeName(""))
        assertEquals("爸爸", SpeakerRoles.normalizeName("爸爸"))
    }

    @Test
    fun `同一事实判断保持兼容并支持包含关系`() {
        assertTrue(MemoryStore.sameFactText("用户住在抚州", "用户住在抚州市临川区"))
        assertTrue(MemoryStore.sameFactText("爱吃辣。", "爱吃辣"))
        assertFalse(MemoryStore.sameFactText("爸爸爱吃辣", "妈妈爱吃辣"))
    }

    @Test
    fun `导入会话重复时间戳会被补齐成严格递增且保持原顺序`() {
        val msgs = listOf(
            SessionMessage("user", "a", ts = 100),
            SessionMessage("assistant", "b", ts = 100),
            SessionMessage("user", "c", ts = 99),
            SessionMessage("assistant", "d", ts = 102),
        )
        val fixed = SessionStore.normalizeMessageTimestamps(msgs)
        assertEquals(listOf(100L, 101L, 102L, 103L), fixed.map { it.ts })
        assertEquals(listOf("a", "b", "c", "d"), fixed.map { it.text })
        // 已唯一则不复制（热路径无额外分配）
        assertSame(fixed, SessionStore.normalizeMessageTimestamps(fixed))
    }
}
