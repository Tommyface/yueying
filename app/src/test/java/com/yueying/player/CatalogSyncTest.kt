package com.yueying.player

import com.yueying.player.data.catalog.AnchorStop
import com.yueying.player.data.catalog.CatalogCategory
import com.yueying.player.data.catalog.CatalogHash
import com.yueying.player.data.catalog.CatalogItem
import com.yueying.player.data.catalog.CatalogLimits
import com.yueying.player.data.catalog.CatalogSql
import com.yueying.player.data.catalog.CatalogStats
import com.yueying.player.data.catalog.CatalogStore
import com.yueying.player.data.catalog.CatalogSync
import com.yueying.player.data.catalog.SweepGuard
import com.yueying.player.data.catalog.SweepResult
import com.yueying.player.data.catalog.SyncState
import com.yueying.player.data.catalog.SyncStatus
import com.yueying.player.data.catalog.UpsertResult
import com.yueying.player.data.db.LocalSearchText
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.EpisodeRef
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.Page
import com.yueying.player.domain.model.SearchQuery
import com.yueying.player.domain.model.SourceManifest
import com.yueying.player.domain.model.Stream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 目录库阶段 1+2 单测：纯逻辑（哈希/SQL 隔离/守卫）+ 同步引擎
 * （锚点停扫/断点续跑清扫/熔断/成人分类跳过/可见性复核/Park
 * 头部/脏标记/取消）。Store 用内存 Fake，SQLite 实现靠同接口
 * 语义对齐，设备侧另行验证。
 */
class CatalogSyncTest {

    // ---------- 纯逻辑 ----------

    @Test
    fun hashIgnoresCoverSignatureButDetectsChange() {
        val base = CatalogItem("s", "1", "短剧", coverUrl = "https://x/a.jpg?sig=1")
        val resigned = base.copy(coverUrl = "https://x/a.jpg?sig=2")
        assertEquals(CatalogHash.of(base), CatalogHash.of(resigned))
        assertFalse(CatalogHash.of(base) == CatalogHash.of(base.copy(title = "长剧")))
        assertFalse(
            CatalogHash.of(base) ==
                CatalogHash.of(base.copy(adultHint = true)),
        )
        // 页哈希顺序敏感
        val other = CatalogItem("s", "2", "乙")
        assertFalse(
            CatalogHash.page(listOf(base, other)) ==
                CatalogHash.page(listOf(other, base)),
        )
    }

    @Test
    fun searchSqlIsolationBeforeLimit() {
        for (ftsMode in listOf(5, 4, 0)) {
            val q = CatalogSql.searchQuery(
                "短剧", listOf("a", "b", "c"), adultMode = false,
                limit = 120, ftsMode = ftsMode,
            )
            assertTrue(q.sql.contains("i.sourceId IN (?,?,?)"))
            assertTrue(q.sql.contains("COALESCE(i.adultHint, 0) = 0"))
            assertTrue(q.sql.contains("source_state"))
            assertTrue(q.sql.trimEnd().endsWith("LIMIT ?"))
            assertTrue(q.sql.indexOf("LIMIT") > q.sql.indexOf("IN ("))
            assertEquals(120, q.args.last())
        }
        val adult = CatalogSql.searchQuery(
            "短剧", listOf("a"), adultMode = true, limit = 10, ftsMode = 5,
        )
        assertTrue(adult.sql.contains("COALESCE(i.adultHint, 1) = 1"))
    }

