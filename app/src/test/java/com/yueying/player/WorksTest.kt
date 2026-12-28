package com.yueying.player

import com.yueying.player.data.catalog.CatalogItem
import com.yueying.player.data.catalog.CatalogSql
import com.yueying.player.data.catalog.Works
import com.yueying.player.domain.model.ContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * works 派生合并单测（阶段3）：归一化保季/年份、误合并防护
 * （同名不同年/集数悬殊/成人普通）、模式隔离、重建幂等。
 */
class WorksTest {

    private fun item(
        source: String, id: String, title: String,
        year: Int? = null, ep: Int? = null, adult: Boolean? = null,
        type: ContentType = ContentType.VIDEO,
    ) = CatalogItem(source, id, title, year = year, epCount = ep,
        adultHint = adult, type = type)

    // ---------- 归一化 ----------

    @Test
    fun normStripsNoiseKeepsSeason() {
        assertEquals(
            Works.normKey("庆余年 第二季【高清】"),
            Works.normKey("庆余年第2季 全36集"))
        assertEquals(
            Works.normKey("庆余年 Season 2"),
            Works.normKey("庆余年 S02 国语"))
        // 第一季与无标记本体同键，第二季单独
        assertEquals(Works.normKey("庆余年"), Works.normKey("庆余年 第一季"))
        assertFalse(Works.normKey("庆余年") == Works.normKey("庆余年 第二季"))
        // 尾部数字保留
        assertFalse(Works.normKey("庆余年") == Works.normKey("庆余年2"))
        // 画质/完结后缀剥掉
        assertEquals(Works.normKey("长安的荔枝"), Works.normKey("长安的荔枝 完结 1080p"))
        // 类型不同不同键
        assertFalse(
            Works.normKey("同名", ContentType.VIDEO) ==
                Works.normKey("同名", ContentType.ARTICLE))
        // 泛名过短不合并
        assertEquals("", Works.normKey("剧"))
    }

    @Test
    fun extractYearAndEpCount() {
        assertEquals(2024, Works.yearOf("某剧（2024）"))
        assertEquals(80, Works.epCountOf("全80集"))
        assertEquals(40, Works.epCountOf("更新至第40集"))
        assertEquals(null, Works.epCountOf("连载中"))
    }

    // ---------- 分组与误合并防护 ----------

    @Test
    fun sameDramaMultiSourceMerges() {
        val groups = Works.group(listOf(
            item("a", "1", "总裁的替身新娘", year = 2025, ep = 80),
            item("b", "9", "总裁的替身新娘【高清】", year = 2025, ep = 78),
            item("c", "3", "另一部剧", year = 2025, ep = 60),
        ))
        val merged = groups.first { it.multiSource }
        assertEquals(2, merged.sourceCount)
        assertEquals(2, groups.size)
    }

    @Test
    fun sameNameDifferentYearNotMerged() {
        val groups = Works.group(listOf(
            item("a", "1", "射雕英雄传", year = 2003, ep = 42),
            item("b", "2", "射雕英雄传", year = 2017, ep = 52),
            item("c", "3", "射雕英雄传（2017）", ep = 52),
        ))
        assertEquals(2, groups.size)
        assertTrue(groups.any { it.members.size == 2 })
        assertTrue(groups.any { it.members.size == 1 })
    }

    @Test
    fun epCountFarApartNotMergedButProgressGapMerges() {
        // 12 集剪辑版 vs 80 集完整版：不合并
        val far = Works.group(listOf(
            item("a", "1", "同名剧", ep = 12),
            item("b", "2", "同名剧", ep = 80),
        ))
        assertEquals(2, far.size)
        // 连载进度差 40 vs 60：合并
        val near = Works.group(listOf(
            item("a", "1", "同名剧", ep = 40),
            item("b", "2", "同名剧", ep = 60),
        ))
        assertEquals(1, near.size)
    }

    @Test
    fun adultAndNormalNeverMerge() {
        val groups = Works.group(listOf(
            item("a", "1", "同名剧", adult = false),
            item("b", "2", "同名剧", adult = true),
        ))
        assertEquals(2, groups.size)
        assertFalse(Works.compatible(
            item("a", "1", "x剧", adult = false),
            item("b", "2", "x剧", adult = true)))
    }

    @Test
    fun seasonSplitNotMerged() {
        val groups = Works.group(listOf(
            item("a", "1", "庆余年", ep = 46),
            item("b", "2", "庆余年 第二季", ep = 36),
            item("c", "3", "庆余年 S02", ep = 36),
        ))
        assertEquals(2, groups.size)
        assertTrue(groups.any { it.members.size == 2 })
    }

    @Test
    fun chainConflictDoesNotPullAllTogether() {
        // A(2003) ~ B(未知年) ~ C(2017)：B 只能进一簇，A/C 不共簇
        val groups = Works.group(listOf(
            item("a", "1", "同名剧", year = 2003),
            item("b", "2", "同名剧"),
            item("c", "3", "同名剧", year = 2017),
        ))
        assertEquals(2, groups.size)
        val withA = groups.first { g -> g.members.any { it.sourceId == "a" } }
        assertFalse(withA.members.any { it.sourceId == "c" })
    }

    // ---------- 幂等与最优源 ----------

    @Test
    fun rebuildIdempotentAndOrderIndependent() {
        val items = listOf(
            item("b", "2", "剧甲", year = 2024, ep = 50),
            item("a", "1", "剧甲【高清】", year = 2024, ep = 50),
            item("c", "3", "剧乙", year = 2023, ep = 30),
            item("a", "4", "剧乙", year = 2023, ep = 30),
        )
        val first = Works.group(items)
        val second = Works.group(items.reversed())
        assertEquals(first.map { it.workId }, second.map { it.workId })
        assertEquals(
            first.map { g -> g.members.map { it.sourceId + it.rawId } },
            second.map { g -> g.members.map { it.sourceId + it.rawId } })
        // 再跑一次完全一致（派生重建幂等）
        assertEquals(first, Works.group(items))
    }

    @Test
    fun bestMemberByHealthThenEpCount() {
        val members = listOf(
            item("low", "1", "剧甲", ep = 80),
            item("high", "2", "剧甲", ep = 40),
        )
        assertEquals("high", Works.bestMember(
            members, mapOf("low" to 20, "high" to 95))?.sourceId)
        // 健康相同取集数全者
        assertEquals("low", Works.bestMember(
            members, mapOf("low" to 70, "high" to 70))?.sourceId)
    }

    // ---------- schema 隔离口径 ----------

    @Test
    fun worksTablesScopedByMode() {
        val ddl = CatalogSql.CREATE_TABLES.joinToString("\n")
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS works"))
        assertTrue(ddl.contains("adultScope"))
        assertTrue(ddl.contains("work_members"))
        assertTrue(CatalogSql.DROP_TABLES.any { it.contains("works") })
    }
}
