package com.yueying.player.data

import android.content.Context
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.db.HistoryEntity
import com.yueying.player.data.db.UserDataStore
import com.yueying.player.data.source.CustomSources
import com.yueying.player.data.source.LocalRules
import com.yueying.player.data.source.RuleDraft
import com.yueying.player.data.source.RulePack
import com.yueying.player.data.source.TvBoxImport
import com.yueying.player.domain.model.SourceManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 备份导出/导入（P0-1）：收藏、历史、规则包、手动源、订阅、分组修正、
 * 搜索历史、阅读进度一键导出 JSON 并可导入恢复（换机/重装不丢）。
 *
 * 模式隔离：Scope.ALL 导出全部（含成人数据，UI 必须先提示确认）；
 * Scope.CURRENT_MODE 只导出当前模式的收藏/历史/搜索/阅读/手动源/
 * 订阅站点/分组修正。订阅地址与规则包属配置类，两档都导出（UI 明示）。
 * 永不导出：模式口令哈希、bilio 账号密码（凭据不进备份文件）。
 * 导入为合并语义（不清空现有数据）：收藏取并集且进度取大、历史/阅读
 * 进度同键取新、搜索历史合并去重、手动源 union、分组修正导入值覆盖。
 */
object BackupManager {
    const val FORMAT = "yueying-backup"
    const val VERSION = 1
    const val MAX_IMPORT_BYTES = 20 * 1024 * 1024

    enum class Scope { ALL, CURRENT_MODE }

    data class Summary(
        val favoritesNormal: Int, val favoritesAdult: Int,
        val historyNormal: Int, val historyAdult: Int,
        val searchNormal: Int, val searchAdult: Int,
        val readerNormal: Int, val readerAdult: Int,
        val customNormal: Int, val customAdult: Int,
        val groupOverrides: Int, val hasRulePack: Boolean,
        val subscriptionName: String,
    ) {
        val hasAdultData: Boolean get() =
            favoritesAdult + historyAdult + searchAdult + readerAdult + customAdult > 0
    }

    data class Preview(
        val exportedAt: Long, val scope: String, val containsAdult: Boolean,
        val favorites: Int, val history: Int, val searchNormal: Int,
        val searchAdult: Int, val reader: Int, val customSources: Int,
        val groupOverrides: Int, val hasRulePack: Boolean,
        val subscriptionName: String?,
        val localRules: Int = 0,
    )

    data class ImportResult(
        val favorites: Int, val history: Int, val searchNormal: Int,
        val searchAdult: Int, val reader: Int, val customAdded: Int,
        val groupOverrides: Int, val ruleVersion: Int?,
        val subscriptionName: String?, val warnings: List<String>,
        val localRules: Int = 0,
    )

    private fun readerEntries(context: Context): Map<String, String> {
        val prefs = context.getSharedPreferences("reader", Context.MODE_PRIVATE)
        return prefs.all.entries
            .filter { it.key.startsWith("pos|") && it.value is String }
            .associate { it.key to (it.value as String) }
    }

    /** 书签（bookmark|源|书 -> "章|percent"）：旧备份不含，恢复后书签全丢，现一并导出。 */
    private fun readerBookmarks(context: Context): Map<String, String> {
        val prefs = context.getSharedPreferences("reader", Context.MODE_PRIVATE)
        return prefs.all.entries
            .filter { it.key.startsWith("bookmark|") && it.value is String }
            .associate { it.key to (it.value as String) }
    }

    private fun readerSourceId(key: String): String =
        key.split("|", limit = 3).getOrNull(1) ?: ""

