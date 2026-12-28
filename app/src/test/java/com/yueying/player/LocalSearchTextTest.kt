package com.yueying.player

import com.yueying.player.data.db.LocalSearchText
import com.yueying.player.ui.CoverTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-26/28 纯逻辑：FTS 分词/MATCH 构造/拼音 + 封面档位收敛。 */
class LocalSearchTextTest {

    @Test
    fun spacedCjkPerChar() {
        assertEquals(" 短  剧 ", LocalSearchText.spacedForFts("短剧"))
        assertEquals("abc 短 剧 2024",
            LocalSearchText.spacedForFts("abc短剧2024").replace("  ", " "))
    }

    @Test
    fun matchQueryCjkPhrase() {
        assertEquals("\"短 剧\"", LocalSearchText.buildMatchQuery("短剧"))
        assertEquals("\"清 明 上 河 图\"",
            LocalSearchText.buildMatchQuery("清明上河图"))
    }

    @Test
    fun matchQueryLatinPrefixAndPinyin() {
        assertEquals("dj*", LocalSearchText.buildMatchQuery("dj"))
        assertEquals("short*", LocalSearchText.buildMatchQuery("Short"))
    }

    @Test
    fun matchQueryMixedAndOperatorsStripped() {
        assertEquals("\"短 剧\" AND 2024*",
            LocalSearchText.buildMatchQuery("短剧2024"))
        // FTS 运算符/引号不得拼进 MATCH 语法
        assertEquals("\"短 剧\" AND dj*",
            LocalSearchText.buildMatchQuery("\"短剧\" OR (dj)"))
        assertNull(LocalSearchText.buildMatchQuery("  *()\":^ "))
        assertNull(LocalSearchText.buildMatchQuery(""))
    }

    @Test
    fun pinyinInitialsMatch() {
        assertTrue(LocalSearchText.pinyinInitials("短剧").startsWith("dj"))
        assertEquals("abc", LocalSearchText.pinyinInitials("ABC"))
    }

    @Test
    fun escapeLike() {
        assertEquals("100\\%\\_\\\\", LocalSearchText.escapeLike("100%_\\"))
    }

    @Test
    fun coverTiersConverged() {
        // 档位固定且海报/行卡为竖版、舞台横版、图文/图库保比例
        assertTrue(CoverTier.POSTER.heightPx > CoverTier.POSTER.widthPx)
        assertTrue(CoverTier.ROW.widthPx < CoverTier.POSTER.widthPx)
        assertTrue(CoverTier.HERO.widthPx > CoverTier.HERO.heightPx)
        assertTrue(CoverTier.ARTICLE.fit && CoverTier.FULL.fit)
        assertTrue(!CoverTier.POSTER.fit && !CoverTier.ROW.fit)
    }
}
