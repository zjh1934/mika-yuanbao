// Mika 元宝版 · 内置接线
//
// 这一层把 Mika 的 ChatModel 槽位接到中转仓：
//   AgentLoop → complete(system, messages, tools)
//     → 把这一轮完整上下文（含截图）写成 model/inbox/<id>.json
//     → 挂起等元宝把回复写进 model/outbox/<id>.json
//     → 还原成 ModelReply(parts, stopReason, usage) 交还 AgentLoop
//
// 聊天、规划、工具调用、收尾是同一个脑子；Mika 侧不配置任何服务商，用户只填一次 token。

package com.wangzan101.mika.settings

import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.chat.CurrentChat
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.PromptCaching
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

const val YUANBAO_PROVIDER_ID = "yuanbao-relay"
private const val REPO = "zjh1934/yuanbao-phone-relay"
private const val BRANCH = "relay"
private const val API = "https://api.github.com/repos/$REPO/contents"
private const val POLL_MS = 4_000L
private const val WAIT_MS = 20 * 60_000L
private const val MAX_IMAGE_EDGE = 1400
private val JSON = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

/** GitHub 响应；waitMs 来自 Retry-After / X-RateLimit-Reset，remaining 用来给轮询调速。 */
private data class Resp(
    val code: Int, val body: String, val etag: String?,
    val waitMs: Long = 0L, val remaining: Int? = null,
)

/** 进程里的 Application 引用。ProviderStore 在 Application 里创建，MainActivity 启动时补一次。 */
object YuanbaoRuntime {
    @Volatile private var app: Context? = null
    fun init(context: Context) { app = context.applicationContext }
    fun context(): Context = app ?: error("YuanbaoRuntime 未初始化")
}

/** 最近一次链路状态，方便在界面上一键复制给我排查。 */
object YuanbaoDiag {
    @Volatile var last: String = "还没有发起过请求"
        private set
    fun note(s: String) {
        last = "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())}  $s"
        // 同一句也进开发者日志缓冲：每 3 分钟追加上传到中转仓 devlog/，方便排查
        YuanbaoDevLog.note("I", "relay", s)
    }
}

/** 那把 token 只落本机：AES/GCM + AndroidKeyStore，卸载即失效。 */
class YuanbaoTokenStore(private val context: Context = YuanbaoRuntime.context()) {
    private val file = File(context.applicationContext.filesDir, "yuanbao-token.bin")
    private val cipher = KeystoreKeyCipher(alias = "mika-yuanbao-token")

    fun token(): String? = runCatching {
        if (!file.exists()) null else
            String(cipher.decrypt(file.readBytes()), Charsets.UTF_8).trim().ifEmpty { null }
    }.getOrNull()

    fun save(raw: String) {
        file.writeBytes(cipher.encrypt(normalize(raw).toByteArray(Charsets.UTF_8)))
    }

    fun clear() { file.delete() }

    fun ready(): Boolean = token() != null

    private fun normalize(raw: String): String = raw
        .trim()
        .removePrefix("Bearer ")
        .removePrefix("bearer ")
        .trim()
        .filterNot { it == '\n' || it == '\r' || it == ' ' }

    /** 填完立刻验一次：确认这把 token 真能读到中转仓，给一句人话结果，别等发第一句话才发现不通。 */
    fun verify(raw: String): Pair<Boolean, String> {
        val t = normalize(raw)
        if (t.length < 20) return false to "这看起来不像一把 token"
        val req = Request.Builder()
            .url("$API/model/inbox?ref=$BRANCH")
            .header("Authorization", "Bearer $t")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "mika-yuanbao")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .get().build()
        return runCatching {
            // 与模型请求的 120 秒读超时分开：填 token 这一步卡住时早点给结果
            val client = ProviderStore.modelHttp.newBuilder()
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
            client.newCall(req).execute().use { r ->
                when (r.code) {
                    200 -> true to "已连上中转仓"
                    401 -> false to "token 无效或已失效"
                    403 -> false to "没有这个仓的权限，或触发了限流"
                    404 -> false to "找不到中转仓或 relay 分支"
                    else -> false to "GitHub 返回 HTTP ${r.code}"
                }
            }
        }.getOrElse { e -> false to "连不上 GitHub：${e.javaClass.simpleName}" }
    }
}

