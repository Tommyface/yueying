package com.yueying.player.data

/**
 * 播放恢复预算（P1-20 逻辑抽出，P1-17 单测覆盖）：每集一个实例。
 *
 * 候选顺序固定：备用流（逐个未试过的）→ 备用线路（逐个未试过的）→
 * 重新取址（一次）→ 预算耗尽停。退避按已尝试次数取 1/3/6 秒，
 * 超出后恒 6 秒。手动切集/切流/切线路由 UI 取消恢复 Job 并换新实例
 * （stateKey 变化），本类只管「下一步试什么」，不碰播放器与协程。
 */
class RecoveryBudget {

    sealed interface Decision {
        /** 切到同集第 [streamIndex] 条备用流，切换前退避 [backoffMs]。 */
        data class AltStream(val streamIndex: Int, val backoffMs: Long) : Decision
        /** 切到第 [lineIndex] 条备用线路，切换前退避 [backoffMs]。 */
        data class AltLine(val lineIndex: Int, val backoffMs: Long) : Decision
        /** 绕过缓存重新取址，取址前退避 [backoffMs]。 */
        data class Refresh(val backoffMs: Long) : Decision
        /** 候选全部试完，停止自动恢复，提示手动重试。 */
        data object Exhausted : Decision
    }

    private val triedStreamUrls = mutableSetOf<String>()
    private val triedLineIndices = mutableSetOf<Int>()
    private var triedRefresh = false

    /** 已消耗的恢复尝试次数（退避档位依据）。 */
    var attempt: Int = 0
        private set

    /**
     * 取下一步恢复动作并记账（选中的候选立即标记已试，防重复烧预算）。
     * @param streamUrls 当前集全部流地址（按下标）
     * @param currentStreamIndex 当前流下标
     * @param currentUrl 当前正在播的地址（与备用流同址不算候选）
     * @param lineCount 线路总数
     * @param currentLineIndex 当前线路下标
     */
    fun next(
        streamUrls: List<String>,
        currentStreamIndex: Int,
        currentUrl: String,
        lineCount: Int,
        currentLineIndex: Int,
    ): Decision {
        val backoffMs = backoffFor(attempt)
        val altStream = streamUrls.indices.firstOrNull {
            it != currentStreamIndex && streamUrls[it] != currentUrl &&
                streamUrls[it] !in triedStreamUrls
        }
        if (altStream != null) {
            triedStreamUrls += streamUrls[altStream]
            attempt++
            return Decision.AltStream(altStream, backoffMs)
        }
        val altLine = (0 until lineCount).firstOrNull {
            it != currentLineIndex && it !in triedLineIndices
        }
        if (altLine != null) {
            triedLineIndices += altLine
            attempt++
            return Decision.AltLine(altLine, backoffMs)
        }
        if (!triedRefresh) {
            triedRefresh = true
            attempt++
            return Decision.Refresh(backoffMs)
        }
        return Decision.Exhausted
    }

    companion object {
        /** 退避阶梯 1/3/6 秒（P1-20），第 4 次起恒 6 秒。 */
        fun backoffFor(attempt: Int): Long =
            listOf(1_000L, 3_000L, 6_000L).getOrElse(attempt) { 6_000L }
    }
}
