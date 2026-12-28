package com.yueying.player.data.catalog

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.yueying.player.data.db.LocalSearchText
import com.yueying.player.domain.model.ContentType
import java.io.File

/**
 * 本地目录库存储 API（供 UI 本地优先渲染/搜索与 CatalogSync 写入）。
 *
 * 独立派生库文件 catalog.db，非 Room 实体：可整库删除重建，
 * 不触碰用户库 v5 与手写 impl。全部方法同步阻塞，调用方须在
 * IO 线程；实现内部串行化，同步引擎多源并发写安全。
 *
 * 隔离纪律：search/syncStates/stats 必须传当前模式可见源集合，
 * 过滤在 SQL 内完成（LIMIT 后置）；queryItems/countItems/
 * queryCategories 只应被 UI 对已确认可见的源调用，dirty 源
 * （代次失效）在本层恒被排除。
 */
interface CatalogStore {

    /**
     * 一页入库（单事务）：条目 upsert（哈希判新增/变更）+ 分类成员
     * （position = positionBase + 页内序）+ FTS 行同步 + 检查点推进，
     * 同提交，被杀最多丢一页。checkpoint 为 null 时只写条目与成员。
     * items 中 sourceId 不符、rawId/title 空白的条目丢弃，页内同
     * rawId 只留首条。新值为空的字段（封面/副标题/扩字段/adultHint）
     * 保留旧值，避免头部同步抹掉已抽取字段。
     */
    fun upsertPage(
        sourceId: String,
        categoryId: String,
        items: List<CatalogItem>,
        runId: String,
        positionBase: Int,
        checkpoint: SyncState? = null,
        now: Long = System.currentTimeMillis(),
    ): UpsertResult

    /** 单源条目分页；categoryId=null 为全源聚合序。dirty 源返回空。 */
    fun queryItems(
        sourceId: String,
        categoryId: String?,
        offset: Int,
        limit: Int,
        adultMode: Boolean? = null,
    ): List<CatalogItem>

    /** 单源条目计数（与 queryItems 同口径）。 */
    fun countItems(
        sourceId: String,
        categoryId: String?,
        adultMode: Boolean? = null,
    ): Int

    /**
     * 本地分类列表。adultMode=false 隐藏成人分类；true/null 不过滤
     * （成人模式看该源全部分类）。dirty 源默认返回空；
     * includeDirty=true 仅供同步引擎分类抓取失败时回退本地分类，
     * UI 不得使用。
     */
    fun queryCategories(
        sourceId: String,
        adultMode: Boolean? = null,
        includeDirty: Boolean = false,
    ): List<CatalogCategory>

    /**
     * 保存源的完整分类集（替换语义）：不在列表中的分类连成员与
     * 同步状态一并删除，孤儿条目清理。空列表为 no-op（防抓取失败
     * 回退空表误清）。调用方须传完整列表：普通模式同步混合源时
     * 也要含成人分类，否则会把成人模式已同步的分类清掉；展示过滤
     * 由 queryCategories 负责。
     */
    fun saveCategories(
        sourceId: String,
        categories: List<CatalogCategory>,
        now: Long = System.currentTimeMillis(),
    ): Int

    /**
     * 本地搜索：可见集/adultHint/dirty 隔离下沉 SQL，LIMIT 在过滤后。
     * visibleSourceIds 为空或 keyword 空白返回空。FTS5 优先，
     * 无 FTS 设备降级 LIKE（口径一致）。
     */
    fun search(
        keyword: String,
        visibleSourceIds: Set<String>,
        adultMode: Boolean,
        limit: Int = CatalogLimits.SEARCH_DEFAULT_LIMIT,
    ): List<CatalogItem>

    /** 可见源的全部同步状态（诊断/进度/过期提示），不可见源不出现。 */
    fun syncStates(visibleSourceIds: Set<String>): List<SyncState>

    /** 单个（源，分类）同步状态即检查点；无记录返回 null。 */
    fun syncState(sourceId: String, categoryId: String): SyncState?

    fun readCheckpoint(sourceId: String, categoryId: String): SyncState? =
        syncState(sourceId, categoryId)

    /**
     * 写检查点（状态迁移用，如 FAILED/BLOCKED/PARTIAL）。
     * lastCompleteAt 传 0 时保留旧值，attempts 取新旧较大者，
     * 防状态回写抹掉历史。
     */
    fun writeCheckpoint(state: SyncState)

    /**
     * 可见源+模式口径统计：条目/成员/分类计数只算可见源且
     * adultHint 匹配当前模式（混合源成人条目不进普通模式计数）；
     * dbBytes 为整库文件大小，不分源。
     */
    fun stats(visibleSourceIds: Set<String>, adultMode: Boolean): CatalogStats

    /**
     * 删除整源目录数据（条目/成员/分类/同步状态/代次/FTS 行），
     * 返回删除条目数。源被删除或订阅移除时调用。
     */
    fun deleteSources(sourceIds: Collection<String>): Int

    /** 清空全部目录数据（保留 schema），派生库可随时重建。 */
    fun clearAll()

    /**
     * 完整扫完后的清扫：删该分类本轮 runId 未标记的成员与随之
     * 孤儿的条目，并把检查点置 COMPLETE。守卫（SweepGuard）拒绝
     * 时不删任何行。只允许引擎在自然扫到末页后调用；失败/被拦/
     * 达上限/锚点停扫一律不得调用。
     */
    fun completeSweep(
        sourceId: String,
        categoryId: String,
        runId: String,
        itemsSeen: Int,
        now: Long = System.currentTimeMillis(),
    ): SweepResult

    /**
     * 容量上限剪枝：超 maxRows 时按 lastSeen 最旧淘汰条目
     * （连成员与 FTS 行），返回删除数。引擎每轮结束调用一次。
     */
    fun prune(maxRows: Int = CatalogLimits.MAX_ROWS): Int

    /**
     * 标记源目录失效（规则包/域名/订阅/分组修正变更）：代次 +1
     * 且 dirty，该源本地行查询层整体隔离直至重同步成功。
     */
    fun markDirty(sourceIds: Collection<String>)

