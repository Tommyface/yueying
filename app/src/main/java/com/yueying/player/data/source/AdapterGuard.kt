package com.yueying.player.data.source

import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Episode
import com.yueying.player.domain.model.EpisodeRef
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.Page
import com.yueying.player.domain.model.PlayLine
import com.yueying.player.domain.model.SearchQuery
import com.yueying.player.domain.model.SourceManifest
import com.yueying.player.domain.model.Stream

/**
 * 适配器出口校验装饰器（M 批 #19）：注册表统一包一层，所有适配器
 * （模板/规则/代码/导入）出口同纪律，UI 不再各处补去重/过滤：
 * - 条目：空 rawId/空标题丢弃、同 id 去重、ref.sourceId 强制回本源
 *   （防适配器串源 id 导致模式隔离/详情反查错位）、标题修剪截断、
 *   封面空白归 null、数量上限防失控解析拖垮 Lazy 列表；
 * - 分类：同 id 去重、空名丢弃（空 id「全部」合法保留一条）；
 * - 详情：线路/剧集上限、episodeId 空丢弃、同线同集去重、集名兜底、
 *   index 按出口顺序重排（导航/历史口径一致）；
 * - 流：空/非 http(s) 丢弃、同 URL 去重、上限；
 * - 正文：空块丢弃、上限。
 * 只做清洗不做语义改写：锁定集/登录错误等异常原样透传。
 * 类型判定（Bilio/MacCms/合并源等）用 [unwrapAs] 穿透本层。
 */
class GuardedAdapter(private val delegate: SourceAdapter) : SourceAdapter {
    override val manifest: SourceManifest get() = delegate.manifest
    override val context: SourceContext get() = delegate.context
    override val callBudgetMs: Long get() = delegate.callBudgetMs
    override val searchLocalOnly: Boolean get() = delegate.searchLocalOnly

    /** 穿透到真实适配器（注册表合并/类型判定用）。 */
    fun unwrap(): SourceAdapter = delegate

    override suspend fun categories(): List<Category> =
        guardCategories(delegate.categories())

    override suspend fun list(query: ListQuery): Page<Item> {
        val page = delegate.list(query)
        return page.copy(items = guardItems(page.items, manifest.id))
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val page = delegate.search(query)
        return page.copy(items = guardItems(page.items, manifest.id))
    }

    override suspend fun detail(ref: ItemRef): Detail =
        guardDetail(delegate.detail(ref), manifest.id)

    override suspend fun resolve(episode: EpisodeRef): List<Stream> =
        guardStreams(delegate.resolve(episode))

    override suspend fun article(ref: ItemRef): List<ContentBlock> =
        guardBlocks(delegate.article(ref))
}

/** 穿透出口校验层取真实适配器（非 Guarded 时原样返回）。 */
fun SourceAdapter.unwrap(): SourceAdapter =
    (this as? GuardedAdapter)?.unwrap() ?: this

/** 穿透后按类型取适配器，如 `adapter.unwrapAs<BilioAdapter>()`。 */
inline fun <reified T : SourceAdapter> SourceAdapter.unwrapAs(): T? =
    unwrap() as? T

// ---- 纯清洗函数（可离线单测）----

const val GUARD_MAX_ITEMS = 200
const val GUARD_MAX_CATEGORIES = 200
const val GUARD_MAX_LINES = 50
const val GUARD_MAX_EPISODES_PER_LINE = 2000
const val GUARD_MAX_STREAMS = 20
const val GUARD_MAX_BLOCKS = 5000

fun guardItems(items: List<Item>, sourceId: String): List<Item> =
    items.asSequence()
        .filter { it.ref.rawId.isNotBlank() && it.title.isNotBlank() }
        .map { item ->
            item.copy(
                ref = ItemRef(sourceId, item.ref.rawId.trim()),
                title = item.title.trim().take(200),
                coverUrl = item.coverUrl?.trim()?.takeIf { it.isNotEmpty() },
                subtitle = item.subtitle?.trim()?.take(200)
                    ?.takeIf { it.isNotEmpty() },
            )
        }
        .distinctBy { it.ref.rawId }
        .take(GUARD_MAX_ITEMS)
        .toList()

fun guardCategories(categories: List<Category>): List<Category> =
    categories.asSequence()
        .filter { it.name.isNotBlank() }
        .map { it.copy(name = it.name.trim().take(60)) }
        .distinctBy { it.id }
        .take(GUARD_MAX_CATEGORIES)
        .toList()

fun guardDetail(detail: Detail, sourceId: String): Detail {
    val item = guardItems(listOf(detail.item), sourceId).firstOrNull()
        ?: detail.item.copy(ref = ItemRef(sourceId, detail.item.ref.rawId))
    val lines = detail.lines.take(GUARD_MAX_LINES).map { line ->
        val episodes = line.episodes.asSequence()
            .filter { it.ref.episodeId.isNotBlank() }
            .distinctBy { it.ref.episodeId }
            .take(GUARD_MAX_EPISODES_PER_LINE)
            .mapIndexed { index, ep ->
                Episode(
                    // itemId 保留适配器原值（个别源集 itemId 与条目 id
                    // 不同构，resolve 靠它拼路径），只强制 sourceId/lineId
                    ref = EpisodeRef(sourceId,
                        ep.ref.itemId.ifBlank { item.ref.rawId },
                        line.id, ep.ref.episodeId),
                    name = ep.name.trim().take(120)
                        .ifBlank { "第${index + 1}集" },
                    index = index,
                )
            }
            .toList()
        PlayLine(line.id, line.name.trim().take(60).ifBlank { "播放" }, episodes)
    }
    return detail.copy(item = item, lines = lines)
}

fun guardStreams(streams: List<Stream>): List<Stream> =
    streams.asSequence()
        .filter {
            val u = it.url.trim()
            u.startsWith("http://", true) || u.startsWith("https://", true)
        }
        .map { it.copy(url = it.url.trim()) }
        .distinctBy { it.url }
        .take(GUARD_MAX_STREAMS)
        .toList()

fun guardBlocks(blocks: List<ContentBlock>): List<ContentBlock> =
    blocks.asSequence()
        .filter { block ->
            when (block) {
                is ContentBlock.Heading -> block.text.isNotBlank()
                is ContentBlock.Paragraph -> block.text.isNotBlank()
                is ContentBlock.Image -> block.url.isNotBlank()
                is ContentBlock.Video -> block.url.isNotBlank()
            }
        }
        .take(GUARD_MAX_BLOCKS)
        .toList()
