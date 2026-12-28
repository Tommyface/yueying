package com.yueying.player.ui

/**
 * Predictive back 全链路（批次B，Android 16 / targetSdk 36 适配）。
 *
 * 背景：targetSdk 36 起 predictive back 系统动画默认开启，
 * onBackPressed / KEYCODE_BACK 不再派发（全仓本就没有这两处，
 * 返回全走 BackHandler = OnBackPressedCallback，天然兼容）。
 * 但普通 BackHandler 只在手势提交时触发一次，抽屉/sheet/详情
 * 这类自绘浮层没有跟手预览：手指拖到一半松手取消时界面纹丝
 * 不动，提交时又瞬间消失。本文件用 PredictiveBackHandler
 * （activity-compose 1.8+，当前 1.9.3 已含）把 progress 暴露
 * 给浮层做跟手变换：sheet 下滑+遮罩变淡、详情页按滑动边缘
 * 方向横移+缩小，取消时动画回弹，提交才真正关闭。
 *
 * 纪律：
 * - 注册位置与被替换的 BackHandler 保持一致（dispatcher 是
 *   后注册的 enabled handler 优先），不改变既有返回优先级分层。
 * - enabled 只在「确有浮层可关」时为 true；无浮层时不拦截，
 *   系统 back-to-home 预览动画才能正常播放（首页根层即如此，
 *   不要给根层加常开 handler）。
 * - progress 只在 graphicsLayer / drawBehind 里读（绘制阶段），
 *   手势滑动不触发整页重组，播放器/列表不受影响。
 * - 取消（CancellationException）必须回弹后重抛，吞掉会破坏
 *   协程取消语义；回弹动画走独立 scope，因为 handler 协程
 *   本身已在取消中。
 */

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 一次 predictive back 手势的快照：进度 0~1 + 滑动边缘。 */
internal data class PredictiveBackState(
    val progress: Float = 0f,
    /** BackEventCompat.EDGE_LEFT / EDGE_RIGHT；按键返回无边缘，
     *  activity 1.9.3 的 BackEventCompat 无 EDGE_NONE 常量，
     *  用 -1 作哨兵（变换只判 EDGE_RIGHT，其余按左边缘）。 */
    val swipeEdge: Int = -1,
)

/**
 * 注册 predictive back 并返回跟手状态。手势提交后调用 [onBack]
 * （关闭浮层/返回上一页的既有逻辑原样传入）；取消则进度动画
 * 回弹到 0，浮层保持打开。按键/三键导航返回时 progress 流
 * 直接完成（无中间事件），行为与旧 BackHandler 一致。
 */
@Composable
internal fun rememberPredictiveBack(
    enabled: Boolean,
    onBack: () -> Unit,
): State<PredictiveBackState> {
    val state = remember { mutableStateOf(PredictiveBackState()) }
    val progressAnim = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    PredictiveBackHandler(enabled = enabled) { progressFlow ->
        try {
            progressFlow.collect { event ->
                progressAnim.snapTo(event.progress.coerceIn(0f, 1f))
                state.value = PredictiveBackState(
                    progressAnim.value, event.swipeEdge)
            }
            // 手势提交：先复位再关闭，浮层下次打开不带残余变换
            state.value = PredictiveBackState()
            progressAnim.snapTo(0f)
            onBack()
        } catch (e: CancellationException) {
            // 手势取消：进度回弹，浮层不关。回弹在独立 scope 跑
            // （本协程已取消），随后重抛取消异常。
            val edge = state.value.swipeEdge
            scope.launch {
                progressAnim.animateTo(0f, tween(180)) {
                    state.value = PredictiveBackState(value, edge)
                }
                state.value = PredictiveBackState()
            }
            throw e
        }
    }
    return state
}

/**
 * 底部 sheet 跟手变换：随进度下滑（最多自身高度 22%）+ 轻微
 * 缩小/变淡，预览「关掉它」的去向。只读绘制阶段状态。
 */
internal fun Modifier.predictiveBackSheet(
    state: State<PredictiveBackState>,
): Modifier = graphicsLayer {
    val p = state.value.progress
    translationY = size.height * 0.22f * p
    val scale = 1f - 0.04f * p
    scaleX = scale
    scaleY = scale
    alpha = 1f - 0.25f * p
}

/**
 * 详情页跟手变换：按滑动边缘方向横移（左边缘右移、右边缘左移，
 * 最多屏宽 24%）+ 缩小露出下层首页，与系统 cross-activity
 * 预览的视觉语言一致。按键返回（EDGE_NONE）无中间进度，
 * 不产生变换、直接关闭。
 */
internal fun Modifier.predictiveBackPage(
    state: State<PredictiveBackState>,
): Modifier = graphicsLayer {
    val s = state.value
    val p = s.progress
    val direction = if (s.swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
    translationX = direction * size.width * 0.24f * p
    val scale = 1f - 0.05f * p
    scaleX = scale
    scaleY = scale
    alpha = 1f - 0.2f * p
}

/**
 * 浮层遮罩：黑 alpha 随进度变淡（sheet 关闭时下层逐渐显形）。
 * 用 drawBehind 而非 background(alpha=)：后者要在组合阶段读
 * progress 导致整层重组；drawBehind 只重绘。调用方原有
 * .background(黑 alpha) 换成这个即可，clickable 顺序不变。
 */
internal fun Modifier.predictiveBackScrim(
    state: State<PredictiveBackState>,
    maxAlpha: Float = 0.55f,
): Modifier = drawBehind {
    val alpha = maxAlpha * (1f - state.value.progress)
    if (alpha > 0f) {
        drawRect(
            color = Color.Black.copy(alpha = alpha),
            topLeft = Offset.Zero,
            size = Size(size.width, size.height),
        )
    }
}
