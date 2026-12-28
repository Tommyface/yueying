package com.yueying.player

import com.yueying.player.data.compareVersionNames
import com.yueying.player.data.isNewerVersion
import com.yueying.player.data.parseUpdatePayload
import com.yueying.player.data.UpdateInfo
import com.yueying.player.data.source.CategoryCache
import com.yueying.player.data.source.DeclarativeAdapter
import com.yueying.player.data.source.RulePack
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.data.source.basePool
import com.yueying.player.data.source.dedupedCategories
import com.yueying.player.data.source.dedupedItems
import com.yueying.player.data.source.htmlHasNextPage
import com.yueying.player.data.source.httpStatusError
import com.yueying.player.data.source.httpStatusRetryable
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
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

/**
 * 适配器契约 + 版本检查纯逻辑单测（P1-17 / P1-13），离线可跑。
 * 契约断言 [assertAdapterContract] 可复用于任何新适配器的样本/假实现：
 * 分类 id 不重复、条目 rawId 非空且同源唯一、剧集下标连续且引用自洽、
 * 流地址为 http(s) 非空。
 */
class ContractAndUpdateTest {

    private fun assertAdapterContract(adapter: SourceAdapter) = runBlocking {
        val cats = adapter.categories()
        assertEquals("分类 id 不得重复", cats.map { it.id }.distinct().size,
            cats.size)
        val page = adapter.list(ListQuery(page = 1))
        assertTrue("列表不得为空（契约样本）", page.items.isNotEmpty())
        assertTrue(page.items.all { it.ref.rawId.isNotBlank() })
        assertTrue(page.items.all { it.ref.sourceId == adapter.manifest.id })
        assertEquals("同源条目 id 不得重复",
            page.items.map { it.ref.rawId }.distinct().size, page.items.size)
        val detail = adapter.detail(page.items.first().ref)
        assertEquals(page.items.first().ref.rawId, detail.item.ref.rawId)
        val episodes = detail.lines.flatMap { it.episodes }
        assertTrue("详情须有剧集", episodes.isNotEmpty())
        detail.lines.forEach { line ->
            assertEquals(line.episodes.indices.toList(),
                line.episodes.map { it.index })
            line.episodes.forEach { ep ->
                assertEquals(adapter.manifest.id, ep.ref.sourceId)
                assertEquals(detail.item.ref.rawId, ep.ref.itemId)
                assertEquals(line.id, ep.ref.lineId)
                assertTrue(ep.ref.episodeId.isNotBlank())
            }
        }
        val streams = adapter.resolve(episodes.first().ref)
        assertTrue("取流不得为空", streams.isNotEmpty())
        assertTrue(streams.all {
            it.url.startsWith("http://") || it.url.startsWith("https://")
        })
    }

    @Test
    fun fakeAdapterSatisfiesContract() {
        val manifest = SourceManifest("fake", "假源", "api",
            listOf("https://example.invalid"))
        val item = Item(ItemRef("fake", "1"), "示例")
        val ep = Episode(EpisodeRef("fake", "1", "0", "e1"), "第1集", 0)
        val fake = object : SourceAdapter {
            override val manifest = manifest
            override suspend fun categories() =
                listOf(Category("all", "全部"))
            override suspend fun list(query: ListQuery) =
                Page(listOf(item), hasMore = false)
            override suspend fun search(query: SearchQuery) =
                Page(listOf(item), hasMore = false)
            override suspend fun detail(ref: ItemRef) =
                Detail(item, null, listOf(PlayLine("0", "线路", listOf(ep))))
            override suspend fun resolve(episode: EpisodeRef) =
                listOf(Stream("https://example.invalid/1.m3u8"))
        }
        assertAdapterContract(fake)
        // 默认预算与本地搜索标记
        assertEquals(20_000L, fake.callBudgetMs)
        assertFalse(fake.searchLocalOnly)
    }

