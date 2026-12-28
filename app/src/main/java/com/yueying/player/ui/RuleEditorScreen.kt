package com.yueying.player.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yueying.player.data.db.UserDataStore
import com.yueying.player.data.source.LegadoImport
import com.yueying.player.data.source.LocalRules
import com.yueying.player.data.source.RuleDraft
import com.yueying.player.data.source.runCatchingCancellable
import kotlinx.coroutines.launch

/**
 * 规则编辑器（M 批 #16，与规则包合并为一页的一区）：五格建规则
 * ——①站名/域名 ②列表路径/卡片选择器 ③标题/封面/id ④详情路径/
 * 选集 ⑤搜索/播放路径。编辑器内即时试解析预览列表标题，保存后
 * 并入源列表（当前模式分组由调用方落修正）；支持导出文本复制
 * 分享、编辑/删除已有本地规则。粘贴导入规则/阅读书源与书源
 * 网络订阅已拆到「添加源」页的 [RuleImportSection]，不在此内嵌。
 * 选择器形态与声明式规则一致：CSS（img@src / attr:title / text）、
 * xpath:、jsonpath: 与 |> 管道均可（见 RuleSelectors）。
 */
@Composable
internal fun RuleEditorScreen(
    // 当前模式可见的本地规则源 id：另一模式的源名/域名不泄漏（fail-closed，
    // 安全模式下为空，删除走添加源页的脱敏列表）
    visibleLocalIds: Set<String> = emptySet(),
    // 当前是否成人模式；null=调用方未传（按 fail-closed 处理成人源）。
    // 调用方接线后传 adultModeState.value，成人源在成人模式可即时生效。
    adultMode: Boolean? = null,
    onSaved: () -> Unit,
    // 书源订阅落盘后回调：分组修正已逐源落盘，调用方只需重建源
    // 列表，绝不能把全部本地源强制归当前模式（成人源会串进普通
    // 模式）。未接线时默认无操作，重启后生效。
    onSavedGrouped: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(RuleDraft()) }
    var msg by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var localTick by remember { mutableStateOf(0) }
    // IO 线程加载（组合期不读文件），只保留当前模式可见源
    val locals by androidx.compose.runtime.produceState(
        initialValue = emptyList<LocalRules.Entry>(), localTick, visibleLocalIds) {
        value = runCatchingCancellable {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                LocalRules.load(context)
                    .filter { it.manifest.id in visibleLocalIds }
            }
        }.getOrDefault(emptyList())
    }

    @Composable
    fun field(label: String, value: String, hint: String? = null,
              onChange: (String) -> Unit) {
        OutlinedTextField(value, onChange, label = { Text(label) },
            placeholder = hint?.let { { Text(it) } },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    }

    @Composable
    fun section(title: String) {
        Text(title, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 18.dp))
    }

    // 外层 minePage 已滚动，本页不嵌套滚动
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("填五组字段即可把一个 HTML 站加成源，默认值按 MacCMS 类站点预填，" +
            "改域名后先试解析看列表标题对不对。" +
            "导入规则/阅读书源与书源订阅在「我的 → 添加源」。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)

        section("① 站点")
        field("站名", draft.name, "如：某某短剧") { draft = draft.copy(name = it) }
        field("域名", draft.base, "https://example.com") {
            draft = draft.copy(base = it) }

        section("② 列表")
        field("列表路径（{page} 可选）", draft.listPath) {
            draft = draft.copy(listPath = it) }
        field("卡片选择器", draft.cardSelector, "如 .m-item / li.video") {
            draft = draft.copy(cardSelector = it) }

        section("③ 字段")
        field("标题选择器", draft.titleSelector, "attr:title / .title / img@alt") {
            draft = draft.copy(titleSelector = it) }
        field("封面选择器", draft.coverSelector, "img@src / img@data-src") {
            draft = draft.copy(coverSelector = it) }
        field("条目 id 正则（可空）", draft.idRegex, "id/(\\d+)") {
            draft = draft.copy(idRegex = it) }

        section("④ 详情")
        field("详情路径（含 {id}）", draft.detailPath) {
            draft = draft.copy(detailPath = it) }
        field("选集链接选择器", draft.episodesSelector) {
            draft = draft.copy(episodesSelector = it) }

        section("⑤ 搜索 / 播放")
        field("搜索路径（{kw}，可空=无搜索）", draft.searchPath) {
            draft = draft.copy(searchPath = it) }
        field("播放路径", draft.playPath) {
            draft = draft.copy(playPath = it) }

        msg?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 12.dp))
        }
        if (preview.isNotEmpty()) {
            Text("试解析预览（${preview.size} 条）：",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 12.dp))
            preview.forEach { t ->
                Text("· $t", style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, modifier = Modifier.padding(top = 2.dp))
            }
        }
        Row(Modifier.padding(top = 16.dp)) {
            OutlinedButton(enabled = !busy, onClick = {
                busy = true; msg = null; preview = emptyList()
                scope.launch {
                    runCatchingCancellable { draft.trial() }
                        .onSuccess { items ->
                            if (items.isEmpty()) msg = "试解析列表为空，检查列表路径/卡片选择器"
                            else preview = items.map { it.title }
                        }
                        .onFailure { msg = "试解析失败：${it.message ?: "未知错误"}" }
                    busy = false
                }
            }) { Text(if (busy) "试解析中…" else "试解析") }
            Button(enabled = !busy, onClick = {
                val err = draft.validate()
                if (err != null) { msg = err; return@Button }
                runCatching { LocalRules.save(context, draft) }
                    .onSuccess {
                        localTick++
                        android.widget.Toast.makeText(context,
                            "已保存本地规则源「${draft.name}」",
                            android.widget.Toast.LENGTH_LONG).show()
                        // 已定分组的草稿（书源转换填入）逐源落分组
                        // 修正走 onSavedGrouped，防被强制归当前模式
                        // 串扰；未定分组（手建）才归当前模式
                        val group = draft.adultGroup
                        if (group != null) {
                            val saved = draft
                            scope.launch(
                                kotlinx.coroutines.Dispatchers.IO) {
                                runCatching {
                                    UserDataStore.setGroupOverride(
                                        context, saved.sourceId(), group)
                                }
                                kotlinx.coroutines.withContext(
                                    kotlinx.coroutines.Dispatchers.Main) {
                                    onSavedGrouped()
                                }
                            }
                            msg = if (group == adultMode) null else
                                "已保存并归${if (group) "成人" else "普通"}" +
                                    "分组，在对应模式可见"
                        } else {
                            msg = null
                            onSaved()
                        }
                    }
                    .onFailure { msg = it.message ?: "保存失败" }
            }, modifier = Modifier.padding(start = 8.dp)) { Text("保存为源") }
            OutlinedButton(onClick = {
                val err = draft.validate()
                if (err != null) { msg = err; return@OutlinedButton }
                val cm = context.getSystemService(
                    android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData
                    .newPlainText("悦影本地规则", draft.exportText()))
                msg = null
                android.widget.Toast.makeText(context, "规则文本已复制，可分享导入",
                    android.widget.Toast.LENGTH_SHORT).show()
            }, modifier = Modifier.padding(start = 8.dp)) { Text("导出") }
        }

        if (locals.isNotEmpty()) {
            section("已有本地规则源（${locals.size}）")
            locals.forEach { e ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(e.manifest.name,
                            style = MaterialTheme.typography.bodyMedium)
                        Text(e.manifest.baseUrls.firstOrNull() ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(onClick = {
                        draft = e.draft; msg = null; preview = emptyList()
                    }) { Text("编辑") }
                    OutlinedButton(onClick = {
                        LocalRules.remove(context, e.manifest.id)
                        localTick++; onSavedGrouped()
                    }, modifier = Modifier.padding(start = 8.dp)) { Text("删除") }
                }
            }
        }
    }
}

