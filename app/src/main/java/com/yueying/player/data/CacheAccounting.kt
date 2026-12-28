package com.yueying.player.data

import android.content.Context
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.db.CacheMetaEntity
import com.yueying.player.data.db.LocalSearchStore
import com.yueying.player.ui.MediaCache
import java.io.File

/**
 * cache_meta 容量记账与一键清理（P2-27）。
 *
 * 记账口径：诊断页打开/点「刷新记账」时扫描各缓存实际占用，
 * 回填 cache_meta 表（每类一行），页面读表展示；不做后台定时
 * 扫描（用户否决保活类方案，且占用只在诊断时有意义）。
 *
 * 可清理（派生缓存，删了可重建）：分片缓存、列表/详情快照、
 * Coil 磁盘/内存、解密封面字节、内存三级缓存、本地索引派生行。
 * 不可清理（用户数据）：数据库（收藏/历史/搜索/分组）、规则包、
 * 订阅/手动源/播放列表配置——只记账展示，一键清理永不触碰。
 * 清理跨两模式（缓存本就跨模式共用，同既有「清空分片缓存」），
 * UI 文案明示；收藏/历史标题不因清缓存消失，本地搜索仍可搜。
 *
 * 全部方法 IO 线程调用；单类扫描/清理失败不阻断其余类。
 */
object CacheAccounting {

    data class ClearResult(val freedBytes: Long, val rows: List<CacheMetaEntity>)

    fun formatBytes(bytes: Long): String = when {
        bytes <= 0 -> "0"
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> "${bytes / 1024}KB"
        bytes < 1024L * 1024 * 1024 ->
            String.format(java.util.Locale.US, "%.1fMB", bytes / 1048576.0)
        else -> String.format(java.util.Locale.US, "%.2fGB",
            bytes / 1073741824.0)
    }

    private fun dirBytes(dir: File): Pair<Long, Int> {
        if (!dir.exists()) return 0L to 0
        var bytes = 0L
        var count = 0
        dir.walkTopDown().forEach {
            if (it.isFile) { bytes += it.length(); count++ }
        }
        return bytes to count
    }

