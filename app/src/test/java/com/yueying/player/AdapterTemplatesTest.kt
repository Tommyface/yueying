package com.yueying.player

import com.yueying.player.data.source.DeclarativeAdapter
import com.yueying.player.data.source.FieldTransforms
import com.yueying.player.data.source.JsonApiAdapter
import com.yueying.player.data.source.JsonPath
import com.yueying.player.data.source.RssAdapter
import com.yueying.player.data.source.XPathLite
import com.yueying.player.data.source.jsonArrayAt
import com.yueying.player.data.source.pickJsonField
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.ContentType
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.SourceManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-21/P2-22 适配器批单测：JSONPath/XPath 子集、字段变换管道、
 * RSS 模板解析、JsonApi 配置化、声明式 JSON/XPath 规则。
 * 样本均为构造数据（example.invalid），不联网。
 */
class AdapterTemplatesTest {

    private val json = Json.parseToJsonElement(
        """
        {"data":{"page":{"total":50,"items":[
          {"id":1,"title":" 甲 ","cover":{"url":"/c1.jpg"},"type":"drama"},
          {"id":2,"title":"乙","cover":{"url":"/c2.jpg"},"type":"movie"}
        ]},"url":"https://cdn.example.invalid/v.m3u8"}}
        """.trimIndent())

    @Test
    fun jsonPathSubset() {
        assertEquals("甲",
            JsonPath.firstString(json, "$.data.page.items[0].title")?.trim())
        assertEquals("乙",
            JsonPath.firstString(json, "$.data.page.items[-1].title"))
        assertEquals(listOf("1", "2"),
            JsonPath.eval(json, "$.data.page.items[*].id")
                .map { JsonPath.scalar(it) })
        // 数组上 .name 映射、递归下降、等值过滤、括号字段
        assertEquals(listOf("甲", "乙"),
            JsonPath.eval(json, "$.data.page.items.title")
                .map { JsonPath.scalar(it)?.trim() })
        assertEquals("https://cdn.example.invalid/v.m3u8",
            JsonPath.firstString(json, "$..url"))
        assertEquals("乙", JsonPath.firstString(json,
            "$.data.page.items[?(@.type=='movie')].title"))
        assertEquals("50",
            JsonPath.firstString(json, "$['data']['page']['total']"))
        assertTrue(JsonPath.eval(json, "$.data..[bad").isEmpty())
        assertTrue(!JsonPath.isValid("$.data["))
    }

    @Test
    fun jsonArrayAtForms() {
        assertEquals(2, jsonArrayAt(json, "$.data.page.items[*]").size)
        assertEquals(2, jsonArrayAt(json, "$.data.page.items").size)
        assertEquals(2, jsonArrayAt(json, "data.page.items").size)
        assertTrue(jsonArrayAt(json, "$.data.missing").isEmpty())
    }

    @Test
    fun xpathSubset() {
        val doc = Jsoup.parse(
            """
            <div class="wrap">
              <ul><li><a href="/detail/1.html" title="甲">甲</a></li>
                  <li><a href="/detail/2.html" title="乙">乙</a></li></ul>
              <ul><li><a href="/detail/3.html" title="丙">丙</a></li></ul>
            </div>
            """.trimIndent(), "https://example.invalid")
        assertEquals(3,
            XPathLite.select(doc, "//div[contains(@class,'wrap')]//a").size)
        assertEquals(listOf("/detail/1.html", "/detail/2.html",
            "/detail/3.html"),
            XPathLite.selectStrings(doc, "//a/@href"))
        // 位置谓词按同父计：两个 ul 各取首个 li
        assertEquals(listOf("甲", "丙"),
            XPathLite.selectStrings(doc, "//li[1]/a/@title"))
        assertEquals(listOf("乙"),
            XPathLite.selectStrings(doc, "//a[@title='乙']/text()"))
        assertTrue(XPathLite.isValid("//div[@class='x']//a/@href"))
        assertTrue(!XPathLite.isValid("//div["))
    }

    @Test
    fun fieldTransformPipeline() {
        val base = "https://example.invalid"
        fun apply(v: String?, spec: String): String? {
            val (_, pipeline) = FieldTransforms.splitPipeline(spec)
            return FieldTransforms.apply(v, pipeline, base)
        }
        assertEquals("https://example.invalid/c.jpg",
            apply("/c.jpg", "img@src|>absUrl"))
        assertEquals("42", apply("/detail/42.html",
            "a@href|>regexExtract(/detail/(\\d+)\\.html)"))
        assertEquals("标题", apply("【标题】",
            "h1|>stripPrefix(【)|>stripSuffix(】)"))
        assertEquals("hello", apply("aGVsbG8=", "x|>base64Decode"))
        assertEquals("https://cdn.example.invalid/v.m3u8",
            apply("https%3A%2F%2Fcdn.example.invalid%2Fv.m3u8",
                "x|>encryptDecode(1)"))
        assertEquals("兜底", apply(null, "x|>default(兜底)"))
        assertEquals("共12集", apply("12", "x|>prefix(共)|>suffix(集)"))
        // 未知变换运行时跳过、校验时拦截
        assertEquals("甲", apply("甲", "x|>noSuchTransform"))
        assertNotNull(FieldTransforms.validate(listOf("noSuchTransform")))
        assertNull(FieldTransforms.validate(listOf("absUrl", "trim")))
        // pickJsonField：JSONPath + 管道 + 字段链
        assertEquals("https://example.invalid/c1.jpg",
            pickJsonField(
                JsonPath.eval(json, "$.data.page.items[0]").first(),
                listOf("$.missing", "$.cover.url|>absUrl"), base))
    }

