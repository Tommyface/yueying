package com.yueying.player.data

import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.domain.model.ContentBlock
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Stream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * 内存 TTL 缓存（ApexDrama 纪律）：容量上限 + LRU 淘汰 + stale 兜底。
 *
 * - 新鲜期内直接命中，不发请求；
 * - 过期后刷新，刷新失败返回旧数据（stale），不让单次网络抖动打空白页；
 * - 条目过期不立即删除，留作 stale，直到被 LRU 淘汰或刷新成功覆盖。
 *
 * 线程安全：map 操作同步，loader 在锁外执行（并发重复加载可接受，后写覆盖）。
 */
class TtlCache<K : Any, V>(
    private val ttlMs: Long,
    private val maxSize: Int,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private class Entry<V>(val value: V, val expiresAtMs: Long)

    // accessOrder=true：get 刷新 LRU 顺序；超上限淘汰最久未用（含 stale）
    private val map = object : LinkedHashMap<K, Entry<V>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>) =
            size > maxSize
    }

    // 诊断计数（内存，P3-5 口径）：fresh=新鲜命中，stale=过期兜底命中，
    // miss=真正发起 loader 加载（stale 兜底不计 miss，命中率分母含 stale）
    @Volatile var freshHits = 0; private set
    @Volatile var staleHits = 0; private set
    @Volatile var misses = 0; private set

    /** 当前条目数（含 stale）。 */
    val size: Int @Synchronized get() = map.size

    /** 新鲜命中才返回；过期返回 null（旧值仍保留作 stale）。直接调用计入诊断。 */
    @Synchronized
    fun getFresh(key: K): V? {
        val v = peekFreshLocked(key)
        if (v != null) freshHits++ else misses++
        return v
    }

    @Synchronized
    private fun peekFresh(key: K): V? = peekFreshLocked(key)

    private fun peekFreshLocked(key: K): V? =
        map[key]?.takeIf { clock() < it.expiresAtMs }?.value

    /** 不论新鲜与否都返回（stale 兜底用）。 */
    @Synchronized
    fun getStale(key: K): V? = map[key]?.value.also { if (it != null) staleHits++ }

    @Synchronized
    fun put(key: K, value: V, expiresAtMs: Long = clock() + ttlMs) {
        map[key] = Entry(value, expiresAtMs)
    }

    @Synchronized
    fun invalidate(key: K) { map.remove(key) }

    /** 按谓词批量失效（如某源的全部详情/播放地址）。 */
    @Synchronized
    fun invalidateIf(predicate: (K) -> Boolean) {
        map.keys.removeAll { predicate(it) }
    }

    @Synchronized
    fun clear() { map.clear() }

    /** 诊断页条目清单：键 + 过期时刻（毫秒），按最近使用在前。 */
    @Synchronized
    fun entriesSnapshot(): List<Pair<K, Long>> =
        map.entries.reversed().map { it.key to it.value.expiresAtMs }

    /** 只清命中计数，不清条目（诊断「清空统计」用）。 */
    fun resetCounters() { freshHits = 0; staleHits = 0; misses = 0 }

    /**
     * 新鲜命中直接返回；否则 loader 刷新并回填；
     * loader 失败时若 [staleOn] 允许且有旧值，返回旧值，否则清条目并抛原异常
     * （锁定/删除/解析类错误不让旧缓存长期顶替，见 P1-11）。
     * 默认只对网络/超时/408/429/5xx 走 stale；取消永不走 stale。
     */
    // 同键并发加载合并（P2-34）：详情页/追更/小窗同时要同一详情只发一次请求，
    // 后到者等首发结果；首发被取消时后到者重试一次成为新首发。
    private val inFlight = ConcurrentHashMap<K, CompletableDeferred<V>>()

    suspend fun getOrLoad(
        key: K,
        staleOn: (Throwable) -> Boolean = ::staleAllowed,
        loader: suspend () -> V,
    ): V {
        peekFresh(key)?.also { freshHits++; return it }
        var attempt = 0
        while (true) {
            val mine = CompletableDeferred<V>()
            val existing = inFlight.putIfAbsent(key, mine)
            if (existing != null) {
                try {
                    return existing.await()
                } catch (e: CancellationException) {
                    // 首发者被取消（非自己）：重试合并/成为新首发；自己被取消则重抛
                    if (!currentCoroutineContext().isActive || ++attempt > 1) throw e
                    peekFresh(key)?.also { freshHits++; return it }
                    continue
                } catch (e: Throwable) {
                    if (staleOn(e)) getStale(key)?.let { return it }
                    else invalidate(key)
                    throw e
                }
            }
            misses++
            try {
                val value = loader()
                put(key, value)
                mine.complete(value)
                return value
            } catch (e: CancellationException) {
                mine.completeExceptionally(e)
                throw e // 取消不走 stale：已离开的页面不该拿到旧数据继续回填（P1-6）
            } catch (e: Throwable) {
                mine.completeExceptionally(e)
                if (staleOn(e)) getStale(key)?.let { return it }
                else invalidate(key)
                throw e
            } finally {
                inFlight.remove(key, mine)
            }
        }
    }

    companion object {
        /** stale 兜底白名单：NETWORK/TIMEOUT、HTTP 408/429/5xx、裸 IOException、源超时文案。 */
        fun staleAllowed(e: Throwable): Boolean = when (e) {
            is kotlinx.coroutines.CancellationException -> false
            is SourceException -> when (e.kind) {
                SourceError.NETWORK, SourceError.TIMEOUT -> true
                SourceError.HTTP -> {
                    val code = e.httpStatus ?: Regex("""HTTP (\d{3})""")
                        .find(e.message ?: "")?.groupValues?.get(1)?.toIntOrNull()
                    code == 408 || code == 429 || (code != null && code >= 500)
                }
                else -> false
            }
            is IOException -> true
            is IllegalStateException -> e.message?.contains("超时") == true
            else -> false
        }
    }
}

