package com.yueying.player.data

/**
 * 竖滑刷剧流纯策略（批次C）：窗口调度 / 模式隔离 / 锁定跳过 /
 * 集内推进 / 续播钳制全部抽成无 Android 依赖的纯函数，单测覆盖
 * （FeedPolicyTest）；UI 层（ui/FeedScreen）只做薄适配，不另写
 * 一套判定。
 *
 * 窗口口径（路线图批次C）：预加载窗口 [-1, +2]（取流提前量 +
 * DefaultPreloadManager 磁盘预缓存），播放器实例只保留
 * [-1, 0, +1] 三个（+2 只预缓存不占硬解会话，串行 prepare 防
 * 并发硬解冲突）；低端机降为播放器 [0, +1]、预加载 [0, +1]。
 * 离开窗口的页立即停音频并释放（防声音拖尾/解码器泄漏）。
 *
 * 隔离口径与现有链路完全一致，不发明新规则：
 * - 源级：调用方传 HomeScreen.visibleFor(adultMode) 算出的可见
 *   源名单（分组修正 > AdultSourceIds > 自动识别，fail-closed），
 *   不在名单内的源（未知/已删/另一模式）一律不可见；
 * - 条目级：目录库 adultHint 与 CatalogSql.adultHintClause 同
 *   口径——普通模式排除显式成人（hint=true），成人模式排除
 *   显式普通（hint=false），未知（null）随源级名单走。
 */
object FeedPolicy {

    /** 预加载窗口（取流 + 磁盘预缓存）相对当前页的下标集合。 */
    fun preloadWindow(current: Int, size: Int,
                      lowEnd: Boolean): Set<Int> {
        if (size <= 0 || current !in 0 until size) return emptySet()
        val offsets = if (lowEnd) listOf(0, 1) else listOf(-1, 0, 1, 2)
        return offsets.map { current + it }
            .filter { it in 0 until size }.toSet()
    }

    /** 播放器实例保留窗口：+2 只预缓存不建播放器（硬解会话有限）。 */
    fun playerWindow(current: Int, size: Int,
                     lowEnd: Boolean): Set<Int> {
        if (size <= 0 || current !in 0 until size) return emptySet()
        val offsets = if (lowEnd) listOf(0, 1) else listOf(-1, 0, 1)
        return offsets.map { current + it }
            .filter { it in 0 until size }.toSet()
    }

    /**
     * 窗口迁移后应释放的页：此前保留、现在不在播放器窗口内的。
     * 调用方对这些页立即 pause + volume=0 + release。
     */
    fun releasedPages(previousRetained: Set<Int>, current: Int,
                      size: Int, lowEnd: Boolean): Set<Int> =
        previousRetained - playerWindow(current, size, lowEnd)

    /** prepare 串行顺序：当前页最先，其后 +1、-1（+2 不建播放器）。 */
    fun prepareOrder(current: Int, size: Int,
                     lowEnd: Boolean): List<Int> {
        val window = playerWindow(current, size, lowEnd)
        return listOf(current, current + 1, current - 1)
            .filter { it in window }
    }

    /**
     * 条目是否可在当前模式刷剧流出现。visibleSourceIds 必须来自
     * 现有可见性判定（visibleFor），本函数只做名单成员 + 条目级
     * adultHint 的二次收口；未知源不在名单内即 fail-closed。
     */
    fun isVisible(sourceId: String, visibleSourceIds: Set<String>,
                  adultHint: Boolean?, adultMode: Boolean): Boolean {
        if (sourceId.isBlank() || sourceId !in visibleSourceIds) return false
        return if (adultMode) adultHint != false else adultHint != true
    }

    /** 页状态（UI 状态机的纯镜像，跳过判定只看这个）。 */
    enum class PageKind { UNKNOWN, LOADING, READY, LOCKED, FAILED }

    enum class ResolveDecision {
        /** 有流，正常播。 */
        PLAY,
        /** 锁定/需登录：不播预览，标记后跳过（不绕付费/登录）。 */
        SKIP_LOCKED,
        /** 取流/详情失败：标记后自动滑下一条并轻提示。 */
        SKIP_FAILED,
    }

    fun resolveDecision(hasStream: Boolean, locked: Boolean): ResolveDecision =
        when {
            hasStream -> ResolveDecision.PLAY
            locked -> ResolveDecision.SKIP_LOCKED
            else -> ResolveDecision.SKIP_FAILED
        }

    /**
     * 从 [from] 起向后找第一页未被标记跳过的页（LOCKED/FAILED
     * 跳过，UNKNOWN/LOADING/READY 可停）。找不到返回 -1，调用方
     * 应先加载更多或停在当前页提示，绝不回头循环跳。
     */
    fun nextPlayableIndex(kinds: List<PageKind>, from: Int): Int {
        var i = from.coerceAtLeast(0)
        while (i < kinds.size) {
            if (kinds[i] != PageKind.LOCKED &&
                kinds[i] != PageKind.FAILED) return i
            i++
        }
        return -1
    }

    enum class Advance { NEXT_EPISODE, NEXT_ITEM, STAY_END }

    /** 集内播完：有下一集先连播下一集，否则滑下一部；到底停住。 */
    fun onEpisodeEnded(episodeIndex: Int, episodeCount: Int,
                       hasNextItem: Boolean): Advance = when {
        episodeCount > 0 && episodeIndex + 1 < episodeCount ->
            Advance.NEXT_EPISODE
        hasNextItem -> Advance.NEXT_ITEM
        else -> Advance.STAY_END
    }

    /**
     * 续播钳制（与详情页 PlayPage 同口径 P1-18）：接近片尾
     * （剩 <10s 或已看 >95%）从 0 开始，防重进即跳下一集。
     */
    fun resumeMs(positionMs: Long, durationMs: Long): Long =
        if (durationMs > 0 &&
            (positionMs > durationMs - 10_000 ||
                positionMs > durationMs * 95 / 100)) 0L
        else positionMs.coerceAtLeast(0L)

    /** 接近底部触发分页续接（当前页距末尾 ≤3 页）。 */
    fun shouldLoadMore(current: Int, size: Int,
                       threshold: Int = 3): Boolean =
        size > 0 && current >= size - 1 - threshold.coerceAtLeast(0)

    /**
     * 分页合并去重：已有键保留原序，新页只追加未见键（同剧多页
     * 重复出现不重复进流，Pager 下标不漂移）。
     */
    fun <T> mergeDedup(existing: List<T>, incoming: List<T>,
                       key: (T) -> String): List<T> {
        val seen = existing.mapTo(HashSet()) { key(it) }
        val out = existing.toMutableList()
        for (item in incoming) {
            if (seen.add(key(item))) out += item
        }
        return out
    }

    /**
     * 多源交错聚合：各源列表轮流取一条，避免流前段全是同一源。
     * 入参顺序即源优先级（调用方已按健康/可见序排好）。
     */
    fun <T> interleave(lists: List<List<T>>): List<T> {
        val out = mutableListOf<T>()
        var round = 0
        while (true) {
            var added = false
            for (list in lists) {
                if (round < list.size) {
                    out += list[round]; added = true
                }
            }
            if (!added) return out
            round++
        }
    }
}