    @Test
    fun rssParseVideoAndArticle() {
        val feed = RssAdapter.parseFeed(
            """
            <?xml version="1.0"?>
            <rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/"
                 xmlns:content="http://purl.org/rss/1.0/modules/content/">
            <channel><title>示例源</title>
              <item><title>视频条目</title><guid>vid-1</guid>
                <link>https://example.invalid/v/1</link>
                <pubDate>Sun, 27 Dec 2026 10:00:00 +0800</pubDate>
                <category>短剧</category>
                <media:thumbnail url="/cover1.jpg"/>
                <enclosure url="https://cdn.example.invalid/v1.mp4"
                           type="video/mp4"/>
                <description>视频简介</description></item>
              <item><title>图文条目</title><guid>art-1</guid>
                <link>https://example.invalid/a/1</link>
                <description>摘要</description>
                <content:encoded><![CDATA[<p>第一段</p>
                  <img src="/img1.jpg"/><h2>小标题</h2>]]></content:encoded>
              </item>
            </channel></rss>
            """.trimIndent(), "https://example.invalid/feed")
        assertEquals("示例源", feed.title)
        assertEquals(2, feed.entries.size)
        val video = feed.entries[0]
        assertEquals("vid-1", video.id)
        assertEquals("https://cdn.example.invalid/v1.mp4", video.mediaUrl)
        assertEquals("https://example.invalid/cover1.jpg", video.coverUrl)
        assertEquals(listOf("短剧"), video.categories)
        assertNotNull(video.publishedAt)
        val article = feed.entries[1]
        assertNull(article.mediaUrl)
        val blocks = RssAdapter.htmlToBlocks(
            article.contentHtml.orEmpty(), "https://example.invalid")
        assertTrue(blocks.any {
            it is ContentBlock.Paragraph && it.text == "第一段"
        })
        assertTrue(blocks.any {
            it is ContentBlock.Image &&
                it.url == "https://example.invalid/img1.jpg"
        })
        assertTrue(blocks.any { it is ContentBlock.Heading })
    }

    @Test
    fun atomParse() {
        val feed = RssAdapter.parseFeed(
            """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Atom源</title>
              <entry><title>条目一</title><id>urn:1</id>
                <link rel="alternate" href="/a/1"/>
                <published>2026-12-27T10:00:00+08:00</published>
                <category term="专栏"/>
                <summary>摘要一</summary></entry>
            </feed>
            """.trimIndent(), "https://example.invalid/atom.xml")
        assertEquals(1, feed.entries.size)
        assertEquals("urn:1", feed.entries[0].id)
        assertEquals("https://example.invalid/a/1", feed.entries[0].link)
        assertEquals(listOf("专栏"), feed.entries[0].categories)
        assertNotNull(feed.entries[0].publishedAt)
    }

    @Test
    fun jsonApiConfigFromOptions() {
        val manifest = SourceManifest(
            "example-json", "示例", "api",
            listOf("https://example.invalid"),
            adapter = "template:jsonapi",
            options = mapOf(
                "apiPath" to "/api/v1",
                "listPath" to "/drama/list?page={page}&cat={cat}",
                "detailPath" to "/drama/{id}",
                "episodesPath" to "/drama/{id}/episodes",
                "playPath" to "/drama/{id}/ep/{ep}",
                "itemsPath" to "$.data.page.items[*]",
                "playUrlPath" to "$.data.url",
                "coverField" to "$.cover.url|>absUrl",
                "categories" to "1:全部,2:都市",
                "headers" to "X-Client-Type:app",
                "totalPath" to "$.data.page.total",
            ),
        )
        val adapter = JsonApiAdapter.fromManifest(manifest)
        assertNotNull(adapter)
        val items = adapter!!.parseItems(json,
            listOf("$.data.page.items[*]"))
        assertEquals(listOf("1", "2"), items.map { it.ref.rawId })
        assertEquals("甲", items[0].title)
        assertEquals("https://example.invalid/c1.jpg", items[0].coverUrl)

        val detailRoot = Json.parseToJsonElement(
            """{"data":{"title":"剧名","cover":{"url":"/d.jpg"},
               "intro":"简介"}}""")
        val epRoot = Json.parseToJsonElement(
            """{"data":[{"episodeId":1,"title":"第1集"},
                        {"episodeId":2,"name":"第2集"}]}""")
        val detail = adapter.parseDetail(detailRoot, epRoot,
            ItemRef("example-json", "9"))
        assertEquals("剧名", detail.item.title)
        assertEquals("简介", detail.description)
        assertEquals(listOf("1", "2"),
            detail.lines[0].episodes.map { it.ref.episodeId })
        assertEquals("https://cdn.example.invalid/v.m3u8",
            adapter.parsePlayUrl(json))

        // 必填缺失不造适配器；旧清单荔枝走 CONFIGS 兜底
        assertNull(JsonApiAdapter.configFromOptions(
            mapOf("listPath" to "/x")))
        assertNotNull(JsonApiAdapter.fromManifest(SourceManifest(
            "lizhi", "荔枝", "api", listOf("https://liz01.com"),
            adapter = "template:jsonapi")))
        assertNull(JsonApiAdapter.fromManifest(SourceManifest(
            "unknown", "未知", "api", listOf("https://example.invalid"),
            adapter = "template:jsonapi")))
    }

