package com.yueying.player.data

import android.content.Context

/**
 * 跳过片头片尾配置（P2-20）：自动跳过开关 + 片头/片尾秒数。
 * 默认关闭（不改变既有播放行为），开启后默认各跳 90 秒，用户在
 * 「我的 → 播放设置」调整，存 SharedPreferences「ui」（与主题同档，
 * DataStore 迁移为 P2-23，届时一并搬）。
 */
data class SkipIntroOutro(
    val enabled: Boolean = false,
    val introSec: Int = 90,
    val outroSec: Int = 90,
) {
    fun sanitized(): SkipIntroOutro = copy(
        introSec = introSec.coerceIn(0, MAX_SEC),
        outroSec = outroSec.coerceIn(0, MAX_SEC),
    )

    companion object { const val MAX_SEC = 300 }
}

object PlaybackSettings {
    private const val KEY_ENABLED = "skip_intro_outro_enabled"
    private const val KEY_INTRO = "skip_intro_sec"
    private const val KEY_OUTRO = "skip_outro_sec"

    fun load(context: Context): SkipIntroOutro = runCatching {
        val prefs = context.getSharedPreferences("ui", 0)
        SkipIntroOutro(
            enabled = prefs.safeBoolean(KEY_ENABLED, false),
            introSec = prefs.safeInt(KEY_INTRO, 90),
            outroSec = prefs.safeInt(KEY_OUTRO, 90),
        ).sanitized()
    }.getOrDefault(SkipIntroOutro()) // 偏好类型损坏降级默认，不拖垮预载

    fun save(context: Context, config: SkipIntroOutro) {
        val c = config.sanitized()
        context.getSharedPreferences("ui", 0).edit()
            .putBoolean(KEY_ENABLED, c.enabled)
            .putInt(KEY_INTRO, c.introSec)
            .putInt(KEY_OUTRO, c.outroSec)
            .apply()
    }
}

/**
 * 跳过判定纯逻辑（P2-20，可单测）：播放器轮询进度时调用。
 *
 * 防误跳护栏：
 * - 总时长未知（直播/未就绪）不跳；
 * - 短视频（≤3 分钟，如短剧单集）不跳，片头片尾秒数对它无意义；
 * - 片头只在位置落在片头区间内跳一次（alreadyDone 由调用方按集记账，
 *   用户手动拖回片头不再被自动弹走）；续播点已越过片头则不跳；
 * - 片尾只在有下一集时触发（无下一集让它自然播完，不提前结束）。
 */
object SkipLogic {
    private const val MIN_DURATION_MS = 180_000L

    /** 返回片头跳过目标位置（ms），不跳返回 null。 */
    fun introSeekTarget(
        positionMs: Long,
        durationMs: Long,
        config: SkipIntroOutro,
        alreadyDone: Boolean,
    ): Long? {
        if (!config.enabled || alreadyDone || config.introSec <= 0) return null
        if (durationMs <= MIN_DURATION_MS) return null
        val introMs = config.introSec * 1_000L
        // 片头目标须给正片留至少 1 分钟，防配置秒数接近总时长时跳到片尾
        if (introMs >= durationMs - 60_000L) return null
        if (positionMs < 0 || positionMs >= introMs) return null
        return introMs
    }

    /** 是否已进入片尾区间、应自动切下一集。 */
    fun shouldSkipOutro(
        positionMs: Long,
        durationMs: Long,
        config: SkipIntroOutro,
        hasNext: Boolean,
        alreadyDone: Boolean,
    ): Boolean {
        if (!config.enabled || alreadyDone || !hasNext || config.outroSec <= 0) {
            return false
        }
        if (durationMs <= MIN_DURATION_MS) return false
        val outroStartMs = durationMs - config.outroSec * 1_000L
        // 片尾起点须在正片中段之后，防秒数过大一开播就切集
        if (outroStartMs <= durationMs / 2) return false
        return positionMs >= outroStartMs && positionMs < durationMs
    }
}
