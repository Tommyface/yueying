package com.yueying.player.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import com.yueying.player.data.SnapshotStore
import com.yueying.player.domain.model.ContentType
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.data.safeBoolean

/**
 * 本地全库搜索索引（P2-26）：local_items 内容表 + local_items_fts
 * FTS5 虚拟表（rowid 对齐，手写同步，见 AppDatabase 头注为何不用
 * @Fts5 注解）。索引来源：列表/详情快照（SnapshotStore 写入时钩入）、
 * 收藏（UserDataStore.saveFavorites 钩入）、历史（首次本地搜索时
 * ensureIndexed 同步，播放进度每 5 秒落盘不逐笔索引）。
 *
 * 模式隔离：索引本身跨模式存储（与收藏/历史表同口径），搜索结果
 * 由 UI 按源当前分组 fail-closed 过滤（isAdultId），本层不放行。
 * 全部方法同步直查 openHelper（同 UserDataStore 先例），调用方
 * 须在 IO 线程；失败一律 runCatching 吞掉，索引永不拖垮主流程。
 */
object LocalSearchStore {
    private const val SEP = "\u001F"
    private const val MAX_ROWS = 20_000
    private const val PREF_BACKFILLED = "local_index_backfilled_v3"

    enum class Origin(val value: String) {
        SNAPSHOT("snapshot"), DETAIL("detail"),
        FAVORITE("favorite"), HISTORY("history"),
    }

    data class Hit(
        val item: Item,
        val adult: Boolean?,
        val fromFavorite: Boolean,
        val fromHistory: Boolean,
        val origin: String,
        val updatedAt: Long,
    )

    fun key(sourceId: String, rawId: String) = "$sourceId$SEP$rawId"

    private fun db(context: Context) = AppDatabase.get(context).openHelper

    /** FTS 表形态：5=FTS5（有 bm25），4=FTS4 降级，0=无 FTS 走 LIKE。 */
    private fun ftsVersion(wdb: SupportSQLiteDatabase): Int = runCatching {
        wdb.query(
            "SELECT sql FROM sqlite_master WHERE type='table' " +
                "AND name='local_items_fts'", emptyArray<Any?>(),
        ).use { c ->
            if (!c.moveToFirst()) 0
            else {
                val sql = c.getString(0)?.lowercase() ?: ""
                when {
                    "fts5" in sql -> 5
                    "fts4" in sql -> 4
                    else -> 0
                }
            }
        }
    }.getOrDefault(0)

    // ---------- 索引写入 ----------

