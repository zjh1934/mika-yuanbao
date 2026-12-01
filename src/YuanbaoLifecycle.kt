package com.wangzan101.mika.settings

import android.content.Context
import android.util.Base64
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.CurrentChat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 三端对齐的「对话生命周期」。
 *
 * Mika 里删掉一个对话 → 仓里关于它的一切清掉；Mika 里新建一个对话 → 仓里多一份。
 *   APP   ：delete() 时写 work/tombstones/<tid>.json，平时写 work/conversations.json（本地存活 id 快照）
 *   守望  ：读墓碑/快照，执行 GC，把该 tid 的请求、回执、认领、入职卡、轮次、分片全删
 *   打工端：desk.py read/join 看到 tid 已不在存活快照，就明确回「这个对话被删了，去复制新卡」
 *
 * 所有网络都在后台协程里，delete() 是 @Synchronized，绝不能在这里同步发请求。
 */
object YuanbaoLifecycle {
    private const val REPO = "zjh1934/yuanbao-phone-relay"
    private const val BRANCH = "relay"
    private const val API = "https://api.github.com/repos/$REPO/contents"
    private const val CONVOS = "work/conversations.json"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var lastIds: Set<String>? = null
    @Volatile private var lastSync = 0L

    /** ConversationStore.delete() 第一行调用。删对话这件事本身是同步的，仓的活全丢后台。 */
    fun onDeleted(tid: String) {
        if (tid.isBlank() || tid == "_legacy") return
        scope.launch {
            runCatching {
                val token = YuanbaoTokenStore().token() ?: return@runCatching
                val body = JSONObject()
                    .put("tid", tid)
                    .put("ts", System.currentTimeMillis() / 1000)
                    .put("by", "mika-app")
                    .put("reason", "conversation_deleted")
                    .toString()
                put(token, "work/tombstones/$tid.json", body)
                lastIds = null          // 强制下一轮重算存活快照
                sync()
                YuanbaoDiag.note("对话已删，仓里等待清理：$tid")
            }
        }
    }

    /** 每轮 complete 顺带调一次；本地对话集合没变就一个请求都不发。 */
    fun sync(context: Context = YuanbaoRuntime.context()) {
        val now = System.currentTimeMillis()
        if (lastIds != null && now - lastSync < 20_000L) return
        val ids = mutableSetOf<String>()
        runCatching {
            val store = ConversationStore.shared(context)
            // 归档的对话也算活着：别把用户暂时收起来的对话当成删掉。
            store.list(includeArchived = true).forEach { ids += it.id }
            when (val cur = store.currentChat()) {
                is CurrentChat.Open -> ids += cur.id      // 刚 new 还没落盘的活动对话
                else -> Unit
            }
        }
        val snap = ids.toSet()
        if (snap == lastIds) { lastSync = now; return }
        val token = YuanbaoTokenStore(context).token() ?: return
        val body = JSONObject()
            .put("ts", now / 1000)
            .put("by", "mika-app")
            .put("alive", JSONArray(snap.sorted()))
            .toString()
        runCatching {
            put(token, CONVOS, body)
            lastIds = snap
            lastSync = now
            YuanbaoDiag.note("对话快照：${snap.size} 个")
        }
    }

    /** 只新建/更新这一个仓文件。PUT 前取 sha，409/422 重取一次。 */
    private fun put(token: String, path: String, content: String) {
        val encoded = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        var sha = shaOf(token, path)
        repeat(2) {
            val body = JSONObject()
                .put("message", "yuanbao: $path")
                .put("content", encoded)
                .put("branch", BRANCH)
            sha?.let { body.put("sha", it) }
            val (code, _) = call(token, path, "PUT", body.toString())
            if (code in 200..299) return
            sha = shaOf(token, path)
        }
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