    @Test
    fun declarativeJsonRule() {
        val rule = Json.parseToJsonElement(
            """
            {"id":"example-rule-json","base":"https://example.invalid",
             "list":{"path":"/api/list?page=1",
               "card":"jsonpath:$.data.items[*]",
               "id":["$.id"],"title":["$.title|>trim"],
               "cover":["$.cover.url|>absUrl"]},
             "detail":{"path":"/api/detail/{id}","dataPath":"$.data",
               "title":["$.title"],"desc":["$.intro"],
               "episodes":{"selector":"jsonpath:$.episodes[*]",
                 "id":["$.epNo"],"label":["$.name"]}},
             "play":{"path":"/api/play/{id}/{p3}",
               "jsonPath":["$.data.url|>encryptDecode(1)"]}}
            """.trimIndent()).jsonObject
        val adapter = DeclarativeAdapter(
            SourceManifest("example-rule-json", "示例", "api",
                listOf("https://example.invalid")), rule)
        val items = adapter.parseListHtml(
            """{"data":{"items":[
              {"id":7,"title":" 剧一 ","cover":{"url":"/c7.jpg"}}]}}""")
        assertEquals(1, items.size)
        assertEquals("7", items[0].ref.rawId)
        assertEquals("剧一", items[0].title)
        assertEquals("https://example.invalid/c7.jpg", items[0].coverUrl)
        assertEquals(ContentType.VIDEO, items[0].type)

        val detail = adapter.parseDetailHtml(
            """{"data":{"title":"剧一","intro":"简介","episodes":[
              {"epNo":1,"name":"第一集"},{"epNo":2,"name":"第二集"}]}}""",
            ItemRef("example-rule-json", "7"))
        assertEquals("剧一", detail.item.title)
        assertEquals(listOf("1", "2"),
            detail.lines[0].episodes.map { it.ref.episodeId })

        val streams = adapter.parsePlayHtml(
            """{"data":{"url":
              "https%3A%2F%2Fcdn.example.invalid%2Fv.m3u8"}}""")
        assertEquals(listOf("https://cdn.example.invalid/v.m3u8"),
            streams.map { it.url })
    }

    @Test
    fun declarativeXpathRule() {
        val rule = Json.parseToJsonElement(
            """
            {"id":"example-rule-xpath","base":"https://example.invalid",
             "list":{"path":"/vod/type/1.html",
               "card":"xpath://div[contains(@class,'vod-item')]",
               "idRegex":"/detail/(\\d+)\\.html",
               "title":["xpath:.//a/@title"],
               "cover":["xpath:.//img/@data-original|>absUrl"]},
             "detail":{"path":"/detail/{id}.html","title":["h1"]},
             "play":{"path":"/play/{id}.html",
               "playRegex":"(https?://[^\"' ]+\\.m3u8)"}}
            """.trimIndent()).jsonObject
        val adapter = DeclarativeAdapter(
            SourceManifest("example-rule-xpath", "示例", "html",
                listOf("https://example.invalid")), rule)
        val items = adapter.parseListHtml(
            """
            <div class="vod-item"><a href="/detail/11.html" title="剧甲">
              <img data-original="/p11.jpg"/></a></div>
            <div class="vod-item"><a href="/detail/12.html" title="剧乙">
              <img data-original="/p12.jpg"/></a></div>
            """.trimIndent())
        assertEquals(listOf("11", "12"), items.map { it.ref.rawId })
        assertEquals(listOf("剧甲", "剧乙"), items.map { it.title })
        assertEquals("https://example.invalid/p11.jpg", items[0].coverUrl)
    }
}
