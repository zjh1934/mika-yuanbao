package com.wangzan101.mika.settings

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/**
 * 门铃：我写中转仓时顺手把公开软件仓里的 bell/tick.txt 加一，这里每 2 秒带
 * If-None-Match 问一次；没变回 304（空体、极轻），变了立刻拉一次 push/。
 * 内容一个字都不在信号文件里，仍全在私有中转仓。
 *
 * 为什么不是 ntfy：原本照 SwarmBridge 1.1.0 的思路接了 ntfy 门铃，实测 2026 年
 * ntfy.sh 公共实例对匿名发布返回 403 policy_default_denied（换 topic、POST/PUT 都一样），
 * 文档首页仍写「无需注册」，但策略已默认拒绝。raw.githubusercontent.com 又有
 * max-age=300 的 CDN 缓存，带唯一参数破不掉，更新后五分钟内读到的还是旧值。
 * 最后落到 GitHub Contents API 的条件请求：不带 CDN、304 空体、不依赖任何第三方、
 * token 还是原来那一把。实测 ETag 变了立刻能拿到新值。
 *
 * 借鉴 Android Phone Bridge 的「主动出站 + 断线退避重连」。门铃只是加速，
 * 失败时 YuanbaoPush 的 6 秒轮询照旧兜底，绝不成为单点。
 */
object YuanbaoBell {
    private const val SIGNAL_REPO = "zjh1934/mika-yuanbao"   // 公开仓，只放一声信号
    private const val SIGNAL_PATH = "bell/tick.txt"
    private const val POLL_MS = 2_000L

    @Volatile private var started = false

    @Synchronized
    fun start(context: Context, onDing: () -> Unit) {
        if (started) return
        started = true
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var etag: String? = null
            var first = true
            var backoff = 2_000L
            while (isActive) {
                try {
                    val token = YuanbaoTokenStore(app).token()
                    if (token.isNullOrBlank()) {
                        delay(15_000)
                        continue
                    }
                    val c = URL(
                        "https://api.github.com/repos/$SIGNAL_REPO/contents/$SIGNAL_PATH?ref=main"
                    ).openConnection() as HttpURLConnection
                    c.requestMethod = "GET"
                    c.setRequestProperty("Authorization", "Bearer $token")
                    c.setRequestProperty("Accept", "application/vnd.github+json")
                    c.setRequestProperty("User-Agent", "mika-yuanbao-bell")
                    if (etag != null) c.setRequestProperty("If-None-Match", etag)
                    c.connectTimeout = 12_000
                    c.readTimeout = 20_000
                    val code = c.responseCode
                    val next = c.getHeaderField("ETag")
                    c.disconnect()
                    backoff = 2_000L
                    when {
                        code == 304 -> Unit                     // 没新消息，最轻
                        code == 200 && first -> {              // 首轮只记基线，别把历史当新消息
                            etag = next
                            first = false
                            YuanbaoDiag.note("门铃已接上（GitHub 条件请求）")
                        }
                        code == 200 -> {
                            etag = next
                            YuanbaoDiag.note("门铃响了一声，立刻拉仓")
                            onDing()
                        }
                        code == 401 || code == 403 -> {
                            YuanbaoDiag.note("门铃鉴权失败 $code，退回轮询")
                            delay(60_000)
                        }
                        else -> Unit
                    }
                } catch (e: Throwable) {
                    YuanbaoDiag.note("门铃断开 ${e.javaClass.simpleName}，退避重连")
                    backoff = (backoff * 2).coerceAtMost(60_000L)
                }
                delay(if (backoff > POLL_MS) backoff else POLL_MS)
            }
        }
    }
}
