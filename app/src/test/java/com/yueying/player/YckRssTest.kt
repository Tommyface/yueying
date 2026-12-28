package com.yueying.player

import com.yueying.player.data.source.YckRss
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RSS 源仓库订阅纯逻辑单测（离线，样本为构造数据，
 * 结构照 2026-12-28 实测 yck 页面形态）：
 * 判型、基址、链接分类/过滤/去重、成人提示、标题清理。
 */
class YckRssTest {

    @Test
    fun classifyRssVsBookArray() {
        val rss = """[{"sourceName":"源仓库直达","singleUrl":true,"type":0}]"""
        val cls = YckRss.classifyText(
            rss, "https://www.yck2026.fun/yuedu/rss/json/id/594.json")
        assertEquals(YckRss.Kind.RSS_WAREHOUSE, cls.kind)
        assertEquals("源仓库直达", cls.sourceName)
        assertTrue(YckRss.isRssJsonText(rss))

        val book = """[{"bookSourceName":"甲","bookSourceUrl":"https://a.example/"}]"""
        assertEquals(YckRss.Kind.BOOK_ARRAY,
            YckRss.classifyText(book, "https://x.example/s.json").kind)
        assertFalse(YckRss.isRssJsonText(book))

        // 内容无标记时按路径回退
        assertEquals(YckRss.Kind.RSS_WAREHOUSE,
            YckRss.classifyText("[]",
                "https://x.example/yuedu/rss/json/id/1.json").kind)
        assertEquals(YckRss.Kind.BOOK_ARRAY,
            YckRss.classifyText("[]",
                "https://x.example/bookSources.json").kind)
    }

    @Test
    fun classifyOrdinaryRssSourceNotWarehouse() {
        // id/616「AI风月」形态（2026-12-28 实测结构构造样本）：
        // 单条普通 RSS 源，sourceUrl 为真实站点、sortUrl 为
        // data: 占位分类、ruleArticles 为 @js，不是源仓库
        val rss616 = """
        [{"sourceName":"AI风月\n💞","sourceUrl":"https://aifun.ltd",
          "sourceGroup":"AI创作","singleUrl":false,"enableJs":true,
          "sortUrl":"路线列表::data:;base64,MA==,{\"type\":0}\n发布页::data:;base64,MQ==,{\"type\":0}",
          "ruleArticles":"@js:result=list.map(x=>x.url)",
          "ruleTitle":"title","ruleLink":"url","loginUrl":"/fcWoo"}]
        """.trimIndent()
        val cls = YckRss.classifyText(rss616,
            "https://www.yck2026.fun/yuedu/rss/json/id/616.json")
        assertEquals(YckRss.Kind.RSS_SOURCE, cls.kind)
        assertEquals("AI风月 💞", cls.sourceName)
        assertTrue(YckRss.isRssJsonText(rss616))
        val info = cls.rssSources.single()
        assertEquals("https://aifun.ltd", info.sourceUrl)
        assertEquals("AI创作", info.group)
        assertFalse(info.singleUrl)
        assertFalse(info.warehouse)
        assertTrue(info.jsDependent)
        assertEquals(listOf("路线列表", "发布页"),
            info.sorts.map { it.name })
        assertTrue(info.sorts[0].url.startsWith("data:;base64,"))

        // id/594 仓库形态仍判仓库：sourceUrl 为 @js 动态域名、
        // jsLib 指向 /yuedu/ 仓库页
        val rss594 = """
        [{"sourceName":"源仓库（直达）","singleUrl":true,"type":0,
          "sourceUrl":"http@js:eval(String(cache.getFromMemory('yckdm')))",
          "jsLib":"qiehuanlib=[{书源:\"/yuedu/shuyuan/index.html\"}]"}]
        """.trimIndent()
        val cls594 = YckRss.classifyText(rss594,
            "https://www.yck2026.fun/yuedu/rss/json/id/594.json")
        assertEquals(YckRss.Kind.RSS_WAREHOUSE, cls594.kind)
        assertTrue(cls594.rssSources.single().warehouse)
    }

    @Test
    fun originAndCategoryUrl() {
        assertEquals("https://www.yck2026.fun",
            YckRss.originOf(
                "https://www.yck2026.fun/yuedu/rss/json/id/594.json"))
        assertEquals("https://www.yck2026.fun/yuedu/shuyuan/index.html",
            YckRss.categoryUrl("https://www.yck2026.fun",
                "/yuedu/shuyuan/index.html"))
    }

    @Test
    fun allowedUrlSameHostHttpsOnly() {
        val host = "www.yck2026.fun"
        assertTrue(YckRss.allowedUrl(
            "https://www.yck2026.fun/yuedu/shuyuan/", host))
        assertTrue(YckRss.allowedUrl(
            "https://yck2026.fun/yuedu/shuyuan/json/id/1.json", host))
        assertFalse(YckRss.allowedUrl(
            "http://www.yck2026.fun/yuedu/shuyuan/", host))
        assertFalse(YckRss.allowedUrl(
            "https://evil.example/yuedu/shuyuan/", host))
        assertFalse(YckRss.allowedUrl(
            "https://www.yck2026.fun/article", host))
    }

