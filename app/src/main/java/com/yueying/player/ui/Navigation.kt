package com.yueying.player.ui

/** 导航状态 Screen（L批自 MainActivity 拆出，行为不变）。 */

import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.domain.model.Episode
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.PlayLine
import com.yueying.player.domain.model.Stream

internal sealed interface Screen {
    data object Home : Screen
    // visibleIds/adultMode：打开详情时的同模式可见源名单，换源找回只搜同模式源
    data class DetailScreen(val adapter: SourceAdapter, val item: Item,
        val visibleIds: List<String> = emptyList(), val adultMode: Boolean = false) : Screen
    // 合一页内嵌播放状态（不再是独立页面，详情页持有）
    data class Play(
        val adapter: SourceAdapter, val item: Item, val episodes: List<Episode>, val index: Int,
        val url: String, val headers: Map<String, String> = emptyMap(),
        val lines: List<PlayLine> = emptyList(), val lineIndex: Int = 0,
        val streams: List<Stream> = emptyList(), val streamIndex: Int = 0,
        val nonce: Int = 0, // 同址重播（重新取址恢复）时递增，强制重建播放器
        val visibleIds: List<String> = emptyList(), val adultMode: Boolean = false,
        // 当前流外挂字幕（P2-19），切流/切集时随目标 Stream 更新
        val subtitles: List<com.yueying.player.domain.model.SubtitleTrack> = emptyList(),
    ) : Screen
}

// 版本号单一来源（P0-3）：version.properties -> AppVersion（生成文件，勿手改）
