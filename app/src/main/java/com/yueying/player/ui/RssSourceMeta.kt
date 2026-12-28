package com.yueying.player.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.source.YckRss

/**
 * 普通阅读 RSS 订阅源（[YckRss.Kind.RSS_SOURCE]，如 id/616
 * 「AI风月」）元信息展示：名称/站点/分组/分类/备注，只展示
 * 不浏览——其条目规则全 JS，悦影不执行 JS、不硬转视频源，
 * 也不按源仓库浏览、不走书源数组检查更新。
 *
 * 成人隔离 fail-closed：非成人模式下 adultHint 条目不列
 * 名称/站点/分组/分类/备注，只提示有隐藏条目（与书源订阅
 * 预览同一纪律）；成人模式下标注「成人分组」。入口本身的
 * 可见模式由手动备注 > adultHint 自动识别决定
 * （SubscriptionMarks / SubscriptionHub）。
 */
@Composable
internal fun RssSourceMeta(
    sources: List<YckRss.RssSourceInfo>,
    note: String,
    adultMode: Boolean?,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        val visible = if (adultMode == true) sources
            else sources.filter { !it.adultHint }
        val hiddenAdult = sources.size - visible.size
        visible.take(5).forEach { info ->
            val lines = buildList {
                add("名称：「${info.name}」" +
                    if (adultMode == true && info.adultHint) {
                        "（成人分组）"
                    } else "")
                // 站点只展示真实 http(s) 地址；@js 动态域名不展示残段
                if (info.sourceUrl.startsWith("http://") ||
                    info.sourceUrl.startsWith("https://")) {
                    add("站点：${info.sourceUrl}")
                }
                if (info.group.isNotBlank()) add("分组：${info.group}")
                if (info.sorts.isNotEmpty()) {
                    // 分类只列名称（sortUrl 多为 data: 占位，不展示）
                    val names = info.sorts.take(12)
                        .joinToString("、") { it.name }
                    add("分类：$names" +
                        if (info.sorts.size > 12) {
                            " 等 ${info.sorts.size} 个"
                        } else "")
                }
                if (info.comment.isNotBlank()) {
                    add("备注：${info.comment}")
                }
                if (info.jsDependent) {
                    add("条目规则依赖 JS：悦影不执行 JS、不硬转" +
                        "视频源，仅保存订阅与元信息")
                }
            }
            Text(lines.joinToString("\n"), fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, start = 2.dp))
        }
        if (visible.size > 5) {
            Text("等 ${visible.size} 条 RSS 订阅源条目",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 2.dp))
        }
        if (hiddenAdult > 0) {
            Text("另有成人分组条目已隐藏，切换到成人模式后可查看" +
                "名称/站点/分组/分类/备注。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 2.dp))
        }
        if (sources.isEmpty()) {
            Text("未解析到条目元信息（名称/站点/分组/分类/备注）。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, start = 2.dp))
        }
        if (note.isNotBlank()) {
            Text("备注：$note", fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 2.dp))
        }
    }
}
