package com.yueying.player.data.db

import android.content.Context
import com.yueying.player.data.SourceHealth
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.SourceManifest
import org.json.JSONArray
import org.json.JSONObject
import com.yueying.player.data.safeBoolean
import com.yueying.player.data.safeString

/**
 * 用户数据同步读写层（P1-7）：收藏/搜索历史/站源分组修正原在
 * SharedPreferences，现迁入 Room 六表；UI 层原有同步 API 形态不变
 * （loadFavorites 等在 remember/点击回调里同步调用），底层直查
 * openHelper（同 queryHistory 先例），小表事务写，不阻塞首帧量级。
 * 旧 prefs 数据首次访问时一次性迁移并删除旧键（迁移校验行数后才删）。
 */
object UserDataStore {
    private const val SEP = "\u001F"
    private val lock = Any()
    @Volatile private var migrated = false

    /**
     * 最近一次关键读失败（M 批 #20）：读失败不再静默装空收藏/历史，
     * 诊断页展示此行区分真空与 DB 故障。成功读后清除。
     */
    @Volatile var lastReadError: String? = null
        private set

    fun noteReadError(where: String, e: Throwable) {
        lastReadError = "$where：${e.javaClass.simpleName} ${e.message ?: ""}".trim()
    }

    private fun noteReadOk() { lastReadError = null }

    fun favoriteKey(sourceId: String, rawId: String) = "$sourceId$SEP$rawId"

    private fun db(context: Context) = AppDatabase.get(context).openHelper

    // minSdk 26 的 SQLite 3.18 无 UPSERT 语法（3.24+），统一
    // INSERT OR IGNORE 占位行 + UPDATE 两步。
    private fun ensureSourceRow(
        wdb: androidx.sqlite.db.SupportSQLiteDatabase, id: String, now: Long,
    ) {
        wdb.execSQL(
            "INSERT OR IGNORE INTO `sources` (`id`,`name`,`type`,`baseUrls`,`enabled`," +
                "`note`,`groupOverride`,`adultMark`,`autoAdult`,`okCount`,`failCount`," +
                "`lastOkAt`,`lastFailAt`,`updatedAt`) " +
                "VALUES (?,?,?,? ,1,NULL,NULL,NULL,0,0,0,0,0,?)",
            arrayOf<Any?>(id, id, "unknown", "[]", now),
        )
    }

    /** 旧 SharedPreferences -> Room 一次性迁移（幂等，进程内只跑一次）。 */
    fun ensureLegacyMigrated(context: Context) {
        if (migrated) return
        synchronized(lock) {
            if (migrated) return
            runCatching { migrateLegacy(context.applicationContext) }
                .onSuccess { migrated = true }
            // 失败不置位：下次访问重试，旧 prefs 未删不丢数据
        }
    }

