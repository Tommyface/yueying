package com.yueying.player.data.db

// 手写同步的 Room 生成代码（手动流水线不跑 KSP，见 AppDatabase.kt 头注）。
// 改实体时同步改这里与 room-impl/ 副本；跑 Gradle/KSP 后由编译器重生成覆盖。

import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.room.RoomOpenHelper
import androidx.room.migration.AutoMigrationSpec
import androidx.room.migration.Migration
import androidx.room.util.TableInfo
import androidx.room.util.TableInfo.Companion.read
import androidx.room.util.dropFtsSyncTriggers
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.util.ArrayList
import java.util.HashMap
import java.util.HashSet

@Suppress("UNCHECKED_CAST", "DEPRECATION", "REDUNDANT_PROJECTION")
public class AppDatabase_Impl : AppDatabase() {
  private val _historyDao: Lazy<HistoryDao> = lazy { HistoryDao_Impl(this) }
  private val _favoriteDao: Lazy<FavoriteDao> = lazy { FavoriteDao_Impl(this) }
  private val _searchHistoryDao: Lazy<SearchHistoryDao> = lazy { SearchHistoryDao_Impl(this) }
  private val _sourceDao: Lazy<SourceDao> = lazy { SourceDao_Impl(this) }
  private val _syncCursorDao: Lazy<SyncCursorDao> = lazy { SyncCursorDao_Impl(this) }
  private val _deletedItemDao: Lazy<DeletedItemDao> = lazy { DeletedItemDao_Impl(this) }
  private val _localItemDao: Lazy<LocalItemDao> = lazy { LocalItemDao_Impl(this) }
  private val _cacheMetaDao: Lazy<CacheMetaDao> = lazy { CacheMetaDao_Impl(this) }

