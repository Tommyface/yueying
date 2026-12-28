package com.yueying.player.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/**
 * Room 数据库 v5（P1-7/P1-14/P2-26/27/M 批 #20 索引）：history + favorites +
 * search_history + sources + sync_cursors + deleted_items +
 * local_items（本地全库索引内容表）+ cache_meta（缓存容量记账）八表，
 * 另有 local_items_fts FTS5 虚拟表（见下）。
 *
 * FTS5 说明（P2-26）：Room 2.6.1 只有 @Fts3/@Fts4、无 @Fts5 注解
 * （离线缓存无更高版本 Room，升级会断手动流水线），故 FTS5 虚拟表
 * 不声明为实体，由 Migration/createAllTables 手写建表、LocalSearchStore
 * 手写同步（rowid 与 local_items 对齐）。非实体故不进 identity
 * hash 与 onValidateSchema（KSP 重生成 impl 后新装无此表，
 * LocalSearchStore 缺表补建自愈）；建表失败（旧设备 SQLite 无 fts5
 * 模块）降级 FTS4、再失败无 FTS 走 LIKE，永不因 FTS 挡住开库丢数据。
 *
 * 手动流水线兼容（重要）：build_manual.py 不跑 KSP，复用
 * app/build/generated/ksp/debug/kotlin 下的 *_Impl.kt。本次改实体时已
 * 同步手写更新该目录的生成代码（AppDatabase_Impl + 各 Dao_Impl），
 * 副本存 yueying/room-impl/（流水线校验两处逐文件哈希一致，
 * generated 缺失时回退用副本，另做实体/impl 一致性门禁，见
 * build_manual.py room_impl_sources）。
 * identity hash（v5 纠正）：手写 impl 的 identity 与 legacy 均取 Room
 * 编译器 legacyIdentityHash 的真实算法值——各表 CREATE 按表名排序、
 * 索引 legacy 串（"CREATE  INDEX `名`ON `表` (`列`)"，实体声明序、
 * 双空格且 ON 前无空格，编译器 createQuery 的历史格式）、视图串，
 * 三段以 "?\_(?)_/?" 拼接后 MD5。v4 及以前手写的是
 * MD5(CREATE 按声明序直接拼接)，与编译器口径不一致（表未排序、
 * 无分隔符、索引未入 hash）：手动包之间自洽，但将来跑 Gradle/KSP
 * 重生成 impl 后 identity 变新算法、legacy 变编译器值，旧库已存
 * hash 两者皆不匹配，checkIdentity 抛 "Room cannot verify the
 * data integrity" 启动即崩。故 v5 只纠正 hash 不动 schema，靠
 * MIGRATION_4_5 触发 Room updateIdentity 重写已存 hash；纠正后
 * KSP 重生成的 legacy 与已存值一致，旧库可通过校验不清数据。
 * 改实体/表结构时必须同步：① 本文件实体与 Migration 的
 * CREATE 语句 ② generated 与 room-impl 两处 *_Impl（createAllTables/
 * onValidateSchema 期望集含索引/InvalidationTracker/identity hash
 * 按上算法重算）③ version+1 并新增 Migration（永不 destructive
 * fallback，用户数据不丢；降级无路径时 Room 抛错但数据不丢，
 * 装回新版即可恢复，不注册降级 Migration——降级时运行的是旧版
 * 代码，本版注册的降级路径永远执行不到）。
 * CREATE 语句格式须与 KSP 生成一致（反引号、列序=构造参数序、
 * 列定义 ", " 拼接、PRIMARY KEY(`列`)），否则 legacy hash 与
 * 未来 KSP 生成不一致。索引名须为默认 index_<表>_<列...>，
 * @Index 不写 orders（编译器 legacy 串不带 ASC，校验期望集
 * 由 writer 补 ASC）。
 */

