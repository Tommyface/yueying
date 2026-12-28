package com.yueying.player

import com.yueying.player.data.source.DeclarativeAdapter
import com.yueying.player.data.source.FieldTransforms
import com.yueying.player.data.source.LegadoImport
import com.yueying.player.data.source.RuleDraft
import com.yueying.player.domain.model.ItemRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阅读（Legado）书源转换单测：CSS/JSONPath/XPath/Legado 链选择器、
 * explore/search 模板、选集/播放映射、JS 核心规则阻断、成人识别。
 * 样本均为构造数据（example.invalid），不联网。
 */
class LegadoImportTest {

    private val cssSource = """
    {
      "bookSourceName": "示例视频",
      "bookSourceGroup": "福利,视频",
      "bookSourceUrl": "https://example.invalid",
      "exploreUrl": "最新::https://example.invalid/videos/new/page/{{page}}\n热门::/videos/hot/page/{{page}}",
      "searchUrl": "https://example.invalid/search/{{key}}/page/{{page}}",
      "ruleExplore": {
        "bookList": "@css:.card",
        "name": "@css:.title a@text",
        "coverUrl": "class.thumb@tag.img@src",
        "kind": "@css:.kind@text",
        "bookUrl": "@css:.title a@href"
      },
      "ruleSearch": {
        "bookList": "@css:.card",
        "name": "@css:.title a@text",
        "coverUrl": "class.thumb@tag.img@src",
        "bookUrl": "@css:.title a@href"
      },
      "ruleBookInfo": {
        "name": "@css:h1@text",
        "coverUrl": "@css:.poster img@src",
        "intro": "@css:.desc@text"
      },
      "ruleToc": {
        "chapterList": "@css:.eps a",
        "chapterName": "@text",
        "chapterUrl": "@css:a@href"
      },
      "ruleContent": { "content": "@css:video@src" }
    }
    """.trimIndent()

    @Test
    fun cssVideoSourceConvertsAndParses() {
        val result = LegadoImport.convert(cssSource).single()
        assertTrue(result.summary(), result.converted)
        assertTrue("福利分组应判成人", result.adult)
        val draft = result.draft!!
        assertEquals(true, draft.adultGroup)
        assertTrue(draft.manifest().note!!.contains("成人"))
        assertEquals("/videos/new/page/{page}", draft.listPath)
        assertTrue(draft.categoriesText.contains("热门\t/videos/hot/page/{page}"))
        assertEquals("/search/{kw}/page/{page}", draft.searchPath)
        assertEquals(".card", draft.cardSelector)
        assertEquals(".title a", draft.titleSelector)
        assertEquals(".thumb img@src", draft.coverSelector)
        assertEquals("{id}", draft.detailPath)
        assertEquals(".eps a", draft.episodesSelector)
        assertEquals("{ep}", draft.playPath)
        assertEquals("video@src", draft.playSelector)

        // 转换结果直接喂声明式引擎解析样本页
        val adapter = DeclarativeAdapter(draft.manifest(), draft.toRule())
        val items = adapter.parseListHtml(
            """<div class="card"><div class="thumb"><img src="/c1.jpg"></div>
               <div class="title"><a href="/video/1">片名一</a></div>
               <span class="kind">剧情</span></div>""")
        assertEquals(1, items.size)
        assertEquals("片名一", items[0].title)
        assertEquals("https://example.invalid/c1.jpg", items[0].coverUrl)
        assertEquals("/video/1", items[0].ref.rawId)
        assertEquals("剧情", items[0].subtitle)

        val detail = adapter.parseDetailHtml(
            """<h1>片名一</h1><div class="poster"><img src="/p1.jpg"></div>
               <div class="desc">简介</div>
               <div class="eps"><a href="/play/1-1">第1集</a>
               <a href="/play/1-2">第2集</a></div>""",
            ItemRef(draft.sourceId(), "/video/1"))
        assertEquals("片名一", detail.item.title)
        assertEquals(2, detail.lines.single().episodes.size)
        assertEquals("/play/1-1",
            detail.lines.single().episodes[0].ref.episodeId)

        val streams = adapter.parsePlayHtml(
            """<video src="https://cdn.example.invalid/v.m3u8"></video>""")
        assertEquals("https://cdn.example.invalid/v.m3u8",
            streams.single().url)
    }

    @Test
    fun jsContentIsManualNotConverted() {
        // LissAV 形态：列表 CSS 可转，但取流 JS 签名逻辑不硬转
        val src = cssSource
            .replace("\"bookSourceName\": \"示例视频\"",
                "\"bookSourceName\": \"LissAV 视频书源 v1.1\"")
            .replace("\"bookSourceGroup\": \"福利,视频\"",
                "\"bookSourceGroup\": \"视频\"")
            .replace("\"content\": \"@css:video@src\"",
                "\"content\": \"@js:var s=java.md5Encode(book.name);" +
                    "java.ajax(baseUrl+'/api?sign='+s)\"")
        val result = LegadoImport.convert(src).single()
        assertFalse(result.converted)
        assertNull(result.draft)
        assertTrue(result.blockers.any { it.contains("ruleContent") })
        assertTrue("站名 AV 后缀应判成人", result.adult)
    }

