package com.yueying.player

import com.yueying.player.data.CrashLog
import com.yueying.player.data.CrossSource
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.db.HistoryEntity
import com.yueying.player.data.db.SchemaSql
import com.yueying.player.data.source.GuardedAdapter
import com.yueying.player.data.source.RuleDraft
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.guardDetail
import com.yueying.player.data.source.guardItems
import com.yueying.player.data.source.guardStreams
import com.yueying.player.data.source.unwrapAs
import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Episode
import com.yueying.player.domain.model.EpisodeRef
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.Page
import com.yueying.player.domain.model.PlayLine
import com.yueying.player.domain.model.SearchQuery
import com.yueying.player.domain.model.SourceManifest
import com.yueying.player.domain.model.Stream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M 批纯逻辑单测：跨源找回/出口校验/规则编辑器/脱敏/迁移链。 */
class MBatchTest {

    // ---- 跨源找回 #15 ----

    @Test fun normalizeStripsSuffixAndBrackets() {
        assertEquals("某某短剧", CrossSource.normalizeTitle("【高清】某某短剧 第2季"))
        assertEquals("某某短剧", CrossSource.normalizeTitle("某某短剧（2024）全80集"))
        assertEquals("abc", CrossSource.normalizeTitle("ＡＢＣ"))
    }

    @Test fun scoreExactAliasContains() {
        assertEquals(100, CrossSource.score("某某短剧", "某某短剧 第1季"))
        assertEquals(95, CrossSource.score("某某短剧", "别名剧", listOf("别名剧")))
        assertTrue(CrossSource.score("某某短剧", "某某短剧之续集") in 60..94)
        assertTrue(CrossSource.score("某某短剧", "完全无关") < 60)
    }

    @Test fun variantsDedupAndCap() {
        val v = CrossSource.queryVariants("某某短剧 第2季", listOf("别名剧"))
        assertTrue(v.size <= 4)
        assertEquals(v.distinct(), v)
        assertTrue("别名剧" in v)
    }

    @Test fun episodeNumberForms() {
        assertEquals(12, CrossSource.episodeNumber("第12集"))
        assertEquals(12, CrossSource.episodeNumber("第十二集"))
        assertEquals(3, CrossSource.episodeNumber("EP03"))
        assertEquals(105, CrossSource.episodeNumber("第一百零五集"))
        assertNull(CrossSource.episodeNumber("番外"))
    }

    @Test fun migrateProgressByEpisodeNumber() {
        val old = listOf(
            HistoryEntity("k1", "old", "1", "剧", null, "第2集", "http://x/2",
                5000, 60000, 100),
            HistoryEntity("k2", "old", "1", "剧", null, "第99集", "http://x/99",
                1, 60000, 101),
        )
        val newItem = Item(ItemRef("new", "9"), "剧")
        val detail = Detail(newItem, lines = listOf(PlayLine("0", "播放",
            listOf(
                Episode(EpisodeRef("new", "9", "0", "e1"), "第1集", 0),
                Episode(EpisodeRef("new", "9", "0", "e2"), "EP02", 1),
            ))))
        val migrated = CrossSource.migrateProgress(old, newItem, detail)
        assertEquals(1, migrated.size)
        assertEquals("new", migrated[0].sourceId)
        assertEquals(5000, migrated[0].positionMs)
        assertEquals("", migrated[0].streamUrl) // 旧直链不带过去
        assertTrue(migrated[0].key.endsWith("e2"))
    }

    // ---- 出口校验 #19 ----

    @Test fun guardItemsCleans() {
        val items = listOf(
            Item(ItemRef("other", "1"), " 标题 ", " "),
            Item(ItemRef("s", "1"), "重复"),
            Item(ItemRef("s", ""), "空id"),
            Item(ItemRef("s", "2"), "  "),
        )
        val out = guardItems(items, "s")
        assertEquals(1, out.size)
        assertEquals("s", out[0].ref.sourceId) // 强制回本源
        assertEquals("标题", out[0].title)
        assertNull(out[0].coverUrl)
    }

