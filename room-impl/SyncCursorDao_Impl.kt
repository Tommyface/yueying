package com.yueying.player.data.db

// 手写同步的 Room 生成代码（手动流水线不跑 KSP，见 AppDatabase.kt 头注）。
// 改实体时同步改这里与 room-impl/ 副本；跑 Gradle/KSP 后由编译器重生成覆盖。

import androidx.room.CoroutinesRoom
import androidx.room.RoomDatabase
import androidx.room.util.createCancellationSignal
import java.util.concurrent.Callable
import kotlinx.coroutines.flow.Flow

@Suppress("UNCHECKED_CAST", "DEPRECATION", "REDUNDANT_PROJECTION")
class SyncCursorDao_Impl(private val __db: RoomDatabase) : SyncCursorDao {

    private fun queryList(sql: String, args: Array<Any?> = emptyArray()): List<SyncCursorEntity> =
        __db.openHelper.readableDatabase.query(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) add(SyncCursorEntity(c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getString(2), if (c.isNull(3)) null else c.getString(3), c.getInt(4), c.getInt(5), c.getLong(6)))
            }
        }

    private fun insertAll(entries: List<SyncCursorEntity>) {
        __db.beginTransaction()
        try {
            val stmt = __db.openHelper.writableDatabase.compileStatement(
                "INSERT OR REPLACE INTO `sync_cursors` (`sourceId`,`headHash`,`cursor`,`etag`,`itemCount`,`deletedCount`,`lastSyncAt`) VALUES (?,?,?,?,?,?,?)")
            for (e in entries) {
                    stmt.bindString(1, e.sourceId)
                    stmt.bindString(2, e.headHash)
                    if (e.cursor == null) stmt.bindNull(3) else stmt.bindString(3, e.cursor)
                    if (e.etag == null) stmt.bindNull(4) else stmt.bindString(4, e.etag)
                    stmt.bindLong(5, e.itemCount.toLong())
                    stmt.bindLong(6, e.deletedCount.toLong())
                    stmt.bindLong(7, e.lastSyncAt)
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

    override fun observeAll(): Flow<List<SyncCursorEntity>> =
        CoroutinesRoom.createFlow(__db, false, arrayOf("sync_cursors"),
            Callable { queryList("SELECT * FROM sync_cursors ORDER BY lastSyncAt DESC", emptyArray()) })

    override suspend fun get(sourceId: String): SyncCursorEntity? =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable { queryList("SELECT * FROM sync_cursors WHERE sourceId = ?", arrayOf<Any?>(sourceId)).firstOrNull() })

    override suspend fun upsert(entry: SyncCursorEntity) {
        CoroutinesRoom.execute(__db, true, Callable { insertAll(listOf(entry)) })
    }

    override suspend fun delete(sourceId: String) {
        CoroutinesRoom.execute(__db, true, Callable { deleteWhere("DELETE FROM sync_cursors WHERE sourceId = ?", sourceId) })
    }

    companion object {
        @JvmStatic
        fun getRequiredConverters(): List<Class<*>> = emptyList()
    }
}
