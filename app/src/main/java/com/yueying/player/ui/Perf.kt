package com.yueying.player.ui

import android.os.Process
import android.os.SystemClock
import androidx.media3.common.Player

/**
 * 性能打点（P0-5，对照立项 §7 预算）：冷启动、起播、首帧、缓冲、切集。
 * 全部内存统计，进程重启清零，诊断页展示；不落盘、不上报。
 *
 * 口径：
 * - 冷启动 = 进程创建（Process.getStartElapsedRealtime，含进程拉起）
 *   -> 首帧绘制（decorView 首个 preDraw）。手动流水线底包 manifest
 *   注入不了 Application 类，故不用 Application.onCreate 打点。
 * - 起播/切集耗时 = 用户动作（点集/下一集/切线路/切流，含取流 resolve）
 *   -> 首帧渲染（onRenderedFirstFrame）。
 * - 首帧耗时 = SharedPlayer.acquire（建播放器）-> 首帧渲染，
 *   与起播的差即取流+导航耗时。
 * - 缓冲：STATE_BUFFERING 进入/退出计次与时长；首次 READY 之前的
 *   是起播缓冲，之后的记为再缓冲（seek 触发的亦计入再缓冲）。
 * - 非播放事件（批次A 补缺口）：切源首屏、详情加载、换源搜索走
 *   Event 环（recordEvent/markSourceSwitch），与播放 Session 分开
 *   聚合，避免污染起播/切集口径。基线表与采集方法见
 *   docs/PERF_BASELINE.md；诊断页展示行在 HomeScreen（本批未改
 *   该文件，事件环已备好，展示行待其归属批次补，见基线文档）。
 */
object Perf {
    // 立项 §7 预算（ms），诊断页对照标红/绿
    const val BUDGET_COLD_START_MS = 1_500L
    const val BUDGET_START_HIT_MS = 1_000L   // 起播缓存/预取命中
    const val BUDGET_START_MISS_MS = 3_000L  // 起播未命中
    const val BUDGET_SWITCH_HIT_MS = 500L    // 切集预取命中
    // 批次A 新增暂定预算（无立项出处，真机采集后按 PERF_BASELINE
    // 校准）：切源=点选源->首页首屏内容就绪；详情=进详情->详情就绪
    const val BUDGET_SOURCE_SWITCH_MS = 3_000L
    const val BUDGET_DETAIL_LOAD_MS = 3_000L

    private fun now(): Long = SystemClock.elapsedRealtime()

    /** 进程创建时刻（elapsedRealtime 基准） */
    val processStartAt: Long = Process.getStartElapsedRealtime()
    @Volatile var activityCreateAt: Long = 0L; private set
    @Volatile var firstFrameDrawnAt: Long = 0L; private set

    fun onActivityCreate() {
        if (activityCreateAt == 0L) activityCreateAt = now()
    }

    fun onFirstFrameDrawn() {
        if (firstFrameDrawnAt == 0L) firstFrameDrawnAt = now()
    }

    /** 冷启动总耗时（进程创建->首帧绘制），未完成为 -1 */
    val coldStartMs: Long
        get() = if (firstFrameDrawnAt > 0) firstFrameDrawnAt - processStartAt else -1L
    /** onCreate->首帧（不含进程拉起与类加载） */
    val createToFrameMs: Long
        get() = if (firstFrameDrawnAt > 0 && activityCreateAt > 0)
            firstFrameDrawnAt - activityCreateAt else -1L

