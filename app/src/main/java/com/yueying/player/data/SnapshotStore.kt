package com.yueying.player.data

import android.content.Context
import com.yueying.player.domain.model.ContentType
import com.yueying.player.domain.model.Detail
import com.yueying.player.domain.model.Episode
import com.yueying.player.domain.model.EpisodeRef
import com.yueying.player.domain.model.Item
import com.yueying.player.domain.model.ItemRef
import com.yueying.player.domain.model.PlayLine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 存量快照 + 增量更新：每源（可按分类）第一页列表 + 每剧详情/剧集落盘，
 * 进源/进详情先渲染快照秒加载，后台拉新数据比对哈希，
 * 有变化才刷新 UI 并回写（增量更新），无变化不重组不闪烁，
 * 无变化时 [touch] 只续期时间戳、不重写条目。
 * 纪律（P2-32）：TTL 24h 过期不渲染；文件名用 sourceId 的 SHA-256 防清洗碰撞串源；
 * load 校验文件内 sourceId/categoryId 与请求一致；写/删走单线程 IO 队列保序
 * （主线程调用不阻塞），另有 *Async 版供协程调用方。
 *
 * 分类快照（阶段0）：按 (sourceId, categoryId?) 分文件。默认分类传
 * categoryId=null（或空白），沿用旧文件名 `<sha256(sourceId)>.json`，
 * 旧快照零迁移直接读；非默认分类为
 * `<sha256(sourceId)>__<sha256(categoryId)>.json`，同源全部分类共享
 * 源哈希前缀，[delete] 按前缀一扫全删（含损坏文件，不必逐个解析归属）。
 * 调用方须把「默认分类」统一映射为 null 再传入：传具体分类 id（如
 * "all"/"home"）会落到独立分类文件，不会读到旧默认快照。
 */
object SnapshotStore {
    data class Snapshot(
        val items: List<Item>,
        val hasMore: Boolean,
        val savedAt: Long,
        val headHash: String,
        /** 所属分类；null = 默认分类（旧文件无此字段同样为 null）。 */
        val categoryId: String? = null,
        /** 最近一次校验（save/touch）时间；旧文件缺失时回落 savedAt。 */
        val lastCheckedAt: Long = 0L,
    )

    const val TTL_MS = 24 * 60 * 60_000L
    /** 单份列表快照条目上限（阶段0：100→300，容纳合并后多页存量）。 */
    const val MAX_ITEMS = 300
    /** [touch] 续期节流：距上次 save/touch 不超过此间隔不写盘。 */
    const val RENEW_THROTTLE_MS = 60 * 60_000L
    private const val MAX_FILE_BYTES = 2 * 1024 * 1024L
    /** [scanAllItems] 总量封顶（分类文件增多后防索引回填无界膨胀）。 */
    private const val SCAN_MAX_ITEMS = 30_000

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 分类归一：null/空白 = 默认分类；其余原样（不 trim，分类 id 可含空格）。 */
    internal fun normalizeCategoryId(categoryId: String?): String? =
        categoryId?.takeIf { it.isNotBlank() }

    /** 列表快照文件名（纯函数）：默认分类兼容旧文件，分类文件带源哈希前缀。 */
    internal fun snapshotFileName(sourceId: String, categoryId: String?): String {
        val src = sha256Hex(sourceId)
        val cat = normalizeCategoryId(categoryId) ?: return "$src.json"
        return src + "__" + sha256Hex(cat) + ".json"
    }

    /**
     * 文件名是否属该源的列表快照（默认+全部分类+原子写 tmp 残留）。
     * 源哈希为完整 64 位十六进制，前缀匹配不会误伤他源。
     */
    internal fun isSnapshotFileOf(fileName: String, sourceId: String): Boolean {
        val src = sha256Hex(sourceId)
        return fileName == "$src.json" ||
            (fileName.startsWith(src + "__") && fileName.endsWith(".json")) ||
            (fileName.startsWith(src) && fileName.contains(".tmp-"))
    }

