package com.yueying.player

import com.yueying.player.data.AppCache
import com.yueying.player.data.RecoveryBudget
import com.yueying.player.data.TtlCache
import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.domain.model.Stream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** 缓存淘汰/TTL/stale 与恢复预算单测（P1-17），纯 JVM 离线可跑。 */
class CacheAndRecoveryTest {

    @Test
    fun ttlFreshThenStale() {
        var now = 1_000L
        val cache = TtlCache<String, String>(ttlMs = 100, maxSize = 4) { now }
        cache.put("a", "1")
        assertEquals("1", cache.getFresh("a"))
        now += 101
        assertNull("过期后新鲜命中应为 null", cache.getFresh("a"))
        assertEquals("过期值保留作 stale 兜底", "1", cache.getStale("a"))
        assertEquals(1, cache.freshHits)
        assertEquals(1, cache.staleHits)
    }

    @Test
    fun lruEvictsLeastRecentlyUsed() {
        var now = 0L
        val cache = TtlCache<String, Int>(ttlMs = 10_000, maxSize = 3) { now }
        cache.put("a", 1); cache.put("b", 2); cache.put("c", 3)
        cache.getFresh("a") // a 变为最近使用，b 成最久未用
        cache.put("d", 4) // 超上限淘汰 b
        assertEquals(3, cache.size)
        assertNull(cache.getStale("b"))
        assertEquals(1, cache.getStale("a"))
        assertEquals(3, cache.getStale("c"))
        assertEquals(4, cache.getStale("d"))
        // 覆盖已有键不增长、不误淘汰
        cache.put("a", 10)
        assertEquals(3, cache.size)
        assertEquals(10, cache.getStale("a"))
    }

    @Test
    fun getOrLoadStaleFallbackOnlyForNetworkErrors() = runBlocking {
        var now = 0L
        val cache = TtlCache<String, String>(ttlMs = 100, maxSize = 4) { now }
        cache.put("k", "old")
        now += 200 // 过期
        // 网络错误：返回 stale，不抛
        val v = cache.getOrLoad("k") {
            throw SourceException(SourceError.NETWORK, "断网")
        }
        assertEquals("old", v)
        // 解析错误：不走 stale，清条目并抛原异常（防旧缓存长期顶替）
        try {
            cache.getOrLoad("k") {
                throw SourceException(SourceError.PARSE, "解析失败")
            }
            fail("应抛解析异常")
        } catch (e: SourceException) {
            assertEquals(SourceError.PARSE, e.kind)
        }
        assertNull(cache.getStale("k"))
        // 取消永不走 stale
        cache.put("k", "old2")
        now += 200
        try {
            cache.getOrLoad("k") { throw CancellationException("取消") }
            fail("应抛取消异常")
        } catch (e: CancellationException) {
            // 预期
        }
    }

    @Test
    fun staleAllowedMatrix() {
        assertTrue(TtlCache.staleAllowed(
            SourceException(SourceError.NETWORK, "x")))
        assertTrue(TtlCache.staleAllowed(
            SourceException(SourceError.TIMEOUT, "x")))
        assertTrue(TtlCache.staleAllowed(
            SourceException(SourceError.HTTP, "HTTP 503", httpStatus = 503)))
        assertTrue(TtlCache.staleAllowed(
            SourceException(SourceError.HTTP, "HTTP 429", httpStatus = 429)))
        assertFalse(TtlCache.staleAllowed(
            SourceException(SourceError.HTTP, "HTTP 404", httpStatus = 404)))
        assertFalse(TtlCache.staleAllowed(
            SourceException(SourceError.LOGIN_REQUIRED, "x")))
        assertFalse(TtlCache.staleAllowed(
            SourceException(SourceError.PARSE, "x")))
        assertTrue(TtlCache.staleAllowed(IOException("io")))
        assertFalse(TtlCache.staleAllowed(CancellationException()))
        assertFalse(TtlCache.staleAllowed(IllegalStateException("别的")))
    }

