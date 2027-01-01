package com.yueying.player.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yueying.player.autoDetectAdult
import com.yueying.player.data.safeString
import com.yueying.player.data.source.LegadoSubscription
import com.yueying.player.data.source.SubscriptionMarks
import com.yueying.player.data.source.TvBoxImport
import com.yueying.player.data.source.YckRss
import com.yueying.player.data.source.park.ParkRepo
import com.yueying.player.data.source.park.ParkRepos
import com.yueying.player.ui.icons.YueIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

/**
 * 发现页订阅源统一入口：点顶栏订阅按钮弹出抽屉（复用选源抽屉
 * 模板：88% 玻璃 sheet + 搜索 + 双列分组卡），聚合全部订阅——
 * 书源订阅（阅读仓库）/ 源仓库（阅读 RSS）/ Park 插件仓 /
 * TVBox 订阅 / 规则包。点条目由 HomeScreen 打开对应浏览页
 * （书源差异预览、源仓库浏览、插件仓插件列表、TVBox 订阅页、
 * 规则包页），不在抽屉内重复实现各订阅的浏览/安装纪律。
 *
 * 模式隔离：只列当前模式可见的订阅（手动备注 > 自动识别，
 * 见 SubscriptionMarks）；Park 插件仓恒成人锁定，普通模式
 * 连名称都不加载不展示。每条可手动备注成人源/普通源/自动识别，
 * 备注后条目按新归属出现在对应模式。
 */
internal sealed interface SubTarget {
    data class Legado(val sub: LegadoSubscription.Subscription) : SubTarget
    data class Rss(val sub: YckRss.RssSubscription) : SubTarget
    data class Park(val repo: ParkRepo) : SubTarget
    data class TvBox(
        val sub: TvBoxImport.Subscription,
        val isCurrent: Boolean,
    ) : SubTarget
    data object RulePack : SubTarget
}

internal data class SubEntry(
    val target: SubTarget,
    /** 备注 key（SubscriptionMarks 的不透明标识）。 */
    val key: String,
    val name: String,
    /** 卡片副行：域名 / 状态 / 源数等，不含另一模式信息。 */
    val detail: String,
    /** 自动识别成人（名称/域名关键词或已装源全成人）。 */
    val detectedAdult: Boolean,
    /** 恒成人锁定（Park 插件仓），备注不可改。 */
    val lockedAdult: Boolean = false,
) {
    val group: String get() = when (target) {
        is SubTarget.Legado -> "书源订阅"
        is SubTarget.Rss -> if (target.sub.kind ==
            YckRss.Kind.RSS_SOURCE) "RSS 订阅源（阅读）"
            else "源仓库（阅读 RSS）"
        is SubTarget.Park -> "插件仓（Park）"
        is SubTarget.TvBox -> "TVBox 订阅"
        SubTarget.RulePack -> "规则包"
    }
}

private fun hostOf(url: String): String =
    runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: url

/**
 * 聚合全部订阅条目（IO 线程调用）。普通模式不读 Park 仓台账
 * （名称不进内存展示路径）；其余订阅全读，模式过滤在 UI 层
 * 按备注/自动识别做，与选源抽屉同一纪律。
 */
