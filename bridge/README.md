# bridge/

**读写中转仓的本地进程。它不是模型适配器，也不是 OpenAI 兼容端点。**

主链路已切到「Mika 的 `ChatModel` 槽位 ↔ 元宝」：

| 谁 | 做什么 |
|---|---|
| `YuanbaoChatModel.complete()`（`patches/`） | 把 `system` / `messages` / `tools` 序列化交给 bridge |
| bridge | 按 hash 版本化上下文、写 `model/inbox/<call_id>.json`、挂起等回执、验签、幂等、STOP 优先 |
| 元宝 | 被唤醒 → 读仓 → 写 `model/outbox/<call_id>.json`（人话 + `do_steps` 等 `tool_calls`） |
| bridge | 取回 → 还原 `ModelCallReply` → 交还 Mika 的 Agent Loop |

**不做**：不实现 `/v1/chat/completions`、不处理 SSE、不做 `tool_calls` 分片拼接、不逐步下发坐标、不拼 shell 字符串、不绕过 `ConfirmationGate`。

## 为什么不是 API 端点

Mika 的模型槽位是纯 Kotlin 接口 `ChatModel.complete(system, messages, tools): ModelReply`，协议无关、可挂起、不要求 URL / Key / HTTP。正确落点是**替换模型决策、保留真实 Agent 运行循环**，而不是替换供应商 HTTP 请求[citation:14][citation:17]。`chat_bus.go` / `intent.go` 是早期双通道设计的原型，现降为兼容保留与兜底校验。

## 目录

| 文件 | 作用 |
|---|---|
| `chat_bus.go` | 早期会话总线原型（读写仓、ETag、限流退避、STOP）；仍可作传输层 |
| `intent.go` | `ToolIntent` 校验器：工具白名单、参数白名单、拒收提示词/坐标/shell 字段 |
| `mika_client.go` | 早期 `/api/v1/tasks` 接线（MCP 兜底路径） |

## 构建

```bash
go build -o /dev/null ./...                 # 先编译校验
go build -o chat_bus ./                    # 本机 / 小主机
GOOS=android GOARCH=arm64 go build -o chat_bus_arm64 ./   # 手机侧 companion
```

> 沙盒里没有 Go 工具链，**Go 侧未编译验证**；JSON 协议文件全部通过解析校验。请在你本地或 CI 跑一次 `go build ./...` 再往下接。

阶段一先跑在 Termux 或旧手机上验证协议；阶段三再考虑编进 APK 资源或换常开小主机（局域网直连，GitHub 退为外网兜底）。

## 凭据

`RELAY_TOKEN` / `RELAY_HMAC` 从**运行时环境**读，不写死在源码、不进任何 commit。手机侧由首次启动注入设备加密配置。令牌与验签密钥分开存。装好只填**两样**：中转仓地址 + token（无模型 Key）。

## 待办（阶段一验收后再动）

- [ ] `verify()` 的 canonical JSON 与元宝侧签名端对齐（当前为原型约定）
- [ ] `model/inbox` / `model/outbox` 的读写与 `chat_bus.go` 合并，STOP 检查每轮最先
- [ ] `context/<hash>.json` 快照落盘、`frames/` 过期清理
- [ ] 幂等集合持久化、`seq ≤ last_seq` 重放拒绝、`expires_at` 过期拒收
- [ ] 以 GitHub 响应头 `Date` 校准时钟，偏移 >30 秒停摆
- [ ] 截图/OTP/手机号本地裁剪打码后才写 `frames/` / `debug/`

## 铁律

**不把改写权传给仓**：`system` / `tools` 作为请求上下文可进仓（按 hash 版本化），但不得改写 `ConfirmationGate` / 黑名单 / STOP / 验签公钥。旁支问询由设备侧确定性代码应答，不进仓。`AMBIGUOUS` / `delivered_unverified` 禁止重试。