    /** 一次播放会话（一次 acquire 到下一次 acquire/释放） */
    class Session(
        val label: String,          // 点播/切下一集/切线路/切流/恢复/重进复用
        val intentAt: Long,         // 用户动作时刻（无标记时 = acquire）
        val acquireAt: Long,
        val prefetchHit: Boolean,   // 下一集地址预解析命中
        val preloadHit: Boolean,    // 下一集分片预载命中
        val reused: Boolean,        // 复用已有实例（同址重进）
    ) {
        @Volatile var readyAt: Long = 0L
        @Volatile var firstFrameAt: Long = 0L
        @Volatile var error: String? = null
        var bufferCount = 0; var bufferMs = 0L          // 含起播缓冲
        var rebufferCount = 0; var rebufferMs = 0L      // READY 之后
        internal var bufferingSince: Long = 0L

        /** 起播/切集总耗时：动作->首帧，未出首帧为 -1 */
        val startMs: Long get() =
            if (firstFrameAt > 0) firstFrameAt - intentAt else -1L
        /** 首帧耗时：acquire->首帧 */
        val firstFrameMs: Long get() =
            if (firstFrameAt > 0) firstFrameAt - acquireAt else -1L
        /** 取流+导航耗时：动作->acquire */
        val resolveMs: Long get() = acquireAt - intentAt
        // 切集类：手动下一集/自动连播/合一页选集切集（批次A 细分
        // 标签，聚合仍归切集口径，诊断页切集行自动含三者）
        val isSwitch: Boolean get() =
            label == "切下一集" || label == "自动连播" || label == "切集"
        /** 对照预算：切集命中 0.5s；起播命中 1s/未命中 3s；复用不计预算 */
        val budgetMs: Long get() = when {
            reused -> -1L
            isSwitch && (prefetchHit || preloadHit) -> BUDGET_SWITCH_HIT_MS
            prefetchHit || preloadHit -> BUDGET_START_HIT_MS
            else -> BUDGET_START_MISS_MS
        }
    }

    private class Intent(val at: Long, val label: String,
        val prefetchHit: Boolean, val preloadHit: Boolean)

    @Volatile private var pendingIntent: Intent? = null
    @Volatile private var current: Session? = null
    private val history = ArrayDeque<Session>()
    private const val MAX_HISTORY = 30

    /**
     * 用户动作打点：点集/下一集/切线路/切流时调用，acquire 时消费。
     * atElapsed 传动作时刻（elapsedRealtime），供先取流后判定
     * 命中与否的切集路径回填，不把取流耗时漏出起播计时。
     */
    fun markIntent(label: String, prefetchHit: Boolean = false,
                   preloadHit: Boolean = false, atElapsed: Long = now()) {
        pendingIntent = Intent(atElapsed, label, prefetchHit, preloadHit)
    }

    /** SharedPlayer.acquire 时调用；alreadyReady=复用实例已 READY 出帧 */
    @Synchronized
    fun onAcquire(reused: Boolean, alreadyReady: Boolean = false) {
        current?.let { prev ->
            closeBuffering(prev)
            history.addFirst(prev)
            while (history.size > MAX_HISTORY) history.removeLast()
        }
        val at = now()
        // 意图标记 60s 内有效，过期（迟到导航/恢复重建）按无标记处理
        val intent = pendingIntent?.takeIf { at - it.at in 0..60_000 }
        pendingIntent = null
        val session = Session(
            label = intent?.label ?: if (reused) "重进复用" else "起播",
            intentAt = intent?.at ?: at,
            acquireAt = at,
            prefetchHit = intent?.prefetchHit ?: false,
            preloadHit = intent?.preloadHit ?: false,
            reused = reused,
        )
        if (alreadyReady) {
            session.readyAt = at
            session.firstFrameAt = at
        }
        current = session
    }

    @Synchronized fun onPlaybackState(state: Int) {
        val s = current ?: return
        when (state) {
            Player.STATE_BUFFERING ->
                if (s.bufferingSince == 0L) s.bufferingSince = now()
            Player.STATE_READY -> {
                if (s.readyAt == 0L) s.readyAt = now()
                closeBuffering(s)
            }
            Player.STATE_ENDED -> closeBuffering(s)
        }
    }

    @Synchronized fun onFirstFrame() {
        val s = current ?: return
        if (s.firstFrameAt == 0L) s.firstFrameAt = now()
    }

