package com.yueying.player.ui.icons

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * 内部图标体系（DESIGN_SPEC_V2 §3）：Material Symbols Rounded 风格，24dp 视口。
 *
 * 依赖现状：material-icons-core 1.7.6 已在 Gradle 缓存（material3 传递依赖，
 * 手动流水线 collect_deps 会打包），核心集约 49 个 Filled 图标直接复用；
 * 核心集没有的（extended 才有）在此自绘 ImageVector 子集，不引入 extended 大包。
 * 用法：Icon(YueIcons.Favorite, contentDescription = "收藏")，颜色由 tint 决定，
 * 选中 primary、默认 onSurfaceVariant、危险 error、播放器内白色。
 *
 * 粗细统一（P3-7）：24dp 视口、实心填充、线条类笔画约 2~2.2 单位；
 * 高频线条图标（搜索/返回/关闭/勾选/展开）自绘与自绘集同粗细，
 * 不再与 Material Filled 细线混用；仅保留形态本就实心的核心集图标
 * （爱心/账号/添加/删除/锁定/播放等），其视觉重量与自绘集一致。
 */
object YueIcons {
    // ---- 核心集直接复用 ----
    val Home: ImageVector = Icons.Filled.Home               // 发现
    val Favorite: ImageVector = Icons.Filled.Favorite       // 收藏（选中）
    val FavoriteBorder: ImageVector = Icons.Filled.FavoriteBorder // 收藏（未选中）
    val AddCircle: ImageVector = Icons.Filled.AddCircle     // 添加源
    val Delete: ImageVector = Icons.Filled.Delete           // 删除
    val AccountCircle: ImageVector = Icons.Filled.AccountCircle // 账号
    val MoreVert: ImageVector = Icons.Filled.MoreVert       // 更多
    val PlayArrow: ImageVector = Icons.Filled.PlayArrow     // 播放
    val Refresh: ImageVector = Icons.Filled.Refresh         // 刷新/重试
    val Lock: ImageVector = Icons.Filled.Lock               // 锁定集/需登录
    val CheckCircle: ImageVector = Icons.Filled.CheckCircle // 已看
    val Settings: ImageVector = Icons.Filled.Settings       // 设置
    val Star: ImageVector = Icons.Filled.Star               // 评分/精选
    val List: ImageVector = Icons.Filled.List               // 列表
    val Menu: ImageVector = Icons.Filled.Menu               // 菜单
    val Info: ImageVector = Icons.Filled.Info               // 信息
    val Warning: ImageVector = Icons.Filled.Warning         // 警告

