package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.SourceManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

/**
 * 规则编辑器数据层（M 批 #16，借 Kazumi 五格建规则）：用户填五组字段
 * 生成声明式规则 JSON，复用 DeclarativeAdapter 引擎与 RulePack 同等
 * 安全校验（选择器限长、正则 isSafeRegex、路径只许站内相对路径，
 * base/referer 同域纪律在 DeclarativeAdapter 内兜底）。
 *
 * 本地规则源存 filesDir/local_rules.json，SourceRegistry 构建时并入
 * （adapter="rule"），与内置/热更新规则同管线；不进规则包、不联网
 * 分发。导出/导入为单源 JSON 文本（剪贴板分享）。
 *
 * 阅读（Legado）书源转换（见 LegadoImport）复用本草稿落本地规则源：
 * 五格字段之外另有可选扩展字段（分类、搜索独立列表、详情字段、选集
 * 标签/链接/id、播放正则/JSONPath/选择器、成人分组标记等），编辑器
 * 五格不展示但保存/导出/导入全程保留；选择器扩展字段可多行，每行
 * 一条回退规格（与声明式规则字段链同序）。路径占位除 {id}/{page}/
 * {kw} 外支持 {ep}（选集链接本身即播放页，Legado chapterUrl 形态）
 * 与 detailPath="{id}"（条目链接本身即详情页，Legado bookUrl 形态）。
 */
