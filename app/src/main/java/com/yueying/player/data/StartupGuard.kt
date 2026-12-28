package com.yueying.player.data

import android.content.Context

/**
 * 启动安全模式守卫（S 批，借 CatClawVideo 防砖思路）。
 *
 * 问题：坏 TVBox 订阅缓存 / 坏热更新规则包 / 坏手动源或导入列表
 * 理论上可让每次启动都在加载外部源时崩溃，用户连设置都进不去删源。
 *
 * 机制：加载外部源（订阅/规则/手动/导入）之前同步落盘写守卫
 * （commit，不用 apply——崩溃前必须已刷盘），全部加载完成且稳定
 * 运行数秒后延迟清除。若下次启动发现守卫仍在，说明上次在加载期
 * 中断（崩溃/被杀），本次自动进安全模式：只加载内置源 + 内置
 * 规则，跳过 TVBox/手动/导入源与热更新规则包，用户可进「我的」
 * 删除问题源，再点横幅「恢复全部源」或重启重试。
 *
 * 守卫窗口只覆盖本地外部源加载（adapters 构建）这一同步危险段：
 * 本地加载成功即标记完成，稳定数秒或正常退后台即清守卫。TVBox
 * 订阅网络刷新是异步长任务（拉配置+逐站探测可达数分钟），不在
 * 守卫窗口内——旧版把刷新也写进守卫且清守卫排在刷新之后，用户
 * 刷新未完就退出/进程被回收，下次必误报安全模式，反复循环。
 * 会话内重建源表（加源/删源/导入后 adapters 重跑）同样不再重写
 * 守卫：守卫只在启动/恢复全部源时武装，清除后本进程内解除武装。
 */
object StartupGuard {
    private const val PREFS = "startup_guard"
    private const val KEY_GUARD = "guard"          // "stage|session|sinceMs"
    private const val KEY_LAST_SAFE = "last_safe"  // "stage|atMs" 最近一次进安全模式
    /** 加载完成后再稳定运行这么久才清守卫，覆盖早期 UI 崩溃。 */
    const val CLEAR_DELAY_MS = 5_000L

    /** 本次进程的守卫会话 id，清守卫时校验防误清新会话的守卫。 */
    @Volatile private var session: String? = null

    /** 守卫是否武装：仅启动/恢复全部源时武装，清除后解除。
     *  解除后 stage() 一律 no-op，会话内重建源表不重写守卫。 */
    @Volatile private var armed = false

    /** 本地外部源加载是否已成功完成（危险窗口已过）。
     *  完成后正常退后台即可清守卫，不必等满稳定延迟。 */
    @Volatile private var loadCompleted = false

    /** 本次是否安全模式（begin 后确定，恢复全部源后置 false）。 */
    @Volatile var safeMode: Boolean = false
        private set

    /** 上次中断的加载阶段（安全模式时非空），横幅/诊断展示用。 */
    @Volatile var interruptedStage: String? = null
        private set

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 启动入口（MainActivity.onCreate，setContent 前同步调用）。
     * 返回本次是否进安全模式。正常路径在此写下守卫，加载外部源的
     * 危险窗口从这一刻起被覆盖。
     */
    fun begin(context: Context): Boolean {
        // 进程内幂等：旋转等配置变更重建 Activity 会再次 onCreate，
        // 不能把本进程自己写的守卫误判为上次崩溃进安全模式
        if (session != null) return safeMode
        session = System.nanoTime().toString(36)
        // 守卫 prefs 本身损坏（类型错位等）绝不能在 onCreate 抛错砖机：
        // 读不到守卫即 fail-closed 进安全模式，只加载内置源
        val prev = runCatching { prefs(context).safeString(KEY_GUARD, null) }
            .getOrElse {
                safeMode = true
                armed = true
                loadCompleted = false
                interruptedStage = "启动守卫读取失败"
                return true
            }
        if (prev != null) {
            // 上次守卫未清 = 加载期中断。本次安全模式，且不再写新守卫：
            // 内置源加载若仍崩，下次仍是安全模式（不会更糟）；
            // 内置加载成功后 clearAfterStableLoad 清掉旧守卫，
            // 再下次启动自动重试正常加载。
            safeMode = true
            armed = true
            loadCompleted = false
            interruptedStage = prev.substringBefore('|').ifBlank { "加载外部源" }
            runCatching {
                prefs(context).edit().putString(KEY_LAST_SAFE,
                    "$interruptedStage|${System.currentTimeMillis()}").commit()
            }
            return true
        }
        safeMode = false
        armed = true
        loadCompleted = false
        interruptedStage = null
        writeGuard(context, "启动")
        return false
    }

