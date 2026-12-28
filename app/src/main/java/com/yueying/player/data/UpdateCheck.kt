package com.yueying.player.data

import android.content.Context
import com.yueying.player.AppVersion
import com.yueying.player.data.net.Http
import com.yueying.player.data.source.runCatchingCancellable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * App 版本提示（P1-13）：侧载分发没有商店更新通道，靠一个可配置的
 * 静态 JSON 地址提示新版本。无地址时完全静默（不发请求、不弹窗）。
 *
 * 检查地址在「我的 → 版本更新」填写，存 SharedPreferences("update")。
 * 地址须 https（防中间人把下载链接换成恶意包）；下载链接同样只认 https。
 *
 * 远端 JSON 格式（托管在任意静态空间即可）：
 * {
 *   "versionName": "4.3.0",
 *   "versionCode": 40300,
 *   "downloadUrl": "https://example.com/yueying-4.3.0.apk",
 *   "notes": "更新说明（可选）"
 * }
 * versionCode 可省，省时按 versionName 的 x.y.z 数值比较；
 * 两边都有 versionCode 时以 versionCode 为准（与覆盖安装判定一致）。
 */
data class UpdateInfo(
    val versionName: String,
    val versionCode: Int? = null,
    val downloadUrl: String? = null,
    val notes: String? = null,
)

/** 手动检查结果：[info] 非空表示有新版本；[message] 为给用户看的一句话。 */
data class UpdateCheckResult(val info: UpdateInfo?, val message: String)

/** x.y.z 数值比较（段数不等补 0，非数字段按 0）；返回 <0 / 0 / >0。 */
fun compareVersionNames(a: String, b: String): Int {
    fun parts(v: String) = v.trim().removePrefix("v").split(".")
        .map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
    val pa = parts(a)
    val pb = parts(b)
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val d = pa.getOrElse(i) { 0 } - pb.getOrElse(i) { 0 }
        if (d != 0) return d
    }
    return 0
}

/** 远端是否比当前新：versionCode 双方都有时以它为准，否则比 versionName。 */
fun isNewerVersion(
    currentName: String,
    currentCode: Int,
    remote: UpdateInfo,
): Boolean {
    val remoteCode = remote.versionCode
    return if (remoteCode != null && remoteCode > 0 && currentCode > 0) {
        remoteCode > currentCode
    } else {
        compareVersionNames(remote.versionName, currentName) > 0
    }
}

/** 解析远端版本 JSON；字段缺失/格式不对返回 null（静默，不打扰用户）。 */
fun parseUpdatePayload(text: String): UpdateInfo? = runCatching {
    val root = Json.parseToJsonElement(text).jsonObject
    fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
        root[k]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }
    val name = str("versionName", "version") ?: return null
    if (!Regex("""v?\d+(\.\d+)*""").matches(name)) return null
    UpdateInfo(
        versionName = name.removePrefix("v"),
        versionCode = str("versionCode")?.toIntOrNull(),
        // 下载链接只认 https，其余丢弃（仍可提示有新版本，用户手动侧载）
        downloadUrl = str("downloadUrl", "url")?.takeIf { it.startsWith("https://") },
        notes = str("notes", "changelog")?.take(500),
    )
}.getOrNull()

object UpdateChecker {
    private const val PREFS = "update"
    private const val KEY_URL = "check_url"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val KEY_DISMISSED = "dismissed_version"
    /** 自动检查节流：24 小时内最多查一次。 */
    const val AUTO_CHECK_INTERVAL_MS = 24 * 60 * 60_000L

    fun checkUrl(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .safeString(KEY_URL, "")?.trim() ?: ""

    fun setCheckUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_URL, url.trim()).apply()
    }

    /** 用户点「稍后」后，同一版本不再自动弹窗（手动检查仍会提示）。 */
    fun dismiss(context: Context, versionName: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_DISMISSED, versionName).apply()
    }

    /**
     * 启动自动检查：无地址 / 未到节流间隔 / 检查失败 / 无新版本 /
     * 该版本已被用户忽略，一律返回 null 静默；有新版本返回 [UpdateInfo]。
     */
    suspend fun checkAuto(context: Context): UpdateInfo? {
        val url = checkUrl(context)
        if (url.isEmpty()) return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.safeLong(KEY_LAST_CHECK, 0L) < AUTO_CHECK_INTERVAL_MS) {
            return null
        }
        val result = fetch(url)
        // 无论成败都记时刻，失败不反复重试打扰（下个周期再查）
        prefs.edit().putLong(KEY_LAST_CHECK, now).apply()
        val info = result.info ?: return null
        if (prefs.safeString(KEY_DISMISSED, null) == info.versionName) return null
        return info
    }

    /** 手动检查（版本更新页「检查」按钮）：总是给出可读结果。 */
    suspend fun checkManual(context: Context): UpdateCheckResult {
        val url = checkUrl(context)
        if (url.isEmpty()) {
            return UpdateCheckResult(null,
                "尚未配置检查地址，填写 https 的版本 JSON 地址后可检查更新")
        }
        val result = fetch(url)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        return result
    }

    private suspend fun fetch(url: String): UpdateCheckResult {
        if (!url.startsWith("https://")) {
            return UpdateCheckResult(null, "检查地址须为 https，已拒绝请求")
        }
        val resp = runCatchingCancellable { Http.getOnce(url) }
            .getOrElse { return UpdateCheckResult(null, "检查失败：${it.message ?: "网络错误"}") }
        if (!resp.isSuccessful) {
            return UpdateCheckResult(null, "检查失败：HTTP ${resp.status}")
        }
        val remote = parseUpdatePayload(resp.body)
            ?: return UpdateCheckResult(null, "检查失败：版本文件格式不对")
        return if (isNewerVersion(AppVersion.NAME, AppVersion.CODE, remote)) {
            UpdateCheckResult(remote, "发现新版本 v${remote.versionName}")
        } else {
            UpdateCheckResult(null, "已是最新版本 v${AppVersion.NAME}")
        }
    }
}