    @Test
    fun parseListPage() {
        val html = """
            <html><head><title>阅读 - 源仓库</title></head><body>
            <ul><li><a href="/yuedu/shuyuan/index.html">书源</a></li>
            <li><a href="/yuedu/rss/index.html">订阅源</a></li></ul>
            <div class="ylist"><h2>
              <a href="/yuedu/shuyuan/content/id/6319.html">中华典藏 https://www.diancang.xyz/</a>
              <p>4小时前</p></h2>
              <span>用户: NRHSYD</span><span>下载:138</span></div>
            <div class="ylist"><h2>
              <a href="/yuedu/shuyuan/content/id/2.html">🔞某站 https://x.example/</a>
              </h2><span>下载:9</span></div>
            <a href="/yuedu/shuyuan/add.html">新建</a>
            <a href="/index/login/login.html">登录</a>
            <a href="http://yckceo.vip">地址发布页</a>
            <a href="/yuedu/shuyuan?page=2">2</a>
            <a href="/yuedu/shuyuan?page=2">下一页</a>
            </body></html>
        """.trimIndent()
        val page = YckRss.parsePage(html,
            "https://www.yck2026.fun/yuedu/shuyuan/", "www.yck2026.fun")
        // 分类导航/新建/登录/外链滤掉，分页去重，只剩 2 条目+1 分页
        assertEquals(3, page.links.size)
        val first = page.links[0]
        assertEquals("中华典藏", first.title)
        assertEquals(YckRss.LinkKind.BROWSE, first.kind)
        assertTrue(first.meta.contains("下载:138"))
        assertFalse(first.adultHint)
        assertTrue(page.links[1].adultHint)
        val pager = page.links[2]
        assertEquals(YckRss.LinkKind.PAGINATION, pager.kind)
        assertEquals("第 2 页", pager.title)
    }

    @Test
    fun parseDetailPageImportLinksFirst() {
        val html = """
            <html><head><title>某源 - 阅读 - 源仓库</title></head><body>
            <input type="text" id="jsonurl"
              value="https://www.yck2026.fun/yuedu/shuyuans/json/id/1371.json">
            <a href="yuedu://booksource/importonline?src=https://www.yck2026.fun/yuedu/shuyuans/json/id/1371.json">3.x一键导入</a>
            <a href="/yuedu/shuyuans/index.html">书源合集</a>
            </body></html>
        """.trimIndent()
        val page = YckRss.parsePage(html,
            "https://www.yck2026.fun/yuedu/shuyuans/content/id/1371.html",
            "www.yck2026.fun")
        // #jsonurl 与一键导入 src 同址去重为一条导入链接
        assertEquals(1, page.links.size)
        assertEquals(YckRss.LinkKind.IMPORT_JSON, page.links[0].kind)
        assertEquals(
            "https://www.yck2026.fun/yuedu/shuyuans/json/id/1371.json",
            page.links[0].url)
    }

    @Test
    fun parseCategoriesFromNav() {
        // 分类 tab 按源内容动态列：导航有几个列几个
        val html = """
            <html><head><title>书源 - 源仓库</title></head><body>
            <ul class="layui-tab-title" id="navsub">
            <li><a href="/yuedu/index/index.html">阅读</a></li>
            <li><a href="/yuedu/shuyuan/index.html">书源</a></li>
            <li><a href="/yuedu/shuyuans/index.html">书源合集</a></li>
            <li><a href="/yuedu/rss/index.html">订阅源</a></li>
            <li><a href="/yuedu/rsss/index.html">订阅源合集</a></li>
            <li><a href="/yuedu/tools/index.html">其他</a></li>
            <li><a href="https://evil.example/yuedu/x/index.html">外链</a></li>
            </ul>
            <div class="ylist"><a href="/yuedu/shuyuan/content/id/1.html">甲源</a></div>
            </body></html>
        """.trimIndent()
        val page = YckRss.parsePage(html,
            "https://www.yck2026.fun/yuedu/shuyuan/index.html",
            "www.yck2026.fun")
        assertEquals(
            listOf("阅读", "书源", "书源合集", "订阅源", "订阅源合集", "其他"),
            page.categories.map { it.name })
        assertEquals("/yuedu/rss/index.html",
            page.categories[3].path)
        // 分类链接不进条目列表，只剩条目本身
        assertEquals(1, page.links.size)
        assertEquals("甲源", page.links[0].title)
    }

    @Test
    fun cleanTitleStripsTrailingUrl() {
        assertEquals("源仓库（直达）",
            YckRss.cleanTitle("源仓库（直达） http@js:eval(x)"))
        assertEquals("甲站", YckRss.cleanTitle(" 甲站  https://a.example/ "))
    }
}