internal fun loadSubscriptionEntries(
    context: Context,
    adultMode: Boolean,
): List<SubEntry> {
    val entries = mutableListOf<SubEntry>()
    val legadoStore = LegadoSubscription.loadStore(context)
    legadoStore.subscriptions.forEach { sub ->
        val installed = legadoStore.installed
            .filter { it.subscriptionId == sub.id }
        entries += SubEntry(
            target = SubTarget.Legado(sub),
            key = SubscriptionMarks.legadoKey(sub.id),
            name = sub.name,
            detail = if (sub.lastSourceCount > 0) {
                "${hostOf(sub.url)} · 仓库 ${sub.lastSourceCount} 源"
            } else hostOf(sub.url),
            detectedAdult = autoDetectAdult(sub.name + " " + sub.url) ||
                (installed.isNotEmpty() && installed.all { it.adult }),
        )
    }
    YckRss.loadSubscriptions(context).forEach { sub ->
        val first = sub.sources.firstOrNull()
        entries += SubEntry(
            target = SubTarget.Rss(sub),
            key = SubscriptionMarks.rssKey(sub.id),
            name = sub.name,
            // 普通源副行展示站点/分组（成人条目在普通模式由
            // 分组过滤整条隐藏，不在此泄露）；仓库型展示域名
            detail = if (sub.kind == YckRss.Kind.RSS_SOURCE &&
                first != null) {
                listOf(hostOf(first.sourceUrl.ifBlank { sub.url }),
                    first.group).filter { it.isNotBlank() }
                    .joinToString(" · ")
            } else hostOf(sub.url),
            // adultHint（条目名/分组/备注）参与自动识别，
            // 手动备注仍优先（resolveAdult）
            detectedAdult = sub.detectedAdult,
        )
    }
    if (adultMode) {
        ParkRepos.load(context).forEach { repo ->
            entries += SubEntry(
                target = SubTarget.Park(repo),
                key = SubscriptionMarks.parkKey(repo.id),
                name = repo.name,
                detail = (if (repo.builtin) "官方仓 · " else "") +
                    hostOf(repo.indexUrl),
                detectedAdult = true,
                lockedAdult = true,
            )
        }
    }
    val currentTvBox = TvBoxImport.current(context)
    val tvBoxSubs = (TvBoxImport.BUILTIN +
        listOf(currentTvBox)).distinctBy { it.url }
    tvBoxSubs.forEach { sub ->
        val isCurrent = sub.url == currentTvBox.url
        val deleted = TvBoxImport.isSubscriptionDeleted(context, sub)
        entries += SubEntry(
            target = SubTarget.TvBox(sub, isCurrent),
            key = SubscriptionMarks.tvBoxKey(sub.url),
            name = sub.name,
            detail = when {
                deleted -> "${hostOf(sub.url)} · 已删除停用"
                isCurrent -> "${hostOf(sub.url)} · 当前订阅"
                else -> hostOf(sub.url)
            },
            detectedAdult = autoDetectAdult(sub.name + " " + sub.url),
        )
    }
    val ruleUrl = context
        .getSharedPreferences("rules", Context.MODE_PRIVATE)
        .safeString("url", "")?.trim().orEmpty()
    entries += SubEntry(
        target = SubTarget.RulePack,
        key = SubscriptionMarks.rulePackKey(),
        name = "规则包",
        detail = if (ruleUrl.isBlank()) "内置规则（未设订阅地址）"
            else hostOf(ruleUrl),
        detectedAdult = autoDetectAdult(ruleUrl),
    )
    return entries
}