    /** 是否需要续期写盘（纯函数）：距 max(savedAt,lastCheckedAt) 超 1h 才写。 */
    internal fun shouldRenew(savedAt: Long, lastCheckedAt: Long, now: Long): Boolean {
        val last = maxOf(savedAt, lastCheckedAt)
        if (last <= 0) return true
        val ageMs = now - last
        // 时钟大幅回拨（文件时间在未来 5min 以上）也重写校正，与 load 的过期口径一致
        return ageMs > RENEW_THROTTLE_MS || ageMs < -5 * 60_000L
    }

    private fun snapshotDir(context: Context): File =
        File(context.filesDir, "snapshots").apply { mkdirs() }

    private fun file(context: Context, sourceId: String, categoryId: String? = null): File =
        File(snapshotDir(context), snapshotFileName(sourceId, categoryId))

    /** 头部停止合并结果（P1-14）。 */
    data class HeadMerge(
        val items: List<Item>,
        val added: List<Item>,
        val updated: List<Item>,
        /** 确认下架（锚点之前旧条目未在新头部出现）：软删除标记对象。 */
        val deleted: List<Item>,
        /** 锚点条目 rawId（首个未变化的旧条目），无锚点为 null。 */
        val anchorRawId: String?,
    ) {
        val changed: Boolean get() = added.isNotEmpty() || updated.isNotEmpty() ||
            deleted.isNotEmpty()
    }

    /**
     * 列表头部停止合并（P1-14）：从新第一页头部逐条与旧快照比对，
     * 新增/变更条目收进合并结果，遇到首个未变化的旧条目（锚点）即停，
     * 锚点及其后旧条目原样保留，不整页替换、不闪烁尾部。
     * 锚点之前消失的旧条目判定下架（软删除）；无锚点（整页翻新）时
     * 无法区分下架与被挤到第二页，不标记删除，新页 + 旧尾部去重拼接。
     * 纯函数无 IO，落库由 [recordSync] 做。
     */
    fun mergeHead(old: List<Item>, fresh: List<Item>): HeadMerge {
        if (old.isEmpty()) return HeadMerge(fresh.take(MAX_ITEMS), fresh, emptyList(), emptyList(), null)
        if (fresh.isEmpty()) return HeadMerge(old, emptyList(), emptyList(), emptyList(), null)
        val oldById = old.associateBy { it.ref.rawId }
        val prefix = mutableListOf<Item>()
        val added = mutableListOf<Item>()
        val updated = mutableListOf<Item>()
        var anchorIndex = -1
        var anchorRawId: String? = null
        for (item in fresh) {
            val prev = oldById[item.ref.rawId]
            when {
                prev == null -> { prefix += item; added += item }
                prev.title != item.title || prev.coverUrl != item.coverUrl ||
                    prev.subtitle != item.subtitle -> { prefix += item; updated += item }
                else -> {
                    anchorIndex = old.indexOfFirst { it.ref.rawId == item.ref.rawId }
                    anchorRawId = item.ref.rawId
                    break
                }
            }
        }
        return if (anchorIndex >= 0) {
            val freshIds = fresh.map { it.ref.rawId }.toSet()
            // 锚点前旧条目未在新头部出现 = 已下架/被移除，软删除标记
            val deleted = old.subList(0, anchorIndex)
                .filter { it.ref.rawId !in freshIds }
            val merged = (prefix + old.subList(anchorIndex, old.size))
                .distinctBy { it.ref.rawId }.take(MAX_ITEMS)
            HeadMerge(merged, added, updated, deleted, anchorRawId)
        } else {
            val merged = (fresh + old).distinctBy { it.ref.rawId }.take(MAX_ITEMS)
            HeadMerge(merged, added, updated, emptyList(), null)
        }
    }

    /**
     * 同步落库（P1-14）：sync_cursors 游标 + deleted_items 软删除标记，
     * 新头部重新出现的条目清标记。走 IO 队列与快照写保序，不阻塞 UI。
     */
    fun recordSync(context: Context, sourceId: String, fresh: List<Item>, merge: HeadMerge) {
        val appContext = context.applicationContext
        val freshIds = fresh.map { it.ref.rawId }
        ioExecutor.execute {
            runCatching {
                com.yueying.player.data.db.UserDataStore.recordSync(
                    appContext, sourceId, headHash(fresh), merge.anchorRawId,
                    merge.items.size, merge.deleted, freshIds,
                )
            }
        }
    }

