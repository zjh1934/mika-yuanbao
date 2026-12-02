package com.wangzan101.mika.settings

import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.CurrentChat
import java.util.concurrent.ConcurrentHashMap

/**
 * 用户手动停止任务时，把「已经停在这里」写进中转仓。
 *
 * 上游 TaskRun.cancel() 是直接 cancel 协程：AgentLoop 里那次 complete() 被
 * CancellationException 打断，没有 ToolResult、没有 end_not_done、不给模型
 * 任何回执。上游把「已停」写进对话历史给下一轮看（TaskRunEndOps 的
 * outcomeSystemType="task_cancelled"），但我们的 complete() 是写仓轮询，
 * 打工对话只看 rounds/ —— 那一轮会一直挂着，模型不知道停了，还可能
 * 迟交一份没人收的回执。
 *
 * 这里只做传输层的事：登记本进程正在等回执的 (rid → tid)，用户点停止
 * 的那一刻写 work/stop/<tid>.json + model/abort/<rid>.json。desk.py 读到
 * 就跳过这些轮次、不交回执、不报完成。不伪造 ToolResult，不另写一套
 * 给模型的规矩；模型下一次真被叫醒时，从 Mika 自己那条 cancelled Turn
 * 看到状态。
 */
object YuanbaoStop {
    /** rid → 它所属的窗口。协程被取消时 finally 里注销。 */
    private val active = ConcurrentHashMap<String, String>()

    /** 连续两次挂钩（进度卡 + 服务）只写一次仓。 */
    @Volatile private var lastNoteAt = 0L
    private const val NOTE_DEBOUNCE_MS = 20_000L

    fun register(rid: String, tid: String) {
        if (rid.isBlank() || tid.isBlank() || tid == "_legacy") return
        active[rid] = tid
    }

    fun unregister(rid: String) {
        active.remove(rid)
    }

    /**
     * 用户点停止。必须在 run?.cancel() 之前调用，active 表里才还挂着 rid。
     * 内部全异步，不挡 @Synchronized 的 UI 线程。
     */
    fun noteUserStop(source: String) {
        val now = System.currentTimeMillis()
        if (now - lastNoteAt < NOTE_DEBOUNCE_MS) return
        lastNoteAt = now
        val tid = runCatching {
            val store = ConversationStore.shared(YuanbaoRuntime.context())
            when (val cur = store.currentChat()) {
                is CurrentChat.Open -> cur.id
                else -> YuanbaoLifecycle.lastOpenTid().orEmpty()
            }
        }.getOrDefault("")
        if (tid.isBlank() || tid == "_legacy") return
        val rids = active.entries.filter { it.value == tid }.map { it.key }.sorted()
        YuanbaoLifecycle.noteStop(tid, rids, source)
    }
}