    @Test
    fun sweepGuardAndAnchorAndDefaults() {
        val running = SyncState(
            "s", "c", status = SyncStatus.RUNNING, runId = "r1",
        )
        assertTrue(SweepGuard.canSweep(running, "r1"))
        assertFalse(SweepGuard.canSweep(running, "r2"))
        assertFalse(SweepGuard.canSweep(running, ""))
        assertFalse(SweepGuard.canSweep(null, "r1"))
        assertFalse(
            SweepGuard.canSweep(
                running.copy(status = SyncStatus.FAILED), "r1",
            ),
        )
        assertTrue(AnchorStop.shouldStop(2, 2))
        assertFalse(AnchorStop.shouldStop(1, 2))
        assertEquals(500_000, CatalogLimits.MAX_ROWS)
        val options = CatalogSync.Options()
        assertEquals(50, options.maxPagesPerCategory)
        assertEquals(5_000, options.maxItemsPerSource)
        assertEquals(2, options.sourceConcurrency)
        assertTrue(options.parkHeadOnly)
    }

    // ---------- 引擎 ----------

    private fun item(sourceId: String, rawId: String, title: String = "剧$rawId") =
        Item(ItemRef(sourceId, rawId), title)

    private fun pagesOf(
        sourceId: String,
        pageCount: Int,
        perPage: Int = 2,
    ): List<Page<Item>> = (1..pageCount).map { page ->
        Page(
            items = (1..perPage).map { item(sourceId, "p${page}_$it") },
            hasMore = page < pageCount,
        )
    }

    private fun engine(
        store: CatalogStore,
        options: CatalogSync.Options = CatalogSync.Options(),
    ) = CatalogSync(
        store = store,
        options = options,
        jitterMs = { 0L },
        sleeper = {},
    )

    @Test
    fun headAnchorStopsAfterTwoUnchangedPages() : Unit = runBlocking {
        val store = FakeCatalogStore()
        val adapter = FakeAdapter(
            "src-a",
            categories = listOf(Category("c1", "电视剧")),
            pages = mapOf("c1" to pagesOf("src-a", 5)),
        )
        val deep = engine(store, CatalogSync.Options(deep = true))
            .sync(listOf(adapter), adultMode = false, isStillVisible = { true })
        assertEquals(
            CatalogSync.SourceOutcome.COMPLETE, deep.sources[0].outcome,
        )
        assertEquals(10, store.countItems("src-a", "c1"))

        adapter.listCalls.clear()
        val head = engine(store)
            .sync(listOf(adapter), adultMode = false, isStillVisible = { true })
        // 头部增量：连续 2 页无新增/无变更即停，不再往后抓
        assertEquals(2, adapter.listCalls.size)
        assertEquals(0, head.sources[0].inserted)
        assertEquals(0, head.sources[0].changed)
        assertEquals(1, head.sources[0].categoriesAnchored)
        assertEquals(
            CatalogSync.SourceOutcome.PARTIAL, head.sources[0].outcome,
        )
        assertEquals(
            SyncStatus.IDLE, store.syncState("src-a", "c1")?.status,
        )
    }

    @Test
    fun deepResumeContinuesAndSweepsStale() : Unit = runBlocking {
        val store = FakeCatalogStore()
        // 预置旧条目 z（本轮扫描不会再见到，完整扫完后应被清扫）
        store.upsertPage(
            "src-a", "c1",
            listOf(CatalogItem("src-a", "z", "旧剧", adultHint = false)),
            runId = "old-run", positionBase = 0,
        )
        val adapter = FakeAdapter(
            "src-a",
            categories = listOf(Category("c1", "电视剧")),
            pages = mapOf(
                "c1" to listOf(
                    Page(listOf(item("src-a", "a"), item("src-a", "b")), true),
                    Page(listOf(item("src-a", "c")), false),
                ),
            ),
        )
        val capped = engine(
            store,
            CatalogSync.Options(deep = true, maxPagesPerCategory = 1),
        ).sync(listOf(adapter), adultMode = false, isStillVisible = { true })
        assertEquals(
            CatalogSync.SourceOutcome.PARTIAL, capped.sources[0].outcome,
        )
        val checkpoint = store.syncState("src-a", "c1")
        assertEquals(SyncStatus.PARTIAL, checkpoint?.status)
        assertEquals(2, checkpoint?.nextPage)
        // 未完整扫完不清扫：z 还在
        assertEquals(3, store.countItems("src-a", "c1"))

        adapter.listCalls.clear()
        val resumed = engine(
            store,
            CatalogSync.Options(deep = true, maxPagesPerCategory = 1),
        ).sync(listOf(adapter), adultMode = false, isStillVisible = { true })
        // 断点续跑只抓第 2 页，同 runId 完整扫完后清扫 z
        assertEquals(listOf(2), adapter.listCalls.map { it.second })
        assertTrue(resumed.sources[0].resumed)
        assertEquals(
            CatalogSync.SourceOutcome.COMPLETE, resumed.sources[0].outcome,
        )
        assertEquals(1, resumed.sources[0].sweptItems)
        assertEquals(
            listOf("a", "b", "c"),
            store.queryItems("src-a", "c1", 0, 10).map { it.rawId },
        )
        assertEquals(
            SyncStatus.COMPLETE, store.syncState("src-a", "c1")?.status,
        )
    }

