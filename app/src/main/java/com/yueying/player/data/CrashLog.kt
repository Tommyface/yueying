package com.yueying.player.data

import android.content.Context
import android.os.Build
import com.yueying.player.AppVersion
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃落盘 + 诊断包（M 批 #5）：UncaughtExceptionHandler 把堆栈写到
 * filesDir/crash/ 环形保留最近 5 次，再链回原 handler（系统照常弹
 * 崩溃/杀进程，不吞崩溃假装没事）。诊断页可查看并导出脱敏诊断包。
 *
 * 脱敏纪律：URL 只留 scheme+host（路径/query 可能含标题、token、
 * 成人站条目 id）；源 id 只存 SHA-256 前 8 位（能对上是哪源又不露
 * 成人源名）；不写标题/搜索词/口令/凭据。面包屑只记页面名与源哈希。
 */
object CrashLog {
    private const val MAX_FILES = 5
    private const val MAX_STACK_CHARS = 24_000

    @Volatile private var appContext: Context? = null
    @Volatile private var breadcrumb: String = "启动"

    /** 当前页面/源面包屑（调用方在切页/发源请求时更新，崩溃时带出）。 */
    fun breadcrumb(page: String, sourceId: String? = null) {
        breadcrumb = if (sourceId == null) page
            else "$page src#${hash8(sourceId)}"
    }

    fun hash8(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(8)

    /** URL 脱敏：只留 scheme://host，其余一律抹掉。纯函数可单测。 */
    fun redactUrl(url: String): String {
        val m = Regex("""^(https?)://([^/?#\s]+)""", RegexOption.IGNORE_CASE)
            .find(url) ?: return "[url]"
        return "${m.groupValues[1].lowercase()}://${m.groupValues[2]}/…"
    }

    /** 文本脱敏：所有 http(s) URL 换成 host 形，长 token 串抹掉。 */
    fun redact(text: String): String =
        Regex("""https?://[^\s"'<>)\]]+""", RegexOption.IGNORE_CASE)
            .replace(text) { redactUrl(it.value) }
            .replace(Regex("""\b[A-Za-z0-9_\-]{32,}\b"""), "[token]")

    /** 安装崩溃 handler（MainActivity.onCreate 最先调用）。幂等。 */
    @Synchronized
    fun install(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { writeCrash(thread, error) }
            // 链回原 handler：系统崩溃流程不变，不吞
            if (previous != null) previous.uncaughtException(thread, error)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    private fun dir(): File? = appContext?.let {
        File(it.filesDir, "crash").apply { mkdirs() } }

    private fun writeCrash(thread: Thread, error: Throwable) {
        val d = dir() ?: return
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val stack = redact(error.stackTraceToString()).take(MAX_STACK_CHARS)
        val text = buildString {
            appendLine("悦影崩溃记录 $ts")
            appendLine("版本 v${AppVersion.NAME} (${AppVersion.CODE})")
            appendLine("设备 ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("线程 ${thread.name}")
            appendLine("位置 $breadcrumb")
            appendLine("异常 ${error.javaClass.name}: ${redact(error.message ?: "")}")
            appendLine("---")
            append(stack)
        }
        File(d, "crash-$ts.log").writeText(text)
        prune(d)
    }

    private fun prune(d: File) {
        val files = d.listFiles { f -> f.name.startsWith("crash-") }
            ?.sortedByDescending { it.lastModified() } ?: return
        files.drop(MAX_FILES).forEach { runCatching { it.delete() } }
    }

    /** 已存崩溃记录（新→旧），诊断页展示/导出用。 */
    fun list(context: Context): List<File> {
        val d = File(context.filesDir, "crash")
        return d.listFiles { f -> f.name.startsWith("crash-") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
    }

    fun clear(context: Context) {
        list(context).forEach { runCatching { it.delete() } }
    }

    /**
     * 诊断包文本（脱敏）：版本/设备/崩溃记录 + 调用方拼的源状态段。
     * [sourceSection] 由诊断页按当前模式生成（另一模式源名不入包，
     * 与诊断页只列当前模式同一纪律），本函数再整体 redact 兜底。
     */
    fun diagnosticBundle(context: Context, sourceSection: String): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val crashes = list(context)
        return redact(buildString {
            appendLine("悦影诊断包 $ts")
            appendLine("版本 v${AppVersion.NAME} (${AppVersion.CODE})")
            appendLine("设备 ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine()
            appendLine("== 源状态（当前模式）==")
            appendLine(sourceSection)
            appendLine()
            appendLine("== 崩溃记录（${crashes.size}）==")
            if (crashes.isEmpty()) appendLine("无")
            crashes.forEach { f ->
                appendLine("--- ${f.name} ---")
                appendLine(runCatching { f.readText() }.getOrDefault("（读取失败）"))
            }
        })
    }
}
