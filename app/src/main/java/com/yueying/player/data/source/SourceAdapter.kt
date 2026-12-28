package com.yueying.player.data.source

import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.EpisodeRef
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.ListQuery
import com.yueying.player.domain.model.Page
import com.yueying.player.domain.model.SearchQuery
import com.yueying.player.domain.model.SourceManifest
import com.yueying.player.domain.model.Stream

/** 适配器契约：请求/解析分离、能力声明、稳定引用、类型化错误。 */
interface SourceAdapter {
    val manifest: SourceManifest

    /**
     * 注入的源上下文（P1-9）：Http/Cookie/限流统一从这里拿，禁止直用
     * Http 单例或自建 OkHttpClient。默认 DEFAULT profile 按源 id 共享；
     * PoW/长连接等特殊源 override 本属性声明 profile（见 SourceContext）。
     */
    val context: SourceContext get() = SourceContexts.forManifest(manifest)

    /**
     * 源级总预算（P2-31）：UI sourceCall 的默认时限取 max(调用方时限, 本值)，
     * 适配器内部多段串行请求（登录+列表、PoW+页面）在此声明，不再各自
     * 设长超时与源级 20s 打架。单请求仍由 Http.callTimeout 12s 封顶。
     */
    val callBudgetMs: Long get() = 20_000

    /** 搜索是否只有本地过滤（无站内搜索接口，P2-42）：UI 应标注「本地匹配」。 */
    val searchLocalOnly: Boolean get() = false
    suspend fun categories(): List<Category>
    suspend fun list(query: ListQuery): Page<Item>
    suspend fun search(query: SearchQuery): Page<Item>
    suspend fun detail(ref: ItemRef): Detail
    suspend fun resolve(episode: EpisodeRef): List<Stream>
    suspend fun article(ref: ItemRef): List<ContentBlock> =
        throw SourceException(SourceError.UNSUPPORTED, "该源不支持图文")
}

enum class SourceError(val retryable: Boolean) {
    NETWORK(true),
    /** HTTP 是否可重试取决于状态码，见 [SourceException.isRetryable]，此处恒 false 防误用。 */
    HTTP(false), TIMEOUT(true), PARSE(false),
    CONFIG(false), NOT_FOUND(false), LOGIN_REQUIRED(false),
    BLOCKED(false), EMPTY(false), UNSUPPORTED(false), UNKNOWN(true),
}

/** 状态码 → 错误分类（P2-29/P3-6）：404/410 内容不存在、401/403 被拦/需登录、其余 HTTP。 */
fun httpStatusError(status: Int): SourceError = when (status) {
    404, 410 -> SourceError.NOT_FOUND
    401, 403 -> SourceError.BLOCKED
    else -> SourceError.HTTP
}

/** 仅 408/429/5xx 可重试（P2-29）；404/403 等重试只会重复被拒。 */
fun httpStatusRetryable(status: Int?): Boolean =
    status == 408 || status == 429 || (status != null && status >= 500)

class SourceException(
    val kind: SourceError,
    message: String,
    cause: Throwable? = null,
    /** kind=HTTP 时的响应状态码（已知时），供重试判定区分 5xx 与 4xx。 */
    val httpStatus: Int? = null,
) : Exception(message, cause) {
    /** 同一请求原地重试是否有意义（连接失败/408/429/5xx）。 */
    val isRetryable: Boolean
        get() = if (kind == SourceError.HTTP) httpStatusRetryable(httpStatus)
            else kind.retryable

    /**
     * 换镜像/线路重试是否有意义：内容不存在/需登录是全站结论，换域名也一样；
     * 被 WAF 拦（BLOCKED）、解析失败（拦截页 HTML）则可能是单域名问题，值得换线。
     */
    val mirrorRetryable: Boolean
        get() = kind != SourceError.NOT_FOUND && kind != SourceError.LOGIN_REQUIRED &&
            kind != SourceError.CONFIG && kind != SourceError.UNSUPPORTED
}

/**
 * runCatching 的协程版：CancellationException 必须重抛，绝不吞。
 * 吞取消会让已取消的镜像循环/搜索/详情继续跑完并回填迟到结果（P0-9/P1-6）。
 * 所有包住 suspend 调用的 runCatching 都应改用本函数。
 */
suspend fun <T> runCatchingCancellable(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

/** 条目出口去重（P1-15）：空 rawId 丢弃，同源同 id 只留首条，防 Lazy 重复键崩溃。 */
fun List<Item>.dedupedItems(): List<Item> =
    filter { it.ref.rawId.isNotBlank() }
        .distinctBy { it.ref.sourceId + "|" + it.ref.rawId }

/** 分类出口去重（P1-15）：同 id 只留首条（空 id 是「全部」类合法分类，保留一条）。 */
fun List<Category>.dedupedCategories(): List<Category> = distinctBy { it.id }

/** manifest 域名池（P3-6）：去空白/尾斜杠/去重，空时用代码内兜底域名。 */
fun SourceManifest.basePool(vararg fallback: String): List<String> =
    (baseUrls + fallback).map { it.trim().trimEnd('/') }
        .filter { it.isNotBlank() }.distinct()

/** manifest 首选域名（P3-6），无则兜底。 */
fun SourceManifest.firstBase(fallback: String): String =
    basePool(fallback).first()

/**
 * 分类动态抓取缓存（P2-39）：只缓存成功结果且带 TTL。
 * 失败回退的基础分类不入缓存，下次进源重试抓取；成功后 30 分钟内不重抓。
 */
class CategoryCache(private val ttlMs: Long = 30 * 60_000L) {
    @Volatile private var entry: Pair<Long, List<Category>>? = null

    fun get(): List<Category>? =
        entry?.takeIf { System.currentTimeMillis() - it.first < ttlMs }?.second

    /** [complete]=true（动态部分抓取成功）才缓存；纯回退结果不缓存。 */
    fun put(categories: List<Category>, complete: Boolean) {
        if (complete && categories.isNotEmpty()) {
            entry = System.currentTimeMillis() to categories
        }
    }
}

/**
 * HTML 分页 hasMore 判定（P2-42）：优先 rel=next / 下一页链接 / 指向 page+1 的
 * 分页链接；页面完全没有分页标记时才用 [fallback]（通常满页条数），
 * 不再一律 items.isNotEmpty() 猜，末页不再多请求一次 404。
 */
fun htmlHasNextPage(html: String, currentPage: Int, fallback: Boolean): Boolean {
    if (Regex("""rel\s*=\s*["']next["']""", RegexOption.IGNORE_CASE).containsMatchIn(html)) {
        return true
    }
    val next = currentPage + 1
    val patterns = listOf(
        Regex("""href\s*=\s*["'][^"']*/$next/?["'?#]"""), // /category/x/2/
        Regex("""href\s*=\s*["'][^"']*[-_/]$next\.html"""), // /zywtype/27-2.html
        Regex("""href\s*=\s*["'][^"']*[?&](?:page|pg|p)=$next(?:[&"'#]|$)"""),
        Regex("""class\s*=\s*["'][^"']*\bnext\b[^"']*["']""", RegexOption.IGNORE_CASE),
    )
    if (patterns.any { it.containsMatchIn(html) }) return true
    // 有分页容器但无下一页链接 = 已是末页；无任何分页标记才用 fallback
    val hasPagination = Regex(
        """class\s*=\s*["'][^"']*(pagination|page-navi|pager|pages)[^"']*["']""",
        RegexOption.IGNORE_CASE).containsMatchIn(html)
    return if (hasPagination) false else fallback
}
