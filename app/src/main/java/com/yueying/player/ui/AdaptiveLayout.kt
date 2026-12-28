package com.yueying.player.ui

/**
 * 大屏布局兜底（批次B，Android 16 / targetSdk 36 适配）。
 *
 * Android 16 起 targetSdk 36 的应用在 smallestWidth >= 600dp 的
 * 显示器（平板/展开的折叠屏）上，orientation / resizability /
 * aspect ratio 限制被系统忽略：manifest 的 screenOrientation、
 * resizeableActivity=false、运行时 setRequestedOrientation()
 * 的横竖屏锁定全部失效，应用必须填满整个窗口。本应用 manifest
 * 本就没有方向锁、resizeableActivity=true，唯一的方向锁是播放器
 * 全屏的 SENSOR_LANDSCAPE——大屏上它会被忽略，故全屏在大屏上
 * 降级为「窗口内沉浸」（不请求方向、只藏系统栏+舞台占满窗口
 * 高度），见 PlayerScreen.setLandscape。
 *
 * 布局兜底原则（不做双栏重构，只防拉伸失控）：
 * - 内容列最大宽 960dp 居中（详情/首页），背景仍全屏延伸；
 * - sheet 最大宽 640dp 居中，不再横贯平板全宽；
 * - 封面/分类网格由固定列数改自适应列宽，手机上列数不变
 *   （3 列封面 ≈104dp/列、2 列源卡 ≈150dp/列），大屏自动增列；
 * - 底部胶囊导航最大宽 520dp 居中。
 * 手机（sw<600dp）所有数值与改动前一致。
 */

import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Android 16 忽略方向锁的大屏门槛：smallestWidth >= 600dp。 */
internal const val LARGE_SCREEN_SMALLEST_WIDTH_DP = 600

/** 当前窗口是否大屏（平板/展开折叠屏/大窗口分屏）。 */
@Composable
internal fun isLargeScreen(): Boolean =
    LocalConfiguration.current.smallestScreenWidthDp >=
        LARGE_SCREEN_SMALLEST_WIDTH_DP

/** 内容列最大宽：详情/首页正文居中上限，背景不受限。 */
internal val YueContentMaxWidth = 960.dp

/** 底部 sheet 最大宽（源抽屉/订阅抽屉/分类/模式切换）。 */
internal val YueSheetMaxWidth = 640.dp

/**
 * 全宽列的水平内边距：窗口宽超过内容上限时把多余宽度对半
 * 分到两侧实现居中，否则用设计稿边距 [base]。用于 LazyColumn
 * contentPadding / Column padding，不改布局结构。
 */
@Composable
internal fun yueContentSidePadding(base: Dp = 14.dp): Dp {
    val widthDp = LocalConfiguration.current.screenWidthDp.dp
    val extra = (widthDp - YueContentMaxWidth) / 2
    return if (extra > base) extra else base
}

/** sheet 宽度钳制：fillMaxWidth 之前套用，大屏居中不横贯。 */
internal fun Modifier.yueSheetWidth(): Modifier =
    widthIn(max = YueSheetMaxWidth)