@Entity(tableName = "history", indices = [
    Index(value = ["updatedAt"]),
    Index(value = ["sourceId", "itemId"]),
])
data class HistoryEntity(
    @PrimaryKey val key: String, // sourceId:itemId:episodeId
    val sourceId: String,
    val itemId: String,
    val title: String,
    val coverUrl: String?,
    val episodeName: String,
    val streamUrl: String,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Dao
interface HistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: HistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<HistoryEntity>)

    @Query("SELECT * FROM history ORDER BY updatedAt DESC LIMIT 100")
    fun observeAll(): Flow<List<HistoryEntity>>

    /** 备份导出用全量（上限 1000，与首页直查口径一致）。 */
    @Query("SELECT * FROM history ORDER BY updatedAt DESC LIMIT 1000")
    suspend fun getAll(): List<HistoryEntity>

    @Query("SELECT * FROM history WHERE `key` = :key")
    suspend fun get(key: String): HistoryEntity?

    /** 单条目历史（详情已看标记/跨源进度迁移，M 批 #20 DAO 收敛）。 */
    @Query("SELECT * FROM history WHERE sourceId = :sourceId AND itemId = :itemId " +
        "ORDER BY updatedAt DESC")
    suspend fun getByItem(sourceId: String, itemId: String): List<HistoryEntity>

    @Query("DELETE FROM history WHERE `key` = :key")
    suspend fun delete(key: String)

    @Query("DELETE FROM history")
    suspend fun deleteAll()
}

/** 收藏（P1-7 脱离 SharedPreferences）：key=sourceId␟rawId，sortOrder=列表序（新收藏在前）。 */
@Entity(tableName = "favorites", indices = [Index(value = ["sortOrder"])])
data class FavoriteEntity(
    @PrimaryKey val key: String,
    val sourceId: String,
    val rawId: String,
    val title: String,
    val coverUrl: String?,
    val watched: Int = 0,
    val total: Int = 0,
    val latest: Int = 0,
    val adult: Boolean? = null, // 收藏时模式标记，null=旧数据无标记
    val sortOrder: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Dao
interface FavoriteDao {
    @Query("SELECT * FROM favorites ORDER BY sortOrder ASC")
    fun observeAll(): Flow<List<FavoriteEntity>>

    @Query("SELECT * FROM favorites ORDER BY sortOrder ASC")
    suspend fun getAll(): List<FavoriteEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<FavoriteEntity>)

    @Query("DELETE FROM favorites WHERE `key` = :key")
    suspend fun deleteByKey(key: String)

    @Query("DELETE FROM favorites")
    suspend fun deleteAll()
}

/** 搜索历史按模式隔离：mode 0=普通 1=成人，key=mode␟keyword，sortOrder=新→旧。 */
@Entity(tableName = "search_history", indices = [Index(value = ["mode", "sortOrder"])])
data class SearchHistoryEntity(
    @PrimaryKey val key: String,
    val mode: Int,
    val keyword: String,
    val sortOrder: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Dao
interface SearchHistoryDao {
    @Query("SELECT * FROM search_history WHERE mode = :mode ORDER BY sortOrder ASC")
    fun observeByMode(mode: Int): Flow<List<SearchHistoryEntity>>

    @Query("SELECT * FROM search_history WHERE mode = :mode ORDER BY sortOrder ASC")
    suspend fun getByMode(mode: Int): List<SearchHistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<SearchHistoryEntity>)

    @Query("DELETE FROM search_history WHERE mode = :mode")
    suspend fun deleteByMode(mode: Int)

    @Query("DELETE FROM search_history")
    suspend fun deleteAll()
}

/**
 * 站源注册表落库（P1-7）：manifest 快照 + 分组修正/模式标记/自动识别
 * （原 SharedPreferences 三键迁入）+ 健康计数列（P2-25 衰减计数，见 SourceHealth）。
 * groupOverride/adultMark 为 null 表示未修正/未标记。
 */