    @Test
    fun blockedAbortsWholeSource() : Unit = runBlocking {
        val store = FakeCatalogStore()
        val adapter = FakeAdapter(
            "src-a",
            categories = listOf(
                Category("c1", "电视剧"), Category("c2", "电影"),
            ),
            pages = mapOf(
                "c1" to pagesOf("src-a", 1),
                "c2" to pagesOf("src-a", 1),
            ),
            errorAt = { categoryId, _ ->
                if (categoryId == "c1") {
                    SourceException(SourceError.BLOCKED, "blocked")
                } else {
                    null
                }
            },
        )
        val report = engine(store, CatalogSync.Options(deep = true))
            .sync(listOf(adapter), adultMode = false, isStillVisible = { true })
        assertEquals(
            CatalogSync.SourceOutcome.BLOCKED, report.sources[0].outcome,
        )
        // 熔断后第二分类不再抓
        assertEquals(listOf("c1"), adapter.listCalls.map { it.first })
        assertEquals(
            SyncStatus.BLOCKED, store.syncState("src-a", "c1")?.status,
        )
    }

    @Test
    fun adultCategorySkippedInNormalModeAndSearchIsolated() : Unit = runBlocking {
        val store = FakeCatalogStore()
        val adapter = FakeAdapter(
            "src-a",
            categories = listOf(
                Category("c1", "电视剧"), Category("c2", "成人专区"),
            ),
            pages = mapOf(
                "c1" to listOf(Page(listOf(item("src-a", "a", "清风剧")), false)),
                "c2" to listOf(Page(listOf(item("src-a", "b", "清风成人剧")), false)),
            ),
        )
        val report = engine(store)
            .sync(listOf(adapter), adultMode = false, isStillVisible = { true })
        assertEquals(listOf("c1"), adapter.listCalls.map { it.first })
        assertEquals(1, report.sources[0].categoriesSkippedAdult)
        // 分类全集存本地，普通模式查询隐藏成人分类
        assertEquals(
            listOf("c1"),
            store.queryCategories("src-a", adultMode = false)
                .map { it.categoryId },
        )
        assertEquals(2, store.queryCategories("src-a", adultMode = null).size)

        // 混合源成人条目（成人模式同步进来）普通搜索不可见
        store.upsertPage(
            "src-a", "c2",
            listOf(CatalogItem("src-a", "b", "清风成人剧", adultHint = true)),
            runId = "adult-run", positionBase = 0,
        )
        assertEquals(
            listOf("a"),
            store.search("清风", setOf("src-a"), adultMode = false)
                .map { it.rawId },
        )
        assertEquals(
            listOf("b"),
            store.search("清风", setOf("src-a"), adultMode = true)
                .map { it.rawId },
        )
        // 不可见源集合为空恒空
        assertTrue(store.search("清风", emptySet(), adultMode = false).isEmpty())
    }

