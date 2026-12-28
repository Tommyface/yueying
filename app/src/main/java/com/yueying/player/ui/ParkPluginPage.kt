package com.yueying.player.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.data.AppCache
import com.yueying.player.data.SnapshotStore
import com.yueying.player.data.source.GuardedAdapter
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.park.ParkIndexEntry
import com.yueying.player.data.source.park.ParkPlugins
import com.yueying.player.data.source.park.ParkRepo
import com.yueying.player.data.source.park.ParkRepos
import com.yueying.player.data.source.park.compareParkVersions
import com.yueying.player.data.source.park.isParkSourceId
import com.yueying.player.data.source.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Park 插件管理页（仅成人模式入口，普通模式不渲染）：
 * 插件仓收藏（名称+主页+index 持久化，预置官方仓，可增删）/
 * 点仓进入全屏插件列表（可搜索，逐个手动安装/更新，已装标记）/
 * 每仓「手动更新」（重拉 index，只列已装新版，逐个确认，绝不自动新增）/
 * 插件 URL 直装 / 已装列表卸载。
 * 安装前展示名称/版本/来源/域名/sha256/降级能力，用户确认后才落盘；
 * index 带 sha256 时 prepare 阶段先校验，不一致直接拒绝。
 */
@Composable
internal fun ParkPluginPage(
    context: Context,
    onClose: () -> Unit,
    adapters: List<SourceAdapter>,
    onAdaptersChanged: (List<SourceAdapter>) -> Unit,
    scope: CoroutineScope,
    // 发现页订阅抽屉点开某插件仓时直达其插件列表（拉 index 浏览，
    // 仍逐个手动安装）；消费后回调清掉，关页重开不重复直达
    initialBrowseRepoId: String? = null,
    onInitialBrowseConsumed: () -> Unit = {},
) {
    var url by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<ParkPlugins.PendingInstall?>(null) }
    var pendingFrom by remember { mutableStateOf<String?>(null) }
    var pendingInBrowse by remember { mutableStateOf(false) }
    var installed by remember {
        mutableStateOf<List<ParkPlugins.Installed>>(emptyList())
    }
    var repos by remember { mutableStateOf<List<ParkRepo>>(emptyList()) }
    var reposLoaded by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    var addName by remember { mutableStateOf("") }
    var addHomepage by remember { mutableStateOf("") }
    var addIndex by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<ParkRepo?>(null) }

    // 仓内插件全屏子页（浏览全部 / 只看可更新共用一页）
    var browseRepo by remember { mutableStateOf<ParkRepo?>(null) }
    var browseUpdateOnly by remember { mutableStateOf(false) }
    var browseQuery by remember { mutableStateOf("") }
    var browseMsg by remember { mutableStateOf<String?>(null) }
    var browseLoading by remember { mutableStateOf(false) }
    var browseGen by remember { mutableStateOf(0) }
    var indexCache by remember {
        mutableStateOf<Map<String, List<ParkIndexEntry>>>(emptyMap())
    }

    fun refreshInstalled() {
        scope.launch {
            installed = withContext(Dispatchers.IO) { ParkPlugins.load(context) }
        }
    }

    fun refreshRepos() {
        scope.launch {
            repos = withContext(Dispatchers.IO) { ParkRepos.load(context) }
            reposLoaded = true
        }
    }
    LaunchedEffect(Unit) { refreshInstalled(); refreshRepos() }

    fun refreshAdapters() {
        scope.launch {
            val fresh = withContext(Dispatchers.IO) {
                ParkPlugins.adapters(context).map { GuardedAdapter(it) }
            }
            val others = adapters.filterNot { isParkSourceId(it.manifest.id) }
            onAdaptersChanged(others + fresh)
            refreshInstalled()
        }
    }

    /** 下载+沙盒解析待确认（sha256/域名核对在确认页），不落盘。 */
    fun prepare(entryUrl: String, repo: String?, sha: String?,
        fromLabel: String, inBrowse: Boolean) {
        if (busy) return
        if (pending != null) {
            val text = "先确认或取消上方待安装插件，再选下一个"
            if (inBrowse) browseMsg = text else msg = text
            return
        }
        busy = true
        pendingFrom = fromLabel
        pendingInBrowse = inBrowse
        if (inBrowse) browseMsg = "下载并解析插件…" else msg = "下载并解析插件…"
        scope.launch {
            runCatchingCancellable {
                ParkPlugins.prepareInstall(context, entryUrl, repo, sha)
            }.onSuccess {
                // 下载期间用户可能已关子页：确认卡改回主页顶部展示，不丢失
                val showInBrowse = inBrowse && browseRepo != null
                pendingInBrowse = showInBrowse
                pending = it
                if (showInBrowse) browseMsg = null else msg = null
            }.onFailure {
                val text = "安装准备失败：${it.message ?: it.javaClass.simpleName}"
                if (inBrowse && browseRepo != null) browseMsg = text
                else msg = text
            }
            busy = false
        }
    }

    fun confirmPending() {
        val p = pending ?: return
        if (busy) return
        busy = true
        scope.launch {
            runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    ParkPlugins.confirmInstall(context, p)
                }
            }.onSuccess { inst ->
                // 新装/更新清缓存快照，防旧数据串新版（P1-10 同纪律）
                AppCache.invalidateSources(listOf(inst.manifest.sourceId))
                withContext(Dispatchers.IO) {
                    SnapshotStore.delete(context,
                        listOf(inst.manifest.sourceId))
                }
                pending = null
                val text = (if (p.isUpdate) "已更新 " else "已安装 ") +
                    "${inst.manifest.name} v${inst.manifest.version}" +
                    "，在成人模式源列表中选择使用"
                msg = text; browseMsg = text
                refreshAdapters()
            }.onFailure {
                val text = "安装失败：${it.message ?: it.javaClass.simpleName}"
                msg = text; browseMsg = text
            }
            busy = false
        }
    }

    /** 重拉某仓 index（浏览与手动更新都拉新，不吃旧缓存做决定）。 */
    fun fetchRepoIndex(repo: ParkRepo, updateOnly: Boolean) {
        val gen = ++browseGen
        browseLoading = true
        browseMsg = if (updateOnly) "拉取 index 并比对已装版本…"
            else "拉取仓库索引…"
        scope.launch {
            runCatchingCancellable { ParkPlugins.fetchIndex(repo.indexUrl) }
                .onSuccess { entries ->
                    indexCache = indexCache + (repo.id to entries)
                    if (gen == browseGen && browseRepo?.id == repo.id) {
                        browseMsg = if (updateOnly) {
                            val n = ParkRepos.updatableEntries(entries,
                                installed.associate {
                                    it.manifest.key to it.manifest.version
                                }).size
                            if (n == 0) "已装插件均为最新" +
                                "（只比对已装，未装插件不会自动新增）"
                            else "发现 $n 个可更新，逐个确认（不自动新增）"
                        } else {
                            "共 ${entries.size} 个插件，逐个手动安装/更新" +
                                "（不会批量或自动安装）"
                        }
                    }
                }
                .onFailure {
                    if (gen == browseGen && browseRepo?.id == repo.id) {
                        browseMsg = "拉取 index 失败：" +
                            (it.message ?: it.javaClass.simpleName) +
                            if (indexCache.containsKey(repo.id))
                                "（下方为上次拉取结果）" else ""
                    }
                }
            if (gen == browseGen) browseLoading = false
        }
    }

    fun openRepo(repo: ParkRepo, updateOnly: Boolean) {
        if (busy) return
        if (pending != null) {
            msg = "先确认或取消上方待安装插件，再打开插件仓"
            return
        }
        browseRepo = repo
        browseUpdateOnly = updateOnly
        browseQuery = ""
        fetchRepoIndex(repo, updateOnly)
    }

    LaunchedEffect(reposLoaded, initialBrowseRepoId) {
        val id = initialBrowseRepoId ?: return@LaunchedEffect
        if (!reposLoaded) return@LaunchedEffect
        onInitialBrowseConsumed()
        repos.firstOrNull { it.id == id }?.let { openRepo(it, false) }
    }

    fun closeBrowse() {
        browseRepo = null
        browseQuery = ""
        browseMsg = null
        browseLoading = false
        browseGen++ // 迟到的拉取结果不再改本页提示（缓存仍按仓写入）
        // 子页里待确认的安装回到主页顶部展示，不丢确认机会
        if (pending != null) pendingInBrowse = false
    }

    fun addRepo() {
        if (busy || addIndex.isBlank()) return
        busy = true; msg = "保存插件仓…"
        scope.launch {
            runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    ParkRepos.add(context, addName, addHomepage, addIndex)
                }
            }.onSuccess { repo ->
                repos = withContext(Dispatchers.IO) { ParkRepos.load(context) }
                reposLoaded = true
                addName = ""; addHomepage = ""; addIndex = ""
                showAdd = false
                msg = "已保存插件仓「${repo.name}」，点仓卡浏览插件，" +
                    "或点「手动更新」比对已装版本"
            }.onFailure {
                msg = "保存插件仓失败：${it.message ?: it.javaClass.simpleName}"
            }
            busy = false
        }
    }

    fun restoreOfficial() {
        if (busy) return
        busy = true
        scope.launch {
            runCatchingCancellable {
                withContext(Dispatchers.IO) { ParkRepos.restoreOfficial(context) }
            }.onSuccess { repo ->
                repos = withContext(Dispatchers.IO) { ParkRepos.load(context) }
                reposLoaded = true
                msg = "已恢复官方仓「${repo.name}」"
            }.onFailure {
                msg = "恢复官方仓失败：${it.message ?: it.javaClass.simpleName}"
            }
            busy = false
        }
    }

    fun deleteRepo(repo: ParkRepo) {
        if (busy) return
        busy = true
        scope.launch {
            runCatchingCancellable {
                withContext(Dispatchers.IO) { ParkRepos.remove(context, repo.id) }
            }.onSuccess {
                repos = withContext(Dispatchers.IO) { ParkRepos.load(context) }
                reposLoaded = true
                indexCache = indexCache - repo.id
                if (browseRepo?.id == repo.id) closeBrowse()
                pendingDelete = null
                msg = "已删除插件仓「${repo.name}」" +
                    "（已装插件不受影响，仍可在下方卸载）"
            }.onFailure {
                msg = "删除插件仓失败：${it.message ?: it.javaClass.simpleName}"
            }
            busy = false
        }
    }

    minePage("插件源（Park）", onClose, isTop = browseRepo == null) {
        Column {
            Text(
                "JS 插件在隔离 WebView 中运行，只能访问其声明域名；" +
                    "插件源只出现在成人模式。插件仓只保存书签，" +
                    "不会自动安装或更新；安装前请核对名称、版本、域名与 sha256。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))

            pending?.takeIf { !pendingInBrowse }?.let { p ->
                ParkPendingConfirm(p, pendingFrom, busy,
                    onConfirm = { confirmPending() },
                    onCancel = { pending = null })
            }

            MineGroupLabel("插件仓（点仓卡看全部插件）")
            if (!reposLoaded) {
                MineInfoRow("加载插件仓…")
            } else if (repos.isEmpty()) {
                MineInfoRow("暂无插件仓",
                    subtitle = "可恢复官方仓，或添加自定义仓保存保留")
            }
            repos.forEach { repo ->
                ParkRepoCard(
                    repo = repo,
                    installedFromCount = installed.count {
                        it.repoUrl == repo.indexUrl
                    },
                    busy = busy,
                    onBrowse = { openRepo(repo, updateOnly = false) },
                    onManualUpdate = { openRepo(repo, updateOnly = true) },
                    onHomepage = {
                        repo.homepage?.let { home ->
                            runCatching {
                                context.startActivity(Intent(
                                    Intent.ACTION_VIEW, Uri.parse(home)))
                            }.onFailure { msg = "无法打开主页链接" }
                        }
                    },
                    onDelete = { pendingDelete = repo },
                )
            }

            pendingDelete?.let { repo ->
                MineInfoRow(
                    title = "确认删除插件仓「${repo.name}」？",
                    subtitle = "只删书签，不卸载已装插件" +
                        if (repo.builtin) "；官方仓删后不再预置，可点「恢复官方仓」找回"
                        else "",
                    selected = true,
                )
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MineGoldPill("确认删除", enabled = !busy) { deleteRepo(repo) }
                    MineGlassPill("取消", enabled = !busy) { pendingDelete = null }
                }
            }

            Row(Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MineGlassPill(if (showAdd) "收起添加" else "添加自定义仓",
                    enabled = !busy) { showAdd = !showAdd }
                if (reposLoaded && repos.none { ParkRepos.isOfficial(it) }) {
                    MineGlassPill("恢复官方仓", enabled = !busy) {
                        restoreOfficial()
                    }
                }
            }
            if (showAdd) {
                Spacer(Modifier.height(10.dp))
                GlassTextField(addName, { addName = it },
                    placeholder = { Text("仓名称（可选，空则按域名）") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                GlassTextField(addHomepage, { addHomepage = it },
                    placeholder = { Text("主页链接 https://…（可选）") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                GlassTextField(addIndex, { addIndex = it },
                    placeholder = { Text("index 链接 https://…/index.json") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                    MineGoldPill("保存插件仓",
                        enabled = !busy && addIndex.isNotBlank()) { addRepo() }
                }
                Text("保存只记书签，不拉取、不安装；之后点仓卡浏览，" +
                    "或点「手动更新」比对已装插件。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, start = 2.dp))
            }

            MineGroupLabel("插件 URL 安装")
            Row(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassTextField(url, { url = it },
                    placeholder = { Text("https://…/plugin.js") },
                    singleLine = true, modifier = Modifier.weight(1f))
                MineGoldPill("解析", enabled = !busy && url.isNotBlank()) {
                    prepare(url.trim(), null, null, "URL 直装", inBrowse = false)
                }
            }

            MineGroupLabel("已安装插件")
            if (installed.isEmpty()) {
                MineInfoRow("暂无插件",
                    subtitle = "点上方插件仓浏览安装，或用 URL 直装")
            }
            installed.forEach { inst ->
                val origin = when {
                    inst.repoUrl == null -> "URL 直装"
                    else -> repos.firstOrNull { it.indexUrl == inst.repoUrl }
                        ?.let { "来自「${it.name}」" } ?: "来源仓未收藏"
                }
                MineInfoRow(
                    title = "${inst.manifest.name} v${inst.manifest.version}",
                    subtitle = origin + " · " +
                        inst.manifest.domains.joinToString("、") +
                        if (inst.manifest.degraded.isNotEmpty())
                            " · 降级：${inst.manifest.degraded.joinToString("、")}"
                        else "",
                    detail = "卸载",
                    onClick = {
                        if (busy) return@MineInfoRow
                        busy = true
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                ParkPlugins.remove(context, inst.manifest.key)
                            }
                            AppCache.invalidateSources(
                                listOf(inst.manifest.sourceId))
                            msg = "已卸载 ${inst.manifest.name}"
                            refreshAdapters()
                            busy = false
                        }
                    },
                )
            }
            Text("更新已装插件：在对应插件仓点「手动更新」，逐个确认；" +
                "不会自动新增未装插件。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 2.dp))

            msg?.let {
                Text(it, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 12.dp, start = 2.dp))
            }
        }
    }

    // 点仓进入的全屏子页：全部插件（可搜索）/ 手动更新（只列已装新版）
    browseRepo?.let { repo ->
        val entries = indexCache[repo.id]
        val installedVersions = installed.associate {
            it.manifest.key to it.manifest.version
        }
        val updatable = entries?.let {
            ParkRepos.updatableEntries(it, installedVersions)
        } ?: emptyList()
        minePage(
            title = (if (browseUpdateOnly) "手动更新 · " else "") +
                repo.name.take(18),
            onClose = { closeBrowse() },
            isTop = true,
        ) {
            Column {
                Text(repo.name + (if (repo.builtin) " · 官方仓" else ""),
                    fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    listOfNotNull(
                        repo.homepage?.let { "主页 $it" },
                        "index ${repo.indexUrl}",
                    ).joinToString("\n"),
                    fontSize = 12.sp, maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp))
                Text(
                    if (browseUpdateOnly)
                        "重新拉取 index 后只列出已装且有新版的插件，" +
                            "逐个确认更新；未装插件绝不自动新增。"
                    else
                        "本仓全部插件源，逐个手动选择安装/更新；" +
                            "已装会标记，不会批量或自动安装。",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp))
                Spacer(Modifier.height(10.dp))

                pending?.takeIf { pendingInBrowse }?.let { p ->
                    ParkPendingConfirm(p, pendingFrom, busy,
                        onConfirm = { confirmPending() },
                        onCancel = { pending = null })
                }

                Row(Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassTextField(browseQuery, { browseQuery = it },
                        placeholder = { Text("搜索名称 / 标识 / 简介") },
                        singleLine = true, modifier = Modifier.weight(1f))
                    MineGlassPill("刷新",
                        enabled = !busy && !browseLoading) {
                        fetchRepoIndex(repo, browseUpdateOnly)
                    }
                }
                Spacer(Modifier.height(10.dp))

                when {
                    entries == null && browseLoading ->
                        MineInfoRow("拉取仓库索引…",
                            subtitle = repo.indexUrl)
                    entries == null ->
                        MineInfoRow("尚未拉取到索引",
                            subtitle = "检查网络后点「刷新」重试")
                    else -> {
                        val base = if (browseUpdateOnly) updatable
                        else entries.sortedWith(
                            compareBy<ParkIndexEntry> { entry ->
                                val cur = installedVersions[entry.key]
                                when {
                                    cur != null && compareParkVersions(
                                        entry.version, cur) > 0 -> 0
                                    cur == null -> 1
                                    else -> 2
                                }
                            }.thenBy { it.name.lowercase() })
                        val query = browseQuery.trim()
                        val filtered = if (query.isEmpty()) base
                        else base.filter { entry ->
                            entry.name.contains(query, ignoreCase = true) ||
                                entry.key.contains(query, ignoreCase = true) ||
                                (entry.type?.contains(
                                    query, ignoreCase = true) == true) ||
                                (entry.category?.contains(
                                    query, ignoreCase = true) == true) ||
                                (entry.description?.contains(
                                    query, ignoreCase = true) == true)
                        }
                        Text(
                            "共 ${entries.size} 个插件 · 已装 " +
                                "${entries.count { it.key in installedVersions }}" +
                                " · 可更新 ${updatable.size}" +
                                (if (query.isNotEmpty())
                                    " · 筛选 ${filtered.size}" else ""),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 2.dp, bottom = 8.dp))
                        if (filtered.isEmpty()) {
                            MineInfoRow(
                                when {
                                    query.isNotEmpty() -> "无匹配插件"
                                    browseUpdateOnly -> "已装插件均为最新"
                                    else -> "本仓暂无插件"
                                },
                                subtitle = when {
                                    query.isNotEmpty() -> "换个关键词试试"
                                    browseUpdateOnly ->
                                        "本仓 index 中没有已装插件的新版" +
                                            "（未装插件不会自动新增）"
                                    else -> "index 中没有可用插件条目"
                                })
                        }
                        filtered.forEach { entry ->
                            val inst = installed.firstOrNull {
                                it.manifest.key == entry.key
                            }
                            ParkEntryRow(
                                entry = entry,
                                installedVersion = inst?.manifest?.version,
                                note = if (inst != null &&
                                    inst.repoUrl != repo.indexUrl)
                                    "当前来源：" +
                                        (if (inst.repoUrl == null) "URL 直装"
                                        else "其他插件仓") +
                                        "，更新后来源切换为本仓"
                                else null,
                                enabled = !busy && !browseLoading,
                                onAction = {
                                    prepare(entry.url, repo.indexUrl,
                                        entry.sha256, repo.name,
                                        inBrowse = true)
                                },
                            )
                        }
                    }
                }

                browseMsg?.let {
                    Text(it, fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 12.dp, start = 2.dp))
                }
            }
        }
    }
}

