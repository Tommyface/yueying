package com.yueying.player.data.source

import com.yueying.player.domain.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * 花果（MacCMS）：/zywtype/27.html 列表、/zywview 详情、/zywplay 播放页。
 * 站点 X-CDN PoW：408 → /__xcdn/captcha/api/init → SHA-256 前导零 → verify 拿 Cookie。
 * 单 IP 限速严，页面请求间隔 1.2s。web 端疑似仅预览分片，简介中注明。
 */
class HuaguoAdapter(override val manifest: SourceManifest) : SourceAdapter {
    override val callBudgetMs = 30000L // PoW 求解+页面两段（P2-31）
    private val base = manifest.baseUrls.firstOrNull()?.trimEnd('/') ?: "https://www.zywest263.com"
    // P1-9：PoW Cookie 按源共享 + 1.2s 最小间隔限流，统一走注入的 context。
    // 注：旧代码 .followRedirects(false) 写在行注释之后从未生效（实际跟随重定向），
    // 保持行为不变用 POW 而非 POW_NO_REDIRECT；手动跟随逻辑保留作兜底。
    override val context: SourceContext = SourceContexts.forManifest(
        manifest, SourceContext.Profile.POW, minIntervalMs = 1_200)

    // 2026-12-27 实测（PoW 后）：导航只有「短剧」一个分类（/zywtype/27.html，
    // type 1-30 逐一扫过其余均为空），无多分类可接；但列表有分页
    // /zywtype/27-{page}.html（共 2959 页），原实现只给第 1 页，现补分页。
    override suspend fun categories(): List<Category> = listOf(Category("27", "短剧"))

    override suspend fun list(query: ListQuery): Page<Item> {
        val page = query.page.coerceAtLeast(1)
        val path = if (page <= 1) "/zywtype/27.html" else "/zywtype/27-$page.html"
        val html = fetch("$base$path", "$base/")
        val items = parseCards(html)
        return Page(items, hasMore = htmlHasNextPage(html, page, items.size >= 12))
    }

    override suspend fun search(query: SearchQuery): Page<Item> {
        val kw = query.keyword.trim()
        if (kw.isEmpty()) return Page(emptyList(), false)
        val html = fetch(
            "$base/search.html?searchtype=1&searchword=${URLEncoder.encode(kw, "UTF-8")}", "$base/")
        return Page(parseCards(html), hasMore = false)
    }

    override suspend fun detail(ref: ItemRef): Detail {
        val id = ref.rawId.trim()
        if (!id.matches(Regex("\\d{1,12}"))) throw SourceException(SourceError.CONFIG, "剧集 ID 无效")
        val url = "$base/zywview/$id.html"
        val html = fetch(url, "$base/")
        val doc = Jsoup.parse(html, base)
        val title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().split(Regex("[-_|]")).first().trim().ifBlank { "作品 $id" }
        val cover = doc.select("img").firstNotNullOfOrNull { img ->
            listOf("data-original", "data-src", "src").firstNotNullOfOrNull { attr ->
                img.attr(attr).takeIf { it.startsWith("http") }
            }
        }
        val seen = mutableSetOf<String>()
        val eps = doc.select("a[href]").mapNotNull { a ->
            val href = a.attr("abs:href")
            val m = PLAY_RE.find(href) ?: return@mapNotNull null
            if (m.groupValues[1] != id || !seen.add(href)) return@mapNotNull null
            val name = a.attr("title").ifBlank { a.text().trim() }
            if (name.isBlank() || name.contains("APP") || name.contains("下载")) return@mapNotNull null
            val nid = m.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            Triple(nid, name, "${m.groupValues[2]}-${m.groupValues[3]}")
        }.sortedBy { it.first }
        if (eps.isEmpty()) throw SourceException(SourceError.PARSE, "花果未取到分集")
        val episodes = eps.mapIndexed { i, (_, name, epId) ->
            Episode(EpisodeRef(manifest.id, id, "1", epId), name, i)
        }
        return Detail(Item(ref, title, cover),
            "提示：本站 web 端可能只提供预览分片，完整版需官方 APP。",
            listOf(PlayLine("1", "默认线路", episodes)))
    }

    override suspend fun resolve(episode: EpisodeRef): List<Stream> {
        val parts = episode.episodeId.split("-")
        if (parts.size != 2) throw SourceException(SourceError.CONFIG, "花果分集标识无效")
        var url = "$base/zywplay/${episode.itemId}-${parts[0]}-${parts[1]}.html"
        var html = fetch(url, url)
        var media = parsePlayMedia(html)
        var depth = 0
        while (media == null && depth < 3) {
            val iframe = IframeExtractor.iframeUrl(html, url)
                ?.takeIf { it.startsWith("http") } ?: break
            url = iframe
            html = fetch(url, url)
            media = parsePlayMedia(html)
            depth++
        }
        val stream = media ?: throw SourceException(SourceError.PARSE, "未解析到可播放地址，可能线路失效")
        return listOf(Stream(stream, mapOf("Referer" to url, "User-Agent" to UA)))
    }

