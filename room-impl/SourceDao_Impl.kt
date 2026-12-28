package com.yueying.player.data.db

// 手写同步的 Room 生成代码（手动流水线不跑 KSP，见 AppDatabase.kt 头注）。
// 改实体时同步改这里与 room-impl/ 副本；跑 Gradle/KSP 后由编译器重生成覆盖。

import androidx.room.CoroutinesRoom
import androidx.room.RoomDatabase
import androidx.room.util.createCancellationSignal
import java.util.concurrent.Callable
import kotlinx.coroutines.flow.Flow

@Suppress("UNCHECKED_CAST", "DEPRECATION", "REDUNDANT_PROJECTION")
class SourceDao_Impl(private val __db: RoomDatabase) : SourceDao {

    private fun queryList(sql: String, args: Array<Any?> = emptyArray()): List<SourceEntity> =
        __db.openHelper.readableDatabase.query(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) add(SourceEntity(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4) != 0, if (c.isNull(5)) null else c.getString(5), if (c.isNull(6)) null else c.getInt(6) != 0, if (c.isNull(7)) null else c.getInt(7) != 0, c.getInt(8) != 0, c.getInt(9), c.getInt(10), c.getLong(11), c.getLong(12), c.getLong(13)))
            }
        }

    private fun insertAll(entries: List<SourceEntity>) {
        __db.beginTransaction()
        try {
            val stmt = __db.openHelper.writableDatabase.compileStatement(
                "INSERT OR REPLACE INTO `sources` (`id`,`name`,`type`,`baseUrls`,`enabled`,`note`,`groupOverride`,`adultMark`,`autoAdult`,`okCount`,`failCount`,`lastOkAt`,`lastFailAt`,`updatedAt`) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
            for (e in entries) {
                    stmt.bindString(1, e.id)
                    stmt.bindString(2, e.name)
                    stmt.bindString(3, e.type)
                    stmt.bindString(4, e.baseUrls)
                    stmt.bindLong(5, if (e.enabled) 1L else 0L)
                    if (e.note == null) stmt.bindNull(6) else stmt.bindString(6, e.note)
                    if (e.groupOverride == null) stmt.bindNull(7) else stmt.bindLong(7, if (e.groupOverride == true) 1L else 0L)
                    if (e.adultMark == null) stmt.bindNull(8) else stmt.bindLong(8, if (e.adultMark == true) 1L else 0L)
                    stmt.bindLong(9, if (e.autoAdult) 1L else 0L)
                    stmt.bindLong(10, e.okCount.toLong())
                    stmt.bindLong(11, e.failCount.toLong())
                    stmt.bindLong(12, e.lastOkAt)
                    stmt.bindLong(13, e.lastFailAt)
                    stmt.bindLong(14, e.updatedAt)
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

    override fun observeAll(): Flow<List<SourceEntity>> =
        CoroutinesRoom.createFlow(__db, false, arrayOf("sources"),
            Callable { queryList("SELECT * FROM sources ORDER BY id ASC", emptyArray()) })

    override suspend fun getAll(): List<SourceEntity> =
        CoroutinesRoom.execute(__db, false, createCancellationSignal(),
            Callable { queryList("SELECT * FROM sources ORDER BY id ASC", emptyArray()) })

    override suspend fun upsertAll(entries: List<SourceEntity>) {
        CoroutinesRoom.execute(__db, true, Callable { insertAll(entries) })
    }

    override suspend fun deleteById(id: String) {
        CoroutinesRoom.execute(__db, true, Callable { deleteWhere("DELETE FROM sources WHERE id = ?", id) })
    }

    companion object {
        @JvmStatic
        fun getRequiredConverters(): List<Class<*>> = emptyList()
    }
}