/**
 * 三级缓存：
 * 1. 详情（含剧集线路）：TTL 10 分钟，上限 40；
 * 2. 图文正文块：TTL 10 分钟，上限 40；
 * 3. 播放地址：上限 128，按 Stream.expiresAt 提前 30 秒失效，
 *    未知过期时间时保守 TTL 5 分钟（多数站 token 时效短）。
 */
object AppCache {
    const val DETAIL_TTL_MS = 10 * 60_000L
    const val STREAM_DEFAULT_TTL_MS = 5 * 60_000L
    const val STREAM_EARLY_EXPIRE_MS = 30_000L

    val detail = TtlCache<String, Detail>(DETAIL_TTL_MS, maxSize = 40)
    val article = TtlCache<String, List<ContentBlock>>(DETAIL_TTL_MS, maxSize = 40)
    val stream = TtlCache<String, List<Stream>>(STREAM_DEFAULT_TTL_MS, maxSize = 128)

    /**
     * 结构化键（P2-34）：每段长度前缀，rawId/episodeId 含冒号或整条 URL
     * 也不会与别的组合拼接碰撞（旧 "$a:$b" 冒号拼接有歧义）。
     */
    fun structuredKey(vararg parts: String): String =
        parts.joinToString("") { "${it.length}:${it}" }

    fun detailKey(sourceId: String, rawId: String) = structuredKey(sourceId, rawId)

    fun streamKey(sourceId: String, itemId: String, lineId: String, episodeId: String) =
        structuredKey(sourceId, itemId, lineId, episodeId)

    /** 规则/订阅等全局变更：三级缓存全清（P1-10）。 */
    fun clearAll() { detail.clear(); article.clear(); stream.clear() }

    /** 某源变更/删除：清该源详情/图文/播放地址（结构化键以长度前缀的 sourceId 开头）。 */
    fun invalidateSources(sourceIds: Collection<String>) {
        if (sourceIds.isEmpty()) return
        val prefixes = sourceIds.map { "${it.length}:${it}" }
        val match = { k: String -> prefixes.any { k.startsWith(it) } }
        detail.invalidateIf(match); article.invalidateIf(match); stream.invalidateIf(match)
    }

    /** 回填播放地址（多流/清晰度全保留）：按最早 expiresAt 提前 30 秒失效，且不晚于默认 TTL。 */
    fun putStream(key: String, streams: List<Stream>) {
        if (streams.isEmpty()) return
        val now = System.currentTimeMillis()
        val byExpiry = streams.mapNotNull { it.expiresAt }.minOrNull()?.minus(STREAM_EARLY_EXPIRE_MS)
        val expiresAt = minOf(now + STREAM_DEFAULT_TTL_MS, byExpiry ?: Long.MAX_VALUE)
        // 已临近/越过失效点则不缓存，避免回放必死地址
        if (expiresAt > now) this.stream.put(key, streams, expiresAt)
    }
}
