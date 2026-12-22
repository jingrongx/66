package com.lvyoubao.app

import com.lvyoubao.app.data.AiSettings
import com.lvyoubao.app.data.FlywheelStore
import com.lvyoubao.app.data.TrackStore
import com.lvyoubao.app.data.TravelContextProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

class NewFeaturesTest {

    private fun tsOf(str: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).parse(str)!!.time

    @Test
    fun `多日轨迹按日期倒序汇总并过滤超长GPS跳变`() {
        val points = listOf(
            // 2026-12-21：两个正常相邻点（约 111 米）
            TrackStore.TrackPoint(tsOf("2026-12-21 09:00:00"), 31.2300, 121.4700),
            TrackStore.TrackPoint(tsOf("2026-12-21 09:05:00"), 31.2310, 121.4700),
            // 2026-12-22：包含一个跨城跳变点（应被距离过滤）
            TrackStore.TrackPoint(tsOf("2026-12-22 10:00:00"), 31.2300, 121.4700),
            TrackStore.TrackPoint(tsOf("2026-12-22 10:01:00"), 31.2305, 121.4700),
            TrackStore.TrackPoint(tsOf("2026-12-22 10:02:00"), 32.0000, 121.4700),
        )
        val days = TrackStore.summarizeByDay(points)
        assertEquals(2, days.size)
        assertEquals("2026-12-22", days[0].dayKey)
        assertEquals(3, days[0].pointCount)
        // 正常相邻约 55 米，跳变点 ~85km 被过滤
        assertTrue("应过滤大跳变，实际=${days[0].distanceMeters}", days[0].distanceMeters in 40f..80f)
        assertEquals("2026-12-21", days[1].dayKey)
        assertEquals(2, days[1].pointCount)
        assertTrue("正常约 111 米，实际=${days[1].distanceMeters}", days[1].distanceMeters in 95f..130f)
    }

    @Test
    fun `热力网格聚合正确归一化强度`() {
        val base = 31.2300
        val points = listOf(
            TrackStore.TrackPoint(1L, base, 121.4700),
            TrackStore.TrackPoint(2L, base + 0.0001, 121.4701),
            TrackStore.TrackPoint(3L, base + 0.0001, 121.4700),
            TrackStore.TrackPoint(4L, base + 0.0100, 121.4800),
        )
        val cells = TrackStore.computeHeatCells(points, gridSizeDeg = 0.0005)
        assertEquals(2, cells.size)
        // 低密度在前，高密度在后且强度为 1.0
        assertEquals(1, cells.first().count)
        assertEquals(3, cells.last().count)
        assertEquals(1.0f, cells.last().intensity, 0.001f)
        assertTrue(cells.first().intensity < cells.last().intensity)
    }

    @Test
    fun `群体情境提示词在无真实疲劳分数时不编造数值`() {
        val s = AiSettings(
            companionMode = "family_elder",
            fitnessLevel = "relaxed",
            explorationLevel = "discover",
        )
        val promptNoFatigue = TravelContextProfile.buildContextPrompt(s, fatigueScore = -1)
        assertTrue(promptNoFatigue.contains("陪长辈"))
        assertTrue(promptNoFatigue.contains("轻松慢逛"))
        assertTrue(promptNoFatigue.contains("小众探新"))
        assertFalse(promptNoFatigue.contains("实时疲劳积分"))

        val promptWithFatigue = TravelContextProfile.buildContextPrompt(s, fatigueScore = 72, fatigueBandLabel = "建议休息")
        assertTrue(promptWithFatigue.contains("72/100"))
        assertTrue(promptWithFatigue.contains("缩减步行距离"))
    }

    @Test
    fun `群体情境与探索意愿加权排序符合预期`() {
        val elderSettings = AiSettings(companionMode = "family_elder", fitnessLevel = "relaxed", explorationLevel = "classic")
        val accessibleClassic = TravelContextProfile.weightCandidateScore(
            baseScore = 70.0, walkingMinutes = 10, isClassic = true, isFamilyFriendly = true, isAccessible = true,
            settings = elderSettings, fatigueScore = 65,
        )
        val farSteepHidden = TravelContextProfile.weightCandidateScore(
            baseScore = 70.0, walkingMinutes = 40, isClassic = false, isFamilyFriendly = false, isAccessible = false,
            settings = elderSettings, fatigueScore = 65,
        )
        assertTrue(accessibleClassic > farSteepHidden)

        val discoverSettings = AiSettings(companionMode = "solo", fitnessLevel = "active", explorationLevel = "discover")
        val hiddenSpot = TravelContextProfile.weightCandidateScore(
            baseScore = 70.0, walkingMinutes = 20, isClassic = false, isFamilyFriendly = false, isAccessible = false,
            settings = discoverSettings,
        )
        val classicSpot = TravelContextProfile.weightCandidateScore(
            baseScore = 70.0, walkingMinutes = 20, isClassic = true, isFamilyFriendly = false, isAccessible = false,
            settings = discoverSettings,
        )
        assertTrue(hiddenSpot > classicSpot)
    }

    @Test
    fun `公共信息飞轮严格脱敏隐私字段并量化粗网格坐标`() {
        val raw = "联系我 13812345678，身份证 11010119900101123X，邮箱 test.user@example.com，位置 31.230416, 121.473701 东门施工"
        val clean = FlywheelStore.sanitizeText(raw)
        assertFalse(clean.contains("13812345678"))
        assertFalse(clean.contains("11010119900101123X"))
        assertFalse(clean.contains("test.user@example.com"))
        assertFalse(clean.contains("31.230416"))
        assertTrue(clean.contains("东门施工"))

        val (cLat, cLon) = FlywheelStore.coarseCoord(31.234567, 121.478901)
        assertEquals(31.23, cLat, 0.0001)
        assertEquals(121.48, cLon, 0.0001)
    }

    @Test
    fun `本地自动备份判定严禁空默认配置覆盖并支持无损往返`() {
        val empty = AiSettings()
        assertFalse(com.lvyoubao.app.data.SettingsRepository.hasMeaningfulConfig(empty))
        assertEquals(0, com.lvyoubao.app.data.SettingsRepository.countConfiguredKeys(empty))

        val filled = AiSettings(
            apiKey = "sk-test-key-123",
            amapKey = "amap-key-456",
            largeTextMode = true,
            walkieName = "青松",
            walkieNumber = 8,
            companionMode = "family_kids",
        )
        assertTrue(com.lvyoubao.app.data.SettingsRepository.hasMeaningfulConfig(filled))
        assertEquals(2, com.lvyoubao.app.data.SettingsRepository.countConfiguredKeys(filled))

        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val encoded = json.encodeToString(AiSettings.serializer(), filled)
        val decoded = json.decodeFromString(AiSettings.serializer(), encoded)
        assertEquals("sk-test-key-123", decoded.apiKey)
        assertEquals("amap-key-456", decoded.amapKey)
        assertTrue(decoded.largeTextMode)
        assertEquals("青松", decoded.walkieName)
        assertEquals(8, decoded.walkieNumber)
        assertEquals("family_kids", decoded.companionMode)
    }
}