    fun dirtySourceIds(): Set<String>

    /** 源当前代次（从未标记为 0）；同步开始时捕获，结束时比对。 */
    fun sourceGeneration(sourceId: String): Long

    /**
     * 重同步成功后解除 dirty；generation 与当前不一致（同步期间
     * 又被标记失效）时不解除并返回 false。
     */
    fun clearDirty(sourceId: String, generation: Long): Boolean

    /**
     * works 派生分组重建（阶段3）：只扫当前模式可见源（隔离下沉
     * SQL：可见集 + adultHint + dirty），分批读、shouldContinue
     * 返回 false 时暂停且不写（旧派生表原样保留）；扫完后单事务
     * 替换本模式作用域 works/work_members，另一模式不受影响。
     * 同步完成后调用，不阻塞 UI（调用方 IO 线程）。
     */
    fun rebuildWorks(
        adultMode: Boolean,
        visibleSourceIds: Set<String>,
        evidenceGate: Boolean = false,
        batchSize: Int = 5_000,
        shouldContinue: () -> Boolean = { true },
        onProgress: (scanned: Int) -> Unit = {},
    ): WorksRebuildResult = WorksRebuildResult(0, 0, 0, 0, false)

    /**
     * 批量查条目所属 works 的全部成员（搜索/发现徽标与选源用）：
     * key 为 "sourceId|rawId"，value 为同作品成员（含自身），
     * 成员同样过可见集/adultHint/dirty SQL 过滤；无 works 数据
     * （未重建）返回空 map，UI 行为与阶段3 前一致。
     */
    fun workGroupsFor(
        refs: Collection<Pair<String, String>>,
        adultMode: Boolean,
        visibleSourceIds: Set<String>,
    ): Map<String, List<CatalogItem>> = emptyMap()

    fun close()

    companion object {
        @Volatile
        private var instance: CatalogStore? = null

        /** 进程内单例（首次调用建库，须在 IO 线程）。 */
        fun open(context: Context): CatalogStore =
            instance ?: synchronized(this) {
                instance ?: SqliteCatalogStore(context).also { instance = it }
            }
    }
}

/**
 * SQLite 实现：独立文件、WAL、增量 vacuum。schema 升级即整库
 * 重建（派生数据无迁移价值）。FTS5 尝试建表，失败降 FTS4，
 * 再失败搜索走 LIKE（仿 LocalSearchStore 先例）。
 */
class SqliteCatalogStore(context: Context) : CatalogStore {

    private val appContext = context.applicationContext
    private val lock = Any()