    @Test
    fun dedupeAndBasePool() {
        val items = listOf(
            Item(ItemRef("s", "1"), "甲"), Item(ItemRef("s", "1"), "甲重复"),
            Item(ItemRef("s", ""), "空id"), Item(ItemRef("s", "2"), "乙"),
            Item(ItemRef("t", "1"), "异源同id保留"))
        assertEquals(listOf("s:1", "s:2", "t:1"),
            items.dedupedItems().map { "${it.ref.sourceId}:${it.ref.rawId}" })
        assertEquals(2, listOf(Category("", "全部"), Category("", "全部2"),
            Category("a", "甲")).dedupedCategories().size)
        val manifest = SourceManifest("s", "源", "api",
            listOf(" https://a.example.invalid/ ", "", "https://a.example.invalid"))
        assertEquals(listOf("https://a.example.invalid", "https://b.example.invalid"),
            manifest.basePool("https://b.example.invalid/"))
    }

    @Test
    fun errorClassificationAndRetry() {
        assertEquals(SourceError.NOT_FOUND, httpStatusError(404))
        assertEquals(SourceError.NOT_FOUND, httpStatusError(410))
        assertEquals(SourceError.BLOCKED, httpStatusError(403))
        assertEquals(SourceError.HTTP, httpStatusError(500))
        assertTrue(httpStatusRetryable(408))
        assertTrue(httpStatusRetryable(429))
        assertTrue(httpStatusRetryable(503))
        assertFalse(httpStatusRetryable(404))
        assertFalse(httpStatusRetryable(null))
        // isRetryable：HTTP 看状态码，其余看枚举
        assertTrue(SourceException(SourceError.NETWORK, "x").isRetryable)
        assertFalse(SourceException(SourceError.PARSE, "x").isRetryable)
        assertTrue(SourceException(SourceError.HTTP, "x",
            httpStatus = 500).isRetryable)
        assertFalse(SourceException(SourceError.HTTP, "x",
            httpStatus = 404).isRetryable)
        // mirrorRetryable：全站结论不换镜像，单域名问题可换
        assertFalse(SourceException(SourceError.NOT_FOUND, "x").mirrorRetryable)
        assertFalse(SourceException(SourceError.LOGIN_REQUIRED, "x").mirrorRetryable)
        assertFalse(SourceException(SourceError.CONFIG, "x").mirrorRetryable)
        assertTrue(SourceException(SourceError.BLOCKED, "x").mirrorRetryable)
        assertTrue(SourceException(SourceError.PARSE, "x").mirrorRetryable)
    }

    @Test
    fun htmlHasNextPageRules() {
        assertTrue(htmlHasNextPage(
            """<link rel="next" href="/x/2">""", 1, fallback = false))
        assertTrue(htmlHasNextPage(
            """<a href="/category/x/2/">2</a>""", 1, fallback = false))
        assertTrue(htmlHasNextPage(
            """<a href="/list?page=3">3</a>""", 2, fallback = false))
        // 有分页容器但无下一页链接 = 末页，不用 fallback 猜
        assertFalse(htmlHasNextPage(
            """<div class="pagination"><a href="/x/1/">1</a></div>""",
            1, fallback = true))
        // 无任何分页标记才用 fallback
        assertTrue(htmlHasNextPage("<div>内容</div>", 1, fallback = true))
        assertFalse(htmlHasNextPage("<div>内容</div>", 1, fallback = false))
    }

    @Test
    fun categoryCacheOnlyCachesComplete() {
        val cache = CategoryCache(ttlMs = 60_000)
        assertNull(cache.get())
        cache.put(listOf(Category("a", "甲")), complete = false)
        assertNull("回退分类不入缓存", cache.get())
        cache.put(emptyList(), complete = true)
        assertNull(cache.get())
        cache.put(listOf(Category("a", "甲")), complete = true)
        assertEquals(1, cache.get()?.size)
    }

    @Test
    fun safeRegexGate() {
        assertTrue(DeclarativeAdapter.isSafeRegex("""/detail/(\d+)/"""))
        assertFalse(DeclarativeAdapter.isSafeRegex(""))
        assertFalse(DeclarativeAdapter.isSafeRegex("a".repeat(257)))
        assertFalse("嵌套量词", DeclarativeAdapter.isSafeRegex("(a+)+"))
        assertFalse("回溯引用", DeclarativeAdapter.isSafeRegex("""(a)\1"""))
        assertFalse("环视", DeclarativeAdapter.isSafeRegex("a(?=b)"))
        assertFalse("非法正则", DeclarativeAdapter.isSafeRegex("(["))
        assertNull(DeclarativeAdapter.safeRegex("(a+)+"))
        assertNotNull(DeclarativeAdapter.safeRegex("""/play/(\d+)-(\d+)/"""))
    }

