package com.yueying.player.data.source

import com.yueying.player.domain.model.Category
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
import kotlinx.coroutines.CancellationException

/**
 * 黄豆短剧 + 同库 m3u 导入列表合并源（一个入口，id 仍为 huangdou，
 * 收藏/历史/成人分组连续）。
 *
 * 统一剧集信息：列表/搜索/详情以黄豆接口为准，导入库补封面、总集数，
 * 并提供「本地全库」分类浏览导入的全部剧目；搜索合并两边结果去重。
 *
 * 播放优先级：黄豆签名线路（6 线）优先；签名取流网络类失败时，
 * 仅当详情已确认该集免费（episodes[].type != vip）才走导入直链兜底。
 * 锁定集（is_preview / type=vip）与免费状态未知的集一律不走直链，
 * 不用无签名直链绕过锁定判定（见 HuangdouAdapter 类注释）。
 * 纯导入条目（rawId 以 pl: 开头、黄豆库无此剧）按用户导入文件直链播放，
 * 与合并前独立导入源行为一致。
 */
class HuangdouMergedAdapter(
    private val huangdou: HuangdouAdapter,
    private val playlists: List<PlaylistAdapter>,
) : SourceAdapter {
    override val manifest: SourceManifest = huangdou.manifest.copy(
        note = (huangdou.manifest.note ?: "") +
            " · 已合并同库导入列表 ${playlists.size} 个（本地全库/封面补齐/免费集直链兜底）",
    )
    override val callBudgetMs = 45_000L // 黄豆两轮镜像 + 导入索引扫描

    /** 被合并的导入源 id（UI 删除导入列表时用）。 */
    val playlistIds: List<String> = playlists.map { it.manifest.id }

    private fun plRef(playlistId: String, key: String) = "pl:$playlistId:$key"
    private fun parsePl(rawId: String): Pair<String, String>? {
        if (!rawId.startsWith("pl:")) return null
        val rest = rawId.removePrefix("pl:")
        val idx = rest.indexOf(':')
        if (idx <= 0) return null
        return rest.substring(0, idx) to rest.substring(idx + 1)
    }

    private fun PlaylistAdapter.Drama.toMergedItem(playlistId: String): Item = Item(
        ref = ItemRef(manifest.id,
            if (urlId.isNotBlank()) urlId else plRef(playlistId, key)),
        title = title,
        coverUrl = cover.takeIf { it.isNotBlank() },
        subtitle = "共${epCount}集 · 本地库",
    )

    /** 导入库索引（剧 id/标题 -> 剧目），首次构建后缓存；多导入源合并。 */
    @Volatile private var indexCache: List<Pair<PlaylistAdapter, PlaylistAdapter.Drama>>? = null
    private suspend fun index(): List<Pair<PlaylistAdapter, PlaylistAdapter.Drama>> {
        indexCache?.let { return it }
        val all = playlists.flatMap { pl -> pl.dramaInfos().map { pl to it } }
        indexCache = all
        return all
    }

    private suspend fun findLocal(urlId: String?, title: String?):
        Pair<PlaylistAdapter, PlaylistAdapter.Drama>? {
        val all = index()
        if (!urlId.isNullOrBlank()) {
            all.firstOrNull { it.second.urlId == urlId }?.let { return it }
        }
        if (!title.isNullOrBlank()) return all.firstOrNull { it.second.title == title }
        return null
    }

    /** 黄豆条目补导入库封面/集数（标题或剧 id 对齐）。 */
    private suspend fun enrich(items: List<Item>): List<Item> {
        if (items.isEmpty()) return items
        val all = index()
        val byId = all.filter { it.second.urlId.isNotBlank() }
            .associateBy { it.second.urlId }
        val byTitle = all.associateBy { it.second.title }
        return items.map { item ->
            val local = (byId[item.ref.rawId] ?: byTitle[item.title])?.second
                ?: return@map item
            item.copy(
                coverUrl = item.coverUrl?.takeIf { it.isNotBlank() }
                    ?: local.cover.takeIf { it.isNotBlank() },
                subtitle = item.subtitle ?: "共${local.epCount}集",
            )
        }
    }

    override suspend fun categories(): List<Category> =
        huangdou.categories() + Category(LOCAL_CATEGORY, "本地全库")

    override suspend fun list(query: ListQuery): Page<Item> {
        if (query.categoryId == LOCAL_CATEGORY) {
            val all = index().map { (pl, d) -> d.toMergedItem(pl.manifest.id) }
                .dedupedItems()
            val p = query.page.coerceAtLeast(1)
            val from = (p - 1) * PAGE_SIZE
            if (from >= all.size) return Page(emptyList(), hasMore = false)
            val slice = all.subList(from, minOf(from + PAGE_SIZE, all.size))
            return Page(slice, hasMore = from + PAGE_SIZE < all.size)
        }
        val page = huangdou.list(query)
        return Page(enrich(page.items), page.hasMore, page.nextCursor)
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = query.keyword.trim()
        val remote = runCatchingCancellable { huangdou.search(query) }
        val localAll = if (kw.isEmpty()) emptyList() else index()
            .filter { it.second.title.contains(kw, ignoreCase = true) }
            .map { (pl, d) -> d.toMergedItem(pl.manifest.id) }
        val remoteItems = remote.getOrNull()?.items ?: emptyList()
        if (remoteItems.isEmpty() && localAll.isEmpty()) {
            // 两边都空：黄豆接口失败时把真实错误抛给 UI，不伪装成无结果
            remote.exceptionOrNull()?.let { throw it }
            return Page(emptyList(), hasMore = false)
        }
        // 合并去重：同剧 id / 同标题只留黄豆条目（信息更全），本地独有补在后面
        val seenIds = remoteItems.map { it.ref.rawId }.toSet()
        val seenTitles = remoteItems.map { it.title }.toSet()
        val localOnly = localAll.filter {
            it.ref.rawId !in seenIds && it.title !in seenTitles
        }
        val p = query.page.coerceAtLeast(1)
        val localSlice = if (p == 1) localOnly.take(PAGE_SIZE) else emptyList()
        return Page(
            enrich(remoteItems) + localSlice,
            hasMore = remote.getOrNull()?.hasMore ?: false,
        )
    }

    override suspend fun detail(ref: ItemRef): Detail {
        parsePl(ref.rawId)?.let { (playlistId, key) ->
            val pl = playlists.firstOrNull { it.manifest.id == playlistId }
                ?: throw SourceException(SourceError.NOT_FOUND, "导入列表已删除")
            return remapPlaylistDetail(pl.detail(ItemRef(playlistId, key)), ref)
        }
        val local = findLocal(ref.rawId, null)
        val remote = runCatchingCancellable { huangdou.detail(ref) }
        remote.getOrNull()?.let { d ->
            val localDrama = local?.second ?: findLocal(null, d.item.title)?.second
            return enrichDetail(d, localDrama)
        }
        // 黄豆详情拉不到（网络抖动）：导入库有此剧则先出统一剧集信息，
        // 播放仍优先走黄豆签名（见 resolve），不因详情兜底改走直链
        val (pl, drama) = local ?: findLocal(null, null)
            ?: throw (remote.exceptionOrNull()
                ?: SourceException(SourceError.EMPTY, "黄豆详情为空"))
        val localDetail = pl.detail(ItemRef(pl.manifest.id, drama.key))
        return remapPlaylistDetail(localDetail, ref).copy(
            description = "黄豆接口暂不可用，以下为本地导入库剧集信息；" +
                "播放仍优先黄豆签名线路",
        )
    }

    /** 黄豆详情补封面/简介，并把导入库多出的集数并入选集（统一集数）。 */
    private fun enrichDetail(d: Detail, local: PlaylistAdapter.Drama?): Detail {
        if (local == null) return d
        val item = d.item.copy(
            coverUrl = d.item.coverUrl?.takeIf { it.isNotBlank() }
                ?: local.cover.takeIf { it.isNotBlank() },
            subtitle = d.item.subtitle ?: "共${local.epCount}集",
        )
        val lines = d.lines.map { line ->
            val maxSeq = line.episodes.maxOfOrNull {
                it.ref.episodeId.toIntOrNull() ?: 0
            } ?: 0
            if (local.epCount <= maxSeq) line else line.copy(
                episodes = line.episodes + (maxSeq + 1..local.epCount).map { seq ->
                    Episode(
                        EpisodeRef(manifest.id, d.item.ref.rawId, line.id, seq.toString()),
                        "第${seq}集", seq - 1)
                })
        }
        return d.copy(item = item, lines = lines)
    }

    /** 导入详情的引用改写到合并源 id，选集/历史/续播统一。 */
    private fun remapPlaylistDetail(d: Detail, ref: ItemRef): Detail = d.copy(
        item = d.item.copy(ref = ref),
        lines = d.lines.map { line ->
            line.copy(episodes = line.episodes.map { ep ->
                ep.copy(ref = EpisodeRef(manifest.id, ref.rawId, line.id, ep.ref.episodeId))
            })
        },
    )

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        parsePl(episode.itemId)?.let { (playlistId, key) ->
            val pl = playlists.firstOrNull { it.manifest.id == playlistId }
                ?: throw SourceException(SourceError.NOT_FOUND, "导入列表已删除")
            // episodeId 为导入选集下标（详情 remap 时保留）
            return pl.resolve(EpisodeRef(playlistId, key, "playlist", episode.episodeId))
        }
        val seq = episode.episodeId.toIntOrNull()
        try {
            return huangdou.resolve(
                EpisodeRef(manifest.id, episode.itemId, "1", episode.episodeId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceException) {
            // 锁定集明确不兜底；其余失败仅确认免费集走导入直链
            if (e.kind == SourceError.LOGIN_REQUIRED || seq == null) throw e
            var free = huangdou.isFreeEpisode(episode.itemId, seq)
            if (free == null) {
                // 免费状态未知（历史直达播放等）：先拉详情确认，拉不到不兜底
                runCatchingCancellable {
                    huangdou.detail(ItemRef(manifest.id, episode.itemId))
                }
                free = huangdou.isFreeEpisode(episode.itemId, seq)
            }
            if (free != true) throw e
            val (pl, drama) = findLocal(episode.itemId, null) ?: throw e
            return pl.resolveByEpNo(drama.key, seq)
        }
    }

    private companion object {
        const val LOCAL_CATEGORY = "merged-local"
        const val PAGE_SIZE = 60
    }
}