@Entity(tableName = "sources")
data class SourceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val type: String,
    val baseUrls: String, // JSON 数组字符串
    val enabled: Boolean = true,
    val note: String? = null,
    val groupOverride: Boolean? = null,
    val adultMark: Boolean? = null,
    val autoAdult: Boolean = false,
    val okCount: Int = 0,
    val failCount: Int = 0,
    val lastOkAt: Long = 0,
    val lastFailAt: Long = 0,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Dao
interface SourceDao {
    @Query("SELECT * FROM sources ORDER BY id ASC")
    fun observeAll(): Flow<List<SourceEntity>>

    @Query("SELECT * FROM sources ORDER BY id ASC")
    suspend fun getAll(): List<SourceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<SourceEntity>)

    @Query("DELETE FROM sources WHERE id = :id")
    suspend fun deleteById(id: String)
}

/** 内容增量游标（P1-14）：每源默认列表头部哈希/锚点游标/上次同步。 */
@Entity(tableName = "sync_cursors")
data class SyncCursorEntity(
    @PrimaryKey val sourceId: String,
    val headHash: String,
    val cursor: String? = null, // 头部停止合并的锚点条目 rawId
    val etag: String? = null,
    val itemCount: Int = 0,
    val deletedCount: Int = 0,
    val lastSyncAt: Long = System.currentTimeMillis(),
)

@Dao
interface SyncCursorDao {
    @Query("SELECT * FROM sync_cursors ORDER BY lastSyncAt DESC")
    fun observeAll(): Flow<List<SyncCursorEntity>>

    @Query("SELECT * FROM sync_cursors WHERE sourceId = :sourceId")
    suspend fun get(sourceId: String): SyncCursorEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: SyncCursorEntity)

    @Query("DELETE FROM sync_cursors WHERE sourceId = :sourceId")
    suspend fun delete(sourceId: String)
}

/** 软删除标记（P1-14）：列表头部合并时确认下架的条目，重新出现时清除。 */
@Entity(tableName = "deleted_items", indices = [Index(value = ["sourceId"])])
data class DeletedItemEntity(
    @PrimaryKey val key: String, // sourceId␟rawId
    val sourceId: String,
    val rawId: String,
    val title: String,
    val deletedAt: Long = System.currentTimeMillis(),
    val lastSeenAt: Long = System.currentTimeMillis(),
)

@Dao
interface DeletedItemDao {
    @Query("SELECT * FROM deleted_items WHERE sourceId = :sourceId ORDER BY deletedAt DESC")
    suspend fun getBySource(sourceId: String): List<DeletedItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<DeletedItemEntity>)

    @Query("DELETE FROM deleted_items WHERE `key` = :key")
    suspend fun deleteByKey(key: String)

    @Query("DELETE FROM deleted_items WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)
}


/**
 * 本地全库索引内容表（P2-26）：快照列表/详情、收藏、历史见过的条目
 * 汇到一处供 FTS5 本地搜索（标题/别名/拼音首字母）。派生数据，
 * 可由快照+收藏+历史重建，一键清理只清非收藏/历史行。
 * adult 为已知模式标记（收藏落盘标记），null=未知，搜索 UI 按源
 * 当前分组 fail-closed 过滤，不靠此列单独放行。
 */
@Entity(tableName = "local_items", indices = [Index(value = ["sourceId", "updatedAt"])])
data class LocalItemEntity(
    @PrimaryKey val key: String, // sourceId\u001FrawId
    val sourceId: String,
    val rawId: String,
    val title: String,
    val alias: String = "", // 副标题/简介摘要，别名搜索用
    val pinyin: String = "", // 标题拼音首字母（如 dj 匹配短剧）
    val coverUrl: String? = null,
    val type: String = "VIDEO",
    val origin: String = "snapshot", // snapshot/detail/favorite/history
    val adult: Boolean? = null,
    val fromFavorite: Boolean = false,
    val fromHistory: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Dao
interface LocalItemDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<LocalItemEntity>)

    @Query("SELECT COUNT(*) FROM local_items")
    suspend fun count(): Int

    @Query("DELETE FROM local_items WHERE sourceId = :sourceId")
    suspend fun deleteBySource(sourceId: String)

    @Query("DELETE FROM local_items")
    suspend fun deleteAll()
}

