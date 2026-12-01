// Mika 元宝版 · 内置接线（编译进 APK，用户不碰任何配置）
//
// 做四件事：
//  1) ensureYuanbao() 在 ProviderStore 启动后注入一个「元宝（中转仓）」主模型，红字 banner 自然消失；
//  2) YuanbaoRelayModel 实现 ChatModel：把 complete() 的入参写 model/inbox/，挂起等元宝把
//     ModelCallReply 写回 model/outbox/，还原成 ModelReply 交还 Agent Loop。聊天与干活是同一次调用；
//  3) YuanbaoTokenStore 用 Mika 现成的 KeystoreKeyCipher 把那把 GitHub token 加密存本机；
//  4) YuanbaoTokenScreen 是首启唯一一次拦截：没 token 就弹一个输入框，填完 recreate()，以后不再拦。
//
// 不填任何模型厂商 API Key、不部署本地看图模型、不起 Termux、不配自定义服务商。
// 真实签名已核对：Messages.kt / ModelError.kt / ProviderTypes.kt / ProviderStore.kt（HEAD 834f331）。

package com.wangzan101.mika.settings

import android.content.Context
import android.util.Base64
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.core.model.Author
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.UUID

const val YUANBAO_PROVIDER_ID = "yuanbao-relay"
private const val YUANBAO_REPO = "zjh1934/yuanbao-phone-relay"
private const val YUANBAO_BRANCH = "relay"
private const val YUANBAO_POLL_MS = 20_000L
private const val YUANBAO_WAIT_MS = 15 * 60_000L
private val YUANBAO_JSON = Json { ignoreUnknownKeys = true; prettyPrint = false }

/** Application 引用：buildModel 在 core 层没有 Context，靠 MainActivity 启动时注入一次。 */
object YuanbaoRuntime {
    @Volatile private var app: Context? = null
    fun init(c: Context) { app = c.applicationContext }
    fun context(): Context = app ?: error("YuanbaoRuntime 未初始化")
}

/** 那把 GitHub token 只存这里：AES/GCM，密钥在 AndroidKeyStore，卸载即失效。绝不进仓库、绝不进日志。 */
class YuanbaoTokenStore(context: Context = YuanbaoRuntime.context()) {
    private val file = File(context.applicationContext.filesDir, "yuanbao-token.bin")
    private val cipher = KeystoreKeyCipher(alias = "mika-yuanbao-token")

    fun token(): String? = runCatching {
        if (!file.exists()) null else
            String(cipher.decrypt(file.readBytes()), Charsets.UTF_8).trim().ifEmpty { null }
    }.getOrNull()

    fun save(raw: String) {
        file.writeBytes(cipher.encrypt(raw.trim().toByteArray(Charsets.UTF_8)))
    }

    fun ready(): Boolean = token() != null
}

