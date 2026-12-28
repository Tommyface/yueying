package com.yueying.player

import com.yueying.player.data.FeedPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 批次C单测：竖滑刷剧流窗口调度 / 锁定跳过 / 模式隔离过滤。 */
class FeedPolicyTest {

    // ---- 窗口调度 ----

    @Test fun preloadWindowIsMinus1ToPlus2() {
        assertEquals(setOf(4, 5, 6, 7),
            FeedPolicy.preloadWindow(5, size = 20, lowEnd = false))
        // 边界钳制：首页无 -1，末页无 +1/+2
        assertEquals(setOf(0, 1, 2),
            FeedPolicy.preloadWindow(0, size = 20, lowEnd = false))
        assertEquals(setOf(18, 19),
            FeedPolicy.preloadWindow(19, size = 20, lowEnd = false))
        assertEquals(emptySet<Int>(),
            FeedPolicy.preloadWindow(0, size = 0, lowEnd = false))
    }

    @Test fun playerWindowExcludesPlus2() {
        // +2 只预缓存不占硬解会话
        assertEquals(setOf(4, 5, 6),
            FeedPolicy.playerWindow(5, size = 20, lowEnd = false))
    }

    @Test fun lowEndWindowShrinks() {
        assertEquals(setOf(5, 6),
            FeedPolicy.preloadWindow(5, size = 20, lowEnd = true))
        assertEquals(setOf(5, 6),
            FeedPolicy.playerWindow(5, size = 20, lowEnd = true))
        assertEquals(setOf(19),
            FeedPolicy.playerWindow(19, size = 20, lowEnd = true))
    }

    @Test fun releasedPagesAreThoseLeavingWindow() {
        // 从 5 滑到 6：保留 {4,5,6} -> {5,6,7}，只释放 4
        assertEquals(setOf(4),
            FeedPolicy.releasedPages(setOf(4, 5, 6), 6, 20, false))
        // 快速连滑 5 -> 9：旧窗口全释放
        assertEquals(setOf(4, 5, 6),
            FeedPolicy.releasedPages(setOf(4, 5, 6), 9, 20, false))
        // 回滑 6 -> 5：释放 7
        assertEquals(setOf(7),
            FeedPolicy.releasedPages(setOf(5, 6, 7), 5, 20, false))
        // 低端：从 5 到 6 释放 5
        assertEquals(setOf(5),
            FeedPolicy.releasedPages(setOf(5, 6), 6, 20, true))
    }

    @Test fun prepareOrderCurrentFirst() {
        assertEquals(listOf(5, 6, 4),
            FeedPolicy.prepareOrder(5, 20, false))
        assertEquals(listOf(0, 1),
            FeedPolicy.prepareOrder(0, 20, false))
        assertEquals(listOf(5, 6),
            FeedPolicy.prepareOrder(5, 20, true))
    }

    // ---- 锁定 / 失败跳过 ----

    @Test fun lockedAndFailedSkipNeverPlay() {
        assertEquals(FeedPolicy.ResolveDecision.PLAY,
            FeedPolicy.resolveDecision(hasStream = true, locked = false))
        assertEquals(FeedPolicy.ResolveDecision.SKIP_LOCKED,
            FeedPolicy.resolveDecision(hasStream = false, locked = true))
        assertEquals(FeedPolicy.ResolveDecision.SKIP_FAILED,
            FeedPolicy.resolveDecision(hasStream = false, locked = false))
        // 锁定结论优先于流存在性之外的任何猜测：无流+锁定恒跳过
        assertFalse(FeedPolicy.resolveDecision(false, true) ==
            FeedPolicy.ResolveDecision.PLAY)
    }

    @Test fun nextPlayableSkipsLockedAndFailed() {
        val kinds = listOf(
            FeedPolicy.PageKind.READY,
            FeedPolicy.PageKind.LOCKED,
            FeedPolicy.PageKind.FAILED,
            FeedPolicy.PageKind.LOCKED,
            FeedPolicy.PageKind.UNKNOWN,
            FeedPolicy.PageKind.READY)
        assertEquals(4, FeedPolicy.nextPlayableIndex(kinds, from = 1))
        assertEquals(0, FeedPolicy.nextPlayableIndex(kinds, from = 0))
        assertEquals(5, FeedPolicy.nextPlayableIndex(kinds, from = 5))
        // 尾部全锁定/失败：-1，调用方加载更多或停住提示，不回头循环
        assertEquals(-1, FeedPolicy.nextPlayableIndex(
            listOf(FeedPolicy.PageKind.LOCKED,
                FeedPolicy.PageKind.FAILED), from = 0))
        assertEquals(-1, FeedPolicy.nextPlayableIndex(emptyList(), 0))
    }