    @Test
    fun structuredKeyNoCollision() {
        // 冒号拼接会碰撞的两组键，结构化键必须不同
        assertTrue(AppCache.detailKey("a:b", "c") != AppCache.detailKey("a", "b:c"))
        assertTrue(AppCache.streamKey("s", "1:2", "3", "4") !=
            AppCache.streamKey("s", "1", "2:3", "4"))
        assertEquals(AppCache.detailKey("s", "1"), AppCache.detailKey("s", "1"))
    }

    @Test
    fun putStreamEarlyExpiry() {
        AppCache.stream.clear()
        val now = System.currentTimeMillis()
        // 已过期/临近失效（提前 30s 内）：不缓存
        AppCache.putStream("dead", listOf(
            Stream("https://example.invalid/a.m3u8", expiresAt = now + 10_000)))
        assertNull(AppCache.stream.getFresh("dead"))
        // 远期过期：缓存且新鲜命中
        AppCache.putStream("alive", listOf(
            Stream("https://example.invalid/b.m3u8", expiresAt = now + 3_600_000)))
        assertEquals(1, AppCache.stream.getFresh("alive")?.size)
        // 空流不缓存
        AppCache.putStream("empty", emptyList())
        assertNull(AppCache.stream.getFresh("empty"))
        AppCache.stream.clear()
    }

    @Test
    fun recoveryBudgetOrderAndBackoff() {
        val budget = RecoveryBudget()
        val urls = listOf("u0", "u1", "u2")
        // 备用流逐个（跳过当前流），退避 1s/3s
        assertEquals(RecoveryBudget.Decision.AltStream(1, 1_000L),
            budget.next(urls, 0, "u0", lineCount = 2, currentLineIndex = 0))
        assertEquals(RecoveryBudget.Decision.AltStream(2, 3_000L),
            budget.next(urls, 0, "u0", lineCount = 2, currentLineIndex = 0))
        // 备用线路，退避 6s
        assertEquals(RecoveryBudget.Decision.AltLine(1, 6_000L),
            budget.next(urls, 0, "u0", lineCount = 2, currentLineIndex = 0))
        // 重新取址，退避恒 6s
        assertEquals(RecoveryBudget.Decision.Refresh(6_000L),
            budget.next(urls, 0, "u0", lineCount = 2, currentLineIndex = 0))
        // 预算耗尽，且重复调用仍耗尽（不复活已试候选）
        assertEquals(RecoveryBudget.Decision.Exhausted,
            budget.next(urls, 0, "u0", lineCount = 2, currentLineIndex = 0))
        assertEquals(RecoveryBudget.Decision.Exhausted,
            budget.next(urls, 0, "u0", lineCount = 2, currentLineIndex = 0))
        assertEquals(4, budget.attempt)
    }

    @Test
    fun recoveryBudgetSkipsSameUrlAndNoCandidates() {
        // 备用流与当前同址不算候选；单线路时直接重新取址
        val budget = RecoveryBudget()
        assertEquals(RecoveryBudget.Decision.Refresh(1_000L),
            budget.next(listOf("u0", "u0"), 0, "u0",
                lineCount = 1, currentLineIndex = 0))
        // 无流无线路：一次重新取址后耗尽
        val empty = RecoveryBudget()
        assertEquals(RecoveryBudget.Decision.Refresh(1_000L),
            empty.next(emptyList(), 0, "", lineCount = 0, currentLineIndex = 0))
        assertEquals(RecoveryBudget.Decision.Exhausted,
            empty.next(emptyList(), 0, "", lineCount = 0, currentLineIndex = 0))
        // 退避阶梯
        assertEquals(1_000L, RecoveryBudget.backoffFor(0))
        assertEquals(3_000L, RecoveryBudget.backoffFor(1))
        assertEquals(6_000L, RecoveryBudget.backoffFor(2))
        assertEquals(6_000L, RecoveryBudget.backoffFor(99))
    }
}
