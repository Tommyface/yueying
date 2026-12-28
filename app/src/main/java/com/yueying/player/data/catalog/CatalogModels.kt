package com.yueying.player.data.catalog

import com.yueying.player.domain.model.ContentType
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import java.security.MessageDigest

/**
 * 本地目录库（派生库，阶段 1+2）纯模型层：无 Android 依赖，可离线单测。
 *
 * 定位（见 FEASIBILITY_LOCAL_LIBRARY.md）：只存列表元数据，详情懒加载、
 * 封面只存 URL、播放地址永不落库。源行永不破坏性合并，works 分组是
 * 阶段 3 的事，本层只把扩字段（year/area/categoryName/epCount/remarks）
 * 占位留好，适配器现阶段不供的值恒 null，后续入库层抽取再填。
 */

/** 目录库默认上限（可调，见 CatalogSync.Options 与 CatalogStore.prune）。 */
object CatalogLimits {
    /** 全库 source_items 行数上限，超限按 lastSeen 最旧淘汰。 */
    const val MAX_ROWS = 500_000

    /** 阶段 2 deep：单分类单轮最多推进页数（断点续跑下一轮继续推进）。 */
    const val DEEP_MAX_PAGES_PER_CATEGORY = 50

    /** 阶段 2 deep：单源单轮最多入库条目数（跨分类累计）。 */
    const val DEEP_MAX_ITEMS_PER_SOURCE = 5_000

    /** 阶段 1 头部增量：单分类最多扫页数（锚点停扫通常更早停）。 */
    const val HEAD_MAX_PAGES_PER_CATEGORY = 10

    /** Park 插件源默认只抓头部：单分类最多页数，且永不深挖清扫。 */
    const val PARK_MAX_PAGES_PER_CATEGORY = 3

    /** 锚点停扫：连续无新增/无变更页数达到此值即停。 */
    const val ANCHOR_UNCHANGED_PAGES = 2

    /** 同步源并发（单源内部逐页串行）。 */
    const val SOURCE_CONCURRENCY = 2

    /** 页间抖动延迟区间（毫秒），防固定节拍打站。 */
    const val PAGE_DELAY_MIN_MS = 300L
    const val PAGE_DELAY_MAX_MS = 900L

    /** 本地搜索默认返回上限（过滤后 LIMIT，见 CatalogStore.search）。 */
    const val SEARCH_DEFAULT_LIMIT = 120
}

/**
 * 目录库条目（source_items 一行）。入库时 firstSeen/lastSeen/lastRunId/
 * pinyin/hash 由 CatalogStore 维护，调用方传的这几项被忽略；
 * 查询返回时为库内真值。adultHint：true=成人、false=普通、null=未知
 * （查询时按模式 COALESCE 判定，见 CatalogSql.adultHintClause）。
 */
data class CatalogItem(
    val sourceId: String,
    val rawId: String,
    val title: String,
    val coverUrl: String? = null,
    val type: ContentType = ContentType.VIDEO,
    val subtitle: String? = null,
    val updatedAt: Long? = null,
    val year: Int? = null,
    val area: String? = null,
    val categoryName: String? = null,
    val epCount: Int? = null,
    val remarks: String? = null,
    val adultHint: Boolean? = null,
    val pinyin: String = "",
    val hash: String = "",
    val firstSeen: Long = 0L,
    val lastSeen: Long = 0L,
    val lastRunId: String? = null,
) {
    fun toItem(): Item = Item(
        ref = ItemRef(sourceId, rawId),
        title = title,
        coverUrl = coverUrl,
        type = type,
        subtitle = subtitle,
        updatedAt = updatedAt,
    )

    companion object {
        /** 适配器列表条目转目录行；扩字段现阶段多为占位 null。 */
        fun from(
            item: Item,
            adultHint: Boolean? = null,
            categoryName: String? = null,
            year: Int? = null,
            area: String? = null,
            epCount: Int? = null,
            remarks: String? = null,
        ): CatalogItem = CatalogItem(
            sourceId = item.ref.sourceId,
            rawId = item.ref.rawId,
            title = item.title,
            coverUrl = item.coverUrl,
            type = item.type,
            subtitle = item.subtitle,
            updatedAt = item.updatedAt,
            year = year ?: item.year,
            area = area ?: item.area,
            categoryName = categoryName,
            epCount = epCount ?: item.epCount,
            remarks = remarks ?: item.remarks,
            adultHint = adultHint,
        )
    }
}