data class RuleDraft(
    val name: String = "",
    val base: String = "",
    // ② 列表
    val listPath: String = "/index.php/vod/type/id/1.html",
    val cardSelector: String = ".m-item",
    // ③ 字段
    val titleSelector: String = "attr:title",
    val coverSelector: String = "img@src",
    val idRegex: String = "id/(\\d+)",
    // ④ 详情
    val detailPath: String = "/index.php/vod/detail/id/{id}.html",
    val episodesSelector: String = "a[href*=/vod/play/id/]",
    // ⑤ 搜索/播放（搜索可空=该源无搜索）
    val searchPath: String = "/index.php/vod/search/wd/{kw}.html",
    val playPath: String = "/index.php/vod/player/id/{id}/nid/{p3}/sid/{p2}.html",
    // ---- 扩展字段（Legado 转换/高级规则；空=旧行为不变）----
    /** 成人分组标记：true=成人（manifest 备注带关键词供自动识别兜底），
     *  false=普通，null=未定（归保存时所在模式，旧行为）。 */
    val adultGroup: Boolean? = null,
    /** 同域名多源区分盐（同站多个书源不互相覆盖）；空=旧 id 口径。 */
    val idSalt: String = "",
    val subtitleSelector: String = "",
    /** 条目 id 选择器（多行回退，如 JSON 列表的 $.id）；空=链接+idRegex。 */
    val idSelector: String = "",
    /** 分类表：每行「名称\t路径[\t分页路径]」，路径可含 {page}。 */
    val categoriesText: String = "",
    // 搜索结果列表与发现列表不同构时填（空=复用列表配置）
    val searchCardSelector: String = "",
    val searchTitleSelector: String = "",
    val searchCoverSelector: String = "",
    val searchSubtitleSelector: String = "",
    val searchIdSelector: String = "",
    val searchIdRegex: String = "",
    // 详情字段（空=通用兜底链）
    val detailTitleSelector: String = "",
    val detailCoverSelector: String = "",
    val detailDescSelector: String = "",
    // 选集字段（空=标签 text、链接取元素 href、MacCMS id 正则）
    val episodeLabelSelector: String = "",
    val episodeHrefSelector: String = "",
    val episodeIdSelector: String = "",
    val episodeIdRegex: String = "",
    // 播放提取（空=player_aaaa + 页面直链提取旧行为）
    val playRegex: String = "",
    val playJsonPath: String = "",
    val playSelector: String = "",
    /** 站点 Cookie（如年龄确认；只发同域，DeclarativeAdapter 纪律）。 */
    val cookieText: String = "",
) {
    /** 校验，返回错误文案；null=通过。 */
    fun validate(): String? {
        if (name.isBlank()) return "请填站名"
        val b = CustomSources.normalizeBase(base)
            ?: return "域名无效，请输入 https://example.com 形式"
        if (b.length > 512) return "域名过长"
        // 站内路径，或条目/选集链接本身作路径（{id}/{ep} 开头）；
        // 绝对 URL 一律拒（防规则把请求带到任意 host，P1-13 同纪律）
        fun pathOk(p: String) = p.length <= 2048 &&
            (p.startsWith("/") || p.startsWith("{id}") || p.startsWith("{ep}"))
        for ((label, path) in listOf(
            "列表路径" to listPath, "详情路径" to detailPath,
            "播放路径" to playPath)) {
            if (!pathOk(path)) {
                return "$label 须以 /、{id} 或 {ep} 开头且不超 2048 字"
            }
        }
        if (searchPath.isNotBlank() && !pathOk(searchPath)) {
            return "搜索路径须以 / 开头（可留空表示无搜索）"
        }
        if ("{id}" !in detailPath) return "详情路径须含 {id} 占位"
        for ((label, sel) in listOf(
            "卡片选择器" to cardSelector, "选集选择器" to episodesSelector)) {
            if (sel.isBlank() || sel.length > 256) return "$label 为空或过长（上限 256）"
        }
        // 字段选择器可多行回退，逐行限长（声明式 pick 同上限）
        for ((label, sel) in listOf(
            "标题选择器" to titleSelector, "封面选择器" to coverSelector,
            "副标题选择器" to subtitleSelector, "条目 id 选择器" to idSelector,
            "搜索卡片选择器" to searchCardSelector,
            "搜索标题选择器" to searchTitleSelector,
            "搜索封面选择器" to searchCoverSelector,
            "搜索副标题选择器" to searchSubtitleSelector,
            "搜索 id 选择器" to searchIdSelector,
            "详情标题选择器" to detailTitleSelector,
            "详情封面选择器" to detailCoverSelector,
            "详情简介选择器" to detailDescSelector,
            "选集标签选择器" to episodeLabelSelector,
            "选集链接选择器" to episodeHrefSelector,
            "选集 id 选择器" to episodeIdSelector,
            "播放选择器" to playSelector, "播放 JSONPath" to playJsonPath)) {
            if (sel.lines().any { it.trim().length > 512 }) {
                return "$label 单行过长（上限 512）"
            }
        }
        if (titleSelector.isBlank() || coverSelector.isBlank()) {
            return "标题/封面选择器为空"
        }
        if (searchCardSelector.isNotBlank() && searchCardSelector.length > 256) {
            return "搜索卡片选择器过长（上限 256）"
        }
        for ((label, re) in listOf(
            "条目 id 正则" to idRegex, "搜索 id 正则" to searchIdRegex,
            "选集 id 正则" to episodeIdRegex, "播放正则" to playRegex)) {
            if (re.isNotBlank() && !DeclarativeAdapter.isSafeRegex(re)) {
                return "$label 不合规（限长/复杂度，见规则安全纪律）"
            }
        }
        val cats = categoriesText.lines().filter { it.isNotBlank() }
        if (cats.size > 64) return "分类过多（上限 64）"
        for (line in cats) {
            val parts = line.split("\t")
            if (parts.size < 2 || parts[0].isBlank() || !pathOk(parts[1].trim()) ||
                (parts.size > 2 && parts[2].isNotBlank() && !pathOk(parts[2].trim()))) {
                return "分类表格式错误（每行：名称\\t路径[\\t分页路径]，路径须站内）"
            }
        }
        if (cookieText.length > 512 || cookieText.any { it == '\r' || it == '\n' }) {
            return "Cookie 过长或含换行"
        }
        if (idSalt.length > 128) return "源区分标记过长"
        return null
    }

    fun sourceId(): String {
        val key = (CustomSources.normalizeBase(base) ?: base) +
            if (idSalt.isBlank()) "" else "\n$idSalt"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(16)
        return "localrule-$digest"
    }

    fun manifest(): SourceManifest = SourceManifest(
        id = sourceId(), name = name.trim().take(40), type = "localrule",
        baseUrls = listOf(CustomSources.normalizeBase(base) ?: base.trim()),
        // 成人标记写进备注：分组修正缺失时 autoDetectAdult 仍能识别，
        // fail-closed 不把成人源放进普通模式（手动修正仍优先）
        note = if (adultGroup == true) "规则编辑器自建 · 成人" else "规则编辑器自建",
        adapter = "rule")

    /** 多行回退规格 -> 规则字段链（去空去重，兜底链追加在后）。 */
    private fun specs(field: String, defaults: List<String> = emptyList()):
        JsonArray {
        val lines = field.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return buildJsonArray {
            (lines + defaults).distinct().forEach { add(JsonPrimitive(it)) }
        }
    }

    private fun hasSpecs(field: String): Boolean =
        field.lines().any { it.isNotBlank() }

    /** 生成声明式规则 JSON（形态与 assets/rules/星.json 一致）。 */
    fun toRule(): JsonObject {
        val b = CustomSources.normalizeBase(base) ?: base.trim()
        // 列表路径含 {page} 时拆 pagedPath，首页路径以 page=1 代入
        val paged = listPath.takeIf { "{page}" in it }
        return buildJsonObject {
            put("base", b)
            put("referer", "$b/")
            if (cookieText.isNotBlank()) put("cookie", cookieText.trim())
            val cats = categoriesText.lines().filter { it.isNotBlank() }
            if (cats.isNotEmpty()) put("categories", buildJsonArray {
                cats.forEachIndexed { i, line ->
                    val parts = line.split("\t")
                    val path = parts[1].trim()
                    val pagedPath = parts.getOrNull(2)?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?: path.takeIf { "{page}" in it }
                    add(buildJsonObject {
                        put("id", "c$i")
                        put("name", parts[0].trim().take(60))
                        put("path", path.replace("{page}", "1"))
                        pagedPath?.let { put("pagedPath", it) }
                    })
                }
            })
            put("list", buildJsonObject {
                put("path", listPath.replace("{page}", "1"))
                paged?.let { put("pagedPath", it) }
                put("card", cardSelector.trim())
                if (idRegex.isNotBlank()) put("idRegex", idRegex.trim())
                if (hasSpecs(idSelector)) put("id", specs(idSelector))
                put("title", specs(titleSelector, listOf("img@alt")))
                put("cover", specs(coverSelector,
                    listOf("img@data-src", "img@data-original")))
                if (hasSpecs(subtitleSelector)) {
                    put("subtitle", specs(subtitleSelector))
                }
            })
            if (searchPath.isNotBlank()) put("search", buildJsonObject {
                put("path", searchPath.trim().replace("{page}", "1"))
                if ("{page}" in searchPath) put("pagedPath", searchPath.trim())
                if (searchCardSelector.isNotBlank()) put("list", buildJsonObject {
                    put("card", searchCardSelector.trim())
                    // 搜索 id 由选择器直给时不再套发现列表的链接正则
                    val re = searchIdRegex.ifBlank {
                        if (hasSpecs(searchIdSelector)) "" else idRegex
                    }
                    if (re.isNotBlank()) put("idRegex", re.trim())
                    if (hasSpecs(searchIdSelector)) {
                        put("id", specs(searchIdSelector))
                    }
                    put("title", specs(
                        searchTitleSelector.ifBlank { titleSelector },
                        listOf("img@alt")))
                    put("cover", specs(
                        searchCoverSelector.ifBlank { coverSelector },
                        listOf("img@data-src", "img@data-original")))
                    if (hasSpecs(searchSubtitleSelector)) {
                        put("subtitle", specs(searchSubtitleSelector))
                    }
                })
            })
            put("detail", buildJsonObject {
                put("path", detailPath.trim())
                put("title", specs(detailTitleSelector,
                    listOf("h1", "title")))
                put("cover", specs(detailCoverSelector,
                    listOf("img@data-original", "img@src",
                        "meta[property=og:image]@content")))
                put("desc", specs(detailDescSelector,
                    listOf("meta[name=description]@content",
                        "meta[property=og:description]@content")))
                put("episodes", buildJsonObject {
                    put("selector", episodesSelector.trim())
                    put("idRegex", episodeIdRegex.ifBlank {
                        "/play/id/(\\d+)/sid/(\\d+)/nid/(\\d+)\\.html"
                    }.trim())
                    put("label", specs(episodeLabelSelector, listOf("text")))
                    if (hasSpecs(episodeHrefSelector)) {
                        put("href", specs(episodeHrefSelector))
                    }
                    if (hasSpecs(episodeIdSelector)) {
                        put("id", specs(episodeIdSelector))
                    }
                })
            })
            put("play", buildJsonObject {
                put("path", playPath.trim())
                put("jsonFrom", "player_aaaa")
                put("urlFields", buildJsonArray {
                    add(JsonPrimitive("url"))
                    add(JsonPrimitive("link"))
                })
                if (playRegex.isNotBlank()) put("playRegex", playRegex.trim())
                if (hasSpecs(playJsonPath)) put("jsonPath", specs(playJsonPath))
                if (hasSpecs(playSelector)) put("selector", specs(playSelector))
            })
        }
    }

    /** 编辑器内即时试解析：真实拉列表，返回前几条标题供预览。 */
    suspend fun trial(): List<Item> {
        validate()?.let { throw IllegalArgumentException(it) }
        val adapter = DeclarativeAdapter(manifest(), toRule())
        return adapter.list(ListQuery(page = 1)).items.take(6)
    }

    /** 导出文本（单源 JSON，可分享/备份）。 */
    fun exportText(): String = buildJsonObject {
        put("yueyingLocalRule", 1)
        put("name", name.trim())
        put("base", CustomSources.normalizeBase(base) ?: base.trim())
        adultGroup?.let { put("adultGroup", it) }
        put("draft", buildJsonObject {
            put("listPath", listPath); put("cardSelector", cardSelector)
            put("titleSelector", titleSelector); put("coverSelector", coverSelector)
            put("idRegex", idRegex); put("detailPath", detailPath)
            put("episodesSelector", episodesSelector)
            put("searchPath", searchPath); put("playPath", playPath)
            put("idSalt", idSalt)
            put("subtitleSelector", subtitleSelector)
            put("idSelector", idSelector)
            put("categoriesText", categoriesText)
            put("searchCardSelector", searchCardSelector)
            put("searchTitleSelector", searchTitleSelector)
            put("searchCoverSelector", searchCoverSelector)
            put("searchSubtitleSelector", searchSubtitleSelector)
            put("searchIdSelector", searchIdSelector)
            put("searchIdRegex", searchIdRegex)
            put("detailTitleSelector", detailTitleSelector)
            put("detailCoverSelector", detailCoverSelector)
            put("detailDescSelector", detailDescSelector)
            put("episodeLabelSelector", episodeLabelSelector)
            put("episodeHrefSelector", episodeHrefSelector)
            put("episodeIdSelector", episodeIdSelector)
            put("episodeIdRegex", episodeIdRegex)
            put("playRegex", playRegex)
            put("playJsonPath", playJsonPath)
            put("playSelector", playSelector)
            put("cookieText", cookieText)
        })
    }.toString()

    companion object {
        fun importText(text: String): RuleDraft {
            val root = runCatching { Json.parseToJsonElement(text).jsonObject }
                .getOrElse { throw IllegalArgumentException("不是有效的规则 JSON") }
            if (root["yueyingLocalRule"]?.jsonPrimitive?.contentOrNull != "1") {
                throw IllegalArgumentException("不是悦影本地规则导出文本")
            }
            val d = root["draft"]?.jsonObject
                ?: throw IllegalArgumentException("规则缺少 draft")
            fun s(k: String, def: String) =
                d[k]?.jsonPrimitive?.contentOrNull ?: def
            val def = RuleDraft()
            val draft = RuleDraft(
                name = root["name"]?.jsonPrimitive?.contentOrNull ?: "",
                base = root["base"]?.jsonPrimitive?.contentOrNull ?: "",
                listPath = s("listPath", def.listPath),
                cardSelector = s("cardSelector", def.cardSelector),
                titleSelector = s("titleSelector", def.titleSelector),
                coverSelector = s("coverSelector", def.coverSelector),
                idRegex = s("idRegex", def.idRegex),
                detailPath = s("detailPath", def.detailPath),
                episodesSelector = s("episodesSelector", def.episodesSelector),
                searchPath = s("searchPath", def.searchPath),
                playPath = s("playPath", def.playPath),
                // 扩展字段缺失（旧导出）一律回默认值，行为不变
                adultGroup = when (
                    root["adultGroup"]?.jsonPrimitive?.contentOrNull) {
                    "true" -> true
                    "false" -> false
                    else -> null
                },
                idSalt = s("idSalt", ""),
                subtitleSelector = s("subtitleSelector", ""),
                idSelector = s("idSelector", ""),
                categoriesText = s("categoriesText", ""),
                searchCardSelector = s("searchCardSelector", ""),
                searchTitleSelector = s("searchTitleSelector", ""),
                searchCoverSelector = s("searchCoverSelector", ""),
                searchSubtitleSelector = s("searchSubtitleSelector", ""),
                searchIdSelector = s("searchIdSelector", ""),
                searchIdRegex = s("searchIdRegex", ""),
                detailTitleSelector = s("detailTitleSelector", ""),
                detailCoverSelector = s("detailCoverSelector", ""),
                detailDescSelector = s("detailDescSelector", ""),
                episodeLabelSelector = s("episodeLabelSelector", ""),
                episodeHrefSelector = s("episodeHrefSelector", ""),
                episodeIdSelector = s("episodeIdSelector", ""),
                episodeIdRegex = s("episodeIdRegex", ""),
                playRegex = s("playRegex", ""),
                playJsonPath = s("playJsonPath", ""),
                playSelector = s("playSelector", ""),
                cookieText = s("cookieText", ""),
            )
            draft.validate()?.let { throw IllegalArgumentException(it) }
            return draft
        }
    }
}

