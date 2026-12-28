package com.yueying.player.data.ai

import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.yueying.player.data.safeBoolean

/**
 * 端侧 AI 增强开关与能力门禁（批次 F4）。
 *
 * 默认关（路线 F：可选件默认关）。开启后规则降级立即生效
 * （AiEnhance 纯本地逻辑）；端侧模型只作能力探测——设备带
 * AICore（com.google.android.aicore，Gemini Nano 宿主）且
 * API 足够时标记可用，未来接 ML Kit GenAI 时在此增强，
 * 现阶段不引入新依赖、不上传任何数据、无模型不影响功能。
 */
object AiSettings {
    private const val PREFS = "ai_enhance"
    private const val KEY_ENABLED = "enabled"

    var enabled by mutableStateOf(false)
        private set

    /** 端侧模型能力：NONE=只有规则降级；AICORE=设备带 AICore。 */
    enum class Capability { NONE, AICORE }

    var capability by mutableStateOf(Capability.NONE)
        private set

    @Volatile private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            enabled = p.safeBoolean(KEY_ENABLED, false)
        }
        capability = detectCapability(context)
    }

    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_ENABLED, on).apply()
        }
    }

    /**
     * 能力门禁：AICore 包存在且 API >= 34（Gemini Nano 宿主要求）
     * 才标记可用；探测失败一律 NONE，规则降级完整可用。
     */
    fun detectCapability(context: Context): Capability = runCatching {
        if (Build.VERSION.SDK_INT < 34) return@runCatching Capability.NONE
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo("com.google.android.aicore", 0)
        Capability.AICORE
    }.getOrDefault(Capability.NONE)

    /** 设置页展示用的一行状态说明。 */
    fun statusText(): String = when {
        !enabled -> "默认关"
        capability == Capability.AICORE -> "已开启 · 端侧模型可用（规则+模型增强）"
        else -> "已开启 · 规则增强（本机无端侧模型）"
    }
}
