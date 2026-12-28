package com.yueying.player.data

/**
 * 源健康评分 + 冷却（P2-25）：诊断打点（sourceCall 成败）落 Room
 * sources 表健康列（okCount/failCount/lastOkAt/lastFailAt，P1-7 预留），
 * 本文件只放纯逻辑（评分/冷却/衰减/排序），单测可离线跑。
 *
 * 计数语义：衰减计数而非终身累计——成功时 failCount 减半、失败时
 * okCount 减半（上限 [MAX_COUNT]），使评分对近期状态敏感：好源连败
 * 快速降权，坏源恢复后几次成功即可爬回，不被历史包袱永久压底。
 * 会话内逐源成功/失败次数仍由 Diagnostics 内存统计（诊断页分开显示）。
 *
 * 冷却：连续失败 >= [COOLDOWN_THRESHOLD] 进入冷却，时长 5 分钟起
 * 逐次翻倍、上限 60 分钟（自最近失败时刻起算）。冷却只是降权排序
 * （选源抽屉组内靠后、全源/换源搜索最后执行），不禁用：手动选源
 * 照常可用，成功一次即清连败退出冷却。
 */
data class SourceHealth(
    val okCount: Int = 0,
    val failCount: Int = 0,
    val lastOkAt: Long = 0,
    val lastFailAt: Long = 0,
    /** 连续失败数：进程内精确计数；落库无此列，重启后由 [fromStored] 近似。 */
    val consecutiveFails: Int = 0,
) {
    val isUnknown: Boolean get() = okCount == 0 && failCount == 0

    /** 冷却截止时刻（0=未冷却）；连败未达阈值恒 0。 */
    fun cooldownUntil(): Long {
        if (consecutiveFails < COOLDOWN_THRESHOLD || lastFailAt <= 0) return 0
        val doublings = (consecutiveFails - COOLDOWN_THRESHOLD).coerceAtMost(4)
        val duration = (COOLDOWN_BASE_MS shl doublings).coerceAtMost(COOLDOWN_MAX_MS)
        return lastFailAt + duration
    }

    fun isCooling(now: Long): Boolean = cooldownUntil() > now

    /** 剩余冷却毫秒（未冷却 0），UI 显示用。 */
    fun cooldownLeftMs(now: Long): Long = (cooldownUntil() - now).coerceAtLeast(0)

    /**
     * 健康分 0..100：贝叶斯平滑成功率（先验 70%、权重 10，未测源=70
     * 中性，不抢好源位也不垫底）- 连败惩罚（每次 8 分、上限 32）；
     * 1 小时内成功过 +5；冷却中封顶 20，确保排序沉底。
     */
    fun score(now: Long): Int {
        if (isUnknown) return UNKNOWN_SCORE
        var s = (okCount + 7) * 100 / (okCount + failCount + 10)
        s -= (consecutiveFails * 8).coerceAtMost(32)
        if (lastOkAt > lastFailAt && now - lastOkAt in 0 until RECENT_OK_MS) s += 5
        if (isCooling(now)) s = minOf(s, COOLDOWN_SCORE_CAP)
        return s.coerceIn(0, 100)
    }

    /**
     * 诊断页低分提示判定（阶段三）：已测且冷却中或健康分低于
     * [LOW_SCORE_HINT_THRESHOLD] 时提示「换同类插件/订阅源或等
     * 规则包更新」。未测源（中性 70 分）不提示，避免新源误报。
     */
    fun needsReplacementHint(now: Long): Boolean =
        !isUnknown && (isCooling(now) || score(now) < LOW_SCORE_HINT_THRESHOLD)

    /** 记录一次成败后的新健康状态（衰减计数 + 连败增减）。 */
    fun recorded(ok: Boolean, now: Long): SourceHealth = if (ok) copy(
        okCount = (okCount + 1).coerceAtMost(MAX_COUNT),
        failCount = failCount / 2,
        lastOkAt = now,
        consecutiveFails = 0,
    ) else copy(
        okCount = okCount / 2,
        failCount = (failCount + 1).coerceAtMost(MAX_COUNT),
        lastFailAt = now,
        consecutiveFails = consecutiveFails + 1,
    )

    companion object {
        const val UNKNOWN_SCORE = 70
        const val MAX_COUNT = 100
        const val COOLDOWN_THRESHOLD = 3
        const val COOLDOWN_BASE_MS = 5 * 60_000L
        const val COOLDOWN_MAX_MS = 60 * 60_000L
        const val COOLDOWN_SCORE_CAP = 20
        const val RECENT_OK_MS = 60 * 60_000L
        /** 诊断页低分提示阈值（阶段三）：低于此分建议换源/等更新。 */
        const val LOW_SCORE_HINT_THRESHOLD = 40

        /**
         * sources 表行 -> 健康状态。连败数无列存储，近似推导：最近一次
         * 是失败时以衰减 failCount 为连败估计（封顶阈值，只判冷却与否、
         * 不夸大时长）；最近成功则连败 0。进程内后续打点在此基础上精确增减。
         */
        fun fromStored(
            okCount: Int, failCount: Int, lastOkAt: Long, lastFailAt: Long,
        ): SourceHealth = SourceHealth(
            okCount, failCount, lastOkAt, lastFailAt,
            consecutiveFails = if (lastFailAt > lastOkAt)
                failCount.coerceAtMost(COOLDOWN_THRESHOLD) else 0,
        )
    }
}

/**
 * 按健康降权排序（稳定排序，同分保持原序）：冷却源沉底，其余健康分
 * 高者优先；无健康记录按未测中性分参与。只排序不剔除。
 */
fun <T> List<T>.sortedBySourceHealth(
    health: Map<String, SourceHealth>,
    now: Long = System.currentTimeMillis(),
    id: (T) -> String,
): List<T> = sortedWith(
    compareBy<T> { health[id(it)]?.isCooling(now) == true }
        .thenByDescending { health[id(it)]?.score(now) ?: SourceHealth.UNKNOWN_SCORE }
)
