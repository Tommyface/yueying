package com.yueying.player.data.source

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID

/**
 * m3u / txt 播放列表导入源（用户文件，如 14MB / 5.5 万集短剧列表）。
 *
 * 流式解析 + 落盘索引，不全量载入内存：
 *  - 导入时逐行读入，集数记录直接写 episodes.tsv；内存只留剧目元数据表
 *    （本文件约 1758 部）与滚动哈希，原始文件不整份读入、不复制留存。
 *  - filesDir/playlists/<id>/ 下三份索引：meta.tsv / dramas.tsv / episodes.tsv。
 *  - 运行时首次使用时流式扫描 episodes.tsv 建「剧 key -> 行偏移」索引
 *    （5.5 万个 Long，约 0.5MB），详情按偏移随机读该剧集数，不扫全表。
 *  - 列表/搜索只用剧目表（千级）分页；取流为列表内直链 m3u8 原样下发。
 *
 * 聚合键：分组 + 剧名（剥「- 第N集」后缀）+ 封面；URL 形如
 * /api/drama/hls/<剧id>/<集>/ 时优先用剧 id，同名不同剧不误合并
 * （实测同名 9 组靠封面/剧 id 区分）。
 * 导入源默认归成人模式（manifest note 带「成人」走自动识别，
 * UI 导入时再写手动分组修正兜底）。
 */
object PlaylistImport {
    private const val DIR = "playlists"
    private const val MAX_ENTRIES = 500_000
    private const val MAX_LINE = 8192

    data class Imported(val manifest: SourceManifest, val dramas: Int, val episodes: Int)

    private fun root(context: Context) = File(context.filesDir, DIR)

    /** 已导入列表源（只读 meta，启动不解析大索引）。 */
    fun load(context: Context): List<PlaylistAdapter> {
        val dir = root(context)
        // 清理导入中断遗留的 .tmp-*/.old-*（超过一天，防误删在途导入）：
        // 旧逻辑只忽略不清理，每次崩溃/被杀都永久占一份索引空间
        runCatching {
            val cutoff = System.currentTimeMillis() - 24 * 60 * 60_000L
            dir.listFiles { f -> f.isDirectory &&
                (f.name.startsWith(".tmp-") || f.name.startsWith(".old-")) }
                ?.filter { it.lastModified() < cutoff }
                ?.forEach { it.deleteRecursively() }
        }
        // 只认 playlist- 前缀目录：crafted 目录不能冒充内置源 id，
        // 且 remove() 只删 playlist-，非前缀目录删不掉会成砖
        val subs = dir.listFiles { f ->
            f.isDirectory && f.name.startsWith("playlist-")
        } ?: return emptyList()
        return subs.mapNotNull { sub ->
            runCatching {
                // 只读首行（meta 本就一行）：坏文件超大也不整读入内存
                val meta = File(sub, "meta.tsv").bufferedReader(Charsets.UTF_8)
                    .use { it.readLine() }?.split('\t')?.map { unesc(it) }
                    ?: return@runCatching null
                if (!File(sub, "dramas.tsv").exists() ||
                    !File(sub, "episodes.tsv").exists()) return@runCatching null
                val name = meta.getOrNull(0)?.takeIf { it.isNotBlank() } ?: sub.name
                val dramas = meta.getOrNull(1)?.toIntOrNull() ?: 0
                val episodes = meta.getOrNull(2)?.toIntOrNull() ?: 0
                val origin = meta.getOrNull(3)?.takeIf { it.isNotBlank() }
                    ?: "local://playlist"
                PlaylistAdapter(
                    SourceManifest(
                        id = sub.name, name = name, type = "playlist",
                        baseUrls = listOf(origin),
                        note = "本地导入播放列表 · 成人 · ${dramas}部/${episodes}集", adapter = "code:playlist",
                    ), sub)
            }.getOrNull()
        }.sortedBy { it.manifest.name }
    }

    fun remove(context: Context, id: String) {
        // id 须为 playlist-<16 位 hex> 且解析后仍在 playlists 根内：
        // 旧逻辑只查前缀，"playlist-../../x" 可越界递归删任意目录
        if (!Regex("playlist-[0-9a-f]{16}").matches(id)) return
        val rootDir = root(context)
        val target = File(rootDir, id)
        if (target.canonicalFile.parentFile != rootDir.canonicalFile) return
        target.deleteRecursively()
    }

