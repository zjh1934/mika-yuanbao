package com.wangzan101.mika.settings

import android.content.Context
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
 * APP 自己 6 秒看一次中转仓 push/：元宝在这边写一条（文字、图片、文件），就直接变成
 * 用户此刻所在对话里的一条 Mika 气泡。不等用户打字、不等前台刷新、也不过模型——
 * 那句话本来就是元宝写好的。
 *
 * 图片/文件怎么才能真显示（按 Mika 真实渲染链路，不是塞给模型的 image part）：
 *  1. 字节写进这个对话的沙箱工作区 files/sandbox/work/c-<id>/out/<name>
 *  2. 回答文本里带上 Markdown 引用 ![name](/workspace/out/<name>) 或 [name](/workspace/out/<name>)
 *  3. ChatCards 的 OutputRefs → MarkdownModel.workspaceRefs → SentPhotos/SentFileCard 画出来
 *  4. 点开时 AttachFiles.openSent 经 WorkspaceFileGate 从同一工作区读出来
 * 另外 Turn.photos 也一并填上，回答下面的照片格子也能画。
 *
 * push/ 每条一个 json，只新建、不覆盖；本机记下已插过的文件名，重启不重复插。
 */
object YuanbaoPush {
    private const val REPO = "zjh1934/yuanbao-phone-relay"
    private const val BRANCH = "relay"
    private const val POLL_MS = 6_000L
    private const val MAX_ASSET = 8L * 1024 * 1024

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
            val dirs = SandboxDirs(app)
            while (isActive) {
                try {
                    val token = YuanbaoTokenStore(app).token()
                    if (!token.isNullOrBlank()) {
                        val list = JSONArray(fetch(token, "push"))
                        for (i in 0 until list.length()) {
                            val name = list.getJSONObject(i).optString("name")
                            if (!name.endsWith(".json") || name in seen) continue
                            val meta = JSONObject(fetch(token, "push/$name"))
                            var encoded = meta.optString("content")
                            if (encoded.isEmpty()) {
                                // 带多张图时会超过 1MB，GitHub 不给 content，走 download_url
                                val dl = meta.optString("download_url")
                                if (dl.isNotEmpty()) encoded = Base64.encodeToString(
                                    fetchBytes(token, dl), Base64.NO_WRAP
                                )
                            }
                            if (encoded.isEmpty()) continue
                            val payload = JSONObject(
                                String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                            )
                            post(app, store, dirs, payload, name.removeSuffix(".json"))
                            seen.add(name)
                            prefs.edit().putStringSet("seen", seen.toSet()).apply()
                            YuanbaoDiag.note("插话 $name 已进对话")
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
    private fun post(
        app: Context, store: ConversationStore, dirs: SandboxDirs,
        payload: JSONObject, id: String,
    ) {
        val cur = store.currentChat()
        val conversationId = when (cur) {
            is CurrentChat.Open -> cur.id
            else -> store.newConversation().also { store.setCurrent(CurrentChat.Open(it)) }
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
            if (!writeAsset(dirs, root, "out/$fileName", bytes)) continue
            val w = im.optInt("w", 0); val h = im.optInt("h", 0)
            photos.add(GeneratedPhoto("/workspace/out/$fileName", w, h, prompt = label))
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
            if (!writeAsset(dirs, root, "out/$fileName", bytes)) continue
            refs.append("\n\n[").append(label).append("](/workspace/out/").append(fileName).append(")")
        }

        val outcome = refs.toString().trim()
        if (outcome.isEmpty() && photos.isEmpty()) return
        store.append(
            conversationId,
            Turn(
                userText = "",
                outcome = outcome,
                status = "succeeded",
                runId = "yuanbao:$id",
                photos = photos,
            ),
        )
    }

    /** 经 WorkspaceFileGate 写，路径越界/符号链接会被它挡掉；已存在就跳过不覆盖。 */
    private fun writeAsset(dirs: SandboxDirs, root: File, rel: String, bytes: ByteArray): Boolean =
        runCatching {
            if (!root.exists()) root.mkdirs()
            val target = File(root, rel)
            // 同一个 id 重复投递时文件已在，直接复用，别再建（createNew 会报 file_exists）
            if (target.isFile && target.length() > 0) return true
            dirs.gate.createNew(root, rel).use { g -> g.output().use { it.write(bytes); it.flush() } }
            true
        }.getOrDefault(false)

    private fun safeName(name: String): String = name
        .replace(Regex("[\\x00-\\x1f/\\\\\\[\\]()]"), "_")
        .take(60).ifBlank { "附件" }

    private fun fetch(token: String, path: String): String =
        String(connection(token, path).inputStream.use { it.readBytes() }, Charsets.UTF_8)

    private fun fetchBytes(token: String, rawUrl: String): ByteArray =
        URL(rawUrl).openConnection().let { c ->
            c as HttpURLConnection
            c.requestMethod = "GET"
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("User-Agent", "mika-yuanbao-push")
            c.connectTimeout = 12_000
            c.readTimeout = 30_000
            c.inputStream.use { it.readBytes() }
        }

    private fun connection(token: String, path: String): HttpURLConnection {
        val url = URL("https://api.github.com/repos/$REPO/contents/$path?ref=$BRANCH")
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "mika-yuanbao-push")
        c.connectTimeout = 12_000
        c.readTimeout = 25_000
        return c
    }
}
