package com.yueying.player.data.source.park

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.net.URI
import java.util.UUID

/**
 * Park 插件仓收藏（成人限定页内使用，普通模式不渲染、不出现名称）：
 * 名称 + 主页链接 + index.json 链接持久化到 filesDir/park_repos.json，
 * 原子写（tmp+rename，覆盖前轮转 .bak）+ 逐条容错读，与 CustomSources 同纪律。
 *
 * 预置官方仓只在「从未保存过」时种子写入一次：用户删除官方仓后文件里
 * 仍有记录（哪怕仓列表为空），不会复活；删后可从管理页「恢复官方仓」
 * 或手动重新添加。主文件损坏回退 .bak 并自愈主文件；两份都损坏时
 * 只在内存回退官方仓、不覆盖损坏文件，等用户下一次增删再落盘。
 *
 * 仓只是书签：保存不拉网络、不自动安装/更新任何插件。浏览与手动更新
 * 都由用户点按触发，安装/更新逐个走 ParkPlugins.prepareInstall
 * （https、限大小、index 带 sha256 时校验、沙盒读 manifest）+
 * 用户确认域名/sha256 后 confirmInstall，绝不自动新增。
 */
data class ParkRepo(
    val id: String,
    val name: String,
    /** 主页链接（https，可空：自定义仓未填时为 null）。 */
    val homepage: String?,
    /** index.json 链接（https，拉取与已装插件 repoUrl 对照都用它）。 */
    val indexUrl: String,
    /** 是否官方仓（仅当 index 与官方 index 完全一致时为 true，防伪造标记）。 */
    val builtin: Boolean,
)

object ParkRepos {
    const val OFFICIAL_NAME = "Hentai-Park（官方）"
    const val OFFICIAL_HOMEPAGE = "https://github.com/twobirdsfly/Hentai-Park"
    const val OFFICIAL_INDEX =
        "https://raw.githubusercontent.com/twobirdsfly/Hentai-Park/main/assets/sources/index.json"

    private const val FILE = "park_repos.json"
    private const val MAX_REPOS = 50
    private const val MAX_FILE_BYTES = 256 * 1024
    private val lock = Any()

    fun official(): ParkRepo = ParkRepo(
        id = repoId(OFFICIAL_INDEX), name = OFFICIAL_NAME,
        homepage = OFFICIAL_HOMEPAGE, indexUrl = OFFICIAL_INDEX, builtin = true,
    )

    fun isOfficial(repo: ParkRepo): Boolean = repo.indexUrl == OFFICIAL_INDEX

    /**
     * 读全部插件仓（官方/自定义同表，顺序即保存顺序，官方种子在首位）。
     * 首次使用（主/.bak 都不存在）种子写入官方仓；写失败也不阻断，
     * 本次先返回官方仓，下次增删时再落盘。
     */
    fun load(context: Context): List<ParkRepo> = synchronized(lock) {
        loadLocked(context)
    }

    private fun loadLocked(context: Context): List<ParkRepo> {
        val main = File(context.filesDir, FILE)
        val bak = File(context.filesDir, "$FILE.bak")
        parseFile(main)?.let { return it }
        parseFile(bak)?.let { recovered ->
            // 主文件损坏/缺失但备份完好：自愈主文件（save 只在主文件
            // 可解析时才轮转 .bak，不会覆盖这份好备份）
            runCatching { saveLocked(context, recovered) }
            return recovered
        }
        if (!main.exists() && !bak.exists()) {
            val seed = listOf(official())
            runCatching { saveLocked(context, seed) }
            return seed
        }
        // 两份都损坏：内存回退官方仓，不覆盖损坏文件（保留现场，
        // 用户增删仓时 save 会以当前列表为准重新落盘）
        return listOf(official())
    }

