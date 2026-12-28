package com.yueying.player.data.source

import android.content.Context
import com.yueying.player.data.safeString

/**
 * 验证码/挑战手动验证（M 批 #17，借 Kazumi）：源被 WAF/验证码拦
 * （403/验证页）时不再直接判死，用户在 WebView 里手动完成验证，
 * Cookie 回填该源上下文后重试。这是用户本人过验证，不是绕过——
 * 不自动解码、不伪造指纹，与既有纪律兼容。
 *
 * Cookie 按源 id 持久化（prefs「challenge_cookies」），注册表构建
 * 适配器后回填；过期后源再次 403，用户重走流程刷新。
 * 注意：Cookie 只回填 OkHttp 栈（SourceContext 的 jar）；规则源的
 * 嗅探 Cookie（sniffCookie）不自动更新，嗅探仍走规则配置。
 */
object ChallengeStore {
    private const val PREFS = "challenge_cookies"

    fun save(context: Context, sourceId: String, cookieHeader: String) {
        if (cookieHeader.isBlank()) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(sourceId, cookieHeader.take(4096)).apply()
    }

    fun load(context: Context, sourceId: String): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(sourceId, null)?.takeIf { it.isNotBlank() }

    fun clear(context: Context, sourceId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(sourceId).apply()
    }

    /** 把已存验证 Cookie 回填适配器上下文（注册表构建后调用）。 */
    fun applyTo(context: Context, adapter: SourceAdapter) {
        val cookie = load(context, adapter.manifest.id) ?: return
        val base = adapter.manifest.baseUrls.firstOrNull() ?: return
        runCatching { adapter.context.importCookies(base, cookie) }
    }
}

/** 源是否声明需手动验证（manifest options needsVerify=1）。 */
fun SourceAdapter.declaresChallenge(): Boolean =
    manifest.options["needsVerify"] == "1"

/**
 * 错误是否像验证挑战：403/BLOCKED 或文案含验证/captcha/Cloudflare。
 * 供 UI 决定是否展示「手动验证」入口；声明 needsVerify 的源恒展示。
 */
fun SourceAdapter.looksLikeChallenge(error: Throwable?): Boolean {
    if (declaresChallenge()) return true
    if (error is SourceException && error.kind == SourceError.BLOCKED) return true
    val msg = error?.message ?: return false
    return listOf("403", "验证", "captcha", "cloudflare", "challenge",
        "人机", "滑块").any { msg.contains(it, ignoreCase = true) }
}
