package com.yueying.player.ui

import android.content.Context
import com.yueying.player.data.SourceHealth
import com.yueying.player.data.db.UserDataStore
import com.yueying.player.data.source.SourceAdapter
import com.yueying.player.data.source.SourceError
import com.yueying.player.data.source.SourceException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 诊断与源级预算（P1-8 自 MainActivity 拆出，行为不变）：
 * OneClickDiag/Diagnostics 统计 + sourceCall 总预算 deadline。
 * 诊断页 UI 仍在 MainActivity（与首页状态耦合深，后续再拆）。
 *
 * P2-25 健康评分+冷却：sourceCall 成败除内存会话统计外，落 Room
 * sources 健康列（UserDataStore.recordHealth，衰减计数），内存健康表
 * 供选源/搜索降权排序与冷却判定；启动 init 载入历史健康，重启不丢。
 */
/** 一键诊断单源结果：ok=列表/详情/取流（或图文正文）全通。 */
internal data class OneClickDiag(val ok: Boolean, val text: String,
    val error: String? = null)

/** 诊断统计：会话计数内存清零；健康评分落库持久（见 SourceHealth）。 */
internal object Diagnostics {
    class Stat(val name: String) {
        var lastMs = 0L; var lastOk: Boolean? = null; var lastError: String? = null
        var okCount = 0; var failCount = 0; var lastAtMs = 0L
    }
    private val stats = LinkedHashMap<String, Stat>()
    private val health = HashMap<String, SourceHealth>()
    @Volatile private var appContext: Context? = null
    // 健康落库串行队列：读-改-写不并发丢计数，也不堵调用线程（多为 Main）
    private val persistScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** 启动注入（MainActivity.onCreate）：异步载入 sources 表历史健康。 */
    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        persistScope.launch {
            val loaded = runCatching {
                UserDataStore.loadHealth(context.applicationContext)
            }.getOrDefault(emptyMap())
            synchronized(this@Diagnostics) {
                // 载入完成前已有打点的源以内存为准（其落库任务排在本
                // 任务之后，落库返回值会再同步为库内真值）
                for ((id, h) in loaded) health.putIfAbsent(id, h)
            }
        }
    }

    @Synchronized fun record(id: String, name: String, ms: Long, error: Throwable?) {
        val s = stats.getOrPut(id) { Stat(name) }
        val now = System.currentTimeMillis()
        s.lastMs = ms; s.lastAtMs = now
        if (error == null) { s.lastOk = true; s.lastError = null; s.okCount++ }
        else { s.lastOk = false; s.lastError = error.message ?: error.javaClass.simpleName; s.failCount++ }
        // 健康打点：登录锁定/内容不存在/不支持不是源故障，不降权
        // （bilio 锁定集、单条下架不应拖垮整源排序）
        val fault = error == null || !isNonFault(error)
        if (!fault) return
        val ok = error == null
        val known = health[id] ?: SourceHealth()
        health[id] = known.recorded(ok, now) // 内存乐观更新，排序立即生效
        val ctx = appContext ?: return
        persistScope.launch {
            runCatching { UserDataStore.recordHealth(ctx, id, ok, now, known) }
                .onSuccess { stored ->
                    synchronized(this@Diagnostics) {
                        // 仅当内存未被更新的打点推进时才回写库内真值，
                        // 防旧任务覆盖新连败数
                        val cur = health[id]
                        if (cur != null && maxOf(cur.lastOkAt, cur.lastFailAt) <= now)
                            health[id] = stored
                    }
                }
        }
    }

    private fun isNonFault(e: Throwable): Boolean =
        e is SourceException && e.kind in setOf(
            SourceError.LOGIN_REQUIRED, SourceError.NOT_FOUND,
            SourceError.UNSUPPORTED)

    @Synchronized fun snapshot(): Map<String, Stat> = LinkedHashMap(stats)

    /** 健康表快照（选源抽屉/全源搜索/换源找回降权排序用）。 */
    @Synchronized fun healthSnapshot(): Map<String, SourceHealth> = HashMap(health)

    @Synchronized fun healthOf(id: String): SourceHealth? = health[id]

    /** 清空会话统计 + 健康评分（落库一并清，排序/冷却重置）。 */
    fun clear() {
        synchronized(this) { stats.clear(); health.clear() }
        val ctx = appContext ?: return
        persistScope.launch { runCatching { UserDataStore.clearHealth(ctx) } }
    }
}

/**
 * 源级总预算 deadline（默认 20s，分类 10s/全源单源 12s）：单源卡死不拖垮 UI；
 * 带 adapter 时记录诊断统计与健康评分。Http 已改 enqueue+call.cancel() 且
 * 全链不吞 CancellationException，故 withTimeout 能真正停掉镜像循环内的
 * 在途请求（P0-9）。取消不计失败、不降权。
 */
internal suspend fun <T> sourceCall(ms: Long = 20_000, adapter: SourceAdapter? = null,
    block: suspend () -> T): T {
    // 预算单点管理（P2-31）：适配器声明的 callBudgetMs 为下限；
    // 解析切 Default 线程（P2-40），Jsoup/正则/JSON/解密不在主线程卡帧
    val budget = maxOf(ms, adapter?.callBudgetMs ?: 0L)
    // 崩溃面包屑（M 批 #5）：只记源 id 哈希，不露源名
    adapter?.let {
        com.yueying.player.data.CrashLog.breadcrumb("源请求", it.manifest.id) }
    val start = System.currentTimeMillis()
    return try {
        val r = withTimeoutOrNull(budget) {
            withContext(Dispatchers.Default) { block() }
        } ?: throw IllegalStateException("源响应超时（${budget / 1000}s）")
        adapter?.let { Diagnostics.record(it.manifest.id, it.manifest.name,
            System.currentTimeMillis() - start, null) }
        r
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e // 协程取消不计入源失败
    } catch (e: Throwable) {
        adapter?.let { Diagnostics.record(it.manifest.id, it.manifest.name,
            System.currentTimeMillis() - start, e) }
        throw e
    }
}


/**
 * 应用级 scope（P1-8 自 MainActivity 拆出）：dispose 落盘/取流合并走这里，
 * 不随页面离开取消（P1-16/P1-21）。
 */
internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
