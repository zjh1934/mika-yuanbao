package com.wangzan101.mika.settings

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.CurrentChat
import com.wangzan101.mika.core.agent.GeneratedPhoto
import com.wangzan101.mika.core.agent.Turn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 元宝主动把东西发进 Mika 对话。
 *
 * 两条节拍：本地 6 秒兜底轮询 + 门铃（公开仓 bell/tick.txt 的条件请求）一变就立刻再拉。
 * 门铃不通时兜底照旧，绝不成为单点。
 *
 * 图片/文件怎么才能真显示（按 Mika 真实渲染链路，不是塞给模型的 image part）：
 *  1. 字节写进这个对话的沙箱工作区 files/sandbox/work/c-<id>/out/<name>
 *  2. 回答文本里带上 Markdown 引用 ![name](/workspace/out/<name>) 或 [name](/workspace/out/<name>)
 *  3. ChatCards 的 OutputRefs → MarkdownModel.workspaceRefs → SentPhotos/SentFileCard 画出来
 *  4. 点开时 AttachFiles.openSent 经 WorkspaceFileGate 从同一工作区读出来
 *  另外 Turn.photos 也一并填上，回答下面的照片格子也能画。
 *
 * push/ 每条一个 json，只新建、不覆盖；本机记下已插过的文件名，重启不重复插。
 */
object YuanbaoPush {
    private const val REPO = "zjh1934/yuanbao-phone-relay"
    private const val BRANCH = "relay"
    private const val POLL_MS = 6_000L
    private const val MAX_ASSET = 8L * 1024 * 1024

    @Volatile private var started = false
    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var store: ConversationStore
    private lateinit var dirs: SandboxDirs
    private val seen = mutableSetOf<String>()
    // push/ 目录清单的 ETag：没新文件时 GitHub 回 304，不计 core 配额
    @Volatile private var listEtag: String? = null

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        prefs = app.getSharedPreferences("yuanbao_push", Context.MODE_PRIVATE)
        seen.addAll(prefs.getStringSet("seen", emptySet()) ?: emptySet())
        store = ConversationStore(app)
        dirs = SandboxDirs(app)

        // 开发者日志：本机缓冲 + 每 3 分钟追加上传到 devlog/，崩溃也留一行
        YuanbaoDevLog.start(app)