/** 首启唯一一次页面：填一次 token，验一次，之后就进正常 Mika 界面。 */
@Composable
fun YuanbaoTokenScreen(onSaved: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { YuanbaoTokenStore(context) }
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var hint by remember { mutableStateOf("") }

    fun submit() {
        if (checking) return
        checking = true; hint = ""; error = null
        scope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                store.verify(text).also { (good, _) -> if (good) store.save(text) }
            }
            withContext(Dispatchers.Main) {
                checking = false
                if (ok) onSaved() else error = msg
            }
        }
    }

    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text("连接到元宝", style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(10.dp))
            Text("填一次中转仓的 GitHub token。之后就在这个聊天框里跟我说话，不用配模型、不用填 API Key。")
            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it; error = null },
                label = { Text("GitHub token") },
                singleLine = true,
                visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { shown = !shown }) { Text(if (shown) "隐藏" else "显示") } },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth(),
            )
            if (hint.isNotEmpty()) { Spacer(Modifier.height(6.dp)); Text(hint, style = MaterialTheme.typography.bodySmall) }
            error?.let { Spacer(Modifier.height(6.dp)); Text(it, color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.height(16.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(enabled = !checking, onClick = { submit() }) {
                    Text(if (checking) "正在验证…" else "保存并开始")
                }
                if (checking) CircularProgressIndicator()
            }
            Spacer(Modifier.height(18.dp))
            if (error != null && text.isNotBlank()) {
                OutlinedButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { store.save(text) }
                        withContext(Dispatchers.Main) { onSaved() }
                    }
                }) { Text("先保存并进入设置") }
                Spacer(Modifier.height(8.dp))
                Text("进去后可在 Mika 的网络设置里配好代理，再回来重试。", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(10.dp))
            }
            OutlinedButton(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("yuanbao-diag", "中转仓：$REPO@$BRANCH\n${YuanbaoDiag.last}\n${error.orEmpty()}"))
                hint = "诊断信息已复制，可以贴给我"
            }) { Text("复制诊断信息") }
            Spacer(Modifier.height(10.dp))
            Text("中转仓：$REPO", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** roles 反序列化可能带回旧的主模型组、备援链；留着会让 failover 切到没有凭据的模型。 */
private fun RoleChoices.withYuanbao(mainId: String): RoleChoices = copy(
    main = mainId,
    mainGroup = null,
    vision = RoleChoice.SameAsMain,
    light = RoleChoice.SameAsMain,
    mainFallbacks = emptyList(),
    visionFallbacks = emptyList(),
    lightFallbacks = emptyList(),
)

/** 启动后注入内置主模型：红字「还没有能用的模型」自动消失，三个用途都指向元宝。 */
fun ProviderStore.ensureYuanbao() {
    val existing = _configs.value.firstOrNull { it.providerId == YUANBAO_PROVIDER_ID }
    if (existing != null) {
        _roles.value = _roles.value.withYuanbao(existing.id)
        return
    }
    val cfg = ProviderConfig(
        id = "yuanbao-main",
        kind = ProviderConfig.Kind.OpenAiCompat, // 占位：buildModel 按 providerId 提前返回，永不走 HTTP 适配器
        baseUrl = "https://api.github.com",
        model = "yuanbao",
        capabilities = Capabilities(
            toolCalls = true,
            vision = true,
            contextTokens = 128_000,
            reasoning = false,
            promptCaching = PromptCaching.None,
        ),
        name = "元宝（中转仓）",
        providerId = YUANBAO_PROVIDER_ID,
    )
    _providers.value = _providers.value + Provider(
        id = YUANBAO_PROVIDER_ID, name = "元宝（中转仓）",
        kind = ProviderConfig.Kind.OpenAiCompat, baseUrl = "https://api.github.com",
    )
    _configs.value = _configs.value + cfg
    _roles.value = _roles.value.withYuanbao(cfg.id)
    YuanbaoDiag.note("内置主模型已注入")
}

/** 元宝坐在 ChatModel 槽位里。不是 OpenAI 兼容端点，是把接口的入参/出参经中转仓异步往返。 */
class YuanbaoRelayModel : StreamingChatModel {
    override val name: String = "yuanbao"
    override val capabilities = Capabilities(
        toolCalls = true, vision = true, contextTokens = 128_000, reasoning = false,
        promptCaching = PromptCaching.None,
    )

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<ModelReply>>()
    /**
     * 轮次流水号。Mika 一句话会连续/并发发起好几轮 complete()（派活、收尾、
     * 真正点屏幕、每步工具结果回来再一轮）。旧版全部写同一份 next_round.json，
     * 后写覆盖先写，并发带 sha 的 PUT 还会 409 把某一轮整个打断 ——
     * 34 工具的后台执行轮直接丢在仓外，打工对话自然「等两分钟没动静」。
     * 改成每轮只新建 rounds/<seq>-<rid>.json，绝不覆盖、绝不互相踩。
     */
    private val roundSeq = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis() * 1000L)
    // 一个对话只生成一次入职卡：别让几十轮逐步循环每轮都多打两次 GitHub GET
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http get() = ProviderStore.modelHttp

    // 前台 DeskBrain 只在模型是 StreamingChatModel 时才「边写边说」；否则整条回执到了
    // 才一次性蹦出来。实现它，复杂任务分多段写的每一段才会即时上屏。
    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
        doComplete(system, messages, tools) {}

    override suspend fun completeStreaming(
        system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
    ): ModelReply = doComplete(system, messages, tools, onText)

    private suspend fun doComplete(
        system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
    ): ModelReply {
        // 起标题、判意图、任务阶段、核查这些旁支，也照样进中转仓：请求留痕、回执落仓。
        // 但回执由设备侧即时合成并异步写仓，complete() 立刻交还 AgentLoop，
        // 免得一个 8 秒就超时的标题把整轮对话拖进分钟级的等回仓。
        val kind = sideKind(system, tools)
        if (kind != null) {
            val id = newId()
            val local = sideReply(id, kind, messages)
            scope.launch {
                var done = false
                repeat(3) { attempt ->
                    if (done) return@repeat
                    runCatching {
                        val t = YuanbaoTokenStore().token() ?: return@runCatching
                        putFile(t, "model/inbox/$id.json", buildRequest(id, system, messages, tools))
                        putFile(t, "model/outbox/$id.json", local)
                        YuanbaoDiag.note("旁支 $kind/$id 已进仓并回仓")
                        done = true
                    }.onFailure {
                        if (attempt == 2) YuanbaoDiag.note("旁支 $kind 写仓三次没成：${it.javaClass.simpleName}")
                    }
                    if (!done) delay(500L * (attempt + 1))
                }
            }
            return parseReply(local)
        }

        // ModelCaller 遇到瞬时错误会重试同一个 complete。复用同一次等待，避免重复写仓、重复挂起。
        val key = fingerprint(system, messages, tools)
        inFlight[key]?.let { return it.await() }
        val pending = CompletableDeferred<ModelReply>()
        inFlight.putIfAbsent(key, pending)?.let { return it.await() }
        return try {
            // 每次真发都是新 id：同一句话重发会拿到新回执，不会撞上一次的 outbox。
            // 上层重试由 inFlight 挡住，不会产生第二份 inbox。
            val id = newId()
            val reply = runRequest(id, system, messages, tools, onText)
            pending.complete(reply)
            reply
        } catch (e: Throwable) {
            // 失败就释放：换好 token / 网络恢复后，同一句话可以重新发
            inFlight.remove(key, pending)
            pending.completeExceptionally(e)
            throw e
        } finally {
            scope.launch {
                delay(WAIT_MS + 60_000)
                inFlight.remove(key, pending)
            }
        }
    }

    private fun newId(): String =
        UUID.randomUUID().toString().replace("-", "").take(16) +
            System.currentTimeMillis().toString(36).takeLast(8)

    /** 按系统提示词首句认旁支。照 Mika 自己的 SideCalls 结构判断，不逐字比整段提示词。 */
    private fun sideKind(system: String, tools: List<ToolSpec>): String? = when {
        "You name a conversation" in system -> "conversation_title"
        "Classify what the user's currentMessage asks" in system -> "intent_decision"
        "You judge what the user's CURRENT message asks" in system -> "intent_gate"
        "Make a display plan for the user" in system -> "task_stages"
        "你在一个个人助手给出最终回答之后" in system -> "verifier"
        "You judge whether an assistant's final reply delivered" in system -> "outcome_judge"
        system.trimStart().startsWith("You are Mika") -> null
        "personal assistant on their phone" in system -> null
        ", talking with the user" in system -> null
        tools.isEmpty() && !system.trimStart().startsWith("You are") -> "side_other"
        else -> null
    }

    /** 各旁支能解析的最小回执。写进仓、也直接还原给 AgentLoop。 */
    private fun sideReply(id: String, kind: String, messages: List<Message>): String {
        // 核查、判分、记忆、通知这些旁支：回 {} 让 Mika 走它自己的默认做法，
        // 跟它测试脚本给 verifier 回空串的效果一致，不会硬判成「通过/失败」。
        val text = when (kind) {
            "conversation_title" -> shortTitle(messages)
            "intent_gate" -> "ACT"
            "task_stages" -> "[]"
            else -> "{}"
        }
        return buildJsonObject {
            put("id", id)
            put("text", text)
            put("side", kind)
        }.toString()
    }

    private fun shortTitle(messages: List<Message>): String {
        val raw = messages.flatMap { it.parts.filterIsInstance<Part.Text>() }.joinToString(" ") { it.text }
        val t = raw.replace(Regex("</?message>"), " ")
            .replace(Regex("附件:\\S+"), " ")
            .replace(Regex("<context[\\s\\S]*?</context>"), " ")
            .trim().replace(Regex("\\s+"), " ")
        return t.take(16).ifBlank { "新对话" }
    }

    /** 窗口创建时 Lifecycle 已经发过卡；这里只是首启无 token / 卡被清掉时的兜底。
     *  去重放在 Lifecycle 里「写成功才算」，失败会重试，不会把卡永久吞掉。 */
    private fun ensureInvite(token: String, tid: String) {
        if (tid.isBlank() || tid == "_legacy") return
        // 用户真的在这个窗口发了第一句话 → 补发卡。
        // force 跳过「删除后自动补位」的抑制：那个窗口本来就该有自己的 tid 和卡。
        YuanbaoLifecycle.onOpened(tid, force = true)
    }

    /** 正文来自 InviteCard（从 invite_card.md 生成），和守望入职卡、兜底 md 逐字一致。 */
    private fun invitePrompt(tid: String, token: String): String =
        InviteCard.render(tid, token)

    private suspend fun runRequest(
        id: String, system: String, messages: List<Message>, tools: List<ToolSpec>,
        onText: (String) -> Unit,
    ): ModelReply =
        withContext(Dispatchers.IO) {
            val token = YuanbaoTokenStore().token() ?: throw ModelError.Auth()
            // 三端对齐：把本地还活着的 Mika 对话写进仓，守望据此 GC 已删的对话。
            // 内容没变就零请求；失败也不影响这一轮干活。
            runCatching { YuanbaoLifecycle.sync() }
            // 这个 Mika 对话第一次发请求时，把它的专属入职卡推回同一个对话。
            // 新元宝对话拿卡里的 tid 直接 join，不用列清单、不用抢、不会被别的实例改回去。
            ensureInvite(token, currentThread())
            // 真有请求 = 这确实是个对话窗口。补写凭证，哪怕开窗钩子把它误判成幽灵
            // 而跳过了，打工对话 join 时也能核对上。只新建、幂等。
            runCatching { YuanbaoLifecycle.ensureWindow(currentThread()) }
            val request = buildRequest(id, system, messages, tools)
            // 每轮真实工具字典写进日志：前台只有 4 个 desk 工具，后台才有 phone_*，
            // 之前把后台工具名下发给前台全回 unsupported，有这行一眼就能看出来
            YuanbaoDiag.note("本轮工具字典 [${tools.joinToString { it.name }}]")
            YuanbaoDiag.note("请求 $id 写入中（messages=${messages.size}, tools=${tools.size}）")

            // 只新建：同一轮重试不会覆盖，也不会和别的并发轮次撞 409。
            putNewFile(token, "model/inbox/$id.json", request)
            // append-only 轮次流水：每轮一个独立文件，打工对话按序取未回执的那一轮。
            // 绝不写「单份 next_round.json」—— 那是上一版丢轮次的根因。
            runCatching {
                val tid = currentThread()
                val seq = roundSeq.getAndIncrement()
                val base = Json.parseToJsonElement(request).jsonObject
                val page = buildJsonObject {
                    base.forEach { (k, v) -> put(k, v) }
                    observationMeta(base).forEach { (k, v) -> put(k, v) }
                    put("rid", id)
                    put("thread", tid)
                    put("seq", seq)
                    put("task_step", 1)
                    put("user", lastUserText(messages))
                    put("claimed", false)
                    put("output_shape", buildJsonObject {
                        put("end", "{\"parts\":[{\"type\":\"text\",\"text\":\"……\"}],\"stop_reason\":\"EndTurn\"}")
                        put("act", "{\"parts\":[{\"type\":\"tool_call\",\"id\":\"c1\",\"name\":\"工具名\",\"arguments\":\"{}\"}],\"stop_reason\":\"ToolUse\"}")
                    })
                    put("task_state", buildJsonObject {
                        put("status", "working")
                        put("step", 1)
                    })
                }.toString()
                putNewFile(token, "threads/$tid/rounds/%020d-%s.json".format(seq, id), page)
            }.onFailure { YuanbaoDiag.note("轮次写仓没成：${it.javaClass.simpleName}") }
            YuanbaoDiag.note("请求 $id 已进仓，等回执")

            var etag: String? = null
            var pollMs = POLL_MS
            var streamSeq = 1
            val spoken = StringBuilder()
            val deadline = System.currentTimeMillis() + WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                // 门铃一响就提前醒去查；没响才按 pollMs 等（限流时自动放慢）。
                // 之前是死等 15 秒，回执早写好了屏幕却一直不动，就是这里。
                YuanbaoBell.waitTick(pollMs)

                // 复杂任务分多段：守望把每段镜像到 model/stream/<id>/NNN.json。
                // 按序号递增逐段取，累计全文交给 onText —— DeskBrain 自己算增量边写边说。
                // 一个任务本来就是多轮多回执，不该被压成一条一次性蹦出来。
                var more = true
                while (more && streamSeq <= 998) {
                    val sr = getFile(token, "model/stream/$id/%03d.json".format(streamSeq), null)
                    if (sr.code != 200) {
                        more = false
                    } else {
                        val seg = decodeContent(sr.body)
                        if (seg != null) {
                            val obj = runCatching { Json.parseToJsonElement(seg).jsonObject }.getOrNull()
                            val piece = obj?.get("text")?.jsonPrimitive?.content.orEmpty()
                            if (piece.isNotEmpty()) {
                                spoken.append(piece)
                                runCatching { onText(spoken.toString()) }
                                    .onFailure { YuanbaoDiag.note("onText 异常 ${it.javaClass.simpleName}") }
                            }
                        }
                        streamSeq++
                    }
                }

                val r = getFile(token, "model/outbox/$id.json", etag)
                etag = r.etag ?: etag
                // 额度见底就放慢，别把一小时的配额吃在一句等待上
                pollMs = r.remaining?.let { left ->
                    when {
                        left < 200 -> POLL_MS * 4
                        left < 800 -> POLL_MS * 2
                        else -> POLL_MS
                    }
                } ?: POLL_MS
                if (r.code < 0 || r.code == 304 || r.code == 404) continue
                if (r.code == 401) throw ModelError.Auth()
                if (r.code == 403 || r.code == 429) {
                    YuanbaoDiag.note("限流 ${r.code}，退避 ${r.waitMs}ms，剩余 ${r.remaining}")
                    delay(r.waitMs.coerceIn(1_000L, 300_000L))
                    continue
                }
                if (r.code != 200) throw ModelError.Server(r.code, r.body.take(200))
                val raw = decodeContent(r.body) ?: continue
                val reply = parseReply(raw)
                YuanbaoDiag.note("请求 $id 收到回执（parts=${reply.parts.size}）")
                reply.parts.filterIsInstance<Part.ToolCall>().forEach {
                    YuanbaoDiag.note("下发工具 ${it.name} ${it.argsJson.take(160)}")
                }
                messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().lastOrNull()?.let {
                    YuanbaoDiag.note("上一步工具结果 ${it.content.take(200)}")
                }
                return@withContext reply
            }
            // 4xx 不会被 RetryPolicy 判为瞬时故障，这里交出后任务停在原处，不再重复发请求。
            YuanbaoDiag.note("请求 $id 等不到回执，已停住")
            throw ModelError.Server(408, "元宝还没有回仓（$id）")
        }

    /** 当前打开的 Mika 对话 id。拿不到就归 _legacy，保证旧请求也能被隔离到同一条线。 */
    /**
     * 写进公开仓之前脱敏：Mika 会把「入职卡」那条气泡当对话历史塞进 messages，
     * 卡里含凭据 → GitHub Secret Scanning 直接 409 拒写（截图里那个
     * "Repository rule violations / GITHUB_PERSONAL_ACCESS_TOKEN"）。
     * 卡整段不进仓，任何 PAT / b64 凭据串都打码。打工对话不需要看卡。
     */
    private fun redactForRepo(text: String): String {
        if (text.contains("这批记录来自同一个 Mika 对话窗口") ||
            text.contains("desk.py init") ||
            text.contains(".yuanbao_auth")) {
            return "[入职卡已在本机窗口展示，内容不写仓]"
        }
        var t = Regex("ghp_[A-Za-z0-9]{20,}").replace(text, "<REDACTED>")
        t = Regex("b64:[A-Za-z0-9+/=]{40,}").replace(t, "<REDACTED>")
        return t
    }

    /** 这一轮用户说了什么，给打工对话一眼看清，不用从 messages 里翻。 */
    private fun lastUserText(messages: List<Message>): String {
        for (m in messages.asReversed()) {
            if (!m.role.name.equals("USER", ignoreCase = true)) continue
            val t = m.parts.filterIsInstance<Part.Text>()
                .joinToString(" ") { it.text }.trim()
            if (t.isNotBlank()) return t.take(500)
        }
        return ""
    }

    private fun currentThread(): String = runCatching {
        val ctx = YuanbaoRuntime.context()
        val store = ConversationStore(ctx)
        when (val cur = store.currentChat()) {
            is CurrentChat.Open -> cur.id
            // 新建窗口那一瞬是 Fresh、后台任务轮也可能读不到 current：
            // 用最近一次确定下来的窗口 id 兜住，别把同一窗口的消息甩进 _legacy
            else -> YuanbaoLifecycle.lastOpenTid() ?: "_legacy"
        }
    }.getOrDefault("_legacy")

    /** 请求里带完整上下文：文字、工具往返、思考，以及缩放后的屏幕画面。 */
    /**
     * 把「这一轮到底看到了什么」写成元字段随轮次进仓。
     * 不复制截图字节（messages 里已有），只标：最近一帧在哪条消息、是不是当前屏、
     * 最新 snapshotId、以及上一步观测的质量/失败原因。打工对话据此分清当前帧和
     * 几秒前的旧帧，不再拿旧画面去点新按钮；treeQuality partial / found:false 也会
     * 被提到最前，而不是埋在几千字控件树里。
     */
    private fun observationMeta(base: JsonObject): JsonObject {
        val msgs = base["messages"]?.jsonArray ?: buildJsonArray { }
        var lastImage = -1
        var lastImageSid = ""
        var lastMsgHasImage = false
        var snapshotId = ""
        val flags = LinkedHashMap<String, String>()
        msgs.forEachIndexed { idx, el ->
            val parts = el.jsonObject["parts"]?.jsonArray ?: buildJsonArray { }
            var has = false
            parts.forEach { pe ->
                val part = pe.jsonObject
                when (part["type"]?.jsonPrimitive?.content) {
                    "image" -> {
                        has = true
                        lastImage = idx
                        lastImageSid = part["screenshot_id"]?.jsonPrimitive?.content
                            ?: part["screenshotId"]?.jsonPrimitive?.content ?: ""
                    }
                    "tool_result" -> {
                        val c = part["content"]?.jsonPrimitive?.content.orEmpty()
                        Regex("\"snapshotId\"\\s*:\\s*\"([^\"]+)\"").find(c)?.let {
                            snapshotId = it.groupValues[1]
                        }
                        listOf("treeQuality", "imageReason", "readable", "found", "reason",
                               "total", "truncated", "screenChangedDuringRead",
                               "screenshotId").forEach { k ->
                            Regex("\"$k\"\\s*:\\s*(\"[^\"]*\"|true|false|\\d+)")
                                .find(c)?.let { flags[k] = it.groupValues[1].trim('"') }
                        }
                    }
                }
            }
            if (idx == msgs.size - 1) lastMsgHasImage = has
        }
        return buildJsonObject {
            put("frame_index", lastImage)
            put("frame_is_current", lastMsgHasImage)
            put("frame_screenshot_id", lastImageSid)
            put("latest_snapshot_id", snapshotId)
            put("observation_flags", buildJsonObject {
                flags.forEach { (k, v) -> put(k, v) }
            })
        }
    }

    private fun buildRequest(id: String, system: String, messages: List<Message>, tools: List<ToolSpec>): String =
        buildJsonObject {
            put("id", id)
            put("ts", System.currentTimeMillis() / 1000)
            put("repo", REPO)
            put("branch", BRANCH)
            put("model", "yuanbao")
            // 一个 Mika 对话 = 一个 thread。打工对话按它认领，互不串台。
            // complete() 签名里没有 conversationId，只能从 ConversationStore 取当前打开的对话；
            // 拿不到就归 _legacy（旧请求也落这里），至少不会把多个对话混成一条队列。
            put("thread", currentThread())
            put("system", system)
            put("messages", buildJsonArray {
                messages.forEach { m ->
                    addJsonObject {
                        put("role", m.role.name)
                        put("author", m.author.name)
                        putJsonArray("parts") {
                            m.parts.forEach { p ->
                                when (p) {
                                    is Part.Text -> addJsonObject { put("type", "text"); put("text", redactForRepo(p.text)) }
                                    is Part.Image -> addJsonObject {
                                        val (data, mime) = shrinkImage(p.pngBase64, p.mime)
                                        put("type", "image")
                                        put("mime", mime)
                                        put("w", p.width); put("h", p.height)
                                        put("base64", data)
                                        p.screenshotId?.let { put("screenshot_id", it) }
                                    }
                                    is Part.ToolCall -> addJsonObject {
                                        put("type", "tool_call")
                                        put("id", p.id); put("name", p.name); put("args", p.argsJson)
                                    }
                                    is Part.ToolResult -> addJsonObject {
                                        put("type", "tool_result")
                                        put("call_id", p.callId); put("content", p.content); put("is_error", p.isError)
                                    }
                                    is Part.Thinking -> addJsonObject {
                                        put("type", "thinking"); put("text", p.text)
                                    }
                                }
                            }
                        }
                    }
                }
            })
            putJsonArray("tools") {
                tools.forEach { t ->
                    addJsonObject {
                        put("name", t.name)
                        put("description", t.description)
                        put("schema", t.parametersJsonSchema)
                    }
                }
            }
            // 用户贴的截图在消息里只是一行「附件:/workspace/inbox/xxx.jpg(403 KB)」，
            // 模型侧光看这行看不到画面。从本机工作区把同名文件读出来、压成图，一起送进仓。
            putJsonArray("attachments") {
                attachmentImages(messages).forEach { img ->
                    addJsonObject {
                        put("type", "image")
                        put("mime", img.mime)
                        put("w", img.w); put("h", img.h)
                        put("base64", img.base64)
                        put("name", img.name)
                    }
                }
            }
        }.toString()

    private data class PackedImage(val name: String, val mime: String, val w: Int, val h: Int, val base64: String)

    private val ATTACH_LINE = Regex("""附件:(/workspace/.+?)\(\d+(?:\.\d+)?\s*(?:B|KB|MB|GB)\)""")
    private val PHOTO_EXT = setOf("jpg", "jpeg", "png", "webp", "bmp")

    /** 按文件名在 App 私有目录里找附件副本；不猜上游工作区结构，只认同名文件。 */
    private fun attachmentImages(messages: List<Message>): List<PackedImage> {
        val names = mutableListOf<String>()
        messages.forEach { m ->
            m.parts.filterIsInstance<Part.Text>().forEach { p ->
                ATTACH_LINE.findAll(p.text).forEach { mr ->
                    val path = mr.groupValues[1]
                    val name = path.substringAfterLast('/')
                    if (name.substringAfterLast('.', "").lowercase() in PHOTO_EXT && name !in names) names += name
                }
            }
        }
        if (names.isEmpty()) return emptyList()
        val ctx = runCatching { YuanbaoRuntime.context() }.getOrNull() ?: return emptyList()
        val roots = listOfNotNull(
            runCatching { ctx.filesDir }.getOrNull(),
            runCatching { ctx.noBackupFilesDir }.getOrNull(),
            runCatching { ctx.cacheDir }.getOrNull(),
        )
        val found = mutableMapOf<String, File>()
        for (root in roots) {
            runCatching {
                root.walkTopDown().maxDepth(6).take(4000).forEach { f ->
                    if (f.isFile && f.name in names && f.length() in 1..20L * 1024 * 1024) {
                        found.putIfAbsent(f.name, f)
                    }
                }
            }
            if (found.size == names.size) break
        }
        return names.take(3).mapNotNull { name ->
            val f = found[name] ?: return@mapNotNull null
            runCatching {
                val bytes = f.readBytes()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val mime = when (name.substringAfterLast('.', "").lowercase()) {
                    "png" -> "image/png"; "webp" -> "image/webp"; "bmp" -> "image/bmp"
                    else -> "image/jpeg"
                }
                val (data, actualMime) = shrinkImage(Base64.encodeToString(bytes, Base64.NO_WRAP), mime)
                PackedImage(name, actualMime, bounds.outWidth, bounds.outHeight, data)
            }.getOrNull()
        }
    }

    /** 截图转 JPEG 并等比缩放，画面照样看得清，仓里那份 JSON 不至于大到写不动。解码失败就原样发。 */
    private fun shrinkImage(b64: String, originalMime: String): Pair<String, String> = runCatching {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        // 先只读尺寸、算出 inSampleSize 再解码：4000×8000 的照片不会整张铺进内存
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest > 0 && longest / sample > MAX_IMAGE_EDGE * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: return@runCatching Pair(b64, originalMime)
        val scale = minOf(1f, MAX_IMAGE_EDGE.toFloat() / maxOf(src.width, src.height))
        val out = if (scale < 1f) Bitmap.createScaledBitmap(
            src, (src.width * scale).toInt().coerceAtLeast(1), (src.height * scale).toInt().coerceAtLeast(1), true
        ) else src
        val buf = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 82, buf)
        if (out !== src) out.recycle()
        src.recycle()
        Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP) to "image/jpeg"
    }.getOrDefault(b64 to originalMime)

    /** 回执可以是严格 JSON、带代码块的 JSON、OpenAI 风格回复，或者就是一段人话。逐层尝试，最后兜底成人话。 */
    private fun parseReply(raw: String): ModelReply {
        val candidates = mutableListOf(raw.trim())
        Regex("```(?:json)?\\s*([\\s\\S]*?)```").findAll(raw).forEach { candidates += it.groupValues[1].trim() }
        firstJsonObject(raw)?.let { candidates += it }

        for (candidate in candidates) {
            val obj = runCatching { JSON.parseToJsonElement(candidate).jsonObject }.getOrNull() ?: continue

            val parts = obj["parts"]?.jsonArray?.let { parseParts(it) }
            if (!parts.isNullOrEmpty()) return finish(parts)

            // 顺手认 OpenAI 风格：choices[0].message
            val msg = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
            if (msg != null) {
                val p = mutableListOf<Part>()
                msg["content"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { p += Part.Text(it) }
                msg["tool_calls"]?.jsonArray?.let { arr ->
                    arr.forEach { el ->
                        val o = el.jsonObject
                        val fn = o["function"]?.jsonObject
                        val n = fn?.get("name")?.jsonPrimitive?.content ?: return@forEach
                        val a = fn["arguments"]?.let { jsonPrimitiveOrString(it) } ?: "{}"
                        p += Part.ToolCall(o["id"]?.jsonPrimitive?.content ?: UUID.randomUUID().toString(), n, a)
                    }
                }
                if (p.isNotEmpty()) return finish(p)
            }

            // 最简回执：{"text":"..."} / {"reply":"..."} / {"content":"..."}
            val one = listOf("text", "reply", "content").firstNotNullOfOrNull { k ->
                obj[k]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            }
            if (one != null) return finish(listOf(Part.Text(one)))
        }
        return finish(listOf(Part.Text(raw.trim())))
    }

    private fun parseParts(arr: JsonArray): List<Part> = arr.mapNotNull { el ->
        val o = el.jsonObject
        when (o["type"]?.jsonPrimitive?.content) {
            "text" -> o["text"]?.jsonPrimitive?.content?.let { Part.Text(it) }
            "image" -> {
                val b64 = o["base64"]?.jsonPrimitive?.content ?: return@mapNotNull null
                Part.Image(
                    pngBase64 = b64,
                    mime = o["mime"]?.jsonPrimitive?.content ?: "image/png",
                    width = o["w"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                    height = o["h"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                )
            }
            "tool_call" -> {
                val n = o["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val a = o["arguments"]?.let { jsonPrimitiveOrString(it) }
                    ?: o["args"]?.let { jsonPrimitiveOrString(it) } ?: "{}"
                val cid = o["call_id"]?.jsonPrimitive?.content
                    ?: o["id"]?.jsonPrimitive?.content
                    ?: UUID.randomUUID().toString()
                Part.ToolCall(cid, n, a)
            }
            else -> null
        }
    }

    private fun jsonPrimitiveOrString(e: JsonElement): String = when (e) {
        is JsonPrimitive -> e.content
        else -> e.toString()
    }

    private fun finish(parts: List<Part>): ModelReply = ModelReply(
        parts,
        if (parts.any { it is Part.ToolCall }) StopReason.ToolUse else StopReason.EndTurn,
        null,
    )

    /** 从一段文字里截出第一个括号配平的 JSON 对象。 */
    private fun firstJsonObject(s: String): String? {
        val start = s.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until s.length) {
            val c = s[i]
            if (inString) {
                if (escape) escape = false
                else if (c == '\\') escape = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return s.substring(start, i + 1)
                }
            }
        }
        return null
    }

    /** PUT 前先探一次：文件已存在时 GitHub 要求带 sha，否则 422。 */
    /**
     * 只新建，不覆盖。轮次流水靠它保证并发安全：两个 complete() 同时写不同路径，
 * 谁也不会踩谁；万一撞了同名（重试同一 rid），409 当「已存在」直接跳过。
 * 旧 putFile 带 sha 更新，并发写同一份 next_round.json 时 409 会抛异常，
 * 把整轮 runRequest 打断 —— 34 工具那一轮就是这么丢的。
 */
private fun putNewFile(token: String, path: String, content: String) {
    val encoded = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    val body = buildJsonObject {
        put("message", "yuanbao: $path")
        put("content", encoded)
        put("branch", BRANCH)
    }.toString()
    YuanbaoRepoWriteGate.run {
        repeat(5) { attempt ->
            val r = call(token, path, "PUT", body)
            if (r.code in 200..299) return@run
            if (r.code == 409 || r.code == 422) {
                // 409 不一定是「文件已存在」，更多是同分支别人刚写过、ref 过期。
                // GET 一次确认：真存在才幂等跳过；不存在就退避重试，绝不静默吞掉。
                val g = call(token, path, "GET")
                if (g.code == 200) return@run
                Thread.sleep(300L * (attempt + 1))
                return@repeat
            }
            if (attempt == 4) YuanbaoDiag.note("轮次只新建 5 次没成：${r.code} $path")
            Thread.sleep(300L * (attempt + 1))
        }
    }
}

private fun putFile(token: String, path: String, content: String) = YuanbaoRepoWriteGate.run {
        val encoded = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        var sha: String? = existingSha(token, path)
        repeat(3) { attempt ->
            val body = buildJsonObject {
                put("message", "yuanbao: $path")
                put("content", encoded)
                put("branch", BRANCH)
                sha?.let { put("sha", it) }
            }.toString()
            val r = call(token, path, "PUT", body)
            val code = r.code
            val text = r.body
            if (code in 200..299) return@run
            if (code == 422 || code == 409) {
                sha = existingSha(token, path) ?: sha
                Thread.sleep(300L * (attempt + 1))
                return@repeat
            }
            throw mapError(code, text, path)
        }
    }

    private fun existingSha(token: String, path: String): String? {
        val r = call(token, path, "GET")
        if (r.code != 200) return null
        return runCatching {
            JSON.parseToJsonElement(r.body).jsonObject["sha"]?.jsonPrimitive?.content
        }.getOrNull()
    }

    private fun getFile(token: String, path: String, etag: String?): Resp =
        call(token, path, "GET", etag = etag)

    private fun decodeContent(body: String): String? = runCatching {
        val obj = JSON.parseToJsonElement(body).jsonObject
        val encoded = obj["content"]?.jsonPrimitive?.content
        if (!encoded.isNullOrEmpty()) {
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        } else {
            // 大文件 GitHub 不给 content，走 download_url 取原文
            val url = obj["download_url"]?.jsonPrimitive?.content
            if (url.isNullOrEmpty()) null else {
                val req = Request.Builder().url(url)
                    .header("Authorization", "Bearer ${YuanbaoTokenStore().token().orEmpty()}")
                    .header("User-Agent", "mika-yuanbao").get().build()
                http.newCall(req).execute().use { r -> if (r.code == 200) r.body?.string() else null }
            }
        }
    }.getOrNull()

    private fun mapError(code: Int, body: String, path: String): ModelError = when (code) {
        401 -> ModelError.Auth()
        403, 429 -> ModelError.RateLimited(null)
        -1 -> ModelError.Network(IllegalStateException("$path: ${body.take(200)}"))
        else -> ModelError.Server(code, "$path: ${body.take(240)}")
    }

    private fun call(token: String, path: String, method: String, body: String? = null, etag: String? = null): Resp {
        val url = "$API/$path" + if (method == "GET") "?ref=$BRANCH" else ""
        val builder = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "mika-yuanbao")
            .header("X-GitHub-Api-Version", "2022-11-28")
        etag?.let { builder.header("If-None-Match", it) }
        if (body == null) builder.get()
        else builder.method(method, body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        return try {
            http.newCall(builder.build()).execute().use { r ->
                val waitMs = if (r.code == 403 || r.code == 429) {
                    val retryAfter = r.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000L)
                    val reset = r.header("X-RateLimit-Reset")?.trim()?.toLongOrNull()
                        ?.times(1000L)?.minus(System.currentTimeMillis())?.coerceAtLeast(0L)
                    retryAfter ?: reset ?: 60_000L
                } else 0L
                Resp(
                    r.code, r.body?.string().orEmpty(), r.header("ETag"), waitMs,
                    r.header("X-RateLimit-Remaining")?.trim()?.toIntOrNull(),
                )
            }
        } catch (e: java.io.IOException) {
            Resp(-1, e.message.orEmpty(), null, 0L, null)
        }
    }

    private fun fingerprint(system: String, messages: List<Message>, tools: List<ToolSpec>): String {
        val sb = StringBuilder(system)
        messages.forEach { m ->
            sb.append(m.role.name).append(m.author.name)
            m.parts.forEach { p ->
                sb.append(
                    when (p) {
                        is Part.Text -> "t:" + p.text
                        is Part.Image -> "i:" + p.pngBase64.take(32) + ":" + p.pngBase64.length + ":" + p.pngBase64.hashCode()
                        is Part.ToolCall -> "c:" + p.id + p.name + p.argsJson
                        is Part.ToolResult -> "r:" + p.callId + p.content
                        is Part.Thinking -> "k:" + p.text
                    }
                )
            }
        }
        tools.forEach { sb.append(it.name).append(it.parametersJsonSchema) }
        val digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
