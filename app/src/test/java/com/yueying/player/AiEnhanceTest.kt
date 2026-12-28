package com.yueying.player

import com.yueying.player.data.ai.AiEnhance
import com.yueying.player.data.catalog.CatalogItem
import com.yueying.player.data.catalog.Works
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F4 端侧 AI 规则降级单测：语义搜索/合并佐证/分类兜底。 */
class AiEnhanceTest {

    @Test
    fun expandQuerySynonyms() {
        val expanded = AiEnhance.expandQuery("总裁")
        assertEquals("总裁", expanded.first())
        assertTrue("霸总" in expanded)
        assertTrue(expanded.size <= 6)
        // 子串替换
        assertTrue(AiEnhance.expandQuery("霸总追妻").any { it.contains("总裁") })
        // 无同义词只回原词
        assertEquals(listOf("庆余年"), AiEnhance.expandQuery("庆余年"))
        assertEquals(emptyList<String>(), AiEnhance.expandQuery("  "))
    }

    @Test
    fun semanticScoreRanking() {
        assertEquals(100, AiEnhance.semanticScore("庆余年", "庆余年"))
        assertTrue(
            AiEnhance.semanticScore("庆余年", "庆余年第二季") >
                AiEnhance.semanticScore("庆余年", "长安的荔枝"))
        // 同义词命中
        assertTrue(AiEnhance.semanticScore("总裁", "霸总的替身新娘") >= 72)
        // 拼音首字母
        assertTrue(AiEnhance.semanticScore("qyn", "庆余年") >= 74)
        // 错别字模糊
        assertTrue(AiEnhance.semanticScore("庆余连", "庆余年") > 0)
        // 无关为低分
        assertTrue(AiEnhance.semanticScore("庆余年", "天气预报") < 48)
    }

    @Test
    fun rerankStable() {
        val items = listOf("长安的荔枝", "庆余年第二季", "庆余年")
        val ranked = AiEnhance.rerank("庆余年", items, titleOf = { it })
        assertEquals(listOf("庆余年", "庆余年第二季", "长安的荔枝"), ranked)
    }

    @Test
    fun mergeEvidenceScoring() {
        val a = CatalogItem("a", "1", "总裁的替身新娘", year = 2025,
            epCount = 80, area = "大陆", categoryName = "短剧")
        val same = CatalogItem("b", "2", "总裁的替身新娘", year = 2025,
            epCount = 78, area = "大陆", categoryName = "微短剧")
        val conflict = CatalogItem("c", "3", "总裁的替身新娘", year = 2019,
            epCount = 12, area = "香港", categoryName = "电影")
        assertTrue(AiEnhance.mergeEvidence(a, same) >
            AiEnhance.mergeEvidence(a, conflict))
        assertTrue(AiEnhance.mergeAllowed(a, same))
        assertFalse(AiEnhance.mergeAllowed(a, conflict))
        // 佐证门禁开启时冲突组不合并，关时沿用旧口径
        val gated = Works.group(listOf(a, same, conflict), evidenceGate = true)
        assertTrue(gated.none { it.members.size == 3 })
    }

    @Test
    fun classifyCategoryFallback() {
        assertEquals("短剧", AiEnhance.classifyCategory("其他", "总裁的替身新娘"))
        assertEquals("动漫", AiEnhance.classifyCategory(null, "某动画番剧"))
        assertEquals("电视剧", AiEnhance.classifyCategory("韩剧", "某剧"))
        // 明确源分类不被标题偶然关键词覆盖
        assertEquals("悬疑", AiEnhance.classifyCategory("悬疑", "总裁失踪案"))
        // 推断不出不臆造
        assertEquals(null, AiEnhance.classifyCategory(null, "无名作品"))
        assertEquals("其他", AiEnhance.classifyCategory("其他", "无名作品"))
    }

    @Test
    fun editDistanceBounded() {
        assertEquals(0, AiEnhance.editDistance("abc", "abc"))
        assertEquals(1, AiEnhance.editDistance("庆余连", "庆余年"))
        assertTrue(AiEnhance.editDistance("aaaaaa", "bbbbbb", limit = 2) > 2)
    }
}
