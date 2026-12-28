package com.yueying.player.data.db

// 手写同步的 Room 生成代码（手动流水线不跑 KSP，见 AppDatabase.kt 头注）。
// 改实体时同步改这里与 room-impl/ 副本；跑 Gradle/KSP 后由编译器重生成覆盖。

import androidx.room.CoroutinesRoom
import androidx.room.RoomDatabase
import androidx.room.util.createCancellationSignal
import java.util.concurrent.Callable
import kotlinx.coroutines.flow.Flow

@Suppress("UNCHECKED_CAST", "DEPRECATION", "REDUNDANT_PROJECTION")
class FavoriteDao_Impl(private val __db: RoomDatabase) : FavoriteDao {

    private fun queryList(sql: String, args: Array<Any?> = emptyArray()): List<FavoriteEntity> =
        __db.openHelper.readableDatabase.query(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) add(FavoriteEntity(c.getString(0), c.getString(1), c.getString(2), c.getString(3), if (c.isNull(4)) null else c.getString(4), c.getInt(5), c.getInt(6), c.getInt(7), if (c.isNull(8)) null else c.getInt(8) != 0, c.getInt(9), c.getLong(10)))
            }
        }

    private fun insertAll(entries: List<FavoriteEntity>) {
        __db.beginTransaction()
        try {
            val stmt = __db.openHelper.writableDatabase.compileStatement(
                "INSERT OR REPLACE INTO `favorites` (`key`,`sourceId`,`rawId`,`title`,`coverUrl`,`watched`,`total`,`latest`,`adult`,`sortOrder`,`updatedAt`) VALUES (?,?,?,?,?,?,?,?,?,?,?)")
            for (e in entries) {
                    stmt.bindString(1, e.key)
                    stmt.bindString(2, e.sourceId)
                    stmt.bindString(3, e.rawId)
                    stmt.bindString(4, e.title)
                    if (e.coverUrl == null) stmt.bindNull(5) else stmt.bindString(5, e.coverUrl)
                    stmt.bindLong(6, e.watched.toLong())
                    stmt.bindLong(7, e.total.toLong())
                    stmt.bindLong(8, e.latest.toLong())
                    if (e.adult == null) stmt.bindNull(9) else stmt.bindLong(9, if (e.adult == true) 1L else 0L)
                    stmt.bindLong(10, e.sortOrder.toLong())
                    stmt.bindLong(11, e.updatedAt)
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

    override fun observeAll(): Flow<List<FavoriteEntity>> =
        CoroutinesRoom.createFlow(__db, false, arrayOf("favorites"),
            Callable { queryList("SELECT * FROM favorites ORDER BY sortOrder ASC", emptyArray()) })

    override suspend fun getAll(): List<FavoriteEntity> =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable { queryList("SELECT * FROM favorites ORDER BY sortOrder ASC", emptyArray()) })

    override suspend fun upsertAll(entries: List<FavoriteEntity>) {
        CoroutinesRoom.execute(__db, true, Callable { insertAll(entries) })
    }

    override suspend fun deleteByKey(key: String) {
        CoroutinesRoom.execute(__db, true, Callable { deleteWhere("DELETE FROM favorites WHERE `key` = ?", key) })
    }

    override suspend fun deleteAll() {
        CoroutinesRoom.execute(__db, true, Callable { deleteAllRows("DELETE FROM favorites") })
    }

    companion object {
        @JvmStatic
        fun getRequiredConverters(): List<Class<*>> = emptyList()
    }
}
