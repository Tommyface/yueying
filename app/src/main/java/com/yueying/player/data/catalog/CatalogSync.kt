package com.yueying.player.data.catalog

import com.yueying.player.autoDetectAdult
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import com.yueying.player.data.source.dedupedCategories
import com.yueying.player.data.source.dedupedItems
import com.yueying.player.data.source.park.isParkSourceId
import com.yueying.player.data.source.runCatchingCancellable
import com.yueying.player.domain.model.Category
import com.yueying.player.domain.model.ListQuery
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 目录库同步引擎（阶段 1 头部增量 + 阶段 2 有界深挖）。
 *
 * 纪律：
 * - 只同步调用方传入的当前模式可见源；每源开始、每分类开始、每页
 *   抓取前与提交前复核 isStillVisible，切模式即停该源且不提交
 *   已抓页（进度与报告不出现不可见源内容，源 id 本身由调用方掌控）。
 * - 2 源并发、单源逐页串行、页间抖动；429/BLOCKED/需登录整源
 *   熔断本轮，其余错误只断当前分类、保留旧数据与检查点。
 * - 阶段 1（deep=false）：各分类从头部扫，连续 2 页无新增/无变更
 *   锚点停扫；自然扫到末页的分类同样完整清扫。
 * - 阶段 2（deep=true）：逐分类全分页，默认每分类单轮 50 页、
 *   每源单轮 5000 条；达上限写 PARTIAL 检查点，下轮同 runId
 *   断点续跑（nextPage/nextCursor），完整扫完才清扫删除。
 * - Park 插件源默认只抓头部（parkHeadOnly），deep 也不深挖不清扫。
 * - 普通模式跳过成人分类（不抓不报其名）；分类全集仍存本地，
 *   展示过滤在查询层。成人分类判定默认 autoDetectAdult（分类名+id），
 *   可注入 adultCategory 覆盖。
 * - 取消：取消调用方协程即可；每页事务已落检查点，下轮可续。
 *   CancellationException 原样上抛，不伪造完成报告。
 * - 前台进程内任务：无前台服务/WorkManager，被杀后靠检查点续跑，
 *   成人同步不自动续跑（由 UI 在成人模式内手动触发）。
 */