    @Test fun episodeEndedAdvancesWithinItemFirst() {
        assertEquals(FeedPolicy.Advance.NEXT_EPISODE,
            FeedPolicy.onEpisodeEnded(0, episodeCount = 80,
                hasNextItem = true))
        assertEquals(FeedPolicy.Advance.NEXT_ITEM,
            FeedPolicy.onEpisodeEnded(79, episodeCount = 80,
                hasNextItem = true))
        assertEquals(FeedPolicy.Advance.STAY_END,
            FeedPolicy.onEpisodeEnded(79, episodeCount = 80,
                hasNextItem = false))
        // 无集信息（异常详情）不连播，按下一部处理
        assertEquals(FeedPolicy.Advance.NEXT_ITEM,
            FeedPolicy.onEpisodeEnded(0, episodeCount = 0,
                hasNextItem = true))
    }

    // ---- 模式隔离 ----

    @Test fun unknownSourceFailsClosed() {
        val visible = setOf("normal-a", "normal-b")
        // 不在可见名单（未知/已删/另一模式源）两模式都不放行
        assertFalse(FeedPolicy.isVisible("unknown", visible,
            adultHint = null, adultMode = false))
        assertFalse(FeedPolicy.isVisible("unknown", visible,
            adultHint = null, adultMode = true))
        assertFalse(FeedPolicy.isVisible("", visible,
            adultHint = false, adultMode = false))
        assertFalse(FeedPolicy.isVisible("normal-a", emptySet(),
            adultHint = false, adultMode = false))
    }

    @Test fun adultHintClauseMatchesCatalogSql() {
        val visible = setOf("mixed")
        // 普通模式：显式成人条目排除，未知/显式普通放行（源已可见）
        assertFalse(FeedPolicy.isVisible("mixed", visible, true, false))
        assertTrue(FeedPolicy.isVisible("mixed", visible, null, false))
        assertTrue(FeedPolicy.isVisible("mixed", visible, false, false))
        // 成人模式：显式普通条目排除，未知/显式成人放行
        assertFalse(FeedPolicy.isVisible("mixed", visible, false, true))
        assertTrue(FeedPolicy.isVisible("mixed", visible, null, true))
        assertTrue(FeedPolicy.isVisible("mixed", visible, true, true))
    }

    // ---- 续播 / 分页 / 聚合 ----

    @Test fun resumeClampsNearEnd() {
        assertEquals(30_000L, FeedPolicy.resumeMs(30_000, 120_000))
        assertEquals(0L, FeedPolicy.resumeMs(115_000, 120_000))
        assertEquals(0L, FeedPolicy.resumeMs(119_000, 120_000))
        assertEquals(0L, FeedPolicy.resumeMs(-5, 120_000))
        assertEquals(5_000L, FeedPolicy.resumeMs(5_000, 0))
    }

    @Test fun loadMoreNearBottom() {
        assertFalse(FeedPolicy.shouldLoadMore(0, 20))
        assertFalse(FeedPolicy.shouldLoadMore(15, 20))
        assertTrue(FeedPolicy.shouldLoadMore(16, 20))
        assertTrue(FeedPolicy.shouldLoadMore(19, 20))
        assertFalse(FeedPolicy.shouldLoadMore(0, 0))
    }

    @Test fun mergeDedupKeepsOrderAndDropsRepeats() {
        val merged = FeedPolicy.mergeDedup(
            listOf("a|1", "b|2"), listOf("b|2", "c|3", "a|1", "d|4")) { it }
        assertEquals(listOf("a|1", "b|2", "c|3", "d|4"), merged)
    }

    @Test fun interleaveRoundRobin() {
        assertEquals(listOf("a1", "b1", "a2", "b2", "a3"),
            FeedPolicy.interleave(listOf(
                listOf("a1", "a2", "a3"), listOf("b1", "b2"))))
        assertEquals(emptyList<String>(),
            FeedPolicy.interleave(listOf(emptyList<String>(), emptyList<String>())))
    }
}
