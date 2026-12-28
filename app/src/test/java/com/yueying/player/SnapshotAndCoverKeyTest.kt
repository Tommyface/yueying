package com.yueying.player

import com.yueying.player.data.SnapshotStore
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.ui.coverCacheKey
import com.yueying.player.ui.refererHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * 阶段0：SnapshotStore 分类快照分文件/续期节流/上限 + 封面缓存键收敛。
 * 只测纯函数（文件 IO 依赖 Android Context，不在 JVM 单测范围）。
 */
class SnapshotAndCoverKeyTest {

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // ---------- 分类快照文件名 ----------

    @Test
    fun defaultCategoryKeepsLegacyFileName() {
        // 默认分类（null/空白）沿用旧文件名，旧快照零迁移
        assertEquals(sha256("srcA") + ".json",
            SnapshotStore.snapshotFileName("srcA", null))
        assertEquals(sha256("srcA") + ".json",
            SnapshotStore.snapshotFileName("srcA", ""))
        assertEquals(sha256("srcA") + ".json",
            SnapshotStore.snapshotFileName("srcA", "  "))
    }

    @Test
    fun categoryFilesAreDistinctAndShareSourcePrefix() {
        val def = SnapshotStore.snapshotFileName("srcA", null)
        val cat1 = SnapshotStore.snapshotFileName("srcA", "movie")
        val cat2 = SnapshotStore.snapshotFileName("srcA", "tv")
        val otherSrc = SnapshotStore.snapshotFileName("srcB", "movie")
        assertEquals(sha256("srcA") + "__" + sha256("movie") + ".json", cat1)
        assertNotEquals(def, cat1)
        assertNotEquals(cat1, cat2)
        assertNotEquals(cat1, otherSrc)
        // 分类 id 含空格/斜杠等不清洗进文件名（哈希），不串文件
        assertNotEquals(
            SnapshotStore.snapshotFileName("srcA", "a/b"),
            SnapshotStore.snapshotFileName("srcA", "a b"))
    }

    @Test
    fun deleteSweepMatchesAllCategoriesOfSourceOnly() {
        val src = "srcA"
        assertTrue(SnapshotStore.isSnapshotFileOf(
            SnapshotStore.snapshotFileName(src, null), src))
        assertTrue(SnapshotStore.isSnapshotFileOf(
            SnapshotStore.snapshotFileName(src, "movie"), src))
        assertTrue(SnapshotStore.isSnapshotFileOf(
            SnapshotStore.snapshotFileName(src, "movie") + ".tmp-1234", src))
        assertTrue(SnapshotStore.isSnapshotFileOf(
            SnapshotStore.snapshotFileName(src, null) + ".tmp-1234", src))
        // 他源的默认/分类文件不误伤
        assertFalse(SnapshotStore.isSnapshotFileOf(
            SnapshotStore.snapshotFileName("srcB", null), src))
        assertFalse(SnapshotStore.isSnapshotFileOf(
            SnapshotStore.snapshotFileName("srcB", "movie"), src))
        // 非快照文件不匹配
        assertFalse(SnapshotStore.isSnapshotFileOf("readme.json", src))
        assertFalse(SnapshotStore.isSnapshotFileOf(
            sha256(src) + "__" + sha256("movie") + ".txt", src))
    }

    @Test
    fun normalizeCategoryIdBlankIsDefault() {
        assertEquals(null, SnapshotStore.normalizeCategoryId(null))
        assertEquals(null, SnapshotStore.normalizeCategoryId(""))
        assertEquals(null, SnapshotStore.normalizeCategoryId("   "))
        // 非空白原样保留（不 trim，分类 id 可含空格）
        assertEquals(" movie ", SnapshotStore.normalizeCategoryId(" movie "))
    }

    // ---------- touch/renew 节流 ----------

