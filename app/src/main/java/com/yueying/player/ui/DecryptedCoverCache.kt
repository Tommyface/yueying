package com.yueying.player.ui

/**
 * 解密后封面字节内存缓存（P1-25 自 MainActivity 抽出，P2-27 记账）：
 * 32MB LRU，滚动回收不重复下载解密。字节与 Coil 解码位图并存，
 * 容量记账单列一类，一键清理时 evictAll。
 */
object DecryptedCoverCache {
    const val MAX_BYTES = 32L * 1024 * 1024

    val cache = object : android.util.LruCache<String, ByteArray>(32 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int =
            maxOf(1, value.size / 1024)
    }

    /** 当前占用字节（LruCache.size 单位为 KB，与 sizeOf 口径一致）。 */
    fun bytes(): Long = cache.size().toLong() * 1024

    fun count(): Int = cache.snapshot().size

    fun clear() = cache.evictAll()
}