    /**
     * 从系统文件选择器 Uri 流式导入。返回新源；无可识别条目抛
     * IllegalArgumentException（消息可直接展示）。同内容重复导入覆盖旧索引。
     */
    suspend fun import(context: Context, uri: Uri): Imported = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(context, uri)
        val name = displayName.substringBeforeLast('.').trim()
            .take(40).ifEmpty { "导入短剧" }
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("无法打开所选文件")
        input.use { parseAndIndex(context, it, name) }
    }

    private suspend fun parseAndIndex(
        context: Context, input: InputStream, name: String,
    ): Imported {
        val root = root(context).apply { mkdirs() }
        val tmp = File(root, ".tmp-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val dramas = LinkedHashMap<String, DramaMeta>()
            val digest = MessageDigest.getInstance("SHA-256")
            var episodes = 0
            var firstOrigin = ""
            var group = ""
            var pending: PendingEntry? = null

            File(tmp, "episodes.tsv").bufferedWriter(Charsets.UTF_8).use { epOut ->
                fun emit(title: String, cover: String, grp: String, url: String) {
                    if (episodes >= MAX_ENTRIES) return
                    val (base, epNo) = splitEpisode(title)
                    if (base.isBlank()) return
                    val key = dramaKey(grp, base, cover, url)
                    val meta = dramas.getOrPut(key) {
                        DramaMeta(key, base, cover, grp.ifBlank { "全部" }, 0)
                    }
                    if (meta.cover.isBlank() && cover.isNotBlank()) meta.cover = cover
                    if (meta.urlId.isBlank()) meta.urlId = dramaIdInUrl(url) ?: ""
                    meta.epCount++
                    episodes++
                    if (firstOrigin.isBlank()) firstOrigin = originOf(url)
                    digest.update(url.toByteArray(Charsets.UTF_8))
                    epOut.write(esc(key)); epOut.write('\t'.code)
                    epOut.write(epNo.toString()); epOut.write('\t'.code)
                    epOut.write(esc(title)); epOut.write('\t'.code)
                    epOut.write(esc(url)); epOut.newLine()
                }

                BufferedReader(InputStreamReader(input, Charsets.UTF_8), 64 * 1024)
                    .use { reader ->
                        var lines = 0
                        while (true) {
                            val raw = reader.readLine() ?: break
                            if (++lines % 4096 == 0) currentCoroutineContext().ensureActive()
                            val line = raw.trim().trim('\uFEFF')
                            if (line.isEmpty() || line.length > MAX_LINE) continue
                            when {
                                line.startsWith("#EXTINF", ignoreCase = true) ->
                                    pending = parseExtInf(line)
                                line.startsWith("#") -> Unit // #EXTM3U 等指令行
                                isHttpUrl(line) -> {
                                    val p = pending
                                    if (p != null) emit(p.title, p.cover, p.group, line)
                                    else emit(line.substringAfterLast('/'), "", group, line)
                                    pending = null
                                }
                                line.endsWith(",#genre#", ignoreCase = true) ->
                                    group = line.substringBeforeLast(",#genre#").trim()
                                else -> { // txt: 标题,url（标题可含逗号，以 ,http 切分）
                                    val idx = line.indexOf(",http")
                                    if (idx > 0) {
                                        val url = line.substring(idx + 1).trim()
                                        if (isHttpUrl(url)) {
                                            emit(line.substring(0, idx).trim(), "", group, url)
                                        }
                                    }
                                }
                            }
                        }
                    }
            }
            if (episodes == 0 || dramas.isEmpty()) {
                throw IllegalArgumentException("未识别到播放条目，请选择 m3u/txt 播放列表文件")
            }
            File(tmp, "dramas.tsv").bufferedWriter(Charsets.UTF_8).use { out ->
                dramas.values.forEach { d ->
                    out.write(esc(d.key)); out.write('\t'.code)
                    out.write(esc(d.title)); out.write('\t'.code)
                    out.write(esc(d.cover)); out.write('\t'.code)
                    out.write(esc(d.group)); out.write('\t'.code)
                    out.write(d.epCount.toString()); out.write('\t'.code)
                    out.write(esc(d.urlId)); out.newLine()
                }
            }
            val id = "playlist-" + digest.digest()
                .joinToString("") { "%02x".format(it) }.take(16)
            File(tmp, "meta.tsv").writeText(
                listOf(name, dramas.size.toString(), episodes.toString(), firstOrigin)
                    .joinToString("\t") { esc(it) } + "\n", Charsets.UTF_8)
            val dest = File(root, id)
            // 同内容重导入：旧索引先改名 .old 再换新，进程在两步之间被杀
            // 也只留 .old 残留（load 时清理），不出现 dest 已删、新索引
            // 未就位的空窗把已导入库整份丢掉（旧逻辑先 deleteRecursively）
            val old = File(root, ".old-" + UUID.randomUUID())
            val hadOld = dest.exists() && dest.renameTo(old)
            if (!tmp.renameTo(dest)) {
                tmp.copyRecursively(dest, overwrite = true)
                tmp.deleteRecursively()
            }
            if (hadOld) old.deleteRecursively()
            val manifest = SourceManifest(
                id = id, name = name, type = "playlist",
                baseUrls = listOf(firstOrigin.ifBlank { "local://playlist" }),
                note = "本地导入播放列表 · 成人 · ${dramas.size}部/${episodes}集",
            )
            return Imported(manifest, dramas.size, episodes)
        } catch (e: Throwable) {
            tmp.deleteRecursively()
            throw e
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx)?.let { return it }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "导入短剧"
    }

    // ---------- 解析工具（internal 供自测/复用） ----------

    internal class DramaMeta(
        val key: String, val title: String, var cover: String,
        val group: String, var epCount: Int, var urlId: String = "",
    )

    private data class PendingEntry(val title: String, val cover: String, val group: String)

    private fun isHttpUrl(s: String): Boolean =
        (s.startsWith("http://") || s.startsWith("https://")) && !s.contains(' ')

    internal fun originOf(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return ""
        val pathStart = url.indexOf('/', schemeEnd + 3)
        return if (pathStart < 0) url else url.substring(0, pathStart)
    }

    /** #EXTINF:-1 tvg-logo=".." group-title="..",标题（标题可含逗号，取引号外首个逗号后）。 */
    private fun parseExtInf(line: String): PendingEntry {
        fun attr(name: String): String =
            Regex("""$name\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.get(1)?.trim() ?: ""
        var inQuotes = false
        var titleStart = -1
        for (i in line.indices) {
            when (line[i]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) { titleStart = i + 1; break }
            }
        }
        val title = if (titleStart >= 0) line.substring(titleStart).trim() else ""
        return PendingEntry(title, attr("tvg-logo"), attr("group-title"))
    }

    private val EP_SUFFIX = Regex(
        """^(.*?)[\s\-—_·]+(?:第\s*)?(\d{1,4})\s*(?:集|话|期)?\s*$""")
    private val EP_SUFFIX_CN = Regex("""^(.*?)\s*第\s*(\d{1,4})\s*(?:集|话|期)\s*$""")
    private val EP_SUFFIX_EP = Regex("""^(.*?)[\s\-—_]+EP\s*(\d{1,4})\s*$""",
        RegexOption.IGNORE_CASE)

    /** 「剧名 - 1」「剧名 - 第1集」「剧名 第1集」-> (剧名, 集号)；无集号后缀 -> (原题, -1)。 */
    private fun splitEpisode(title: String): Pair<String, Int> {
        val t = title.trim()
        for (re in listOf(EP_SUFFIX_CN, EP_SUFFIX_EP, EP_SUFFIX)) {
            val m = re.matchEntire(t) ?: continue
            val base = m.groupValues[1].trim().trim('-', '—', '_', '·', ' ')
            val no = m.groupValues[2].toIntOrNull() ?: continue
            if (base.isNotBlank()) return base to no
        }
        return t to -1
    }

    private val DRAMA_ID_IN_URL = Regex("""/(?:api/drama/hls|hls|drama)/([A-Za-z0-9_-]{8,})/\d+/""")

    /** URL 中的同库剧 id（/api/drama/hls/<id>/<集>/），合并源与黄豆对齐用。 */
    internal fun dramaIdInUrl(url: String): String? =
        DRAMA_ID_IN_URL.find(url)?.groupValues?.get(1)

    private fun dramaKey(group: String, base: String, cover: String, url: String): String {
        val urlId = dramaIdInUrl(url)
        val raw = if (urlId != null) "id|$urlId" else "$group|$base|$cover"
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(24)
    }

    internal fun esc(s: String): String = s
        .replace("\\", "\\\\").replace("\t", "\\t")
        .replace("\n", "\\n").replace("\r", "\\r")

    internal fun unesc(s: String): String {
        if ('\\' !in s) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> { sb.append('\t'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    else -> { sb.append(c); i++ }
                }
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }
}

/**
 * 导入列表适配器：剧目表 + 集数偏移索引懒加载（流式扫描建索引，
 * 不把 5.5 万集全载入内存）；详情按偏移随机读，取流直链。
 */
class PlaylistAdapter(
    override val manifest: SourceManifest,
    private val dir: File,
) : SourceAdapter {
    override val searchLocalOnly = true // 本地索引标题匹配
    override val callBudgetMs = 30_000L // 首次建偏移索引扫大文件

    data class Drama(
        val key: String, val title: String, val cover: String,
        val group: String, val epCount: Int, val urlId: String = "",
    )

    private data class EpRow(val epNo: Int, val title: String, val url: String)

    @Volatile private var dramasCache: List<Drama>? = null
    @Volatile private var offsetsCache: Map<String, LongArray>? = null
    @Volatile private var urlIdKeyCache: Map<String, String>? = null
    private val indexLock = Any()

    private fun dramas(): List<Drama> {
        dramasCache?.let { return it }
        synchronized(indexLock) {
            dramasCache?.let { return it }
            val list = mutableListOf<Drama>()
            File(dir, "dramas.tsv").bufferedReader(Charsets.UTF_8).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    val f = line.split('\t')
                    if (f.size < 5) continue
                    list += Drama(
                        PlaylistImport.unesc(f[0]), PlaylistImport.unesc(f[1]),
                        PlaylistImport.unesc(f[2]), PlaylistImport.unesc(f[3]),
                        f[4].toIntOrNull() ?: 0,
                        f.getOrNull(5)?.let { PlaylistImport.unesc(it) } ?: "")
                }
            }
            dramasCache = list
            return list
        }
    }

    /** 流式扫描 episodes.tsv 建偏移索引：只记每行起始字节偏移，不留集数内容。 */
    private fun offsets(): Map<String, LongArray> {
        offsetsCache?.let { return it }
        synchronized(indexLock) {
            offsetsCache?.let { return it }
            val map = HashMap<String, MutableList<Long>>()
            val idMap = HashMap<String, String>()
            val idSeenKeys = HashSet<String>()
            RandomAccessFile(File(dir, "episodes.tsv"), "r").use { raf ->
                while (true) {
                    val offset = raf.filePointer
                    val line = raf.readLine() ?: break // ISO-8859-1 字节行，key 为 hex 不受影响
                    val tab = line.indexOf('\t')
                    if (tab <= 0) continue
                    val key = line.substring(0, tab)
                    map.getOrPut(key) { mutableListOf() } += offset
                    // 旧导入无 urlId 列：扫描时顺带从集数 URL 提取同库剧 id
                    if (idSeenKeys.add(key)) {
                        PlaylistImport.dramaIdInUrl(line)?.let { idMap.putIfAbsent(it, key) }
                    }
                }
            }
            val built = map.mapValues { (_, v) -> LongArray(v.size) { v[it] } }
            offsetsCache = built
            urlIdKeyCache = idMap
            return built
        }
    }

    private fun episodesOf(key: String): List<EpRow> {
        val offs = offsets()[key] ?: return emptyList()
        val rows = ArrayList<EpRow>(offs.size)
        RandomAccessFile(File(dir, "episodes.tsv"), "r").use { raf ->
            for (off in offs) {
                raf.seek(off)
                val bytes = raf.readLine() ?: continue
                // readLine 按 ISO-8859-1 还原字节，再按 UTF-8 解码
                val line = String(bytes.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
                val f = line.split('\t')
                if (f.size < 4) continue
                rows += EpRow(f[1].toIntOrNull() ?: -1,
                    PlaylistImport.unesc(f[2]), PlaylistImport.unesc(f[3]))
            }
        }
        return rows.distinctBy { it.epNo to it.url }
            .sortedWith(compareBy({ if (it.epNo < 0) Int.MAX_VALUE else it.epNo }, { it.title }))
    }

    private fun Drama.toItem(): Item = Item(
        ref = ItemRef(manifest.id, key),
        title = title,
        coverUrl = cover.takeIf { it.isNotBlank() },
        subtitle = "共${epCount}集" + if (group.isNotBlank() && group != "全部") " · $group" else "",
    )

    private fun pageOf(all: List<Drama>, page: Int): Page<Item> {
        val p = page.coerceAtLeast(1)
        val from = (p - 1) * PAGE_SIZE
        if (from >= all.size) return Page(emptyList(), hasMore = false)
        val slice = all.subList(from, minOf(from + PAGE_SIZE, all.size))
        return Page(slice.map { it.toItem() }.dedupedItems(),
            hasMore = from + PAGE_SIZE < all.size)
    }

    /** 全部剧目信息（合并源统一列表/搜索用）；urlId 缺失的旧导入触发一次扫描补齐。 */
    suspend fun dramaInfos(): List<Drama> = withContext(Dispatchers.IO) {
        val all = dramas()
        if (all.any { it.urlId.isBlank() }) {
            offsets() // 建偏移索引时顺带建 urlId->key
            val byKey = urlIdKeyCache?.entries?.associate { it.value to it.key } ?: emptyMap()
            all.map { if (it.urlId.isBlank()) it.copy(urlId = byKey[it.key] ?: "") else it }
        } else all
    }

    /** 按同库剧 id / 标题找剧（合并源详情补封面/集数、直链兜底定位）。 */
    suspend fun findDrama(urlId: String?, title: String?): Drama? {
        val all = dramaInfos()
        if (!urlId.isNullOrBlank()) all.firstOrNull { it.urlId == urlId }?.let { return it }
        if (!title.isNullOrBlank()) return all.firstOrNull { it.title == title }
        return null
    }

    /** 按集号取直链流（合并源兜底用，含预检与锁定/失效判定）。 */
    suspend fun resolveByEpNo(key: String, epNo: Int): List<Stream> {
        val rows = withContext(Dispatchers.IO) { episodesOf(key) }
        val idx = rows.indexOfFirst { it.epNo == epNo }
        if (idx < 0) throw SourceException(SourceError.NOT_FOUND, "导入列表中无第${epNo}集")
        return resolve(EpisodeRef(manifest.id, key, "playlist", idx.toString()))
    }

    override suspend fun categories(): List<Category> = withContext(Dispatchers.IO) {
        val groups = dramas().map { it.group }.distinct().filter { it.isNotBlank() }
        if (groups.size <= 1) emptyList()
        else groups.map { Category(it, it) }.dedupedCategories()
    }

    override suspend fun list(query: ListQuery): Page<Item> = withContext(Dispatchers.IO) {
        val all = dramas()
        val filtered = if (query.categoryId.isNullOrBlank()) all
            else all.filter { it.group == query.categoryId }
        pageOf(filtered, query.page)
    }

    override suspend fun search(query: SearchQuery): Page<Item> = withContext(Dispatchers.IO) {
        val kw = query.keyword.trim()
        if (kw.isEmpty()) return@withContext Page(emptyList(), hasMore = false)
        pageOf(dramas().filter { it.title.contains(kw, ignoreCase = true) }, query.page)
    }

    override suspend fun detail(ref: ItemRef): Detail = withContext(Dispatchers.IO) {
        val drama = dramas().firstOrNull { it.key == ref.rawId }
            ?: throw SourceException(SourceError.NOT_FOUND, "导入列表中无此剧（可能已重新导入）")
        val rows = episodesOf(drama.key)
        if (rows.isEmpty()) {
            throw SourceException(SourceError.EMPTY, "该剧在导入列表中无集数")
        }
        val episodes = rows.mapIndexed { i, row ->
            Episode(
                ref = EpisodeRef(manifest.id, drama.key, "playlist", i.toString()),
                name = if (row.epNo > 0) "第${row.epNo}集" else "正片",
                index = i,
            )
        }
        Detail(
            item = drama.toItem(),
            description = "本地导入播放列表 · ${drama.group} · 共${rows.size}集",
            lines = listOf(PlayLine("playlist", "导入直链", episodes)),
        )
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> =
        withContext(Dispatchers.IO) {
            val idx = episode.episodeId.toIntOrNull()
                ?: throw SourceException(SourceError.PARSE, "集数引用无效")
            val row = episodesOf(episode.itemId).getOrNull(idx)
                ?: throw SourceException(SourceError.NOT_FOUND, "导入列表中无此集")
            // Referer 透传到 Stream headers：播放器对 m3u8/KEY/分片统一带上
            // （防盗链直链需要；实测 xqjzvcvt.top 免费线路带与不带结果一致，
            // KEY/分片 CDN 也不拒该 Referer）。UA 由播放器统一 Chrome 移动版。
            val origin = PlaylistImport.originOf(row.url)
            val headers = if (origin.isBlank()) emptyMap()
                else mapOf("Referer" to "$origin/")
            // m3u8 直链先预检分类再进播放器（2026-12-27 实测该 m3u：
            // 200 的集 KEY/分片全通，失败全在 m3u8 层——403=该集未免费、
            // 404=该剧不在免费线路）。盲发直链只会进播放页黑屏+恢复预算
            // 重取同一地址，预检把结论提前到选集处明确提示。
            if (row.url.substringBefore('?').contains(".m3u8", ignoreCase = true)) {
                probePlaylist(row.url, headers)
            }
            listOf(Stream(url = row.url, headers = headers, quality = "直链"))
        }

    /**
     * m3u8 预检：Range 取首 2KB 判状态与 #EXTM3U 头。
     * 只否决确定性结论（401/403 锁定、404/410 不存在、200 非播放列表）；
     * 5xx/429/网络/超时不否决，交播放器实播判定，防预检栈差异误杀可播集。
     * 否决前用无 Range 的普通 GET 复核一次，防个别 CDN 只拒 Range 请求。
     */
    private suspend fun probePlaylist(url: String, headers: Map<String, String>) {
        val first = try {
            context.getOnce(url, headers + ("Range" to "bytes=0-2047"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceException) {
            val status = e.httpStatus
            if (status == null || status !in VETO_STATUSES) return
            // 复核：普通 GET 若能拿到播放列表，说明只是 Range 被拒，放行
            val confirm = try {
                context.getOnce(url, headers)
            } catch (c: CancellationException) {
                throw c
            } catch (c: SourceException) {
                val confirmStatus = c.httpStatus
                if (confirmStatus != null && confirmStatus in VETO_STATUSES) {
                    throw vetoException(confirmStatus, c)
                }
                throw vetoException(status, e)
            } catch (c: Exception) {
                throw vetoException(status, e)
            }
            if (isPlaylist(confirm.body)) return
            throw SourceException(SourceError.PARSE, "直链返回非播放列表，可能已失效或需登录")
        } catch (e: Exception) {
            return // 网络/超时等不否决
        }
        if (!isPlaylist(first.body)) {
            throw SourceException(SourceError.PARSE, "直链返回非播放列表，可能已失效或需登录")
        }
    }

    private fun isPlaylist(body: String): Boolean =
        body.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")

    private fun vetoException(status: Int, cause: Throwable): SourceException =
        if (status == 401 || status == 403) {
            SourceException(SourceError.LOGIN_REQUIRED,
                "该集未免费开放（HTTP $status）", cause, status)
        } else {
            SourceException(SourceError.NOT_FOUND,
                "直链已失效或免费线路无此内容（HTTP $status）", cause, status)
        }

    private companion object {
        const val PAGE_SIZE = 60
        /** 预检否决状态码：锁定/不存在是确定性结论，重试与换请求头都无用。 */
        val VETO_STATUSES = setOf(401, 403, 404, 410)
    }
}