    private val helper = object : SQLiteOpenHelper(
        appContext, CatalogSql.DB_NAME, null, CatalogSql.DB_VERSION,
    ) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            setWriteAheadLoggingEnabled(true)
            runCatching {
                db.rawQuery("PRAGMA auto_vacuum=INCREMENTAL", null).use { it.moveToFirst() }
            }
            runCatching { db.execSQL("PRAGMA synchronous=NORMAL") }
        }

        override fun onCreate(db: SQLiteDatabase) {
            CatalogSql.CREATE_TABLES.forEach { db.execSQL(it) }
            createFts(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
            CatalogSql.DROP_TABLES.forEach { db.execSQL(it) }
            onCreate(db)
        }

        override fun onDowngrade(db: SQLiteDatabase, old: Int, new: Int) {
            onUpgrade(db, old, new)
        }
    }

    /** 5=FTS5，4=FTS4，0=无 FTS 走 LIKE；首次开库时探测。 */
    @Volatile
    private var ftsMode: Int = -1

    private fun createFts(db: SQLiteDatabase) {
        runCatching { db.execSQL(CatalogSql.CREATE_FTS5) }
            .recoverCatching { db.execSQL(CatalogSql.CREATE_FTS4) }
    }

    private fun db(): SQLiteDatabase {
        val database = helper.writableDatabase
        if (ftsMode < 0) {
            // 旧库补建阶段3 works 表（CREATE IF NOT EXISTS 幂等，
            // 不升 DB_VERSION 整库重建，派生表缺失只影响合并展示）
            runCatching {
                CatalogSql.CREATE_TABLES.forEach { database.execSQL(it) }
            }
            // FTS 表缺失（如旧文件被外部清理）时补建并回填
            val mode = detectFts(database)
            if (mode == 0) {
                createFts(database)
                val created = detectFts(database)
                if (created > 0) backfillFts(database)
                ftsMode = created
            } else {
                ftsMode = mode
            }
        }
        return database
    }

    private fun detectFts(db: SQLiteDatabase): Int = runCatching {
        db.rawQuery(
            "SELECT sql FROM sqlite_master WHERE type='table' AND name='catalog_fts'",
            null,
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

    private fun backfillFts(db: SQLiteDatabase) {
        runCatching {
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM catalog_fts")
                val rows = db.rawQuery(
                    "SELECT rowid,title,COALESCE(subtitle,''),pinyin FROM source_items",
                    null,
                ).use { c ->
                    buildList {
                        while (c.moveToNext()) {
                            add(
                                listOf<Any?>(
                                    c.getLong(0), c.getString(1),
                                    c.getString(2), c.getString(3),
                                ),
                            )
                        }
                    }
                }
                val stmt = db.compileStatement(
                    "INSERT INTO catalog_fts(rowid,title,subtitle,pinyin) VALUES (?,?,?,?)",
                )
                for (r in rows) {
                    stmt.bindLong(1, r[0] as Long)
                    stmt.bindString(2, LocalSearchText.spacedForFts(r[1] as String))
                    stmt.bindString(3, LocalSearchText.spacedForFts(r[2] as String))
                    stmt.bindString(4, r[3] as String)
                    stmt.executeInsert()
                    stmt.clearBindings()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    // ---------- 写入 ----------

    override fun upsertPage(
        sourceId: String,
        categoryId: String,
        items: List<CatalogItem>,
        runId: String,
        positionBase: Int,
        checkpoint: SyncState?,
        now: Long,
    ): UpsertResult = synchronized(lock) {
        val valid = items
            .filter { it.sourceId == sourceId && it.rawId.isNotBlank() && it.title.isNotBlank() }
            .distinctBy { it.rawId }
        val database = db()
        var inserted = 0
        var changed = 0
        var unchanged = 0
        database.beginTransaction()
        try {
            val insertItem = database.compileStatement(
                "INSERT INTO source_items(sourceId,rawId,title,coverUrl,type,subtitle," +
                    "updatedAt,year,area,categoryName,epCount,remarks,adultHint,pinyin," +
                    "hash,firstSeen,lastSeen,lastRunId) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            )
            val updateItem = database.compileStatement(
                "UPDATE source_items SET title=?,coverUrl=?,type=?,subtitle=?,updatedAt=?," +
                    "year=?,area=?,categoryName=?,epCount=?,remarks=?,adultHint=?,pinyin=?," +
                    "hash=?,lastSeen=?,lastRunId=? WHERE sourceId=? AND rawId=?",
            )
            val touchItem = database.compileStatement(
                "UPDATE source_items SET lastSeen=?,lastRunId=? WHERE sourceId=? AND rawId=?",
            )
            val upsertMember = database.compileStatement(
                "INSERT OR REPLACE INTO category_members" +
                    "(sourceId,categoryId,rawId,position,lastRunId,updatedAt) VALUES (?,?,?,?,?,?)",
            )
            valid.forEachIndexed { index, raw ->
                val old = readItemRow(database, sourceId, raw.rawId)
                val merged = mergeItem(raw, old?.item)
                val hash = CatalogHash.of(merged)
                val pinyin = LocalSearchText.pinyinInitials(merged.title)
                when {
                    old == null -> {
                        bindItem(insertItem, merged, pinyin, hash, now, now, runId)
                        val rowid = insertItem.executeInsert()
                        insertItem.clearBindings()
                        if (ftsMode > 0) syncFtsRow(database, rowid, merged, pinyin)
                        inserted++
                    }
                    old.item.hash != hash -> {
                        bindUpdate(updateItem, merged, pinyin, hash, now, runId)
                        updateItem.executeUpdateDelete()
                        updateItem.clearBindings()
                        if (ftsMode > 0) syncFtsRow(database, old.rowid, merged, pinyin)
                        changed++
                    }
                    else -> {
                        touchItem.bindLong(1, now)
                        touchItem.bindString(2, runId)
                        touchItem.bindString(3, sourceId)
                        touchItem.bindString(4, raw.rawId)
                        touchItem.executeUpdateDelete()
                        touchItem.clearBindings()
                        unchanged++
                    }
                }
                upsertMember.bindString(1, sourceId)
                upsertMember.bindString(2, categoryId)
                upsertMember.bindString(3, raw.rawId)
                upsertMember.bindLong(4, (positionBase + index).toLong())
                upsertMember.bindString(5, runId)
                upsertMember.bindLong(6, now)
                upsertMember.executeInsert()
                upsertMember.clearBindings()
            }
            if (checkpoint != null) writeCheckpointLocked(database, checkpoint)
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        UpsertResult(inserted, changed, unchanged, valid.size)
    }

    /** 新值为空保留旧值（扩字段/adultHint 占位期不被头部同步抹掉）。 */
    private fun mergeItem(new: CatalogItem, old: CatalogItem?): CatalogItem {
        if (old == null) return new
        return new.copy(
            coverUrl = new.coverUrl ?: old.coverUrl,
            subtitle = new.subtitle ?: old.subtitle,
            updatedAt = new.updatedAt ?: old.updatedAt,
            year = new.year ?: old.year,
            area = new.area ?: old.area,
            categoryName = new.categoryName ?: old.categoryName,
            epCount = new.epCount ?: old.epCount,
            remarks = new.remarks ?: old.remarks,
            adultHint = new.adultHint ?: old.adultHint,
        )
    }

    private fun bindItem(
        stmt: android.database.sqlite.SQLiteStatement,
        item: CatalogItem, pinyin: String, hash: String,
        firstSeen: Long, lastSeen: Long, runId: String,
    ) {
        stmt.bindString(1, item.sourceId)
        stmt.bindString(2, item.rawId)
        stmt.bindString(3, item.title)
        bindNullable(stmt, 4, item.coverUrl)
        stmt.bindString(5, item.type.name)
        bindNullable(stmt, 6, item.subtitle)
        bindNullableLong(stmt, 7, item.updatedAt)
        bindNullableLong(stmt, 8, item.year?.toLong())
        bindNullable(stmt, 9, item.area)
        bindNullable(stmt, 10, item.categoryName)
        bindNullableLong(stmt, 11, item.epCount?.toLong())
        bindNullable(stmt, 12, item.remarks)
        bindNullableLong(stmt, 13, item.adultHint?.let { if (it) 1L else 0L })
        stmt.bindString(14, pinyin)
        stmt.bindString(15, hash)
        stmt.bindLong(16, firstSeen)
        stmt.bindLong(17, lastSeen)
        stmt.bindString(18, runId)
    }

    private fun bindUpdate(
        stmt: android.database.sqlite.SQLiteStatement,
        item: CatalogItem, pinyin: String, hash: String,
        lastSeen: Long, runId: String,
    ) {
        stmt.bindString(1, item.title)
        bindNullable(stmt, 2, item.coverUrl)
        stmt.bindString(3, item.type.name)
        bindNullable(stmt, 4, item.subtitle)
        bindNullableLong(stmt, 5, item.updatedAt)
        bindNullableLong(stmt, 6, item.year?.toLong())
        bindNullable(stmt, 7, item.area)
        bindNullable(stmt, 8, item.categoryName)
        bindNullableLong(stmt, 9, item.epCount?.toLong())
        bindNullable(stmt, 10, item.remarks)
        bindNullableLong(stmt, 11, item.adultHint?.let { if (it) 1L else 0L })
        stmt.bindString(12, pinyin)
        stmt.bindString(13, hash)
        stmt.bindLong(14, lastSeen)
        stmt.bindString(15, runId)
        stmt.bindString(16, item.sourceId)
        stmt.bindString(17, item.rawId)
    }

    private fun bindNullable(
        stmt: android.database.sqlite.SQLiteStatement, index: Int, value: String?,
    ) {
        if (value == null) stmt.bindNull(index) else stmt.bindString(index, value)
    }

    private fun bindNullableLong(
        stmt: android.database.sqlite.SQLiteStatement, index: Int, value: Long?,
    ) {
        if (value == null) stmt.bindNull(index) else stmt.bindLong(index, value)
    }

    private fun syncFtsRow(
        db: SQLiteDatabase, rowid: Long, item: CatalogItem, pinyin: String,
    ) {
        db.execSQL("DELETE FROM catalog_fts WHERE rowid=?", arrayOf<Any?>(rowid))
        db.execSQL(
            "INSERT INTO catalog_fts(rowid,title,subtitle,pinyin) VALUES (?,?,?,?)",
            arrayOf<Any?>(
                rowid,
                LocalSearchText.spacedForFts(item.title),
                LocalSearchText.spacedForFts(item.subtitle ?: ""),
                pinyin,
            ),
        )
    }

    override fun saveCategories(
        sourceId: String,
        categories: List<CatalogCategory>,
        now: Long,
    ): Int = synchronized(lock) {
        val valid = categories
            .filter { it.sourceId == sourceId }
            .distinctBy { it.categoryId }
        if (valid.isEmpty()) return@synchronized 0
        val database = db()
        database.beginTransaction()
        try {
            val stmt = database.compileStatement(
                "INSERT OR REPLACE INTO categories" +
                    "(sourceId,categoryId,name,position,adultHint,updatedAt) VALUES (?,?,?,?,?,?)",
            )
            for (cat in valid) {
                stmt.bindString(1, sourceId)
                stmt.bindString(2, cat.categoryId)
                stmt.bindString(3, cat.name)
                stmt.bindLong(4, cat.position.toLong())
                bindNullableLong(stmt, 5, cat.adultHint?.let { if (it) 1L else 0L })
                stmt.bindLong(6, now)
                stmt.executeInsert()
                stmt.clearBindings()
            }
            val keep = valid.map { it.categoryId }.toSet()
            val removed = database.rawQuery(
                "SELECT categoryId FROM categories WHERE sourceId=?",
                arrayOf(sourceId),
            ).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val id = c.getString(0)
                        if (id !in keep) add(id)
                    }
                }
            }
            for (id in removed) {
                database.execSQL(
                    "DELETE FROM categories WHERE sourceId=? AND categoryId=?",
                    arrayOf<Any?>(sourceId, id),
                )
                database.execSQL(
                    "DELETE FROM category_members WHERE sourceId=? AND categoryId=?",
                    arrayOf<Any?>(sourceId, id),
                )
                database.execSQL(
                    "DELETE FROM sync_state WHERE sourceId=? AND categoryId=?",
                    arrayOf<Any?>(sourceId, id),
                )
            }
            if (removed.isNotEmpty()) deleteOrphanItemsLocked(database, sourceId)
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        valid.size
    }

    override fun writeCheckpoint(state: SyncState) {
        synchronized(lock) { writeCheckpointLocked(db(), state) }
    }

    private fun writeCheckpointLocked(db: SQLiteDatabase, state: SyncState) {
        val old = readSyncState(db, state.sourceId, state.categoryId)
        val merged = state.copy(
            lastCompleteAt = if (state.lastCompleteAt > 0) state.lastCompleteAt
                else old?.lastCompleteAt ?: 0L,
            attempts = maxOf(state.attempts, old?.attempts ?: 0),
        )
        db.execSQL(
            "INSERT OR REPLACE INTO sync_state(sourceId,categoryId,status,nextPage," +
                "nextCursor,pageHash,itemsSeen,lastSyncAt,lastCompleteAt,runId," +
                "generation,attempts,error,errorKind) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(
                merged.sourceId, merged.categoryId, merged.status.name,
                merged.nextPage, merged.nextCursor, merged.pageHash,
                merged.itemsSeen, merged.lastSyncAt, merged.lastCompleteAt,
                merged.runId, merged.generation, merged.attempts,
                merged.error, merged.errorKind,
            ),
        )
    }

    override fun completeSweep(
        sourceId: String,
        categoryId: String,
        runId: String,
        itemsSeen: Int,
        now: Long,
    ): SweepResult = synchronized(lock) {
        val database = db()
        val state = readSyncState(database, sourceId, categoryId)
        if (!SweepGuard.canSweep(state, runId)) {
            return@synchronized SweepResult(0, 0, refused = true)
        }
        var membersRemoved = 0
        var itemsRemoved = 0
        database.beginTransaction()
        try {
            membersRemoved = database.delete(
                "category_members",
                "sourceId=? AND categoryId=? AND (lastRunId IS NULL OR lastRunId<>?)",
                arrayOf(sourceId, categoryId, runId),
            )
            itemsRemoved = deleteOrphanItemsLocked(database, sourceId)
            writeCheckpointLocked(
                database,
                state!!.copy(
                    status = SyncStatus.COMPLETE,
                    nextPage = 1,
                    nextCursor = null,
                    itemsSeen = itemsSeen,
                    lastSyncAt = now,
                    lastCompleteAt = now,
                    error = null,
                    errorKind = null,
                ),
            )
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        SweepResult(membersRemoved, itemsRemoved)
    }

    /** 删该源无任何分类成员的孤儿条目（连 FTS 行），返回删除数。 */
    private fun deleteOrphanItemsLocked(db: SQLiteDatabase, sourceId: String): Int {
        val victims = db.rawQuery(
            "SELECT rowid,rawId FROM source_items i WHERE i.sourceId=? AND NOT EXISTS (" +
                "SELECT 1 FROM category_members m WHERE m.sourceId=i.sourceId " +
                "AND m.rawId=i.rawId)",
            arrayOf(sourceId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(c.getLong(0) to c.getString(1))
            }
        }
        for ((rowid, rawId) in victims) {
            db.execSQL(
                "DELETE FROM work_members WHERE sourceId=? AND rawId=?",
                arrayOf<Any?>(sourceId, rawId),
            )
            db.execSQL(
                "DELETE FROM source_items WHERE sourceId=? AND rawId=?",
                arrayOf<Any?>(sourceId, rawId),
            )
            if (ftsMode > 0) {
                db.execSQL("DELETE FROM catalog_fts WHERE rowid=?", arrayOf<Any?>(rowid))
            }
        }
        return victims.size
    }

    override fun deleteSources(sourceIds: Collection<String>): Int = synchronized(lock) {
        val ids = sourceIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return@synchronized 0
        val database = db()
        var removed = 0
        database.beginTransaction()
        try {
            for (chunk in ids.chunked(CHUNK)) {
                val marks = CatalogSql.placeholders(chunk.size)
                val args = chunk.toTypedArray<Any?>()
                removed += queryLong(
                    database,
                    "SELECT COUNT(*) FROM source_items WHERE sourceId IN ($marks)",
                    chunk,
                ).toInt()
                if (ftsMode > 0) {
                    database.execSQL(
                        "DELETE FROM catalog_fts WHERE rowid IN (" +
                            "SELECT rowid FROM source_items WHERE sourceId IN ($marks))",
                        args,
                    )
                }
                for (table in listOf(
                    "category_members", "categories", "sync_state",
                    "source_state", "source_items", "work_members",
                )) {
                    database.execSQL("DELETE FROM $table WHERE sourceId IN ($marks)", args)
                }
                deleteOrphanWorksLocked(database)
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        removed
    }

    override fun clearAll() {
        synchronized(lock) {
            val database = db()
            database.beginTransaction()
            try {
                for (table in listOf(
                    "category_members", "categories", "sync_state",
                    "source_state", "source_items",
                    "work_members", "works",
                )) {
                    database.execSQL("DELETE FROM $table")
                }
                if (ftsMode > 0) database.execSQL("DELETE FROM catalog_fts")
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            runCatching {
                database.rawQuery("PRAGMA incremental_vacuum", null).use { it.moveToFirst() }
            }
        }
    }

    override fun prune(maxRows: Int): Int = synchronized(lock) {
        if (maxRows <= 0) return@synchronized 0
        val database = db()
        val total = queryLong(database, "SELECT COUNT(*) FROM source_items", emptyList())
        if (total <= maxRows) return@synchronized 0
        val excess = (total - maxRows).toInt()
        var removed = 0
        database.beginTransaction()
        try {
            val victims = database.rawQuery(
                "SELECT rowid,sourceId,rawId FROM source_items " +
                    "ORDER BY lastSeen ASC, firstSeen ASC LIMIT ?",
                arrayOf(excess.toString()),
            ).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        add(Triple(c.getLong(0), c.getString(1), c.getString(2)))
                    }
                }
            }
            for ((rowid, sourceId, rawId) in victims) {
                database.execSQL(
                    "DELETE FROM work_members WHERE sourceId=? AND rawId=?",
                    arrayOf<Any?>(sourceId, rawId),
                )
                database.execSQL(
                    "DELETE FROM category_members WHERE sourceId=? AND rawId=?",
                    arrayOf<Any?>(sourceId, rawId),
                )
                database.execSQL(
                    "DELETE FROM source_items WHERE sourceId=? AND rawId=?",
                    arrayOf<Any?>(sourceId, rawId),
                )
                if (ftsMode > 0) {
                    database.execSQL(
                        "DELETE FROM catalog_fts WHERE rowid=?", arrayOf<Any?>(rowid),
                    )
                }
                removed++
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        runCatching {
            database.rawQuery("PRAGMA incremental_vacuum(200)", null).use { it.moveToFirst() }
        }
        removed
    }

    // ---------- 代次失效 ----------

    override fun markDirty(sourceIds: Collection<String>) {
        val ids = sourceIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return
        synchronized(lock) {
            val database = db()
            val now = System.currentTimeMillis()
            database.beginTransaction()
            try {
                for (id in ids) {
                    database.execSQL(
                        "INSERT OR IGNORE INTO source_state(sourceId,generation,dirty,updatedAt) " +
                            "VALUES (?,0,0,?)",
                        arrayOf<Any?>(id, now),
                    )
                    database.execSQL(
                        "UPDATE source_state SET generation=generation+1,dirty=1,updatedAt=? " +
                            "WHERE sourceId=?",
                        arrayOf<Any?>(now, id),
                    )
                }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        }
    }

    override fun dirtySourceIds(): Set<String> = synchronized(lock) {
        db().rawQuery("SELECT sourceId FROM source_state WHERE dirty=1", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
    }

    override fun sourceGeneration(sourceId: String): Long = synchronized(lock) {
        queryLong(
            db(),
            "SELECT COALESCE((SELECT generation FROM source_state WHERE sourceId=?),0)",
            listOf(sourceId),
        )
    }

    override fun clearDirty(sourceId: String, generation: Long): Boolean =
        synchronized(lock) {
            val database = db()
            val current = database.rawQuery(
                "SELECT generation FROM source_state WHERE sourceId=?",
                arrayOf(sourceId),
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }
            if (current == null || current != generation) {
                false
            } else {
                database.execSQL(
                    "UPDATE source_state SET dirty=0,updatedAt=? " +
                        "WHERE sourceId=? AND generation=?",
                    arrayOf<Any?>(
                        System.currentTimeMillis(), sourceId, generation,
                    ),
                )
                true
            }
        }

    // ---------- 查询 ----------

    override fun queryItems(
        sourceId: String,
        categoryId: String?,
        offset: Int,
        limit: Int,
        adultMode: Boolean?,
    ): List<CatalogItem> = synchronized(lock) {
        if (limit <= 0) return@synchronized emptyList()
        val q = CatalogSql.itemsQuery(
            sourceId, categoryId, adultMode, offset.coerceAtLeast(0), limit,
        )
        queryItemsLocked(q)
    }

    override fun countItems(
        sourceId: String,
        categoryId: String?,
        adultMode: Boolean?,
    ): Int = synchronized(lock) {
        val q = CatalogSql.countQuery(sourceId, categoryId, adultMode)
        queryLong(db(), q.sql, q.args.map { it.toString() }).toInt()
    }

    override fun queryCategories(
        sourceId: String,
        adultMode: Boolean?,
        includeDirty: Boolean,
    ): List<CatalogCategory> = synchronized(lock) {
        val adultClause = if (adultMode == false) {
            " AND COALESCE(c.adultHint,0)=0"
        } else {
            ""
        }
        val dirtyClause = if (includeDirty) {
            ""
        } else {
            " AND NOT EXISTS (SELECT 1 FROM source_state ss " +
                "WHERE ss.sourceId=c.sourceId AND ss.dirty=1)"
        }
        db().rawQuery(
            "SELECT c.categoryId,c.name,c.position,c.adultHint,c.updatedAt " +
                "FROM categories c WHERE c.sourceId=?$adultClause$dirtyClause " +
                "ORDER BY c.position ASC, c.categoryId ASC",
            arrayOf(sourceId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        CatalogCategory(
                            sourceId = sourceId,
                            categoryId = c.getString(0),
                            name = c.getString(1),
                            position = c.getInt(2),
                            adultHint = if (c.isNull(3)) null else c.getInt(3) != 0,
                            updatedAt = c.getLong(4),
                        ),
                    )
                }
            }
        }
    }

    override fun search(
        keyword: String,
        visibleSourceIds: Set<String>,
        adultMode: Boolean,
        limit: Int,
    ): List<CatalogItem> = synchronized(lock) {
        val kw = keyword.trim()
        val ids = visibleSourceIds.filter { it.isNotBlank() }
        if (kw.isEmpty() || ids.isEmpty() || limit <= 0) {
            return@synchronized emptyList()
        }
        val chunks = ids.chunked(CHUNK)
        val hits = mutableListOf<CatalogItem>()
        for (chunk in chunks) {
            val q = CatalogSql.searchQuery(kw, chunk, adultMode, limit, ftsMode)
            val rows = runCatching { queryItemsLocked(q) }.getOrElse {
                // FTS 表损坏/MATCH 异常时降级 LIKE，口径不变
                if (ftsMode == 0) throw it
                queryItemsLocked(
                    CatalogSql.searchQuery(kw, chunk, adultMode, limit, 0),
                )
            }
            hits += rows
        }
        if (chunks.size == 1) hits
        else hits.sortedByDescending { it.lastSeen }.take(limit)
    }

    override fun syncStates(visibleSourceIds: Set<String>): List<SyncState> =
        synchronized(lock) {
            val ids = visibleSourceIds.filter { it.isNotBlank() }
            if (ids.isEmpty()) return@synchronized emptyList()
            val database = db()
            val out = mutableListOf<SyncState>()
            for (chunk in ids.chunked(CHUNK)) {
                val marks = CatalogSql.placeholders(chunk.size)
                database.rawQuery(
                    "SELECT sourceId,categoryId,status,nextPage,nextCursor,pageHash," +
                        "itemsSeen,lastSyncAt,lastCompleteAt,runId,generation,attempts," +
                        "error,errorKind FROM sync_state WHERE sourceId IN ($marks) " +
                        "ORDER BY sourceId ASC, categoryId ASC",
                    chunk.toTypedArray(),
                ).use { c -> while (c.moveToNext()) out += readSyncState(c) }
            }
            out.sortedWith(compareBy({ it.sourceId }, { it.categoryId }))
        }

    override fun syncState(sourceId: String, categoryId: String): SyncState? =
        synchronized(lock) { readSyncState(db(), sourceId, categoryId) }

    override fun stats(
        visibleSourceIds: Set<String>,
        adultMode: Boolean,
    ): CatalogStats = synchronized(lock) {
        val ids = visibleSourceIds.filter { it.isNotBlank() }
        val database = db()
        val adult = CatalogSql.adultHintClause(adultMode)
        val categoryAdult = if (adultMode) "1=1" else "COALESCE(adultHint,0)=0"
        var items = 0L
        var members = 0L
        var sources = 0
        var categories = 0
        var dirty = 0
        var lastSync = 0L
        var lastComplete = 0L
        for (chunk in ids.chunked(CHUNK)) {
            val marks = CatalogSql.placeholders(chunk.size)
            items += queryLong(
                database,
                "SELECT COUNT(*) FROM source_items i " +
                    "WHERE i.sourceId IN ($marks) AND $adult",
                chunk,
            )
            members += queryLong(
                database,
                "SELECT COUNT(*) FROM category_members m " +
                    "JOIN source_items i ON i.sourceId=m.sourceId AND i.rawId=m.rawId " +
                    "WHERE m.sourceId IN ($marks) AND $adult",
                chunk,
            )
            sources += queryLong(
                database,
                "SELECT COUNT(DISTINCT i.sourceId) FROM source_items i " +
                    "WHERE i.sourceId IN ($marks) AND $adult",
                chunk,
            ).toInt()
            categories += queryLong(
                database,
                "SELECT COUNT(*) FROM categories " +
                    "WHERE sourceId IN ($marks) AND $categoryAdult",
                chunk,
            ).toInt()
            dirty += queryLong(
                database,
                "SELECT COUNT(*) FROM source_state WHERE dirty=1 AND sourceId IN ($marks)",
                chunk,
            ).toInt()
            lastSync = maxOf(
                lastSync,
                queryLong(
                    database,
                    "SELECT COALESCE(MAX(lastSyncAt),0) FROM sync_state " +
                        "WHERE sourceId IN ($marks)",
                    chunk,
                ),
            )
            lastComplete = maxOf(
                lastComplete,
                queryLong(
                    database,
                    "SELECT COALESCE(MAX(lastCompleteAt),0) FROM sync_state " +
                        "WHERE sourceId IN ($marks)",
                    chunk,
                ),
            )
        }
        val scope = if (adultMode) 1 else 0
        val workCount = runCatching {
            queryLong(database,
                "SELECT COUNT(*) FROM works WHERE adultScope=?",
                listOf(scope.toString()))
        }.getOrDefault(0L)
        val multiWorkCount = runCatching {
            queryLong(database,
                "SELECT COUNT(*) FROM works WHERE adultScope=? AND sourceCount>1",
                listOf(scope.toString()))
        }.getOrDefault(0L)
        CatalogStats(
            workCount = workCount,
            multiSourceWorkCount = multiWorkCount,
            itemCount = items,
            memberCount = members,
            sourceCount = sources,
            categoryCount = categories,
            dirtySourceCount = dirty,
            dbBytes = dbFileBytes(),
            ftsMode = when (ftsMode) { 5 -> "fts5"; 4 -> "fts4"; else -> "like" },
            lastSyncAt = lastSync,
            lastCompleteAt = lastComplete,
        )
    }


    // ---------- works 派生分组（阶段3） ----------

    override fun rebuildWorks(
        adultMode: Boolean,
        visibleSourceIds: Set<String>,
        evidenceGate: Boolean,
        batchSize: Int,
        shouldContinue: () -> Boolean,
        onProgress: (scanned: Int) -> Unit,
    ): WorksRebuildResult {
        val ids = visibleSourceIds.filter { it.isNotBlank() }
        if (ids.isEmpty()) return WorksRebuildResult(0, 0, 0, 0, false)
        val scope = if (adultMode) 1 else 0
        val batch = batchSize.coerceIn(100, 20_000)
        // 分批扫描（锁外读、批间查暂停）：只取合并所需列，
        // 隔离下沉 SQL（可见集 + adultHint + dirty），LIMIT 后置于过滤
        val collected = mutableListOf<CatalogItem>()
        var offset = 0
        while (true) {
            if (!shouldContinue()) {
                return WorksRebuildResult(0, 0, 0, collected.size, false)
            }
            val rows = synchronized(lock) {
                val database = db()
                val out = mutableListOf<CatalogItem>()
                for (chunk in ids.chunked(CHUNK)) {
                    val marks = CatalogSql.placeholders(chunk.size)
                    val q = CatalogSql.BuiltQuery(
                        sql = "SELECT ${CatalogSql.ITEM_COLUMNS} FROM source_items i " +
                            "WHERE i.sourceId IN ($marks) AND " +
                            "${CatalogSql.adultHintClause(adultMode)} AND " +
                            "${CatalogSql.NOT_DIRTY_CLAUSE} " +
                            "ORDER BY i.rowid ASC LIMIT ? OFFSET ?",
                        args = chunk + listOf(batch, offset),
                    )
                    out += queryItemsLocked(q)
                }
                out
            }
            if (rows.isEmpty()) break
            collected += rows
            onProgress(collected.size)
            if (rows.size < batch * ids.chunked(CHUNK).size) break
            offset += batch
        }
        if (!shouldContinue()) {
            return WorksRebuildResult(0, 0, 0, collected.size, false)
        }
        val groups = Works.group(collected, evidenceGate = evidenceGate)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val database = db()
            database.beginTransaction()
            try {
                database.execSQL(
                    "DELETE FROM work_members WHERE adultScope=?",
                    arrayOf<Any?>(scope))
                database.execSQL(
                    "DELETE FROM works WHERE adultScope=?",
                    arrayOf<Any?>(scope))
                val insertWork = database.compileStatement(
                    "INSERT OR REPLACE INTO works(workId,adultScope,normKey," +
                        "title,memberCount,sourceCount,updatedAt) " +
                        "VALUES (?,?,?,?,?,?,?)")
                val insertMember = database.compileStatement(
                    "INSERT OR IGNORE INTO work_members" +
                        "(adultScope,workId,sourceId,rawId) VALUES (?,?,?,?)")
                for (g in groups) {
                    insertWork.bindString(1, g.workId)
                    insertWork.bindLong(2, scope.toLong())
                    insertWork.bindString(3, g.normKey)
                    insertWork.bindString(4, g.title)
                    insertWork.bindLong(5, g.members.size.toLong())
                    insertWork.bindLong(6, g.sourceCount.toLong())
                    insertWork.bindLong(7, now)
                    insertWork.executeInsert(); insertWork.clearBindings()
                    for (m in g.members) {
                        insertMember.bindLong(1, scope.toLong())
                        insertMember.bindString(2, g.workId)
                        insertMember.bindString(3, m.sourceId)
                        insertMember.bindString(4, m.rawId)
                        insertMember.executeInsert()
                        insertMember.clearBindings()
                    }
                }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        }
        return WorksRebuildResult(
            works = groups.size,
            members = groups.sumOf { it.members.size },
            multiSourceWorks = groups.count { it.multiSource },
            scanned = collected.size,
            completed = true,
        )
    }

    override fun workGroupsFor(
        refs: Collection<Pair<String, String>>,
        adultMode: Boolean,
        visibleSourceIds: Set<String>,
    ): Map<String, List<CatalogItem>> = synchronized(lock) {
        val ids = visibleSourceIds.filter { it.isNotBlank() }
        val wanted = refs.filter { it.first in ids && it.second.isNotBlank() }
            .distinct()
        if (wanted.isEmpty() || ids.isEmpty()) {
            return@synchronized emptyMap()
        }
        val scope = if (adultMode) 1 else 0
        val database = db()
        // 先查 refs 所属 workId（作用域内），再查这些 works 的全部成员；
        // 成员行同样过可见集/adultHint/dirty，绝不跨模式泄漏源名
        val workIdByRef = mutableMapOf<String, String>()
        for (chunk in wanted.chunked(200)) {
            val cond = chunk.joinToString(" OR ") {
                "(sourceId=? AND rawId=?)" }
            val args = mutableListOf<String>(scope.toString())
            chunk.forEach { args += it.first; args += it.second }
            runCatching {
                database.rawQuery(
                    "SELECT sourceId,rawId,workId FROM work_members " +
                        "WHERE adultScope=? AND ($cond)",
                    args.toTypedArray(),
                ).use { c ->
                    while (c.moveToNext()) {
                        workIdByRef[c.getString(0) + "|" + c.getString(1)] =
                            c.getString(2)
                    }
                }
            }
        }
        if (workIdByRef.isEmpty()) return@synchronized emptyMap()
        val membersByWork = mutableMapOf<String, MutableList<CatalogItem>>()
        for (workChunk in workIdByRef.values.distinct().chunked(200)) {
            val marks = CatalogSql.placeholders(workChunk.size)
            for (idChunk in ids.chunked(CHUNK)) {
                val idMarks = CatalogSql.placeholders(idChunk.size)
                val q = CatalogSql.BuiltQuery(
                    sql = "SELECT wm.workId,${CatalogSql.ITEM_COLUMNS} " +
                        "FROM work_members wm JOIN source_items i " +
                        "ON i.sourceId=wm.sourceId AND i.rawId=wm.rawId " +
                        "WHERE wm.adultScope=? AND wm.workId IN ($marks) " +
                        "AND i.sourceId IN ($idMarks) AND " +
                        "${CatalogSql.adultHintClause(adultMode)} AND " +
                        "${CatalogSql.NOT_DIRTY_CLAUSE}",
                    args = listOf<Any?>(scope) + workChunk + idChunk,
                )
                runCatching {
                    database.rawQuery(
                        q.sql, q.args.map { it?.toString() }.toTypedArray(),
                    ).use { c ->
                        while (c.moveToNext()) {
                            membersByWork.getOrPut(c.getString(0)) {
                                mutableListOf()
                            } += readItem(c, 1)
                        }
                    }
                }
            }
        }
        workIdByRef.mapValues { (_, workId) ->
            (membersByWork[workId] ?: emptyList())
                .distinctBy { it.sourceId + "|" + it.rawId }
        }.filterValues { it.isNotEmpty() }
    }

    /** 删无成员的 works 行（删源/清扫后收尾，派生层自愈）。 */
    private fun deleteOrphanWorksLocked(db: SQLiteDatabase) {
        runCatching {
            db.execSQL(
                "DELETE FROM works WHERE NOT EXISTS (SELECT 1 FROM " +
                    "work_members wm WHERE wm.adultScope=works.adultScope " +
                    "AND wm.workId=works.workId)")
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { helper.close() }
            ftsMode = -1
        }
    }

    // ---------- 行读取 ----------

    private data class ItemRow(val rowid: Long, val item: CatalogItem)

    private fun readItemRow(
        db: SQLiteDatabase, sourceId: String, rawId: String,
    ): ItemRow? = db.rawQuery(
        "SELECT i.rowid,${CatalogSql.ITEM_COLUMNS} FROM source_items i " +
            "WHERE i.sourceId=? AND i.rawId=?",
        arrayOf(sourceId, rawId),
    ).use { c ->
        if (!c.moveToFirst()) null
        else ItemRow(c.getLong(0), readItem(c, 1))
    }

    private fun queryItemsLocked(q: CatalogSql.BuiltQuery): List<CatalogItem> =
        db().rawQuery(q.sql, q.args.map { it?.toString() }.toTypedArray()).use { c ->
            buildList { while (c.moveToNext()) add(readItem(c, 0)) }
        }

    /** 列序与 CatalogSql.ITEM_COLUMNS 对齐，base 为起始列下标。 */
    private fun readItem(c: Cursor, base: Int): CatalogItem = CatalogItem(
        sourceId = c.getString(base),
        rawId = c.getString(base + 1),
        title = c.getString(base + 2),
        coverUrl = c.stringOrNull(base + 3),
        type = runCatching { ContentType.valueOf(c.getString(base + 4)) }
            .getOrDefault(ContentType.VIDEO),
        subtitle = c.stringOrNull(base + 5),
        updatedAt = c.longOrNull(base + 6),
        year = c.longOrNull(base + 7)?.toInt(),
        area = c.stringOrNull(base + 8),
        categoryName = c.stringOrNull(base + 9),
        epCount = c.longOrNull(base + 10)?.toInt(),
        remarks = c.stringOrNull(base + 11),
        adultHint = c.longOrNull(base + 12)?.let { it != 0L },
        pinyin = c.getString(base + 13) ?: "",
        hash = c.getString(base + 14) ?: "",
        firstSeen = c.getLong(base + 15),
        lastSeen = c.getLong(base + 16),
        lastRunId = c.stringOrNull(base + 17),
    )

    private fun readSyncState(
        db: SQLiteDatabase, sourceId: String, categoryId: String,
    ): SyncState? = db.rawQuery(
        "SELECT sourceId,categoryId,status,nextPage,nextCursor,pageHash,itemsSeen," +
            "lastSyncAt,lastCompleteAt,runId,generation,attempts,error,errorKind " +
            "FROM sync_state WHERE sourceId=? AND categoryId=?",
        arrayOf(sourceId, categoryId),
    ).use { c -> if (c.moveToFirst()) readSyncState(c) else null }

    private fun readSyncState(c: Cursor): SyncState = SyncState(
        sourceId = c.getString(0),
        categoryId = c.getString(1),
        status = runCatching { SyncStatus.valueOf(c.getString(2)) }
            .getOrDefault(SyncStatus.IDLE),
        nextPage = c.getInt(3),
        nextCursor = c.stringOrNull(4),
        pageHash = c.stringOrNull(5),
        itemsSeen = c.getInt(6),
        lastSyncAt = c.getLong(7),
        lastCompleteAt = c.getLong(8),
        runId = c.stringOrNull(9),
        generation = c.getLong(10),
        attempts = c.getInt(11),
        error = c.stringOrNull(12),
        errorKind = c.stringOrNull(13),
    )

    private fun queryLong(
        db: SQLiteDatabase, sql: String, args: List<String>,
    ): Long = db.rawQuery(sql, args.toTypedArray()).use { c ->
        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
    }

    private fun dbFileBytes(): Long {
        val file = appContext.getDatabasePath(CatalogSql.DB_NAME)
        return listOf("", "-wal", "-shm").sumOf { suffix ->
            File(file.path + suffix).let { if (it.exists()) it.length() else 0L }
        }
    }

    private fun Cursor.stringOrNull(index: Int): String? =
        if (isNull(index)) null else getString(index)

    private fun Cursor.longOrNull(index: Int): Long? =
        if (isNull(index)) null else getLong(index)

    private companion object {
        /** IN 占位分批大小，避开旧设备 SQLite 变量上限（999）。 */
        const val CHUNK = 400
    }
}
