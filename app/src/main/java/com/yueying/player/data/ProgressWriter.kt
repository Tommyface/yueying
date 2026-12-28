package com.yueying.player.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 进度落盘串行合并写入器（S 批，评审 #8）。
 *
 * 问题：播放进度每 5 秒/暂停/seek/离开页面并行 upsert，无队列、
 * 无顺序保证，旧位置可能晚于新位置落库，续播点回退。
 *
 * 机制：单线程串行执行；同 key 在途未写的任务只保留最新一笔
 * （合并），中间旧值直接丢弃。顺序由提交序号决定而非位置大小，
 * 所以 seek 回退是合法的——最新提交的位置就是真值，不做单调拦截。
 * 不同 key（不同集）互不合并，按提交序依次落盘。
 *
 * 纯逻辑（只依赖 coroutines），单测见 ProgressWriterTest。
 */
class SerialCoalescingWriter(
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
) {
    private val lock = Any()
    /** 待写任务：key -> (提交序号, 任务)。同 key 新提交覆盖旧待写。 */
    private val pending = LinkedHashMap<String, Pair<Long, suspend () -> Unit>>()
    private var seq = 0L
    private var draining = false

    /**
     * 提交一笔写入。立即返回，不阻塞调用线程（多为 Main）。
     * 任务抛错不影响后续任务（进度丢一笔好过队列卡死）。
     */
    fun submit(key: String, task: suspend () -> Unit) {
        val startDrain = synchronized(lock) {
            pending[key] = ++seq to task
            if (draining) false else { draining = true; true }
        }
        if (startDrain) scope.launch { drain() }
    }

    private suspend fun drain() {
        while (true) {
            // 每轮取当前全部待写并清空：执行期间新提交进下一轮，
            // 同 key 只剩最新一笔，旧值永远不会晚于新值落库。
            val batch = synchronized(lock) {
                if (pending.isEmpty()) {
                    draining = false
                    return
                }
                val items = pending.values.sortedBy { it.first }
                pending.clear()
                items
            }
            for ((_, task) in batch) {
                try {
                    task()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // 任务自身抛取消（Room 写被取消等）：复位 draining
                    // 再抛，否则队列永久假死、之后所有进度静默不落盘
                    synchronized(lock) { draining = false }
                    throw e
                } catch (_: Throwable) {
                    // 单笔落盘失败（DB 忙/磁盘）丢弃，下一笔 5 秒后自愈
                }
            }
        }
    }
}

/** 播放历史进度专用单例（应用级，不随页面离开取消最后一笔）。 */
object ProgressWriter {
    private val writer = SerialCoalescingWriter()

    fun submit(key: String, task: suspend () -> Unit) = writer.submit(key, task)
}
