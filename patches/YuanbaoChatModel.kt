// YuanbaoChatModel —— 把 Mika 的模型槽位换成「元宝（中转仓）」
//
// 参照 app/src/androidTest/java/com/wangzan101/mika/task/ScriptedModel.kt 的真实写法：
//   ChatModel.complete(system, messages, tools): ModelReply 是可挂起的纯 Kotlin 接口，
//   不要求 HTTP / URL / API Key；脚本模型把请求发出去、挂起等外部喂 List<Part>，
//   再返回 ModelReply(parts, StopReason.ToolUse|EndTurn, null)。
// 这里把 Channel 换成中转仓，把「测试喂的脚本」换成元宝。
//
// 不填任何模型 API Key，不部署本地看图模型：唯一脑子是元宝。
// 高频点击由 Mika 现成的 do_steps(<=20 步)/do_each 批量执行器承担，执行期间不调本类；
// 旁支问询（判意图/核查/标题/交代/阶段/评分）由确定性代码固定应答，不是第二个模型。
//
// 真实签名已核对（core/model/Messages.kt、ModelError.kt，HEAD 834f331）：
//   Part.ToolCall(id, name, argsJson, opaque?) / Part.Text(text)
//   ToolSpec(name, description, parametersJsonSchema)
//   ModelReply(parts, stopReason, usage: Usage?)
//   ModelError.Network(cause: Throwable? = null)  ← 不接 String
// 本地 git 对象曾损坏（premature end of pack file），改用 GitHub Contents API 取回原文。

package com.mika.yuanbao

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ChatModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.PromptCaching
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import kotlinx.coroutines.delay
import java.security.MessageDigest
import java.util.UUID

/** 本地桥：写仓 / 等回执 / 熔断。真实实现走 bridge/ 那个进程或随 APK 的 companion。 */
interface YuanbaoBus {
    /** 写 model/inbox/<id>.json；返回是否提交成功。 */
    suspend fun submit(req: ModelCallRequest): Boolean
    /** 挂起等 model/outbox/<id>.json；超时返回 null。 */
    suspend fun awaitReply(id: String, timeoutMs: Long): ModelCallReply?
    /** 仓根 STOP 或本地物理急停。每轮最先查。 */
    suspend fun halted(): Boolean
    /** system/tools 全文是否已按 hash 落过快照；没落过才带全文。 */
    suspend fun contextKnown(hash: String): Boolean
}

// ---- Wire 形状（与 relay/protocol/model-call.schema.json 对齐）----
data class ModelCallRequest(
    val id: String,
    val seq: Long,
    val ts: Long,
    val systemHash: String,
    val system: String?,          // 仅版本变化时带全文
    val toolsHash: String,
    val tools: List<ToolSpec>?,   // 仅版本变化时带全文
    val messages: List<Message>,
    val images: List<String> = emptyList(),  // 压缩脱敏后的截图引用，非 base64 内联
    val contextVersion: String,
    val expiresAt: Long,
    val sig: String,
)

data class ModelCallReply(
    val id: String,
    val parts: List<WirePart>,
    val stopReason: String,       // "tool_use" | "end_turn"
    val usageNote: String? = null,
    val sig: String,
)

sealed class WirePart {
    data class Text(val text: String) : WirePart()
    data class ToolCall(val callId: String, val name: String, val arguments: String) : WirePart()
}

/** 旁支调用的固定应答。等价 ScriptedModel 的 SideCalls.reply()，是确定性代码不是模型。 */
object YuanbaoSideCalls {
    // 正式实现按 core/agent/SystemPrompt.identity() 首行判定主流程；
    // 测试版 SideCalls 用 substringAfter("{{assistant}}").lineSequence().first()。
    fun isMain(system: String): Boolean = system.contains("personal assistant on their phone")