    private fun migrateLegacy(context: Context) {
        val ui = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
        if (ui.safeBoolean("room_v2_migrated", false)) return
        val wdb = db(context).writableDatabase
        val now = System.currentTimeMillis()
        // 损坏的旧 JSON 不许随迁移删键一起丢弃：原文隔离到 *_corrupt_backup
        // 键保留（人工/后续版本仍可抢救），其余数据照常迁移。
        val quarantined = mutableListOf<Pair<android.content.SharedPreferences, Pair<String, String>>>()
        wdb.beginTransaction()
        try {
            // 收藏：favorites/list JSON 数组（s/r/t/c/w/n/u/a）
            val favPrefs = context.getSharedPreferences("favorites", Context.MODE_PRIVATE)
            val favRaw = favPrefs.safeString("list", null)
            if (!favRaw.isNullOrBlank()) {
                val arr = runCatching { JSONArray(favRaw) }.getOrNull()
                if (arr == null) {
                    quarantined += favPrefs to ("list_corrupt_backup" to favRaw)
                } else {
                    val stmt = wdb.compileStatement(
                        "INSERT OR IGNORE INTO `favorites` (`key`,`sourceId`,`rawId`,`title`," +
                            "`coverUrl`,`watched`,`total`,`latest`,`adult`,`sortOrder`,`updatedAt`) " +
                            "VALUES (?,?,?,?,?,?,?,?,?,?,?)")
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val s = o.optString("s"); val r = o.optString("r")
                        if (s.isBlank() || r.isBlank()) continue
                        stmt.bindString(1, favoriteKey(s, r))
                        stmt.bindString(2, s); stmt.bindString(3, r)
                        stmt.bindString(4, o.optString("t"))
                        val cover = o.optString("c")
                        if (cover.isEmpty()) stmt.bindNull(5) else stmt.bindString(5, cover)
                        stmt.bindLong(6, o.optInt("w").toLong())
                        stmt.bindLong(7, o.optInt("n").toLong())
                        stmt.bindLong(8, o.optInt("u").toLong())
                        if (o.has("a")) stmt.bindLong(9, if (o.optBoolean("a")) 1 else 0)
                        else stmt.bindNull(9)
                        stmt.bindLong(10, i.toLong()); stmt.bindLong(11, now)
                        stmt.executeInsert(); stmt.clearBindings()
                    }
                }
            }
            // 搜索历史：ui/search_history_normal|adult JSON 数组
            for ((mode, key) in listOf(0 to "search_history_normal", 1 to "search_history_adult")) {
                val raw = ui.safeString(key, null) ?: continue
                val arr = runCatching { JSONArray(raw) }.getOrNull()
                if (arr == null) {
                    if (raw.isNotBlank()) {
                        quarantined += ui to ("${key}_corrupt_backup" to raw)
                    }
                    continue
                }
                val stmt = wdb.compileStatement(
                    "INSERT OR IGNORE INTO `search_history` (`key`,`mode`,`keyword`,`sortOrder`,`updatedAt`) " +
                        "VALUES (?,?,?,?,?)")
                for (i in 0 until arr.length()) {
                    val kw = arr.optString(i).takeIf { it.isNotBlank() } ?: continue
                    stmt.bindString(1, "$mode$SEP$kw"); stmt.bindLong(2, mode.toLong())
                    stmt.bindString(3, kw); stmt.bindLong(4, i.toLong())
                    stmt.bindLong(5, now)
                    stmt.executeInsert(); stmt.clearBindings()
                }
            }
            // 分组修正/模式标记/自动识别 -> sources 占位行（manifest 同步时补全）
            fun parseMarks(raw: String?): Map<String, Boolean> =
                (raw ?: "").split(",").mapNotNull { e ->
                    val kv = e.split("=")
                    if (kv.size == 2 && kv[0].isNotBlank()) kv[0] to (kv[1] == "1") else null
                }.toMap()
            val overrides = parseMarks(ui.safeString("source_group_overrides", ""))
            val marks = parseMarks(ui.safeString("adult_source_marks", ""))
            val auto = (ui.safeString("auto_adult_ids", "") ?: "")
                .split(",").filter { it.isNotBlank() }.toSet()
            val ids = overrides.keys + marks.keys + auto
            for (id in ids) {
                ensureSourceRow(wdb, id, now)
                overrides[id]?.let {
                    wdb.execSQL("UPDATE `sources` SET `groupOverride`=? WHERE `id`=?",
                        arrayOf<Any?>(if (it) 1 else 0, id))
                }
                marks[id]?.let {
                    wdb.execSQL("UPDATE `sources` SET `adultMark`=? WHERE `id`=?",
                        arrayOf<Any?>(if (it) 1 else 0, id))
                }
                if (id in auto) {
                    wdb.execSQL("UPDATE `sources` SET `autoAdult`=1 WHERE `id`=?",
                        arrayOf<Any?>(id))
                }
            }
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
        // 迁移成功后删旧键，收藏/搜索/分组正式脱离 SharedPreferences。
        // 必须 commit 同步落盘：apply 异步未刷盘时进程被杀，下次启动会
        // 重演迁移——收藏/搜索 INSERT OR IGNORE 幂等无碍，但分组修正
        // 是 UPDATE，会把迁移后用户新改的分组覆盖回旧值。
        quarantined.forEach { (prefs, kv) ->
            prefs.edit().putString(kv.first, kv.second).commit()
        }
        context.getSharedPreferences("favorites", Context.MODE_PRIVATE)
            .edit().remove("list").commit()
        ui.edit()
            .remove("search_history_normal").remove("search_history_adult")
            .remove("source_group_overrides").remove("adult_source_marks")
            .remove("auto_adult_ids")
            .putBoolean("room_v2_migrated", true).commit()
    }

    // ---------- 收藏 ----------