    /** 全条目哈希（P2-32）：全部条目的 id+标题+封面，尾部变化也能检出。 */
    fun headHash(items: List<Item>): String {
        val sb = StringBuilder()
        items.forEach {
            sb.append(it.ref.rawId).append('|').append(it.title).append('|')
                .append(it.coverUrl ?: "").append('\n')
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(sb.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    suspend fun loadAsync(context: Context, sourceId: String): Snapshot? =
        loadAsync(context, sourceId, null)

    suspend fun loadAsync(
        context: Context, sourceId: String, categoryId: String?,
    ): Snapshot? = withContext(Dispatchers.IO) { load(context, sourceId, categoryId) }

    suspend fun saveAsync(
        context: Context, sourceId: String, items: List<Item>, hasMore: Boolean,
    ) = saveAsync(context, sourceId, null, items, hasMore)

    suspend fun saveAsync(
        context: Context, sourceId: String, categoryId: String?,
        items: List<Item>, hasMore: Boolean,
    ) = withContext(Dispatchers.IO) {
        // 与 save/delete 同一串行队列保序：直调 saveNow 会与排队写
        // 抢同一 tmp 文件写坏快照，deleteAsync 后排队 save 还会复活
        val latch = java.util.concurrent.CountDownLatch(1)
        ioExecutor.execute {
            pendingDeletes.remove(sourceId)
            runCatching { saveNow(context, sourceId, categoryId, items, hasMore) }
            latch.countDown()
        }
        latch.await()
    }

    suspend fun deleteAsync(context: Context, sourceIds: Collection<String>) =
        withContext(Dispatchers.IO) {
            val ids = sourceIds.toList()
            pendingDeletes.addAll(ids)
            val latch = java.util.concurrent.CountDownLatch(1)
            ioExecutor.execute {
                runCatching { deleteNow(context, ids) }
                pendingDeletes.removeAll(ids.toSet())
                latch.countDown()
            }
            latch.await()
        }

    // 写/删 IO 队列：单线程保序，调用方（主线程）不阻塞（P2-32）
    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "snapshot-io").apply { isDaemon = true }
    }
    private val pendingDeletes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // touch 节流的进程内记录（key=sourceId␟categoryId）：1h 内重复 touch
    // 连文件都不读；进程重启后由文件内 savedAt/lastCheckedAt 兜底判定
    private val lastTouchAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun touchKey(sourceId: String, categoryId: String?): String =
        sourceId + "\u001F" + (normalizeCategoryId(categoryId) ?: "")

    /** 读默认分类快照（旧签名，兼容旧文件）。 */
    fun load(context: Context, sourceId: String): Snapshot? =
        load(context, sourceId, null)

    /** 读指定分类快照；categoryId=null/空白为默认分类。IO 线程调用。 */
    fun load(context: Context, sourceId: String, categoryId: String?): Snapshot? =
        runCatching {
            if (sourceId in pendingDeletes) return null // 删除已排队，不再渲染旧快照
            val cat = normalizeCategoryId(categoryId)
            val f = file(context, sourceId, cat)
            if (!f.exists() || f.length() > MAX_FILE_BYTES) return null
            val root = JSONObject(f.readText())
            // 校验归属：文件内 sourceId/categoryId 与请求不一致视为串源/串分类/损坏，丢弃
            // （旧文件无 categoryId 字段，optString 为 ""，只匹配默认分类）
            val owner = root.optString("sourceId")
            if (owner.isNotBlank() && owner != sourceId) return null
            if (normalizeCategoryId(root.optString("categoryId")) != cat) return null
            // TTL：陈年快照不渲染（savedAt 缺失/为 0 的旧文件同样过期）
            val savedAt = root.optLong("savedAt")
            val ageMs = System.currentTimeMillis() - savedAt
            if (savedAt <= 0 || ageMs > TTL_MS || ageMs < -5 * 60_000L) return null
            val arr = root.optJSONArray("items") ?: return null
            val items = buildList {
                // 坏快照条目数封顶（文件 2MB 内可塞上万条，渲染/合并拖垮首帧）
                for (i in 0 until minOf(arr.length(), MAX_ITEMS)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawId = o.optString("id").takeIf { it.isNotBlank() } ?: continue
                    add(
                        Item(
                            ref = ItemRef(sourceId, rawId),
                            title = o.optString("title"),
                            coverUrl = o.optString("cover").takeIf { it.isNotBlank() },
                            type = runCatching { ContentType.valueOf(o.optString("type")) }
                                .getOrDefault(ContentType.VIDEO),
                            subtitle = o.optString("subtitle").takeIf { it.isNotBlank() },
                            updatedAt = o.optLong("updatedAt").takeIf { it > 0 },
                        )
                    )
                }
            }
            if (items.isEmpty()) return null
            Snapshot(
                items = items,
                hasMore = root.optBoolean("hasMore", true),
                savedAt = savedAt,
                headHash = root.optString("headHash").ifBlank { headHash(items) },
                categoryId = cat,
                lastCheckedAt = root.optLong("lastCheckedAt").takeIf { it > 0 } ?: savedAt,
            )
        }.getOrNull()

    /** 写默认分类快照（旧签名）。 */
    fun save(context: Context, sourceId: String, items: List<Item>, hasMore: Boolean) =
        save(context, sourceId, null, items, hasMore)

    /** 写指定分类快照；categoryId=null/空白为默认分类（旧文件名）。 */
    fun save(
        context: Context, sourceId: String, categoryId: String?,
        items: List<Item>, hasMore: Boolean,
    ) {
        if (items.isEmpty()) return
        val appContext = context.applicationContext
        val copy = items.toList()
        ioExecutor.execute {
            pendingDeletes.remove(sourceId)
            saveNow(appContext, sourceId, categoryId, copy, hasMore)
        }
    }

    /**
     * 无变化续期：后台拉新数据与快照哈希一致时调用，只把
     * savedAt/lastCheckedAt 推到现在（TTL 重新起算），不重写条目、
     * 不动本地索引。节流：距上次 save/touch ≤1h 不写盘（进程内记录
     * 先行拦截，文件时间戳兜底）。快照不存在/损坏/删除已排队时静默
     * 跳过——续期绝不复活已删快照。仅应在确认内容无变化后调用；
     * 已过期但刚校验无变化的快照同样可续期（内容已被新数据证实）。
     */
    fun touch(context: Context, sourceId: String, categoryId: String? = null) {
        if (sourceId in pendingDeletes) return
        val key = touchKey(sourceId, categoryId)
        val now = System.currentTimeMillis()
        val last = lastTouchAt[key]
        if (last != null && now - last in 0..RENEW_THROTTLE_MS) return
        lastTouchAt[key] = now
        val appContext = context.applicationContext
        ioExecutor.execute { touchNow(appContext, sourceId, categoryId, key) }
    }

    /** [touch] 别名（无变化续期）。 */
    fun renew(context: Context, sourceId: String, categoryId: String? = null) =
        touch(context, sourceId, categoryId)

    suspend fun touchAsync(
        context: Context, sourceId: String, categoryId: String? = null,
    ) = withContext(Dispatchers.IO) { touch(context, sourceId, categoryId) }

    private fun touchNow(
        context: Context, sourceId: String, categoryId: String?, key: String,
    ) {
        runCatching {
            if (sourceId in pendingDeletes) return
            val cat = normalizeCategoryId(categoryId)
            val f = file(context, sourceId, cat)
            if (!f.exists() || f.length() > MAX_FILE_BYTES) {
                lastTouchAt.remove(key) // 无快照可续，清节流记录待 save 后再续
                return
            }
            val root = JSONObject(f.readText())
            val owner = root.optString("sourceId")
            if ((owner.isNotBlank() && owner != sourceId) ||
                normalizeCategoryId(root.optString("categoryId")) != cat) {
                lastTouchAt.remove(key)
                return
            }
            val now = System.currentTimeMillis()
            if (!shouldRenew(root.optLong("savedAt"),
                    root.optLong("lastCheckedAt"), now)) {
                // 文件时间戳已够新（重启后进程内记录为空）：对齐节流记录
                lastTouchAt[key] = maxOf(root.optLong("savedAt"),
                    root.optLong("lastCheckedAt"))
                return
            }
            root.put("savedAt", now)
            root.put("lastCheckedAt", now)
            if (cat != null) root.put("categoryId", cat)
            // 原子写：临时文件 rename，防进程被杀写坏快照
            val tmp = File(f.parentFile,
                f.name + ".tmp-" + java.util.UUID.randomUUID())
            tmp.writeText(root.toString())
            if (!tmp.renameTo(f)) { f.writeText(root.toString()); tmp.delete() }
            lastTouchAt[key] = now
        }.onFailure { lastTouchAt.remove(key) }
    }

    private fun saveNow(
        context: Context, sourceId: String, categoryId: String?,
        items: List<Item>, hasMore: Boolean,
    ) {
        if (items.isEmpty()) return
        runCatching {
            val cat = normalizeCategoryId(categoryId)
            val arr = JSONArray()
            items.take(MAX_ITEMS).forEach {
                arr.put(JSONObject().apply {
                    put("id", it.ref.rawId)
                    put("title", it.title)
                    put("cover", it.coverUrl ?: "")
                    put("type", it.type.name)
                    put("subtitle", it.subtitle ?: "")
                    put("updatedAt", it.updatedAt ?: 0L)
                })
            }
            val now = System.currentTimeMillis()
            val root = JSONObject().apply {
                put("sourceId", sourceId)
                // 默认分类写 ""（与旧文件无字段同义），分类快照写真实 id 供 load 校验
                put("categoryId", cat ?: "")
                put("savedAt", now)
                put("lastCheckedAt", now)
                put("headHash", headHash(items))
                put("hasMore", hasMore)
                put("items", arr)
            }
            // 原子写：临时文件 rename，防进程被杀写坏快照
            val f = file(context, sourceId, cat)
            val tmp = File(f.parentFile,
                f.name + ".tmp-" + java.util.UUID.randomUUID())
            tmp.writeText(root.toString())
            if (!tmp.renameTo(f)) { f.writeText(root.toString()); tmp.delete() }
            lastTouchAt[touchKey(sourceId, cat)] = now
            // 本地全库索引增量同步（P2-26，失败不影响快照本身）
            com.yueying.player.data.db.LocalSearchStore.indexItems(
                context, items.take(MAX_ITEMS),
                com.yueying.player.data.db.LocalSearchStore.Origin.SNAPSHOT)
        }
    }

    /** 规则/订阅/手动源变更时删受影响源快照（默认+全部分类+详情），防旧头部哈希永不刷新（P1-10）。 */
    fun delete(context: Context, sourceIds: Collection<String>) {
        val appContext = context.applicationContext
        val ids = sourceIds.toList()
        pendingDeletes.addAll(ids)
        ioExecutor.execute {
            deleteNow(appContext, ids)
            pendingDeletes.removeAll(ids.toSet())
        }
    }

    private fun deleteNow(context: Context, sourceIds: Collection<String>) {
        // 同步清增量游标/软删除标记（P1-14），与快照删除同批
        runCatching {
            com.yueying.player.data.db.UserDataStore.clearSync(context, sourceIds)
        }
        // 目录库代次失效：规则/订阅/源变更后本地行隔离至重同步
        runCatching {
            com.yueying.player.data.catalog.CatalogStore.open(context)
                .markDirty(sourceIds)
        }
        // 同步删本地索引的快照来源行（P2-26，收藏/历史行保留）
        runCatching {
            com.yueying.player.data.db.LocalSearchStore
                .deleteBySources(context, sourceIds)
        }
        // 同步删该源全部分类快照（阶段0）：默认+各分类文件共享源哈希
        // 前缀，按文件名前缀一扫全删（含损坏文件与 tmp 残留），
        // 不逐个解析归属；详情子目录不在本层 listFiles 内，不受影响
        runCatching {
            snapshotDir(context).listFiles()?.forEach { f ->
                if (f.isFile && sourceIds.any { isSnapshotFileOf(f.name, it) }) {
                    f.delete()
                }
            }
        }
        // 清 touch 节流记录：源重建后首次续期不被旧记录误拦
        lastTouchAt.keys.removeAll { key ->
            sourceIds.any { key.startsWith(it + "\u001F") }
        }
        // 同步删该源全部详情快照（规则/订阅/源删除时防旧剧集信息残留）
        runCatching {
            val dir = detailDir(context)
            dir.listFiles()?.forEach { f ->
                if (!f.name.endsWith(".json") || f.length() > MAX_FILE_BYTES) {
                    return@forEach
                }
                val owner = runCatching {
                    JSONObject(f.readText()).optString("sourceId")
                }.getOrNull()
                // 损坏详情（owner 解析不出）一并删：它是派生缓存，留着
                // 只会在同 id 源回来时以旧剧集信息复活，且永远清不掉
                if (owner == null || owner in sourceIds) f.delete()
            }
        }
    }

    // ---------- 详情/剧集快照（秒加载 + 后台增量刷新） ----------

    data class DetailSnapshot(val detail: Detail, val savedAt: Long, val hash: String)

    /** 详情快照渲染有效期：超期不渲染，后台刷新成功后回写新快照。 */
    const val DETAIL_TTL_MS = 7 * 24 * 60 * 60_000L
    /** 详情快照文件数上限（阶段0：200→500，超限按修改时间淘汰最旧）。 */
    const val DETAIL_MAX_FILES = 500
    private const val DETAIL_MAX_EPISODES = 3000

    private fun detailDir(context: Context): File =
        File(File(context.filesDir, "snapshots"), "detail").apply { mkdirs() }

    private fun detailFile(context: Context, sourceId: String, rawId: String): File {
        val name = MessageDigest.getInstance("SHA-256")
            .digest("$sourceId\u001F$rawId".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(detailDir(context), "$name.json")
    }

    /** 详情全量哈希：标题/封面/简介/线路/集名集号，任一变化即增量刷新。 */
    fun detailHash(detail: Detail): String {
        val sb = StringBuilder()
        sb.append(detail.item.title).append('|').append(detail.item.coverUrl ?: "")
            .append('|').append(detail.description ?: "").append('\n')
        detail.lines.forEach { line ->
            sb.append(line.id).append('|').append(line.name).append('\n')
            line.episodes.forEach { ep ->
                sb.append(ep.ref.episodeId).append('|').append(ep.name)
                    .append('|').append(ep.index).append('\n')
            }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(sb.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    suspend fun loadDetailAsync(
        context: Context, sourceId: String, rawId: String,
    ): DetailSnapshot? = withContext(Dispatchers.IO) {
        loadDetail(context, sourceId, rawId)
    }

    fun loadDetail(context: Context, sourceId: String, rawId: String): DetailSnapshot? =
        runCatching {
            if (sourceId in pendingDeletes) return null
            val f = detailFile(context, sourceId, rawId)
            if (!f.exists() || f.length() > MAX_FILE_BYTES) return null
            val root = JSONObject(f.readText())
            if (root.optString("sourceId") != sourceId ||
                root.optString("rawId") != rawId) return null // 串源/损坏丢弃
            val savedAt = root.optLong("savedAt")
            val ageMs = System.currentTimeMillis() - savedAt
            if (savedAt <= 0 || ageMs > DETAIL_TTL_MS ||
                ageMs < -5 * 60_000L) return null
            val itemObj = root.optJSONObject("item") ?: return null
            val item = Item(
                ref = ItemRef(sourceId, rawId),
                title = itemObj.optString("title"),
                coverUrl = itemObj.optString("cover").takeIf { it.isNotBlank() },
                type = runCatching { ContentType.valueOf(itemObj.optString("type")) }
                    .getOrDefault(ContentType.VIDEO),
                subtitle = itemObj.optString("subtitle").takeIf { it.isNotBlank() },
                updatedAt = itemObj.optLong("updatedAt").takeIf { it > 0 },
            )
            val linesArr = root.optJSONArray("lines") ?: JSONArray()
            val lines = buildList {
                // 坏详情快照线路/剧集封顶（与 saveDetail 上限一致）
                for (i in 0 until minOf(linesArr.length(), 64)) {
                    val lo = linesArr.optJSONObject(i) ?: continue
                    val lineId = lo.optString("id")
                    val epsArr = lo.optJSONArray("episodes") ?: JSONArray()
                    val episodes = buildList {
                        for (j in 0 until minOf(epsArr.length(),
                            DETAIL_MAX_EPISODES)) {
                            val eo = epsArr.optJSONObject(j) ?: continue
                            val epId = eo.optString("episodeId")
                                .takeIf { it.isNotBlank() } ?: continue
                            add(Episode(
                                EpisodeRef(sourceId, rawId, lineId, epId),
                                eo.optString("name"), eo.optInt("index", j)))
                        }
                    }
                    add(PlayLine(lineId, lo.optString("name"), episodes))
                }
            }
            val detail = Detail(item,
                root.optString("description").takeIf { it.isNotBlank() }, lines)
            DetailSnapshot(detail, savedAt,
                root.optString("hash").ifBlank { detailHash(detail) })
        }.getOrNull()

    /** 落盘详情快照（IO 队列保序、原子写、超上限淘汰最旧）。 */
    fun saveDetail(context: Context, detail: Detail) {
        val totalEpisodes = detail.lines.sumOf { it.episodes.size }
        if (totalEpisodes > DETAIL_MAX_EPISODES) return
        val appContext = context.applicationContext
        ioExecutor.execute {
            pendingDeletes.remove(detail.item.ref.sourceId)
            runCatching {
                val linesArr = JSONArray()
                detail.lines.forEach { line ->
                    val epsArr = JSONArray()
                    line.episodes.forEach { ep ->
                        epsArr.put(JSONObject().apply {
                            put("episodeId", ep.ref.episodeId)
                            put("name", ep.name)
                            put("index", ep.index)
                        })
                    }
                    linesArr.put(JSONObject().apply {
                        put("id", line.id); put("name", line.name)
                        put("episodes", epsArr)
                    })
                }
                val root = JSONObject().apply {
                    put("sourceId", detail.item.ref.sourceId)
                    put("rawId", detail.item.ref.rawId)
                    put("savedAt", System.currentTimeMillis())
                    put("hash", detailHash(detail))
                    put("description", detail.description ?: "")
                    put("item", JSONObject().apply {
                        put("title", detail.item.title)
                        put("cover", detail.item.coverUrl ?: "")
                        put("type", detail.item.type.name)
                        put("subtitle", detail.item.subtitle ?: "")
                        put("updatedAt", detail.item.updatedAt ?: 0L)
                    })
                    put("lines", linesArr)
                }
                val f = detailFile(appContext,
                    detail.item.ref.sourceId, detail.item.ref.rawId)
                val tmp = File(f.parentFile,
                f.name + ".tmp-" + java.util.UUID.randomUUID())
                tmp.writeText(root.toString())
                if (!tmp.renameTo(f)) { f.writeText(root.toString()); tmp.delete() }
                // 容量上限：按修改时间淘汰最旧，防快照无限膨胀
                val files = detailDir(appContext).listFiles()
                    ?.filter { it.name.endsWith(".json") }
                    ?.sortedBy { it.lastModified() } ?: emptyList()
                if (files.size > DETAIL_MAX_FILES) {
                    files.take(files.size - DETAIL_MAX_FILES).forEach { it.delete() }
                }
                // 详情条目进本地索引，别名=简介摘要（P2-26）
                com.yueying.player.data.db.LocalSearchStore.indexItems(
                    appContext, listOf(detail.item),
                    com.yueying.player.data.db.LocalSearchStore.Origin.DETAIL,
                ) { detail.description ?: it.subtitle }
            }
        }
    }

    // ---------- 容量记账 / 一键清理 / 索引回填扫描（P2-26/27） ----------

    /** (列表快照字节, 文件数, 详情快照字节, 文件数)，IO 线程调用。 */
    fun stats(context: Context): LongArray {
        fun dirStats(dir: File): Pair<Long, Int> {
            val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }
                ?: emptyList()
            return files.sumOf { it.length() } to files.size
        }
        val (listBytes, listCount) = dirStats(File(context.filesDir, "snapshots"))
        val (detailBytes, detailCount) = dirStats(detailDir(context))
        return longArrayOf(listBytes, listCount.toLong(), detailBytes,
            detailCount.toLong())
    }

    /**
     * 一键清理全部快照（P2-27）：列表+详情文件、增量游标/软删除、
     * 本地索引派生行一并清；收藏/历史/源配置不动。IO 线程调用，
     * 返回清理前总字节。走 IO 队列与在途快照写保序，同步等待完成
     * （调用方已在 IO 线程，队列任务短）。
     */
    fun clearAll(context: Context): Long {
        val appContext = context.applicationContext
        val before = stats(appContext).let { it[0] + it[2] }
        val latch = java.util.concurrent.CountDownLatch(1)
        ioExecutor.execute {
            runCatching {
                File(appContext.filesDir, "snapshots").deleteRecursively()
                lastTouchAt.clear()
                // 游标/软删除全清：下次列表同步重新建游标（P1-14 口径）
                val wdb = com.yueying.player.data.db.AppDatabase
                    .get(appContext).openHelper.writableDatabase
                wdb.execSQL("DELETE FROM sync_cursors")
                wdb.execSQL("DELETE FROM deleted_items")
                com.yueying.player.data.db.LocalSearchStore.clearDerived(appContext)
            }
            latch.countDown()
        }
        latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
        return before
    }

    /**
     * 索引回填扫描（P2-26 首次本地搜索）：读全部列表/详情快照文件
     * 汇出条目（不看 TTL，索引是派生数据、过期快照条目仍可搜到后
     * 进详情刷新）。分类快照与默认快照同目录同为 *.json，一并扫入；
     * 同一条目出现在多个分类时按 (sourceId, rawId) 去重，文件按
     * 修改时间新→旧扫，保留最新一份的标题/封面。有界：单文件 2MB、
     * 每份列表 300 条、详情 500 份、总量封顶 [SCAN_MAX_ITEMS]。
     */
    fun scanAllItems(context: Context): List<Item> {
        val out = mutableListOf<Item>()
        val seen = HashSet<String>()
        fun offer(item: Item) {
            if (out.size >= SCAN_MAX_ITEMS) return
            if (seen.add(item.ref.sourceId + "\u001F" + item.ref.rawId)) out += item
        }
        runCatching {
            val dir = File(context.filesDir, "snapshots")
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() }
                ?.forEach { f ->
                    if (out.size >= SCAN_MAX_ITEMS) return@forEach
                    if (f.length() > MAX_FILE_BYTES) return@forEach
                    val root = runCatching { JSONObject(f.readText()) }
                        .getOrNull() ?: return@forEach
                    val sourceId = root.optString("sourceId")
                        .takeIf { it.isNotBlank() } ?: return@forEach
                    val arr = root.optJSONArray("items") ?: return@forEach
                    for (i in 0 until minOf(arr.length(), MAX_ITEMS)) {
                        val o = arr.optJSONObject(i) ?: continue
                        val rawId = o.optString("id")
                            .takeIf { it.isNotBlank() } ?: continue
                        val title = o.optString("title")
                            .takeIf { it.isNotBlank() } ?: continue
                        offer(Item(
                            ref = ItemRef(sourceId, rawId), title = title,
                            coverUrl = o.optString("cover")
                                .takeIf { it.isNotBlank() },
                            type = runCatching {
                                ContentType.valueOf(o.optString("type"))
                            }.getOrDefault(ContentType.VIDEO),
                            subtitle = o.optString("subtitle")
                                .takeIf { it.isNotBlank() },
                        ))
                    }
                }
            detailDir(context).listFiles()
                ?.filter { it.isFile && it.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() }
                ?.take(DETAIL_MAX_FILES)?.forEach { f ->
                    if (out.size >= SCAN_MAX_ITEMS) return@forEach
                    if (f.length() > MAX_FILE_BYTES) return@forEach
                    val root = runCatching { JSONObject(f.readText()) }
                        .getOrNull() ?: return@forEach
                    val sourceId = root.optString("sourceId")
                        .takeIf { it.isNotBlank() } ?: return@forEach
                    val rawId = root.optString("rawId")
                        .takeIf { it.isNotBlank() } ?: return@forEach
                    val itemObj = root.optJSONObject("item") ?: return@forEach
                    val title = itemObj.optString("title")
                        .takeIf { it.isNotBlank() } ?: return@forEach
                    offer(Item(
                        ref = ItemRef(sourceId, rawId), title = title,
                        coverUrl = itemObj.optString("cover")
                            .takeIf { it.isNotBlank() },
                        type = runCatching {
                            ContentType.valueOf(itemObj.optString("type"))
                        }.getOrDefault(ContentType.VIDEO),
                        subtitle = root.optString("description")
                            .takeIf { it.isNotBlank() }?.take(300)
                            ?: itemObj.optString("subtitle")
                                .takeIf { it.isNotBlank() },
                    ))
                }
        }
        return out
    }

}
