package com.yueying.player

import com.yueying.player.data.source.MacCmsAdapter
import com.yueying.player.domain.model.SourceManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MacCmsParseTest {
    private val adapter = MacCmsAdapter(
        SourceManifest("senlin", "森林资源", "api", listOf("https://example.com"))
    )

    @Test fun parsePageAndDetail() {
        val page = adapter.parsePage(Json.parseToJsonElement(
            """{"page":1,"pagecount":3,"list":[{"vod_id":123,"vod_name":"测试剧","vod_pic":"https://x/p.jpg","vod_remarks":"已完结"}]}"""
        ).jsonObject)
        assertEquals(1, page.items.size)
        assertEquals("123", page.items[0].ref.rawId)
        assertTrue(page.hasMore)

        val detail = adapter.parseDetail(Json.parseToJsonElement(
            """{"vod_id":123,"vod_name":"测试剧","vod_play_from":"line1${'$'}${'$'}${'$'}line2","vod_play_url":"第1集${'$'}https://x/1.m3u8#第2集${'$'}https://x/2.m3u8${'$'}${'$'}${'$'}第1集${'$'}https://y/1.m3u8"}"""
        ).jsonObject)
        assertEquals(2, detail.lines.size)
        assertEquals(2, detail.lines[0].episodes.size)
        assertEquals("https://x/2.m3u8", detail.lines[0].episodes[1].ref.episodeId)
    }
}
