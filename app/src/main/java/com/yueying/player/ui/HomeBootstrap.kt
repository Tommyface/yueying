package com.yueying.player.ui

import android.content.Context
import com.yueying.player.data.PlaybackSettings
import com.yueying.player.data.SkipIntroOutro
import com.yueying.player.data.db.AppDatabase
import com.yueying.player.data.db.UserDataStore
import com.yueying.player.data.source.SourceRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.yueying.player.data.safeString

/**
 * 首页预载（M 批 #14）：分组修正/自动识别/模式标记/收藏/最近源/
 * 搜索历史/播放设置/规则版本一次性在 IO 线程读齐注入 HomeScreen，
 * 组合期不再同步读 Room/prefs（此前 remember{} 主线程 raw SQLite，
 * 切 tab 还重读）。
 *
 * fail-closed：预载完成前 HomeScreen 不渲染源名/收藏/历史（只出骨架），
 * 分组未知时绝不按普通模式先闪成人源——与 P2-1 首帧纪律一致，
 * 只是把「同步读」换成「预载完再渲染」。
 *
 * 收藏走 DAO（FavoriteDao.getAll）而非 raw SQL（M 批 #20 数据收敛）；
 * 其余小表仍经 UserDataStore 同步门面，但只在 IO 线程调用。
 */
data class HomeBootstrap(
    val groupOverrides: Map<String, Boolean>,
    val autoAdultIds: Set<String>,
    val adultMarks: Map<String, Boolean>,
    val favorites: List<UserDataStore.FavoriteRow>,
    val recentSourceIds: List<String>,
    val searchHistoryNormal: List<String>,
    val searchHistoryAdult: List<String>,
    val skipCfg: SkipIntroOutro,
    val ruleVersion: Int,
    /** 分组修正/自动识别是否读成功。false=DB 读失败，HomeScreen 只
     *  放行可确定定性的源，未定性外部源两模式都隐藏（fail-closed），
     *  不能把读失败的空表当「无修正」把手动归成人源放进普通模式。 */
    val groupingKnown: Boolean = true,
)

suspend fun loadHomeBootstrap(context: Context): HomeBootstrap =
    withContext(Dispatchers.IO) {
        val app = context.applicationContext
        // 收藏 DAO 读；失败回退同步门面并记 DbReadError（不静默装空）
        val favorites = runCatching {
            AppDatabase.get(app).favoriteDao().getAll().map {
                UserDataStore.FavoriteRow(it.sourceId, it.rawId, it.title,
                    it.coverUrl, it.watched, it.total, it.latest, it.adult)
            }
        }.getOrElse {
            UserDataStore.noteReadError("favorites", it)
            UserDataStore.loadFavorites(app)
        }
        // 逐项降级：单项读失败不拖垮整份预载（旧逻辑任一抛错 ->
        // HomeScreen 空 bootstrap 兜底且分组按空表放行，fail-open）
        val overrides = UserDataStore.loadGroupOverridesOrNull(app)
        val autoAdult = UserDataStore.loadAutoAdultIdsOrNull(app)
        HomeBootstrap(
            groupOverrides = overrides ?: emptyMap(),
            autoAdultIds = autoAdult ?: emptySet(),
            adultMarks = runCatching { UserDataStore.loadAdultMarks(app) }
                .getOrDefault(emptyMap()),
            favorites = favorites,
            recentSourceIds = runCatching {
                app.getSharedPreferences("ui", 0)
                    .safeString("recent_sources", "")
                    ?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
            }.getOrDefault(emptyList()),
            searchHistoryNormal = runCatching {
                UserDataStore.loadSearchHistory(app, 0) }.getOrDefault(emptyList()),
            searchHistoryAdult = runCatching {
                UserDataStore.loadSearchHistory(app, 1) }.getOrDefault(emptyList()),
            skipCfg = PlaybackSettings.load(app),
            ruleVersion = SourceRegistry.ruleVersion(app),
            groupingKnown = overrides != null && autoAdult != null,
        )
    }
