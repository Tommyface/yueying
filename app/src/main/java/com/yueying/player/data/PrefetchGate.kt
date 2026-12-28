package com.yueying.player.data

/**
 * 下一集预取门控（S 批，评审 #8）。
 *
 * 问题：旧逻辑固定 delay 6 秒就预解析下一集 + 预载分片，不看当前集
 * 缓冲/暂停/计量网络，弱网时与当前集抢带宽导致再缓冲；预取结果
 * 复用只看 4 分钟年龄，不查流 expiresAt，过期地址被顶替使用。
 *
 * 门控：READY 且正在播放、无再缓冲、已缓冲领先 ≥12 秒、非计量
 * 网络才预取（解析+分片预载）；临近片尾（剩余 ≤15 秒）时只做
 * 地址预解析（小请求）不预载分片，避免与片尾缓冲抢带宽；
 * 计量网络一律不预取（切集时按需取流）；等待超时放弃，
 * 预取太晚的结果切集时也已过期。
 *
 * 纯逻辑，单测见 PrefetchGateTest。
 */
object PrefetchGate {
    enum class Decision { WAIT, PREFETCH, RESOLVE_ONLY, GIVE_UP }

    /** 已缓冲领先量门槛：当前集至少攒够这么多才分带宽给下一集。 */
    const val MIN_BUFFERED_AHEAD_MS = 12_000L
    /** 剩余时长低于此值：只预解析地址，不预载分片。 */
    const val RESOLVE_ONLY_REMAINING_MS = 15_000L
    /** 最长等待：超过放弃预取（切集按需取流）。 */
    const val MAX_WAIT_MS = 90_000L
    /** 复用预取结果时，流过期时间至少还要剩这么久。 */
    const val EXPIRY_MARGIN_MS = 30_000L
    /** 预取结果最大复用年龄（与旧逻辑一致）。 */
    const val MAX_REUSE_AGE_MS = 240_000L

    fun decide(
        isPlaying: Boolean,
        buffering: Boolean,
        bufferedAheadMs: Long,
        remainingMs: Long, // <=0 表示时长未知
        metered: Boolean,
        waitedMs: Long,
    ): Decision {
        if (metered) return Decision.GIVE_UP
        if (waitedMs > MAX_WAIT_MS) return Decision.GIVE_UP
        // 暂停/缓冲中：等播放稳定。临近片尾也等——暂停时预取无意义，
        // 用户可能直接退出；缓冲中更不能抢带宽。
        if (!isPlaying || buffering) return Decision.WAIT
        if (remainingMs in 1..RESOLVE_ONLY_REMAINING_MS) {
            return Decision.RESOLVE_ONLY
        }
        return if (bufferedAheadMs >= MIN_BUFFERED_AHEAD_MS) {
            Decision.PREFETCH
        } else {
            Decision.WAIT
        }
    }

    /**
     * 预取结果能否复用：目标一致由调用方校验，这里查年龄与过期。
     * expiresAt 为 null（源未声明过期）只看年龄；声明了则必须
     * 距过期 > [EXPIRY_MARGIN_MS]，防切集后立刻 403/失效。
     */
    fun reusable(fetchedAtMs: Long, expiresAtMs: Long?, nowMs: Long): Boolean {
        if (nowMs - fetchedAtMs >= MAX_REUSE_AGE_MS) return false
        if (expiresAtMs != null && expiresAtMs - nowMs <= EXPIRY_MARGIN_MS) {
            return false
        }
        return true
    }
}