    /**
     * 批量索引条目（同事务）：内容表合并 upsert + FTS 行同步。
     * 合并口径：标题/封面/类型以新值为准（封面为空保留旧值），
     * alias 非空才覆盖，收藏/历史标记只增不减，origin 不被
     * snapshot 降级覆盖 favorite/history/detail，adult 已知才覆盖。
     */
    fun indexItems(
        context: Context, items: List<Item>, origin: Origin,
        adult: Boolean? = null, aliasOf: (Item) -> String? = { it.subtitle },
    ) {
        val valid = items.filter {
            it.ref.sourceId.isNotBlank() && it.ref.rawId.isNotBlank() &&
                it.title.isNotBlank()
        }
        if (valid.isEmpty()) return
        runCatching {
            val wdb = db(context).writableDatabase
            val now = System.currentTimeMillis()
            val fts = ftsVersion(wdb)
            wdb.beginTransaction()
            try {
                for (item in valid) {
                    val k = key(item.ref.sourceId, item.ref.rawId)
                    val alias = aliasOf(item)?.trim()?.take(300) ?: ""
                    wdb.execSQL(
                        "INSERT OR IGNORE INTO `local_items` (`key`,`sourceId`,`rawId`," +
                            "`title`,`alias`,`pinyin`,`coverUrl`,`type`,`origin`,`adult`," +
                            "`fromFavorite`,`fromHistory`,`updatedAt`) " +
                            "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        arrayOf<Any?>(
                            k, item.ref.sourceId, item.ref.rawId, item.title, alias,
                            LocalSearchText.pinyinInitials(item.title), item.coverUrl,
                            item.type.name, origin.value,
                            adult?.let { if (it) 1 else 0 },
                            if (origin == Origin.FAVORITE) 1 else 0,
                            if (origin == Origin.HISTORY) 1 else 0, now,
                        ),
                    )
                    wdb.execSQL(
                        "UPDATE `local_items` SET `title`=?, `pinyin`=?, " +
                            "`coverUrl`=COALESCE(?, `coverUrl`), `type`=?, " +
                            "`alias`=CASE WHEN ? <> '' THEN ? ELSE `alias` END, " +
                            "`origin`=CASE WHEN ?='snapshot' AND `origin` <> 'snapshot' " +
                            "THEN `origin` ELSE ? END, " +
                            "`adult`=COALESCE(?, `adult`), " +
                            "`fromFavorite`=MAX(`fromFavorite`, ?), " +
                            "`fromHistory`=MAX(`fromHistory`, ?), `updatedAt`=? " +
                            "WHERE `key`=?",
                        arrayOf<Any?>(
                            item.title, LocalSearchText.pinyinInitials(item.title),
                            item.coverUrl, item.type.name, alias, alias,
                            origin.value, origin.value,
                            adult?.let { if (it) 1 else 0 },
                            if (origin == Origin.FAVORITE) 1 else 0,
                            if (origin == Origin.HISTORY) 1 else 0, now, k,
                        ),
                    )
                    if (fts > 0) syncFtsRow(wdb, k)
                }
                pruneLocked(wdb, fts)
                wdb.setTransactionSuccessful()
            } finally {
                wdb.endTransaction()
            }
        }
    }

    /** 收藏整表同步：索引新收藏 + 取消收藏的纯收藏行删除/降标记。 */
    fun indexFavorites(context: Context, rows: List<UserDataStore.FavoriteRow>) {
        runCatching {
            val wdb = db(context).writableDatabase
            val fts = ftsVersion(wdb)
            val keep = rows.map { key(it.sourceId, it.rawId) }.toSet()
            wdb.beginTransaction()
            try {
                // 已取消收藏：纯收藏来源行删掉，其余只清标记
                val stale = wdb.query(
                    "SELECT `key`, rowid, `origin`, `fromHistory` FROM local_items " +
                        "WHERE fromFavorite=1", emptyArray<Any?>(),
                ).use { c ->
                    buildList {
                        while (c.moveToNext()) {
                            if (c.getString(0) !in keep) add(
                                Triple(c.getString(0), c.getLong(1),
                                    c.getString(2) == "favorite" && c.getInt(3) == 0))
                        }
                    }
                }
                for ((k, rowid, pureFavorite) in stale) {
                    if (pureFavorite) {
                        wdb.execSQL("DELETE FROM local_items WHERE `key`=?",
                            arrayOf<Any?>(k))
                        if (fts > 0) wdb.execSQL(
                            "DELETE FROM local_items_fts WHERE rowid=?",
                            arrayOf<Any?>(rowid))
                    } else {
                        wdb.execSQL(
                            "UPDATE local_items SET fromFavorite=0 WHERE `key`=?",
                            arrayOf<Any?>(k))
                    }
                }
                wdb.setTransactionSuccessful()
            } finally {
                wdb.endTransaction()
            }
        }
        // 逐条带各自 adult 标记索引（收藏标记优先于源分组判定）
        rows.groupBy { it.adult }.forEach { (adult, group) ->
            indexItems(
                context,
                group.map {
                    Item(ItemRef(it.sourceId, it.rawId), it.title, it.coverUrl)
                },
                Origin.FAVORITE, adult = adult,
            )
        }
    }

    /** 历史同步（ensureIndexed 调用）：每条目取最近一集标题/封面。 */
    private fun indexHistory(context: Context) {
        val rows = runCatching {
            db(context).readableDatabase.query(
                "SELECT sourceId,itemId,title,coverUrl FROM history " +
                    "ORDER BY updatedAt DESC LIMIT 1000", emptyArray<Any?>(),
            ).use { c ->
                buildList {
                    while (c.moveToNext()) add(
                        Item(
                            ItemRef(c.getString(0), c.getString(1)),
                            c.getString(2),
                            if (c.isNull(3)) null else c.getString(3),
                        ))
                }
            }
        }.getOrDefault(emptyList())
        indexItems(context, rows.distinctBy { key(it.ref.sourceId, it.ref.rawId) },
            Origin.HISTORY)
    }

    /**
     * 历史删除/清空后同步索引标记：history 表已无此条目的行清
     * fromHistory，纯历史来源行删除（同 indexFavorites 口径）。
     * 旧逻辑只增不减，清完历史本地搜索仍把条目标成「历史」且
     * clearDerived 也清不掉（fromHistory=1 被当用户数据保留）。
     */
    fun indexHistoryFlags(context: Context) {
        runCatching {
            val wdb = db(context).writableDatabase
            val fts = ftsVersion(wdb)
            wdb.beginTransaction()
            try {
                val stale = wdb.query(
                    "SELECT li.`key`, li.rowid, li.origin, li.fromFavorite " +
                        "FROM local_items li WHERE li.fromHistory=1 AND NOT EXISTS (" +
                        "SELECT 1 FROM history h WHERE h.sourceId=li.sourceId " +
                        "AND h.itemId=li.rawId)", emptyArray<Any?>(),
                ).use { c ->
                    buildList {
                        while (c.moveToNext()) add(Triple(
                            c.getString(0), c.getLong(1),
                            c.getString(2) == "history" && c.getInt(3) == 0))
                    }
                }
                for ((k, rowid, pureHistory) in stale) {
                    if (pureHistory) {
                        wdb.execSQL("DELETE FROM local_items WHERE `key`=?",
                            arrayOf<Any?>(k))
                        if (fts > 0) wdb.execSQL(
                            "DELETE FROM local_items_fts WHERE rowid=?",
                            arrayOf<Any?>(rowid))
                    } else {
                        wdb.execSQL(
                            "UPDATE local_items SET fromHistory=0 WHERE `key`=?",
                            arrayOf<Any?>(k))
                    }
                }
                wdb.setTransactionSuccessful()
            } finally {
                wdb.endTransaction()
            }
        }
    }

    /** 同步单行 FTS（rowid 对齐内容表，先删后插保最新分词）。 */
    private fun syncFtsRow(wdb: SupportSQLiteDatabase, k: String) {
        wdb.query(
            "SELECT rowid,title,alias,pinyin FROM local_items WHERE `key`=?",
            arrayOf<Any?>(k),
        ).use { c ->
            if (!c.moveToFirst()) return
            val rowid = c.getLong(0)
            wdb.execSQL("DELETE FROM local_items_fts WHERE rowid=?",
                arrayOf<Any?>(rowid))
            wdb.execSQL(
                "INSERT INTO local_items_fts(rowid,title,alias,pinyin) " +
                    "VALUES (?,?,?,?)",
                arrayOf<Any?>(
                    rowid, LocalSearchText.spacedForFts(c.getString(1)),
                    LocalSearchText.spacedForFts(c.getString(2)), c.getString(3),
                ),
            )
        }
    }

    /** 容量上限：超 MAX_ROWS 淘汰最旧的非收藏/非历史行（连 FTS 行）。 */
    private fun pruneLocked(wdb: SupportSQLiteDatabase, fts: Int) {
        val count = wdb.query("SELECT COUNT(*) FROM local_items",
            emptyArray<Any?>()).use { c -> if (c.moveToFirst()) c.getLong(0) else 0 }
        if (count <= MAX_ROWS) return
        val excess = (count - MAX_ROWS).toInt()
        val victims = wdb.query(
            "SELECT rowid FROM local_items WHERE fromFavorite=0 AND fromHistory=0 " +
                "ORDER BY updatedAt ASC LIMIT ?", arrayOf<Any?>(excess),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        for (rowid in victims) {
            wdb.execSQL("DELETE FROM local_items WHERE rowid=?",
                arrayOf<Any?>(rowid))
            if (fts > 0) wdb.execSQL(
                "DELETE FROM local_items_fts WHERE rowid=?",
                arrayOf<Any?>(rowid))
        }
    }

    // ---------- 回填 / 重建 ----------

    /**
     * 首次本地搜索前补齐索引（IO 线程）：收藏/历史每次同步（量小），
     * 快照文件全量扫描只做一次（prefs 标记；之后靠写入钩子增量），
     * 并修复 Migration 回填行缺失的拼音与 FTS 行。
     */
    fun ensureIndexed(context: Context) {
        val app = context.applicationContext
        runCatching {
            // 收藏读失败（null）时跳过同步：装空会把纯收藏索引行全删
            UserDataStore.loadFavoritesStrict(app)?.let { indexFavorites(app, it) }
            indexHistory(app)
            indexHistoryFlags(app)
            val prefs = app.getSharedPreferences("ui", Context.MODE_PRIVATE)
            if (!prefs.safeBoolean(PREF_BACKFILLED, false)) {
                val snapshotItems = SnapshotStore.scanAllItems(app)
                indexItems(app, snapshotItems, Origin.SNAPSHOT)
                rebuildFts(app)
                prefs.edit().putBoolean(PREF_BACKFILLED, true).apply()
            } else {
                repairMissingFts(app)
            }
        }
    }

    /**
     * FTS 全量重建（回填/清理后）：内容表为准，逐行重写分词。
     * FTS 虚拟表本身损坏（malformed）时 DELETE/INSERT 恒抛错、
     * 本地搜索永久为空：删表重建后重试一次（派生表，内容表为准）。
     */
    fun rebuildFts(context: Context) {
        if (rebuildFtsOnce(context)) return
        runCatching {
            val wdb = db(context).writableDatabase
            wdb.execSQL("DROP TABLE IF EXISTS `local_items_fts`")
            SchemaSql.createFts(wdb)
        }
        rebuildFtsOnce(context)
    }

    private fun rebuildFtsOnce(context: Context): Boolean {
        val result = runCatching {
            val wdb = db(context).writableDatabase
            if (ftsVersion(wdb) == 0) {
                // FTS 表缺失（如 KSP 重生成 impl 后新装，createAllTables
                // 不再手写建 FTS）：先补建再重填；设备真无 fts5/fts4
                // 模块时 createFts 静默失败，仍降级 LIKE。
                SchemaSql.createFts(wdb)
                if (ftsVersion(wdb) == 0) return@runCatching
            }
            // 先补拼音（Migration 回填行为空）
            val needPinyin = wdb.query(
                "SELECT `key`,title FROM local_items WHERE pinyin=''",
                emptyArray<Any?>(),
            ).use { c ->
                buildList {
                    while (c.moveToNext()) add(c.getString(0) to c.getString(1))
                }
            }
            wdb.beginTransaction()
            try {
                for ((k, title) in needPinyin) {
                    wdb.execSQL("UPDATE local_items SET pinyin=? WHERE `key`=?",
                        arrayOf<Any?>(LocalSearchText.pinyinInitials(title), k))
                }
                wdb.execSQL("DELETE FROM local_items_fts")
                val rows = wdb.query(
                    "SELECT rowid,title,alias,pinyin FROM local_items",
                    emptyArray<Any?>(),
                ).use { c ->
                    buildList {
                        while (c.moveToNext()) add(
                            listOf<Any?>(c.getLong(0), c.getString(1),
                                c.getString(2), c.getString(3)))
                    }
                }
                val stmt = wdb.compileStatement(
                    "INSERT INTO local_items_fts(rowid,title,alias,pinyin) " +
                        "VALUES (?,?,?,?)")
                for (r in rows) {
                    stmt.bindLong(1, r[0] as Long)
                    stmt.bindString(2,
                        LocalSearchText.spacedForFts(r[1] as String))
                    stmt.bindString(3,
                        LocalSearchText.spacedForFts(r[2] as String))
                    stmt.bindString(4, r[3] as String)
                    stmt.executeInsert(); stmt.clearBindings()
                }
                wdb.setTransactionSuccessful()
            } finally {
                wdb.endTransaction()
            }
        }
        return result.isSuccess
    }

    /** FTS 表缺失或行数与内容表不一致（迁移/异常中断）时全量重建修复。 */
    private fun repairMissingFts(context: Context) {
        runCatching {
            val rdb = db(context).readableDatabase
            fun count(sql: String): Long = rdb.query(sql, emptyArray<Any?>())
                .use { c -> if (c.moveToFirst()) c.getLong(0) else 0 }
            if (ftsVersion(rdb) == 0) {
                // 缺表先尝试补建（无模块设备 createFts 静默失败走 LIKE）
                if (count("SELECT COUNT(*) FROM local_items") > 0) {
                    rebuildFts(context)
                }
                return
            }
            if (count("SELECT COUNT(*) FROM local_items") !=
                count("SELECT COUNT(*) FROM local_items_fts")) rebuildFts(context)
        }
    }

    // ---------- 删除 / 清理 / 统计 ----------

    /** 源删除/规则变更清快照时同步删该源索引行（收藏/历史行保留标记降级）。 */
    fun deleteBySources(context: Context, sourceIds: Collection<String>) {
        if (sourceIds.isEmpty()) return
        runCatching {
            val wdb = db(context).writableDatabase
            val fts = ftsVersion(wdb)
            wdb.beginTransaction()
            try {
                for (id in sourceIds) {
                    val victims = wdb.query(
                        "SELECT rowid FROM local_items WHERE sourceId=? " +
                            "AND fromFavorite=0 AND fromHistory=0",
                        arrayOf<Any?>(id),
                    ).use { c ->
                        buildList { while (c.moveToNext()) add(c.getLong(0)) }
                    }
                    for (rowid in victims) {
                        wdb.execSQL("DELETE FROM local_items WHERE rowid=?",
                            arrayOf<Any?>(rowid))
                        if (fts > 0) wdb.execSQL(
                            "DELETE FROM local_items_fts WHERE rowid=?",
                            arrayOf<Any?>(rowid))
                    }
                }
                wdb.setTransactionSuccessful()
            } finally {
                wdb.endTransaction()
            }
        }
    }

    /** 一键清理派生索引：只删快照/详情来源行，收藏/历史可搜性保留。 */
    fun clearDerived(context: Context) {
        runCatching {
            val wdb = db(context).writableDatabase
            val fts = ftsVersion(wdb)
            wdb.beginTransaction()
            try {
                val victims = wdb.query(
                    "SELECT rowid FROM local_items " +
                        "WHERE fromFavorite=0 AND fromHistory=0",
                    emptyArray<Any?>(),
                ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
                for (rowid in victims) {
                    wdb.execSQL("DELETE FROM local_items WHERE rowid=?",
                        arrayOf<Any?>(rowid))
                    if (fts > 0) wdb.execSQL(
                        "DELETE FROM local_items_fts WHERE rowid=?",
                        arrayOf<Any?>(rowid))
                }
                wdb.setTransactionSuccessful()
            } finally {
                wdb.endTransaction()
            }
            // 清理后允许下次本地搜索重新扫描尚存快照回填
            context.applicationContext
                .getSharedPreferences("ui", Context.MODE_PRIVATE)
                .edit().remove(PREF_BACKFILLED).apply()
        }
    }

    /** (行数, 估算字节)：字节按文本列长度估算，记账页标注估算口径。 */
    fun stats(context: Context): Pair<Int, Long> = runCatching {
        db(context).readableDatabase.query(
            "SELECT COUNT(*), COALESCE(SUM(LENGTH(title)+LENGTH(alias)+" +
                "LENGTH(pinyin)+COALESCE(LENGTH(coverUrl),0)+64),0) " +
                "FROM local_items", emptyArray<Any?>(),
        ).use { c ->
            if (c.moveToFirst()) c.getInt(0) to c.getLong(1) * 2 else 0 to 0L
        }
    }.getOrDefault(0 to 0L)

    // ---------- 搜索 ----------

    /**
     * 本地全库搜索（IO 线程）：FTS MATCH（标题/别名/拼音），
     * 收藏/历史优先、bm25 相关性次之、最近更新兜底；
     * 无 FTS 设备降级 LIKE。结果未做模式过滤，UI 必须按源过滤。
     */
    fun search(context: Context, keyword: String, limit: Int = 120): List<Hit> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        return runCatching {
            val rdb = db(context).readableDatabase
            val match = LocalSearchText.buildMatchQuery(kw)
            val fts = ftsVersion(rdb)
            val cols = "li.sourceId,li.rawId,li.title,li.coverUrl,li.type," +
                "li.alias,li.adult,li.fromFavorite,li.fromHistory,li.origin,li.updatedAt"
            val (sql, args) = when {
                fts == 5 && match != null ->
                    "SELECT $cols FROM local_items_fts f " +
                        "JOIN local_items li ON li.rowid=f.rowid " +
                        "WHERE local_items_fts MATCH ? " +
                        "ORDER BY (li.fromFavorite+li.fromHistory) DESC, " +
                        "bm25(local_items_fts), li.updatedAt DESC LIMIT ?" to
                        arrayOf<Any?>(match, limit)
                fts == 4 && match != null ->
                    "SELECT $cols FROM local_items_fts f " +
                        "JOIN local_items li ON li.rowid=f.rowid " +
                        "WHERE local_items_fts MATCH ? " +
                        "ORDER BY (li.fromFavorite+li.fromHistory) DESC, " +
                        "li.updatedAt DESC LIMIT ?" to
                        arrayOf<Any?>(match, limit)
                else -> {
                    val like = "%${LocalSearchText.escapeLike(kw.lowercase())}%"
                    "SELECT $cols FROM local_items li WHERE " +
                        "LOWER(li.title) LIKE ? ESCAPE '\\' OR " +
                        "LOWER(li.alias) LIKE ? ESCAPE '\\' OR " +
                        "li.pinyin LIKE ? ESCAPE '\\' " +
                        "ORDER BY (li.fromFavorite+li.fromHistory) DESC, " +
                        "li.updatedAt DESC LIMIT ?" to
                        arrayOf<Any?>(like, like, like, limit)
                }
            }
            rdb.query(sql, args).use { c ->
                buildList {
                    while (c.moveToNext()) add(
                        Hit(
                            item = Item(
                                ref = ItemRef(c.getString(0), c.getString(1)),
                                title = c.getString(2),
                                coverUrl = if (c.isNull(3)) null else c.getString(3),
                                type = runCatching {
                                    ContentType.valueOf(c.getString(4))
                                }.getOrDefault(ContentType.VIDEO),
                                subtitle = c.getString(5).takeIf { it.isNotBlank() },
                            ),
                            adult = if (c.isNull(6)) null else c.getInt(6) != 0,
                            fromFavorite = c.getInt(7) != 0,
                            fromHistory = c.getInt(8) != 0,
                            origin = c.getString(9),
                            updatedAt = c.getLong(10),
                        ))
                }
            }
        }.getOrDefault(emptyList())
    }
}
