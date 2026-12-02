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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 门铃：我写仓时顺手把**私有中转仓**里的 bell/tick.txt 加一，这里每 2 秒带
 * If-None-Match 问一次；没变回 304（空体、极轻），变了立刻拉一次 push/。
 * 内容一个字都不在信号文件里，仍全在私有中转仓。
 *
 * 信号曾放在公开软件仓 main 上，每次写仓都生成一个 tick commit，把代码推送
 * 连续顶回；已挪回私有仓（那边全走 API 直写、不做 git push）。公开仓旧文件
 * 保留但不再更新，旧版本门铃只是静默退化成轮询，不会报错。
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
    private const val SIGNAL_REPO = "zjh1934/yuanbao-phone-relay"
    private const val SIGNAL_BRANCH = "relay"
    private const val SIGNAL_PATH = "bell/tick.txt"
    // 条件请求 304 不计 core，但 2 秒一次仍把请求量顶到 1800/h；
    // 回执本身分钟级，10 秒足够，常态降到 360/h。
    private const val POLL_MS = 10_000L

    @Volatile private var started = false

    /** 每响一次 +1。等回执的循环拿它当「可以提前醒」的信号，比死等 15 秒快得多。 */
    @Volatile private var tickSeq = 0L
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Synchronized
    fun start(context: Context, onDing: () -> Unit) {
        listeners.add(onDing)
        if (started) return
        started = true
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var etag: String? = null
            var first = true
            var backoff = POLL_MS
            while (isActive) {
                try {
                    val token = YuanbaoTokenStore(app).token()
                    if (token.isNullOrBlank()) {
                        delay(15_000)
                        continue
                    }
                    val c = URL(
                        "https://api.github.com/repos/$SIGNAL_REPO/contents/$SIGNAL_PATH?ref=$SIGNAL_BRANCH"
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
                            fire()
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

    /** 一声「叮」：序号 +1，并叫醒所有订阅者（push 拉取、等回执的循环）。 */
    fun fire() {
        tickSeq++
        listeners.forEach { cb ->
            try {
                cb()
            } catch (e: Throwable) {
                YuanbaoDiag.note("门铃回调异常 ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * 可被门铃打断的等待：没响就最多等 [ms]，响了立刻返回让调用方去查仓。
     * 分段小睡而不是一整段 delay —— 这是「写好了屏幕却不动」那 15 秒的修法。
     */
    suspend fun waitTick(ms: Long) {
        val start = System.currentTimeMillis()
        val seen = tickSeq
        while (System.currentTimeMillis() - start < ms && tickSeq == seen) {
            delay(200L)
        }
    }
}