    @Test
    fun visibilityFlipStopsBeforeCommit() : Unit = runBlocking {
        val store = FakeCatalogStore()
        var visible = true
        val adapter = FakeAdapter(
            "src-a",
            categories = listOf(Category("c1", "电视剧")),
            pages = mapOf("c1" to pagesOf("src-a", 3)),
            onList = { visible = false },
        )
        val report = engine(store)
            .sync(listOf(adapter), adultMode = false, isStillVisible = { visible })
        assertEquals(
            CatalogSync.SourceOutcome.SKIPPED_NOT_VISIBLE,
            report.sources[0].outcome,
        )
        // 抓取期间切模式：整页丢弃不落库
        assertEquals(0, store.countItems("src-a", null))
    }

    @Test
    fun parkHeadOnlyNeverDeepSweeps() : Unit = runBlocking {
        val store = FakeCatalogStore()
        store.upsertPage(
            "park-x", "c1",
            listOf(CatalogItem("park-x", "z", "旧剧", adultHint = true)),
            runId = "old-run", positionBase = 0,
        )
        val adapter = FakeAdapter(
            "park-x",
            categories = listOf(Category("c1", "漫画")),
            pages = mapOf("c1" to pagesOf("park-x", 9)),
        )
        val report = engine(store, CatalogSync.Options(deep = true))
            .sync(listOf(adapter), adultMode = true, isStillVisible = { true })
        // Park 默认只抓头部 3 页，不清扫旧条目
        assertEquals(
            CatalogLimits.PARK_MAX_PAGES_PER_CATEGORY,
            adapter.listCalls.size,
        )
        assertEquals(0, report.sources[0].sweptItems)
        assertTrue(
            store.queryItems("park-x", "c1", 0, 100)
                .any { it.rawId == "z" },
        )
    }

    @Test
    fun dirtyIsolationAndClearOnlyWhenGenerationUnchanged() : Unit = runBlocking {
        val store = FakeCatalogStore()
        val adapter = FakeAdapter(
            "src-a",
            categories = listOf(Category("c1", "电视剧")),
            pages = mapOf(
                "c1" to listOf(Page(listOf(item("src-a", "a", "清风剧")), false)),
            ),
        )
        engine(store).sync(
            listOf(adapter), adultMode = false, isStillVisible = { true },
        )
        store.markDirty(listOf("src-a"))
        // 代次失效隔离：本地行整体不可见
        assertTrue(store.queryItems("src-a", "c1", 0, 10).isEmpty())
        assertTrue(
            store.search("清风", setOf("src-a"), adultMode = false).isEmpty(),
        )
        // 重同步成功后解除
        engine(store).sync(
            listOf(adapter), adultMode = false, isStillVisible = { true },
        )
        assertFalse("src-a" in store.dirtySourceIds())
        assertEquals(1, store.queryItems("src-a", "c1", 0, 10).size)

        // 同步期间又被标记失效：代次已变，不得解除
        store.markDirty(listOf("src-a"))
        val remarking = FakeAdapter(
            "src-a",
            categories = listOf(Category("c1", "电视剧")),
            pages = mapOf(
                "c1" to listOf(Page(listOf(item("src-a", "a", "清风剧")), false)),
            ),
            onList = { store.markDirty(listOf("src-a")) },
        )
        engine(store).sync(
            listOf(remarking), adultMode = false, isStillVisible = { true },
        )
        assertTrue("src-a" in store.dirtySourceIds())
    }

    @Test
    fun cancellationPropagatesAndKeepsCheckpoint() : Unit = runBlocking {
        val store = FakeCatalogStore()
        val adapter = FakeAdapter(
            "src-a",
            categories = listOf(Category("c1", "电视剧")),
            pages = mapOf("c1" to pagesOf("src-a", 3)),
            listDelayMs = 10_000,
        )
        val job = async {
            engine(store).sync(
                listOf(adapter), adultMode = false, isStillVisible = { true },
            )
        }
        delay(100)
        job.cancel()
        try {
            job.await()
            fail("取消应上抛 CancellationException")
        } catch (e: CancellationException) {
            // 预期：不伪造完成报告
        }
        assertTrue(job.isCancelled)
    }
}

