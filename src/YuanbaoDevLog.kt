package com.wangzan101.mika.settings

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 开发者日志：本机按行追加，每 5 分钟把新增行合并上传到中转仓 devlog/ 专用区。
 *
 * 追加，不覆盖：远端已有内容读回来 + 新行拼在后面，带 sha 写；409 重取重放。
 * 按天一个文件、随机设备号，不写 token、不写聊天正文、不写截图。
 * 我在另一边随时能读着排查「工具调用没跑通」「限流」「崩溃」这类问题。
 */
object YuanbaoDevLog {
    private const val REPO = "zjh1934/yuanbao-phone-relay"
    private const val BRANCH = "relay"
    private const val FILE = "yuanbao-devlog.jsonl"
    // 本来就是按行缓冲、一次上传合并写；没有新行时连 GET 都不发。
    // 拉到 5 分钟，进一步压低常态写请求，撞写内容 500 次/h 的次级限流。
    private const val INTERVAL_MS = 300_000L

    @Volatile private var started = false
    private val lock = Any()

    fun note(level: String, tag: String, msg: String) {
        runCatching {
            val ctx = YuanbaoRuntime.context()
            val line = JSONObject().apply {
                put("ts", System.currentTimeMillis())
                put("level", level)
                put("tag", tag)
                put("msg", scrub(msg).take(300))
            }.toString()
            synchronized(lock) {
                File(ctx.applicationContext.filesDir, FILE).appendText(line + "\n", Charsets.UTF_8)
            }
        }
    }

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext

        // 崩溃也要留一行，再交回原来的 handler
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            note("E", "crash", "${thread.name}: ${error.javaClass.simpleName}: ${error.message ?: ""}")
            prev?.uncaughtException(thread, error)
        }

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            note("I", "start", "devlog 启动，每 5 分钟合并上传")
            while (isActive) {
                try {
                    upload(app)
                } catch (e: Throwable) {
                    // 上传失败不记新行，免得失败本身把缓冲区撑大
                }
                delay(INTERVAL_MS)
            }
        }
    }

    private fun upload(app: Context) {
        val token = YuanbaoTokenStore(app).token() ?: return
        val f = File(app.filesDir, FILE)
        val lines = synchronized(lock) { if (f.isFile) f.readLines() else emptyList() }
        val prefs = app.getSharedPreferences("yuanbao_devlog", Context.MODE_PRIVATE)
        val done = prefs.getInt("uploaded", 0)
        if (lines.size <= done) return
        val fresh = lines.drop(done)

        val device = prefs.getString("device", null) ?: UUID.randomUUID().toString().take(8).also {
            prefs.edit().putString("device", it).apply()
        }
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
        val path = "devlog/$device-$day.jsonl"

        for (attempt in 1..3) {
            val (code, meta) = get(token, path)
            val old = if (code == 200) decode(meta.optString("content")) else ""
            val sha = if (code == 200) meta.optString("sha").takeIf { it.isNotEmpty() } else null
            val merged = old + fresh.joinToString("\n") + "\n"
            val body = JSONObject().apply {
                put("message", "yuanbao: devlog append")
                put("content", Base64.encodeToString(merged.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                put("branch", BRANCH)
                sha?.let { put("sha", it) }
            }
            if (put(token, path, body)) {
                prefs.edit().putInt("uploaded", lines.size).apply()
                return
            }
        }
    }

    private fun get(token: String, path: String): Pair<Int, JSONObject> {
        val url = "https://api.github.com/repos/$REPO/contents/$path?ref=$BRANCH"
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        headers(c, token)
        val code = c.responseCode
        val text = if (code == 200) c.inputStream.bufferedReader().use { it.readText() } else "{}"
        return code to JSONObject(text)
    }

    private fun put(token: String, path: String, body: JSONObject): Boolean {
        val url = "https://api.github.com/repos/$REPO/contents/$path"
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "PUT"
        headers(c, token)
        c.doOutput = true
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        return c.responseCode in 200..201
    }

    private fun headers(c: HttpURLConnection, token: String) {
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("User-Agent", "mika-yuanbao-devlog")
        c.connectTimeout = 12_000
        c.readTimeout = 25_000
    }

    private fun decode(encoded: String): String = runCatching {
        String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
    }.getOrDefault("")

    /** 任何 token 形态都别进日志。聊天正文、截图一概不记，只记诊断短句。 */
    private fun scrub(s: String): String = s
        .replace(Regex("gh[pousr]_[A-Za-z0-9]{20,}"), "[token]")
        .replace(Regex("github_pat_[A-Za-z0-9_]{20,}"), "[token]")
}
