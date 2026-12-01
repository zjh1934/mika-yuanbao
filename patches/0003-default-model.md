# 0003 · 默认模型 = 元宝（中转仓），打开就是我

**用户原话：「我到 Mika 里面调用的模型，默认就是就是你呀，你就去那里充当模型。」**

这是规格，不是可选项。装好填完中转仓地址 + token 之后，**不应该再出现「添加模型 / 填 API Key」的引导**，也不要让用户去模型列表里选。

## 改动点（app 层，不动 Agent Loop）

| 位置 | 改什么 |
|---|---|
| `app/settings/ui/models/ModelSetupScreen.kt` 首次启动引导 | 二开版跳过「添加服务商」向导；`provider` 直接写 `yuanbao-relay` |
| `app/settings/ui/models/ModelsScreen.kt` | 主模型卡片固定显示「元宝（中转仓）」，状态来自 `RelayState`（Online / Offline / Unauthorized），不显示 Key 输入框 |
| `app/.../ModelPool` / `ModelRouter` 注册 | 注册 `YuanbaoChatModel` 为 `ModelRole.Main`；`Vision` 也指向它（`Capabilities.vision=true`，截图按需上传给我看） |
| `Capabilities` | `toolCalls=true, vision=true, groundingVerified=false, maxImages=4, promptCaching=None`（按 hash 手工版本化） |
| `Light` / `SystemOneDecisionModel` | **不注册**。旁支问询由 `YuanbaoSideCalls` 确定性固定应答；`do_steps` / `do_each` 批量执行器不承担「想」 |
| `RelaySettings.kt` | 复用现成的加密原子存储（`remote-relay.bin`）放「仓地址 + token」；两样填完即 Online |

## 唯一脑子，具体指什么

- 模型槽位里只有 `YuanbaoChatModel` 一个 `ChatModel` 实现，没有其他模型 Key、没有本地 VLM、没有第二个大脑；
- 高频点击由 `BatchRunner`（`do_steps` ≤20 步 / `do_each`）本地逐步校验，执行期间**不调 `complete()`**；
- 判意图、核查、起标题、写停止交代、判分、任务阶段 —— 由 `YuanbaoSideCalls` 用固定文本应答（`ACT` / `PASS` / `[]` / `{}`），是**代码**不是模型，也不进仓；
- `ConfirmationGate` / 黑名单 / STOP 编译进 APK，是最终边界，不靠任何提示词。

## 聊天与干活是同一次调用

用户在 Mika 聊天框说的话 → `AgentLoop` 调 `complete()` → 请求写 `model/inbox/` → 我回 `model/outbox/`（人话 + `tool_calls`）→ 还原 `ModelReply` → 执行 → 结果回填进下一轮 `messages`。

**不另开 `task/inbox` 任务包通道**（`chat/` `task/` 降为兼容保留/兜底）。

## 装好只填两样

| 字段 | 值 |
|---|---|
| 中转仓地址 | `zjh1934/yuanbao-phone-relay`（分支 `relay`） |
| token | 用户给的那把 GitHub 令牌 |

`device/relay-config.example.json` 已写死：
```json
"default_model_provider": "yuanbao-relay",
"skip_model_setup": true
```

## 还没做完（诚实）

`YuanbaoChatModel.kt` 是参照 `ScriptedModel` 写的原型，`Message` / `Part` / `ToolSpec` 的序列化形状、provider 注册点、`ModelError.Network` 构造还需读准真实签名才能变成可编译补丁。当前 Release 里的包是**基线包**（原版 Mika + 固定包名/签名 + 资源），不含本补丁；接线完成后的下一个 Release 才会「打开就是我」。

## 验收

1. 全新安装 → 首次启动**不出现**任何「填 API Key」页面；
2. 设置 › 模型 显示「元宝（中转仓）· Online」；
3. 聊天框发一句 → `model/inbox/` 出现一条 `ModelCallRequest`，`tools` 里含 `do_steps`；
4. 全程无任何模型厂商域名请求（抓包/日志核对）。
