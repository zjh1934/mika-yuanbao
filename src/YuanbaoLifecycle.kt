package com.wangzan101.mika.settings

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.Toast
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.CurrentChat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * 三端对齐的「对话生命周期」。
 *
 * Mika 里删掉一个对话 → 仓里关于它的一切清掉；Mika 里新建一个对话 → 仓里多一份。
 *   APP   ：delete() 时写 work/tombstones/<tid>.json，下一轮请求时写存活快照
 *   守望  ：读墓碑/快照执行 GC，并留 work/dead.json（只存已删 tid，不存内容）
 *   打工端：desk.py read/join 看到墓碑或 dead 名单，明确回「去复制新卡」
 *
 * 全部仓写走单线程 worker：一次性删掉十几个对话时，N 个并发 PUT 会互相撞 409，
 * 墓碑丢一个，那个对话在仓里就永远清不掉。串行 + 三次重试才靠得住。
 * delete() 是 @Synchronized，这里绝不能同步发请求。
 */
object YuanbaoLifecycle {
    private const val REPO = "zjh1934/yuanbao-phone-relay"
    private const val BRANCH = "relay"
    private const val API = "https://api.github.com/repos/$REPO/contents"
    private const val CONVOS = "work/conversations.json"

    private val worker = Executors.newSingleThreadExecutor(ThreadFactory { r ->
        Thread(r, "yuanbao-lifecycle").apply { isDaemon = true }
    })

    @Volatile private var lastIds: Set<String>? = null
    @Volatile private var lastSync = 0L
    /** 最近一次确定下来的窗口 id。currentChat() 短暂变成 Fresh / null 时兜底，
     *  免得同一个窗口里的一句话被归进 _legacy、跟别的窗口串台。 */
    @Volatile private var lastOpenTid: String? = null
    /** 卡在手机里真的生成了才记；首启还没填 token 的那次空跑不算，后面会重试。
     *  内存那份只挡同一进程内的并发；真正跨进程的是 SharedPreferences ——
     *  15:48 进程被杀重启后内存清零，15:50 就往一个已经聊了半天的窗口里
     *  又插了一张入职卡。落盘后重启也不会重弹。 */
    private const val CARD_PREFS = "yuanbao_invite_cards"
    private val cardOk = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun cardPrefs(ctx: Context): android.content.SharedPreferences =
        ctx.getSharedPreferences(CARD_PREFS, Context.MODE_PRIVATE)
    private fun cardShown(ctx: Context, tid: String): Boolean =
        runCatching { cardPrefs(ctx).getBoolean(tid, false) }.getOrDefault(false)
    private fun markCardShown(ctx: Context, tid: String) {
        runCatching { cardPrefs(ctx).edit().putBoolean(tid, true).apply() }
    }
    private fun clearCardShown(ctx: Context, tid: String) {
        runCatching { cardPrefs(ctx).edit().remove(tid).apply() }
    }

    /** 用户此刻真正打开着的窗口。Fresh / null 返回 null，绝不用 lastOpenTid 兜底 ——
     *  兜底会把「后台任务开的对话」也认成用户窗口。 */
    private fun curOpenId(): String? = runCatching {
        when (val c = ConversationStore.shared(YuanbaoRuntime.context()).currentChat()) {
            is CurrentChat.Open -> c.id
            else -> null
        }
    }.getOrNull()
    /** 窗口凭证/元信息写成功就不再重复 PUT：onOpened 会被 setCurrent 反复调用，
     *  每次都 GET+PUT 白烧 PAT。删掉窗口时移除，允许重建。 */
    private val winOk = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /**
     * 删掉当前窗口后 Mika 会自己 newConversation() 补一个空窗口。
     * 那个窗口不该弹入职卡、也不该在仓里生成一个空 tid —— 否则「删一个、冒一个」，
     * 用户就得反复删。这段时间内开启的窗口只给个标题，不发卡、不写仓。
     */
    @Volatile private var suppressOpenUntil = 0L
    /** newConversation() 先给 id、setCurrent(Open) 随后才切过去；task_id 也走
     *  newConversation() 但永远不会有那次 setCurrent。这里先记下，靠后者认领。 */
    @Volatile private var pendingNewTid: String? = null

    /** 删除清理的可见状态：开始 / 结束各给一次提示，用户不用盯着侧栏猜。 */
    data class CleanupUi(val text: String, val busy: Boolean)
    private val _cleanup = kotlinx.coroutines.flow.MutableStateFlow<CleanupUi?>(null)
    val cleanup: kotlinx.coroutines.flow.StateFlow<CleanupUi?> = _cleanup

