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
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * 明文 JSON API 模板源（P2-22 配置化）：新 JSON 源只在 sources.json
 * 加一条清单（`adapter: "template:jsonapi"` + options），不写代码、
 * 不改 CONFIGS。配置说明与完整示例见 docs/ADAPTER_TEMPLATES.md。
 *
 * options（均为字符串）：
 * - apiPath：API 路径后缀（如 /api/v1），与 baseUrls 逐个拼成镜像池，
 *   网络类错误自动换镜像；或 apiBase 给绝对地址（只用一条）；
 * - listPath（{page}/{cat}）、searchPath（{kw}/{page}，缺省不支持
 *   搜索）、detailPath（{id}）、episodesPath（{id}，缺省详情内含
 *   剧集）、playPath（{id}/{ep}）；
 * - itemsPath / searchItemsPath / episodesJsonPath：数组定位，
 *   JSONPath（$.data.items[*]）或旧式点路径（data.page.items）；
 * - playUrlPath：播放地址字段，JSONPath 或点路径，可带变换管道
 *   （$.data.url|>encryptDecode(2)）；
 * - idField / titleField / coverField / subtitleField /
 *   episodeIdField / episodeTitleField：条目字段，普通字段名或
 *   JSONPath（$.cover.url），均可带管道（$.title|>trim）；
 * - descFields：简介字段链，逗号分隔；
 * - detailDataPath：详情数据节点（默认 $.data，缺失回退根节点）；
 * - totalPath：总条数 JSONPath（配 pageSize 算 hasMore），缺省按
 *   满页判定；pageSize 默认 24；
 * - categories：`id:名称,id2:名称2`；headers：`K:V;K2:V2`。
 *
 * 旧清单兼容：options 缺失时回退代码内 [CONFIGS]（荔枝），行为不变；
 * 荔枝配置已同步迁入 sources.json options，CONFIGS 只作兜底。
 */