    @Test
    fun jsContentWithMediaRegexExtractsRegexOnly() {
        val src = cssSource.replace(
            "\"content\": \"@css:video@src\"",
            "\"content\": \"@js:result.match(/https?:[^']+\\\\.m3u8[^']*/)[0]\"")
        val result = LegadoImport.convert(src).single()
        assertTrue(result.summary(), result.converted)
        assertTrue(result.draft!!.playRegex.contains("m3u8"))
        assertTrue(result.warnings.any { it.contains("仅静态提取") })
    }

    @Test
    fun optionalJsFieldDroppedWithWarning() {
        val src = cssSource.replace(
            "\"coverUrl\": \"class.thumb@tag.img@src\",\n        \"kind\"",
            "\"coverUrl\": \"@js:java.ajax('x')\",\n        \"kind\"")
        val result = LegadoImport.convert(src).single()
        assertTrue(result.summary(), result.converted)
        assertTrue(result.warnings.any { it.contains("封面") })
    }

    @Test
    fun jsonPathApiSourceConverts() {
        val src = """
        {
          "bookSourceName": "示例短剧",
          "bookSourceGroup": "短剧",
          "bookSourceUrl": "https://api.example.invalid",
          "exploreUrl": "推荐::https://api.example.invalid/list?page={{page}}",
          "searchUrl": "https://api.example.invalid/search?wd={{key}}&page={{page}}",
          "ruleSearch": {
            "bookList": "${'$'}.data.items[*]",
            "name": "${'$'}.title",
            "coverUrl": "${'$'}.cover",
            "kind": "${'$'}.kind",
            "bookUrl": "https://api.example.invalid/detail/{{${'$'}.id}}"
          },
          "ruleBookInfo": { "intro": "${'$'}.intro" },
          "ruleToc": {
            "chapterList": "${'$'}.eps[*]",
            "chapterName": "${'$'}.name",
            "chapterUrl": "https://api.example.invalid/play/{{${'$'}.id}}"
          },
          "ruleContent": { "content": "${'$'}.url" }
        }
        """.trimIndent()
        val result = LegadoImport.convert(src).single()
        assertTrue(result.summary(), result.converted)
        assertFalse(result.adult)
        val draft = result.draft!!
        assertEquals("jsonpath:$.data.items[*]", draft.cardSelector)
        assertEquals("$.id", draft.idSelector)
        assertEquals("", draft.idRegex)
        assertEquals("/detail/{id}", draft.detailPath)
        assertEquals("/search?wd={kw}&page={page}", draft.searchPath)
        assertEquals("$.id", draft.episodeIdSelector)
        assertEquals("/play/{ep}", draft.playPath)
        assertEquals("$.url", draft.playJsonPath)

        val adapter = DeclarativeAdapter(draft.manifest(), draft.toRule())
        val items = adapter.parseListHtml(
            """{"data":{"items":[{"id":7,"title":"剧一",
               "cover":"/c7.jpg","kind":"都市"}]}}""")
        assertEquals("7", items.single().ref.rawId)
        assertEquals("剧一", items.single().title)
    }

    @Test
    fun legadoChainXpathFallbackAndHashRegex() {
        val src = """
        {
          "bookSourceName": "链式站",
          "bookSourceUrl": "https://example.invalid",
          "exploreUrl": "全部::/list/{{page}}",
          "ruleExplore": {
            "bookList": "@XPath://div[@class='card']",
            "name": "class.title@tag.a@text||@css:.t@text",
            "coverUrl": "tag.img@data-src##\\\\?.*##",
            "bookUrl": "tag.a@href"
          },
          "ruleContent": { "content": "@css:iframe@src" }
        }
        """.trimIndent()
        val result = LegadoImport.convert(src).single()
        assertTrue(result.summary(), result.converted)
        val draft = result.draft!!
        assertEquals("xpath://div[@class='card']", draft.cardSelector)
        assertTrue(draft.titleSelector.contains(".title a"))
        assertTrue(draft.titleSelector.contains(".t"))
        assertTrue(draft.coverSelector.contains("img@data-src"))
        assertTrue(draft.coverSelector.contains("regexReplace"))
        // 无 ruleToc 单集 + iframe 跟进
        assertEquals("{id}", draft.playPath)
        assertTrue(result.warnings.any { it.contains("iframe") })
    }

    @Test
    fun postSearchDroppedButListConverts() {
        val src = cssSource.replace(
            "\"searchUrl\": \"https://example.invalid/search/{{key}}/page/{{page}}\"",
            "\"searchUrl\": \"https://example.invalid/search,{" +
                "\\\"method\\\":\\\"POST\\\",\\\"body\\\":\\\"wd={{key}}\\\"}\"")
        val result = LegadoImport.convert(src).single()
        assertTrue(result.summary(), result.converted)
        assertEquals("", result.draft!!.searchPath)
        assertTrue(result.warnings.any { it.contains("搜索未自动转") })
    }