    @Test
    fun rulePackParseAndSha() {
        // 规范化 JSON：键排序、无空白（与 RulePack.canonical 口径一致）
        val rulesCanonical =
            """{"demo":{"detail":{"path":"/d/{id}"},"list":{"path":"/"},"play":{"path":"/p/{id}"}}}"""
        val sha = MessageDigest.getInstance("SHA-256")
            .digest(rulesCanonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val pack = RulePack.parsePack(
            """{"version":7,"rules":$rulesCanonical,"sha256":"$sha"}""")
        assertEquals(7, pack.version)
        assertTrue("demo" in pack.rules)
        // sha 不符拒绝
        try {
            RulePack.parsePack(
                """{"version":8,"rules":$rulesCanonical,"sha256":"00"}""")
            fail("sha 不符应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("sha256"))
        }
        // 缺段拒绝（sha 正确也拒绝）
        val badRules = """{"demo":{"list":{"path":"/"}}}"""
        val badSha = MessageDigest.getInstance("SHA-256")
            .digest(badRules.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        try {
            RulePack.parsePack(
                """{"version":9,"rules":$badRules,"sha256":"$badSha"}""")
            fail("缺 detail/play 应拒绝")
        } catch (e: IllegalArgumentException) {
            // 预期
        }
    }

    @Test
    fun adultDetectKeywords() {
        assertTrue(autoDetectAdult("成人专区"))
        assertTrue(autoDetectAdult("https://example.invalid/av/list"))
        assertFalse("av 子串不误伤", autoDetectAdult("travel.example.invalid"))
        assertFalse(autoDetectAdult("国产动漫"))
    }

    @Test
    fun versionCompareAndPayload() {
        assertTrue(compareVersionNames("4.3.0", "4.2.0") > 0)
        assertTrue(compareVersionNames("4.2.0", "4.2.0") == 0)
        assertTrue(compareVersionNames("v4.2", "4.2.0") == 0)
        assertTrue(compareVersionNames("4.10.0", "4.9.9") > 0)
        assertTrue(compareVersionNames("4.2.0", "5.0.0") < 0)
        // versionCode 优先于 versionName
        assertTrue(isNewerVersion("4.2.0", 40200,
            UpdateInfo("4.2.0", versionCode = 40201)))
        assertFalse(isNewerVersion("4.2.0", 40200,
            UpdateInfo("9.9.9", versionCode = 40200)))
        assertTrue(isNewerVersion("4.2.0", 40200, UpdateInfo("4.3.0")))
        assertFalse(isNewerVersion("4.2.0", 40200, UpdateInfo("4.2.0")))

        val info = parseUpdatePayload(
            """{"versionName":"4.3.0","versionCode":40300,""" +
                """"downloadUrl":"https://example.invalid/yueying.apk","notes":"说明"}""")
        assertEquals("4.3.0", info?.versionName)
        assertEquals(40300, info?.versionCode)
        assertEquals("https://example.invalid/yueying.apk", info?.downloadUrl)
        // http 下载链接丢弃（仍提示版本），version 别名可用
        val httpInfo = parseUpdatePayload(
            """{"version":"v4.3.0","downloadUrl":"http://example.invalid/a.apk"}""")
        assertEquals("4.3.0", httpInfo?.versionName)
        assertNull(httpInfo?.downloadUrl)
        // 格式不对静默 null
        assertNull(parseUpdatePayload("not json"))
        assertNull(parseUpdatePayload("""{"notes":"无版本"}"""))
        assertNull(parseUpdatePayload("""{"versionName":"abc"}"""))
    }

    @Test
    fun appVersionMatchesPropertiesShape() {
        // 与 version.properties 的一致性由 tools/sync_version.py --check 门禁；
        // 这里只锁格式与 code 规则，防生成文件被手改成怪值
        assertTrue(Regex("""\d+\.\d+\.\d+""").matches(AppVersion.NAME))
        val (a, b, c) = AppVersion.NAME.split(".").map { it.toInt() }
        assertEquals(a * 10000 + b * 100 + c, AppVersion.CODE)
    }
}
