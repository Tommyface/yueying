package com.yueying.player.data.db

// 手写同步的 Room 生成代码（手动流水线不跑 KSP，见 AppDatabase.kt 头注）。
// 改实体时同步改这里与 room-impl/ 副本；跑 Gradle/KSP 后由编译器重生成覆盖。

import androidx.room.CoroutinesRoom
import androidx.room.RoomDatabase
import androidx.room.util.createCancellationSignal
import java.util.concurrent.Callable
import kotlinx.coroutines.flow.Flow

@Suppress("UNCHECKED_CAST", "DEPRECATION", "REDUNDANT_PROJECTION")
class HistoryDao_Impl(private val __db: RoomDatabase) : HistoryDao {

    private fun queryList(sql: String, args: Array<Any?> = emptyArray()): List<HistoryEntity> =
        __db.openHelper.readableDatabase.query(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) add(HistoryEntity(c.getString(0), c.getString(1), c.getString(2), c.getString(3), if (c.isNull(4)) null else c.getString(4), c.getString(5), c.getString(6), c.getLong(7), c.getLong(8), c.getLong(9)))
            }
        }

    private fun insertAll(entries: List<HistoryEntity>) {
        __db.beginTransaction()
        try {
            val stmt = __db.openHelper.writableDatabase.compileStatement(
                "INSERT OR REPLACE INTO `history` (`key`,`sourceId`,`itemId`,`title`,`coverUrl`,`episodeName`,`streamUrl`,`positionMs`,`durationMs`,`updatedAt`) VALUES (?,?,?,?,?,?,?,?,?,?)")
            for (e in entries) {
                    stmt.bindString(1, e.key)
                    stmt.bindString(2, e.sourceId)
                    stmt.bindString(3, e.itemId)
                    stmt.bindString(4, e.title)
                    if (e.coverUrl == null) stmt.bindNull(5) else stmt.bindString(5, e.coverUrl)
                    stmt.bindString(6, e.episodeName)
                    stmt.bindString(7, e.streamUrl)
                    stmt.bindLong(8, e.positionMs)
                    stmt.bindLong(9, e.durationMs)
                    stmt.bindLong(10, e.updatedAt)
                stmt.executeInsert()
                stmt.clearBindings()
            }
            __db.setTransactionSuccessful()
        } finally {
            __db.endTransaction()
        }
    }

    private fun deleteWhere(sql: String, arg: String) {
        __db.beginTransaction()
        try {
            val stmt = __db.openHelper.writableDatabase.compileStatement(sql)
            stmt.bindString(1, arg)
            stmt.executeUpdateDelete()
            __db.setTransactionSuccessful()
        } finally {
            __db.endTransaction()
        }
    }

    private fun deleteAllRows(sql: String) {
        __db.beginTransaction()
        try {
            __db.openHelper.writableDatabase.execSQL(sql)
            __db.setTransactionSuccessful()
        } finally {
            __db.endTransaction()
        }
    }

    override suspend fun upsert(entry: HistoryEntity) {
        CoroutinesRoom.execute(__db, true, Callable { insertAll(listOf(entry)) })
    }

    override suspend fun upsertAll(entries: List<HistoryEntity>) {
        CoroutinesRoom.execute(__db, true, Callable { insertAll(entries) })
    }

    override fun observeAll(): Flow<List<HistoryEntity>> =
        CoroutinesRoom.createFlow(__db, false, arrayOf("history"),
            Callable { queryList("SELECT * FROM history ORDER BY updatedAt DESC LIMIT 100", emptyArray()) })

    override suspend fun getAll(): List<HistoryEntity> =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable { queryList("SELECT * FROM history ORDER BY updatedAt DESC LIMIT 1000", emptyArray()) })

    override suspend fun get(key: String): HistoryEntity? =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable { queryList("SELECT * FROM history WHERE `key` = ?", arrayOf<Any?>(key)).firstOrNull() })

    override suspend fun getByItem(sourceId: String, itemId: String): List<HistoryEntity> =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable { queryList("SELECT * FROM history WHERE sourceId = ? AND itemId = ? ORDER BY updatedAt DESC", arrayOf<Any?>(sourceId, itemId)) })

    override suspend fun delete(key: String) {
        CoroutinesRoom.execute(__db, true, Callable { deleteWhere("DELETE FROM history WHERE `key` = ?", key) })
    }

    override suspend fun deleteAll() {
        CoroutinesRoom.execute(__db, true, Callable { deleteAllRows("DELETE FROM history") })
    }

    companion object {
        @JvmStatic
        fun getRequiredConverters(): List<Class<*>> = emptyList()
    }
}