class JsonApiAdapter(
    override val manifest: SourceManifest,
    cfgIn: Config,
) : SourceAdapter {

    data class Config(
        val apiBase: String,
        val listPath: String,          // {page} {cat}
        val searchPath: String?,       // {kw} {page}，null 不支持搜索
        val detailPath: String,        // {id}
        val episodesPath: String?,     // {id}，null 表示详情内含 episodes
        val playPath: String,          // {id} {ep}
        val itemsPath: List<String>,   // 数组定位（JSONPath 或点路径）
        val searchItemsPath: List<String>,
        val episodesPathJson: List<String>,
        val playUrlPath: List<String>,
        val coverField: String,
        val episodeIdField: String = "episodeId",
        val categories: List<Category> = listOf(Category("1", "全部")),
        val headers: Map<String, String> = emptyMap(),
        val idField: String = "id",
        val titleField: String = "title",
        val subtitleField: String? = null,
        val descFields: List<String> = listOf("description", "desc", "intro"),
        val episodeTitleFields: List<String> = listOf("title", "name"),
        val detailDataPath: String = "$.data",
        val pageSize: Int = 24,
        val totalPath: String? = null,
    )

    /**
     * API 镜像池：manifest 域名 + 配置的 api 路径后缀（P3-6 域名只在
     * manifest 出现一次）。此前只用首域，现网络类错误换镜像（与声明式
     * 规则源同一纪律）；manifest 无域名时退回配置 apiBase 单条。
     */
    private val apiBases: List<String> = run {
        val suffix = cfgIn.apiBase.substringAfter("://", "")
            .substringAfter("/", "")
        val bases = manifest.basePool()
        if (bases.isEmpty()) {
            listOf(cfgIn.apiBase.trimEnd('/'))
        } else {
            bases.map {
                if (suffix.isBlank()) it else "$it/$suffix"
            }.distinct()
        }
    }
    private val cfg: Config = cfgIn.copy(apiBase = apiBases.first())

    private suspend fun getJson(path: String): JsonElement {
        var last: Exception? = null
        for (base in apiBases) {
            try {
                val body = context.getOnce(base + path, cfg.headers).body
                // 宽松解析（批次H）：容忍 JSON 尾部拼接的 HTML/脚本垃圾
                return JsonLenient.parse(body)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SourceException) {
                if (!e.mirrorRetryable) throw e
                last = e
            } catch (e: Exception) {
                // JSON 解析失败可能是拦截页，换镜像再试（PARSE 语义）
                last = SourceException(SourceError.PARSE,
                    "JSON 解析失败：${e.message}", e)
            }
        }
        throw last ?: SourceException(SourceError.NETWORK, "无可用域名")
    }

    private fun field(el: JsonElement, spec: String): String? =
        pickJsonField(el, listOf(spec), cfg.apiBase)

    /** 列表纯解析（单测入口）：数组定位 + 字段/管道取值。 */
    internal fun parseItems(root: JsonElement, path: List<String>): List<Item> {
        val arr = path.firstNotNullOfOrNull { spec ->
            jsonArrayAt(root, spec).takeIf { it.isNotEmpty() }
        } ?: return emptyList()
        return arr.mapNotNull { el ->
            val id = field(el, cfg.idField) ?: return@mapNotNull null
            val title = field(el, cfg.titleField) ?: return@mapNotNull null
            Item(
                ItemRef(manifest.id, id), title,
                coverUrl = field(el, cfg.coverField)
                    ?.let { FieldTransforms.absUrl(it, cfg.apiBase) },
                subtitle = cfg.subtitleField?.let { field(el, it) },
            )
        }.dedupedItems()
    }

    private fun hasMore(root: JsonElement, itemCount: Int, page: Int): Boolean {
        val total = cfg.totalPath?.let {
            JsonPath.firstString(root, it)?.toLongOrNull()
        }
        return if (total != null) {
            page.toLong() * cfg.pageSize < total
        } else {
            itemCount >= cfg.pageSize // 满页才可能有下一页（P2-42）
        }
    }

    override suspend fun categories() = cfg.categories

    override suspend fun list(query: ListQuery): Page<Item> {
        val path = cfg.listPath
            .replace("{page}", query.page.toString())
            .replace("{cat}", query.categoryId
                ?: cfg.categories.firstOrNull()?.id ?: "")
        val root = getJson(path)
        val items = parseItems(root, cfg.itemsPath)
        return Page(items, hasMore(root, items.size, query.page))
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val searchPath = cfg.searchPath
            ?: throw SourceException(SourceError.UNSUPPORTED, "该源不支持搜索")
        val path = searchPath
            .replace("{kw}", URLEncoder.encode(query.keyword, "UTF-8"))
            .replace("{page}", query.page.toString())
        val root = getJson(path)
        val items = parseItems(root, cfg.searchItemsPath)
        return Page(items, hasMore(root, items.size, query.page))
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val root = getJson(cfg.detailPath.replace("{id}", ref.rawId))
        val epRoot = if (cfg.episodesPath != null) {
            getJson(cfg.episodesPath.replace("{id}", ref.rawId))
        } else {
            root
        }
        return parseDetail(root, epRoot, ref)
    }

    /** 详情纯解析（单测入口）。 */
    internal fun parseDetail(
        root: JsonElement,
        epRoot: JsonElement,
        ref: ItemRef,
    ): Detail {
        val data = JsonPath.eval(root, cfg.detailDataPath)
            .firstOrNull() ?: root
        val title = field(data, cfg.titleField) ?: ref.rawId
        val desc = pickJsonField(data, cfg.descFields, cfg.apiBase)
        val arr = cfg.episodesPathJson.firstNotNullOfOrNull { spec ->
            jsonArrayAt(epRoot, spec).takeIf { it.isNotEmpty() }
        } ?: emptyList()
        val episodes = arr.mapIndexed { i, el ->
            val epId = field(el, cfg.episodeIdField)
                ?: field(el, "id") ?: (i + 1).toString()
            val name = pickJsonField(el, cfg.episodeTitleFields, cfg.apiBase)
                ?: "第${i + 1}集"
            Episode(EpisodeRef(manifest.id, ref.rawId, "1", epId), name, i)
        }
        val item = Item(ref, title,
            field(data, cfg.coverField)
                ?.let { FieldTransforms.absUrl(it, cfg.apiBase) })
        return Detail(item, desc, listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val path = cfg.playPath
            .replace("{id}", episode.itemId)
            .replace("{ep}", episode.episodeId)
        val root = getJson(path)
        val play = parsePlayUrl(root)
            ?: throw SourceException(SourceError.PARSE, "未找到播放地址")
        return listOf(Stream(play, cfg.headers))
    }

    /** 播放地址纯解析（单测入口）：字段链 + 管道 + 相对地址补全。 */
    internal fun parsePlayUrl(root: JsonElement): String? =
        pickJsonField(root, cfg.playUrlPath, cfg.apiBase)
            ?.let { FieldTransforms.absUrl(it, cfg.apiBase) }

    companion object {
        /**
         * 注册表入口：优先 manifest options 配置（新源只加配置），
         * options 不足时回退旧 CONFIGS；两者皆无返回 null（诊断页
         * 「未接入」可见，不静默造错适配器）。
         */
        fun fromManifest(manifest: SourceManifest): JsonApiAdapter? {
            val cfg = configFromOptions(manifest.options)
                ?: CONFIGS[manifest.id]
                ?: return null
            return JsonApiAdapter(manifest, cfg)
        }

        /**
         * options → Config。必填 listPath/detailPath/playPath，
         * 其余有默认值（见类注释）；必填缺失返回 null 走兜底。
         */
        fun configFromOptions(options: Map<String, String>): Config? {
            fun opt(key: String): String? =
                options[key]?.trim()?.takeIf { it.isNotEmpty() }
            val listPath = opt("listPath") ?: return null
            val detailPath = opt("detailPath") ?: return null
            val playPath = opt("playPath") ?: return null
            val apiBase = opt("apiBase")
                ?: ("https://placeholder.invalid" +
                    (opt("apiPath")?.let { "/" + it.trim('/') } ?: ""))
            fun pathList(key: String, default: String): List<String> =
                (opt(key) ?: default).split(',').map { it.trim() }
                    .filter { it.isNotEmpty() }
            return Config(
                apiBase = apiBase,
                listPath = listPath,
                searchPath = opt("searchPath"),
                detailPath = detailPath,
                episodesPath = opt("episodesPath"),
                playPath = playPath,
                itemsPath = pathList("itemsPath", "$.data"),
                searchItemsPath = pathList("searchItemsPath",
                    opt("itemsPath") ?: "$.data"),
                episodesPathJson = pathList("episodesJsonPath", "$.data"),
                playUrlPath = pathList("playUrlPath", "$.data.url"),
                coverField = opt("coverField") ?: "coverUrl",
                episodeIdField = opt("episodeIdField") ?: "episodeId",
                categories = parseCategories(opt("categories")),
                headers = RssAdapter.parseHeaders(opt("headers")),
                idField = opt("idField") ?: "id",
                titleField = opt("titleField") ?: "title",
                subtitleField = opt("subtitleField"),
                descFields = pathList("descFields",
                    "description,desc,intro"),
                episodeTitleFields = pathList("episodeTitleField",
                    "title,name"),
                detailDataPath = opt("detailDataPath") ?: "$.data",
                pageSize = opt("pageSize")?.toIntOrNull()
                    ?.takeIf { it > 0 } ?: 24,
                totalPath = opt("totalPath"),
            )
        }

        /** `id:名称,id2:名称2` 分类解析；缺省单分类「全部」。 */
        fun parseCategories(raw: String?): List<Category> {
            val parsed = raw?.split(',')?.mapNotNull { part ->
                val id = part.substringBefore(':', "").trim()
                val name = part.substringAfter(':', "").trim()
                if (id.isEmpty()) null
                else Category(id, name.ifEmpty { id })
            }?.filter { it.id.isNotEmpty() } ?: emptyList()
            return parsed.ifEmpty { listOf(Category("1", "全部")) }
        }

        // sorani 青空次元播放需登录（2026-12-26 实测），不接入。
        // 荔枝配置已迁入 sources.json options，此处只作旧清单兜底。
        val CONFIGS = mapOf(
            "lizhi" to Config(
                apiBase = "https://liz01.com/api/v1",
                listPath = "/drama/list?page={page}&size=24",
                searchPath = "/search?keyword={kw}&page={page}&size=24",
                detailPath = "/drama/{id}",
                episodesPath = "/drama/{id}/episodes",
                playPath = "/drama/{id}/ep/{ep}",
                itemsPath = listOf("data.page.items"),
                searchItemsPath = listOf("data.result.page.items"),
                episodesPathJson = listOf("data"),
                playUrlPath = listOf("$.data.playbackUrl"),
                coverField = "coverUrl",
                episodeIdField = "epNo",
                headers = mapOf("X-Client-Type" to "app"),
            ),
        )
    }
}
