package com.yueying.player.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 隐私三件套（M 批 #10）：无痕 / 封面模糊 / 防截屏。
 *
 * - 无痕：不记播放历史、搜索历史、阅读进度，不跑收藏追更与自动更新
 *   检查。会话级开关、不持久化——冷启动恒关，避免用户忘了开着导致
 *   进度全丢还以为是 bug；与成人模式不持久化同一纪律。
 * - 封面模糊：全部 CoverImage 模糊（API 31+ 真模糊，低版本暗色遮罩）。
 *   持久化。
 * - 防截屏：FLAG_SECURE（截屏/录屏/最近任务缩略图全黑）。持久化，
 *   MainActivity 观察 [secureScreen] 即时生效。
 *
 * 状态用 Compose mutableState 承载（同 PipState 先例），任意组合读到
 * 即订阅，开关切换全 UI 立即生效，不必重启/重进页面。
 */
object PrivacySettings {
    private const val PREFS = "privacy"

    var incognito by mutableStateOf(false)
        private set
    var blurCovers by mutableStateOf(false)
        private set
    var secureScreen by mutableStateOf(false)
        private set

    @Volatile private var loaded = false

    /** 启动载入持久项（MainActivity.onCreate 调用，prefs 小读不堵首帧）。 */
    fun load(context: Context) {
        if (loaded) return
        loaded = true
        // 偏好损坏（类型错位）不许在 onCreate 抛错：降级默认值进 App
        runCatching {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            blurCovers = p.safeBoolean("blur_covers", false)
            secureScreen = p.safeBoolean("secure_screen", false)
        }
        // incognito 不读盘：恒会话级
    }

    fun updateIncognito(on: Boolean) { incognito = on }

    fun setBlurCovers(context: Context, on: Boolean) {
        blurCovers = on
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("blur_covers", on).apply()
    }

    fun setSecureScreen(context: Context, on: Boolean) {
        secureScreen = on
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("secure_screen", on).apply()
    }
}
