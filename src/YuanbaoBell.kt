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
import java.net.HttpURLConnection
import java.net.URL

/**
 * 门铃：仓里写东西时只往一个随机 ntfy topic 发一声「ding」，这里长连那个 topic，
 * 收到就立刻去拉一次。内容一个字都不在公共 topic 里，仍全在私有中转仓。
 *
 * 借鉴 SwarmBridge 1.1.0（GitHub 仓当消息总线 + ntfy 门铃把 3~8 秒降到约 0.9 秒）和
 * Android Phone Bridge（手机主动出站、断线退避重连）。ntfy 不通时 6 秒轮询照旧兜底，
 * 门铃只是加速，绝不成为单点。
 */
object YuanbaoBell {
    private const val REPO = "zjh1934/yuanbao-phone-relay"
    private const val BRANCH = "relay"
    private const val TOPIC_PATH = "brain/ntfy_topic.txt"

    @Volatile private var started = false

    @Synchronized
    fun start(context: Context, onDing: () -> Unit) {
        if (started) return
        started = true
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var backoff = 2_000L
            while (isActive) {
                try {
                    val token = YuanbaoTokenStore(app).token()
                    if (token.isNullOrBlank()) {
                        delay(15_000)
                        continue
                    }
                    val topic = topic(token)
                    if (topic.length < 12) {
                        delay(30_000)
                        continue
                    }
                    YuanbaoDiag.note("门铃已连上 $topic")
                    backoff = 2_000L
                    val c = URL("https://ntfy.sh/$topic/json").openConnection() as HttpURLConnection
                    c.requestMethod = "GET"
                    c.setRequestProperty("Accept", "application/x-ndjson")
                    c.setRequestProperty("User-Agent", "mika-yuanbao-bell")
                    c.connectTimeout = 15_000
                    c.readTimeout = 0 // 长连：交给 TCP 保活，别用短读超时把它掐断
                    c.inputStream.bufferedReader().use { r ->
                        while (isActive && r.readLine() != null) {
                            onDing()
                        }
                    }
                } catch (e: Throwable) {
                    YuanbaoDiag.note("门铃断开 ${e.javaClass.simpleName}，退避重连")
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
            }
        }
    }

    /** topic 从私有仓读，不写死在 APK 里；换 topic 不用重新出包。 */
    private fun topic(token: String): String {
        val url = "https://api.github.com/repos/$REPO/contents/$TOPIC_PATH?ref=$BRANCH"
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "mika-yuanbao-bell")
        c.connectTimeout = 12_000
        c.readTimeout = 20_000
        val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        val encoded = o.optString("content")
        return if (encoded.isEmpty()) ""
        else String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8).trim()
    }
}