    @Test fun guardDetailDedupAndReindex() {
        val item = Item(ItemRef("s", "1"), "剧")
        val detail = Detail(item, lines = listOf(PlayLine("0", "", listOf(
            Episode(EpisodeRef("x", "1", "9", "e1"), "", 7),
            Episode(EpisodeRef("x", "1", "9", "e1"), "重复集", 8),
            Episode(EpisodeRef("x", "1", "9", ""), "空集", 9),
        ))))
        val out = guardDetail(detail, "s")
        assertEquals(1, out.lines[0].episodes.size)
        assertEquals(0, out.lines[0].episodes[0].index)
        assertEquals("第1集", out.lines[0].episodes[0].name)
        assertEquals("s", out.lines[0].episodes[0].ref.sourceId)
        assertEquals("0", out.lines[0].episodes[0].ref.lineId)
    }

    @Test fun guardStreamsFilters() {
        val out = guardStreams(listOf(
            Stream("https://a/1.m3u8"), Stream("https://a/1.m3u8"),
            Stream("ftp://a/2"), Stream("  ")))
        assertEquals(1, out.size)
    }

    @Test fun guardedAdapterUnwrap() = runBlocking {
        val fake = object : SourceAdapter {
            override val manifest = SourceManifest("s", "源", "t",
                listOf("https://example.com"))
            override suspend fun categories() = listOf(
                Category("a", "甲"), Category("a", "甲重复"), Category("b", " "))
            override suspend fun list(query: ListQuery) = Page(
                listOf(Item(ItemRef("s", "1"), "剧")), false)
            override suspend fun search(query: SearchQuery) = list(query.let {
                ListQuery(page = it.page) })
            override suspend fun detail(ref: ItemRef) =
                Detail(Item(ref, "剧"))
            override suspend fun resolve(episode: EpisodeRef) =
                listOf(Stream("https://a/1.m3u8"))
        }
        val guarded = GuardedAdapter(fake)
        assertEquals(1, guarded.categories().size)
        assertNotNull(guarded.unwrapAs<SourceAdapter>())
        assertTrue(guarded.unwrapAs<SourceAdapter>() === fake)
    }

    // ---- 规则编辑器 #16 ----

    @Test fun ruleDraftValidateAndExportImport() {
        val draft = RuleDraft(name = "测试站", base = "https://example.com")
        assertNull(draft.validate())
        val rule = draft.toRule()
        assertTrue(rule.containsKey("list"))
        assertTrue(rule.containsKey("detail"))
        assertTrue(rule.containsKey("play"))
        val back = RuleDraft.importText(draft.exportText())
        assertEquals(draft.name, back.name)
        assertEquals(draft.base, back.base)
        assertEquals(draft.sourceId(), back.sourceId())
        assertTrue(draft.sourceId().startsWith("localrule-"))
    }

    @Test fun ruleDraftRejectsBadInput() {
        assertNotNull(RuleDraft(name = "", base = "https://example.com").validate())
        assertNotNull(RuleDraft(name = "x", base = "not a url").validate())
        assertNotNull(RuleDraft(name = "x", base = "https://example.com",
            detailPath = "/detail.html").validate()) // 缺 {id}
        assertNotNull(RuleDraft(name = "x", base = "https://example.com",
            listPath = "https://evil.example/list").validate()) // 路径须站内
    }

    // ---- 崩溃脱敏 #5 ----

    @Test fun redactUrlKeepsHostOnly() {
        assertEquals("https://example.com/…",
            CrashLog.redactUrl("https://example.com/path/标题?token=abc"))
        val text = CrashLog.redact("失败 https://a.example/vod/1.html?t=secret123456")
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("/vod/"))
    }

    // ---- 数据地基 #20 ----

    @Test fun migrationChainContiguous() {
        val chain = AppDatabase.ALL_MIGRATIONS.map { it.startVersion to it.endVersion }
        assertEquals(listOf(1 to 2, 2 to 3, 3 to 4, 4 to 5), chain)
    }

    @Test fun indexesCoverHotQueries() {
        val sql = SchemaSql.INDEXES.joinToString("\n")
        assertTrue(sql.contains("`history` (`updatedAt`)"))
        assertTrue(sql.contains("`search_history` (`mode`, `sortOrder`)"))
        assertTrue(sql.contains("`deleted_items` (`sourceId`)"))
        assertTrue(sql.contains("`local_items` (`sourceId`, `updatedAt`)"))
        assertTrue(SchemaSql.INDEXES.all { it.contains("IF NOT EXISTS") })
    }
}
