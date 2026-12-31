package com.yueying.player.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * 真 backdrop blur 的 API 29+ 实现（批次F 启动闪退修复）。
 *
 * 为什么必须单独成类、调用方只拿 `Any?`：
 * `android.graphics.RenderNode` 是 **API 29（Android 10）** 才有的类，
 * `android.graphics.RenderEffect` 是 **API 31** 才有的类。之前这两个类被
 * 直接写在 `YueThemeKt.glassSurface` 里（`RenderNode("yueGlassBackdrop")`、
 * `RenderEffect.createBlurEffect(...)`），虽然包在 `runCatching` 里且分支在
 * 低版本不会执行，但 Android 9 的 ART 在**方法校验阶段**就会解析方法体里
 * 引用到的类型，解析失败直接抛 `NoClassDefFoundError`——`runCatching` 根本
 * 拦不到（校验错误不是运行期指令异常）。真机复现：
 * Redmi K20 Pro / Android 9 / SDK 28，
 * `java.lang.NoClassDefFoundError: Failed resolution of: Landroid/graphics/RenderNode;`
 * `at com.yueying.player.ui.YueThemeKt.glassSurface-3tXnx4A(YueTheme.kt:130)`
 * `at com.yueying.player.ui.HomeShellKt.HomeTopBar(HomeShell.kt:120)`
 * → 开机首帧顶栏就崩。
 *
 * 隔离规则（改这个文件时守住）：
 * - 本类只在 `Build.VERSION.SDK_INT >= 29`（门禁实际要求 >= 37）时才被首次
 *   调用，低版本永不加载，所以里面的 RenderNode 引用是安全的；
 * - 本类对外签名只出现 `Any?` / 基本类型，绝不把 RenderNode 写进参数或
 *   返回类型，否则调用方的方法校验又会被牵连；
 * - RenderEffect 相关代码再往下锁一层（API 31+ 方法），29/30 校验不到它。
 */
@RequiresApi(29)
internal object BackdropBlur29 {

    /** 建一个记录节点；失败返回 null，调用方回落假玻璃。 */
    fun newNode(): Any? = runCatching { RenderNode("yueGlassBackdrop") }.getOrNull()

    /**
     * 记录 tint/描边并挂 backdrop effect 后画到原生 canvas。
     * 返回 false 表示这一步不可用，调用方按假玻璃补画，绝不留空白面。
     */
    fun draw(
        node: Any?,
        canvas: Canvas,
        width: Int,
        height: Int,
        radiusPx: Float,
        tintColor: Int,
        strokeColor: Int,
        strokeWidthPx: Float,
        blurPx: Float,
    ): Boolean {
        val rn = node as? RenderNode ?: return false
        return runCatching {
            rn.setPosition(0, 0, width, height)
            val recording = rn.beginRecording(width, height)
            try {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                paint.color = tintColor
                recording.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(),
                    radiusPx, radiusPx, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = strokeWidthPx
                paint.color = strokeColor
                val inset = paint.strokeWidth / 2f
                recording.drawRoundRect(inset, inset, width - inset, height - inset,
                    radiusPx, radiusPx, paint)
            } finally {
                rn.endRecording()
            }
            // 挂 blur 失败不阻断绘制：画出来的就是 tint+描边（等价假玻璃）
            if (Build.VERSION.SDK_INT >= 31) applyBackdropBlur(rn, blurPx)
            canvas.drawRenderNode(rn)
            true
        }.getOrDefault(false)
    }

    /**
     * API 31+ 才能构造 RenderEffect；`setBackdropRenderEffect` 是 API 37.2+
     * 的隐藏方法，compileSdk stub 里没有，只能按名字反射调用（绝不直引）。
     */
    @RequiresApi(31)
    private fun applyBackdropBlur(node: RenderNode, blurPx: Float) {
        val effect = RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP)
        runCatching {
            node.javaClass
                .getMethod("setBackdropRenderEffect", RenderEffect::class.java)
                .invoke(node, effect)
        }
    }
}