/**
 * 缓存容量记账（P2-27）：每类缓存一行（分片/快照/封面/内存/索引/
 * 配置/数据库），诊断页刷新时扫描回填，一键清理后重记。
 * limitBytes=0 表示无硬上限/未知；note 标注可清理性与口径。
 */
@Entity(tableName = "cache_meta")
data class CacheMetaEntity(
    @PrimaryKey val key: String,
    val category: String,
    val bytes: Long = 0,
    val itemCount: Int = 0,
    val limitBytes: Long = 0,
    val clearable: Boolean = false,
    val note: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Dao
interface CacheMetaDao {
    @Query("SELECT * FROM cache_meta ORDER BY bytes DESC")
    fun observeAll(): Flow<List<CacheMetaEntity>>

    @Query("SELECT * FROM cache_meta ORDER BY bytes DESC")
    suspend fun getAll(): List<CacheMetaEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<CacheMetaEntity>)

    @Query("DELETE FROM cache_meta")
    suspend fun deleteAll()
}

/** 各表 CREATE 语句（与 KSP 生成格式一致，Migration 与手写 impl 共用口径）。 */
internal object SchemaSql {
    const val CREATE_HISTORY =
        "CREATE TABLE IF NOT EXISTS `history` (`key` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `itemId` TEXT NOT NULL, `title` TEXT NOT NULL, `coverUrl` TEXT, `episodeName` TEXT NOT NULL, `streamUrl` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))"
    const val CREATE_FAVORITES =
        "CREATE TABLE IF NOT EXISTS `favorites` (`key` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `rawId` TEXT NOT NULL, `title` TEXT NOT NULL, `coverUrl` TEXT, `watched` INTEGER NOT NULL, `total` INTEGER NOT NULL, `latest` INTEGER NOT NULL, `adult` INTEGER, `sortOrder` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))"
    const val CREATE_SEARCH_HISTORY =
        "CREATE TABLE IF NOT EXISTS `search_history` (`key` TEXT NOT NULL, `mode` INTEGER NOT NULL, `keyword` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))"
    const val CREATE_SOURCES =
        "CREATE TABLE IF NOT EXISTS `sources` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `baseUrls` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `note` TEXT, `groupOverride` INTEGER, `adultMark` INTEGER, `autoAdult` INTEGER NOT NULL, `okCount` INTEGER NOT NULL, `failCount` INTEGER NOT NULL, `lastOkAt` INTEGER NOT NULL, `lastFailAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
    const val CREATE_SYNC_CURSORS =
        "CREATE TABLE IF NOT EXISTS `sync_cursors` (`sourceId` TEXT NOT NULL, `headHash` TEXT NOT NULL, `cursor` TEXT, `etag` TEXT, `itemCount` INTEGER NOT NULL, `deletedCount` INTEGER NOT NULL, `lastSyncAt` INTEGER NOT NULL, PRIMARY KEY(`sourceId`))"
    const val CREATE_DELETED_ITEMS =
        "CREATE TABLE IF NOT EXISTS `deleted_items` (`key` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `rawId` TEXT NOT NULL, `title` TEXT NOT NULL, `deletedAt` INTEGER NOT NULL, `lastSeenAt` INTEGER NOT NULL, PRIMARY KEY(`key`))"
    const val CREATE_LOCAL_ITEMS =
        "CREATE TABLE IF NOT EXISTS `local_items` (`key` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `rawId` TEXT NOT NULL, `title` TEXT NOT NULL, `alias` TEXT NOT NULL, `pinyin` TEXT NOT NULL, `coverUrl` TEXT, `type` TEXT NOT NULL, `origin` TEXT NOT NULL, `adult` INTEGER, `fromFavorite` INTEGER NOT NULL, `fromHistory` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))"
    const val CREATE_CACHE_META =
        "CREATE TABLE IF NOT EXISTS `cache_meta` (`key` TEXT NOT NULL, `category` TEXT NOT NULL, `bytes` INTEGER NOT NULL, `itemCount` INTEGER NOT NULL, `limitBytes` INTEGER NOT NULL, `clearable` INTEGER NOT NULL, `note` TEXT, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))"
    /**
     * 二级索引（M 批 #20，v4）：只建索引不动表结构。实体已声明
     * @Index（默认名 index_<表>_<列> 与下方 CREATE INDEX 一致），
     * 手写 impl 的 onValidateSchema 期望集同步含这 6 个索引。
     * 教训（v4.5/v4.6 启动闪退）：Room 校验不忽略手写索引——
     * TableInfo.read 收 origin='c' 索引、equals 直比 indices 集
     * （unique/columns/orders 全比），期望集为空时 v3->v4 迁移
     * 校验必失败抛 "Migration didn't properly handle"，且事务
     * 回滚使每次启动重演。索引同时进编译器 legacyIdentityHash
     * （见文件头注 v5 纠正），加/删索引必须升版并重算 hash。
     * 已装 v4.5/v4.6 的库（迁移回滚仍 v3）升级后可正常迁移。
     */
    val INDEXES: List<String> = listOf(
        "CREATE INDEX IF NOT EXISTS `index_history_updatedAt` ON `history` (`updatedAt`)",
        "CREATE INDEX IF NOT EXISTS `index_history_sourceId_itemId` ON `history` (`sourceId`, `itemId`)",
        "CREATE INDEX IF NOT EXISTS `index_search_history_mode_sortOrder` ON `search_history` (`mode`, `sortOrder`)",
        "CREATE INDEX IF NOT EXISTS `index_deleted_items_sourceId` ON `deleted_items` (`sourceId`)",
        "CREATE INDEX IF NOT EXISTS `index_local_items_sourceId_updatedAt` ON `local_items` (`sourceId`, `updatedAt`)",
        "CREATE INDEX IF NOT EXISTS `index_favorites_sortOrder` ON `favorites` (`sortOrder`)",
    )

