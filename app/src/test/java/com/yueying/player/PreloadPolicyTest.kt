package com.yueying.player

import com.yueying.player.data.PreloadPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/** 批次B单测：DefaultPreloadManager 预缓存策略映射
 *  （N+1 前 3 秒 / N+2 清单+首片 / 计量与临近片尾降级）。 */
class PreloadPolicyTest {

    @Test fun fullPrefetchCachesNext3sAndNext2FirstSegment() {
        assertEquals(PreloadPolicy.Target.CACHE_3S,
            PreloadPolicy.target(1, metered = false, resolveOnly = false))
        assertEquals(PreloadPolicy.Target.CACHE_FIRST_SEGMENT,
            PreloadPolicy.target(2, metered = false, resolveOnly = false))
    }

    @Test fun meteredDowngradesToManifestOnly() {
        // 计量网络绝不下分片：N+1 只预备清单，N+2 不做
        assertEquals(PreloadPolicy.Target.SOURCE_PREPARED,
            PreloadPolicy.target(1, metered = true, resolveOnly = false))
        assertEquals(PreloadPolicy.Target.NONE,
            PreloadPolicy.target(2, metered = true, resolveOnly = false))
    }

    @Test fun nearEndResolveOnlyPreparesManifestOnly() {
        // 临近片尾不抢带宽：N+1 只预备清单，N+2 不做
        assertEquals(PreloadPolicy.Target.SOURCE_PREPARED,
            PreloadPolicy.target(1, metered = false, resolveOnly = true))
        assertEquals(PreloadPolicy.Target.NONE,
            PreloadPolicy.target(2, metered = false, resolveOnly = true))
    }

    @Test fun otherDistancesNeverPreload() {
        for (d in listOf(-1, 0, 3, 10)) {
            assertEquals(PreloadPolicy.Target.NONE,
                PreloadPolicy.target(d, metered = false, resolveOnly = false))
        }
    }
}