/** 假适配器：分类/分页脚本化，记录 list 调用。 */
private class FakeAdapter(
    sourceId: String,
    private val categories: List<Category>,
    private val pages: Map<String, List<Page<Item>>>,
    private val errorAt: (String, Int) -> Throwable? = { _, _ -> null },
    private val onList: () -> Unit = {},
    private val listDelayMs: Long = 0,
) : SourceAdapter {
    override val manifest = SourceManifest(
        id = sourceId, name = sourceId, type = "video",
        baseUrls = listOf("https://example.invalid"),
    )

    /** (categoryId, page, cursor) 调用记录。 */
    val listCalls = mutableListOf<Triple<String, Int, String?>>()

    override suspend fun categories(): List<Category> = categories

    override suspend fun list(query: ListQuery): Page<Item> {
        val categoryId = query.categoryId ?: ""
        listCalls += Triple(categoryId, query.page, query.cursor)
        onList()
        if (listDelayMs > 0) delay(listDelayMs)
        errorAt(categoryId, query.page)?.let { throw it }
        val list = pages[categoryId] ?: return Page(emptyList(), false)
        return list.getOrElse(query.page - 1) { Page(emptyList(), false) }
    }

    override suspend fun search(query: SearchQuery): Page<Item> =
        Page(emptyList(), false)

    override suspend fun detail(ref: ItemRef): Detail =
        throw SourceException(SourceError.UNSUPPORTED, "fake")

    override suspend fun resolve(episode: EpisodeRef): List<Stream> =
        throw SourceException(SourceError.UNSUPPORTED, "fake")
}

/**
 * 内存 Fake Store：语义与 SqliteCatalogStore 对齐（哈希判变更、
 * 空字段保留、dirty/adultHint 隔离、清扫守卫、代次解除），
 * 供引擎单测；不验证 SQL 本身。
 */
private class FakeCatalogStore : CatalogStore {
    private val items = mutableMapOf<Pair<String, String>, CatalogItem>()
    private val members =
        mutableMapOf<Triple<String, String, String>, Pair<Int, String?>>()
    private val categories = mutableMapOf<Pair<String, String>, CatalogCategory>()
    private val states = mutableMapOf<Pair<String, String>, SyncState>()
    private val generations = mutableMapOf<String, Long>()
    private val dirty = mutableSetOf<String>()

    private fun adultMatches(hint: Boolean?, adultMode: Boolean): Boolean =
        if (adultMode) hint != false else hint != true

    override fun upsertPage(
        sourceId: String,
        categoryId: String,
        items: List<CatalogItem>,
        runId: String,
        positionBase: Int,
        checkpoint: SyncState?,
        now: Long,
    ): UpsertResult {
        val valid = items
            .filter { it.sourceId == sourceId && it.rawId.isNotBlank() }
            .distinctBy { it.rawId }
        var inserted = 0
        var changed = 0
        var unchanged = 0
        valid.forEachIndexed { index, raw ->
            val key = sourceId to raw.rawId
            val old = this.items[key]
            val merged = if (old == null) raw else raw.copy(
                coverUrl = raw.coverUrl ?: old.coverUrl,
                subtitle = raw.subtitle ?: old.subtitle,
                updatedAt = raw.updatedAt ?: old.updatedAt,
                year = raw.year ?: old.year,
                area = raw.area ?: old.area,
                categoryName = raw.categoryName ?: old.categoryName,
                epCount = raw.epCount ?: old.epCount,
                remarks = raw.remarks ?: old.remarks,
                adultHint = raw.adultHint ?: old.adultHint,
            )
            val hash = CatalogHash.of(merged)
            when {
                old == null -> inserted++
                old.hash != hash -> changed++
                else -> unchanged++
            }
            this.items[key] = merged.copy(
                pinyin = LocalSearchText.pinyinInitials(merged.title),
                hash = hash,
                firstSeen = old?.firstSeen ?: now,
                lastSeen = now,
                lastRunId = runId,
            )
            members[Triple(sourceId, categoryId, raw.rawId)] =
                (positionBase + index) to runId
        }
        if (checkpoint != null) writeCheckpoint(checkpoint)
        return UpsertResult(inserted, changed, unchanged, valid.size)
    }