  protected override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper {
    // identityHash=legacyIdentityHash=编译器 legacyIdentityHash 算法值（v5 纠正，见 AppDatabase.kt 头注）
    val _openCallback: SupportSQLiteOpenHelper.Callback = RoomOpenHelper(config, object :
        RoomOpenHelper.Delegate(5) {
      public override fun createAllTables(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `history` (`key` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `itemId` TEXT NOT NULL, `title` TEXT NOT NULL, `coverUrl` TEXT, `episodeName` TEXT NOT NULL, `streamUrl` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, `durationMs` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `favorites` (`key` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `rawId` TEXT NOT NULL, `title` TEXT NOT NULL, `coverUrl` TEXT, `watched` INTEGER NOT NULL, `total` INTEGER NOT NULL, `latest` INTEGER NOT NULL, `adult` INTEGER, `sortOrder` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `search_history` (`key` TEXT NOT NULL, `mode` INTEGER NOT NULL, `keyword` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `sources` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `type` TEXT NOT NULL, `baseUrls` TEXT NOT NULL, `enabled` INTEGER NOT NULL, `note` TEXT, `groupOverride` INTEGER, `adultMark` INTEGER, `autoAdult` INTEGER NOT NULL, `okCount` INTEGER NOT NULL, `failCount` INTEGER NOT NULL, `lastOkAt` INTEGER NOT NULL, `lastFailAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `sync_cursors` (`sourceId` TEXT NOT NULL, `headHash` TEXT NOT NULL, `cursor` TEXT, `etag` TEXT, `itemCount` INTEGER NOT NULL, `deletedCount` INTEGER NOT NULL, `lastSyncAt` INTEGER NOT NULL, PRIMARY KEY(`sourceId`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `deleted_items` (`key` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `rawId` TEXT NOT NULL, `title` TEXT NOT NULL, `deletedAt` INTEGER NOT NULL, `lastSeenAt` INTEGER NOT NULL, PRIMARY KEY(`key`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `local_items` (`key` TEXT NOT NULL, `sourceId` TEXT NOT NULL, `rawId` TEXT NOT NULL, `title` TEXT NOT NULL, `alias` TEXT NOT NULL, `pinyin` TEXT NOT NULL, `coverUrl` TEXT, `type` TEXT NOT NULL, `origin` TEXT NOT NULL, `adult` INTEGER, `fromFavorite` INTEGER NOT NULL, `fromHistory` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))")
        db.execSQL("CREATE TABLE IF NOT EXISTS `cache_meta` (`key` TEXT NOT NULL, `category` TEXT NOT NULL, `bytes` INTEGER NOT NULL, `itemCount` INTEGER NOT NULL, `limitBytes` INTEGER NOT NULL, `clearable` INTEGER NOT NULL, `note` TEXT, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`key`))")
        // FTS5 虚拟表（非实体，P2-26）：无 fts5 模块降 FTS4，再无则放弃走 LIKE，永不挡开库
        try {
          db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `local_items_fts` USING fts5(`title`, `alias`, `pinyin`, tokenize='unicode61 remove_diacritics 2')")
        } catch (e: Exception) {
          try {
            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `local_items_fts` USING fts4(`title`, `alias`, `pinyin`, tokenize=unicode61)")
          } catch (e2: Exception) {
          }
        }
        // 二级索引（M 批 #20 v4）：实体 @Index，期望集与 legacy hash 均含之，见 AppDatabase 头注
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_history_updatedAt` ON `history` (`updatedAt`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_history_sourceId_itemId` ON `history` (`sourceId`, `itemId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_search_history_mode_sortOrder` ON `search_history` (`mode`, `sortOrder`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_deleted_items_sourceId` ON `deleted_items` (`sourceId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_local_items_sourceId_updatedAt` ON `local_items` (`sourceId`, `updatedAt`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_favorites_sortOrder` ON `favorites` (`sortOrder`)")
        db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
        db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'a71d6c85f4b837f944c66f7d8aa047b1')")
      }

      public override fun dropAllTables(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS `history`")
        db.execSQL("DROP TABLE IF EXISTS `favorites`")
        db.execSQL("DROP TABLE IF EXISTS `search_history`")
        db.execSQL("DROP TABLE IF EXISTS `sources`")
        db.execSQL("DROP TABLE IF EXISTS `sync_cursors`")
        db.execSQL("DROP TABLE IF EXISTS `deleted_items`")
        db.execSQL("DROP TABLE IF EXISTS `local_items`")
        db.execSQL("DROP TABLE IF EXISTS `cache_meta`")
        db.execSQL("DROP TABLE IF EXISTS `local_items_fts`")
        val _callbacks = mCallbacks
        if (_callbacks != null) {
          for (_callback in _callbacks) {
            _callback.onDestructiveMigration(db)
          }
        }
      }

      public override fun onCreate(db: SupportSQLiteDatabase) {
        val _callbacks = mCallbacks
        if (_callbacks != null) {
          for (_callback in _callbacks) {
            _callback.onCreate(db)
          }
        }
      }

      public override fun onOpen(db: SupportSQLiteDatabase) {
        mDatabase = db
        internalInitInvalidationTracker(db)
        val _callbacks = mCallbacks
        if (_callbacks != null) {
          for (_callback in _callbacks) {
            _callback.onOpen(db)
          }
        }
      }

      public override fun onPreMigrate(db: SupportSQLiteDatabase) {
        dropFtsSyncTriggers(db)
      }

      public override fun onPostMigrate(db: SupportSQLiteDatabase) {
      }

      public override fun onValidateSchema(db: SupportSQLiteDatabase):
          RoomOpenHelper.ValidationResult {
        val _columnsHistory: HashMap<String, TableInfo.Column> = HashMap(10)
        _columnsHistory.put("key", TableInfo.Column("key", "TEXT", true, 1, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsHistory.put("sourceId", TableInfo.Column("sourceId", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsHistory.put("itemId", TableInfo.Column("itemId", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsHistory.put("title", TableInfo.Column("title", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsHistory.put("coverUrl", TableInfo.Column("coverUrl", "TEXT", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsHistory.put("episodeName", TableInfo.Column("episodeName", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsHistory.put("streamUrl", TableInfo.Column("streamUrl", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsHistory.put("positionMs", TableInfo.Column("positionMs", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsHistory.put("durationMs", TableInfo.Column("durationMs", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsHistory.put("updatedAt", TableInfo.Column("updatedAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        val _indicesHistory: HashSet<TableInfo.Index> = HashSet(2)
        _indicesHistory.add(TableInfo.Index("index_history_updatedAt", false, listOf("updatedAt"), listOf("ASC")))
        _indicesHistory.add(TableInfo.Index("index_history_sourceId_itemId", false, listOf("sourceId", "itemId"), listOf("ASC", "ASC")))
        val _infoHistory = TableInfo("history", _columnsHistory, HashSet<TableInfo.ForeignKey>(0), _indicesHistory)
        val _existingHistory: TableInfo = read(db, "history")
        if (!_infoHistory.equals(_existingHistory)) {
          return RoomOpenHelper.ValidationResult(false, "history(HistoryEntity). Expected: " + _infoHistory + " Found: " + _existingHistory)
        }
        val _columnsFavorites: HashMap<String, TableInfo.Column> = HashMap(11)
        _columnsFavorites.put("key", TableInfo.Column("key", "TEXT", true, 1, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("sourceId", TableInfo.Column("sourceId", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("rawId", TableInfo.Column("rawId", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("title", TableInfo.Column("title", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("coverUrl", TableInfo.Column("coverUrl", "TEXT", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("watched", TableInfo.Column("watched", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("total", TableInfo.Column("total", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("latest", TableInfo.Column("latest", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("adult", TableInfo.Column("adult", "INTEGER", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("sortOrder", TableInfo.Column("sortOrder", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsFavorites.put("updatedAt", TableInfo.Column("updatedAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        val _indicesFavorites: HashSet<TableInfo.Index> = HashSet(1)
        _indicesFavorites.add(TableInfo.Index("index_favorites_sortOrder", false, listOf("sortOrder"), listOf("ASC")))
        val _infoFavorites = TableInfo("favorites", _columnsFavorites, HashSet<TableInfo.ForeignKey>(0), _indicesFavorites)
        val _existingFavorites: TableInfo = read(db, "favorites")
        if (!_infoFavorites.equals(_existingFavorites)) {
          return RoomOpenHelper.ValidationResult(false, "favorites(FavoriteEntity). Expected: " + _infoFavorites + " Found: " + _existingFavorites)
        }
        val _columnsSearchHistory: HashMap<String, TableInfo.Column> = HashMap(5)
        _columnsSearchHistory.put("key", TableInfo.Column("key", "TEXT", true, 1, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSearchHistory.put("mode", TableInfo.Column("mode", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSearchHistory.put("keyword", TableInfo.Column("keyword", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSearchHistory.put("sortOrder", TableInfo.Column("sortOrder", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSearchHistory.put("updatedAt", TableInfo.Column("updatedAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        val _indicesSearchHistory: HashSet<TableInfo.Index> = HashSet(1)
        _indicesSearchHistory.add(TableInfo.Index("index_search_history_mode_sortOrder", false, listOf("mode", "sortOrder"), listOf("ASC", "ASC")))
        val _infoSearchHistory = TableInfo("search_history", _columnsSearchHistory, HashSet<TableInfo.ForeignKey>(0), _indicesSearchHistory)
        val _existingSearchHistory: TableInfo = read(db, "search_history")
        if (!_infoSearchHistory.equals(_existingSearchHistory)) {
          return RoomOpenHelper.ValidationResult(false, "search_history(SearchHistoryEntity). Expected: " + _infoSearchHistory + " Found: " + _existingSearchHistory)
        }
        val _columnsSources: HashMap<String, TableInfo.Column> = HashMap(14)
        _columnsSources.put("id", TableInfo.Column("id", "TEXT", true, 1, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("name", TableInfo.Column("name", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("type", TableInfo.Column("type", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("baseUrls", TableInfo.Column("baseUrls", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("enabled", TableInfo.Column("enabled", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("note", TableInfo.Column("note", "TEXT", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("groupOverride", TableInfo.Column("groupOverride", "INTEGER", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("adultMark", TableInfo.Column("adultMark", "INTEGER", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("autoAdult", TableInfo.Column("autoAdult", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("okCount", TableInfo.Column("okCount", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("failCount", TableInfo.Column("failCount", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("lastOkAt", TableInfo.Column("lastOkAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("lastFailAt", TableInfo.Column("lastFailAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSources.put("updatedAt", TableInfo.Column("updatedAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        val _infoSources = TableInfo("sources", _columnsSources, HashSet<TableInfo.ForeignKey>(0), HashSet<TableInfo.Index>(0))
        val _existingSources: TableInfo = read(db, "sources")
        if (!_infoSources.equals(_existingSources)) {
          return RoomOpenHelper.ValidationResult(false, "sources(SourceEntity). Expected: " + _infoSources + " Found: " + _existingSources)
        }
        val _columnsSyncCursors: HashMap<String, TableInfo.Column> = HashMap(7)
        _columnsSyncCursors.put("sourceId", TableInfo.Column("sourceId", "TEXT", true, 1, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSyncCursors.put("headHash", TableInfo.Column("headHash", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSyncCursors.put("cursor", TableInfo.Column("cursor", "TEXT", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSyncCursors.put("etag", TableInfo.Column("etag", "TEXT", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSyncCursors.put("itemCount", TableInfo.Column("itemCount", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSyncCursors.put("deletedCount", TableInfo.Column("deletedCount", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsSyncCursors.put("lastSyncAt", TableInfo.Column("lastSyncAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        val _infoSyncCursors = TableInfo("sync_cursors", _columnsSyncCursors, HashSet<TableInfo.ForeignKey>(0), HashSet<TableInfo.Index>(0))
        val _existingSyncCursors: TableInfo = read(db, "sync_cursors")
        if (!_infoSyncCursors.equals(_existingSyncCursors)) {
          return RoomOpenHelper.ValidationResult(false, "sync_cursors(SyncCursorEntity). Expected: " + _infoSyncCursors + " Found: " + _existingSyncCursors)
        }
        val _columnsDeletedItems: HashMap<String, TableInfo.Column> = HashMap(6)
        _columnsDeletedItems.put("key", TableInfo.Column("key", "TEXT", true, 1, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsDeletedItems.put("sourceId", TableInfo.Column("sourceId", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsDeletedItems.put("rawId", TableInfo.Column("rawId", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsDeletedItems.put("title", TableInfo.Column("title", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsDeletedItems.put("deletedAt", TableInfo.Column("deletedAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsDeletedItems.put("lastSeenAt", TableInfo.Column("lastSeenAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        val _indicesDeletedItems: HashSet<TableInfo.Index> = HashSet(1)
        _indicesDeletedItems.add(TableInfo.Index("index_deleted_items_sourceId", false, listOf("sourceId"), listOf("ASC")))
        val _infoDeletedItems = TableInfo("deleted_items", _columnsDeletedItems, HashSet<TableInfo.ForeignKey>(0), _indicesDeletedItems)
        val _existingDeletedItems: TableInfo = read(db, "deleted_items")
        if (!_infoDeletedItems.equals(_existingDeletedItems)) {
          return RoomOpenHelper.ValidationResult(false, "deleted_items(DeletedItemEntity). Expected: " + _infoDeletedItems + " Found: " + _existingDeletedItems)
        }
        val _columnsLocalItems: HashMap<String, TableInfo.Column> = HashMap(13)
        _columnsLocalItems.put("key", TableInfo.Column("key", "TEXT", true, 1, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("sourceId", TableInfo.Column("sourceId", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("rawId", TableInfo.Column("rawId", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("title", TableInfo.Column("title", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("alias", TableInfo.Column("alias", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("pinyin", TableInfo.Column("pinyin", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("coverUrl", TableInfo.Column("coverUrl", "TEXT", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("type", TableInfo.Column("type", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("origin", TableInfo.Column("origin", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("adult", TableInfo.Column("adult", "INTEGER", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("fromFavorite", TableInfo.Column("fromFavorite", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("fromHistory", TableInfo.Column("fromHistory", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsLocalItems.put("updatedAt", TableInfo.Column("updatedAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        val _indicesLocalItems: HashSet<TableInfo.Index> = HashSet(1)
        _indicesLocalItems.add(TableInfo.Index("index_local_items_sourceId_updatedAt", false, listOf("sourceId", "updatedAt"), listOf("ASC", "ASC")))
        val _infoLocalItems = TableInfo("local_items", _columnsLocalItems, HashSet<TableInfo.ForeignKey>(0), _indicesLocalItems)
        val _existingLocalItems: TableInfo = read(db, "local_items")
        if (!_infoLocalItems.equals(_existingLocalItems)) {
          return RoomOpenHelper.ValidationResult(false, "local_items(LocalItemEntity). Expected: " + _infoLocalItems + " Found: " + _existingLocalItems)
        }
        val _columnsCacheMeta: HashMap<String, TableInfo.Column> = HashMap(8)
        _columnsCacheMeta.put("key", TableInfo.Column("key", "TEXT", true, 1, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsCacheMeta.put("category", TableInfo.Column("category", "TEXT", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsCacheMeta.put("bytes", TableInfo.Column("bytes", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsCacheMeta.put("itemCount", TableInfo.Column("itemCount", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsCacheMeta.put("limitBytes", TableInfo.Column("limitBytes", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsCacheMeta.put("clearable", TableInfo.Column("clearable", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsCacheMeta.put("note", TableInfo.Column("note", "TEXT", false, 0, null, TableInfo.CREATED_FROM_ENTITY))
        _columnsCacheMeta.put("updatedAt", TableInfo.Column("updatedAt", "INTEGER", true, 0, null, TableInfo.CREATED_FROM_ENTITY))
        val _infoCacheMeta = TableInfo("cache_meta", _columnsCacheMeta, HashSet<TableInfo.ForeignKey>(0), HashSet<TableInfo.Index>(0))
        val _existingCacheMeta: TableInfo = read(db, "cache_meta")
        if (!_infoCacheMeta.equals(_existingCacheMeta)) {
          return RoomOpenHelper.ValidationResult(false, "cache_meta(CacheMetaEntity). Expected: " + _infoCacheMeta + " Found: " + _existingCacheMeta)
        }
        return RoomOpenHelper.ValidationResult(true, null)
      }
    }, "a71d6c85f4b837f944c66f7d8aa047b1", "a71d6c85f4b837f944c66f7d8aa047b1")
    val _sqliteConfig: SupportSQLiteOpenHelper.Configuration =
        SupportSQLiteOpenHelper.Configuration.builder(config.context).name(config.name).callback(_openCallback).build()
    val _helper: SupportSQLiteOpenHelper = config.sqliteOpenHelperFactory.create(_sqliteConfig)
    return _helper
  }

  protected override fun createInvalidationTracker(): InvalidationTracker {
    val _shadowTablesMap: HashMap<String, String> = HashMap(0)
    val _viewTables: HashMap<String, Set<String>> = HashMap(0)
    return InvalidationTracker(this, _shadowTablesMap, _viewTables, "history", "favorites", "search_history", "sources", "sync_cursors", "deleted_items", "local_items", "cache_meta")
  }

  public override fun clearAllTables() {
    super.assertNotMainThread()
    val _db: SupportSQLiteDatabase = super.openHelper.writableDatabase
    try {
      super.beginTransaction()
      _db.execSQL("DELETE FROM `history`")
      _db.execSQL("DELETE FROM `favorites`")
      _db.execSQL("DELETE FROM `search_history`")
      _db.execSQL("DELETE FROM `sources`")
      _db.execSQL("DELETE FROM `sync_cursors`")
      _db.execSQL("DELETE FROM `deleted_items`")
      _db.execSQL("DELETE FROM `local_items`")
      _db.execSQL("DELETE FROM `cache_meta`")
      try { _db.execSQL("DELETE FROM `local_items_fts`") } catch (e: Exception) { }
      super.setTransactionSuccessful()
    } finally {
      super.endTransaction()
      _db.query("PRAGMA wal_checkpoint(FULL)").close()
      if (!_db.inTransaction()) {
        _db.execSQL("VACUUM")
      }
    }
  }

  protected override fun getRequiredTypeConverters(): Map<Class<out Any>, List<Class<out Any>>> {
    val _typeConvertersMap: HashMap<Class<out Any>, List<Class<out Any>>> = HashMap()
    _typeConvertersMap.put(HistoryDao::class.java, HistoryDao_Impl.getRequiredConverters())
    _typeConvertersMap.put(FavoriteDao::class.java, FavoriteDao_Impl.getRequiredConverters())
    _typeConvertersMap.put(SearchHistoryDao::class.java, SearchHistoryDao_Impl.getRequiredConverters())
    _typeConvertersMap.put(SourceDao::class.java, SourceDao_Impl.getRequiredConverters())
    _typeConvertersMap.put(SyncCursorDao::class.java, SyncCursorDao_Impl.getRequiredConverters())
    _typeConvertersMap.put(DeletedItemDao::class.java, DeletedItemDao_Impl.getRequiredConverters())
    _typeConvertersMap.put(LocalItemDao::class.java, LocalItemDao_Impl.getRequiredConverters())
    _typeConvertersMap.put(CacheMetaDao::class.java, CacheMetaDao_Impl.getRequiredConverters())
    return _typeConvertersMap
  }

  public override fun getRequiredAutoMigrationSpecs(): Set<Class<out AutoMigrationSpec>> {
    return HashSet()
  }

  public override fun getAutoMigrations(autoMigrationSpecs: Map<Class<out AutoMigrationSpec>, AutoMigrationSpec>):
      List<Migration> {
    return ArrayList()
  }

  public override fun historyDao(): HistoryDao = _historyDao.value
  public override fun favoriteDao(): FavoriteDao = _favoriteDao.value
  public override fun searchHistoryDao(): SearchHistoryDao = _searchHistoryDao.value
  public override fun sourceDao(): SourceDao = _sourceDao.value
  public override fun syncCursorDao(): SyncCursorDao = _syncCursorDao.value
  public override fun deletedItemDao(): DeletedItemDao = _deletedItemDao.value
  public override fun localItemDao(): LocalItemDao = _localItemDao.value
  public override fun cacheMetaDao(): CacheMetaDao = _cacheMetaDao.value
}