/** 安装/更新确认卡：名称/版本/来源/域名/sha256/降级能力核对后才落盘。 */
@Composable
private fun ParkPendingConfirm(
    pending: ParkPlugins.PendingInstall,
    fromLabel: String?,
    busy: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    MineGroupLabel(if (pending.isUpdate) "确认更新插件" else "确认安装插件")
    MineInfoRow(
        title = "${pending.manifest.name} v${pending.manifest.version}" +
            (pending.oldVersion?.let { "（当前 v$it）" } ?: ""),
        subtitle = "来源 ${fromLabel ?: "插件仓"} · 类型 ${pending.manifest.type}" +
            "\n域名 " + pending.manifest.domains.joinToString("、") +
            "\nsha256 ${pending.sha256}" +
            (if (pending.manifest.degraded.isNotEmpty())
                "\n降级（MVP 未实现）：${pending.manifest.degraded.joinToString("、")}"
            else ""),
        subtitleMaxLines = 6,
        selected = true,
    )
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MineGoldPill(if (pending.isUpdate) "确认更新" else "确认安装",
            enabled = !busy) { onConfirm() }
        MineGlassPill("取消", enabled = !busy) { onCancel() }
    }
}

/** 插件仓卡：点卡浏览全部插件；手动更新/主页/删除为卡内按钮。 */
@Composable
private fun ParkRepoCard(
    repo: ParkRepo,
    installedFromCount: Int,
    busy: Boolean,
    onBrowse: () -> Unit,
    onManualUpdate: () -> Unit,
    onHomepage: () -> Unit,
    onDelete: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(bottom = 8.dp)
            .glassSurface(RoundedCornerShape(16.dp))
            .clickable(enabled = !busy) { onBrowse() }
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(Modifier.fillMaxWidth()) {
            Text(repo.name + (if (repo.builtin) " · 官方" else ""),
                fontSize = 14.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            Text("全部插件 ›", fontSize = 12.sp, color = scheme.primary,
                modifier = Modifier.padding(start = 10.dp))
        }
        repo.homepage?.let {
            Text("主页 $it", fontSize = 12.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 3.dp))
        }
        Text("index ${repo.indexUrl}", fontSize = 12.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp))
        if (installedFromCount > 0) {
            Text("已装插件 $installedFromCount 个来自本仓",
                fontSize = 12.sp, color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp))
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MineGoldPill("浏览插件", enabled = !busy) { onBrowse() }
            MineGlassPill("手动更新", enabled = !busy) { onManualUpdate() }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (repo.homepage != null) {
                MineGlassPill("主页", enabled = !busy) { onHomepage() }
            }
            MineGlassPill("删除仓", enabled = !busy) { onDelete() }
        }
    }
}