    @Test
    fun renewThrottleOneHour() {
        val t0 = 1_700_000_000_000L
        val hour = SnapshotStore.RENEW_THROTTLE_MS
        assertEquals(60 * 60_000L, hour)
        // 刚 save/touch 过：不写
        assertFalse(SnapshotStore.shouldRenew(t0, t0, t0 + 1))
        assertFalse(SnapshotStore.shouldRenew(t0, t0, t0 + hour - 1))
        // 恰好 1h：不写（>1h 才写）
        assertFalse(SnapshotStore.shouldRenew(t0, t0, t0 + hour))
        // 超 1h：写
        assertTrue(SnapshotStore.shouldRenew(t0, t0, t0 + hour + 1))
        // lastCheckedAt 比 savedAt 新时以它为准（旧文件无 lastCheckedAt=0 回落 savedAt）
        assertFalse(SnapshotStore.shouldRenew(t0, t0 + hour, t0 + hour + 1))
        assertTrue(SnapshotStore.shouldRenew(t0, 0, t0 + hour + 1))
        // 时间戳缺失/损坏：允许续期校正
        assertTrue(SnapshotStore.shouldRenew(0, 0, t0))
        // 时钟大幅回拨（文件时间在未来 >5min）：重写校正；小幅未来不写
        assertTrue(SnapshotStore.shouldRenew(t0 + 10 * 60_000L, 0, t0))
        assertFalse(SnapshotStore.shouldRenew(t0 + 60_000L, 0, t0))
    }

    // ---------- 上限 ----------

    @Test
    fun capsRaised() {
        assertEquals(300, SnapshotStore.MAX_ITEMS)
        assertEquals(500, SnapshotStore.DETAIL_MAX_FILES)
    }

    @Test
    fun mergeHeadCapsAtMaxItems() {
        val fresh = (1..350).map { Item(ItemRef("s", "$it"), "剧$it") }
        val merged = SnapshotStore.mergeHead(emptyList(), fresh)
        assertEquals(SnapshotStore.MAX_ITEMS, merged.items.size)
        // 旧尾部拼接同样封顶
        val old = (1..300).map { Item(ItemRef("s", "old$it"), "旧$it") }
        val merged2 = SnapshotStore.mergeHead(old, fresh.take(50))
        assertEquals(SnapshotStore.MAX_ITEMS, merged2.items.size)
    }

    // ---------- 封面缓存键 ----------

    @Test
    fun refererHostExtraction() {
        assertEquals("example.com",
            refererHost("https://Example.COM:8443/path/page?x=1#frag"))
        assertEquals("example.com", refererHost("https://example.com"))
        assertEquals("example.com", refererHost("//example.com/a/b"))
        assertEquals("example.com", refererHost("example.com/a/b"))
        assertEquals("example.com",
            refererHost("https://user:pass@example.com/a"))
        assertEquals("::1", refererHost("http://[::1]:8080/a"))
        assertEquals("", refererHost(null))
        assertEquals("", refererHost(""))
        assertEquals("", refererHost("   "))
    }

    @Test
    fun coverCacheKeyIgnoresRefererPathAndUa() {
        val url = "https://cdn.example.com/cover/1.jpg"
        // 同 host 不同 Referer 路径：同键（跨页面/分类复用，不重复下载）
        assertEquals(
            coverCacheKey(url, "https://site.example.com/movie/list"),
            coverCacheKey(url, "https://site.example.com/tv/detail/9"))
        // 不同 Referer host：分键（防盗链占位图不串正图）
        assertNotEquals(
            coverCacheKey(url, "https://a.example.com/"),
            coverCacheKey(url, "https://b.example.com/"))
        // 键形态固定为 url|host，不含 Referer 全文
        assertEquals("$url|site.example.com",
            coverCacheKey(url, "https://site.example.com/movie/list"))
        assertEquals("$url|", coverCacheKey(url, null))
        assertEquals("|site.example.com",
            coverCacheKey(null, "https://site.example.com/"))
    }
}
