package com.yueying.player.ui

import android.app.ActivityManager
import android.content.Context
import android.graphics.RenderEffect
import android.graphics.RenderNode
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

    /** 反射探测结果缓存：方法存在性进程内不变，只探一次。 */
    @Volatile private var backdropApi: Boolean? = null

    fun hasBackdropApi(): Boolean = backdropApi ?: synchronized(this) {
        backdropApi ?: runCatching {
            RenderNode::class.java.getMethod(
                "setBackdropRenderEffect", RenderEffect::class.java)
            true
        }.getOrDefault(false).also { backdropApi = it }
    }

    /** 运行时判定：省电模式会变，每次重组现读；其余为设备常量。 */
    fun runtimeEnabled(context: Context): Boolean = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? ActivityManager
        val pm = context.getSystemService(Context.POWER_SERVICE)
            as? PowerManager
        enabled(
            sdkInt = Build.VERSION.SDK_INT,
            hasBackdropApi = hasBackdropApi(),
            isLowRamDevice = am?.isLowRamDevice ?: true,
            memoryClassMb = am?.memoryClass ?: 0,
            powerSaveMode = pm?.isPowerSaveMode ?: true,
        )
    }.getOrDefault(false)
}