    /** 扫描全部类别并回填 cache_meta，返回按占用降序的行。 */
    fun refresh(context: Context): List<CacheMetaEntity> {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val rows = mutableListOf<CacheMetaEntity>()
        fun row(
            key: String, category: String, bytes: Long, count: Int,
            limit: Long = 0, clearable: Boolean, note: String? = null,
        ) {
            rows += CacheMetaEntity(key, category, bytes, count, limit,
                clearable, note, now)
        }

        // 分片缓存（SimpleCache，LRU 上限）
        runCatching {
            val info = MediaCache.cacheInfo()
            row("media", "分片缓存", MediaCache.diskBytes(app),
                info?.second ?: 0, MediaCache.MAX_BYTES, true,
                "播放分片，LRU 自动淘汰")
        }
        // 列表/详情快照
        runCatching {
            val st = SnapshotStore.stats(app)
            row("snapshots", "列表快照", st[0], st[1].toInt(), 0, true,
                "每源首页，24h 过期")
            row("detail_snapshots", "详情快照", st[2], st[3].toInt(), 0, true,
                "上限 500 份，7 天过期")
        }
        // Coil 磁盘/内存（M 批 #18 自定义 ImageLoader，共享连接池）
        runCatching {
            val loader = com.yueying.player.ui.CoverLoader.get(app)
            loader.diskCache?.let { disk ->
                row("coil_disk", "封面磁盘缓存", disk.size, 0, disk.maxSize,
                    true, "covers 目录，上限 128MB")
            }
            loader.memoryCache?.let { mem ->
                row("coil_memory", "封面内存缓存", mem.size.toLong(),
                    mem.keys.size, mem.maxSize.toLong(), true,
                    "解码位图，按档位收敛")
            }
        }
        // 解密封面字节已退役（M 批 #18）：解密走拦截器，字节只进 Coil 缓存
        // 内存三级缓存（条目数口径，字节不估算）
        runCatching {
            val count = AppCache.detail.size + AppCache.article.size +
                AppCache.stream.size
            row("app_cache", "详情/图文/播放地址缓存", 0, count, 0, true,
                "内存 TTL 缓存，仅条目数")
        }
        // 本地目录库：手动更新的存量数据，不随一键清理删除
        // （清理在目录库页单独确认，只清当前模式）
        runCatching {
            val dbFile = app.getDatabasePath("catalog.db")
            var bytes = if (dbFile.exists()) dbFile.length() else 0L
            listOf("-wal", "-shm").forEach {
                val f = File(dbFile.path + it)
                if (f.exists()) bytes += f.length()
            }
            row("catalog", "本地目录库", bytes, 0, 0, false,
                "手动更新存量，不随一键清理删除")
        }
        // 本地搜索索引（派生行可清，收藏/历史行保留）
        runCatching {
            val (count, bytes) = LocalSearchStore.stats(app)
            row("local_index", "本地搜索索引", bytes, count, 0, true,
                "FTS5 索引估算，清派生行保留收藏/历史")
        }
        // 用户数据：只记账不清理
        runCatching {
            val dbFile = app.getDatabasePath("yueying.db")
            var bytes = if (dbFile.exists()) dbFile.length() else 0L
            listOf("-wal", "-shm").forEach {
                val f = File(dbFile.path + it)
                if (f.exists()) bytes += f.length()
            }
            row("database", "用户数据库", bytes, 0, 0, false,
                "收藏/历史/搜索/分组，不清理")
        }
        runCatching {
            var bytes = 0L
            var count = 0
            val filesDir = app.filesDir
            listOf("rules", "playlists").forEach { name ->
                val (b, c) = dirBytes(File(filesDir, name))
                bytes += b; count += c
            }
            filesDir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.startsWith("tvbox_") ||
                        f.name.startsWith("custom_sources") ||
                        f.name.startsWith("local_rules"))) {
                    bytes += f.length(); count++
                }
            }
            row("config", "规则/订阅/手动源配置", bytes, count, 0, false,
                "用户配置，不清理")
        }

        runCatching {
            val wdb = AppDatabase.get(app).openHelper.writableDatabase
            wdb.beginTransaction()
            try {
                wdb.execSQL("DELETE FROM cache_meta")
                val stmt = wdb.compileStatement(
                    "INSERT OR REPLACE INTO `cache_meta` (`key`,`category`,`bytes`," +
                        "`itemCount`,`limitBytes`,`clearable`,`note`,`updatedAt`) " +
                        "VALUES (?,?,?,?,?,?,?,?)")
                for (r in rows) {
                    stmt.bindString(1, r.key); stmt.bindString(2, r.category)
                    stmt.bindLong(3, r.bytes); stmt.bindLong(4, r.itemCount.toLong())
                    stmt.bindLong(5, r.limitBytes)
                    stmt.bindLong(6, if (r.clearable) 1 else 0)
                    if (r.note == null) stmt.bindNull(7)
                    else stmt.bindString(7, r.note)
                    stmt.bindLong(8, r.updatedAt)
                    stmt.executeInsert(); stmt.clearBindings()
                }
                wdb.setTransactionSuccessful()
            } finally {
                wdb.endTransaction()
            }
        }
        return rows.sortedByDescending { it.bytes }
    }

    /**
     * 一键清理全部可清理缓存（跨两模式），返回释放字节与清理后
     * 记账。顺序：先内存后磁盘，快照清理连带索引派生行与游标；
     * 分片缓存正在播放时被锁 span 可能残留（同 MediaCache 口径）。
     */
    fun clearAll(context: Context): ClearResult {
        val app = context.applicationContext
        val before = refresh(app).filter { it.clearable }.sumOf { it.bytes }
        runCatching { AppCache.clearAll() }
        runCatching {
            val loader = com.yueying.player.ui.CoverLoader.get(app)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }
        runCatching { SnapshotStore.clearAll(app) }
        runCatching { LocalSearchStore.clearDerived(app) }
        runCatching { MediaCache.clear(app) }
        val rows = refresh(app)
        val after = rows.filter { it.clearable }.sumOf { it.bytes }
        return ClearResult((before - after).coerceAtLeast(0), rows)
    }
}