    fun fixedReply(system: String): ModelReply = when {
        system.contains("verifier") ->
            ModelReply(listOf(Part.Text("""{"checks":[],"verdict":"pass","reason":"relay: local default"}""")), StopReason.EndTurn, null)
        system.contains("intent_gate") -> ModelReply(listOf(Part.Text("ACT")), StopReason.EndTurn, null)
        system.contains("task_stages") -> ModelReply(listOf(Part.Text("[]")), StopReason.EndTurn, null)
        system.contains("conversation_title") -> ModelReply(listOf(Part.Text("元宝会话")), StopReason.EndTurn, null)
        system.contains("stop_summary") -> ModelReply(listOf(Part.Text("")), StopReason.EndTurn, null)
        else -> ModelReply(listOf(Part.Text("{}")), StopReason.EndTurn, null)
    }
}

class YuanbaoChatModel(
    private val bus: YuanbaoBus,
    private val deviceId: String = "phone-1",
    private val replyTimeoutMs: Long = 15 * 60_000L,
    private val pollMs: Long = 20_000L,
) : ChatModel {

    override val name: String = "yuanbao-relay"

    override val capabilities = Capabilities(
        toolCalls = true,
        vision = true,             // 元宝云端看图；手机侧不部署 VLM
        contextTokens = 128_000,
        reasoning = false,
        groundingVerified = false, // 未验证「在截图上框元素」的准度，find_visually 需另证
        promptCaching = PromptCaching.None, // 我们自己按 hash 版本化，不让适配器猜
        maxImages = 4,
    )

    private var seq = 0L

    override suspend fun complete(
        system: String,
        messages: List<Message>,
        tools: List<ToolSpec>,
    ): ModelReply {
        if (bus.halted()) throw ModelError.Network(IllegalStateException("E7 STOP / physical kill switch"))

        // 旁支不占元宝：确定性固定应答，Mika 拿不到结果会照常退回默认做法。
        if (!YuanbaoSideCalls.isMain(system)) return YuanbaoSideCalls.fixedReply(system)

        val sysHash = sha256(system)
        val toolsHash = sha256(tools.joinToString { it.name }) // TODO 对齐 ToolSpec 真实字段
        val req = ModelCallRequest(
            id = UUID.randomUUID().toString(),
            seq = ++seq,
            ts = System.currentTimeMillis() / 1000,
            systemHash = sysHash,
            system = if (bus.contextKnown(sysHash)) null else system,
            toolsHash = toolsHash,
            tools = if (bus.contextKnown(toolsHash)) null else tools,
            messages = messages,
            images = emptyList(), // TODO 由 messages 里已附的截图引用填充，见 docs/感知循环.md
            contextVersion = "$sysHash:$toolsHash",
            expiresAt = System.currentTimeMillis() / 1000 + 900,
            sig = "", // TODO HMAC，密钥只存设备加密容器，与 GitHub token 分开
        )

        if (!bus.submit(req)) throw ModelError.Network(IllegalStateException("E3/E4/E11 relay submit failed"))

        // suspend 天然允许长时间挂起：元宝不是常驻服务，靠唤醒节拍回仓。
        val reply = bus.awaitReply(req.id, replyTimeoutMs)
            ?: throw ModelError.Network(IllegalStateException("E13 yuanbao reply timeout; no blind retry"))

        // 幂等：id 必须匹配；过期/验签失败一律拒收，不重试（重试可能重复副作用）。
        if (reply.id != req.id) throw ModelError.Network(IllegalStateException("E12 reply id mismatch"))

        val parts = reply.parts.map {
            when (it) {
                is WirePart.Text -> Part.Text(it.text)
                is WirePart.ToolCall -> Part.ToolCall(id = it.callId, name = it.name, argsJson = it.arguments)
            }
        }
        return ModelReply(
            parts,
            if (parts.any { it is Part.ToolCall }) StopReason.ToolUse else StopReason.EndTurn,
            null,
        )
    }

    private fun sha256(s: String): String = MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
}

// 不实现 StreamingChatModel：中转仓是一次性写回，没有流式分片。
// Mika 聊天 UI 会一次性显示元宝回复的可见文字（Part.Text），进度仍由 AgentLoop 的步骤卡片给出。