/** 本地分类（categories 一行），position 为源内展示序。 */
data class CatalogCategory(
    val sourceId: String,
    val categoryId: String,
    val name: String,
    val position: Int = 0,
    val adultHint: Boolean? = null,
    val updatedAt: Long = 0L,
)

/**
 * 同步状态（sync_state 一行，粒度为源+分类）。
 * status 语义：IDLE=头部锚点同步完成或从未同步；RUNNING=进行中
 * （进程被杀后残留，下轮按断点续跑）；PARTIAL=达上限或中断，
 * nextPage/nextCursor 为续跑点；COMPLETE=完整扫完并已清扫；
 * FAILED=本轮失败（检查点保留可续）；BLOCKED=429/被拦整源熔断。
 */
enum class SyncStatus { IDLE, RUNNING, PARTIAL, COMPLETE, FAILED, BLOCKED }

data class SyncState(
    val sourceId: String,
    val categoryId: String,
    val status: SyncStatus = SyncStatus.IDLE,
    val nextPage: Int = 1,
    val nextCursor: String? = null,
    val pageHash: String? = null,
    val itemsSeen: Int = 0,
    val lastSyncAt: Long = 0L,
    val lastCompleteAt: Long = 0L,
    val runId: String? = null,
    val generation: Long = 0L,
    val attempts: Int = 0,
    val error: String? = null,
    val errorKind: String? = null,
)

/** upsertPage 结果：新增/变更/未变条目数与本页成员数。 */
data class UpsertResult(
    val inserted: Int,
    val changed: Int,
    val unchanged: Int,
    val members: Int,
) {
    val touched: Int get() = inserted + changed
}

/** completeSweep 结果；refused=true 表示守卫拒绝（未删任何行）。 */
data class SweepResult(
    val membersRemoved: Int,
    val itemsRemoved: Int,
    val refused: Boolean = false,
)

/**
 * 目录库统计。visibleIds 非空时条目/成员/分类计数只算可见源
 * （普通模式不得泄漏成人源计数）；dbBytes 为整库文件大小，
 * 是容量记账口径，不分源。
 */
data class CatalogStats(
    val itemCount: Long,
    val memberCount: Long,
    val sourceCount: Int,
    val categoryCount: Int,
    val dirtySourceCount: Int,
    val dbBytes: Long,
    val ftsMode: String,
    val lastSyncAt: Long,
    val lastCompleteAt: Long,
    /** 当前模式 works 分组数（阶段3，未重建为 0）。 */
    val workCount: Long = 0,
    val multiSourceWorkCount: Long = 0,
)

/** 条目内容哈希与页哈希（变更判定/锚点停扫/排序漂移兜底）。 */
object CatalogHash {
    private const val SEP = "\u001F"

    /**
     * 内容哈希：标题/封面/类型/副标题/更新时间/扩字段/adultHint。
     * 封面 URL 只取问号前部分：签名参数每次抓取都变，带进去会让
     * 每页都判变更、锚点停扫永不触发。
     */
    fun of(item: CatalogItem): String {
        val cover = item.coverUrl?.substringBefore('?')?.substringBefore('#') ?: ""
        val raw = listOf(
            item.title.trim(), cover, item.type.name,
            item.subtitle?.trim() ?: "", item.updatedAt?.toString() ?: "",
            item.year?.toString() ?: "", item.area?.trim() ?: "",
            item.categoryName?.trim() ?: "", item.epCount?.toString() ?: "",
            item.remarks?.trim() ?: "",
            when (item.adultHint) { true -> "1"; false -> "0"; null -> "" },
        ).joinToString(SEP)
        return sha256(raw)
    }

    /** 页哈希：本页 rawId 与内容哈希的有序组合，顺序敏感。 */
    fun page(items: List<CatalogItem>): String =
        sha256(items.joinToString(SEP) { it.rawId + SEP + of(it) })

    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/**
 * 清扫守卫（纯函数）：只有检查点记录的 runId 与本次完整扫描的
 * runId 一致才允许删未标记成员。防误调用/旧 runId 把整分类清掉；
 * 失败、被拦、达上限一律不进清扫（引擎只在自然扫完时调用）。
 */
object SweepGuard {
    fun canSweep(state: SyncState?, runId: String): Boolean =
        runId.isNotBlank() && state != null && state.runId == runId &&
            (state.status == SyncStatus.RUNNING || state.status == SyncStatus.PARTIAL)
}

/** 锚点停扫判定（纯函数）：连续无新增/无变更页数达阈值即停。 */
object AnchorStop {
    fun shouldStop(unchangedStreak: Int, threshold: Int): Boolean =
        threshold > 0 && unchangedStreak >= threshold
}
