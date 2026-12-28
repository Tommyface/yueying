package com.yueying.player.data.db

// 手写同步的 Room 生成代码（手动流水线不跑 KSP，见 AppDatabase.kt 头注）。
// 改实体时同步改这里与 room-impl/ 副本；跑 Gradle/KSP 后由编译器重生成覆盖。

import androidx.room.CoroutinesRoom
import androidx.room.RoomDatabase
import androidx.room.util.createCancellationSignal
import java.util.concurrent.Callable
import kotlinx.coroutines.flow.Flow

@Suppress("UNCHECKED_CAST", "DEPRECATION", "REDUNDANT_PROJECTION")
class LocalItemDao_Impl(private val __db: RoomDatabase) : LocalItemDao {

    private fun insertAll(entries: List<LocalItemEntity>) {
        __db.beginTransaction()
        try {
            val stmt = __db.openHelper.writableDatabase.compileStatement(
                "INSERT OR REPLACE INTO `local_items` (`key`,`sourceId`,`rawId`,`title`,`alias`,`pinyin`,`coverUrl`,`type`,`origin`,`adult`,`fromFavorite`,`fromHistory`,`updatedAt`) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)")
            for (e in entries) {
                    stmt.bindString(1, e.key)
                    stmt.bindString(2, e.sourceId)
                    stmt.bindString(3, e.rawId)
                    stmt.bindString(4, e.title)
                    stmt.bindString(5, e.alias)
                    stmt.bindString(6, e.pinyin)
                    if (e.coverUrl == null) stmt.bindNull(7) else stmt.bindString(7, e.coverUrl)
                    stmt.bindString(8, e.type)
                    stmt.bindString(9, e.origin)
                    if (e.adult == null) stmt.bindNull(10) else stmt.bindLong(10, if (e.adult == true) 1L else 0L)
                    stmt.bindLong(11, if (e.fromFavorite) 1L else 0L)
                    stmt.bindLong(12, if (e.fromHistory) 1L else 0L)
                    stmt.bindLong(13, e.updatedAt)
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

    override suspend fun upsertAll(entries: List<LocalItemEntity>) {
        CoroutinesRoom.execute(__db, true, Callable { insertAll(entries) })
    }

    override suspend fun count(): Int =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable {
                __db.openHelper.readableDatabase.query(
                    "SELECT COUNT(*) FROM local_items", emptyArray<Any?>(),
                ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            })

    override suspend fun deleteBySource(sourceId: String) {
        CoroutinesRoom.execute(__db, true, Callable { deleteWhere("DELETE FROM local_items WHERE sourceId = ?", sourceId) })
    }

    override suspend fun deleteAll() {
        CoroutinesRoom.execute(__db, true, Callable { deleteAllRows("DELETE FROM local_items") })
    }

    companion object {
        @JvmStatic
        fun getRequiredConverters(): List<Class<*>> = emptyList()
    }
}
