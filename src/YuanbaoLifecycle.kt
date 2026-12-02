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
    /** 卡在手机里真的生成了才记；首启还没填 token 的那次空跑不算，后面会重试。 */
    private val cardOk = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** 窗口凭证/元信息写成功就不再重复 PUT：onOpened 会被 setCurrent 反复调用，
     *  每次都 GET+PUT 白烧 PAT。删掉窗口时移除，允许重建。 */
    private val winOk = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /**
     * 删掉当前窗口后 Mika 会自己 newConversation() 补一个空窗口。
     * 那个窗口不该弹入职卡、也不该在仓里生成一个空 tid —— 否则「删一个、冒一个」，
     * 用户就得反复删。这段时间内开启的窗口只给个标题，不发卡、不写仓。
     */
    @Volatile private var suppressOpenUntil = 0L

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

    /** 真窗口：已经 Open 到它，或它已落进对话列表；task_id 两者都不成立。 */
    private fun isRealWindow(ctx: android.content.Context, tid: String): Boolean =
        runCatching {
            val store = ConversationStore.shared(ctx)
            val listed = store.list(includeArchived = true).any { it.id == tid }
            val current = store.currentChat()
            listed || (current is CurrentChat.Open && current.id == tid)
        }.getOrDefault(false)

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
     * 用户「新建一个对话窗口」的那一刻调用：newConversation() 生成 id 时、
     * 或 setCurrent(Open) 切到某个窗口时。覆盖加号、右上角、侧栏、定时、分支等所有入口。
     *
     * 卡直接生成在手机本地那个窗口里（YuanbaoPush.showInvite），**不写任何仓文件**：
     * 卡里带凭据，中转仓是公开的，明文凭据绝不能进仓。
     * 仓里只留一份不含凭据的窗口元信息，供守望 GC 与审计。
     *
     * 窗口里来来回回发多少句、办多少件事，都只发这一张卡。
     * newConversation / setCurrent 都是同步调用，这里只往 worker 丢任务立刻返回。
     */
    /**
     * fromNew：id 来自 newConversation()。但 dispatch_task 内部也会调它，
     *          所以 fromNew **不能**单独证明这是窗口（11:45 那次 task_id 被
     *          当成窗口写了 window.json + invites + 弹卡，仓里多一个
     *          rounds=404 的幽灵 thread）。
     * fromRequest：这个窗口真的发起了 complete()，一定是真窗口，穿透一切判据。
     *
     * 真窗口判据：currentChat 已经 Open 到它，或它已落进对话列表。新建窗口
     * 那一刻是 Fresh、还没落盘，所以给 1.2 秒复查；真窗口的 UI 会立刻
     * setCurrent，复查必中。task_id 永远不 setCurrent、也不落对话列表。
     */
    fun onOpened(tid: String, fromNew: Boolean = false, fromRequest: Boolean = false) {
        if (tid.isBlank() || tid == "_legacy") return
        lastOpenTid = tid
        // 删除后自动补位：只给标题，不弹卡、不在仓里留空 tid。
        // 只有「用户真在这个窗口发了请求」才穿透抑制。
        if (!fromRequest && System.currentTimeMillis() < suppressOpenUntil) {
            worker.execute { titleWindow(tid) }
            YuanbaoDiag.note("删除后自动补位，只给标题不发卡：$tid")
            return
        }
        // 卡和凭证都齐了就别每轮起一次 worker（complete 每轮都会调到这里）。
        if (cardOk.contains(tid) && winOk.contains(tid)) return
        worker.execute {
            runCatching {
                val ctx = YuanbaoRuntime.context()
                val token = YuanbaoTokenStore(ctx).token() ?: return@runCatching
                // 只在新开窗/切换这条路径上做真伪确认；真请求直接放行。
                if (!fromRequest) {
                    var real = isRealWindow(ctx, tid)
                    if (!real) {
                        // 新建窗口是 Fresh，UI 的 setCurrent 可能晚半拍。复查三次，
                        // 合计 1.2 秒；task_id 这段时间里也不会变成 current。
                        repeat(3) {
                            if (!real) {
                                Thread.sleep(400L)
                                real = isRealWindow(ctx, tid)
                            }
                        }
                    }
                    if (!real) {
                        YuanbaoDiag.note("跳过非窗口 id（dispatch_task 的 task_id）：$tid")
                        return@runCatching
                    }
                }
                // ① 窗口凭证：仓里这份就是「卡 ↔ 窗口」的匹配点。打工对话 join
                //    时匿名读它、核对卡上短码；贴了旧卡会立刻说清，不再对着一个
                //    已删编号空等 80 秒。只新建、幂等、不含任何凭据。
                val code = tid.take(8)
                writeWindowFiles(token, tid)
                if (!cardOk.contains(tid)) {
                    // ② 先给个名字，侧栏不显示幽灵
                    titleWindow(tid)
                    // ③ 本地气泡：含 tid、短码 + 凭据，只显示在这台手机的这个窗口里
                    YuanbaoPush.showInvite(ctx, tid, InviteCard.render(tid, token))
                }
                cardOk.add(tid)
                YuanbaoDiag.note("窗口已开，凭证+入职卡就位：$tid / $code"
                    + "（new=$fromNew request=$fromRequest real=true）")
            }.onFailure { YuanbaoDiag.note("窗口凭证没写成：${it.javaClass.simpleName}") }
        }
    }

    /** 只写窗口凭证与元信息，不弹卡。开窗钩子和每轮请求都会调，幂等。 */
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
     * 真有请求进来 = 这确实是个对话窗口。补写凭证（不弹卡，卡由 ensureInvite 的
     * onOpened(fromRequest=true) 负责）。用于开窗钩子漏判时的兜底。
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
