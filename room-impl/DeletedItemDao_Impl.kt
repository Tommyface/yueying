package com.yueying.player.data.db

// 手写同步的 Room 生成代码（手动流水线不跑 KSP，见 AppDatabase.kt 头注）。
// 改实体时同步改这里与 room-impl/ 副本；跑 Gradle/KSP 后由编译器重生成覆盖。

import androidx.room.CoroutinesRoom
import androidx.room.RoomDatabase
import androidx.room.util.createCancellationSignal
import java.util.concurrent.Callable
import kotlinx.coroutines.flow.Flow

@Suppress("UNCHECKED_CAST", "DEPRECATION", "REDUNDANT_PROJECTION")
class DeletedItemDao_Impl(private val __db: RoomDatabase) : DeletedItemDao {

    private fun queryList(sql: String, args: Array<Any?> = emptyArray()): List<DeletedItemEntity> =
        __db.openHelper.readableDatabase.query(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) add(DeletedItemEntity(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4), c.getLong(5)))
            }
        }

    private fun insertAll(entries: List<DeletedItemEntity>) {
        __db.beginTransaction()
        try {
            val stmt = __db.openHelper.writableDatabase.compileStatement(
                "INSERT OR REPLACE INTO `deleted_items` (`key`,`sourceId`,`rawId`,`title`,`deletedAt`,`lastSeenAt`) VALUES (?,?,?,?,?,?)")
            for (e in entries) {
                    stmt.bindString(1, e.key)
                    stmt.bindString(2, e.sourceId)
                    stmt.bindString(3, e.rawId)
                    stmt.bindString(4, e.title)
                    stmt.bindLong(5, e.deletedAt)
                    stmt.bindLong(6, e.lastSeenAt)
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

    override suspend fun getBySource(sourceId: String): List<DeletedItemEntity> =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable { queryList("SELECT * FROM deleted_items WHERE sourceId = ? ORDER BY deletedAt DESC", arrayOf<Any?>(sourceId)) })

    override suspend fun upsertAll(entries: List<DeletedItemEntity>) {
        CoroutinesRoom.execute(__db, true, Callable { insertAll(entries) })
    }

    override suspend fun deleteByKey(key: String) {
        CoroutinesRoom.execute(__db, true, Callable { deleteWhere("DELETE FROM deleted_items WHERE `key` = ?", key) })
    }

    override suspend fun deleteBySource(sourceId: String) {
        CoroutinesRoom.execute(__db, true, Callable { deleteWhere("DELETE FROM deleted_items WHERE sourceId = ?", sourceId) })
    }

    companion object {
        @JvmStatic
        fun getRequiredConverters(): List<Class<*>> = emptyList()
    }
}
