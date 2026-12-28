package com.yueying.player.data.db

// 手写同步的 Room 生成代码（手动流水线不跑 KSP，见 AppDatabase.kt 头注）。
// 改实体时同步改这里与 room-impl/ 副本；跑 Gradle/KSP 后由编译器重生成覆盖。

import androidx.room.CoroutinesRoom
import androidx.room.RoomDatabase
import androidx.room.util.createCancellationSignal
import java.util.concurrent.Callable
import kotlinx.coroutines.flow.Flow

@Suppress("UNCHECKED_CAST", "DEPRECATION", "REDUNDANT_PROJECTION")
class SearchHistoryDao_Impl(private val __db: RoomDatabase) : SearchHistoryDao {

    private fun queryList(sql: String, args: Array<Any?> = emptyArray()): List<SearchHistoryEntity> =
        __db.openHelper.readableDatabase.query(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) add(SearchHistoryEntity(c.getString(0), c.getInt(1), c.getString(2), c.getInt(3), c.getLong(4)))
            }
        }

    private fun insertAll(entries: List<SearchHistoryEntity>) {
        __db.beginTransaction()
        try {
            val stmt = __db.openHelper.writableDatabase.compileStatement(
                "INSERT OR REPLACE INTO `search_history` (`key`,`mode`,`keyword`,`sortOrder`,`updatedAt`) VALUES (?,?,?,?,?)")
            for (e in entries) {
                    stmt.bindString(1, e.key)
                    stmt.bindLong(2, e.mode.toLong())
                    stmt.bindString(3, e.keyword)
                    stmt.bindLong(4, e.sortOrder.toLong())
                    stmt.bindLong(5, e.updatedAt)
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

    override fun observeByMode(mode: Int): Flow<List<SearchHistoryEntity>> =
        CoroutinesRoom.createFlow(__db, false, arrayOf("search_history"),
            Callable { queryList("SELECT * FROM search_history WHERE mode = ? ORDER BY sortOrder ASC", arrayOf<Any?>(mode)) })

    override suspend fun getByMode(mode: Int): List<SearchHistoryEntity> =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable { queryList("SELECT * FROM search_history WHERE mode = ? ORDER BY sortOrder ASC", arrayOf<Any?>(mode)) })

    override suspend fun upsertAll(entries: List<SearchHistoryEntity>) {
        CoroutinesRoom.execute(__db, true, Callable { insertAll(entries) })
    }

    override suspend fun deleteByMode(mode: Int) {
        CoroutinesRoom.execute(__db, true, Callable {
            __db.beginTransaction()
            try {
                __db.openHelper.writableDatabase.execSQL(
                    "DELETE FROM search_history WHERE mode = ?", arrayOf<Any?>(mode))
                __db.setTransactionSuccessful()
            } finally {
                __db.endTransaction()
            }
        })
    }

    override suspend fun deleteAll() {
        CoroutinesRoom.execute(__db, true, Callable { deleteAllRows("DELETE FROM search_history") })
    }

    companion object {
        @JvmStatic
        fun getRequiredConverters(): List<Class<*>> = emptyList()
    }
}