    /**
     * 本进程内加载外部源失败（已捕获、未崩溃）时进安全模式：
     * 调用方随后只加载内置源并出横幅，用户不必等下次启动才被救。
     * 守卫保留/重写：恢复全部源时 exitSafeMode 另写新守卫，
     * 恢复中崩溃下次仍进安全模式。
     */
    fun enterSafeMode(context: Context, stage: String) {
        safeMode = true
        armed = true
        loadCompleted = false
        interruptedStage = stage
        if (session == null) session = System.nanoTime().toString(36)
        runCatching {
            prefs(context).edit()
                .putString(KEY_GUARD,
                    "$stage|$session|${System.currentTimeMillis()}")
                .putString(KEY_LAST_SAFE,
                    "$stage|${System.currentTimeMillis()}")
                .commit()
        }
    }

    /** 更新守卫阶段（加载各外部源前调用），崩溃后能定位是哪一类源。
     *  只在武装且本地加载未完成时写：安全模式不加载外部源无需推进；
     *  加载完成后会话内重建源表再调 stage 也不重写守卫（旧版重写
     *  后无人清除，正常退出也误报下次安全模式）。 */
    fun stage(context: Context, stage: String) {
        if (safeMode || !armed || loadCompleted) return
        writeGuard(context, stage)
    }

    /** 本地外部源加载成功完成：危险窗口已过。此后 stage() 不再
     *  重写守卫，正常退后台（clearOnNormalStop）或稳定延迟到点
     *  （clearAfterStableLoad）即清守卫。TVBox 网络刷新在此之后
     *  异步进行，与守卫无关，刷新中退出不误报。 */
    fun markLoadCompleted() {
        if (armed) loadCompleted = true
    }

    private fun writeGuard(context: Context, stage: String) {
        val s = session ?: return
        // 写守卫失败只降级为「无守卫保护」，绝不反过来把启动打崩
        runCatching {
            prefs(context).edit()
                .putString(KEY_GUARD, "$stage|$s|${System.currentTimeMillis()}")
                .commit()
        }
    }

    /**
     * 外部源加载完成且稳定运行 [CLEAR_DELAY_MS] 后调用（调用方 delay）。
     * 只清本会话写的守卫；安全模式下清的是上次遗留守卫（内置源已
     * 成功加载证明可启动），下次启动恢复正常加载。
     */
    fun clearAfterStableLoad(context: Context) {
        if (!armed || !loadCompleted) return
        runCatching {
            val p = prefs(context)
            val cur = p.safeString(KEY_GUARD, null)
            val owner = cur?.split('|')?.getOrNull(1)
            if (cur == null || safeMode || owner == session) {
                p.edit().remove(KEY_GUARD).commit()
                armed = false
            }
        }
    }

    /** 正常退后台（MainActivity.onStop）时调用：本地加载已成功
     *  完成说明启动没砖，用户主动离开后进程被回收不是崩溃，
     *  立即清守卫，不必等满稳定延迟。加载未完成时不清：加载中
     *  崩溃/被杀下次仍进安全模式。 */
    fun clearOnNormalStop(context: Context) = clearAfterStableLoad(context)

    /**
     * 用户在安全模式横幅点「恢复全部源」：退出安全模式并重新写守卫，
     * 随后由调用方按正常路径重载全部源；若问题源仍在导致崩溃，
     * 下次启动会再次进安全模式，不会砖。
     */
    fun exitSafeMode(context: Context) {
        safeMode = false
        armed = true
        loadCompleted = false
        interruptedStage = null
        session = System.nanoTime().toString(36)
        writeGuard(context, "恢复全部源")
    }

    /** 诊断页展示：最近一次进安全模式的阶段与时间，无则 null。 */
    fun lastSafeInfo(context: Context): String? {
        val raw = runCatching { prefs(context).safeString(KEY_LAST_SAFE, null) }
            .getOrNull() ?: return null
        val stage = raw.substringBefore('|')
        val at = raw.substringAfter('|', "").toLongOrNull() ?: return null
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
        return "上次启动在「$stage」中断，${fmt.format(java.util.Date(at))} 进入安全模式"
    }
}
