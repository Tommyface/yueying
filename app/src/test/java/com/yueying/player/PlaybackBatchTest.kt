package com.yueying.player

import com.yueying.player.data.SkipIntroOutro
import com.yueying.player.data.SkipLogic
import com.yueying.player.data.source.DirectMediaExtractor
import com.yueying.player.data.source.ExtractRequest
import com.yueying.player.data.source.PlayerAaaaExtractor
import com.yueying.player.data.source.SubtitleExtractor
import com.yueying.player.domain.model.inferSubtitleMimeType
import com.yueying.player.domain.model.isDashUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2 播放批单测：DASH 判定（18）/ 字幕字段与提取（19）/ 跳过片头片尾（20）。 */
class PlaybackBatchTest {

    // ---------- P2-18 DASH ----------
    @Test fun dashUrlDetection() {
        assertTrue(isDashUrl("https://example.invalid/a/b.mpd"))
        assertTrue(isDashUrl("https://example.invalid/a/b.mpd?token=x"))
        assertTrue(isDashUrl("https://example.invalid/a.mpd/seg1"))
        assertFalse(isDashUrl("https://example.invalid/a/b.m3u8"))
        assertFalse(isDashUrl("https://example.invalid/a/b.mp4"))
    }

    @Test fun directExtractorFindsMpdButPrefersM3u8() {
        val mpdOnly = DirectMediaExtractor.extract(ExtractRequest(
            html = """<video src="https://example.invalid/v.mpd"></video>"""))
        assertEquals("https://example.invalid/v.mpd", mpdOnly.first().url)
        val both = DirectMediaExtractor.extract(ExtractRequest(
            html = """https://example.invalid/v.mpd https://example.invalid/v.m3u8"""))
        assertEquals("https://example.invalid/v.m3u8", both.first().url)
    }

    // ---------- P2-19 字幕 ----------
    @Test fun subtitleMimeInference() {
        assertEquals("text/vtt",
            inferSubtitleMimeType("https://example.invalid/a.vtt?x=1"))
        assertEquals("application/x-subrip",
            inferSubtitleMimeType("https://example.invalid/a.srt"))
        assertEquals("text/x-ssa",
            inferSubtitleMimeType("https://example.invalid/a.ass"))
        assertEquals("application/ttml+xml",
            inferSubtitleMimeType("https://example.invalid/a.ttml"))
        // 声明优先于扩展名；DPlayer 的 type: 'webvtt' 形态
        assertEquals("text/vtt",
            inferSubtitleMimeType("https://example.invalid/sub", "webvtt"))
        assertNull(inferSubtitleMimeType("https://example.invalid/sub"))
    }

    @Test fun trackTagExtraction() {
        val subs = SubtitleExtractor.fromHtml(
            """<video><track kind="subtitles" src="/sub/zh.vtt"
               srclang="zh" label="中文" default>
               <track kind="chapters" src="/ch.vtt"></video>""",
            pageUrl = "https://example.invalid/play/1")
        assertEquals(1, subs.size)
        assertEquals("https://example.invalid/sub/zh.vtt", subs[0].url)
        assertEquals("zh", subs[0].language)
        assertTrue(subs[0].isDefault)
    }

    @Test fun playerAaaaSubtitleField() {
        val html = """<script>var player_aaaa={"url":"https://example.invalid/v.m3u8",
            "encrypt":0,"subtitle":[{"url":"https://example.invalid/zh.srt",
            "label":"中文","language":"zh"}]};</script>"""
        val streams = PlayerAaaaExtractor.extract(
            ExtractRequest(html = html, pageUrl = "https://example.invalid/p"))
        assertEquals(1, streams.size)
        assertEquals(1, streams[0].subtitles.size)
        assertEquals("https://example.invalid/zh.srt",
            streams[0].subtitles[0].url)
    }

    // ---------- P2-20 跳过片头片尾 ----------
    private val cfg = SkipIntroOutro(enabled = true, introSec = 90, outroSec = 60)
    private val dur = 45 * 60_000L

    @Test fun introSkip() {
        assertEquals(90_000L,
            SkipLogic.introSeekTarget(0, dur, cfg, alreadyDone = false))
        assertEquals(90_000L,
            SkipLogic.introSeekTarget(30_000, dur, cfg, alreadyDone = false))
        // 已越过片头 / 已跳过一次 / 开关关 / 秒数 0：不跳
        assertNull(SkipLogic.introSeekTarget(120_000, dur, cfg, false))
        assertNull(SkipLogic.introSeekTarget(0, dur, cfg, alreadyDone = true))
        assertNull(SkipLogic.introSeekTarget(
            0, dur, cfg.copy(enabled = false), false))
        assertNull(SkipLogic.introSeekTarget(
            0, dur, cfg.copy(introSec = 0), false))
        // 短视频与时长未知不跳
        assertNull(SkipLogic.introSeekTarget(0, 120_000, cfg, false))
        assertNull(SkipLogic.introSeekTarget(0, 0, cfg, false))
    }

    @Test fun outroSkip() {
        assertTrue(SkipLogic.shouldSkipOutro(
            dur - 30_000, dur, cfg, hasNext = true, alreadyDone = false))
        assertFalse(SkipLogic.shouldSkipOutro(
            dur - 120_000, dur, cfg, hasNext = true, alreadyDone = false))
        // 无下一集 / 已触发 / 短视频：不跳
        assertFalse(SkipLogic.shouldSkipOutro(
            dur - 30_000, dur, cfg, hasNext = false, alreadyDone = false))
        assertFalse(SkipLogic.shouldSkipOutro(
            dur - 30_000, dur, cfg, hasNext = true, alreadyDone = true))
        assertFalse(SkipLogic.shouldSkipOutro(
            100_000, 120_000, cfg, hasNext = true, alreadyDone = false))
    }
}