    /** 本机数据分模式计数（导出页展示 + 成人数据提示依据），IO 线程调用。 */
    suspend fun summary(
        context: Context, isAdultSource: (String) -> Boolean,
    ): Summary = withContext(Dispatchers.IO) {
        UserDataStore.ensureLegacyMigrated(context)
        val favorites = UserDataStore.loadFavorites(context)
        val history = UserDataStore.loadAllHistoryStrict(context) ?: emptyList()
        val overrides = UserDataStore.loadGroupOverrides(context)
        val reader = readerEntries(context) + readerBookmarks(context)
        val custom = CustomSources.load(context)
        fun favAdult(f: UserDataStore.FavoriteRow) = f.adult ?: isAdultSource(f.sourceId)
        Summary(
            favoritesNormal = favorites.count { !favAdult(it) },
            favoritesAdult = favorites.count { favAdult(it) },
            historyNormal = history.count { !isAdultSource(it.sourceId) },
            historyAdult = history.count { isAdultSource(it.sourceId) },
            searchNormal = UserDataStore.loadSearchHistory(context, 0).size,
            searchAdult = UserDataStore.loadSearchHistory(context, 1).size,
            readerNormal = reader.keys.count { !isAdultSource(readerSourceId(it)) },
            readerAdult = reader.keys.count { isAdultSource(readerSourceId(it)) },
            customNormal = custom.count {
                !(overrides[it.id] ?: isAdultSource(it.id)) },
            customAdult = custom.count { overrides[it.id] ?: isAdultSource(it.id) },
            groupOverrides = overrides.size,
            hasRulePack = RulePack.exportCurrent(context) != null,
            subscriptionName = TvBoxImport.current(context).name,
        )
    }

