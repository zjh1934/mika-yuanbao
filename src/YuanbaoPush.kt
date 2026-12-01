package com.wangzan101.mika.settings

import android.content.Context
import android.util.Base64
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.CurrentChat
import com.wangzan101.mika.core.agent.Turn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 元宝主动插话。
 *
 * 之前「插话」靠 Mika 自己每轮后台刷新开一次 complete()，节拍在 Mika 手上，一分钟左右才一句。
 * 这里改成 APP 自己 6 秒看一次中转仓的 push/：元宝在这边写一句进去，就直接写进用户此刻所在的对话，
 * 变成一条 Mika 气泡。不等用户打字，也不等前台刷新，更不经过模型——那句话本来就是元宝写好的。
 *
 * push/ 里每条一个 json，只新建、不覆盖；本机记下已经插过的文件名，重启也不会重复插。
 */
object YuanbaoPush {
    private const val REPO = "zjh1934/yuanbao-phone-relay"
    private const val BRANCH = "relay"
    private const val POLL_MS = 6_000L

    @Volatile private var started = false

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val prefs = app.getSharedPreferences("yuanbao_push", Context.MODE_PRIVATE)
            val seen = (prefs.getStringSet("seen", emptySet()) ?: emptySet()).toMutableSet()
            val store = ConversationStore(app)
            while (isActive) {
                try {
                    val token = YuanbaoTokenStore(app).token()
                    if (!token.isNullOrBlank()) {
                        val list = JSONArray(fetch(token, "push"))
                        for (i in 0 until list.length()) {
                            val name = list.getJSONObject(i).optString("name")
                            if (!name.endsWith(".json") || name in seen) continue
                            val meta = JSONObject(fetch(token, "push/$name"))
                            val encoded = meta.optString("content")
                            if (encoded.isEmpty()) continue
                            val payload = String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                            val text = JSONObject(payload).optString("text").trim()
                            if (text.isNotEmpty()) {
                                post(store, text, name.removeSuffix(".json"))
                                YuanbaoDiag.note("插话 $name 已进对话")
                            }
                            seen.add(name)
                            prefs.edit().putStringSet("seen", seen.toSet()).apply()
                        }
                    }
                } catch (e: Throwable) {
                    YuanbaoDiag.note("插话轮询 ${e.javaClass.simpleName}")
                }
                delay(POLL_MS)
            }
        }
    }

    /** 写进用户此刻所在的对话；还没进过任何对话就新开一个并切过去。 */
    private fun post(store: ConversationStore, text: String, id: String) {
        val cur = store.currentChat()
        val conversationId = when (cur) {
            is CurrentChat.Open -> cur.id
            else -> store.newConversation().also { store.setCurrent(CurrentChat.Open(it)) }
        }
        // 跟 Mika 自己写通知那一轮同样的形状：没有用户的话，status=succeeded，runId 用 yuanbao: 前缀
        store.append(conversationId, Turn("", text, "succeeded", runId = "yuanbao:$id"))
    }

    private fun fetch(token: String, path: String): String {
        val url = URL("https://api.github.com/repos/$REPO/contents/$path?ref=$BRANCH")
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "mika-yuanbao-push")
        c.connectTimeout = 12_000
        c.readTimeout = 25_000
        return c.inputStream.bufferedReader().use { it.readText() }
    }
}
