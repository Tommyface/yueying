package com.yueying.player

import com.yueying.player.data.PrefetchGate
import com.yueying.player.data.SerialCoalescingWriter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** S 批单测：进度落盘串行合并（防旧覆盖）+ 预取门控（缓冲/计量/过期）。 */
class ProgressAndPrefetchTest {

    // ---------- 进度落盘：同 key 只落最新，旧值不晚于新值 ----------

    @Test fun coalescesPendingWritesKeepingLatest() {
        val written = CopyOnWriteArrayList<Long>()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val done = CountDownLatch(1)
        val writer = SerialCoalescingWriter(
            CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)))
        // 第一笔占住队列，后续同 key 多笔应合并为最新一笔
        writer.submit("ep1") {
            firstStarted.countDown()
            releaseFirst.await(5, TimeUnit.SECONDS)
            written += 10_000L
        }
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        writer.submit("ep1") { written += 20_000L } // 应被合并丢弃
        writer.submit("ep1") { written += 30_000L } // 应被合并丢弃
        writer.submit("ep1") { written += 5_000L; done.countDown() } // seek 回退，最新为准
        releaseFirst.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        Thread.sleep(100) // 给被丢弃任务留出误执行窗口（不应发生）
        assertEquals(listOf(10_000L, 5_000L), written.toList())
    }

    @Test fun differentKeysBothWrittenInOrder() {
        val written = CopyOnWriteArrayList<String>()
        val done = CountDownLatch(1)
        val writer = SerialCoalescingWriter(
            CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)))
        writer.submit("ep1") { delay(50); written += "ep1" }
        writer.submit("ep2") { written += "ep2"; done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("ep1", "ep2"), written.toList())
    }

    @Test fun failedWriteDoesNotBlockQueue() {
        val written = CopyOnWriteArrayList<String>()
        val done = CountDownLatch(1)
        val writer = SerialCoalescingWriter(
            CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)))
        writer.submit("ep1") { throw IllegalStateException("db busy") }
        writer.submit("ep1") { written += "ok"; done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("ok"), written.toList())
    }

    // ---------- 预取门控 ----------

    private fun decide(
        isPlaying: Boolean = true,
        buffering: Boolean = false,
        bufferedAheadMs: Long = 20_000,
        remainingMs: Long = 600_000,
        metered: Boolean = false,
        waitedMs: Long = 6_000,
    ) = PrefetchGate.decide(isPlaying, buffering, bufferedAheadMs,
        remainingMs, metered, waitedMs)

    @Test fun prefetchOnlyWhenStableAndBuffered() {
        assertEquals(PrefetchGate.Decision.PREFETCH, decide())
        assertEquals(PrefetchGate.Decision.WAIT, decide(isPlaying = false))
        assertEquals(PrefetchGate.Decision.WAIT, decide(buffering = true))
        assertEquals(PrefetchGate.Decision.WAIT, decide(bufferedAheadMs = 5_000))
    }

    @Test fun meteredOrTimeoutGivesUp() {
        assertEquals(PrefetchGate.Decision.GIVE_UP, decide(metered = true))
        assertEquals(PrefetchGate.Decision.GIVE_UP,
            decide(waitedMs = PrefetchGate.MAX_WAIT_MS + 1))
    }

    @Test fun nearEndResolvesOnlyWithoutPreload() {
        assertEquals(PrefetchGate.Decision.RESOLVE_ONLY,
            decide(remainingMs = 10_000, bufferedAheadMs = 3_000))
        // 暂停/缓冲时临近片尾也不抢带宽
        assertEquals(PrefetchGate.Decision.WAIT,
            decide(remainingMs = 10_000, buffering = true))
    }

    @Test fun reuseChecksAgeAndExpiry() {
        val now = 1_000_000L
        assertTrue(PrefetchGate.reusable(now - 60_000, null, now))
        assertFalse(PrefetchGate.reusable(
            now - PrefetchGate.MAX_REUSE_AGE_MS, null, now))
        assertTrue(PrefetchGate.reusable(now - 60_000, now + 120_000, now))
        // 距过期不足 30 秒不复用，防切集后立刻失效
        assertFalse(PrefetchGate.reusable(now - 60_000, now + 20_000, now))
        assertFalse(PrefetchGate.reusable(now - 60_000, now - 1_000, now))
    }
}