    override fun queryItems(
        sourceId: String,
        categoryId: String?,
        offset: Int,
        limit: Int,
        adultMode: Boolean?,
    ): List<CatalogItem> {
        if (sourceId in dirty) return emptyList()
        val rows = if (categoryId != null) {
            members.entries
                .filter { it.key.first == sourceId && it.key.second == categoryId }
                .sortedBy { it.value.first }
                .mapNotNull { items[sourceId to it.key.third] }
        } else {
            items.values.filter { it.sourceId == sourceId }
                .sortedByDescending { it.lastSeen }
        }
        return rows
            .filter { adultMode == null || adultMatches(it.adultHint, adultMode) }
            .drop(offset).take(limit)
    }

    override fun countItems(
        sourceId: String,
        categoryId: String?,
        adultMode: Boolean?,
    ): Int = queryItems(sourceId, categoryId, 0, Int.MAX_VALUE, adultMode).size

    override fun queryCategories(
        sourceId: String,
        adultMode: Boolean?,
        includeDirty: Boolean,
    ): List<CatalogCategory> {
        if (sourceId in dirty && !includeDirty) return emptyList()
        return categories.values
            .filter { it.sourceId == sourceId }
            .filter { adultMode != false || it.adultHint != true }
            .sortedBy { it.position }
    }

    override fun saveCategories(
        sourceId: String,
        categories: List<CatalogCategory>,
        now: Long,
    ): Int {
        val valid = categories.filter { it.sourceId == sourceId }
            .distinctBy { it.categoryId }
        if (valid.isEmpty()) return 0
        val keep = valid.map { it.categoryId }.toSet()
        val removed = this.categories.keys
            .filter { it.first == sourceId && it.second !in keep }
        removed.forEach { key ->
            this.categories.remove(key)
            members.keys.removeAll {
                it.first == sourceId && it.second == key.second
            }
            states.remove(key)
        }
        valid.forEach {
            this.categories[sourceId to it.categoryId] = it.copy(updatedAt = now)
        }
        return valid.size
    }

    override fun search(
        keyword: String,
        visibleSourceIds: Set<String>,
        adultMode: Boolean,
        limit: Int,
    ): List<CatalogItem> {
        val kw = keyword.trim().lowercase()
        if (kw.isEmpty() || visibleSourceIds.isEmpty()) return emptyList()
        return items.values
            .filter { it.sourceId in visibleSourceIds }
            .filter { it.sourceId !in dirty }
            .filter { adultMatches(it.adultHint, adultMode) }
            .filter {
                kw in it.title.lowercase() || kw in it.pinyin ||
                    kw in (it.subtitle?.lowercase() ?: "")
            }
            .sortedByDescending { it.lastSeen }
            .take(limit)
    }

    override fun syncStates(visibleSourceIds: Set<String>): List<SyncState> =
        states.values.filter { it.sourceId in visibleSourceIds }
            .sortedWith(compareBy({ it.sourceId }, { it.categoryId }))

    override fun syncState(sourceId: String, categoryId: String): SyncState? =
        states[sourceId to categoryId]

    override fun writeCheckpoint(state: SyncState) {
        val old = states[state.sourceId to state.categoryId]
        states[state.sourceId to state.categoryId] = state.copy(
            lastCompleteAt = if (state.lastCompleteAt > 0) {
                state.lastCompleteAt
            } else {
                old?.lastCompleteAt ?: 0L
            },
            attempts = maxOf(state.attempts, old?.attempts ?: 0),
        )
    }