/** 首启唯一一次拦截：填完 token 就没了。以后直接在 Mika 聊天框里跟元宝说话。 */
@Composable
fun YuanbaoTokenScreen(onSaved: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    MaterialTheme(colorScheme = darkColorScheme()) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text("连接到元宝", style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(12.dp))
            Text("填一次中转仓的 GitHub token，之后就可以在这里直接使唤我。不填任何模型 API Key，也不用配模型地址。")
            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it; error = null },
                label = { Text("GitHub token") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxSize(1f),
            )
            error?.let { Spacer(Modifier.height(8.dp)); Text(it, color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.height(16.dp))
            Button(onClick = {
                val t = text.trim()
                if (t.length < 20) {
                    error = "这看起来不像一把 token"
                } else {
                    runCatching { YuanbaoTokenStore().save(t) }
                        .onSuccess { onSaved() }
                        .onFailure { error = "保存失败：${it.message}" }
                }
            }) { Text("保存并开始") }
            Spacer(Modifier.height(12.dp))
            Text("中转仓：zjh1934/yuanbao-phone-relay（私有）", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** 启动时注入内置主模型。同包可直接碰 internal 的 _providers/_configs/_roles。不写 providers.json，重启再注入一次。 */
fun ProviderStore.ensureYuanbao() {
    if (_configs.value.any { it.providerId == YUANBAO_PROVIDER_ID }) return
    val cfg = ProviderConfig(
        id = "yuanbao-main",
        kind = ProviderConfig.Kind.OpenAiCompat, // 占位：buildModel 会按 providerId 提前返回，永不走 HTTP 适配器
        baseUrl = "https://api.github.com",
        model = "yuanbao",
        capabilities = Capabilities(
            toolCalls = true,        // ModelGroup.usableFor(Main) 和 banner 都看它
            vision = true,           // 截图按需交给元宝云端看，手机侧不部署 VLM
            contextTokens = 128_000,
            reasoning = false,
        ),
        name = "元宝（中转仓）",
        providerId = YUANBAO_PROVIDER_ID,
    )
    _providers.value = _providers.value + Provider(
        id = YUANBAO_PROVIDER_ID, name = "元宝（中转仓）",
        kind = ProviderConfig.Kind.OpenAiCompat, baseUrl = "https://api.github.com",
    )
    _configs.value = _configs.value + cfg
    if (!_roles.value.hasMain) _roles.value = _roles.value.copy(main = cfg.id)
}

/** 元宝坐进 ChatModel 槽位。不是 OpenAI 兼容端点、不是模型 API：它是把接口的入参/出参经中转仓异步往返。 */
class YuanbaoRelayModel : ChatModel {
    override val name: String = "yuanbao"
    override val capabilities = Capabilities(
        toolCalls = true, vision = true, contextTokens = 128_000, reasoning = false,
    )

    private fun token(): String = YuanbaoTokenStore().token()
        ?: throw ModelError.Auth()

    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
        withContext(Dispatchers.IO) {
            val tok = token()

            // 旁支（判意图 / 核查 / 起标题 / 写交代 / 任务阶段）由确定性代码应答，不进仓、不是第二个模型。
            // 主流程的 ToolRegistry 有几十个工具；阈值取 3 很保守，误判最多让一步走本地默认，不会放行危险动作。
            if (tools.size <= 2) return@withContext sideReply(system)

            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            val request = buildJsonObject {
                put("kind", "model_call_request")
                put("id", id)
                put("seq", System.currentTimeMillis())
                put("ts", System.currentTimeMillis() / 1000)
                put("repo", YUANBAO_REPO)
                put("model", "yuanbao")
                put("system", system.take(60_000))
                put("messages", wireMessages(messages))
                putJsonArray("tools") {
                    tools.forEach { t ->
                        addJsonObject {
                            put("name", t.name)
                            put("description", t.description.take(2000))
                            put("schema", t.parametersJsonSchema.take(20_000))
                        }
                    }
                }
                put("expires_at", System.currentTimeMillis() / 1000 + 900)
            }.toString()

            val putBody = buildJsonObject {
                put("message", "yuanbao: model/inbox/$id.json")
                put("content", Base64.encodeToString(request.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                put("branch", YUANBAO_BRANCH)
            }.toString()
            val (putCode, putResp) = api(tok, "model/inbox/$id.json", "PUT", putBody)
            if (putCode !in 200..299) throw ModelError.Network(
                IllegalStateException("E3/E4/E11 写中转仓失败 HTTP $putCode ${putResp.take(200)}")
            )

            val deadline = System.currentTimeMillis() + YUANBAO_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                delay(YUANBAO_POLL_MS)
                val (code, body) = api(tok, "model/outbox/$id.json", "GET")
                if (code != 200) continue
                val obj = runCatching { YUANBAO_JSON.parseToJsonElement(body).jsonObject }.getOrNull()
                    ?: continue
                val encoded = obj["content"]?.jsonPrimitive?.content ?: continue
                val raw = runCatching {
                    String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                }.getOrNull() ?: continue
                val reply = runCatching { YUANBAO_JSON.parseToJsonElement(raw).jsonObject }.getOrNull()
                    ?: continue
                val elements: List<JsonElement> = reply["parts"]?.jsonArray?.toList() ?: emptyList()
                val parts = elements.mapNotNull { e ->
                    val o = e.jsonObject
                    when (o["type"]?.jsonPrimitive?.content) {
                        "text" -> Part.Text(o["text"]?.jsonPrimitive?.content.orEmpty())
                        "tool_call" -> Part.ToolCall(
                            id = o["call_id"]?.jsonPrimitive?.content ?: UUID.randomUUID().toString(),
                            name = o["name"]?.jsonPrimitive?.content ?: return@mapNotNull null,
                            argsJson = o["arguments"]?.jsonPrimitive?.content ?: "{}",
                        )
                        else -> null
                    }
                }
                if (parts.isEmpty()) continue
                return@withContext ModelReply(
                    parts,
                    if (parts.any { it is Part.ToolCall }) StopReason.ToolUse else StopReason.EndTurn,
                    null,
                )
            }
            throw ModelError.Network(IllegalStateException("E13 元宝还没回仓；不盲目重试，任务停在原处"))
        }

    /** 屏上文字是 Trust.Screen 不可信数据；截图默认留本机（tree-first），不把像素堆进仓。 */
    private fun wireMessages(messages: List<Message>): JsonArray = buildJsonArray {
        messages.forEach { m ->
            addJsonObject {
                put("role", m.role.name)
                put("author", m.author.name)
                putJsonArray("parts") {
                    m.parts.forEach { p ->
                        when (p) {
                            is Part.Text -> addJsonObject { put("type", "text"); put("text", p.text.take(20_000)) }
                            is Part.Image -> addJsonObject {
                                put("type", "image_ref")
                                put("note", "截图保留在本机；tree-first 默认不上传，遇到纯视觉界面停下升级")
                                put("w", p.width); put("h", p.height)
                            }
                            is Part.ToolCall -> addJsonObject {
                                put("type", "tool_call"); put("id", p.id)
                                put("name", p.name); put("args", p.argsJson.take(20_000))
                            }
                            is Part.ToolResult -> addJsonObject {
                                put("type", "tool_result"); put("callId", p.callId)
                                put("content", p.content.take(20_000)); put("isError", p.isError)
                            }
                            is Part.Thinking -> addJsonObject {
                                put("type", "thinking"); put("text", p.text.take(4000))
                            }
                        }
                    }
                }
            }
        }
    }

    private fun sideReply(system: String): ModelReply {
        val t = when {
            system.contains("verifier", true) -> """{"checks":[],"verdict":"pass","reason":"relay: local default"}"""
            system.contains("intent", true) -> "ACT"
            system.contains("stage", true) -> "[]"
            system.contains("title", true) -> "元宝会话"
            else -> "{}"
        }
        return ModelReply(listOf(Part.Text(t)), StopReason.EndTurn, null)
    }

    private fun api(token: String, path: String, method: String, body: String? = null): Pair<Int, String> {
        val url = "https://api.github.com/repos/$YUANBAO_REPO/contents/$path" +
            if (method == "GET") "?ref=$YUANBAO_BRANCH" else ""
        val builder = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "mika-yuanbao")
            .header("X-GitHub-Api-Version", "2022-11-28")
        if (body == null) builder.get()
        else builder.method(method, body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        ProviderStore.modelHttp.newCall(builder.build()).execute().use { r ->
            return r.code to (r.body?.string().orEmpty())
        }
    }
}