    fun lastOpenTid(): String? = lastOpenTid

    private fun showToast(text: String) {
        runCatching {
            val app = YuanbaoRuntime.context()
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun emitCleanup(text: String, busy: Boolean, dismissAfterMs: Long = 0L) {
        _cleanup.value = CleanupUi(text, busy)
        showToast(text)
        if (dismissAfterMs > 0) {
            Handler(Looper.getMainLooper()).postDelayed({ _cleanup.value = null }, dismissAfterMs)
        }
    }

    /** 给自动补位 / 刚新建的窗口一个默认标题，侧栏不再是一个没名字的幽灵。 */
    private fun titleWindow(tid: String) {
        runCatching {
            val store = ConversationStore.shared(YuanbaoRuntime.context())
            if (store.title(tid) == null) {
                val label = "新对话 · " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                store.setTitle(tid, label)
            }
        }
    }

    /**
     * 窗口事件：newConversation() 生成 id 时、setCurrent(Open) 切窗口时、
     * 以及这个窗口真发了 complete() 时。一个窗口一辈子只弹一张卡。
     *
     * 15:48 进程被杀重启，cardOk 内存集合清零；15:50 用户点「继续」那一轮
     * 的 ensureInvite 又往一个聊了半天的窗口里插了一张入职卡。所以是否弹过
     * 卡必须落 SharedPreferences，不能只在内存里记。
     *
     * 15:43 还有一处：dispatch_task 的 task_id 也走 newConversation()，
     * 日志里「窗口已开，本地入职卡就位：f8953da7…」那个 id 就是 15:43:54
     * 工具结果里的 task_id。判据用事件顺序：用户开窗后会紧接一次
     * setCurrent(Open)，task_id 永远没有；「切回已有窗口」也不该插卡。
     *
     * 这里只做本地的事 —— 给窗口名字、弹本地气泡，不写任何仓文件（卡里带
     * 凭据，中转仓公开）；仓里的 window.json / invites 留给 ensureWindow()，
     * 由 runRequest 在真请求到来时才写。
     */
    fun onOpened(tid: String, fromNew: Boolean = false) {
        if (tid.isBlank() || tid == "_legacy") return
        // 删完当前窗口 Mika 会自己补一个空窗口：只给标题，不弹卡、不写仓。
        // 放在最前面，保证补位窗口不会被下面的事件顺序判据顺手挡掉名字。
        if (System.currentTimeMillis() < suppressOpenUntil) {
            worker.execute { titleWindow(tid) }
            YuanbaoDiag.note("删除后自动补位，只给标题不发卡：$tid")
            return
        }
        // 只认这一种弹卡时机：用户新建窗口 → newConversation(fromNew) 先给 id，
        // 紧接着 setCurrent(Open) 切过去再调一次，靠 pendingNewTid 把两次对上。
        // dispatch_task 的 task_id 也走 newConversation(fromNew)，但永远没有
        // 那次 setCurrent；「切回已有窗口」同样不该在聊了半天的对话中间插卡。
        val cur = curOpenId()
        if (fromNew) {
            // 冷启动第一个窗口没有旧窗口可切，直接弹；别留 pending，
            // 否则紧接着那次 setCurrent 会再走到这里弹第二张。
            if (cur != null && tid != cur) {
                pendingNewTid = tid
                YuanbaoDiag.note("新建窗口先记下，等 setCurrent：${tid.take(8)}")
                return
            }
            pendingNewTid = null
        } else if (pendingNewTid == tid) {
            pendingNewTid = null            // 用户开窗后的那次 setCurrent，放行
        } else {
            YuanbaoDiag.note("切到已有窗口，不在对话中间插卡：${tid.take(8)}")
            return
        }
        if (cur != null && tid != cur) {
            YuanbaoDiag.note("跳过非用户窗口的窗口事件：${tid.take(8)}")
            return
        }
        lastOpenTid = tid
        // 卡已经弹过就别每轮起一次 worker。落盘那份挡进程重启，内存那份挡并发。
        val app = runCatching { YuanbaoRuntime.context() }.getOrNull()
        if (cardOk.contains(tid) || (app != null && cardShown(app, tid))) return
        // 同步占位：newConversation 和 setCurrent 可能连着两次进来，worker 还没
        // 跑完时两边都通过检查就会弹两张。失败再撤掉，允许重试。
        cardOk.add(tid)
        worker.execute {
            runCatching {
                val ctx = YuanbaoRuntime.context()
                val token = YuanbaoTokenStore(ctx).token() ?: run {
                    cardOk.remove(tid)
                    return@runCatching
                }
                // ① 先给个名字，侧栏不显示幽灵
                titleWindow(tid)
                // ② 本地气泡：含 tid、短码 + 凭据，只显示在这台手机的这个窗口里
                YuanbaoPush.showInvite(ctx, tid, InviteCard.render(tid, token))
                markCardShown(ctx, tid)
                YuanbaoDiag.note("窗口已开，本地入职卡就位：$tid"
                    + "（new=$fromNew，仓凭证等真请求再写）")
            }.onFailure {
                cardOk.remove(tid)
                YuanbaoDiag.note("入职卡没写成：${it.javaClass.simpleName}")
            }
        }
    }

    /** 只写窗口凭证与元信息，不弹卡。唯一调用点是 ensureWindow（真请求），幂等。 */
    private fun writeWindowFiles(token: String, tid: String) {
        if (tid.isBlank() || tid == "_legacy" || winOk.contains(tid)) return
        val code = tid.take(8)
        val win = JSONObject()
            .put("tid", tid)
            .put("code", code)
            .put("ts", System.currentTimeMillis() / 1000)
            .put("by", "mika-app")
            .toString()
        putIfAbsent(token, "threads/$tid/window.json", win, 3)
        val meta = JSONObject()
            .put("tid", tid)
            .put("code", code)
            .put("ts", System.currentTimeMillis() / 1000)
            .put("how", "python3 desk.py join $tid $code")
            .toString()
        putIfAbsent(token, "work/invites/$tid.json", meta, 3)
        winOk.add(tid)
    }

    /**
     * 真有请求进来 = 这确实是个对话窗口。仓里的 window.json / invites 只在
     * 这里写（runRequest 每轮调一次，winOk 幂等）。dispatch_task 的 task_id
     * 永远走不到这里，幽灵 thread 就此绝迹。卡仍由 onOpened 在本地弹。
     */
    fun ensureWindow(tid: String) {
        if (tid.isBlank() || tid == "_legacy" || winOk.contains(tid)) return
        worker.execute {
            runCatching {
                val token = YuanbaoTokenStore(YuanbaoRuntime.context()).token()
                    ?: return@runCatching
                writeWindowFiles(token, tid)
            }.onFailure { YuanbaoDiag.note("补写窗口凭证没成：${it.javaClass.simpleName}") }
        }
    }

    /** ConversationStore.delete() 第一行调用。只起一个排队任务，立刻返回。 */
    fun onDeleted(tid: String) {
        if (tid.isBlank() || tid == "_legacy") return
        // 删完当前窗口，Mika 会立刻补一个空窗口；抑制它弹卡，避免「删一个冒一个」
        winOk.remove(tid)
        cardOk.remove(tid)
        if (pendingNewTid == tid) pendingNewTid = null
        runCatching { clearCardShown(YuanbaoRuntime.context(), tid) }
        suppressOpenUntil = System.currentTimeMillis() + 1_500L
        emitCleanup("正在删除对话并清理仓库记录…", busy = true)
        worker.execute {
            runCatching {
                val app = YuanbaoRuntime.context()
                val token = YuanbaoTokenStore(app).token() ?: return@runCatching
                val body = JSONObject()
                    .put("tid", tid)
                    .put("ts", System.currentTimeMillis() / 1000)
                    .put("by", "mika-app")
                    .put("reason", "conversation_deleted")
                    .toString()
                // 只新建：重复删同一个对话不会覆盖，也不会误删守望刚清过的痕迹
                putIfAbsent(token, "work/tombstones/$tid.json", body, 3)

                // 关键：删掉的窗口不会再有 complete()，旧代码要等「下一轮请求」才重算存活快照，
                // 于是 work/conversations.json 里一直留着这个 tid，守望 GC 看见 alive 就不敢清。
                // 这里立刻把 alive 快照里的这个 tid 拿掉，仓侧才能真正清干净。
                val alive = mutableSetOf<String>()
                runCatching {
                    val store = ConversationStore.shared(app)
                    store.list(includeArchived = true).forEach { alive += it.id }
                    when (val cur = store.currentChat()) {
                        is CurrentChat.Open -> alive += cur.id
                        else -> Unit
                    }
                }
                alive.remove(tid)
                val snap = alive.toSet()
                lastIds = snap
                lastSync = System.currentTimeMillis()
                val snapBody = JSONObject()
                    .put("ts", System.currentTimeMillis() / 1000)
                    .put("by", "mika-app")
                    .put("alive", JSONArray(snap.sorted()))
                    .toString()
                put(token, CONVOS, snapBody, 3)
                YuanbaoDiag.note("对话已删，墓碑已写、存活快照已更新：$tid")
                emitCleanup("已删除，仓库里这个窗口的记录正在清空", busy = false, dismissAfterMs = 2_600L)
            }.onFailure {
                YuanbaoDiag.note("写墓碑没成：${it.javaClass.simpleName}")
                emitCleanup("清理暂时没成，稍后会自动重试", busy = false, dismissAfterMs = 2_600L)
            }
        }
    }

    /** 每轮 complete 顺带调一次；本地对话集合没变就一个请求都不发。也丢 worker，不挡模型等待。 */
    fun sync(context: Context = YuanbaoRuntime.context()) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        if (lastIds != null && now - lastSync < 20_000L) return
        val ids = mutableSetOf<String>()
        runCatching {
            val store = ConversationStore.shared(app)
            // 归档的对话也算活着：别把用户暂时收起来的对话当成删掉。
            store.list(includeArchived = true).forEach { ids += it.id }
            when (val cur = store.currentChat()) {
                is CurrentChat.Open -> ids += cur.id      // 刚 new 还没落盘的活动对话
                else -> Unit
            }
        }
        val snap = ids.toSet()
        if (snap == lastIds) { lastSync = now; return }
        worker.execute {
            runCatching {
                val token = YuanbaoTokenStore(app).token() ?: return@runCatching
                val body = JSONObject()
                    .put("ts", now / 1000)
                    .put("by", "mika-app")
                    .put("alive", JSONArray(snap.sorted()))
                    .toString()
                put(token, CONVOS, body, 3)
                lastIds = snap
                lastSync = System.currentTimeMillis()
                YuanbaoDiag.note("对话快照：${snap.size} 个")
            }.onFailure { YuanbaoDiag.note("写快照没成：${it.javaClass.simpleName}") }
        }
    }

    /** 只新建。已存在就跳过，并发下别人先写也当跳过。 */
    private fun putIfAbsent(token: String, path: String, content: String, tries: Int) {
        repeat(tries) { attempt ->
            val (code, _) = call(token, path, "GET")
            if (code == 200) return                         // 已存在，幂等
            val (c2, _) = YuanbaoRepoWriteGate.run { call(token, path, "PUT", envelope(path, content, null)) }
            if (c2 in 200..299) return
            if (c2 == 409 || c2 == 422) {
                // 同一 branch 连续写会撞 409，不代表文件已存在；退一下再试
                Thread.sleep(300L * (attempt + 1))
                return@repeat
            }
            if (attempt == tries - 1) YuanbaoDiag.note("墓碑写仓 $tries 次没成：$path ($c2)")
        }
    }

    /** 新建或更新：PUT 前取 sha，409/422 重取一次再写。 */
    private fun put(token: String, path: String, content: String, tries: Int) {
        repeat(tries) { attempt ->
            val sha = shaOf(token, path)
            val (code, _) = YuanbaoRepoWriteGate.run { call(token, path, "PUT", envelope(path, content, sha)) }
            if (code in 200..299) return
            if (attempt == tries - 1) YuanbaoDiag.note("快照写仓 $tries 次没成：$path ($code)")
            Thread.sleep(400L * (attempt + 1))
        }
    }

    private fun envelope(path: String, content: String, sha: String?): String {
        val body = JSONObject()
            .put("message", "yuanbao: $path")
            .put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            .put("branch", BRANCH)
        sha?.let { body.put("sha", it) }
        return body.toString()
    }

    private fun shaOf(token: String, path: String): String? {
        val (code, text) = call(token, path, "GET")
        if (code != 200) return null
        return runCatching { JSONObject(text).optString("sha").ifEmpty { null } }.getOrNull()
    }

    private fun call(token: String, path: String, method: String, body: String? = null): Pair<Int, String> {
        val url = URL("$API/$path" + if (method == "GET") "?ref=$BRANCH&_=${System.currentTimeMillis()}" else "")
        val c = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "mika-yuanbao")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        return try {
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            code to text
        } finally { c.disconnect() }
    }
}
