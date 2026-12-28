package com.yueying.player.ui

/** 收藏/成人标记/标题拼音匹配与模式隔离名单、历史直查（L批自 MainActivity 拆出，行为不变）。 */

import androidx.compose.runtime.key
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.db.HistoryEntity
import com.yueying.player.data.db.UserDataStore
import com.yueying.player.data.db.LocalSearchText
import com.yueying.player.data.source.MacCmsAdapter
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.domain.model.Item

/** 收藏条目：Room favorites 表持久化（P1-7，原 SharedPreferences 已迁移）。 */
/** watched=已看集数，total=上次确认总集数，latest=后台检查到的最新总集数（latest>total 即有更新）。
 * adult=收藏时模式标记落盘（源被删/换订阅后仍按此隔离；null=旧数据无标记）。 */
internal data class Favorite(val sourceId: String, val rawId: String, val title: String, val coverUrl: String?,
    val watched: Int = 0, val total: Int = 0, val latest: Int = 0, val adult: Boolean? = null)

/** 源模式标记（id=1 成人 / id=0 普通）：写收藏/历史时落盘，供源消失后判定历史/旧收藏归属。
 * 与 groupOverrides 分开存，避免冻结源分组自动识别。 */
internal fun loadAdultMarks(context: android.content.Context): Map<String, Boolean> =
    UserDataStore.loadAdultMarks(context)

internal fun markAdultSource(context: android.content.Context, sourceId: String, adult: Boolean) {
    UserDataStore.setAdultMark(context, sourceId, adult)
}

/** 收藏读-改-写串行锁：追更回写/切换/取消并发时不互相回滚（P1-5）。 */
internal val favoritesLock = Any()

/**
 * 原子读-改-写收藏，返回落盘后的最新列表。
 * 严格读：DB 读失败时中止本次修改并返回空（诊断页有 lastReadError），
 * 绝不拿装空的列表整表替换把全部收藏清掉。
 */
internal fun mutateFavorites(context: android.content.Context,
    transform: (MutableList<Favorite>) -> Unit): List<Favorite> = synchronized(favoritesLock) {
    val current = UserDataStore.loadFavoritesStrict(context)
        ?: return@synchronized emptyList()
    val list = current.map {
        Favorite(it.sourceId, it.rawId, it.title, it.coverUrl,
            it.watched, it.total, it.latest, it.adult)
    }.toMutableList()
    transform(list)
    saveFavorites(context, list)
    list
}

internal fun loadFavorites(context: android.content.Context): List<Favorite> =
    UserDataStore.loadFavorites(context).map {
        Favorite(it.sourceId, it.rawId, it.title, it.coverUrl,
            it.watched, it.total, it.latest, it.adult)
    }

internal fun saveFavorites(context: android.content.Context, list: List<Favorite>) {
    UserDataStore.saveFavorites(context, list.map {
        UserDataStore.FavoriteRow(it.sourceId, it.rawId, it.title, it.coverUrl,
            it.watched, it.total, it.latest, it.adult)
    })
}

/** 切换收藏，返回切换后是否已收藏。adult=当前模式，落盘为条目与源标记。 */
internal fun toggleFavorite(context: android.content.Context, item: Item, total: Int = 0,
    adult: Boolean = false): Boolean {
    var nowFavorite = false
    mutateFavorites(context) { list ->
        val idx = list.indexOfFirst {
            it.sourceId == item.ref.sourceId && it.rawId == item.ref.rawId }
        if (idx >= 0) { list.removeAt(idx); nowFavorite = false }
        else {
            list.add(0, Favorite(item.ref.sourceId, item.ref.rawId, item.title,
                item.coverUrl, total = total, latest = total, adult = adult))
            markAdultSource(context, item.ref.sourceId, adult)
            nowFavorite = true
        }
    }
    return nowFavorite
}