/** 仓内插件行：未装可安装、有新版可更新、已装最新/仓内较旧只标记不降级。 */
@Composable
private fun ParkEntryRow(
    entry: ParkIndexEntry,
    installedVersion: String?,
    note: String?,
    enabled: Boolean,
    onAction: () -> Unit,
) {
    val cmp = installedVersion?.let { compareParkVersions(entry.version, it) }
    val actionable = installedVersion == null || (cmp ?: 0) > 0
    val status = when {
        installedVersion == null -> "未安装"
        (cmp ?: 0) > 0 -> "已装 v$installedVersion → 可更新到 v${entry.version}"
        cmp == 0 -> "已安装 v$installedVersion（最新）"
        else -> "已安装 v$installedVersion（仓内版本较旧，不降级）"
    }
    MineInfoRow(
        title = "${entry.name} v${entry.version}",
        subtitle = listOfNotNull(
            entry.description ?: entry.key,
            listOfNotNull(
                entry.type?.let { "类型 $it" },
                entry.category?.let { "分类 $it" },
                if (entry.metadataOnly) "仅元数据" else null,
                if (!entry.hostSupported)
                    "宿主暂不支持此类型，安装后降级" else null,
            ).joinToString(" · ").takeIf { it.isNotEmpty() },
            status,
            note,
        ).joinToString("\n"),
        detail = when {
            installedVersion == null -> "安装"
            (cmp ?: 0) > 0 -> "更新"
            else -> "已安装"
        },
        selected = installedVersion != null && (cmp ?: 0) > 0,
        subtitleMaxLines = 4,
        onClick = if (actionable && enabled) onAction else null,
    )
}