    // ---- 自绘子集（核心集缺失，Material Symbols 形态） ----
    val Explore: ImageVector by lazy { icon("Explore") {          // 发现（指南针）
        circle(12f, 12f, 9f, evenOddHole = 7f)
        moveTo(15.5f, 8.5f); lineTo(13.5f, 13.5f); lineTo(8.5f, 15.5f); lineTo(10.5f, 10.5f); close()
    } }
    val Search: ImageVector by lazy { icon("Search") {            // 搜索（环厚 2 + 柄宽 2.4）
        circle(10.5f, 10.5f, 6.5f, evenOddHole = 4.5f)
        moveTo(15.2f, 14f); lineTo(20.6f, 19.4f); lineTo(19.4f, 20.6f)
        lineTo(14f, 15.2f); close()
    } }
    val ArrowBack: ImageVector by lazy { icon("ArrowBack") {      // 返回（笔画 2）
        moveTo(20f, 11f); lineTo(11f, 11f); lineTo(16f, 6f); lineTo(14.5f, 4.5f)
        lineTo(7f, 12f); lineTo(14.5f, 19.5f); lineTo(16f, 18f); lineTo(11f, 13f)
        lineTo(20f, 13f); close()
    } }
    val Close: ImageVector by lazy { icon("Close") {              // 关闭（笔画约 2.1）
        moveTo(6f, 4.5f); lineTo(4.5f, 6f); lineTo(10.5f, 12f); lineTo(4.5f, 18f)
        lineTo(6f, 19.5f); lineTo(12f, 13.5f); lineTo(18f, 19.5f); lineTo(19.5f, 18f)
        lineTo(13.5f, 12f); lineTo(19.5f, 6f); lineTo(18f, 4.5f); lineTo(12f, 10.5f)
        close()
    } }
    val Check: ImageVector by lazy { icon("Check") {              // 勾选（笔画约 2）
        moveTo(9f, 16.2f); lineTo(4.8f, 12f); lineTo(3.4f, 13.4f); lineTo(9f, 19f)
        lineTo(21f, 7f); lineTo(19.6f, 5.6f); close()
    } }
    val ExpandMore: ImageVector by lazy { icon("ExpandMore") {    // 展开（笔画约 2）
        moveTo(12f, 15.5f); lineTo(5f, 8.5f); lineTo(6.4f, 7.1f); lineTo(12f, 12.7f)
        lineTo(17.6f, 7.1f); lineTo(19f, 8.5f); close()
    } }
    val ExpandLess: ImageVector by lazy { icon("ExpandLess") {    // 收起
        moveTo(12f, 8.5f); lineTo(19f, 15.5f); lineTo(17.6f, 16.9f); lineTo(12f, 11.3f)
        lineTo(6.4f, 16.9f); lineTo(5f, 15.5f); close()
    } }
    val Dns: ImageVector by lazy { icon("Dns") {                  // 源（服务器，描边式与线条集同重）
        rect(4f, 4f, 16f, 6.5f); rect(6f, 6f, 12f, 2.5f)
        rect(4f, 13.5f, 16f, 6.5f); rect(6f, 15.5f, 12f, 2.5f)
        circle(7.5f, 7.25f, 1.1f); circle(7.5f, 16.75f, 1.1f)
    } }
    val SwapHoriz: ImageVector by lazy { icon("SwapHoriz") {      // 源切换/换源找回
        moveTo(4f, 7f); lineTo(15f, 7f); lineTo(12.5f, 4.5f); lineTo(14f, 3f); lineTo(19f, 8f)
        lineTo(14f, 13f); lineTo(12.5f, 11.5f); lineTo(15f, 9f); lineTo(4f, 9f); close()
        moveTo(20f, 17f); lineTo(9f, 17f); lineTo(11.5f, 19.5f); lineTo(10f, 21f); lineTo(5f, 16f)
        lineTo(10f, 11f); lineTo(11.5f, 12.5f); lineTo(9f, 15f); lineTo(20f, 15f); close()
    } }
    val Category: ImageVector by lazy { icon("Category") {        // 分类（四宫格）
        rect(4f, 4f, 7f, 7f); rect(13f, 4f, 7f, 7f); rect(4f, 13f, 7f, 7f); rect(13f, 13f, 7f, 7f)
    } }
    val History: ImageVector by lazy { icon("History") {          // 历史（时钟+回退箭头）
        circle(12f, 12f, 8.5f, evenOddHole = 6.5f)
        moveTo(11f, 8f); lineTo(13f, 8f); lineTo(13f, 12f); lineTo(16f, 14f)
        lineTo(15f, 15.8f); lineTo(11f, 13.2f); close()
        moveTo(3.5f, 5.5f); lineTo(3.5f, 10f); lineTo(8f, 10f); lineTo(5.7f, 7.7f); close()
    } }
    val ChevronRight: ImageVector by lazy { icon("ChevronRight") { // 进入子页面
        moveTo(9f, 4.5f); lineTo(16.5f, 12f); lineTo(9f, 19.5f); lineTo(7.2f, 17.7f)
        lineTo(12.9f, 12f); lineTo(7.2f, 6.3f); close()
    } }
    val Bookmark: ImageVector by lazy { icon("Bookmark") {        // 收藏（书签式）
        moveTo(6f, 3f); lineTo(18f, 3f); lineTo(18f, 21f); lineTo(12f, 16.5f); lineTo(6f, 21f); close()
    } }
    val FiberNew: ImageVector by lazy { icon("FiberNew") {        // 追更更新
        rect(3f, 6f, 18f, 12f)
        moveTo(6f, 15.5f); lineTo(6f, 9f); lineTo(7.6f, 9f); lineTo(9.8f, 12.6f)
        lineTo(9.8f, 9f); lineTo(11.4f, 9f); lineTo(11.4f, 15.5f); lineTo(9.8f, 15.5f)
        lineTo(7.6f, 11.9f); lineTo(7.6f, 15.5f); close()
    } }
    val RssFeed: ImageVector by lazy { icon("RssFeed") {          // 订阅
        circle(6f, 18f, 2.2f)
        moveTo(4f, 10f); arcTo(10f, 10f, 0f, false, true, 14f, 20f); lineTo(11f, 20f)
        arcTo(7f, 7f, 0f, false, false, 4f, 13f); close()
        moveTo(4f, 4f); arcTo(16f, 16f, 0f, false, true, 20f, 20f); lineTo(17f, 20f)
        arcTo(13f, 13f, 0f, false, false, 4f, 7f); close()
    } }
    val Rule: ImageVector by lazy { icon("Rule") {                // 规则
        rect(5f, 3f, 14f, 18f)
        moveTo(8f, 8f); lineTo(16f, 8f); lineTo(16f, 10f); lineTo(8f, 10f); close()
        moveTo(8f, 12f); lineTo(16f, 12f); lineTo(16f, 14f); lineTo(8f, 14f); close()
        moveTo(8f, 16f); lineTo(13f, 16f); lineTo(13f, 18f); lineTo(8f, 18f); close()
    } }
    val MonitorHeart: ImageVector by lazy { icon("MonitorHeart") { // 诊断（心电）
        moveTo(3f, 12f); lineTo(8f, 12f); lineTo(10.5f, 6f); lineTo(14f, 18f)
        lineTo(16.5f, 12f); lineTo(21f, 12f); lineTo(21f, 14f); lineTo(17.8f, 14f)
        lineTo(14f, 21.5f); lineTo(10.5f, 10f); lineTo(9.2f, 14f); lineTo(3f, 14f); close()
    } }
    val DarkMode: ImageVector by lazy { icon("DarkMode") {        // 深色主题（弯月）
        moveTo(20f, 14.5f)
        arcTo(8.5f, 8.5f, 0f, true, true, 9.5f, 4f)
        arcTo(10f, 10f, 0f, true, false, 20f, 14.5f)
        close()
    } }
    val LightMode: ImageVector by lazy { icon("LightMode") {      // 浅色主题（太阳）
        circle(12f, 12f, 4.5f)
        moveTo(11f, 2f); lineTo(13f, 2f); lineTo(13f, 5f); lineTo(11f, 5f); close()
        moveTo(11f, 19f); lineTo(13f, 19f); lineTo(13f, 22f); lineTo(11f, 22f); close()
        moveTo(2f, 11f); lineTo(5f, 11f); lineTo(5f, 13f); lineTo(2f, 13f); close()
        moveTo(19f, 11f); lineTo(22f, 11f); lineTo(22f, 13f); lineTo(19f, 13f); close()
        moveTo(4.2f, 5.6f); lineTo(5.6f, 4.2f); lineTo(7.7f, 6.3f); lineTo(6.3f, 7.7f); close()
        moveTo(16.3f, 17.7f); lineTo(17.7f, 16.3f); lineTo(19.8f, 18.4f); lineTo(18.4f, 19.8f); close()
        moveTo(18.4f, 4.2f); lineTo(19.8f, 5.6f); lineTo(17.7f, 7.7f); lineTo(16.3f, 6.3f); close()
        moveTo(6.3f, 16.3f); lineTo(7.7f, 17.7f); lineTo(5.6f, 19.8f); lineTo(4.2f, 18.4f); close()
    } }
    val Contrast: ImageVector by lazy { icon("Contrast") {        // 跟随系统
        circle(12f, 12f, 9f, evenOddHole = 7f)
        moveTo(12f, 5f); arcTo(7f, 7f, 0f, false, true, 12f, 19f); close()
    } }
    val Login: ImageVector by lazy { icon("Login") {              // 登录
        moveTo(10f, 3f); lineTo(5f, 3f); lineTo(5f, 21f); lineTo(10f, 21f); lineTo(10f, 19f)
        lineTo(7f, 19f); lineTo(7f, 5f); lineTo(10f, 5f); close()
        moveTo(13f, 8f); lineTo(11.6f, 9.4f); lineTo(14.2f, 11f); lineTo(4f, 11f)
        lineTo(4f, 13f); lineTo(14.2f, 13f); lineTo(11.6f, 14.6f); lineTo(13f, 16f)
        lineTo(17f, 12f); close()
        moveTo(19f, 5f); lineTo(21f, 5f); lineTo(21f, 19f); lineTo(19f, 19f); close()
    } }
    val Pause: ImageVector by lazy { icon("Pause") {              // 暂停
        rect(6f, 4f, 4f, 16f); rect(14f, 4f, 4f, 16f)
    } }
    val SkipNext: ImageVector by lazy { icon("SkipNext") {        // 下一集
        moveTo(6f, 5f); lineTo(16f, 12f); lineTo(6f, 19f); close()
        rect(16.5f, 5f, 2.5f, 14f)
    } }
    val Speed: ImageVector by lazy { icon("Speed") {              // 倍速（仪表）
        moveTo(12f, 4f)
        arcTo(9f, 9f, 0f, true, false, 3f, 15f)
        lineTo(5f, 15f)
        arcTo(7f, 7f, 0f, true, true, 12f, 6f)
        arcTo(7f, 7f, 0f, true, true, 19f, 15f)
        lineTo(21f, 15f)
        arcTo(9f, 9f, 0f, true, false, 12f, 4f)
        close()
        moveTo(15.5f, 9.5f); lineTo(12.8f, 14.2f); lineTo(11.2f, 13f); close()
        circle(12f, 15f, 1.8f)
    } }
    val PictureInPicture: ImageVector by lazy { icon("PictureInPicture") { // 画中画
        moveTo(3f, 5f); lineTo(21f, 5f); lineTo(21f, 19f); lineTo(3f, 19f); close()
        moveTo(5f, 7f); lineTo(5f, 17f); lineTo(19f, 17f); lineTo(19f, 7f); close()
        rect(12f, 12f, 7f, 5f)
    } }
    val Fullscreen: ImageVector by lazy { icon("Fullscreen") {    // 全屏
        moveTo(4f, 9f); lineTo(4f, 4f); lineTo(9f, 4f); lineTo(9f, 6f); lineTo(6f, 6f)
        lineTo(6f, 9f); close()
        moveTo(15f, 4f); lineTo(20f, 4f); lineTo(20f, 9f); lineTo(18f, 9f); lineTo(18f, 6f)
        lineTo(15f, 6f); close()
        moveTo(4f, 15f); lineTo(6f, 15f); lineTo(6f, 18f); lineTo(9f, 18f); lineTo(9f, 20f)
        lineTo(4f, 20f); close()
        moveTo(18f, 15f); lineTo(20f, 15f); lineTo(20f, 20f); lineTo(15f, 20f); lineTo(15f, 18f)
        lineTo(18f, 18f); close()
    } }
    val Route: ImageVector by lazy { icon("Route") {              // 线路
        circle(6f, 6f, 2.6f); circle(18f, 18f, 2.6f)
        moveTo(6f, 10.5f); lineTo(6f, 14f)
        arcTo(4f, 4f, 0f, false, false, 10f, 18f)
        lineTo(13.5f, 18f); lineTo(13.5f, 16f); lineTo(10f, 16f)
        arcTo(2f, 2f, 0f, false, true, 8f, 14f)
        lineTo(8f, 10.5f); close()
    } }
    val HighQuality: ImageVector by lazy { icon("HighQuality") {  // 清晰度
        rect(3f, 6f, 18f, 12f)
        moveTo(6f, 15.5f); lineTo(6f, 9f); lineTo(7.8f, 9f); lineTo(7.8f, 11.2f)
        lineTo(9.8f, 11.2f); lineTo(9.8f, 9f); lineTo(11.6f, 9f); lineTo(11.6f, 15.5f)
        lineTo(9.8f, 15.5f); lineTo(9.8f, 13f); lineTo(7.8f, 13f); lineTo(7.8f, 15.5f); close()
        moveTo(13.5f, 9f); lineTo(16f, 9f)
        arcTo(3.25f, 3.25f, 0f, false, true, 16f, 15.5f)
        lineTo(13.5f, 15.5f); close()
    } }
    val PlayCircle: ImageVector by lazy { icon("PlayCircle") {    // 当前集/播放
        circle(12f, 12f, 9f)
        moveTo(10f, 8.5f); lineTo(16f, 12f); lineTo(10f, 15.5f); close()
    } }
    val Article: ImageVector by lazy { icon("Article") {          // 图文
        rect(5f, 3f, 14f, 18f)
        moveTo(8f, 7f); lineTo(16f, 7f); lineTo(16f, 9f); lineTo(8f, 9f); close()
        moveTo(8f, 11f); lineTo(16f, 11f); lineTo(16f, 12.6f); lineTo(8f, 12.6f); close()
        moveTo(8f, 14.4f); lineTo(13f, 14.4f); lineTo(13f, 16f); lineTo(8f, 16f); close()
    } }
    val PhotoLibrary: ImageVector by lazy { icon("PhotoLibrary") { // 图集
        rect(4f, 5f, 16f, 14f)
        circle(9f, 10f, 1.8f)
        moveTo(5f, 17f); lineTo(10f, 12.5f); lineTo(13f, 15f); lineTo(15.5f, 13f)
        lineTo(19f, 16f); lineTo(19f, 17f); close()
    } }
    val Download: ImageVector by lazy { icon("Download") {        // 保存图片
        moveTo(11f, 3f); lineTo(13f, 3f); lineTo(13f, 12.2f); lineTo(15.6f, 9.6f)
        lineTo(17f, 11f); lineTo(12f, 16f); lineTo(7f, 11f); lineTo(8.4f, 9.6f)
        lineTo(11f, 12.2f); close()
        rect(5f, 18f, 14f, 2.5f)
    } }
    val Undo: ImageVector by lazy { icon("Undo") {                // 回滚
        moveTo(9f, 5f); lineTo(4f, 10f); lineTo(9f, 15f); lineTo(9f, 12f)
        lineTo(14f, 12f)
        arcTo(4f, 4f, 0f, false, true, 18f, 16f)
        lineTo(18f, 19f)
        arcTo(7f, 7f, 0f, false, false, 11f, 12f)
        lineTo(11f, 10f); lineTo(9f, 10f); close()
    } }
    val Movie: ImageVector by lazy { icon("Movie") {              // 空状态/封面占位
        rect(3f, 5f, 18f, 14f)
        moveTo(7f, 5f); lineTo(9f, 5f); lineTo(9f, 19f); lineTo(7f, 19f); close()
        moveTo(15f, 5f); lineTo(17f, 5f); lineTo(17f, 19f); lineTo(15f, 19f); close()
        moveTo(3f, 9f); lineTo(7f, 9f); lineTo(7f, 11f); lineTo(3f, 11f); close()
        moveTo(3f, 13f); lineTo(7f, 13f); lineTo(7f, 15f); lineTo(3f, 15f); close()
        moveTo(17f, 9f); lineTo(21f, 9f); lineTo(21f, 11f); lineTo(17f, 11f); close()
        moveTo(17f, 13f); lineTo(21f, 13f); lineTo(21f, 15f); lineTo(17f, 15f); close()
    } }
    val CloudOff: ImageVector by lazy { icon("CloudOff") {        // 网络错误
        moveTo(19.5f, 10.5f)
        arcTo(5f, 5f, 0f, false, true, 17f, 19f)
        lineTo(7f, 19f)
        arcTo(4.5f, 4.5f, 0f, false, true, 7.5f, 10.2f)
        arcTo(6f, 6f, 0f, false, true, 18.5f, 8.5f)
        lineTo(19f, 10f); close()
        moveTo(3f, 4.4f); lineTo(4.4f, 3f); lineTo(21f, 19.6f); lineTo(19.6f, 21f); close()
    } }
    val TimerOff: ImageVector by lazy { icon("TimerOff") {        // 超时
        circle(12f, 13f, 7.5f, evenOddHole = 5.5f)
        rect(10f, 2.5f, 4f, 2f)
        moveTo(11f, 9f); lineTo(13f, 9f); lineTo(13f, 13f); lineTo(15.5f, 14.5f)
        lineTo(14.5f, 16.2f); lineTo(11f, 14f); close()
    } }
    /** 品牌小金三角（顶栏 16dp 标记，同 APK 图标三角简化版） */
    val BrandMark: ImageVector by lazy { icon("BrandMark") {
        moveTo(7f, 4.5f); quadTo(7f, 3.5f, 8.5f, 4.4f)
        lineTo(17.5f, 10.2f); quadTo(19f, 12f, 17.5f, 13.8f)
        lineTo(8.5f, 19.6f); quadTo(7f, 20.5f, 7f, 19.5f); close()
        moveTo(15.5f, 5.5f)
        arcTo(3.2f, 3.2f, 0f, true, true, 18.7f, 2.3f)
        arcTo(3.8f, 3.8f, 0f, true, false, 15.5f, 5.5f)
        close()
    } }
}

private fun icon(name: String, block: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) { block() }
    }.build()

private fun PathBuilder.rect(x: Float, y: Float, w: Float, h: Float) {
    moveTo(x, y); lineTo(x + w, y); lineTo(x + w, y + h); lineTo(x, y + h); close()
}

private fun PathBuilder.circle(cx: Float, cy: Float, r: Float, evenOddHole: Float? = null) {
    moveTo(cx - r, cy)
    arcTo(r, r, 0f, true, false, cx + r, cy)
    arcTo(r, r, 0f, true, false, cx - r, cy)
    close()
    if (evenOddHole != null) {
        moveTo(cx - evenOddHole, cy)
        arcTo(evenOddHole, evenOddHole, 0f, true, false, cx + evenOddHole, cy)
        arcTo(evenOddHole, evenOddHole, 0f, true, false, cx - evenOddHole, cy)
        close()
    }
}
