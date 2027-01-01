package com.yueying.player.data.source

import com.yueying.player.autoDetectAdult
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * MacCMS 采集接口模板源（/api.php/provide/vod/）。
 * 一份代码带起所有 MacCMS 站点：黑桃、森林资源、155影院、奶香香、厂长资源等，
 * 差异只在 manifest 的域名池与默认分类。
 * 请求与解析分离：parse* 为纯函数，可用样本离线回归。
 */
class MacCmsAdapter(
    override val manifest: SourceManifest,
    private val defaultType: String? = null,
    private val apiPath: String = "/api.php/provide/vod/",
    private val parsePrefix: String? = null,
) : SourceAdapter {

    /** 是否允许成人分类/条目：UI 按源分组设置（成人源 true，普通源 false）。
     * 默认 false fail-closed：普通源站内成人分类不可见、列表/搜索过滤成人分类条目、
     * 搜索带默认 type 不搜全站。 */
    @Volatile var adultContentAllowed: Boolean = false

    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun api(query: String): JsonObject {
        var last: Exception? = null
        for (base in manifest.baseUrls) {
            try {
                val resp = context.getOnce("$base$apiPath?$query")
                // 宽松解析（批次H）：玉兔资源(apiyutu.com) 在合法 JSON 之后又拼了
                // 一段 HTML（<script src="/template/default/assets/js/user.js">），
                // 严格解析报 "Expected EOF after parsing, but had < instead"，
                // 整源被判失败；按括号配平截掉尾巴后 list=10 完全正常。
                return JsonLenient.parseObject(resp.body)
                    ?: throw SourceException(SourceError.PARSE,
                        "JSON 解析失败：${resp.body.take(80)}")
            } catch (e: SourceException) {
                if (!e.mirrorRetryable) throw e // 内容不存在/需登录换域名也一样（P2-29）
                last = e // 网络类错误才换镜像域名
            }
        }
        throw last ?: SourceException(SourceError.CONFIG, "${manifest.name} 无可用域名")
    }

    override suspend fun categories(): List<Category> {
        val root = api("ac=list")
        val all = parseCategories(root)
        return if (adultContentAllowed) all
            else all.filter { !autoDetectAdult(it.name) }
    }

    override suspend fun list(query: ListQuery): Page<Item> {
        val type = query.categoryId ?: defaultType
        val q = buildString {
            append("ac=detail&pg=${query.page}")
            if (!type.isNullOrEmpty()) append("&t=$type")
        }
        return parsePage(api(q))
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = URLEncoder.encode(query.keyword, "UTF-8")
        // 普通源搜索限定默认分类，不搜全站（含站内成人分类）
        val t = if (!adultContentAllowed && !defaultType.isNullOrEmpty()) "&t=$defaultType" else ""
        return parsePage(api("ac=detail&wd=$kw&pg=${query.page}$t"))
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val root = api("ac=detail&ids=${ref.rawId}")
        val list = root["list"]?.jsonArray
        if (list.isNullOrEmpty()) throw SourceException(SourceError.NOT_FOUND, "条目不存在 ${ref.rawId}")
        return parseDetail(list[0].jsonObject)
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        // MacCMS 的播放地址在详情里已给出，episodeId 即直链（或需解析的页面地址）
        val url = episode.episodeId
        val finalUrl = if (parsePrefix != null && !url.contains(".m3u8") && !url.contains(".mp4")) {
            parsePrefix.replace("{url}", URLEncoder.encode(url, "UTF-8"))
        } else url
        return listOf(Stream(url = finalUrl))
    }

    // ---- 纯解析函数（样本回归入口） ----

    internal fun parseCategories(root: JsonObject): List<Category> =
        root["class"]?.jsonArray?.mapNotNull { el ->
            val o = el.jsonObject
            val id = o.str("type_id") ?: return@mapNotNull null
            Category(id, o.str("type_name") ?: id)
        }?.dedupedCategories()
            ?.filter { adultContentAllowed || !autoDetectAdult(it.name) }
            ?: emptyList()

    internal fun parsePage(root: JsonObject): Page<Item> {
        // 普通源过滤成人分类条目（type_name 命中关键词；无 type_name 时无法判定，保留）
        val raw = root["list"]?.jsonArray?.map { it.jsonObject }
            ?.filter { adultContentAllowed || !autoDetectAdult(it.str("type_name") ?: "") }
            ?: emptyList()
        val items = raw.map { parseItem(it) }.dedupedItems()
        val page = root["page"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1
        val pageCount = root["pagecount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: page
        return Page(items, hasMore = page < pageCount)
    }

    internal fun parseItem(o: JsonObject): Item = Item(
        ref = ItemRef(manifest.id, o.str("vod_id") ?: ""),
        title = o.str("vod_name")?.trim() ?: "",
        coverUrl = o.str("vod_pic"),
        subtitle = o.str("vod_remarks") ?: o.str("vod_year"),
        // 扩字段接回（批次D works 佐证）：年份/地区/备注原样带，
        // 集数从备注抽（全80集/更新至第40集），抽不到恒 null
        year = o.str("vod_year")?.let {
            Regex("""(19|20)\d{2}""").find(it)?.value?.toIntOrNull()
        },
        area = o.str("vod_area"),
        epCount = com.yueying.player.data.catalog.Works
            .epCountOf(o.str("vod_remarks")),
        remarks = o.str("vod_remarks"),
    )

    internal fun parseDetail(o: JsonObject): Detail {
        val item = parseItem(o)
        val playFrom = o.str("vod_play_from")?.split("$$$") ?: emptyList()
        val playUrl = o.str("vod_play_url")?.split("$$$") ?: emptyList()
        val lines = playUrl.mapIndexed { lineIndex, group ->
            val episodes = group.split("#").filter { it.isNotBlank() }.mapIndexed { epIndex, part ->
                val name = part.substringBefore("$", "第${epIndex + 1}集")
                val url = part.substringAfter("$", part)
                Episode(
                    ref = EpisodeRef(manifest.id, item.ref.rawId, lineIndex.toString(), url),
                    name = name,
                    index = epIndex,
                )
            }
            PlayLine(lineIndex.toString(), playFrom.getOrElse(lineIndex) { "线路${lineIndex + 1}" }, episodes)
        }.filter { it.episodes.isNotEmpty() }
        return Detail(item, o.str("vod_content")?.replace(Regex("<[^>]+>"), "")?.trim(), lines)
    }

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
}