    private fun parseCards(html: String): List<Item> {
        val doc = Jsoup.parse(html, base)
        val seen = mutableSetOf<String>()
        return doc.select("a[href]").mapNotNull { a ->
            val m = DETAIL_RE.find(a.attr("href")) ?: return@mapNotNull null
            val id = m.groupValues[1]
            if (!seen.add(id)) return@mapNotNull null
            val img = a.selectFirst("img")
            val title = a.attr("title").ifBlank { img?.attr("title") ?: "" }
                .ifBlank { img?.attr("alt") ?: "" }.ifBlank { a.text().trim() }
            if (title.isBlank() || title.length > 120) return@mapNotNull null
            val cover = listOf("data-original", "data-src", "src").firstNotNullOfOrNull { attr ->
                img?.attr(attr)?.takeIf { it.startsWith("http") }
            }
            Item(ItemRef(manifest.id, id), title, cover)
        }
    }

    private fun parsePlayMedia(html: String): String? {
        // P1-10：player_aaaa 提取器优先，m3u8/mp4 直链兜底（旧语义）
        val request = ExtractRequest(html = html)
        return PlayerAaaaExtractor.extract(request).firstOrNull()?.url
            ?: DirectMediaExtractor.extractAnyMedia(request).firstOrNull()?.url
    }

    // ---- HTTP + X-CDN PoW ----

    private data class Resp(val code: Int, val body: String, val location: String?)

    private suspend fun fetch(url: String, referer: String): String {
        context.throttle()
        var r = raw(url, referer, emptyMap())
        if (r.code == 408 || r.body.contains("Bot detection")) {
            if (!solveChallenge()) {
                throw SourceException(SourceError.BLOCKED, "花果人机验证未通过，请稍后重试")
            }
            context.throttle()
            r = raw(url, referer, emptyMap())
            if (r.code == 408 || r.body.contains("Bot detection")) {
                throw SourceException(SourceError.BLOCKED, "花果人机验证未通过，请稍后重试")
            }
        }
        if (r.code !in 200..399) throw SourceException(httpStatusError(r.code), "花果请求失败：${r.code}", httpStatus = r.code)
        return r.body
    }

    /** PoW 必须在 Default 线程算且可取消：此前在主线程跑，withTimeout 无法中断，整 App 卡死。 */
    private suspend fun solveChallenge(): Boolean {
        if (solveOnce()) return true
        delay(600)
        return solveOnce()
    }

    private suspend fun solveOnce(): Boolean {
        val init = raw("$base/__xcdn/captcha/api/init", "$base/", emptyMap())
        if (init.code != 200) return false
        val challenge = Regex(""""challenge"\s*:\s*"([^"]+)"""")
            .find(init.body)?.groupValues?.get(1) ?: return false
        val diff = Regex(""""difficulty"\s*:\s*"?(\d+)"?""")
            .find(init.body)?.groupValues?.get(1)?.toIntOrNull() ?: 4
        if (diff !in 1..6) return false // 难度过高直接失败，不烧 CPU
        val solved = withTimeoutOrNull(5_000) {
            withContext(Dispatchers.Default) {
                val md = MessageDigest.getInstance("SHA-256")
                val prefix = challenge.toByteArray(Charsets.UTF_8)
                var n = 0L
                while (n < (1L shl 24)) {
                    n++
                    if (n % 4096L == 0L) coroutineContext.ensureActive()
                    md.reset(); md.update(prefix)
                    val h = md.digest(n.toString().toByteArray(Charsets.UTF_8))
                    var ok = true
                    for (i in 0 until diff) {
                        val nibble = if (i % 2 == 0) (h[i / 2].toInt() ushr 4) and 0xF
                            else h[i / 2].toInt() and 0xF
                        if (nibble != 0) { ok = false; break }
                    }
                    if (ok) return@withContext n to h.joinToString("") { "%02x".format(it) }
                }
                null
            }
        } ?: return false
        val (nonce, hash) = solved
        val verify = raw("$base/__xcdn/captcha/api/verify", "$base/", mapOf(
            "X-CDN-VERIFY-NONCE" to nonce.toString(), "X-CDN-VERIFY-RESULT" to hash))
        return verify.code in 200..399
    }

    private suspend fun raw(url: String, referer: String, extra: Map<String, String>): Resp =
        withContext(Dispatchers.IO) {
            var current = url
            var resp: Resp
            var hops = 0
            while (true) {
                val request = Request.Builder().url(current)
                    .header("User-Agent", UA)
                    .header("Accept", "text/html,application/json,*/*")
                    .header("Referer", referer)
                    .apply { extra.forEach { (k, v) -> header(k, v) } }
                    .build()
                resp = try {
                    // 单次尝试不重试（P0-9）：失败由上层 fetch 的 PoW/间隔逻辑决定
                    val r = context.execute(request)
                    Resp(r.status, r.body, r.header("Location"))
                } catch (e: IOException) {
                    throw SourceException(SourceError.NETWORK, "花果网络错误 $current: ${e.message}", e)
                }
                val loc = resp.location
                if (resp.code in intArrayOf(301, 302, 303, 307, 308) && loc != null && hops < 3) {
                    current = if (loc.startsWith("http")) loc else base + loc
                    hops++
                } else break
            }
            resp
        }

    private companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        val DETAIL_RE = Regex("""/zywview/(\d+)\.html""", RegexOption.IGNORE_CASE)
        val PLAY_RE = Regex("""/zywplay/(\d+)-(\d+)-(\d+)\.html""", RegexOption.IGNORE_CASE)
    }
}