class CatalogSync(
    private val store: CatalogStore,
    private val options: Options = Options(),
    private val adultCategory: (Category) -> Boolean = {
        autoDetectAdult(it.name + " " + it.id)
    },
    private val sourceAdultHint: (String) -> Boolean? = { null },
    private val now: () -> Long = System::currentTimeMillis,
    private val jitterMs: () -> Long = {
        val min = CatalogLimits.PAGE_DELAY_MIN_MS
        val max = CatalogLimits.PAGE_DELAY_MAX_MS
        if (max > min) Random.nextLong(min, max + 1) else min
    },
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val runIdFactory: () -> String = { UUID.randomUUID().toString() },
) {

    data class Options(
        /** false=阶段 1 头部锚点增量；true=阶段 2 有界全分页深挖。 */
        val deep: Boolean = false,
        val maxPagesPerCategory: Int = CatalogLimits.DEEP_MAX_PAGES_PER_CATEGORY,
        val maxItemsPerSource: Int = CatalogLimits.DEEP_MAX_ITEMS_PER_SOURCE,
        val headMaxPagesPerCategory: Int = CatalogLimits.HEAD_MAX_PAGES_PER_CATEGORY,
        val anchorUnchangedPages: Int = CatalogLimits.ANCHOR_UNCHANGED_PAGES,
        val sourceConcurrency: Int = CatalogLimits.SOURCE_CONCURRENCY,
        val parkHeadOnly: Boolean = true,
        val parkMaxPagesPerCategory: Int = CatalogLimits.PARK_MAX_PAGES_PER_CATEGORY,
        /** deep 时是否按检查点断点续跑；false 则每轮从第一页重扫。 */
        val resume: Boolean = true,
        /** 全库行数上限，整轮结束 prune 一次。 */
        val maxTotalRows: Int = CatalogLimits.MAX_ROWS,
    )

    enum class Phase {
        SOURCE_STARTED, CATEGORIES, PAGE, CATEGORY_DONE,
        SOURCE_DONE, SOURCE_SKIPPED,
    }

    /**
     * 进度事件（多源并发回调，调用方须自行切主线程/串行化）。
     * 只含源 id 与计数，不含条目标题；成人分类在普通模式不出现。
     */
    data class Progress(
        val sourceId: String,
        val phase: Phase,
        val categoryId: String? = null,
        val page: Int = 0,
        val total: Int = 0,
        val itemsSeen: Int = 0,
        val inserted: Int = 0,
        val changed: Int = 0,
        val message: String? = null,
    )

    enum class SourceOutcome {
        /** 全部同步分类自然扫完并清扫。 */
        COMPLETE,
        /** 锚点停扫/达上限/个别分类失败，但有进展或可续跑。 */
        PARTIAL,
        /** 无任何分类同步成功。 */
        FAILED,
        /** 429/被拦/需登录整源熔断。 */
        BLOCKED,
        /** 开始前或中途变为不可见（切模式/分组变更），已停。 */
        SKIPPED_NOT_VISIBLE,
    }

    data class SourceReport(
        val sourceId: String,
        val outcome: SourceOutcome,
        val categoriesTotal: Int = 0,
        val categoriesSynced: Int = 0,
        val categoriesComplete: Int = 0,
        val categoriesAnchored: Int = 0,
        val categoriesFailed: Int = 0,
        val categoriesSkippedAdult: Int = 0,
        val pages: Int = 0,
        val itemsSeen: Int = 0,
        val inserted: Int = 0,
        val changed: Int = 0,
        val sweptMembers: Int = 0,
        val sweptItems: Int = 0,
        val resumed: Boolean = false,
        val error: String? = null,
        val errorKind: String? = null,
        val durationMs: Long = 0L,
    )

    data class Report(
        val runId: String,
        val deep: Boolean,
        val adultMode: Boolean,
        val startedAt: Long,
        val finishedAt: Long,
        val sources: List<SourceReport>,
        val prunedRows: Int = 0,
    ) {
        val inserted: Int get() = sources.sumOf { it.inserted }
        val changed: Int get() = sources.sumOf { it.changed }
        val itemsSeen: Int get() = sources.sumOf { it.itemsSeen }
        val completeSources: Int
            get() = sources.count { it.outcome == SourceOutcome.COMPLETE }
        val failedSources: Int
            get() = sources.count {
                it.outcome == SourceOutcome.FAILED ||
                    it.outcome == SourceOutcome.BLOCKED
            }
    }

    /**
     * 手动更新当前模式可见源。adapters 须已按模式过滤（本引擎再以
     * isStillVisible 逐源逐页复核）；adultMode 决定成人分类是否抓取
     * 与条目 adultHint 口径。重复源 id 只同步首个。
     */
    suspend fun sync(
        adapters: List<SourceAdapter>,
        adultMode: Boolean,
        isStillVisible: (String) -> Boolean,
        onProgress: (Progress) -> Unit = {},
    ): Report {
        val startedAt = now()
        val overallRunId = runIdFactory()
        val unique = adapters.distinctBy { it.manifest.id }
        if (unique.isEmpty()) {
            return Report(overallRunId, options.deep, adultMode, startedAt, now(), emptyList())
        }
        val semaphore = Semaphore(options.sourceConcurrency.coerceAtLeast(1))
        val reports = coroutineScope {
            unique.map { adapter ->
                async {
                    semaphore.withPermit {
                        syncSource(adapter, adultMode, isStillVisible, onProgress)
                    }
                }
            }.awaitAll()
        }
        val pruned = runCatching { store.prune(options.maxTotalRows) }
            .getOrDefault(0)
        return Report(
            runId = overallRunId,
            deep = options.deep,
            adultMode = adultMode,
            startedAt = startedAt,
            finishedAt = now(),
            sources = reports,
            prunedRows = pruned,
        )
    }

    private class Counters {
        var categoriesSynced = 0
        var categoriesComplete = 0
        var categoriesAnchored = 0
        var categoriesFailed = 0
        var pages = 0
        var itemsSeen = 0
        var inserted = 0
        var changed = 0
        var sweptMembers = 0
        var sweptItems = 0
        var resumed = false
    }

    private enum class CategoryOutcome {
        COMPLETE, ANCHORED, CAPPED, FAILED, ABORTED, NOT_VISIBLE,
    }

    private suspend fun syncSource(
        adapter: SourceAdapter,
        adultMode: Boolean,
        isStillVisible: (String) -> Boolean,
        onProgress: (Progress) -> Unit,
    ): SourceReport {
        val sourceId = adapter.manifest.id
        val startedAt = now()
        val counters = Counters()
        fun report(
            outcome: SourceOutcome,
            categoriesTotal: Int = 0,
            skippedAdult: Int = 0,
            error: String? = null,
            errorKind: String? = null,
        ): SourceReport = SourceReport(
            sourceId = sourceId,
            outcome = outcome,
            categoriesTotal = categoriesTotal,
            categoriesSynced = counters.categoriesSynced,
            categoriesComplete = counters.categoriesComplete,
            categoriesAnchored = counters.categoriesAnchored,
            categoriesFailed = counters.categoriesFailed,
            categoriesSkippedAdult = skippedAdult,
            pages = counters.pages,
            itemsSeen = counters.itemsSeen,
            inserted = counters.inserted,
            changed = counters.changed,
            sweptMembers = counters.sweptMembers,
            sweptItems = counters.sweptItems,
            resumed = counters.resumed,
            error = error,
            errorKind = errorKind,
            durationMs = now() - startedAt,
        )

        if (!isStillVisible(sourceId)) {
            emit(onProgress, Progress(sourceId, Phase.SOURCE_SKIPPED))
            return report(SourceOutcome.SKIPPED_NOT_VISIBLE)
        }
        emit(onProgress, Progress(sourceId, Phase.SOURCE_STARTED))
        val generation = runCatching { store.sourceGeneration(sourceId) }
            .getOrDefault(0L)
        val wasDirty = runCatching { sourceId in store.dirtySourceIds() }
            .getOrDefault(false)
        val isPark = isParkSourceId(sourceId)
        val headOnly = !options.deep || (isPark && options.parkHeadOnly)

        // ---- 分类抓取并存本地 ----
        val fetched = runCatchingCancellable { adapter.categories() }
        var categoriesError: SourceException? = null
        val allCategories: List<Category> = fetched.fold(
            onSuccess = { list ->
                val deduped = list.dedupedCategories()
                if (deduped.isNotEmpty()) {
                    runCatching {
                        // 缩水不替换：普通模式适配器可能过滤成人分类，
                        // 失败回退也可能只剩基础子集；替换会误删另一
                        // 模式已同步分类与成员。只增不减时才落完整集。
                        val existing = store.queryCategories(
                            sourceId, adultMode = null, includeDirty = true)
                        if (deduped.size >= existing.size) store.saveCategories(
                            sourceId,
                            deduped.mapIndexed { index, cat ->
                                CatalogCategory(
                                    sourceId = sourceId,
                                    categoryId = cat.id,
                                    name = cat.name,
                                    position = index,
                                    adultHint = adultCategory(cat),
                                )
                            },
                            now(),
                        )
                    }
                }
                deduped
            },
            onFailure = { e ->
                val se = e as? SourceException
                if (se != null && isAbortError(se)) {
                    categoriesError = se
                    emptyList()
                } else {
                    // 分类抓取失败不丢旧数据：用本地已存分类继续，
                    // 本地也没有则只扫默认全集分类。
                    val local = runCatching {
                        store.queryCategories(sourceId, adultMode = null, includeDirty = true)
                    }.getOrDefault(emptyList())
                    if (local.isNotEmpty()) {
                        local.map { Category(it.categoryId, it.name) }
                    } else {
                        listOf(Category("", "全部"))
                    }
                }
            },
        )
        categoriesError?.let { se ->
            emit(
                onProgress,
                Progress(sourceId, Phase.SOURCE_DONE, message = se.message),
            )
            return report(
                outcome = if (se.kind == SourceError.LOGIN_REQUIRED) {
                    SourceOutcome.FAILED
                } else {
                    SourceOutcome.BLOCKED
                },
                error = se.message,
                errorKind = se.kind.name,
            )
        }
        val effectiveCategories = if (allCategories.isEmpty()) {
            listOf(Category("", "全部"))
        } else {
            allCategories
        }
        val toSync = effectiveCategories.filter { cat ->
            adultMode || !adultCategory(cat)
        }
        val skippedAdult = effectiveCategories.size - toSync.size
        emit(
            onProgress,
            Progress(
                sourceId, Phase.CATEGORIES,
                total = toSync.size,
            ),
        )

        // ---- 逐分类串行扫页 ----
        var abortError: SourceException? = null
        var notVisible = false
        for (category in toSync) {
            currentCoroutineContext().ensureActive()
            if (!isStillVisible(sourceId)) {
                notVisible = true
                break
            }
            if (counters.itemsSeen >= options.maxItemsPerSource) break
            val outcome = syncCategory(
                adapter = adapter,
                category = category,
                adultMode = adultMode,
                headOnly = headOnly,
                isPark = isPark,
                generation = generation,
                counters = counters,
                isStillVisible = isStillVisible,
                onProgress = onProgress,
                onAbort = { abortError = it },
            )
            when (outcome) {
                CategoryOutcome.COMPLETE -> {
                    counters.categoriesSynced++
                    counters.categoriesComplete++
                }
                CategoryOutcome.ANCHORED -> {
                    counters.categoriesSynced++
                    counters.categoriesAnchored++
                }
                CategoryOutcome.CAPPED -> counters.categoriesSynced++
                CategoryOutcome.FAILED -> counters.categoriesFailed++
                CategoryOutcome.ABORTED -> break
                CategoryOutcome.NOT_VISIBLE -> {
                    notVisible = true
                    break
                }
            }
        }

        val outcome = when {
            notVisible -> SourceOutcome.SKIPPED_NOT_VISIBLE
            abortError != null -> {
                if (abortError!!.kind == SourceError.LOGIN_REQUIRED) {
                    SourceOutcome.FAILED
                } else {
                    SourceOutcome.BLOCKED
                }
            }
            counters.categoriesSynced == 0 && counters.categoriesFailed > 0 ->
                SourceOutcome.FAILED
            counters.categoriesComplete == toSync.size && toSync.isNotEmpty() ->
                SourceOutcome.COMPLETE
            else -> SourceOutcome.PARTIAL
        }

        // dirty 解除：本轮有分类成功且未熔断、代次未被再次失效时解除；
        // 全失败/熔断保持隔离，旧行继续不可见直至一次成功重同步。
        if (wasDirty && counters.categoriesSynced > 0 && abortError == null &&
            !notVisible
        ) {
            runCatching { store.clearDirty(sourceId, generation) }
        }

        val result = report(
            outcome = outcome,
            categoriesTotal = effectiveCategories.size,
            skippedAdult = skippedAdult,
            error = abortError?.message,
            errorKind = abortError?.kind?.name,
        )
        emit(
            onProgress,
            Progress(
                sourceId, Phase.SOURCE_DONE,
                itemsSeen = result.itemsSeen,
                inserted = result.inserted,
                changed = result.changed,
                message = result.outcome.name,
            ),
        )
        return result
    }

    private suspend fun syncCategory(
        adapter: SourceAdapter,
        category: Category,
        adultMode: Boolean,
        headOnly: Boolean,
        isPark: Boolean,
        generation: Long,
        counters: Counters,
        isStillVisible: (String) -> Boolean,
        onProgress: (Progress) -> Unit,
        onAbort: (SourceException) -> Unit,
    ): CategoryOutcome {
        val sourceId = adapter.manifest.id
        val categoryId = category.id
        val existing = runCatching { store.syncState(sourceId, categoryId) }
            .getOrNull()

        // 断点续跑：仅 deep 且检查点为未完成态、代次一致、runId 在时
        // 沿用同一 runId 续扫，清扫标记才覆盖断点前的页。
        val resumable = !headOnly && options.resume && existing != null &&
            existing.runId != null &&
            existing.generation == generation &&
            (existing.status == SyncStatus.PARTIAL ||
                existing.status == SyncStatus.RUNNING ||
                existing.status == SyncStatus.FAILED ||
                existing.status == SyncStatus.BLOCKED) &&
            (existing.nextPage > 1 || existing.nextCursor != null)
        val runId = if (resumable) existing!!.runId!! else runIdFactory()
        var page = if (resumable) existing!!.nextPage.coerceAtLeast(1) else 1
        var cursor: String? = if (resumable) existing!!.nextCursor else null
        var itemsSeenTotal = if (resumable) existing!!.itemsSeen else 0
        if (resumable) counters.resumed = true
        val attempts = (existing?.attempts ?: 0) + 1

        val pageCap = when {
            isPark && options.parkHeadOnly -> options.parkMaxPagesPerCategory
            headOnly -> options.headMaxPagesPerCategory
            else -> options.maxPagesPerCategory
        }.coerceAtLeast(1)

        val categoryAdult = adultCategory(category)
        val itemAdultHint: Boolean? = when {
            categoryAdult -> true
            else -> sourceAdultHint(sourceId)
                ?: if (adultMode) null else false
        }

        var pagesThisRun = 0
        var unchangedStreak = 0
        var lastPageHash: String? = null
        var lastCheckpoint: SyncState? = existing

        fun checkpoint(
            status: SyncStatus,
            nextPage: Int,
            nextCursor: String?,
            pageHash: String?,
            error: String? = null,
            errorKind: String? = null,
        ): SyncState = SyncState(
            sourceId = sourceId,
            categoryId = categoryId,
            status = status,
            nextPage = nextPage,
            nextCursor = nextCursor,
            pageHash = pageHash,
            itemsSeen = itemsSeenTotal,
            lastSyncAt = now(),
            lastCompleteAt = existing?.lastCompleteAt ?: 0L,
            runId = runId,
            generation = generation,
            attempts = attempts,
            error = error,
            errorKind = errorKind,
        )

        while (true) {
            currentCoroutineContext().ensureActive()
            if (!isStillVisible(sourceId)) {
                // 中途不可见：检查点落 PARTIAL 保留续跑点，不再抓/提交
                lastCheckpoint?.let {
                    runCatching {
                        store.writeCheckpoint(
                            it.copy(status = SyncStatus.PARTIAL, lastSyncAt = now()),
                        )
                    }
                }
                return CategoryOutcome.NOT_VISIBLE
            }
            if (pagesThisRun >= pageCap ||
                counters.itemsSeen >= options.maxItemsPerSource
            ) {
                val state = checkpoint(
                    SyncStatus.PARTIAL, page, cursor, lastPageHash,
                )
                runCatching { store.writeCheckpoint(state) }
                emit(
                    onProgress,
                    Progress(sourceId, Phase.CATEGORY_DONE, categoryId, page),
                )
                return CategoryOutcome.CAPPED
            }
            if (pagesThisRun > 0) {
                val jitter = jitterMs()
                if (jitter > 0) sleeper(jitter)
            }

            val result = runCatchingCancellable {
                adapter.list(
                    ListQuery(
                        categoryId = categoryId.takeIf { it.isNotEmpty() },
                        page = page,
                        cursor = cursor,
                    ),
                )
            }
            val fetchedPage = result.getOrElse { e ->
                val se = e as? SourceException
                if (se != null && isAbortError(se)) {
                    val state = checkpoint(
                        status = if (se.kind == SourceError.LOGIN_REQUIRED) {
                            SyncStatus.FAILED
                        } else {
                            SyncStatus.BLOCKED
                        },
                        nextPage = page,
                        nextCursor = cursor,
                        pageHash = lastPageHash,
                        error = se.message,
                        errorKind = se.kind.name,
                    )
                    runCatching { store.writeCheckpoint(state) }
                    onAbort(se)
                    return CategoryOutcome.ABORTED
                }
                val state = checkpoint(
                    status = SyncStatus.FAILED,
                    nextPage = page,
                    nextCursor = cursor,
                    pageHash = lastPageHash,
                    error = e.message,
                    errorKind = se?.kind?.name ?: e.javaClass.simpleName,
                )
                runCatching { store.writeCheckpoint(state) }
                emit(
                    onProgress,
                    Progress(
                        sourceId, Phase.CATEGORY_DONE, categoryId, page,
                        message = e.message,
                    ),
                )
                return CategoryOutcome.FAILED
            }

            // 提交前复核：抓取期间切模式则整页丢弃，不落库不报内容
            if (!isStillVisible(sourceId)) {
                lastCheckpoint?.let {
                    runCatching {
                        store.writeCheckpoint(
                            it.copy(status = SyncStatus.PARTIAL, lastSyncAt = now()),
                        )
                    }
                }
                return CategoryOutcome.NOT_VISIBLE
            }

            val items = fetchedPage.items.dedupedItems()
                .filter { it.ref.sourceId == sourceId }
                .map {
                    CatalogItem.from(
                        item = it,
                        adultHint = itemAdultHint,
                        // F4 分类兜底：AI 增强开启时泛化/缺失分类
                        // 按标题关键词推断；关时原样落库
                        categoryName = if (
                            com.yueying.player.data.ai.AiSettings.enabled
                        ) com.yueying.player.data.ai.AiEnhance
                            .classifyCategory(category.name, it.title, it.subtitle)
                        else category.name.takeIf { n -> n.isNotBlank() },
                    )
                }
            val pageHash = CatalogHash.page(items)
            val prevPageHash = lastPageHash
            val prevCursor = cursor
            val reachedEnd = !fetchedPage.hasMore || items.isEmpty()
            val nextCursor = fetchedPage.nextCursor
            val positionBase = itemsSeenTotal
            itemsSeenTotal += items.size

            val state = checkpoint(
                status = SyncStatus.RUNNING,
                nextPage = page + 1,
                nextCursor = nextCursor,
                pageHash = pageHash,
            )
            val upsert = try {
                store.upsertPage(
                    sourceId = sourceId,
                    categoryId = categoryId,
                    items = items,
                    runId = runId,
                    positionBase = positionBase,
                    checkpoint = state,
                    now = now(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 本地写入失败：检查点未推进（同事务回滚），按分类失败处理
                runCatching {
                    store.writeCheckpoint(
                        state.copy(
                            status = SyncStatus.FAILED,
                            nextPage = page,
                            nextCursor = cursor,
                            error = e.message,
                            errorKind = "LOCAL_WRITE",
                        ),
                    )
                }
                return CategoryOutcome.FAILED
            }
            lastCheckpoint = state
            lastPageHash = pageHash
            pagesThisRun++
            counters.pages++
            counters.itemsSeen += items.size
            counters.inserted += upsert.inserted
            counters.changed += upsert.changed
            emit(
                onProgress,
                Progress(
                    sourceId, Phase.PAGE, categoryId, page,
                    itemsSeen = counters.itemsSeen,
                    inserted = counters.inserted,
                    changed = counters.changed,
                ),
            )

            if (reachedEnd) {
                // 自然扫完才清扫；Park 头部模式扫到末页也属完整扫描，
                // 但 parkHeadOnly 时不深挖不清扫，防插件分页语义误判删行
                if (isPark && options.parkHeadOnly) {
                    runCatching {
                        store.writeCheckpoint(
                            state.copy(
                                status = SyncStatus.IDLE,
                                nextPage = 1,
                                nextCursor = null,
                            ),
                        )
                    }
                    emit(
                        onProgress,
                        Progress(sourceId, Phase.CATEGORY_DONE, categoryId, page),
                    )
                    return CategoryOutcome.ANCHORED
                }
                val sweep = runCatching {
                    store.completeSweep(
                        sourceId, categoryId, runId, itemsSeenTotal, now(),
                    )
                }.getOrNull()
                if (sweep != null && !sweep.refused) {
                    counters.sweptMembers += sweep.membersRemoved
                    counters.sweptItems += sweep.itemsRemoved
                } else {
                    // 守卫拒绝（检查点被外部改动）：降级 PARTIAL 不删行
                    runCatching {
                        store.writeCheckpoint(
                            state.copy(status = SyncStatus.PARTIAL),
                        )
                    }
                    return CategoryOutcome.CAPPED
                }
                emit(
                    onProgress,
                    Progress(sourceId, Phase.CATEGORY_DONE, categoryId, page),
                )
                return CategoryOutcome.COMPLETE
            }

            // 锚点停扫仅头部模式；deep 靠上限与自然末页终止
            if (headOnly) {
                unchangedStreak =
                    if (upsert.touched == 0) unchangedStreak + 1 else 0
                if (AnchorStop.shouldStop(
                        unchangedStreak, options.anchorUnchangedPages,
                    )
                ) {
                    runCatching {
                        store.writeCheckpoint(
                            state.copy(
                                status = SyncStatus.IDLE,
                                nextPage = 1,
                                nextCursor = null,
                            ),
                        )
                    }
                    emit(
                        onProgress,
                        Progress(sourceId, Phase.CATEGORY_DONE, categoryId, page),
                    )
                    return CategoryOutcome.ANCHORED
                }
            }

            // 游标/页内容原地打转兜底：同游标同页哈希重复出现即停
            if (nextCursor != null && nextCursor == prevCursor &&
                pageHash == prevPageHash
            ) {
                runCatching {
                    store.writeCheckpoint(
                        state.copy(status = SyncStatus.PARTIAL),
                    )
                }
                return CategoryOutcome.CAPPED
            }

            cursor = nextCursor
            page++
        }
    }

    /** 整源熔断类错误：429、被拦、需登录（继续抓只会加重风控）。 */
    private fun isAbortError(e: SourceException): Boolean =
        e.kind == SourceError.BLOCKED ||
            e.kind == SourceError.LOGIN_REQUIRED ||
            e.httpStatus == 429

    private fun emit(onProgress: (Progress) -> Unit, progress: Progress) {
        runCatching { onProgress(progress) }
    }
}
