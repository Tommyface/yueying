package com.yueying.player.data.catalog

import com.yueying.player.data.db.LocalSearchText

/**
 * 目录库 schema 与查询 SQL 构造（纯函数，可离线单测）。
 *
 * 隔离下沉查询层：可见源集合进 WHERE、adultHint 按模式匹配、
 * dirty 源（代次失效）整源排除，LIMIT 永远在过滤之后。
 * 现有本地搜索是先 LIMIT 再 UI 过滤，成人命中会挤占普通模式
 * 名额并泄漏计数；目录库不重蹈。
 */
object CatalogSql {

    const val DB_NAME = "catalog.db"
    const val DB_VERSION = 1

    // source_items 不用 WITHOUT ROWID：FTS 虚拟表靠 rowid 与内容表对齐，
    // upsert 原地 UPDATE 保 rowid（INSERT OR REPLACE 会换 rowid 孤儿化 FTS 行）。
    val CREATE_TABLES: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS source_items (
            sourceId TEXT NOT NULL,
            rawId TEXT NOT NULL,
            title TEXT NOT NULL,
            coverUrl TEXT,
            type TEXT NOT NULL DEFAULT 'VIDEO',
            subtitle TEXT,
            updatedAt INTEGER,
            year INTEGER,
            area TEXT,
            categoryName TEXT,
            epCount INTEGER,
            remarks TEXT,
            adultHint INTEGER,
            pinyin TEXT NOT NULL DEFAULT '',
            hash TEXT NOT NULL DEFAULT '',
            firstSeen INTEGER NOT NULL,
            lastSeen INTEGER NOT NULL,
            lastRunId TEXT,
            PRIMARY KEY (sourceId, rawId)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS category_members (
            sourceId TEXT NOT NULL,
            categoryId TEXT NOT NULL,
            rawId TEXT NOT NULL,
            position INTEGER NOT NULL,
            lastRunId TEXT,
            updatedAt INTEGER NOT NULL,
            PRIMARY KEY (sourceId, categoryId, rawId)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS categories (
            sourceId TEXT NOT NULL,
            categoryId TEXT NOT NULL,
            name TEXT NOT NULL,
            position INTEGER NOT NULL,
            adultHint INTEGER,
            updatedAt INTEGER NOT NULL,
            PRIMARY KEY (sourceId, categoryId)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS sync_state (
            sourceId TEXT NOT NULL,
            categoryId TEXT NOT NULL,
            status TEXT NOT NULL DEFAULT 'IDLE',
            nextPage INTEGER NOT NULL DEFAULT 1,
            nextCursor TEXT,
            pageHash TEXT,
            itemsSeen INTEGER NOT NULL DEFAULT 0,
            lastSyncAt INTEGER NOT NULL DEFAULT 0,
            lastCompleteAt INTEGER NOT NULL DEFAULT 0,
            runId TEXT,
            generation INTEGER NOT NULL DEFAULT 0,
            attempts INTEGER NOT NULL DEFAULT 0,
            error TEXT,
            errorKind TEXT,
            PRIMARY KEY (sourceId, categoryId)
        )
        """.trimIndent(),
        // 源级代次与脏标记：规则包/域名/订阅/分组修正变更时 markDirty，
        // 该源本地行整体隔离（查询层排除）直至重同步成功 clearDirty。
        """
        CREATE TABLE IF NOT EXISTS source_state (
            sourceId TEXT PRIMARY KEY,
            generation INTEGER NOT NULL DEFAULT 0,
            dirty INTEGER NOT NULL DEFAULT 0,
            updatedAt INTEGER NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_items_source_seen " +
            "ON source_items (sourceId, lastSeen DESC)",
        "CREATE INDEX IF NOT EXISTS idx_items_last_seen " +
            "ON source_items (lastSeen)",
        "CREATE INDEX IF NOT EXISTS idx_members_order " +
            "ON category_members (sourceId, categoryId, position)",
        "CREATE INDEX IF NOT EXISTS idx_members_run " +
            "ON category_members (sourceId, categoryId, lastRunId)",
        // works 派生分组（阶段3）：按模式作用域 adultScope 分表行，
        // 成人/普通绝不跨模式合并；整表可重建，源行永不删改。
        """
        CREATE TABLE IF NOT EXISTS works (
            workId TEXT NOT NULL,
            adultScope INTEGER NOT NULL,
            normKey TEXT NOT NULL,
            title TEXT NOT NULL,
            memberCount INTEGER NOT NULL,
            sourceCount INTEGER NOT NULL,
            updatedAt INTEGER NOT NULL,
            PRIMARY KEY (adultScope, workId)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS work_members (
            adultScope INTEGER NOT NULL,
            workId TEXT NOT NULL,
            sourceId TEXT NOT NULL,
            rawId TEXT NOT NULL,
            PRIMARY KEY (adultScope, workId, sourceId, rawId)
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_work_members_ref " +
            "ON work_members (adultScope, sourceId, rawId)",
        "CREATE INDEX IF NOT EXISTS idx_works_norm " +
            "ON works (adultScope, normKey)",
    )

    const val CREATE_FTS5 =
        "CREATE VIRTUAL TABLE IF NOT EXISTS catalog_fts USING fts5(" +
            "title, subtitle, pinyin, tokenize='unicode61 remove_diacritics 2')"
    const val CREATE_FTS4 =
        "CREATE VIRTUAL TABLE IF NOT EXISTS catalog_fts USING fts4(" +
            "title, subtitle, pinyin, tokenize=unicode61)"

    val DROP_TABLES: List<String> = listOf(
        "DROP TABLE IF EXISTS work_members",
        "DROP TABLE IF EXISTS works",
        "DROP TABLE IF EXISTS catalog_fts",
        "DROP TABLE IF EXISTS category_members",
        "DROP TABLE IF EXISTS categories",
        "DROP TABLE IF EXISTS sync_state",
        "DROP TABLE IF EXISTS source_state",
        "DROP TABLE IF EXISTS source_items",
    )

    /** source_items 全列（查询回填 CatalogItem 用，顺序与 readItem 对齐）。 */
    const val ITEM_COLUMNS =
        "i.sourceId,i.rawId,i.title,i.coverUrl,i.type,i.subtitle,i.updatedAt," +
            "i.year,i.area,i.categoryName,i.epCount,i.remarks,i.adultHint," +
            "i.pinyin,i.hash,i.firstSeen,i.lastSeen,i.lastRunId"

    /**
     * adultHint 模式匹配子句（别名 i）。
     * 普通模式：显式成人（1）排除，未知（NULL，属可见普通源）放行；
     * 成人模式：显式普通（0）排除，未知（属可见成人源）放行。
     * 源级可见性由调用方 visibleSourceIds 决定，本子句只管混合源条目级。
     */
    fun adultHintClause(adultMode: Boolean): String =
        if (adultMode) "COALESCE(i.adultHint, 1) = 1"
        else "COALESCE(i.adultHint, 0) = 0"

    /** dirty 源排除子句（别名 i）：代次失效的源整源不进结果。 */
    const val NOT_DIRTY_CLAUSE =
        "NOT EXISTS (SELECT 1 FROM source_state ss " +
            "WHERE ss.sourceId = i.sourceId AND ss.dirty = 1)"

    fun placeholders(count: Int): String =
        List(count) { "?" }.joinToString(",")

    data class BuiltQuery(val sql: String, val args: List<Any?>)

    /**
     * 本地搜索 SQL：可见集 + adultHint + dirty 全部进 WHERE，LIMIT 最后。
     * ftsMode：5=FTS5（bm25 排序）、4=FTS4、0=LIKE 降级；
     * MATCH 表达式构造失败（纯标点关键词）自动走 LIKE。
     * 调用方保证 visibleSourceIds 非空且单批不超过变量上限（分批在 Store）。
     */
    fun searchQuery(
        keyword: String,
        visibleSourceIds: Collection<String>,
        adultMode: Boolean,
        limit: Int,
        ftsMode: Int,
    ): BuiltQuery {
        val ids = visibleSourceIds.toList()
        val isolation = "i.sourceId IN (${placeholders(ids.size)}) AND " +
            "${adultHintClause(adultMode)} AND $NOT_DIRTY_CLAUSE"
        val match = if (ftsMode > 0) LocalSearchText.buildMatchQuery(keyword) else null
        return if (match != null) {
            val order = if (ftsMode == 5) {
                "bm25(catalog_fts), i.lastSeen DESC"
            } else {
                "i.lastSeen DESC"
            }
            BuiltQuery(
                sql = "SELECT $ITEM_COLUMNS FROM catalog_fts f " +
                    "JOIN source_items i ON i.rowid = f.rowid " +
                    "WHERE catalog_fts MATCH ? AND $isolation " +
                    "ORDER BY $order LIMIT ?",
                args = listOf<Any?>(match) + ids + limit,
            )
        } else {
            val like = "%" + LocalSearchText.escapeLike(keyword.trim().lowercase()) + "%"
            BuiltQuery(
                sql = "SELECT $ITEM_COLUMNS FROM source_items i " +
                    "WHERE (LOWER(i.title) LIKE ? ESCAPE '\\' OR " +
                    "LOWER(COALESCE(i.subtitle,'')) LIKE ? ESCAPE '\\' OR " +
                    "i.pinyin LIKE ? ESCAPE '\\') AND $isolation " +
                    "ORDER BY i.lastSeen DESC LIMIT ?",
                args = listOf<Any?>(like, like, like) + ids + limit,
            )
        }
    }

    /**
     * 单源条目分页 SQL。categoryId 非 null 时按成员 position 排序
     * （源内原序），null 时按更新时间/最近见到排序（全源聚合序）。
     * adultMode 非 null 时加条目级 adultHint 过滤；dirty 源恒排除。
     */
    fun itemsQuery(
        sourceId: String,
        categoryId: String?,
        adultMode: Boolean?,
        offset: Int,
        limit: Int,
    ): BuiltQuery {
        val adult = if (adultMode != null) " AND ${adultHintClause(adultMode)}" else ""
        return if (categoryId != null) {
            BuiltQuery(
                sql = "SELECT $ITEM_COLUMNS FROM category_members m " +
                    "JOIN source_items i ON i.sourceId = m.sourceId " +
                    "AND i.rawId = m.rawId " +
                    "WHERE m.sourceId = ? AND m.categoryId = ?$adult " +
                    "AND $NOT_DIRTY_CLAUSE " +
                    "ORDER BY m.position ASC, m.rawId ASC LIMIT ? OFFSET ?",
                args = listOf(sourceId, categoryId, limit, offset),
            )
        } else {
            BuiltQuery(
                sql = "SELECT $ITEM_COLUMNS FROM source_items i " +
                    "WHERE i.sourceId = ?$adult AND $NOT_DIRTY_CLAUSE " +
                    "ORDER BY COALESCE(i.updatedAt, 0) DESC, i.lastSeen DESC " +
                    "LIMIT ? OFFSET ?",
                args = listOf(sourceId, limit, offset),
            )
        }
    }

    /** 单源条目计数 SQL（与 itemsQuery 同口径过滤）。 */
    fun countQuery(
        sourceId: String,
        categoryId: String?,
        adultMode: Boolean?,
    ): BuiltQuery {
        val adult = if (adultMode != null) " AND ${adultHintClause(adultMode)}" else ""
        return if (categoryId != null) {
            BuiltQuery(
                sql = "SELECT COUNT(*) FROM category_members m " +
                    "JOIN source_items i ON i.sourceId = m.sourceId " +
                    "AND i.rawId = m.rawId " +
                    "WHERE m.sourceId = ? AND m.categoryId = ?$adult " +
                    "AND $NOT_DIRTY_CLAUSE",
                args = listOf(sourceId, categoryId),
            )
        } else {
            BuiltQuery(
                sql = "SELECT COUNT(*) FROM source_items i " +
                    "WHERE i.sourceId = ?$adult AND $NOT_DIRTY_CLAUSE",
                args = listOf(sourceId),
            )
        }
    }
}
