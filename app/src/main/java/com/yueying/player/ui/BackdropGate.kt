package com.yueying.player.ui

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * 真 backdrop blur 门禁（批次E）。
 *
 * Compose 1.11 无 progressive blur / backdrop API，运行时真模糊靠
 * Android 37.2+ 的 RenderNode.setBackdropRenderEffect（反射探测，
 * compileSdk 36 的 stub 里没有此方法，绝不直引）。满足全部条件
 * 才启用，任一不满足回落现有假玻璃（半透明面+描边），行为不变：
 * - SDK_INT >= 37 且反射确认 setBackdropRenderEffect 存在；
 * - 非低端机：!isLowRamDevice 且 memoryClass > 128MB；
 * - 非省电模式：!PowerManager.isPowerSaveMode。
 * 只给顶栏/底栏/抽屉等静态玻璃面启用（glassSurface backdrop=true），
 * 列表行卡/刷剧流不启用防掉帧。
 */
internal object BackdropGate {

    /** 纯逻辑判定（可单测）：全部条件与运算，任一否即回落假玻璃。 */
    fun enabled(
        sdkInt: Int,
        hasBackdropApi: Boolean,
        isLowRamDevice: Boolean,
        memoryClassMb: Int,
        powerSaveMode: Boolean,
    ): Boolean =
        sdkInt >= 37 && hasBackdropApi && !isLowRamDevice &&
            memoryClassMb > 128 && !powerSaveMode

    /**
     * Compose 1.13 progressive blur 门禁：API 33+（RenderEffect
     * shader），低端/省电口径与 backdrop 一致。只糊自身内容
     * （封面占位/hero 底部渐糊），不糊背景。
     */
    fun progressiveEnabled(
        sdkInt: Int, isLowRamDevice: Boolean,
        memoryClassMb: Int, powerSaveMode: Boolean,
    ): Boolean =
        sdkInt >= 33 && !isLowRamDevice &&
            memoryClassMb > 128 && !powerSaveMode

    /**
     * Compose 1.13 Dialog/Popup 窗口模糊门禁：跨窗口 blur
     * API 31+，低端/省电口径同上；系统关跨窗口 blur 时平台
     * 自动回落普通 scrim，无需额外判定。
     */
    fun windowBlurEnabled(
        sdkInt: Int, isLowRamDevice: Boolean,
        memoryClassMb: Int, powerSaveMode: Boolean,
    ): Boolean =
        sdkInt >= 31 && !isLowRamDevice &&
            memoryClassMb > 128 && !powerSaveMode

    /** 反射探测结果缓存：方法存在性进程内不变，只探一次。 */
    @Volatile private var backdropApi: Boolean? = null

    /**
     * 探测 `RenderNode.setBackdropRenderEffect` 是否存在。
     *
     * 一律按**类名**反射（Class.forName），绝不 import / 直引
     * `android.graphics.RenderNode`（API 29）与 `android.graphics.RenderEffect`
     * （API 31）：直引会让 API<29 的方法校验阶段解析不到类型，抛
     * NoClassDefFoundError 且 runCatching 拦不住（真机 Redmi K20 Pro /
     * Android 9 启动首帧必崩，见 BackdropBlur29 文件头）。
     */
    fun hasBackdropApi(): Boolean = backdropApi ?: synchronized(this) {
        backdropApi ?: runCatching {
            val nodeCls = Class.forName("android.graphics.RenderNode")
            val effectCls = Class.forName("android.graphics.RenderEffect")
            nodeCls.getMethod("setBackdropRenderEffect", effectCls)
            true
        }.getOrDefault(false).also { backdropApi = it }
    }

    /** 设备三元组：(低端, memoryClass, 省电)；读不到按最保守回落。 */
    private fun deviceState(context: Context): Triple<Boolean, Int, Boolean> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? ActivityManager
        val pm = context.getSystemService(Context.POWER_SERVICE)
            as? PowerManager
        return Triple(am?.isLowRamDevice ?: true,
            am?.memoryClass ?: 0, pm?.isPowerSaveMode ?: true)
    }

    /** 运行时判定：省电模式会变，每次重组现读；其余为设备常量。 */
    fun runtimeEnabled(context: Context): Boolean = runCatching {
        val (low, mem, save) = deviceState(context)
        enabled(Build.VERSION.SDK_INT, hasBackdropApi(), low, mem, save)
    }.getOrDefault(false)

    fun runtimeProgressiveEnabled(context: Context): Boolean =
        runCatching {
            val (low, mem, save) = deviceState(context)
            progressiveEnabled(Build.VERSION.SDK_INT, low, mem, save)
        }.getOrDefault(false)

    fun runtimeWindowBlurEnabled(context: Context): Boolean =
        runCatching {
            val (low, mem, save) = deviceState(context)
            windowBlurEnabled(Build.VERSION.SDK_INT, low, mem, save)
        }.getOrDefault(false)
}