    suspend fun exportJson(
        context: Context, scope: Scope, adultMode: Boolean,
        isAdultSource: (String) -> Boolean,
    ): String = withContext(Dispatchers.IO) {
        UserDataStore.ensureLegacyMigrated(context)
        val all = scope == Scope.ALL
        fun keep(adult: Boolean) = all || adult == adultMode
        val overrides = UserDataStore.loadGroupOverrides(context)
        val marks = UserDataStore.loadAdultMarks(context)
        val auto = UserDataStore.loadAutoAdultIds(context)

        // 严格读：DB 故障时报错中止导出，不产出一份装空/截断的残缺
        // 备份让用户误以为已备份（历史旧逻辑还被 DAO LIMIT 1000 截断）
        val favorites = (UserDataStore.loadFavoritesStrict(context)
            ?: throw IllegalStateException("收藏读取失败，已中止导出"))
            .filter { keep(it.adult ?: isAdultSource(it.sourceId)) }
        val history = (UserDataStore.loadAllHistoryStrict(context)
            ?: throw IllegalStateException("历史读取失败，已中止导出"))
            .filter { keep(isAdultSource(it.sourceId)) }
        val searchNormal = if (keep(false)) {
            UserDataStore.loadSearchHistoryStrict(context, 0)
                ?: throw IllegalStateException("搜索历史读取失败，已中止导出")
        } else emptyList()
        val searchAdult = if (keep(true)) {
            UserDataStore.loadSearchHistoryStrict(context, 1)
                ?: throw IllegalStateException("搜索历史读取失败，已中止导出")
        } else emptyList()
        val reader = readerEntries(context)
            .filter { keep(isAdultSource(readerSourceId(it.key))) }
        val bookmarks = readerBookmarks(context)
            .filter { keep(isAdultSource(readerSourceId(it.key))) }
        val localRules = LocalRules.load(context)
            .filter { keep(overrides[it.manifest.id] ?: isAdultSource(it.manifest.id)) }
        val custom = CustomSources.load(context)
            .filter { keep(overrides[it.id] ?: isAdultSource(it.id)) }
        val sub = TvBoxImport.current(context)
        val sites = TvBoxImport.loadCached(context, sub)
            .filter { keep(overrides[it.id] ?: isAdultSource(it.id)) }
        val keptOverrides = overrides.filter { keep(it.value) }
        val keptMarks = marks.filter { keep(it.value) }
        val keptAuto = if (keep(true)) auto else emptySet()
        val containsAdult = favorites.any { it.adult ?: isAdultSource(it.sourceId) } ||
            history.any { isAdultSource(it.sourceId) } || searchAdult.isNotEmpty() ||
            reader.keys.any { isAdultSource(readerSourceId(it)) } ||
            bookmarks.keys.any { isAdultSource(readerSourceId(it)) } ||
            custom.any { overrides[it.id] ?: isAdultSource(it.id) } ||
            localRules.any { overrides[it.manifest.id] ?: isAdultSource(it.manifest.id) } ||
            keptOverrides.values.any { it }

        val readerPrefs = context.getSharedPreferences("reader", Context.MODE_PRIVATE)
        val root = JSONObject().apply {
            put("format", FORMAT); put("version", VERSION)
            put("exportedAt", System.currentTimeMillis())
            put("scope", if (all) "all" else if (adultMode) "adult" else "normal")
            put("containsAdult", containsAdult)
            put("favorites", JSONArray().apply {
                favorites.forEach { f -> put(JSONObject().apply {
                    put("s", f.sourceId); put("r", f.rawId); put("t", f.title)
                    put("c", f.coverUrl ?: ""); put("w", f.watched)
                    put("n", f.total); put("u", f.latest)
                    if (f.adult != null) put("a", f.adult)
                }) }
            })
            put("history", JSONArray().apply {
                history.forEach { h -> put(JSONObject().apply {
                    put("key", h.key); put("sourceId", h.sourceId)
                    put("itemId", h.itemId); put("title", h.title)
                    put("coverUrl", h.coverUrl ?: "")
                    put("episodeName", h.episodeName); put("streamUrl", h.streamUrl)
                    put("positionMs", h.positionMs); put("durationMs", h.durationMs)
                    put("updatedAt", h.updatedAt)
                }) }
            })
            put("searchHistory", JSONObject().apply {
                put("normal", JSONArray(searchNormal))
                put("adult", JSONArray(searchAdult))
            })
            put("readerProgress", JSONObject().apply {
                reader.forEach { (k, v) -> put(k, v) }
            })
            put("readerBookmarks", JSONObject().apply {
                bookmarks.forEach { (k, v) -> put(k, v) }
            })
            // 规则编辑器自建源（旧备份不含，换机后自建源全丢）
            put("localRules", JSONArray().apply {
                localRules.forEach { put(it.draft.exportText()) }
            })
            put("readerPrefs", JSONObject().apply {
                put("font", readerPrefs.safeFloat("font", 16f).toDouble())
                put("night", readerPrefs.safeBoolean("night", false))
                put("spacious", readerPrefs.safeBoolean("spacious", true))
            })
            put("groupOverrides", JSONObject().apply {
                keptOverrides.forEach { (k, v) -> put(k, v) } })
            put("adultMarks", JSONObject().apply {
                keptMarks.forEach { (k, v) -> put(k, v) } })
            put("autoAdultIds", JSONArray(keptAuto.toList()))
            // sources 表快照（分组修正随行导出；当前模式档过滤另一模式源行）
            put("sources", JSONArray().apply {
                val arr = UserDataStore.sourcesJson(context)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val adult = if (o.has("groupOverride")) o.optBoolean("groupOverride")
                        else isAdultSource(id)
                    if (keep(adult)) put(o)
                }
            })
            put("customSources", JSONArray().apply {
                custom.forEach { m -> put(JSONObject().apply {
                    put("id", m.id); put("name", m.name)
                    put("base", m.baseUrls.firstOrNull() ?: "")
                }) }
            })
            put("tvbox", JSONObject().apply {
                put("name", sub.name); put("url", sub.url)
                put("customUrl", TvBoxImport.customUrl(context))
                put("sites", JSONArray().apply {
                    sites.forEach { m -> put(JSONObject().apply {
                        put("id", m.id); put("name", m.name)
                        put("base", m.baseUrls.firstOrNull() ?: "")
                    }) }
                })
            })
            put("rulePack", JSONObject().apply {
                put("url", context.getSharedPreferences("rules", Context.MODE_PRIVATE)
                    .safeString("url", "") ?: "")
                RulePack.exportCurrent(context)?.let { put("pack", it) }
            })
        }
        root.toString(2)
    }

    private fun parseRoot(text: String): JSONObject {
        if (text.length > MAX_IMPORT_BYTES) {
            throw IllegalArgumentException("备份文件过大（上限 20MB）")
        }
        val root = runCatching { JSONObject(text) }.getOrElse {
            throw IllegalArgumentException("不是有效的 JSON 备份文件")
        }
        if (root.optString("format") != FORMAT) {
            throw IllegalArgumentException("不是悦影备份文件（format 不匹配）")
        }
        val version = root.optInt("version", 0)
        if (version < 1 || version > VERSION) {
            throw IllegalArgumentException("备份版本 v$version 不受支持（当前支持 v$VERSION）")
        }
        return root
    }

    /**
     * 导入前预览：计数 + 是否含成人数据（UI 据此提示确认）。
     * containsAdult 不只信文件自带标记（旧版/被改过的备份可为 false
     * 却含成人收藏/历史/分组）：按当前模式判定逐段重算，任一命中即提示。
     */
    fun preview(
        text: String,
        isAdultSource: (String) -> Boolean = { false },
    ): Preview {
        val root = parseRoot(text)
        val search = root.optJSONObject("searchHistory")
        val favorites = root.optJSONArray("favorites")
        val history = root.optJSONArray("history")
        val reader = root.optJSONObject("readerProgress")
        val bookmarks = root.optJSONObject("readerBookmarks")
        val overrides = root.optJSONObject("groupOverrides")
        val marks = root.optJSONObject("adultMarks")
        fun anyAdultFlag(obj: JSONObject?): Boolean =
            obj?.keys()?.asSequence()?.any { obj.optBoolean(it) } == true
        fun anyAdultKey(obj: JSONObject?): Boolean =
            obj?.keys()?.asSequence()?.any {
                isAdultSource(readerSourceId(it)) } == true
        val computedAdult = root.optBoolean("containsAdult") ||
            root.optString("scope") == "adult" ||
            (search?.optJSONArray("adult")?.length() ?: 0) > 0 ||
            (root.optJSONArray("autoAdultIds")?.length() ?: 0) > 0 ||
            anyAdultFlag(overrides) || anyAdultFlag(marks) ||
            anyAdultKey(reader) || anyAdultKey(bookmarks) ||
            (0 until (favorites?.length() ?: 0)).any { i ->
                val o = favorites?.optJSONObject(i)
                o?.optBoolean("a") == true ||
                    (o != null && !o.has("a") && isAdultSource(o.optString("s")))
            } ||
            (0 until (history?.length() ?: 0)).any { i ->
                val o = history?.optJSONObject(i)
                o != null && isAdultSource(o.optString("sourceId"))
            }
        return Preview(
            exportedAt = root.optLong("exportedAt"),
            scope = root.optString("scope", "all"),
            containsAdult = computedAdult,
            favorites = favorites?.length() ?: 0,
            history = history?.length() ?: 0,
            searchNormal = search?.optJSONArray("normal")?.length() ?: 0,
            searchAdult = search?.optJSONArray("adult")?.length() ?: 0,
            reader = (reader?.length() ?: 0) + (bookmarks?.length() ?: 0),
            customSources = root.optJSONArray("customSources")?.length() ?: 0,
            groupOverrides = overrides?.length() ?: 0,
            hasRulePack = root.optJSONObject("rulePack")?.has("pack") == true,
            subscriptionName = root.optJSONObject("tvbox")?.optString("name")
                ?.takeIf { it.isNotBlank() },
            localRules = root.optJSONArray("localRules")?.length() ?: 0,
        )
    }

    suspend fun importJson(context: Context, text: String): ImportResult =
        withContext(Dispatchers.IO) {
            val root = parseRoot(text)
            UserDataStore.ensureLegacyMigrated(context)
            val warnings = mutableListOf<String>()

            // 数量封顶：20MB crafted 备份可塞十万条，导入事务/后续启动
            // 预载都会被拖垮；正常备份远低于上限，超限截断并警告
            fun capWarn(what: String, n: Int, cap: Int) {
                if (n > cap) warnings += "$what 超过上限 $cap，已截断"
            }
            // 收藏合并：导入序在前，进度取大，现有独有条目保留在后
            val favArr = root.optJSONArray("favorites") ?: JSONArray()
            capWarn("收藏", favArr.length(), 5000)
            val importedFavs = (0 until minOf(favArr.length(), 5000)).mapNotNull { i ->
                val o = favArr.optJSONObject(i) ?: return@mapNotNull null
                val s = o.optString("s").take(128); val r = o.optString("r").take(512)
                if (s.isBlank() || r.isBlank()) return@mapNotNull null
                UserDataStore.FavoriteRow(
                    s, r, o.optString("t").take(500),
                    o.optString("c").take(2048).takeIf { it.isNotEmpty() },
                    o.optInt("w").coerceAtLeast(0), o.optInt("n").coerceAtLeast(0),
                    o.optInt("u").coerceAtLeast(0),
                    if (o.has("a")) o.optBoolean("a") else null,
                )
            }.distinctBy { it.sourceId to it.rawId }
            // 严格读现有数据：读失败中止导入，绝不装空后整表替换清掉
            // 现有收藏/历史/搜索（合并语义的前提是现有数据读得到）
            val existingFavs = UserDataStore.loadFavoritesStrict(context)
                ?: throw IllegalStateException("现有收藏读取失败，已中止导入（未改动任何数据）")
            val existingHistAll = UserDataStore.loadAllHistoryStrict(context)
                ?: throw IllegalStateException("现有历史读取失败，已中止导入（未改动任何数据）")
            val existingSearch = listOf(0, 1).map { mode ->
                UserDataStore.loadSearchHistoryStrict(context, mode)
                    ?: throw IllegalStateException("现有搜索历史读取失败，已中止导入（未改动任何数据）")
            }
            val existingByKey = existingFavs.associateBy { it.sourceId to it.rawId }
            val mergedFavs = importedFavs.map { imp ->
                val old = existingByKey[imp.sourceId to imp.rawId]
                if (old == null) imp else imp.copy(
                    title = imp.title.ifBlank { old.title },
                    coverUrl = imp.coverUrl ?: old.coverUrl,
                    watched = maxOf(imp.watched, old.watched),
                    total = maxOf(imp.total, old.total),
                    latest = maxOf(imp.latest, old.latest),
                    adult = imp.adult ?: old.adult,
                )
            } + existingFavs.filter {
                (it.sourceId to it.rawId) !in importedFavs.map { f ->
                    f.sourceId to f.rawId }.toSet() }
            UserDataStore.saveFavorites(context, mergedFavs)

            // 历史合并：同 key 取 updatedAt 新者
            val histArr = root.optJSONArray("history") ?: JSONArray()
            val dao = AppDatabase.get(context).historyDao()
            val existingHist = existingHistAll.associateBy { it.key }
            capWarn("历史", histArr.length(), 5000)
            val nowMs = System.currentTimeMillis()
            val histWinners = (0 until minOf(histArr.length(), 5000)).mapNotNull { i ->
                val o = histArr.optJSONObject(i) ?: return@mapNotNull null
                val key = o.optString("key").take(1024).takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val sourceId = o.optString("sourceId").take(128)
                val itemId = o.optString("itemId").take(512)
                if (sourceId.isBlank() || itemId.isBlank()) return@mapNotNull null
                val entry = HistoryEntity(
                    key, sourceId, itemId,
                    o.optString("title").take(500),
                    o.optString("coverUrl").take(2048).takeIf { it.isNotEmpty() },
                    o.optString("episodeName").take(200),
                    o.optString("streamUrl").take(4096),
                    o.optLong("positionMs").coerceAtLeast(0),
                    o.optLong("durationMs").coerceAtLeast(0),
                    // 未来时间戳钳到现在：否则该行永远「最新」，后续
                    // 正常进度合并再也盖不过它
                    o.optLong("updatedAt").coerceIn(0, nowMs),
                )
                val old = existingHist[key]
                if (old == null || entry.updatedAt >= old.updatedAt) entry else null
            }.sortedByDescending { it.updatedAt }.distinctBy { it.key }
            if (histWinners.isNotEmpty()) dao.upsertAll(histWinners)

            // 搜索历史合并去重（导入在前，每模式上限 12）
            val search = root.optJSONObject("searchHistory")
            fun mergeSearch(mode: Int, key: String): Int {
                val arr = search?.optJSONArray(key) ?: return 0
                val imported = (0 until minOf(arr.length(), 100))
                    .map { arr.optString(it).trim().take(100) }
                    .filter { it.isNotBlank() }.distinct()
                if (imported.isEmpty()) return 0
                val merged = (imported + existingSearch[mode])
                    .distinct().take(12)
                UserDataStore.saveSearchHistory(context, mode, merged)
                return imported.size
            }
            val searchNormalCount = mergeSearch(0, "normal")
            val searchAdultCount = mergeSearch(1, "adult")

            // 阅读进度：同键取 u（updatedAt）新者；书签无时间戳，
            // 只补本机没有的（同机重导旧备份不把书签倒退回去）；
            // readerPrefs 独立于进度段（旧备份只有 prefs 时也恢复），
            // 字号钳到阅读器合法区间 14..22，防坏备份把版面撑爆
            var readerCount = 0
            run {
                val prefs = context.getSharedPreferences("reader", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                val readerObj = root.optJSONObject("readerProgress")
                if (readerObj != null) {
                    capWarn("阅读进度", readerObj.length(), 5000)
                    for (key in readerObj.keys().asSequence().take(5000)) {
                        if (!key.startsWith("pos|")) continue
                        val value = readerObj.optString(key)
                        if (value.length > 64 * 1024) continue
                        val importedAt = runCatching {
                            JSONObject(value).optLong("u") }.getOrNull() ?: continue
                        val existingAt = prefs.safeString(key, null)?.let {
                            runCatching { JSONObject(it).optLong("u") }.getOrNull() } ?: 0L
                        if (importedAt >= existingAt) {
                            editor.putString(key, value); readerCount++
                        }
                    }
                }
                root.optJSONObject("readerBookmarks")?.let { bm ->
                    for (key in bm.keys().asSequence().take(5000)) {
                        if (!key.startsWith("bookmark|")) continue
                        val value = bm.optString(key)
                        val parts = value.split("|")
                        val valid = parts.size == 2 &&
                            parts[0].toIntOrNull()?.let { it >= 0 } == true &&
                            parts[1].toIntOrNull()?.let { it in 0..100 } == true
                        if (!valid) continue
                        if (prefs.safeString(key, null) == null) {
                            editor.putString(key, value); readerCount++
                        }
                    }
                }
                root.optJSONObject("readerPrefs")?.let { rp ->
                    if (rp.has("font")) {
                        val font = rp.optDouble("font", 16.0)
                        if (font.isFinite()) {
                            editor.putFloat("font",
                                font.toFloat().coerceIn(14f, 22f))
                        }
                    }
                    if (rp.has("night")) editor.putBoolean("night", rp.optBoolean("night"))
                    if (rp.has("spacious")) {
                        editor.putBoolean("spacious", rp.optBoolean("spacious", true)) }
                }
                editor.apply()
            }

            // 分组修正/标记/自动识别：顶层字段 + sources 行内字段合并
            fun boolMap(obj: JSONObject?): Map<String, Boolean> =
                obj?.keys()?.asSequence()?.take(1000)
                    ?.associateWith { obj.optBoolean(it) } ?: emptyMap()
            val overrides = boolMap(root.optJSONObject("groupOverrides")).toMutableMap()
            val marks = boolMap(root.optJSONObject("adultMarks")).toMutableMap()
            val auto = (root.optJSONArray("autoAdultIds")?.let { arr ->
                (0 until minOf(arr.length(), 1000)).map { arr.optString(it) }
                    .filter { it.isNotBlank() }.toSet() } ?: emptySet()).toMutableSet()
            root.optJSONArray("sources")?.let { arr ->
                for (i in 0 until minOf(arr.length(), 1000)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
                    if (o.has("groupOverride") && id !in overrides) {
                        overrides[id] = o.optBoolean("groupOverride") }
                    if (o.has("adultMark") && id !in marks) {
                        marks[id] = o.optBoolean("adultMark") }
                    if (o.optBoolean("autoAdult")) auto += id
                }
            }
            UserDataStore.importSourceFlags(context, overrides, marks, auto)

            // 手动源 union（失败只警告：前面已合并的收藏/历史不回滚，
            // 也不让整个导入报失败误导用户以为都没恢复）
            val customArr = root.optJSONArray("customSources") ?: JSONArray()
            capWarn("手动源", customArr.length(), 200)
            val customAdded = runCatching {
                CustomSources.importMerge(context,
                    (0 until minOf(customArr.length(), 200)).mapNotNull { i ->
                        val o = customArr.optJSONObject(i) ?: return@mapNotNull null
                        val base = o.optString("base").takeIf { it.isNotBlank() }
                            ?: return@mapNotNull null
                        SourceManifest(o.optString("id"), o.optString("name"),
                            "custom", listOf(base))
                    })
            }.getOrElse {
                warnings += "手动源未恢复：${it.message}"; 0
            }

            // 本地规则源 union（同域名覆盖更新，与编辑器保存同口径）
            var localRulesAdded = 0
            root.optJSONArray("localRules")?.let { arr ->
                capWarn("本地规则源", arr.length(), 100)
                for (i in 0 until minOf(arr.length(), 100)) {
                    val text = arr.optString(i).takeIf { it.isNotBlank() }
                        ?: continue
                    runCatching {
                        LocalRules.save(context, RuleDraft.importText(text))
                    }.onSuccess { localRulesAdded++ }
                        .onFailure {
                            warnings += "一条本地规则未恢复：${it.message}"
                        }
                }
            }

            // 订阅：当前订阅 + 自定义 URL + 站点缓存恢复（不拉网络）
            var subscriptionName: String? = null
            root.optJSONObject("tvbox")?.let { tv ->
                val url = tv.optString("url").takeIf { it.isNotBlank() }
                // 订阅地址先校验再切换：坏备份的怪异 URL 不许把当前
                // 订阅冲掉（之后每次启动刷新都对着坏地址失败）
                val urlValid = url != null &&
                    runCatching { TvBoxImport.validateUrl(url) }.isSuccess
                if (url != null && !urlValid) {
                    warnings += "订阅地址不合法，未切换当前订阅"
                }
                if (url != null && urlValid) {
                    val sub = TvBoxImport.Subscription(
                        tv.optString("name").take(40).ifBlank { "自定义" }, url)
                    TvBoxImport.setCurrent(context, sub)
                    tv.optString("customUrl").takeIf { it.isNotEmpty() }
                        ?.takeIf {
                            runCatching { TvBoxImport.validateUrl(it) }.isSuccess
                        }?.let { TvBoxImport.setCustomUrl(context, it) }
                    val sitesArr = tv.optJSONArray("sites") ?: JSONArray()
                    val sites = (0 until sitesArr.length()).mapNotNull { i ->
                        val o = sitesArr.optJSONObject(i) ?: return@mapNotNull null
                        val base = o.optString("base").takeIf { it.isNotBlank() }
                            ?: return@mapNotNull null
                        SourceManifest(o.optString("id"), o.optString("name"),
                            "tvbox", listOf(base), note = "TVBox ${sub.name}订阅")
                    }.filter { it.id.isNotBlank() && it.name.isNotBlank() }
                    if (sites.isNotEmpty()) TvBoxImport.restoreCache(context, sub, sites)
                    subscriptionName = sub.name
                }
            }

            // 规则包：校验通过才启用，失败只警告不回滚其它数据
            var ruleVersion: Int? = null
            root.optJSONObject("rulePack")?.let { rp ->
                rp.optString("url").takeIf { it.isNotBlank() }?.let { url ->
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        context.getSharedPreferences("rules", Context.MODE_PRIVATE)
                            .edit().putString("url", url).apply()
                    } else {
                        warnings += "规则包地址不合法，未保存"
                    }
                }
                rp.optString("pack").takeIf { it.isNotBlank() }?.let { pack ->
                    runCatching { RulePack.restorePack(context, pack) }
                        .onSuccess { ruleVersion = it }
                        .onFailure { warnings += "规则包未恢复：${it.message}" }
                }
            }

            ImportResult(
                favorites = importedFavs.size, history = histWinners.size,
                searchNormal = searchNormalCount, searchAdult = searchAdultCount,
                reader = readerCount, customAdded = customAdded,
                groupOverrides = overrides.size, ruleVersion = ruleVersion,
                subscriptionName = subscriptionName, warnings = warnings,
                localRules = localRulesAdded,
            )
        }
}