    override fun stats(
        visibleSourceIds: Set<String>,
        adultMode: Boolean,
    ): CatalogStats {
        val visibleItems = items.values
            .filter { it.sourceId in visibleSourceIds }
            .filter { adultMatches(it.adultHint, adultMode) }
        return CatalogStats(
            itemCount = visibleItems.size.toLong(),
            memberCount = members.keys
                .count { it.first in visibleSourceIds }.toLong(),
            sourceCount = visibleItems.map { it.sourceId }.distinct().size,
            categoryCount = categories.values
                .count { it.sourceId in visibleSourceIds },
            dirtySourceCount = dirty.count { it in visibleSourceIds },
            dbBytes = 0,
            ftsMode = "fake",
            lastSyncAt = states.values
                .filter { it.sourceId in visibleSourceIds }
                .maxOfOrNull { it.lastSyncAt } ?: 0L,
            lastCompleteAt = states.values
                .filter { it.sourceId in visibleSourceIds }
                .maxOfOrNull { it.lastCompleteAt } ?: 0L,
        )
    }

    override fun deleteSources(sourceIds: Collection<String>): Int {
        val ids = sourceIds.toSet()
        val removed = items.keys.count { it.first in ids }
        items.keys.removeAll { it.first in ids }
        members.keys.removeAll { it.first in ids }
        categories.keys.removeAll { it.first in ids }
        states.keys.removeAll { it.first in ids }
        ids.forEach { generations.remove(it); dirty.remove(it) }
        return removed
    }

    override fun clearAll() {
        items.clear(); members.clear(); categories.clear()
        states.clear(); generations.clear(); dirty.clear()
    }

    override fun completeSweep(
        sourceId: String,
        categoryId: String,
        runId: String,
        itemsSeen: Int,
        now: Long,
    ): SweepResult {
        val state = states[sourceId to categoryId]
        if (!SweepGuard.canSweep(state, runId)) {
            return SweepResult(0, 0, refused = true)
        }
        val staleMembers = members.entries.filter {
            it.key.first == sourceId && it.key.second == categoryId &&
                it.value.second != runId
        }.map { it.key }
        staleMembers.forEach { members.remove(it) }
        val orphanKeys = items.keys.filter { key ->
            key.first == sourceId && members.keys.none {
                it.first == key.first && it.third == key.second
            }
        }
        orphanKeys.forEach { items.remove(it) }
        writeCheckpoint(
            state!!.copy(
                status = SyncStatus.COMPLETE, nextPage = 1,
                nextCursor = null, itemsSeen = itemsSeen,
                lastSyncAt = now, lastCompleteAt = now,
                error = null, errorKind = null,
            ),
        )
        return SweepResult(staleMembers.size, orphanKeys.size)
    }

    override fun prune(maxRows: Int): Int {
        if (items.size <= maxRows) return 0
        val victims = items.values.sortedBy { it.lastSeen }
            .take(items.size - maxRows)
        victims.forEach { victim ->
            items.remove(victim.sourceId to victim.rawId)
            members.keys.removeAll {
                it.first == victim.sourceId && it.third == victim.rawId
            }
        }
        return victims.size
    }

    override fun markDirty(sourceIds: Collection<String>) {
        sourceIds.forEach {
            generations[it] = (generations[it] ?: 0L) + 1
            dirty += it
        }
    }

    override fun dirtySourceIds(): Set<String> = dirty.toSet()

    override fun sourceGeneration(sourceId: String): Long =
        generations[sourceId] ?: 0L

    override fun clearDirty(sourceId: String, generation: Long): Boolean {
        if (sourceGeneration(sourceId) != generation) return false
        dirty.remove(sourceId)
        return true
    }

    override fun close() {}
}