/** 本地规则源持久化：manifest+规则同存一文件，原子写，逐条容错。 */
object LocalRules {
    private const val FILE = "local_rules.json"
    private val lock = Any()

    data class Entry(val manifest: SourceManifest, val rule: JsonObject,
                     val draft: RuleDraft)

    /** 主文件损坏/超大回退 .bak 上一版（write 覆盖前轮转），不整表丢规则。 */
    fun load(context: Context): List<Entry> =
        parseFile(File(context.filesDir, FILE))
            ?: parseFile(File(context.filesDir, "$FILE.bak"))
            ?: emptyList()

    private fun parseFile(f: File): List<Entry>? = runCatching {
        // 上限 8MB：书源订阅可装数百本地规则源，2MB 会整表读不出
        if (!f.exists() || f.length() > 8 * 1024 * 1024) return null
        Json.parseToJsonElement(f.readText()).jsonArray.mapNotNull { el ->
            runCatching {
                val draft = RuleDraft.importText(el.toString())
                Entry(draft.manifest(), draft.toRule(), draft)
            }.getOrNull()
        }.distinctBy { it.manifest.id }
    }.getOrNull()

    /** 保存（同域名覆盖更新），返回条目。 */
    fun save(context: Context, draft: RuleDraft): Entry {
        draft.validate()?.let { throw IllegalArgumentException(it) }
        val entry = Entry(draft.manifest(), draft.toRule(), draft)
        synchronized(lock) {
            val kept = load(context).filterNot { it.manifest.id == entry.manifest.id }
            write(context, kept + entry)
        }
        return entry
    }