    /**
     * 添加自定义仓并落盘，返回保存后的仓。名称可空（按 index 域名推导，
     * 官方 index 自动用官方名）；主页可空（官方 index 自动补官方主页）。
     * index/主页须为 https 公网域名链接（拒 userinfo、非 443 端口、
     * IP/localhost/.local），index 重复（归一化后相同）拒绝。
     * 校验失败抛 IllegalArgumentException、写盘失败抛 IllegalStateException，
     * 消息均可直接展示。不拉网络验证 index 内容，浏览/更新时再报错。
     */
    fun add(
        context: Context, nameInput: String,
        homepageInput: String, indexInput: String,
    ): ParkRepo {
        val indexUrl = normalizeHttpsUrl(indexInput, "index 链接")
        val homepage = homepageInput.trim().takeIf { it.isNotEmpty() }
            ?.let { normalizeHttpsUrl(it, "主页链接") }
            ?: if (indexUrl == OFFICIAL_INDEX) OFFICIAL_HOMEPAGE else null
        val name = sanitizeName(nameInput) ?: when {
            indexUrl == OFFICIAL_INDEX -> OFFICIAL_NAME
            else -> runCatching { URI(indexUrl).host }.getOrNull() ?: "插件仓"
        }
        synchronized(lock) {
            val current = loadLocked(context)
            if (current.any { it.indexUrl == indexUrl }) {
                throw IllegalArgumentException("该插件仓已存在（index 链接相同）")
            }
            if (current.size >= MAX_REPOS) {
                throw IllegalArgumentException("插件仓数量已达上限（$MAX_REPOS 个）")
            }
            var id = repoId(indexUrl)
            var suffix = 2
            while (current.any { it.id == id }) id = "${repoId(indexUrl)}-${suffix++}"
            val repo = ParkRepo(id, name, homepage, indexUrl,
                builtin = indexUrl == OFFICIAL_INDEX)
            saveLocked(context, current + repo)
            return repo
        }
    }

    /** 恢复官方仓（已存在时抛 IllegalArgumentException，消息可展示）。 */
    fun restoreOfficial(context: Context): ParkRepo =
        add(context, OFFICIAL_NAME, OFFICIAL_HOMEPAGE, OFFICIAL_INDEX)

    /**
     * 删除插件仓（官方仓同样可删，删后不自动复活）。
     * 只删书签：不卸载已装插件、不改已装插件的来源记录。
     * 返回是否真的删掉了一条。
     */
    fun remove(context: Context, id: String): Boolean = synchronized(lock) {
        val current = loadLocked(context)
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return@synchronized false
        saveLocked(context, next)
        true
    }

    /**
     * 手动更新比对（纯逻辑）：index 中 key 已装且版本高于已装版本的条目。
     * 只含已装插件，绝不把未装条目混进更新列表；逐个确认由 UI 走
     * prepare/confirm，本函数不下载、不落盘。
     */
    fun updatableEntries(
        index: List<ParkIndexEntry>,
        installedVersions: Map<String, String>,
    ): List<ParkIndexEntry> = index.filter { entry ->
        val installed = installedVersions[entry.key] ?: return@filter false
        compareParkVersions(entry.version, installed) > 0
    }.sortedBy { it.name.lowercase() }

    // ---- 内部：解析 / 归一化 / 原子写 ----

    private fun repoId(indexUrl: String): String =
        "repo-" + parkSha256Hex(indexUrl.toByteArray(Charsets.UTF_8)).take(16)

    private fun sanitizeName(raw: String): String? =
        raw.filter { !it.isISOControl() }.trim().take(40)
            .takeIf { it.isNotEmpty() }

