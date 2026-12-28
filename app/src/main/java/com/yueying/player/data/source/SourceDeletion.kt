package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.data.safeString
import com.yueying.player.domain.model.SourceManifest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest

/**
 * 统一源删除的持久化层（任务C）：三类「删了不能自己回来」的记录——
 * 1) 内置源禁用名单：内置源删不掉 assets 清单，删除=记入名单，
 *    [SourceRegistry] 构建时过滤（安全模式同样过滤，不因安全模式
 *    把已删内置源放回来）；管理页「已删除内置源」可逐个恢复。
 * 2) TVBox 单站黑名单：按「订阅 URL 哈希 + 站 id」记，刷新订阅
 *    提取/读缓存时过滤，刷新后不回来；同站出现在别的订阅不受影响。
 * 3) TVBox 整订阅删除标记：记被删订阅 URL 哈希，清缓存后启动
 *    自动刷新不再导入；用户在订阅管理显式切换/重新导入该订阅
 *    （[TvBoxImport.setCurrent]）即清除标记恢复。
 * 手动源/导入列表/本地规则源/Park 插件是物理删除（各自 remove），
 * 不在此记账。全部存 SharedPreferences「source_deletion」，值用
 * JSON 数组字符串 + safeString 容错读（异型/损坏只丢该项不崩）；
 * 删除类写入用 commit 落盘，防进程被杀后已删源复活。调用方
 * 尽量在 IO 线程执行（UI 删除走 IO 协程）。
 */
object SourceDeletion {
    private const val PREFS = "source_deletion"
    private const val KEY_BUILTIN = "disabled_builtin"
    private const val KEY_TVBOX_BLACKLIST = "tvbox_blacklist"
    private const val KEY_TVBOX_DELETED_SUB = "tvbox_deleted_sub"
    private const val MAX_ENTRIES = 2000

    /** 外部源 id 前缀：禁用名单只收内置源 id，防分类误判把外部源
     *  写进名单（写了也过滤不掉，只会留垃圾记录）。 */
    private val EXTERNAL_PREFIXES =
        listOf("custom-", "tvbox-", "park-", "playlist-", "localrule-")

    private val lock = Any()

    // ---------- 内置源禁用名单 ----------

    fun disabledBuiltinIds(context: Context): Set<String> =
        readSet(context, KEY_BUILTIN)

    fun disableBuiltin(context: Context, id: String) {
        if (id.isBlank() || EXTERNAL_PREFIXES.any { id.startsWith(it) }) return
        synchronized(lock) {
            writeSet(context, KEY_BUILTIN, disabledBuiltinIds(context) + id)
        }
    }

    fun restoreBuiltin(context: Context, id: String) {
        synchronized(lock) {
            writeSet(context, KEY_BUILTIN, disabledBuiltinIds(context) - id)
        }
    }

    // ---------- TVBox 单站黑名单 ----------

    /** 黑名单键：订阅 URL 只存哈希（自定义订阅可能带 token），
     *  与站 id 组合，删 A 订阅的站不影响 B 订阅同 id 站。 */
    fun tvBoxSiteKey(subscriptionUrl: String, siteId: String): String =
        sha256Hex(subscriptionUrl.trim()).take(16) + ":" + siteId

    fun tvBoxBlacklist(context: Context): Set<String> =
        readSet(context, KEY_TVBOX_BLACKLIST)

    fun blacklistTvBoxSite(context: Context, subscriptionUrl: String, siteId: String) {
        if (!siteId.startsWith("tvbox-")) return
        synchronized(lock) {
            writeSet(context, KEY_TVBOX_BLACKLIST,
                tvBoxBlacklist(context) + tvBoxSiteKey(subscriptionUrl, siteId))
        }
    }

    /** 过滤某订阅下已被单删的站（读缓存/刷新提取/备份恢复共用）。 */
    fun filterTvBoxSites(
        context: Context, subscriptionUrl: String,
        manifests: List<SourceManifest>,
    ): List<SourceManifest> {
        if (manifests.isEmpty()) return manifests
        val blacklist = tvBoxBlacklist(context)
        if (blacklist.isEmpty()) return manifests
        return manifests.filterNot {
            tvBoxSiteKey(subscriptionUrl, it.id) in blacklist
        }
    }

    // ---------- TVBox 整订阅删除 ----------

    fun isTvBoxSubscriptionDeleted(context: Context, subscriptionUrl: String): Boolean {
        val marked = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY_TVBOX_DELETED_SUB, null) ?: return false
        return marked == sha256Hex(subscriptionUrl.trim())
    }

    fun markTvBoxSubscriptionDeleted(context: Context, subscriptionUrl: String) {
        synchronized(lock) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_TVBOX_DELETED_SUB,
                    sha256Hex(subscriptionUrl.trim()))
                .commit()
        }
    }

    /** 显式切换/重新导入该订阅时清除删除标记（只清命中的那条）。 */
    fun clearTvBoxSubscriptionDeleted(context: Context, subscriptionUrl: String) {
        synchronized(lock) {
            if (isTvBoxSubscriptionDeleted(context, subscriptionUrl)) {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_TVBOX_DELETED_SUB).apply()
            }
        }
    }

    /** 安全模式一键清缓存恢复默认订阅时无条件清标记（单站黑名单
     *  与内置禁用名单是逐源显式删除，不在此清除）。 */
    fun clearTvBoxSubscriptionDeletedAny(context: Context) {
        synchronized(lock) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_TVBOX_DELETED_SUB).apply()
        }
    }

    // ---------- 底层读写 ----------

    private fun readSet(context: Context, key: String): Set<String> =
        runCatching {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .safeString(key, null) ?: return emptySet()
            Json.parseToJsonElement(raw).jsonArray
                .mapNotNull { it.jsonPrimitive.contentOrNull }
                .filter { it.isNotBlank() }
                .take(MAX_ENTRIES)
                .toSet()
        }.getOrDefault(emptySet())

    private fun writeSet(context: Context, key: String, values: Set<String>) {
        val arr: JsonArray = buildJsonArray {
            values.sorted().take(MAX_ENTRIES).forEach { add(JsonPrimitive(it)) }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(key, arr.toString()).commit()
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