        // 兜底轮询
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            while (isActive) {
                pollOnce()
                delay(POLL_MS)
            }
        }

        // 门铃：仓里一写就叮一声，这里立刻拉，不等 6 秒
        YuanbaoBell.start(app) { pollOnce() }
    }

    /** @Synchronized 防门铃与兜底同时写同一条；已插过的名字记在本机，重启不重复。 */
    @Synchronized
    fun pollOnce() {
        try {
            val token = YuanbaoTokenStore(app).token() ?: return
            val (code, body) = fetchDir(token, "push", listEtag)
            if (code == 304 || code != 200) return
            val list = JSONArray(body)
            for (i in 0 until list.length()) {
                val name = list.getJSONObject(i).optString("name")
                if (!name.endsWith(".json") || name in seen) continue
                val meta = JSONObject(fetch(token, "push/$name"))
                var encoded = meta.optString("content")
                if (encoded.isEmpty()) {
                    // 带多张图时会超过 1MB，GitHub 不给 content，走 download_url
                    val dl = meta.optString("download_url")
                    if (dl.isNotEmpty()) encoded = Base64.encodeToString(fetchBytes(token, dl), Base64.NO_WRAP)
                }
                if (encoded.isEmpty()) continue
                val payload = JSONObject(String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8))
                post(payload, name.removeSuffix(".json"))
                seen.add(name)
                prefs.edit().putStringSet("seen", seen.toSet()).apply()
                YuanbaoDiag.note("插话 $name 已进对话")
            }
        } catch (e: Throwable) {
            YuanbaoDiag.note("插话轮询 ${e.javaClass.simpleName}")
        }
    }

    /**
     * 入职卡只在手机本地生成，不写任何仓文件。
     * 卡里带凭据；中转仓是公开的，含凭据的文本绝不能进仓。
     * 复用 post（它按 thread 把气泡送进指定窗口），start 幂等，worker 线程调也安全。
     */
    fun showInvite(context: Context, tid: String, text: String) {
        runCatching {
            start(context)
            val payload = JSONObject()
                .put("by", "yuanbao")
                .put("t", System.currentTimeMillis() / 1000)
                .put("kind", "invite")
                .put("thread", tid)
                .put("text", text)
            post(payload, "invite-$tid")
        }
    }

    /** 写进用户此刻所在的对话；还没进过任何对话就新开一个并切过去。 */
    private fun post(payload: JSONObject, id: String) {
        // 打工对话主动插的话带 thread：只落到它认领的那个 Mika 对话，不串到用户当前所在的其他对话。
        // 没带 thread 的旧消息维持原行为（插到用户此刻所在的对话）。
        val wanted = payload.optString("thread").takeIf { it.isNotBlank() && it != "_legacy" }
        val conversationId = wanted ?: run {
            val cur = store.currentChat()
            when (cur) {
                is CurrentChat.Open -> cur.id
                // 兜底只用已经确定下来的窗口。绝不 newConversation()+setCurrent()：
                // 那会真的开一个窗口并切过去，用户手动停任务后看到「又冒出一个对话」。
                else -> YuanbaoLifecycle.lastOpenTid() ?: run {
                    YuanbaoDiag.note("插话没有目标窗口，丢弃：$id")
                    return
                }
            }
        }
        val root = dirs.workspace(WorkspaceKey.Conversation(conversationId))
        val text = payload.optString("text").trim()
        val refs = StringBuilder(text)
        val photos = mutableListOf<GeneratedPhoto>()

        // 图片：落盘 + Markdown 引用 + Turn.photos
        val images = payload.optJSONArray("images") ?: JSONArray()
        for (j in 0 until images.length()) {
            val im = images.optJSONObject(j) ?: continue
            val b64 = im.optString("base64")
            if (b64.isEmpty() || b64.length > MAX_ASSET * 4 / 3 + 1024) continue
            val bytes = try { Base64.decode(b64, Base64.DEFAULT) } catch (_: Throwable) { continue }
            if (bytes.isEmpty() || bytes.size > MAX_ASSET) continue
            val ext = when (im.optString("mime")) {
                "image/png" -> "png"; "image/webp" -> "webp"; else -> "jpg"
            }
            val label = safeName(im.optString("name").ifBlank { "图${j + 1}" })
            val fileName = "yuanbao_${id}_${j + 1}.$ext"
            if (!writeAsset(root, "out/$fileName", bytes)) continue
            photos.add(GeneratedPhoto("/workspace/out/$fileName", im.optInt("w", 0), im.optInt("h", 0), prompt = label))
            refs.append("\n\n![").append(label).append("](/workspace/out/").append(fileName).append(")")
        }

        // 文件：落盘 + Markdown 链接，SentFileCard 画卡片
        val files = payload.optJSONArray("files") ?: JSONArray()
        for (j in 0 until files.length()) {
            val f = files.optJSONObject(j) ?: continue
            val b64 = f.optString("base64")
            if (b64.isEmpty()) continue
            val bytes = try { Base64.decode(b64, Base64.DEFAULT) } catch (_: Throwable) { continue }
            if (bytes.isEmpty() || bytes.size > MAX_ASSET) continue
            val label = safeName(f.optString("name").ifBlank { "文件${j + 1}" })
            val fileName = "yuanbao_${id}_f${j + 1}_" + label
            if (!writeAsset(root, "out/$fileName", bytes)) continue
            refs.append("\n\n[").append(label).append("](/workspace/out/").append(fileName).append(")")
        }

        val outcome = refs.toString().trim()
        if (outcome.isEmpty() && photos.isEmpty()) return
        // 入职卡这条 Turn 用专用前缀：它只是给用户复制的 UI 气泡，不是对话历史。
        // buildRequest 按内容整条跳过；前缀留作第二条识别线，方便排障时一眼看出。
        val runId = if (payload.optString("kind") == "invite")
            "yuanbao:invite:$id" else "yuanbao:$id"
        store.append(
            conversationId,
            Turn(userText = "", outcome = outcome, status = "succeeded",
                 runId = runId, photos = photos),
        )
    }

    /** 经 WorkspaceFileGate 写，越界/符号链接会被它挡掉；已存在就复用，不覆盖。 */
    private fun writeAsset(root: File, rel: String, bytes: ByteArray): Boolean = runCatching {
        if (!root.exists()) root.mkdirs()
        val target = File(root, rel)
        if (target.isFile && target.length() > 0) return true
        dirs.gate.createNew(root, rel).use { g -> g.output().use { it.write(bytes); it.flush() } }
        true
    }.getOrDefault(false)

    private fun safeName(name: String): String = name
        .replace(Regex("[\\x00-\\x1f/\\\\\\[\\]()]"), "_")
        .take(60).ifBlank { "附件" }

    /** 目录清单走条件请求：目录没变时 304 不计 core 配额，整轮直接跳过。 */
    private fun fetchDir(token: String, path: String, etag: String?): Pair<Int, String> {
        val c = connection(token, path, etag)
        return try {
            when (c.responseCode) {
                304 -> 304 to ""
                200 -> {
                    listEtag = c.getHeaderField("ETag")
                    200 to c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
                }
                else -> c.responseCode to ""
            }
        } finally {
            c.disconnect()
        }
    }

    private fun fetch(token: String, path: String): String =
        String(connection(token, path).inputStream.use { it.readBytes() }, Charsets.UTF_8)

    private fun fetchBytes(token: String, rawUrl: String): ByteArray =
        (URL(rawUrl).openConnection() as HttpURLConnection).run {
            requestMethod = "GET"
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("User-Agent", "mika-yuanbao-push")
            connectTimeout = 12_000
            readTimeout = 30_000
            inputStream.use { it.readBytes() }
        }

    private fun connection(token: String, path: String, etag: String? = null): HttpURLConnection {
        val c = URL("https://api.github.com/repos/$REPO/contents/$path?ref=$BRANCH")
            .openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        etag?.let { c.setRequestProperty("If-None-Match", it) }
        c.setRequestProperty("User-Agent", "mika-yuanbao-push")
        c.connectTimeout = 12_000
        c.readTimeout = 25_000
        return c
    }
}