    @Test
    fun arrayMixedResultsAndDraftRoundTrip() {
        val manual = cssSource.replace(
            "\"bookList\": \"@css:.card\",\n        \"name\": \"@css:.title a@text\",\n        \"coverUrl\": \"class.thumb@tag.img@src\",\n        \"kind\"",
            "\"bookList\": \"@js:java.ajax('x')\",\n        \"name\": \"@css:.title a@text\",\n        \"coverUrl\": \"class.thumb@tag.img@src\",\n        \"kind\"")
        val results = LegadoImport.convert("[$cssSource,$manual]")
        assertEquals(2, results.size)
        assertTrue(results[0].converted)
        assertFalse(results[1].converted)

        val draft = results[0].draft!!
        val back = RuleDraft.importText(draft.exportText())
        assertEquals(draft.sourceId(), back.sourceId())
        assertEquals(true, back.adultGroup)
        assertEquals(draft.categoriesText, back.categoriesText)
        assertEquals(draft.playSelector, back.playSelector)
        assertEquals(draft.episodeHrefSelector, back.episodeHrefSelector)
        assertNotNull(back.toRule()["categories"])
    }

    @Test
    fun invalidHashRegexDegradesNotBlocks() {
        // 实测报错样本形态：核心字段 name 与可选字段 coverUrl
        // 的 ##正则## 本身非法（Syntax error in regexp pattern）。
        // 应只跳过该替换、保留选择器整源转换，不整批报错/阻断。
        val bad = cssSource
            .replace("\"name\": \"@css:.title a@text\",\n        \"coverUrl\": \"class.thumb@tag.img@src\",\n        \"kind\"",
                "\"name\": \"@css:.title a@text##,Is*((.*3八s*\$##\",\n" +
                    "        \"coverUrl\": \"class.thumb@tag.img@src##,Is*((.*3八s*\$##\",\n" +
                    "        \"kind\"")
        val results = LegadoImport.convert("[$bad,$cssSource]")
        assertEquals(2, results.size)
        assertTrue(results[0].summary(), results[0].converted)
        assertTrue(results[1].converted)
        val draft = results[0].draft!!
        assertEquals(".title a", draft.titleSelector)
        assertEquals(".thumb img@src", draft.coverSelector)
        assertTrue(results[0].warnings.any {
            it.contains("##正则## 不合规已跳过")
        })
        // 降级后字段仍可解析
        val adapter = DeclarativeAdapter(draft.manifest(), draft.toRule())
        val items = adapter.parseListHtml(
            """<div class="card"><div class="thumb"><img src="/c1.jpg"></div>
               <div class="title"><a href="/video/1">片名一</a></div></div>""")
        assertEquals("片名一", items.single().title)
    }

    @Test
    fun chainedHashRegexValidKeptInvalidSkipped() {
        // 链式多对 ##p1##r1##p2##r2：合法对转管道并生效，
        // 非法对只跳过自身；替换串 $ 组引用越界同样跳过。
        val src = cssSource.replace(
            "\"name\": \"@css:.title a@text\",\n        \"coverUrl\"",
            "\"name\": \"@css:.title a@text##\\\\s+##-##,Is*((.*3八s*\$##x" +
                "##(第\\\\d+集)##\$9\",\n        \"coverUrl\"")
        val result = LegadoImport.convert(src).single()
        assertTrue(result.summary(), result.converted)
        val title = result.draft!!.titleSelector
        assertTrue(title, title.contains("regexReplace"))
        assertFalse(title, title.contains("八"))
        assertFalse(title, title.contains("\$9"))
        val adapter = DeclarativeAdapter(
            result.draft!!.manifest(), result.draft!!.toRule())
        val items = adapter.parseListHtml(
            """<div class="card"><div class="thumb"><img src="/c1.jpg"></div>
               <div class="title"><a href="/video/1">片名 一</a></div></div>""")
        assertEquals("片名-一", items.single().title)
    }

    @Test
    fun fieldTransformBadReplacementDegradesAtRuntime() {
        // 规则包/手写规则绕过导入校验时，运行时非法正则与
        // 非法 $ 替换串只跳过变换保留原值，不抛错拖垮整源
        assertEquals("片名一", FieldTransforms.apply("片名一",
            listOf("regexReplace(,Is*((.*3八s*\$=>x)"),
            "https://example.invalid"))
        assertEquals("片名一", FieldTransforms.apply("片名一",
            listOf("regexReplace((.+)=>\$9)"),
            "https://example.invalid"))
        assertEquals("片名-一", FieldTransforms.apply("片名 一",
            listOf("regexReplace(\\s+=>-)"),
            "https://example.invalid"))
    }

    @Test
    fun detectsLegadoText() {
        assertTrue(LegadoImport.isLegado(cssSource))
        assertFalse(LegadoImport.isLegado(
            """{"yueyingLocalRule":1,"name":"x"}"""))
    }
}
