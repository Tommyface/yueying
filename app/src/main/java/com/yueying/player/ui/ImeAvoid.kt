package com.yueying.player.ui

import android.graphics.Rect
import android.view.ViewTreeObserver
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import kotlin.math.roundToInt

/**
 * 键盘（IME）避让：把底部弹层抬到键盘上边沿（批次G，真机 bug 修复）。
 *
 * 为什么不能只靠 manifest 的 `windowSoftInputMode="adjustResize"`：
 * 本仓 `MainActivity` 调了 `enableEdgeToEdge()`（`decorFitsSystemWindows=false`），
 * 窗口不再被 IME 缩小；而 `WindowInsets.ime` 在 **API < 30 恒为 0**（compat
 * 没有 IME inset 类型）。两个条件叠加，Android 9 上底部弹层就整块留在屏幕
 * 底边、被键盘盖住——真机 Redmi K20 Pro（SDK 28）成人模式口令框实测：
 * 只有弹层顶端一条露在键盘上方，输入框完全看不见。
 *
 * 所以改成「实测重叠量再平移」，不依赖任何一方的推断：
 * - IME 顶边：根视图 `getWindowVisibleDisplayFrame()` 反推（screen 坐标减
 *   窗口在屏幕上的 Y，换成 window 坐标）——这条在沉浸式/edge-to-edge 下依然
 *   有效，是 API 30 之前唯一可靠的键盘位置来源；
 * - 弹层底边：`localToWindow` 量未平移时的布局坐标；
 * - 重叠 = max(0, 弹层底 - IME 顶)，用 `graphicsLayer.translationY` 平移
 *   （不改布局坐标，不会形成「平移→重测→再平移」的反馈）。
 *
 * 关键性质：窗口若真被缩小（其它 ROM 或非 edge-to-edge 场景），弹层底 ≤ IME 顶，
 * 重叠为 0，自动退化成无操作——不会像直接叠 `imePadding()` 那样双算。
 * 无键盘时同样为 0。
 */
@Composable
internal fun Modifier.avoidImeOverlap(): Modifier {
    val view = LocalView.current
    val statusBarPx = WindowInsets.statusBars.getTop(LocalDensity.current)
    // IME 顶边（window 坐标）。Int.MIN_VALUE = 还没量过
    var imeTop by remember { mutableIntStateOf(Int.MIN_VALUE) }
    var top by remember { mutableIntStateOf(0) }
    var height by remember { mutableIntStateOf(0) }

    DisposableEffect(view) {
        val vto = view.viewTreeObserver
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            val frame = Rect()
            view.getWindowVisibleDisplayFrame(frame)
            val loc = IntArray(2)
            view.rootView.getLocationOnScreen(loc)
            imeTop = frame.bottom - loc[1]
        }
        vto.addOnGlobalLayoutListener(listener)
        onDispose { vto.removeOnGlobalLayoutListener(listener) }
    }

    val layoutBottom = top + height
    val lift = if (imeTop == Int.MIN_VALUE || height == 0) 0 else {
        val overlap = (layoutBottom - imeTop).coerceAtLeast(0)
        // 抬升量封顶：弹层顶不许被推进状态栏（内容本身可滚动，超出的靠滚）
        overlap.coerceAtMost((top - statusBarPx).coerceAtLeast(0))
    }

    return this
        .onGloballyPositioned { coords ->
            top = coords.localToWindow(Offset.Zero).y.roundToInt()
            height = coords.size.height
        }
        .graphicsLayer { translationY = -lift.toFloat() }
}