    data class FavoriteRow(
        val sourceId: String, val rawId: String, val title: String,
        val coverUrl: String?, val watched: Int, val total: Int,
        val latest: Int, val adult: Boolean?,
    )

    /**
     * 严格读收藏：DB 读失败返回 null（与真空列表区分）。读-改-写
     * 路径（切换收藏/备份导入合并）必须用它——旧逻辑读失败装空后
     * 整表替换，一次 DB 故障就把全部收藏清掉。
     */
    fun loadFavoritesStrict(context: Context): List<FavoriteRow>? {
        ensureLegacyMigrated(context)
        return runCatching {
            db(context).readableDatabase.query(
                "SELECT sourceId,rawId,title,coverUrl,watched,total,latest,adult " +
                    "FROM favorites ORDER BY sortOrder ASC", emptyArray<Any?>(),
            ).use { c ->
                buildList {
                    while (c.moveToNext()) add(FavoriteRow(
                        c.getString(0), c.getString(1), c.getString(2),
                        if (c.isNull(3)) null else c.getString(3),
                        c.getInt(4), c.getInt(5), c.getInt(6),
                        if (c.isNull(7)) null else c.getInt(7) != 0,
                    ))
                }
            }
        }.onSuccess { noteReadOk() }
            .onFailure { noteReadError("favorites", it) }
            .getOrNull()
    }

    fun loadFavorites(context: Context): List<FavoriteRow> =
        loadFavoritesStrict(context) ?: emptyList()

