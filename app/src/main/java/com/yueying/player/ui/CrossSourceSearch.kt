package com.yueying.player.ui

import android.content.Context
import com.yueying.player.data.AliasStore
import com.yueying.player.data.CrossSource
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.domain.model.Capability
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.SearchQuery
import com.yueying.player.domain.model.has
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * 跨源找回搜索编排（M 批 #15）：同模式可见源内按标题多变体查询
 * （原标题→剥后缀形→已记别名→规范化形，命中即停），候选统一打分
 * 排序。并发限流 6 源、健康降权排序由调用方传入 targets 顺序决定。
 * 详情页手动找回与收藏自动找回共用。
 */
internal suspend fun searchCrossSource(
    context: Context,
    adultMode: Boolean,
    title: String,
    targets: List<SourceAdapter>,
    onProgress: ((done: Int, total: Int) -> Unit)? = null,
): List<Pair<SourceAdapter, CrossSource.Candidate>> {
    val aliases = withContext(Dispatchers.IO) {
        AliasStore.aliasesFor(context, adultMode, title) }
    val variants = CrossSource.queryVariants(title, aliases)
    val searchable = targets.filter { it.manifest.has(Capability.SEARCH) }
    val results = Collections.synchronizedList(
        mutableListOf<Pair<SourceAdapter, CrossSource.Candidate>>())
    val done = java.util.concurrent.atomic.AtomicInteger(0)
    val sem = Semaphore(6)
    coroutineScope {
        searchable.map { other ->
            async {
                sem.withPermit {
                    var best: CrossSource.Candidate? = null
                    for (variant in variants) {
                        val items = runCatchingCancellable {
                            sourceCall(15_000, other) {
                                other.search(SearchQuery(variant, 1)) }
                        }.getOrNull()?.items.orEmpty()
                        val ranked = CrossSource.rank(title, items, aliases)
                        if (ranked.isNotEmpty()) {
                            best = ranked.first()
                            break // 本源已命中，不再查其余变体
                        }
                    }
                    best?.let { results += other to it }
                    onProgress?.invoke(done.incrementAndGet(), searchable.size)
                }
            }
        }.forEach { it.await() }
    }
    return results.sortedByDescending { it.second.score }.take(8)
}

/**
 * 切源确认后的收尾（M 批 #15）：记别名 + 把旧源播放进度按集号/集名
 * 迁移到新源（拉新源详情定位集，历史行 upsert；失败不阻断切源）。
 * [oldItem] 为旧条目，[newAdapter]/[newItem] 为用户点选的候选。
 */
internal suspend fun confirmCrossSourceSwitch(
    context: Context,
    adultMode: Boolean,
    oldItem: Item,
    newAdapter: SourceAdapter,
    newItem: Item,
) {
    withContext(Dispatchers.IO) {
        runCatching { AliasStore.record(context, adultMode, oldItem.title, newItem.title) }
    }
    runCatchingCancellable {
        val oldHistory = withContext(Dispatchers.IO) {
            queryHistory(context, oldItem.ref.sourceId, oldItem.ref.rawId) }
        if (oldHistory.isEmpty()) return@runCatchingCancellable
        val detail = sourceCall(15_000, newAdapter) { newAdapter.detail(newItem.ref) }
        val migrated = CrossSource.migrateProgress(oldHistory, newItem, detail)
        if (migrated.isNotEmpty()) {
            AppDatabase.get(context).historyDao().upsertAll(migrated)
        }
    }
}
