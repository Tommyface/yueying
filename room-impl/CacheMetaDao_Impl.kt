package com.yueying.player.data.db

// 手写同步的 Room 生成代码（手动流水线不跑 KSP，见 AppDatabase.kt 头注）。
// 改实体时同步改这里与 room-impl/ 副本；跑 Gradle/KSP 后由编译器重生成覆盖。

import androidx.room.CoroutinesRoom
import androidx.room.RoomDatabase
import androidx.room.util.createCancellationSignal
import java.util.concurrent.Callable
import kotlinx.coroutines.flow.Flow

@Suppress("UNCHECKED_CAST", "DEPRECATION", "REDUNDANT_PROJECTION")
class CacheMetaDao_Impl(private val __db: RoomDatabase) : CacheMetaDao {

    private fun queryList(sql: String, args: Array<Any?> = emptyArray()): List<CacheMetaEntity> =
        __db.openHelper.readableDatabase.query(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) add(CacheMetaEntity(c.getString(0), c.getString(1), c.getLong(2), c.getInt(3), c.getLong(4), c.getInt(5) != 0, if (c.isNull(6)) null else c.getString(6), c.getLong(7)))
            }
        }

    private fun insertAll(entries: List<CacheMetaEntity>) {
        __db.beginTransaction()
        try {
            val stmt = __db.openHelper.writableDatabase.compileStatement(
                "INSERT OR REPLACE INTO `cache_meta` (`key`,`category`,`bytes`,`itemCount`,`limitBytes`,`clearable`,`note`,`updatedAt`) VALUES (?,?,?,?,?,?,?,?)")
            for (e in entries) {
                    stmt.bindString(1, e.key)
                    stmt.bindString(2, e.category)
                    stmt.bindLong(3, e.bytes)
                    stmt.bindLong(4, e.itemCount.toLong())
                    stmt.bindLong(5, e.limitBytes)
                    stmt.bindLong(6, if (e.clearable) 1L else 0L)
                    if (e.note == null) stmt.bindNull(7) else stmt.bindString(7, e.note)
                    stmt.bindLong(8, e.updatedAt)
                stmt.executeInsert()
                stmt.clearBindings()
            }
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

    override fun observeAll(): Flow<List<CacheMetaEntity>> =
        CoroutinesRoom.createFlow(__db, false, arrayOf("cache_meta"),
            Callable { queryList("SELECT * FROM cache_meta ORDER BY bytes DESC", emptyArray()) })

    override suspend fun getAll(): List<CacheMetaEntity> =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable { queryList("SELECT * FROM cache_meta ORDER BY bytes DESC", emptyArray()) })

    override suspend fun upsertAll(entries: List<CacheMetaEntity>) {
        CoroutinesRoom.execute(__db, true, Callable { insertAll(entries) })
    }

    override suspend fun deleteAll() {
        CoroutinesRoom.execute(__db, true, Callable { deleteAllRows("DELETE FROM cache_meta") })
    }

    companion object {
        @JvmStatic
        fun getRequiredConverters(): List<Class<*>> = emptyList()
    }
}