    /**
     * https 链接归一化：scheme/host 小写、剥 fragment、去默认端口；
     * 拒 userinfo、非 443 端口、IP 直连、localhost/.local、无点域名。
     * 路径与查询原样保留（大小写/百分号编码不动，GitHub raw 路径敏感）。
     */
    internal fun normalizeHttpsUrl(raw: String, label: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) throw IllegalArgumentException("${label}不能为空")
        if (clean.length > 2048) throw IllegalArgumentException("${label}过长")
        if (clean.any { it <= ' ' || it.isISOControl() }) {
            throw IllegalArgumentException("${label}含有非法字符")
        }
        val uri = runCatching { URI(clean) }.getOrNull()
            ?: throw IllegalArgumentException("${label}不是有效链接")
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw IllegalArgumentException("${label}必须是 https 链接")
        }
        if (uri.userInfo != null) {
            throw IllegalArgumentException("${label}不能带账号信息")
        }
        val host = uri.host?.lowercase()?.trimEnd('.')
            ?: throw IllegalArgumentException("${label}缺少域名")
        if (host == "localhost" || host.endsWith(".local") ||
            host.all { it.isDigit() || it == '.' } || ':' in host ||
            '.' !in host
        ) {
            throw IllegalArgumentException("${label}域名无效（须为公网域名）")
        }
        val port = uri.port
        if (port > 0 && port != 443) {
            throw IllegalArgumentException("${label}端口无效（仅支持 443）")
        }
        val path = uri.rawPath ?: ""
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        return "https://$host$path$query"
    }

    /**
     * 解析仓文件：缺失/超大/结构不对返回 null（调用方回退 .bak/种子）；
     * 空列表是合法结果（用户删光了仓），与损坏严格区分，不触发复活。
     * 逐条容错：单条链接无效只丢该条；builtin 只认官方 index。
     */
    private fun parseFile(f: File): List<ParkRepo>? = runCatching {
        if (!f.exists() || f.length() > MAX_FILE_BYTES) return null
        val root = Json.parseToJsonElement(f.readText()).jsonObject
        val arr = root["repos"] as? JsonArray ?: return null
        arr.mapNotNull { el ->
            runCatching {
                val o = el as? JsonObject ?: return@runCatching null
                fun s(k: String) = o[k]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() }
                val indexUrl = s("indexUrl")
                    ?.let { runCatching { normalizeHttpsUrl(it, "index 链接") }
                        .getOrNull() }
                    ?: return@runCatching null
                val homepage = s("homepage")
                    ?.let { runCatching { normalizeHttpsUrl(it, "主页链接") }
                        .getOrNull() }
                val name = s("name")?.let { sanitizeName(it) } ?: when {
                    indexUrl == OFFICIAL_INDEX -> OFFICIAL_NAME
                    else -> URI(indexUrl).host ?: "插件仓"
                }
                val id = s("id")?.takeIf {
                    it.matches(Regex("^[A-Za-z0-9_-]{1,64}$"))
                } ?: repoId(indexUrl)
                ParkRepo(id, name, homepage, indexUrl,
                    builtin = indexUrl == OFFICIAL_INDEX)
            }.getOrNull()
        }.distinctBy { it.indexUrl }.distinctBy { it.id }.take(MAX_REPOS)
    }.getOrNull()

    /** 原子写（tmp+rename）；失败抛 IllegalStateException，调用方如实报失败。 */
    private fun saveLocked(context: Context, repos: List<ParkRepo>) {
        val root = buildJsonObject {
            put("version", 1)
            put("repos", buildJsonArray {
                repos.forEach { repo ->
                    add(buildJsonObject {
                        put("id", repo.id)
                        put("name", repo.name)
                        repo.homepage?.let { put("homepage", it) }
                        put("indexUrl", repo.indexUrl)
                        put("builtin", repo.builtin)
                    })
                }
            })
        }
        val f = File(context.filesDir, FILE)
        // 覆盖前把可解析的现版轮转 .bak（主文件已损坏时不覆盖好备份）
        if (parseFile(f) != null) runCatching {
            f.copyTo(File(context.filesDir, "$FILE.bak"), overwrite = true)
        }
        val tmp = File(context.filesDir, "$FILE.tmp-" + UUID.randomUUID())
        try {
            tmp.writeText(root.toString())
            if (!tmp.renameTo(f)) {
                f.writeText(root.toString()); tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw IllegalStateException("保存插件仓失败：${e.message}", e)
        }
    }
}