/** 记录已看/总集数（仅已收藏时）；进详情确认最新集数后清除更新标注。 */
internal fun updateFavoriteProgress(context: android.content.Context, item: Item,
    watched: Int = 0, total: Int = 0, confirmLatest: Boolean = false, adult: Boolean? = null) {
    mutateFavorites(context) { list ->
        val idx = list.indexOfFirst {
            it.sourceId == item.ref.sourceId && it.rawId == item.ref.rawId }
        if (idx < 0) return@mutateFavorites
        val f = list[idx]
        val newTotal = maxOf(f.total, total)
        // 旧收藏无 adult 标记时，进详情顺手按当前模式补标
        if (f.adult == null && adult != null) markAdultSource(context, item.ref.sourceId, adult)
        list[idx] = f.copy(watched = maxOf(f.watched, watched), total = newTotal,
            adult = f.adult ?: adult,
            latest = if (confirmLatest) newTotal else maxOf(f.latest, total))
    }
}

/** 追更检查节流：按模式分别记录上次检查时间，避免反复进收藏刷接口、切模式被另一模式节流挡住。 */
internal val lastFavoriteCheckMs = mutableMapOf<Boolean, Long>()

internal fun isFavorite(context: android.content.Context, item: Item): Boolean =
    loadFavorites(context).any { it.sourceId == item.ref.sourceId && it.rawId == item.ref.rawId }

/** 拼音首字母（实现收敛到 LocalSearchText，收藏/历史过滤与 FTS 索引共用）。 */
internal fun pinyinInitials(text: String): String =
    LocalSearchText.pinyinInitials(text)

/** 标题匹配：原文包含，或纯字母关键词匹配拼音首字母（如 dj 匹配短剧）。 */
internal fun titleMatches(title: String, keyword: String): Boolean {
    val kw = keyword.trim().lowercase()
    if (kw.isEmpty()) return true
    if (title.lowercase().contains(kw)) return true
    return kw.all { it in 'a'..'z' } && pinyinInitials(title).contains(kw)
}


/** 模式切换（借真果鉴黑洞）：成人模式只显示成人源，普通模式不显示成人源，两类互斥。 */
internal val AdultSourceIds = setOf("baoliao51", "duanju91",
    "ck", "gdlsp", "kxgav", "msnii", "pgxdy", "xrbsp", "xiaoji",
    "bilio9", "madou", "huakui", "huanggua", "911bl", "heiliao", "languo", "huangguo-legacy",
    // 成人向短剧/图文源（站名不含成人关键词，自动识别漏判，须显式列入）
    "chunse", "chengguo", "jinguoduanju", "hongdou", "wangguo", "huaguo", "lizhi",
    "yeguo", "hanxiaoquan", "huangguo-official", "huangguo", "huangdou", "heitao",
    "huangju", "ezdmw", "sorani", "faguo", "2048ai", "naixx", "aihuangdou",
    "huangguoac", "huangguo-video", "huangguoai", "mirages", "huangjia", "xiangjiao", "lissav",
    "zy155", // 155影院默认分类 t=38「女优明星」，成人向，移出普通模式
)
internal fun inScope(sourceId: String, adultMode: Boolean): Boolean =
    // Park 插件源恒成人（park- 前缀 fail-closed，手动分组修正也不能放进普通模式）
    ((sourceId in AdultSourceIds) ||
        com.yueying.player.data.source.park.isParkSourceId(sourceId)) == adultMode

// autoDetectAdult(String) 见 AdultDetect.kt（与 MacCmsAdapter/单测共用）
internal fun autoDetectAdult(a: SourceAdapter): Boolean = com.yueying.player.autoDetectAdult(
    a.manifest.id + " " + a.manifest.name + " " + a.manifest.type + " " +
        a.manifest.baseUrls.joinToString(" ") + " " + (a.manifest.note ?: ""))

/**
 * 历史查询（M 批 #20 DAO 收敛）：走 HistoryDao（getAll 上限 1000 /
 * getByItem 单条目），不再手写 raw SQL；模式过滤仍在 UI 层做。
 * suspend，调用方均在 IO/协程上下文。
 */
internal suspend fun queryHistory(context: android.content.Context,
    sourceId: String? = null, itemId: String? = null): List<HistoryEntity> {
    val dao = AppDatabase.get(context).historyDao()
    return if (sourceId != null && itemId != null) dao.getByItem(sourceId, itemId)
        else dao.getAll()
}
