package com.yueying.player.ui

import android.view.Window
import android.view.WindowInsetsController
import androidx.annotation.RequiresApi

/**
 * 系统栏图标明暗设置的 API 30+ 实现（批次F 启动闪退修复）。
 *
 * 与 [BackdropBlur29] 同一类问题：`android.view.WindowInsetsController` 以及
 * `Window.getInsetsController()` 都是 **API 30（Android 11）** 才有的。
 * 直接写 `w.insetsController?.setSystemBarsAppearance(...)` 时，Kotlin 会生成
 * 一个 `WindowInsetsController` 类型的局部变量，Android 9 的 ART 在**方法校验
 * 阶段**解析不到这个类就抛 `NoClassDefFoundError`——`if (SDK_INT >= 30)` 挡不住，
 * 因为校验发生在方法执行之前，`runCatching` 也拦不到。
 *
 * 真机基线：Redmi K20 Pro / Android 9 / SDK 28 上 `YueThemeKt.glassSurface`
 * （RenderNode）与 `MainActivityKt.YueYingApp`（本类对应的 insetsController）
 * 是同一种崩溃模式，一起清点修复。
 *
 * 调用约定：一律写成
 * `if (Build.VERSION.SDK_INT >= 30) SystemBars30.applyLightIcons(window, a, b)`，
 * 让本类只在 30+ 被加载；本类签名里不出现 `WindowInsetsController`。
 */
@RequiresApi(30)
internal object SystemBars30 {

    /**
     * 设置状态栏/导航栏图标深浅。
     *
     * @param lightStatus true = 状态栏用深色图标（浅色底），false = 浅色图标
     * @param lightNav    同上，作用于导航栏
     *
     * 两个都传 false 等价于图标恒浅色（黑底全屏场景），与原有
     * `setSystemBarsAppearance(0, mask)` 行为一致；未指定的位一律清掉。
     */
    fun applyLightIcons(window: Window, lightStatus: Boolean, lightNav: Boolean) {
        val controller = window.insetsController ?: return
        val lightStatusFlag = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        val lightNavFlag = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        var appearance = 0
        if (lightStatus) appearance = appearance or lightStatusFlag
        if (lightNav) appearance = appearance or lightNavFlag
        controller.setSystemBarsAppearance(appearance, lightStatusFlag or lightNavFlag)
    }
}