    fun remove(context: Context, id: String) {
        synchronized(lock) {
            write(context, load(context).filterNot { it.manifest.id == id })
        }
    }

    /** 批量保存（书源订阅整批落盘）：一次读改写，避免逐源 save 的
     *  O(n²) 文件重写；同 id 以后者为准。任一草稿校验失败整批不写。 */
    fun saveAll(context: Context, drafts: List<RuleDraft>): List<Entry> {
        drafts.forEach { d ->
            d.validate()?.let { throw IllegalArgumentException(it) }
        }
        val entries = drafts.map { Entry(it.manifest(), it.toRule(), it) }
            .distinctBy { it.manifest.id }
        synchronized(lock) {
            val ids = entries.map { it.manifest.id }.toSet()
            write(context,
                load(context).filterNot { it.manifest.id in ids } + entries)
        }
        return entries
    }

    /** 整表快照（订阅整批替换前留 previous）：把当前 local_rules.json
     *  原样复制到 filesDir/[name]；当前无文件时写空数组快照，
     *  回滚即清空到订阅前状态。返回是否成功。 */
    fun snapshotTo(context: Context, name: String): Boolean =
        synchronized(lock) {
            runCatching {
                val src = File(context.filesDir, FILE)
                val dst = File(context.filesDir, name)
                if (src.exists() && parseFile(src) != null) {
                    src.copyTo(dst, overwrite = true)
                } else {
                    dst.writeText("[]")
                }
                true
            }.getOrDefault(false)
        }

    /** 从 [snapshotTo] 的快照整表恢复；快照损坏/不存在返回 false
     *  且不动当前文件。恢复后条目数由调用方 load 核对。 */
    fun restoreFrom(context: Context, name: String): Boolean =
        synchronized(lock) {
            val snap = File(context.filesDir, name)
            val entries = parseFile(snap) ?: return false
            runCatching { write(context, entries); true }
                .getOrDefault(false)
        }

    private fun write(context: Context, entries: List<Entry>) {
        val arr = buildJsonArray {
            entries.forEach { e ->
                add(Json.parseToJsonElement(e.draft.exportText()))
            }
        }
        val f = File(context.filesDir, FILE)
        if (parseFile(f) != null) runCatching {
            f.copyTo(File(context.filesDir, "$FILE.bak"), overwrite = true)
        }
        val tmp = File(context.filesDir,
            "$FILE.tmp-" + java.util.UUID.randomUUID())
        try {
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(f)) { f.writeText(arr.toString()); tmp.delete() }
        } catch (e: Exception) {
            tmp.delete()
            throw IllegalStateException("保存本地规则失败：${e.message}", e)
        }
    }
}