@Composable
internal fun SubscriptionDrawer(
    backState: androidx.compose.runtime.State<PredictiveBackState>,
    adultMode: Boolean,
    onClose: () -> Unit,
    onOpen: (SubEntry) -> Unit,
    onAddSubscription: () -> Unit,
    onManageTvBox: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember(adultMode) {
        mutableStateOf<List<SubEntry>?>(null)
    }
    var marks by remember(adultMode) {
        mutableStateOf<Map<String, Boolean>>(emptyMap())
    }
    var query by remember { mutableStateOf("") }
    var markTarget by remember { mutableStateOf<SubEntry?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(adultMode) {
        val loaded = withContext(Dispatchers.IO) {
            loadSubscriptionEntries(context, adultMode) to
                SubscriptionMarks.load(context)
        }
        entries = loaded.first
        marks = loaded.second
    }

    fun adultOf(e: SubEntry): Boolean = SubscriptionMarks.resolveAdult(
        marks[e.key], e.detectedAdult, e.lockedAdult)

    val visible = entries.orEmpty().filter {
        adultOf(it) == adultMode &&
            (titleMatches(it.name, query) || titleMatches(it.detail, query))
    }
    val groupOrder = listOf("书源订阅", "源仓库（阅读 RSS）",
        "RSS 订阅源（阅读）", "插件仓（Park）", "TVBox 订阅",
        "规则包")
    val groups = groupOrder
        .map { g -> g to visible.filter { it.group == g } }
        .filter { it.second.isNotEmpty() }

    fun setMark(entry: SubEntry, adult: Boolean?) {
        scope.launch {
            marks = withContext(Dispatchers.IO) {
                SubscriptionMarks.set(context, entry.key, adult)
            }
            markTarget = null
            val nowAdult = SubscriptionMarks.resolveAdult(
                adult, entry.detectedAdult, entry.lockedAdult)
            msg = when {
                nowAdult == adultMode ->
                    "已备注「${entry.name}」为" +
                        (if (nowAdult) "成人源" else "普通源")
                nowAdult ->
                    "已备注「${entry.name}」为成人源，切换到成人模式可见"
                else ->
                    "已备注「${entry.name}」为普通源，切换到普通模式可见"
            }
        }
    }

    // 与选源抽屉同一模板：遮罩黑 55%、sheet 高 88%、圆角 30、
    // 深色 93%/浅色 96% 近实底、抓手、底部只垫导航栏（键盘靠 adjustResize，叠 ime 会双算留空白）
    val sheetDark = MaterialTheme.colorScheme.background.luminance() <= 0.5f
    // 备注选择层 predictive back（批次B）：打开时返回先关备注
    // 层不关整个抽屉；注册晚于抽屉 handler 故优先，取消回弹。
    val markBackState = rememberPredictiveBack(
        enabled = markTarget != null) { markTarget = null }
    Box(Modifier.fillMaxSize()
        .predictiveBackScrim(backState)
        .clickable { onClose() }) {
        Surface(modifier = Modifier.align(Alignment.BottomCenter)
            .avoidImeOverlap() // 批次G：订阅搜索框键盘避让（Android 9 adjustResize 失效）
            .predictiveBackSheet(backState)
            .windowInsetsPadding(
                WindowInsets.navigationBars)
            .padding(start = 10.dp, end = 10.dp, bottom = 12.dp)
            .fillMaxWidth().yueSheetWidth().fillMaxHeight(0.88f)
            .shadow(24.dp, RoundedCornerShape(30.dp), clip = false)
            .glassSurface(RoundedCornerShape(30.dp),
                container = if (sheetDark) Color(0xFF22232E).copy(alpha = 0.93f)
                    else Color(0xFFFBF8F1).copy(alpha = 0.96f),
                borderColor = if (sheetDark) Color.White.copy(alpha = 0.2f)
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                backdrop = true) // 静态面真模糊（批次E）
            .clickable(interactionSource = remember {
                androidx.compose.foundation.interaction.MutableInteractionSource()
            }, indication = null) {},
            color = Color.Transparent,
            shape = RoundedCornerShape(30.dp)) {
            Column(Modifier.displayCutoutPadding()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 12.dp)) {
                Box(Modifier.align(Alignment.CenterHorizontally)
                    .size(width = 42.dp, height = 5.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.onSurface
                        .copy(alpha = 0.35f)))
                Box(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("订阅源（${visible.size}）",
                            fontSize = 16.sp, lineHeight = 20.sp,
                            fontWeight = FontWeight.Bold)
                        Text("当前${if (adultMode) "成人" else "普通"}模式 · " +
                            "点订阅浏览内容，备注决定可见模式",
                            fontSize = 11.sp, lineHeight = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box(contentAlignment = Alignment.Center,
                        modifier = Modifier.size(28.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurface
                                .copy(alpha = 0.08f))
                            .border(1.dp, MaterialTheme.colorScheme.onSurface
                                .copy(alpha = 0.14f), CircleShape)
                            .clickable { onClose() }) {
                        Icon(YueIcons.Close, contentDescription = "关闭",
                            modifier = Modifier.size(16.dp))
                    }
                }
                GlassTextField(query, { query = it },
                    placeholder = { Text("搜索订阅源，支持拼音首字母") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    imeAction = ImeAction.Search)
                msg?.let {
                    Text(it, fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp, start = 2.dp))
                }
                when {
                    entries == null -> Text("加载订阅源…", fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                            .padding(top = 16.dp, start = 2.dp))
                    visible.isEmpty() -> Column(Modifier.weight(1f)
                        .padding(top = 16.dp, start = 2.dp)) {
                        Text("当前模式暂无订阅源", fontSize = 14.sp,
                            fontWeight = FontWeight.Bold)
                        Text("书源/RSS 订阅在「我的 → 添加源」添加，" +
                            "TVBox 订阅在「我的 → 订阅管理」" +
                            if (adultMode) "，插件仓在「我的 → 插件源（Park）」"
                            else "",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme
                                .onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                    // 大屏增列（批次B）：手机仍 2 列
                    else -> LazyVerticalGrid(
                        columns = GridCells.Adaptive(150.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(top = 2.dp, bottom = 2.dp),
                        modifier = Modifier.weight(1f)) {
                        groups.forEach { (g, list) ->
                            item(span = { GridItemSpan(maxLineSpan) },
                                key = "h-$g") {
                                Text("$g（${list.size}）", fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    color = MaterialTheme.colorScheme
                                        .onSurfaceVariant,
                                    modifier = Modifier.padding(
                                        top = 8.dp, bottom = 2.dp,
                                        start = 2.dp, end = 2.dp))
                            }
                            items(list, key = { it.key }) { e ->
                                SubEntryCard(
                                    entry = e,
                                    manual = marks[e.key],
                                    adult = adultOf(e),
                                    onOpen = { onOpen(e) },
                                    onMark = { markTarget = e },
                                )
                            }
                        }
                    }
                }
                Row(Modifier.padding(top = 6.dp)) {
                    OutlinedButton(onClick = onAddSubscription,
                        contentPadding = PaddingValues(
                            horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(38.dp)) {
                        Icon(YueIcons.AddCircle, contentDescription = null,
                            modifier = Modifier.size(16.dp).padding(end = 4.dp))
                        Text("添加订阅", fontSize = 14.sp)
                    }
                    OutlinedButton(onClick = onManageTvBox,
                        contentPadding = PaddingValues(
                            horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).padding(start = 8.dp)
                            .height(38.dp)) {
                        Icon(YueIcons.RssFeed, contentDescription = null,
                            modifier = Modifier.size(16.dp).padding(end = 4.dp))
                        Text("订阅管理", fontSize = 14.sp)
                    }
                }
            }
        }

        // 备注选择层：自动识别 / 普通源 / 成人源（Park 锁定只说明）
        markTarget?.let { entry ->
            Box(Modifier.fillMaxSize()
                .predictiveBackScrim(markBackState, maxAlpha = 0.45f)
                .clickable { markTarget = null }) {
                Surface(modifier = Modifier.align(Alignment.BottomCenter)
                    .predictiveBackSheet(markBackState)
                    .windowInsetsPadding(
                        WindowInsets.navigationBars)
                    .padding(start = 16.dp, end = 16.dp, bottom = 24.dp)
                    .fillMaxWidth().yueSheetWidth()
                    .shadow(24.dp, RoundedCornerShape(24.dp), clip = false)
                    .glassSurface(RoundedCornerShape(24.dp),
                        container = if (sheetDark)
                            Color(0xFF22232E).copy(alpha = 0.97f)
                        else Color(0xFFFBF8F1).copy(alpha = 0.98f),
                        borderColor = if (sheetDark)
                            Color.White.copy(alpha = 0.2f)
                        else MaterialTheme.colorScheme.outline
                            .copy(alpha = 0.4f),
                        backdrop = true) // 静态面真模糊（批次E）
                    .clickable(interactionSource = remember {
                        androidx.compose.foundation.interaction
                            .MutableInteractionSource()
                    }, indication = null) {},
                    color = Color.Transparent,
                    shape = RoundedCornerShape(24.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("备注「${entry.name}」", fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("备注只决定该订阅入口出现在哪个模式；" +
                            "订阅内部成人条目仍按原规则隔离。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme
                                .onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp))
                        if (entry.lockedAdult) {
                            Text("插件仓恒为成人源，不可备注为普通源。",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(top = 12.dp))
                        } else {
                            val manual = marks[entry.key]
                            MarkOption(
                                label = "自动识别（当前判定：" +
                                    (if (entry.detectedAdult) "成人源"
                                    else "普通源") + "）",
                                selected = manual == null,
                            ) { setMark(entry, null) }
                            MarkOption("普通源", manual == false) {
                                setMark(entry, false)
                            }
                            MarkOption("成人源", manual == true) {
                                setMark(entry, true)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MarkOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected)
                Color(0xFFE8B34B).copy(alpha = 0.13f)
            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
            .border(1.dp, if (selected)
                Color(0xFFE8B34B).copy(alpha = 0.65f)
            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
                RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 11.dp)) {
        Text(label, fontSize = 14.sp, modifier = Modifier.weight(1f))
        if (selected) Icon(YueIcons.Check, contentDescription = "当前备注",
            tint = Color(0xFFE8B34B), modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun SubEntryCard(
    entry: SubEntry,
    manual: Boolean?,
    adult: Boolean,
    onOpen: () -> Unit,
    onMark: () -> Unit,
) {
    val dotColor = when (entry.target) {
        is SubTarget.Legado -> Color(0xFF3FB96B)
        is SubTarget.Rss -> Color(0xFF5EC8A5)
        is SubTarget.Park -> Color(0xFFF2C94C)
        is SubTarget.TvBox -> Color(0xFF4C8DFF)
        SubTarget.RulePack -> Color(0xFFF2994A)
    }
    Column(modifier = Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(12.dp))
        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f))
        .border(1.dp,
            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f),
            RoundedCornerShape(12.dp))
        .clickable { onOpen() }
        .padding(horizontal = 10.dp, vertical = 9.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(7.dp).clip(CircleShape)
                .background(dotColor))
            Box(Modifier.width(6.dp))
            Text(entry.name, fontSize = 13.sp, lineHeight = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(YueIcons.ChevronRight, contentDescription = "浏览订阅",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(15.dp))
        }
        Text(entry.detail, fontSize = 11.sp, lineHeight = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 3.dp))
        Row(verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 7.dp)) {
            Text(when {
                entry.lockedAdult -> "成人源 · 锁定"
                manual != null ->
                    (if (adult) "成人源" else "普通源") + " · 手动备注"
                else ->
                    (if (adult) "成人源" else "普通源") + " · 自动识别"
            }, fontSize = 11.sp, lineHeight = 14.sp,
                color = if (adult) Color(0xFFE8B34B)
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            // 备注按钮：内层 clickable 先于卡片点击，不误打开订阅
            Text("备注", fontSize = 11.sp, lineHeight = 14.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.primary
                        .copy(alpha = 0.14f))
                    .border(1.dp, MaterialTheme.colorScheme.primary
                        .copy(alpha = 0.4f), RoundedCornerShape(999.dp))
                    .clickable { onMark() }
                    .padding(horizontal = 8.dp, vertical = 3.dp))
        }
    }
}
