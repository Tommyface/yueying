package com.yueying.player

import com.yueying.player.data.SourceHealth
import com.yueying.player.data.sortedBySourceHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 源健康评分+冷却单测（P2-25），纯 JVM 离线可跑。 */
class SourceHealthTest {
    private val now = 1_000_000_000L

    @Test
    fun unknownIsNeutral() {
        assertEquals(70, SourceHealth().score(now))
        assertFalse(SourceHealth().isCooling(now))
    }

    @Test
    fun goodSourceScoresHighBadSourceLow() {
        val good = SourceHealth(okCount = 50, failCount = 0, lastOkAt = now)
        val bad = SourceHealth(okCount = 0, failCount = 20, lastFailAt = now,
            consecutiveFails = 2)
        assertTrue(good.score(now) >= 90)
        assertTrue(bad.score(now) < 30)
    }

    @Test
    fun threeConsecutiveFailsEnterCooldownAndCapScore() {
        var h = SourceHealth(okCount = 50, lastOkAt = now - 10_000)
        repeat(3) { h = h.recorded(ok = false, now = now) }
        assertEquals(3, h.consecutiveFails)
        assertTrue(h.isCooling(now + 60_000))
        assertTrue(h.score(now + 60_000) <= SourceHealth.COOLDOWN_SCORE_CAP)
        // 5 分钟后冷却结束
        assertFalse(h.isCooling(now + SourceHealth.COOLDOWN_BASE_MS + 1))
    }

    @Test
    fun cooldownDoublesAndCaps() {
        val h4 = SourceHealth(failCount = 4, lastFailAt = now, consecutiveFails = 4)
        assertEquals(now + 10 * 60_000L, h4.cooldownUntil())
        val h9 = SourceHealth(failCount = 9, lastFailAt = now, consecutiveFails = 9)
        assertEquals(now + SourceHealth.COOLDOWN_MAX_MS, h9.cooldownUntil())
    }

    @Test
    fun successClearsCooldownAndDecaysFails() {
        var h = SourceHealth(failCount = 8, lastFailAt = now, consecutiveFails = 5)
        assertTrue(h.isCooling(now))
        h = h.recorded(ok = true, now = now + 1_000)
        assertEquals(0, h.consecutiveFails)
        assertEquals(4, h.failCount) // 衰减减半，恢复可爬回
        assertFalse(h.isCooling(now + 1_000))
    }

    @Test
    fun failureDecaysOks() {
        val h = SourceHealth(okCount = 50, lastOkAt = now)
            .recorded(ok = false, now = now + 1_000)
        assertEquals(25, h.okCount)
        assertEquals(1, h.failCount)
    }

    @Test
    fun fromStoredApproximatesConsecutive() {
        // 最近失败且衰减 failCount>=3：重启后仍判冷却
        val cooling = SourceHealth.fromStored(0, 5, 0, now)
        assertEquals(3, cooling.consecutiveFails)
        assertTrue(cooling.isCooling(now + 60_000))
        // 最近成功：连败清零
        val ok = SourceHealth.fromStored(10, 5, now, now - 1_000)
        assertEquals(0, ok.consecutiveFails)
        assertFalse(ok.isCooling(now))
    }

    @Test
    fun sortingDemotesCoolingAndLowScoreButKeepsAll() {
        val health = mapOf(
            "good" to SourceHealth(okCount = 50, lastOkAt = now),
            "cooling" to SourceHealth(failCount = 5, lastFailAt = now,
                consecutiveFails = 3),
            "weak" to SourceHealth(okCount = 1, failCount = 5,
                lastFailAt = now, consecutiveFails = 1),
        )
        val sorted = listOf("cooling", "unknown", "weak", "good")
            .sortedBySourceHealth(health, now) { it }
        assertEquals(listOf("good", "unknown", "weak", "cooling"), sorted)
    }
}