    @Synchronized fun onError(message: String) {
        val s = current ?: return
        closeBuffering(s)
        if (s.error == null) s.error = message
    }

    /** 播放器释放：收尾当前会话（缓冲计时落账），会话保留供诊断页看 */
    @Synchronized fun onRelease() {
        current?.let { closeBuffering(it) }
    }

    private fun closeBuffering(s: Session) {
        if (s.bufferingSince == 0L) return
        val dur = now() - s.bufferingSince
        s.bufferingSince = 0L
        s.bufferCount++; s.bufferMs += dur
        // 起播缓冲的结束时刻即首次 READY 前后：readyAt 已记且缓冲
        // 开始晚于 readyAt 才算再缓冲（首段缓冲在 READY 时关闭，
        // 开始早于 readyAt，不误计）
        if (s.readyAt > 0 && now() - dur > s.readyAt) {
            s.rebufferCount++; s.rebufferMs += dur
        }
    }

    /** 当前会话在前、历史在后（诊断页展示与聚合用） */
    @Synchronized fun sessions(): List<Session> =
        listOfNotNull(current) + history

    // ---- 非播放事件环（批次A）：切源/详情/换源搜索等 ----
    /** 一次非播放耗时事件；ms<0 表示失败/超时（detail 写原因） */
    class Event(val label: String, val ms: Long, val detail: String,
                val atElapsed: Long)

    private val eventHistory = ArrayDeque<Event>()
    private const val MAX_EVENTS = 30
    @Volatile private var pendingSourceSwitch: Pair<String, Long>? = null

    @Synchronized
    fun recordEvent(label: String, ms: Long, detail: String = "") {
        eventHistory.addFirst(Event(label, ms, detail, now()))
        while (eventHistory.size > MAX_EVENTS) eventHistory.removeLast()
    }

    /** 最近事件在前（诊断页展示与聚合用） */
    @Synchronized fun events(): List<Event> = eventHistory.toList()

    /**
     * 切源打点起点：用户在选源处点选新源时调用（首页落点在
     * HomeScreen，该文件本批未改，接入片段见 PERF_BASELINE.md）。
     * 详情页换源找回同样走此对（点候选->新详情就绪）。
     */
    fun markSourceSwitch(sourceName: String) {
        pendingSourceSwitch = sourceName to now()
    }

    /** 切源完成：首屏/详情内容就绪时调用，落一条「切源」事件。 */
    @Synchronized
    fun onSourceContentReady(detail: String = "") {
        val (name, at) = pendingSourceSwitch ?: return
        pendingSourceSwitch = null
        val ms = now() - at
        if (ms in 0..60_000) recordEvent("切源", ms,
            if (detail.isEmpty()) name else "$name · $detail")
    }

    /** 切源失败/放弃：落失败事件（ms=-1），不留悬空起点。 */
    @Synchronized
    fun onSourceSwitchFailed(reason: String) {
        val (name, _) = pendingSourceSwitch ?: return
        pendingSourceSwitch = null
        recordEvent("切源", -1L, "$name · 失败：$reason")
    }

    @Synchronized fun clear() {
        history.clear()
        current = null
        pendingIntent = null
        eventHistory.clear()
        pendingSourceSwitch = null
    }

    /** 聚合：(样本数, 平均ms, 最大ms)，无样本为 null */
    fun aggregate(values: List<Long>): Triple<Int, Long, Long>? {
        val valid = values.filter { it >= 0 }
        if (valid.isEmpty()) return null
        return Triple(valid.size, valid.average().toLong(), valid.max())
    }

    /** 中位数 ms（基线采集以中位为准，抗单次网络抖动），无样本 -1 */
    fun median(values: List<Long>): Long {
        val valid = values.filter { it >= 0 }.sorted()
        if (valid.isEmpty()) return -1L
        val mid = valid.size / 2
        return if (valid.size % 2 == 1) valid[mid]
            else (valid[mid - 1] + valid[mid]) / 2
    }
}
