package com.yueying.player.ui

import android.content.Context
import com.yueying.player.data.AppCache
import com.yueying.player.data.source.DeclarativeAdapter
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.data.source.unwrap
import com.yueying.player.domain.model.Episode
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.Stream
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * 取流编排（P1-8 自 MainActivity 拆出，行为不变）：原生解析 ->
 * stale 兜底 -> 嗅探提取器（P1-10），含 in-flight 合并与总预算分配。
 */
/**
 * 取流：先原生解析，失败则隐形嗅探播放页拦截 m3u8。
 * 黑桃等站点播放器页对直连请求返回年龄确认壳页面（无 player_aaaa），
 * 只有真实 WebView 环境能拿到配置，故嗅探是这类源的可靠路径。
 */
/** 取流结果：locked=true 表示该集需会员/登录，UI 应明确提示而非笼统失败。 */
internal data class ResolveOutcome(
    val stream: Stream?, val locked: Boolean = false,
    val streams: List<Stream> = listOfNotNull(stream),
    /** 确定性失败文案（如直链 404 已失效）：UI 直接展示，不再笼统「取流失败，请重试」 */
    val failureMessage: String? = null,
)

/** 同集取流 in-flight 合并：预取/手动/恢复并发只发一份（P1-21） */
private val resolveInFlight =
    java.util.concurrent.ConcurrentHashMap<String, Deferred<ResolveOutcome>>()

internal suspend fun resolveOutcome(
    context: Context, adapter: SourceAdapter, item: Item, ep: Episode,
    force: Boolean = false, // 播放恢复「重新取址」：绕过新鲜缓存，且失败不回 stale 旧址
): ResolveOutcome {
    val cacheKey = AppCache.streamKey(ep.ref.sourceId, ep.ref.itemId, ep.ref.lineId, ep.ref.episodeId)
    // 播放地址缓存：新鲜命中直接用（提前失效见 AppCache.putStream）
    if (!force) AppCache.stream.getFresh(cacheKey)?.let {
        return ResolveOutcome(it.firstOrNull(), streams = it)
    }
    val flightKey = cacheKey + if (force) ":force" else ""
    val deferred = synchronized(resolveInFlight) {
        resolveInFlight[flightKey]?.takeIf { !it.isCompleted }
            ?: appScope.async {
                resolveOutcomeInner(context.applicationContext, adapter, item, ep, force, cacheKey)
            }.also { d ->
                resolveInFlight[flightKey] = d
                d.invokeOnCompletion { resolveInFlight.remove(flightKey, d) }
            }
    }
    return deferred.await()
}

private suspend fun resolveOutcomeInner(
    context: Context, adapter: SourceAdapter, item: Item, ep: Episode,
    force: Boolean, cacheKey: String,
): ResolveOutcome {
    val startedAt = System.currentTimeMillis() // 取流总预算 30s 内分配原生/嗅探（P1-21）
    val direct = runCatchingCancellable { sourceCall(adapter = adapter) { adapter.resolve(ep.ref) } }
    direct.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
        AppCache.putStream(cacheKey, it); return ResolveOutcome(it.first(), streams = it)
    }
    val locked = (direct.exceptionOrNull() as? SourceException)?.kind == SourceError.LOGIN_REQUIRED
    // 确定性失败（404/解析/配置等不可重试）文案透传 UI；网络/5xx 不透传，
    // 仍走 stale/嗅探/重试语义。锁定集由 locked 分支统一文案。
    val failureMessage = (direct.exceptionOrNull() as? SourceException)
        ?.takeIf { !it.isRetryable && it.kind != SourceError.LOGIN_REQUIRED }
        ?.message
    // 锁定集不走 stale 兜底，也不嗅探
    if (locked) {
        AppCache.stream.invalidate(cacheKey)
        return ResolveOutcome(null, locked = true)
    }
    // stale 只兜底网络/超时/5xx（P1-11）：删除/解析/配置类错误清旧址，
    // 不让已失效地址被反复顶替（声明式源仍可走嗅探新取）
    val directError = direct.exceptionOrNull()
    val staleAllowed = directError == null ||
        com.yueying.player.data.TtlCache.staleAllowed(directError)
    if (!staleAllowed && adapter.unwrap() !is DeclarativeAdapter) {
        AppCache.stream.invalidate(cacheKey)
        return ResolveOutcome(null, failureMessage = failureMessage)
    }
    val stale = if (force || !staleAllowed) null else AppCache.stream.getStale(cacheKey)
    if (adapter.unwrap() !is DeclarativeAdapter) {
        return ResolveOutcome(stale?.firstOrNull(), streams = stale ?: emptyList(),
            failureMessage = failureMessage)
    }
    val base = adapter.manifest.baseUrls.firstOrNull()
        ?: return ResolveOutcome(stale?.firstOrNull(), streams = stale ?: emptyList(),
            failureMessage = failureMessage)
    val parts = ep.ref.episodeId.split("-")
    val sid = parts.getOrNull(1) ?: "1"; val nid = parts.getOrNull(2) ?: "1"
    val playUrl = "$base/index.php/vod/play/id/${item.ref.rawId}/sid/$sid/nid/$nid.html"
    // 嗅探时限 = 总预算剩余（上限 15s）；剩余不足 3s 不再嗅探（P1-21）
    val sniffMs = (startedAt + 30_000 - System.currentTimeMillis()).coerceAtMost(15_000)
    if (sniffMs < 3_000) {
        return ResolveOutcome(stale?.firstOrNull(), streams = stale ?: emptyList(),
            failureMessage = failureMessage)
    }
    // cookie 按源规则配置（如黑桃年龄确认），不再对所有 Declarative 源写死；
    // 嗅探结果自带 Referer/UA/Cookie headers（P1-21）
    val sniffed = SniffExtractor.extract(context, playUrl, (adapter.unwrap() as? DeclarativeAdapter)?.sniffCookie, sniffMs) // P1-10 嗅探提取器
    if (sniffed != null) AppCache.putStream(cacheKey, listOf(sniffed))
    return if (sniffed != null) ResolveOutcome(sniffed)
    else ResolveOutcome(stale?.firstOrNull(), streams = stale ?: emptyList(),
        failureMessage = failureMessage)
}

