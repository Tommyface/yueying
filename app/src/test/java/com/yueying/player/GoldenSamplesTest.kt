package com.yueying.player

import com.yueying.player.data.source.DeclarativeAdapter
import com.yueying.player.data.source.MacCmsAdapter
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.SourceManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * 样本 golden 回归（P0-4）：脱敏样本在仓库根 samples/，期望在各目录
 * expected.json。改规则（assets/rules 下 json）或 MacCMS/声明式解析前
 * 先跑本测试：./ci.sh（离线）或 ./gradlew :app:testDebugUnitTest。
 * 样本为构造数据（example.invalid 域名），不含真实站点内容与凭据。
 */
class GoldenSamplesTest {

    private fun repoRoot(): File {
        System.getProperty("yueying.repoRoot")?.let { return File(it) }
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "samples/maccms/expected.json").exists()) return dir
            dir = dir.parentFile
        }
        fail("找不到 samples/（user.dir=${System.getProperty("user.dir")}，" +
            "可用 -Dyueying.repoRoot=<仓库根> 指定）")
        error("unreachable")
    }

    private fun readJson(file: File): JsonObject =
        Json.parseToJsonElement(file.readText()).jsonObject

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private fun JsonObject.arr(key: String): JsonArray =
        this[key]?.jsonArray ?: JsonArray(emptyList())

    @Test
    fun macCmsGolden() {
        val dir = File(repoRoot(), "samples/maccms")
        val expected = readJson(File(dir, "expected.json"))
        // 普通源（adultContentAllowed=false）：成人分类/条目应被过滤
        val adapter = MacCmsAdapter(
            SourceManifest("golden-maccms", "样本源", "api",
                listOf("https://example.invalid")))

        val categories = adapter.parseCategories(
            readJson(File(dir, "categories.json")))
        assertEquals(
            expected.arr("categories").map {
                it.jsonObject.str("id") to it.jsonObject.str("name")
            },
            categories.map { it.id to it.name })

        val page = adapter.parsePage(readJson(File(dir, "page.json")))
        val expPage = expected["page"]!!.jsonObject
        assertEquals(expPage["hasMore"]!!.jsonPrimitive.boolean, page.hasMore)
        assertEquals(
            expPage.arr("items").map {
                val o = it.jsonObject
                listOf(o.str("id"), o.str("title"), o.str("cover"), o.str("subtitle"))
            },
            page.items.map {
                listOf(it.ref.rawId, it.title, it.coverUrl, it.subtitle)
            })
        assertTrue(page.items.all { it.ref.sourceId == "golden-maccms" })

        val detail = adapter.parseDetail(readJson(File(dir, "detail.json")))
        val expDetail = expected["detail"]!!.jsonObject
        assertEquals(expDetail.str("title"), detail.item.title)
        assertEquals(expDetail.str("description"), detail.description)
        assertEquals(
            expDetail.arr("lines").map { line ->
                val o = line.jsonObject
                Triple(o.str("id"), o.str("name"),
                    o.arr("episodes").map {
                        it.jsonObject.str("name") to
                            it.jsonObject.str("episodeId")
                    })
            },
            detail.lines.map { line ->
                Triple(line.id, line.name,
                    line.episodes.map { it.name to it.ref.episodeId })
            })
        // 剧集下标连续、引用四元组自洽（契约）
        detail.lines.forEach { line ->
            assertEquals(line.episodes.indices.toList(),
                line.episodes.map { it.index })
            line.episodes.forEach { ep ->
                assertEquals("golden-maccms", ep.ref.sourceId)
                assertEquals(detail.item.ref.rawId, ep.ref.itemId)
                assertEquals(line.id, ep.ref.lineId)
            }
        }
    }

    @Test
    fun declarativeRulesGolden() {
        val root = repoRoot()
        // 启用中的规则源逐个回归；jcydm 已禁用，不入样本门禁
        for (id in listOf("heitao", "hanxiaoquan", "mxdm")) {
            val ruleFile = File(root, "app/src/main/assets/rules/$id.json")
            assertTrue("规则文件缺失: $ruleFile", ruleFile.exists())
            val rule = readJson(ruleFile)
            val dir = File(root, "samples/rules/$id")
            val expected = readJson(File(dir, "expected.json"))
            // manifest 域名用 example.invalid：规则 base 与之不同域，
            // 引擎按同域闸回退到 manifest 域名，样本相对链接据此补全
            val adapter = DeclarativeAdapter(
                SourceManifest(id, id, "html",
                    listOf("https://example.invalid")), rule)

            val items = adapter.parseListHtml(File(dir, "list.html").readText())
            assertEquals("$id 列表",
                expected.arr("list").map {
                    val o = it.jsonObject
                    listOf(o.str("id"), o.str("title"), o.str("cover"))
                },
                items.map { listOf(it.ref.rawId, it.title, it.coverUrl) })
            assertTrue(items.all { it.ref.sourceId == id })

            val firstId = items.first().ref.rawId
            val detail = adapter.parseDetailHtml(
                File(dir, "detail.html").readText(), ItemRef(id, firstId))
            val expDetail = expected["detail"]!!.jsonObject
            assertEquals("$id 详情标题", expDetail.str("title"), detail.item.title)
            assertEquals("$id 详情封面", expDetail.str("cover"), detail.item.coverUrl)
            assertEquals("$id 详情简介", expDetail.str("desc"), detail.description)
            val episodes = detail.lines.flatMap { it.episodes }
            assertEquals("$id 剧集",
                expDetail.arr("episodes").map {
                    it.jsonObject.str("name") to it.jsonObject.str("episodeId")
                },
                episodes.map { it.name to it.ref.episodeId })
            assertEquals(episodes.indices.toList(), episodes.map { it.index })

            val expPlay = expected["play"]!!.jsonObject
            for ((fileName, urls) in expPlay) {
                val streams = adapter.parsePlayHtml(
                    File(dir, fileName).readText())
                assertEquals("$id 播放页 $fileName",
                    urls.jsonArray.map { it.jsonPrimitive.contentOrNull },
                    streams.map { it.url })
                // 规则 Cookie 不得进播放流请求头（跨域 CDN 防泄漏，P1-13）
                assertTrue(streams.all { "Cookie" !in it.headers })
            }
        }
    }
}