    // FTS5 虚拟表（非实体，不进 identity hash，见文件头注）。
    // unicode61 + 入库时 CJK 逐字加空格（LocalSearchText.spacedForFts），
    // 查询用短语匹配实现中文子串搜索，不依赖 trigram（旧 SQLite 无）。
    const val CREATE_LOCAL_ITEMS_FTS5 =
        "CREATE VIRTUAL TABLE IF NOT EXISTS `local_items_fts` USING fts5(`title`, `alias`, `pinyin`, tokenize='unicode61 remove_diacritics 2')"
    const val CREATE_LOCAL_ITEMS_FTS4 =
        "CREATE VIRTUAL TABLE IF NOT EXISTS `local_items_fts` USING fts4(`title`, `alias`, `pinyin`, tokenize=unicode61)"

    /** 建 FTS 表：FTS5 优先，设备 SQLite 无 fts5 模块降 FTS4，再无则放弃（搜索走 LIKE）。 */
    fun createFts(db: SupportSQLiteDatabase) {
        runCatching { db.execSQL(CREATE_LOCAL_ITEMS_FTS5) }
            .recoverCatching { db.execSQL(CREATE_LOCAL_ITEMS_FTS4) }
    }
}

@Database(
    entities = [
        HistoryEntity::class, FavoriteEntity::class, SearchHistoryEntity::class,
        SourceEntity::class, SyncCursorEntity::class, DeletedItemEntity::class,
        LocalItemEntity::class, CacheMetaEntity::class,
    ],
    version = 5, exportSchema = true, // schema 导出入仓（M 批 #20），KSP 首跑生成 app/schemas/
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao
    abstract fun favoriteDao(): FavoriteDao
    abstract fun searchHistoryDao(): SearchHistoryDao
    abstract fun sourceDao(): SourceDao
    abstract fun syncCursorDao(): SyncCursorDao
    abstract fun deletedItemDao(): DeletedItemDao
    abstract fun localItemDao(): LocalItemDao
    abstract fun cacheMetaDao(): CacheMetaDao

    companion object {
        /** v1->v2：只加表不动 history，用户数据永不删（无 destructive fallback）。 */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(SchemaSql.CREATE_FAVORITES)
                db.execSQL(SchemaSql.CREATE_SEARCH_HISTORY)
                db.execSQL(SchemaSql.CREATE_SOURCES)
                db.execSQL(SchemaSql.CREATE_SYNC_CURSORS)
                db.execSQL(SchemaSql.CREATE_DELETED_ITEMS)
            }
        }

        /**
         * v2->v3（P2-26/27）：只加表（local_items/cache_meta/FTS），
         * 不动既有六表；收藏/历史回填进本地索引（拼音/FTS 行由
         * LocalSearchStore.ensureIndexed 首次本地搜索时补齐，
         * Migration 内不做逐字分词与拼音计算）。
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(SchemaSql.CREATE_LOCAL_ITEMS)
                db.execSQL(SchemaSql.CREATE_CACHE_META)
                SchemaSql.createFts(db)
                db.execSQL(
                    "INSERT OR IGNORE INTO `local_items` (`key`,`sourceId`,`rawId`," +
                        "`title`,`alias`,`pinyin`,`coverUrl`,`type`,`origin`,`adult`," +
                        "`fromFavorite`,`fromHistory`,`updatedAt`) " +
                        "SELECT `sourceId` || char(31) || `rawId`, `sourceId`, `rawId`, " +
                        "`title`, '', '', `coverUrl`, 'VIDEO', 'favorite', `adult`, " +
                        "1, 0, `updatedAt` FROM `favorites`")
                db.execSQL(
                    "INSERT OR IGNORE INTO `local_items` (`key`,`sourceId`,`rawId`," +
                        "`title`,`alias`,`pinyin`,`coverUrl`,`type`,`origin`,`adult`," +
                        "`fromFavorite`,`fromHistory`,`updatedAt`) " +
                        "SELECT `sourceId` || char(31) || `itemId`, `sourceId`, `itemId`, " +
                        "`title`, '', '', `coverUrl`, 'VIDEO', 'history', NULL, " +
                        "0, 1, `updatedAt` FROM `history` ORDER BY `updatedAt` DESC")
                // 收藏与历史同条目：补历史标记（上一步 IGNORE 跳过的行）
                db.execSQL(
                    "UPDATE `local_items` SET `fromHistory`=1 WHERE `key` IN " +
                        "(SELECT `sourceId` || char(31) || `itemId` FROM `history`)")
            }
        }

        /** v3->v4（M 批 #20）：只加二级索引，不动表/数据。 */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                SchemaSql.INDEXES.forEach { db.execSQL(it) }
            }
        }

        /**
         * v4->v5：schema 不变，只纠正 identity hash 口径（见文件头注）。
         * 迁移本身仅补建索引/FTS（IF NOT EXISTS 自愈，正常 v4 库
         * 均为 no-op）；已存旧 hash 由 Room 在迁移校验通过后
         * updateIdentity 重写为编译器 legacy 值。v1-v3 库经链式
         * 迁移到 v5 同样重写。不动任何用户数据。
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                SchemaSql.INDEXES.forEach { db.execSQL(it) }
                SchemaSql.createFts(db)
            }
        }

        /** 全部 Migration 注册表：以后升版在此追加，builder 统一引用。 */
        val ALL_MIGRATIONS: Array<Migration> =
            arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)

        @Volatile private var instance: AppDatabase? = null
        fun get(context: Context): AppDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, AppDatabase::class.java, "yueying.db"
            ).addMigrations(*ALL_MIGRATIONS).build().also { instance = it }
        }
    }
}