    /** 整表替换（调用方已持收藏锁串行化读-改-写），sortOrder=列表序。 */
    fun saveFavorites(context: Context, rawList: List<FavoriteRow>) {
        ensureLegacyMigrated(context)
        // 同键去重保首条：跨源迁移撞上已有收藏时列表会出现两条同键，
        // INSERT OR REPLACE 会让后条覆盖且 sortOrder 漂移
        val list = rawList.distinctBy { favoriteKey(it.sourceId, it.rawId) }
        val wdb = db(context).writableDatabase
        val now = System.currentTimeMillis()
        wdb.beginTransaction()
        try {
            wdb.execSQL("DELETE FROM favorites")
            val stmt = wdb.compileStatement(
                "INSERT OR REPLACE INTO `favorites` (`key`,`sourceId`,`rawId`,`title`," +
                    "`coverUrl`,`watched`,`total`,`latest`,`adult`,`sortOrder`,`updatedAt`) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?)")
            list.forEachIndexed { i, f ->
                stmt.bindString(1, favoriteKey(f.sourceId, f.rawId))
                stmt.bindString(2, f.sourceId); stmt.bindString(3, f.rawId)
                stmt.bindString(4, f.title)
                if (f.coverUrl == null) stmt.bindNull(5) else stmt.bindString(5, f.coverUrl)
                stmt.bindLong(6, f.watched.toLong()); stmt.bindLong(7, f.total.toLong())
                stmt.bindLong(8, f.latest.toLong())
                if (f.adult == null) stmt.bindNull(9)
                else stmt.bindLong(9, if (f.adult) 1 else 0)
                stmt.bindLong(10, i.toLong()); stmt.bindLong(11, now)
                stmt.executeInsert(); stmt.clearBindings()
            }
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
        // 本地全库索引同步收藏（P2-26，失败不影响收藏本身）
        runCatching { LocalSearchStore.indexFavorites(context, list) }
    }

    // ---------- 搜索历史（mode 0=普通 1=成人） ----------

    /** 严格读搜索历史：失败 null，合并写路径用（同收藏防装空整表替换）。 */
    fun loadSearchHistoryStrict(context: Context, mode: Int): List<String>? {
        ensureLegacyMigrated(context)
        return runCatching {
            db(context).readableDatabase.query(
                "SELECT keyword FROM search_history WHERE mode = ? ORDER BY sortOrder ASC",
                arrayOf<Any?>(mode),
            ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        }.onFailure { noteReadError("search_history", it) }.getOrNull()
    }

    fun loadSearchHistory(context: Context, mode: Int): List<String> =
        loadSearchHistoryStrict(context, mode) ?: emptyList()

    fun saveSearchHistory(context: Context, mode: Int, list: List<String>) {
        ensureLegacyMigrated(context)
        val wdb = db(context).writableDatabase
        val now = System.currentTimeMillis()
        wdb.beginTransaction()
        try {
            wdb.execSQL("DELETE FROM search_history WHERE mode = ?", arrayOf<Any?>(mode))
            val stmt = wdb.compileStatement(
                "INSERT OR REPLACE INTO `search_history` (`key`,`mode`,`keyword`,`sortOrder`,`updatedAt`) " +
                    "VALUES (?,?,?,?,?)")
            list.forEachIndexed { i, kw ->
                stmt.bindString(1, "$mode$SEP$kw"); stmt.bindLong(2, mode.toLong())
                stmt.bindString(3, kw); stmt.bindLong(4, i.toLong()); stmt.bindLong(5, now)
                stmt.executeInsert(); stmt.clearBindings()
            }
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
    }

    fun clearSearchHistory(context: Context, mode: Int) =
        saveSearchHistory(context, mode, emptyList())

    // ---------- 站源分组修正 / 模式标记 / 自动识别 ----------

    private fun loadSourceFlags(context: Context, column: String): Map<String, Boolean> =
        loadSourceFlagsOrNull(context, column) ?: emptyMap()

    /** 失败返回 null（与「真空」区分）：分组读失败时调用方必须
     *  fail-closed 隐藏未定性外部源，不能把空表当「无修正」放行。 */
    private fun loadSourceFlagsOrNull(
        context: Context, column: String,
    ): Map<String, Boolean>? {
        ensureLegacyMigrated(context)
        return runCatching {
            db(context).readableDatabase.query(
                "SELECT id, $column FROM sources WHERE $column IS NOT NULL", emptyArray<Any?>(),
            ).use { c ->
                buildMap { while (c.moveToNext()) put(c.getString(0), c.getInt(1) != 0) }
            }
        }.onFailure { noteReadError("sourceFlags:$column", it) }.getOrNull()
    }

    fun loadGroupOverrides(context: Context): Map<String, Boolean> =
        loadSourceFlags(context, "groupOverride")

    fun loadGroupOverridesOrNull(context: Context): Map<String, Boolean>? =
        loadSourceFlagsOrNull(context, "groupOverride")

    fun loadAdultMarks(context: Context): Map<String, Boolean> =
        loadSourceFlags(context, "adultMark")

    fun loadAutoAdultIds(context: Context): Set<String> =
        loadAutoAdultIdsOrNull(context) ?: emptySet()

    fun loadAutoAdultIdsOrNull(context: Context): Set<String>? {
        ensureLegacyMigrated(context)
        return runCatching {
            db(context).readableDatabase.query(
                "SELECT id FROM sources WHERE autoAdult != 0", emptyArray<Any?>(),
            ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        }.onFailure { noteReadError("autoAdultIds", it) }.getOrNull()
    }

    /** 写单个源的分组/标记列（占位行 upsert，不覆盖 manifest 与其它列）。 */
    private fun setSourceFlag(context: Context, id: String, column: String, value: Boolean) {
        ensureLegacyMigrated(context)
        val wdb = db(context).writableDatabase
        val now = System.currentTimeMillis()
        wdb.beginTransaction()
        try {
            ensureSourceRow(wdb, id, now)
            wdb.execSQL("UPDATE `sources` SET `$column`=?,`updatedAt`=? WHERE `id`=?",
                arrayOf<Any?>(if (value) 1 else 0, now, id))
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
    }

    fun setGroupOverride(context: Context, id: String, adult: Boolean) =
        setSourceFlag(context, id, "groupOverride", adult)

    fun setAdultMark(context: Context, id: String, adult: Boolean) =
        setSourceFlag(context, id, "adultMark", adult)

    fun addAutoAdultId(context: Context, id: String) {
        ensureLegacyMigrated(context)
        val wdb = db(context).writableDatabase
        val now = System.currentTimeMillis()
        wdb.beginTransaction()
        try {
            ensureSourceRow(wdb, id, now)
            wdb.execSQL("UPDATE `sources` SET `autoAdult`=1,`updatedAt`=? WHERE `id`=?",
                arrayOf<Any?>(now, id))
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
    }

    /**
     * 注册表 manifest 快照同步入 sources（adapters 变化时调用，IO 线程）：
     * 只更新 manifest 列，分组修正/标记/自动识别/健康计数保留不覆盖。
     */
    fun syncSources(context: Context, manifests: List<SourceManifest>) {
        ensureLegacyMigrated(context)
        if (manifests.isEmpty()) return
        val wdb = db(context).writableDatabase
        val now = System.currentTimeMillis()
        wdb.beginTransaction()
        try {
            for (m in manifests) {
                val bases = JSONArray().apply { m.baseUrls.forEach { put(it) } }.toString()
                ensureSourceRow(wdb, m.id, now)
                wdb.execSQL(
                    "UPDATE `sources` SET `name`=?,`type`=?,`baseUrls`=?,`enabled`=?," +
                        "`note`=?,`updatedAt`=? WHERE `id`=?",
                    arrayOf<Any?>(
                        m.name, m.type, bases, if (m.enabled) 1 else 0, m.note, now, m.id,
                    ),
                )
            }
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
    }

    // ---------- 源健康评分（P2-25，sources 健康列） ----------

    /** 全部源健康状态（启动时载入 Diagnostics 内存，排序/冷却用）。 */
    fun loadHealth(context: Context): Map<String, SourceHealth> {
        ensureLegacyMigrated(context)
        return runCatching {
            db(context).readableDatabase.query(
                "SELECT id,okCount,failCount,lastOkAt,lastFailAt FROM sources " +
                    "WHERE okCount > 0 OR failCount > 0", emptyArray<Any?>(),
            ).use { c ->
                buildMap {
                    while (c.moveToNext()) put(c.getString(0), SourceHealth.fromStored(
                        c.getInt(1), c.getInt(2), c.getLong(3), c.getLong(4)))
                }
            }
        }.getOrDefault(emptyMap())
    }

    /**
     * 记录一次源成败（诊断打点落库）：事务内读-改-写衰减计数，
     * 返回落库后的健康状态供内存同步。占位行 upsert 不覆盖其它列；
     * manifest 同步（syncSources）不碰健康列，两路互不覆盖。
     * 调用方须串行化（Diagnostics 单线程落库队列），防并发读改写丢计数。
     */
    fun recordHealth(
        context: Context, id: String, ok: Boolean, now: Long,
        known: SourceHealth? = null,
    ): SourceHealth {
        ensureLegacyMigrated(context)
        val wdb = db(context).writableDatabase
        wdb.beginTransaction()
        try {
            ensureSourceRow(wdb, id, now)
            val cur = wdb.query(
                "SELECT okCount,failCount,lastOkAt,lastFailAt FROM sources WHERE id = ?",
                arrayOf<Any?>(id),
            ).use { c ->
                if (c.moveToFirst()) SourceHealth.fromStored(
                    c.getInt(0), c.getInt(1), c.getLong(2), c.getLong(3))
                else SourceHealth()
            }
            // 连败无列存储：调用方内存精确值（known）优先，否则用
            // fromStored 近似；计数/时刻以库内为准防多路打点丢更新
            val base = if (known != null)
                cur.copy(consecutiveFails = known.consecutiveFails) else cur
            val next = base.recorded(ok, now)
            wdb.execSQL(
                "UPDATE `sources` SET `okCount`=?,`failCount`=?,`lastOkAt`=?," +
                    "`lastFailAt`=?,`updatedAt`=? WHERE `id`=?",
                arrayOf<Any?>(next.okCount, next.failCount, next.lastOkAt,
                    next.lastFailAt, now, id),
            )
            wdb.setTransactionSuccessful()
            return next
        } finally {
            wdb.endTransaction()
        }
    }

    /** 清空全部源健康计数（诊断页「清空统计」连带，排序/冷却重置）。 */
    fun clearHealth(context: Context) {
        ensureLegacyMigrated(context)
        runCatching {
            db(context).writableDatabase.execSQL(
                "UPDATE `sources` SET `okCount`=0,`failCount`=0," +
                    "`lastOkAt`=0,`lastFailAt`=0")
        }
    }

    // ---------- 内容增量游标 / 软删除（P1-14） ----------

    fun loadCursor(context: Context, sourceId: String): SyncCursorEntity? {
        ensureLegacyMigrated(context)
        return runCatching {
            db(context).readableDatabase.query(
                "SELECT sourceId,headHash,cursor,etag,itemCount,deletedCount,lastSyncAt " +
                    "FROM sync_cursors WHERE sourceId = ?", arrayOf<Any?>(sourceId),
            ).use { c ->
                if (!c.moveToFirst()) null else SyncCursorEntity(
                    c.getString(0), c.getString(1),
                    if (c.isNull(2)) null else c.getString(2),
                    if (c.isNull(3)) null else c.getString(3),
                    c.getInt(4), c.getInt(5), c.getLong(6),
                )
            }
        }.getOrNull()
    }

    /**
     * 记录一次列表同步：游标 upsert + 软删除标记写入 + 重新出现条目清标记。
     * deletedCount 为该源累计软删除数（游标行内累加）。
     */
    fun recordSync(
        context: Context, sourceId: String, headHash: String, anchorRawId: String?,
        itemCount: Int, deleted: List<Item>, resurrectedRawIds: List<String>,
    ) {
        ensureLegacyMigrated(context)
        val wdb = db(context).writableDatabase
        val now = System.currentTimeMillis()
        wdb.beginTransaction()
        try {
            val stmt = wdb.compileStatement(
                "INSERT OR REPLACE INTO `deleted_items` (`key`,`sourceId`,`rawId`,`title`," +
                    "`deletedAt`,`lastSeenAt`) VALUES (?,?,?,?,?,?)")
            for (item in deleted) {
                stmt.bindString(1, favoriteKey(sourceId, item.ref.rawId))
                stmt.bindString(2, sourceId); stmt.bindString(3, item.ref.rawId)
                stmt.bindString(4, item.title)
                stmt.bindLong(5, now); stmt.bindLong(6, now)
                stmt.executeInsert(); stmt.clearBindings()
            }
            for (rawId in resurrectedRawIds) {
                wdb.execSQL("DELETE FROM deleted_items WHERE `key` = ?",
                    arrayOf<Any?>(favoriteKey(sourceId, rawId)))
            }
            wdb.execSQL(
                "INSERT OR IGNORE INTO `sync_cursors` (`sourceId`,`headHash`,`cursor`," +
                    "`etag`,`itemCount`,`deletedCount`,`lastSyncAt`) VALUES (?,?,?,NULL,?,0,?)",
                arrayOf<Any?>(sourceId, headHash, anchorRawId, itemCount, now),
            )
            wdb.execSQL(
                "UPDATE `sync_cursors` SET `headHash`=?,`cursor`=?,`itemCount`=?," +
                    "`deletedCount`=`deletedCount`+?,`lastSyncAt`=? WHERE `sourceId`=?",
                arrayOf<Any?>(headHash, anchorRawId, itemCount, deleted.size, now, sourceId),
            )
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
    }

    /** 源删除/规则变更清快照时同步清游标与软删除标记，防旧游标残留。 */
    fun clearSync(context: Context, sourceIds: Collection<String>) {
        ensureLegacyMigrated(context)
        val wdb = db(context).writableDatabase
        wdb.beginTransaction()
        try {
            for (id in sourceIds) {
                wdb.execSQL("DELETE FROM sync_cursors WHERE sourceId = ?",
                    arrayOf<Any?>(id))
                wdb.execSQL("DELETE FROM deleted_items WHERE sourceId = ?",
                    arrayOf<Any?>(id))
            }
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
    }

    fun deletedRawIds(context: Context, sourceId: String): Set<String> {
        ensureLegacyMigrated(context)
        return runCatching {
            db(context).readableDatabase.query(
                "SELECT rawId FROM deleted_items WHERE sourceId = ?",
                arrayOf<Any?>(sourceId),
            ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
        }.getOrDefault(emptySet())
    }

    /**
     * 备份导入合并分组/标记/自动识别（导入值覆盖同 id）：单事务，
     * 中途失败整体回滚，不留半套分组（旧实现逐 id 各开事务）。
     * 异常 id（空白/超长，备份文件被改坏）跳过不建占位行。
     */
    fun importSourceFlags(
        context: Context, overrides: Map<String, Boolean>,
        marks: Map<String, Boolean>, autoAdultIds: Set<String>,
    ) {
        ensureLegacyMigrated(context)
        fun valid(id: String) = id.isNotBlank() && id.length <= 128
        val wdb = db(context).writableDatabase
        val now = System.currentTimeMillis()
        wdb.beginTransaction()
        try {
            for ((id, v) in overrides) {
                if (!valid(id)) continue
                ensureSourceRow(wdb, id, now)
                wdb.execSQL(
                    "UPDATE `sources` SET `groupOverride`=?,`updatedAt`=? WHERE `id`=?",
                    arrayOf<Any?>(if (v) 1 else 0, now, id))
            }
            for ((id, v) in marks) {
                if (!valid(id)) continue
                ensureSourceRow(wdb, id, now)
                wdb.execSQL(
                    "UPDATE `sources` SET `adultMark`=?,`updatedAt`=? WHERE `id`=?",
                    arrayOf<Any?>(if (v) 1 else 0, now, id))
            }
            for (id in autoAdultIds) {
                if (!valid(id)) continue
                ensureSourceRow(wdb, id, now)
                wdb.execSQL(
                    "UPDATE `sources` SET `autoAdult`=1,`updatedAt`=? WHERE `id`=?",
                    arrayOf<Any?>(now, id))
            }
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
    }

    // ---------- 历史全量（备份/按模式清空，绕开 DAO 的 LIMIT） ----------

    /**
     * 全量历史（新→旧，无上限）：备份导出用。HistoryDao.getAll 有
     * LIMIT 1000，超出的历史旧逻辑导出时静默丢失、恢复不回来。
     * 读失败返回 null，导出方据此报错而不是导出一份残缺备份。
     */
    fun loadAllHistoryStrict(context: Context): List<HistoryEntity>? {
        ensureLegacyMigrated(context)
        return runCatching {
            db(context).readableDatabase.query(
                "SELECT `key`,sourceId,itemId,title,coverUrl,episodeName," +
                    "streamUrl,positionMs,durationMs,updatedAt FROM history " +
                    "ORDER BY updatedAt DESC", emptyArray<Any?>(),
            ).use { c ->
                buildList {
                    while (c.moveToNext()) add(HistoryEntity(
                        c.getString(0), c.getString(1), c.getString(2),
                        c.getString(3),
                        if (c.isNull(4)) null else c.getString(4),
                        c.getString(5), c.getString(6),
                        c.getLong(7), c.getLong(8), c.getLong(9),
                    ))
                }
            }
        }.onFailure { noteReadError("history", it) }.getOrNull()
    }

    /**
     * 按模式清空历史：模式判定含分组修正/标记（UI 层函数），故先
     * 全表取 (key,sourceId) 过滤再单事务删。旧逻辑只删 observeAll
     * 的前 100 条，超出的历史「清空」后立刻重现。
     */
    fun clearHistoryWhere(context: Context, isAdultSource: (String) -> Boolean,
                          adultMode: Boolean): Int {
        ensureLegacyMigrated(context)
        val keys = db(context).readableDatabase.query(
            "SELECT `key`,sourceId FROM history", emptyArray<Any?>(),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    if (isAdultSource(c.getString(1)) == adultMode) {
                        add(c.getString(0))
                    }
                }
            }
        }
        if (keys.isEmpty()) return 0
        val wdb = db(context).writableDatabase
        wdb.beginTransaction()
        try {
            val stmt = wdb.compileStatement("DELETE FROM history WHERE `key`=?")
            for (k in keys) {
                stmt.bindString(1, k); stmt.executeUpdateDelete()
                stmt.clearBindings()
            }
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
        // 本地索引历史标记同步清（派生行降级，收藏行保留）
        runCatching { LocalSearchStore.indexHistoryFlags(context) }
        return keys.size
    }

    /** 导出用：sources 表全部行转 JSON（备份文件内嵌，含分组修正）。 */
    fun sourcesJson(context: Context): JSONArray {
        ensureLegacyMigrated(context)
        val arr = JSONArray()
        runCatching {
            db(context).readableDatabase.query(
                "SELECT id,name,type,baseUrls,enabled,note,groupOverride,adultMark,autoAdult " +
                    "FROM sources ORDER BY id ASC", emptyArray<Any?>(),
            ).use { c ->
                while (c.moveToNext()) arr.put(JSONObject().apply {
                    put("id", c.getString(0)); put("name", c.getString(1))
                    put("type", c.getString(2)); put("baseUrls", c.getString(3))
                    put("enabled", c.getInt(4) != 0)
                    if (!c.isNull(5)) put("note", c.getString(5))
                    if (!c.isNull(6)) put("groupOverride", c.getInt(6) != 0)
                    if (!c.isNull(7)) put("adultMark", c.getInt(7) != 0)
                    put("autoAdult", c.getInt(8) != 0)
                })
            }
        }
        return arr
    }
}
