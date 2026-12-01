# bridge/chat_bus.go

会话桥，不是模型适配器。

它做四件事，仅此四件：

1. 把**你在二开 Mika 聊天框里说的话**写进 `chat/inbox/`；
2. 把**元宝写回的人话回复**从 `chat/outbox/` 取回来，通过本地回环交给 Mika 的聊天 UI 显示；
3. 把 `task/inbox/` 里的任务包交给 Mika 自己的 Agent Loop（后台虚拟屏上跑），再把结果/升级求助写回 `task/outbox/`；
4. 维护 `state/state.json` 与 `debug/` 脱敏日志，供元宝读来做优化。

**它不做**：不实现 `/v1/chat/completions`、不处理 SSE、不拼 `tool_calls`、不逐步下发坐标、不拼 shell 字符串、不绕过 `ConfirmationGate`。

## 为什么不是 API 端点

Mika 的 `OpenAiCompatModel` 面向逐步推理：一次点击问一次模型、SSE 流式、`SseStallWatch` 卡死检测、`LeakedToolMarkup` 工具文本修复。元宝是被唤醒一次、产出一串文本的对话式大脑。把会话塞进那层协议，等于把「一轮对话」拆成十几轮 RPC，延迟从分钟级掉到十几分钟，还会撞上重试放大。

正确的分层是：**元宝管对话与任务，Mika 管执行与校验**。

## 构建

```bash
go build -o /dev/null ./...                 # 先编译校验（chat_bus.go + intent.go 同包）
go build -o chat_bus ./                    # 本机 / 小主机
GOOS=android GOARCH=arm64 go build -o chat_bus_arm64 ./   # 手机侧 companion
```

> 沙盒里没有 Go 工具链，本轮**未编译验证**；8 个 JSON 协议文件已通过解析校验，工具名白名单与字典一致。请在你本地或 CI 跑一次 `go build ./...` 再往下接。

阶段一先跑在 Termux 或旧手机上验证协议；阶段三再考虑编进 APK 资源或换常开小主机（局域网直连，GitHub 退为外网兜底）。

## 凭据

`RELAY_TOKEN` / `RELAY_HMAC` 从**运行时环境**读，不写死在源码、不进任何 commit。手机侧由首次启动注入设备加密配置。令牌与验签密钥分开存。

## 待办（阶段一验收后再动）

- [ ] `verify()` 的 canonical JSON 与元宝侧签名端对齐（当前为原型约定）
- [ ] STOP 检查改为每轮最先、且不可被任何网络指令关闭
- [ ] 截图/OTP/手机号本地打码后才写 `debug/`
- [ ] 幂等集合持久化（重启不丢）、`seq ≤ last_seq` 重放拒绝
- [ ] 以 GitHub 响应头 `Date` 校准时钟，偏移 >30 秒停摆
- [ ] Kotlin 版：直接调 `RemoteTaskApi` 而不落 `/data/local/tmp`

## `intent.go`：只校验，不执行

`ToolIntent` 是元宝写给 Mika 的**调用意图**，不是模型 API 请求。模型输出结构化意图，真实副作用永远在宿主侧执行[citation:1][citation:2]。`validateIntent()` 做四件事：工具名必须在 `mika-tools.json` 的 `exposed_to_external_brain` 里、参数只含允许字段、拒收 `system_prompt / tools / tool_choice / tap / coordinates / shell / script`、检查 UUID 与值域。通过后 `toRemoteTask()` 只做形状转换，交给 `RemoteTaskApi`。

**不把 139 个内部工具暴露给元宝，不让任何仓内文本改写 Mika 的系统提示词或确认闸。**

## 工具字典自动同步（阶段二）

bridge 启动对 Mika `McpServer` 发 `tools/list`，沿 `nextCursor` 取完分页，写 `relay/protocol/mika-tools.json`；`notifications/tools/list_changed` 或缓存过期时重拉[citation:6]。字典版本、上游 commit、schema 版本写进 `audit/`，出错能回答「当时字典是哪一版」。当前 `exposedTools` 是源码常量手抄的临时表，联通后下线。
