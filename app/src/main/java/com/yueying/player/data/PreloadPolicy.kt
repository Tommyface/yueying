package com.yueying.player.data

/**
 * 下一集预缓存策略（批次B）：DefaultPreloadManager 的
 * TargetPreloadStatusControl 只做「距离 -> 目标状态」映射，
 * 映射规则抽成纯逻辑在此，单测覆盖（PreloadPolicyTest），
 * Media3 类型只出现在 ui/NextEpisodePreloader 的薄适配层。
 *
 * 与现有双预取的协调（不冲突、不重复下载）：
 * - 第一重「地址预解析」不变：PrefetchGate 门控通过后
 *   resolveOutcome 预解析 N+1（结果供切集复用、查过期）；
 * - 第二重原为 MediaCache 手写 CacheWriter 预载前 3 个分片，
 *   本批换成 DefaultPreloadManager 磁盘预缓存（specifiedRange
 *   Cached 写同一 SimpleCache），手写预载保留为管理器建不
 *   起来时的兜底，二者同一时刻只跑一个（见 NextEpisodePreloader）；
 * - 新增 N+2：仅在完整预取档（非临近片尾、非计量）才预解析
 *   并预缓存清单+首片，切到 N+1 后它升为 N+1 再补满 3 秒，
 *   首片已在缓存里不重复下载（SimpleCache 按 URL 命中）。
 *
 * 计量网络降级：PrefetchGate 在计量网络直接 GIVE_UP（连地址
 * 预解析都不做，沿用既有纪律）；若预解析后网络切到计量，
 * 本策略把 N+1 降为只预备清单（SOURCE_PREPARED，几 KB）、
 * N+2 不做，绝不在计量网络下分片。
 */
object PreloadPolicy {

    enum class Target {
        /** 磁盘预缓存前 3 秒（N+1 完整档）。 */
        CACHE_3S,

        /** 磁盘预缓存清单+首片（N+2：缓存 1 秒范围，HLS 实际
         *  落盘覆盖该范围的首个分片+key/init，清单随之解析）。 */
        CACHE_FIRST_SEGMENT,

        /** 只预备源（拉清单解析，不下分片）：临近片尾/计量降级。 */
        SOURCE_PREPARED,

        /** 不预缓存。 */
        NONE,
    }

    const val NEXT_CACHE_MS = 3_000L
    const val NEXT2_CACHE_MS = 1_000L

    /**
     * @param distance 与当前集的距离（1=N+1，2=N+2，其余不做；
     *   已播集不回头预缓存，续播/回退靠 SimpleCache 既有分片）
     * @param metered 当前是否计量网络
     * @param resolveOnly PrefetchGate 的临近片尾档（只预解析
     *   地址、不抢片尾带宽下分片）
     */
    fun target(distance: Int, metered: Boolean,
               resolveOnly: Boolean): Target = when {
        distance == 1 && metered -> Target.SOURCE_PREPARED
        distance == 1 && resolveOnly -> Target.SOURCE_PREPARED
        distance == 1 -> Target.CACHE_3S
        distance == 2 && !metered && !resolveOnly ->
            Target.CACHE_FIRST_SEGMENT
        else -> Target.NONE
    }
}