/**
 * 导入源 / 书源订阅区（原规则编辑器内嵌区拆出，合并到「添加源」
 * 页）：粘贴悦影导出的规则 JSON 单条导入保存，或阅读（Legado）
 * 书源 JSON 先转换预览逐源状态/成人分组/警告/需人工适配原因，
 * 确认后批量保存为本地规则源（含 JS 核心规则的源不保存）；
 * 下方为阅读书源网络订阅（LegadoSubscriptionSection）。
 * 成人源分组 fail-closed 与原内嵌区完全一致：已定分组的源逐源
 * 落分组修正走 onSavedGrouped（只重建列表），绝不走 onSaved 的
 * 「本地源归当前模式」，成人源不串进普通模式；未定分组的单条
 * 规则导入走 onSaved 归当前模式。导入后微调五格字段去
 * 「规则包与规则编辑器」已有本地规则源点编辑。
 */
@Composable
internal fun RuleImportSection(
    adultMode: Boolean?,
    onSaved: () -> Unit,
    onSavedGrouped: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var msg by remember { mutableStateOf<String?>(null) }
    var importText by remember { mutableStateOf("") }
    var legadoResults by remember {
        mutableStateOf<List<LegadoImport.Result>>(emptyList()) }
    // 单条规则 JSON 导入待保存草稿（原填入编辑器五格，现就地保存）
    var pendingDraft by remember { mutableStateOf<RuleDraft?>(null) }

    Column(Modifier.fillMaxWidth()) {
        Text("导入规则 / 阅读书源",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 4.dp))
        Text("粘贴悦影导出的规则 JSON，或阅读（Legado）书源 JSON" +
            "（单个/数组均可）：书源先转换预览，含 JS 核心规则的" +
            "标记需人工适配、不保存；成人分组按书源分组/名称自动识别。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp))
        OutlinedTextField(importText, { importText = it },
            label = { Text("粘贴规则 JSON 或阅读书源 JSON") },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        msg?.let {
            Text(it, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 8.dp))
        }
        Row(Modifier.padding(top = 8.dp)) {
            OutlinedButton(onClick = {
                if (LegadoImport.isLegado(importText)) {
                    runCatching { LegadoImport.convert(importText) }
                        .onSuccess { results ->
                            legadoResults = results
                            pendingDraft = null; msg = null
                        }
                        .onFailure {
                            legadoResults = emptyList()
                            msg = it.message ?: "书源转换失败"
                        }
                } else {
                    runCatching { RuleDraft.importText(importText) }
                        .onSuccess { d ->
                            pendingDraft = d
                            legadoResults = emptyList()
                            msg = "已解析规则「${d.name}」，点「保存导入的规则」落盘"
                        }
                        .onFailure { msg = it.message ?: "导入失败" }
                }
            }) { Text("导入 / 转换预览") }
            // 单条规则导入保存：分组纪律与编辑器保存完全一致
            Button(enabled = pendingDraft != null, onClick = {
                val d = pendingDraft ?: return@Button
                val err = d.validate()
                if (err != null) { msg = err; return@Button }
                runCatching { LocalRules.save(context, d) }
                    .onSuccess {
                        pendingDraft = null
                        android.widget.Toast.makeText(context,
                            "已保存本地规则源「${d.name}」",
                            android.widget.Toast.LENGTH_LONG).show()
                        val group = d.adultGroup
                        if (group != null) {
                            scope.launch(
                                kotlinx.coroutines.Dispatchers.IO) {
                                runCatching {
                                    UserDataStore.setGroupOverride(
                                        context, d.sourceId(), group)
                                }
                                kotlinx.coroutines.withContext(
                                    kotlinx.coroutines.Dispatchers.Main) {
                                    onSavedGrouped()
                                }
                            }
                            msg = if (group == adultMode)
                                "已保存「${d.name}」" else
                                "已保存并归${if (group) "成人" else "普通"}" +
                                    "分组，在对应模式可见"
                        } else {
                            msg = "已保存「${d.name}」，归当前模式"
                            onSaved()
                        }
                    }
                    .onFailure { msg = it.message ?: "保存失败" }
            }, modifier = Modifier.padding(start = 8.dp)) {
                Text("保存导入的规则")
            }
        }
        val converted = legadoResults.mapNotNull { it.draft }
        if (converted.isNotEmpty()) {
            Button(onClick = {
                runCatching {
                    LocalRules.saveAll(context, converted)
                }.onSuccess {
                    val adultCount = converted.count { it.adultGroup == true }
                    // fail-closed：逐源按识别分组落修正走
                    // onSavedGrouped（只重建列表），不走 onSaved 的
                    // 「本地源归当前模式」，成人源不串进普通模式
                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        converted.forEach { d ->
                            runCatching {
                                UserDataStore.setGroupOverride(
                                    context, d.sourceId(),
                                    d.adultGroup == true)
                            }
                        }
                        kotlinx.coroutines.withContext(
                            kotlinx.coroutines.Dispatchers.Main) {
                            onSavedGrouped()
                        }
                    }
                    msg = "已保存 ${converted.size} 个本地规则源" +
                        "（成人分组 $adultCount 个），在对应模式可见"
                    android.widget.Toast.makeText(context,
                        "已导入 ${converted.size} 个书源",
                        android.widget.Toast.LENGTH_LONG).show()
                }.onFailure { msg = it.message ?: "保存失败" }
            }, modifier = Modifier.padding(top = 8.dp)) {
                Text("保存转换结果为源")
            }
        }
        legadoResults.forEach { r ->
            Text(r.summary(),
                style = MaterialTheme.typography.bodySmall,
                color = if (r.converted) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 8.dp))
        }

        // 阅读书源网络订阅（多订阅/差异预览/勾选落盘/回滚）
        LegadoSubscriptionSection(adultMode = adultMode, onApplied = {
            onSavedGrouped()
        })
    }
}
