# 0002 · 把 ToolIntent 接进 Mika 现成的 MCP/RemoteTask 层

**不改 Mika 的 Agent Loop、不改 SystemPrompt.assemble()、不改 ToolRegistry、不改 139 个工具说明。**

## 源码已确认的落点

| 我们要的 | Mika 现成的 |
|---|---|
| 外部脑子提交一个 goal | `McpTaskTools.kt` → `mika_run_task(goal, request_id?, conversation?)`，常量在文件 187–200 行 |
| 查进度 / 等待 / 回答歧义 / 追加指令 / 取消 | `mika_task_status` / `mika_wait_task` / `mika_answer` / `mika_steer_task` / `mika_cancel_task` / `mika_list_tasks` |
| 任务真正执行 | `RemoteTaskService` / `RemoteTasks` / `RemoteTaskApi` / `AgentLoop` |
| 回执与状态 | `RemoteTaskLog.kt` / `RemoteHistory.kt` / `RunRecordExport.kt` |
| 付款/确认不能远程批准 | 源码已有 `ON_PHONE_NOTE` + `ConfirmationGate`，**原样保留** |

`McpTaskTools.kt` 注释原文：「电脑能用的工具：只给高层的『把事交给 Mika』，具体怎么做由手机上的 Mika 自己决定。」——这就是本方案的接口定义，不用另造。

## 改动点（bridge 侧，不动 app/）

1. `bridge/handoffToAgentLoop()` 收到 `task/inbox/` 的 JSON 后，先过 `intent.go: validateIntent()`：
   - 工具名在 `exposedTools` 白名单内；
   - `arguments` 只含允许字段，**拒收** `system_prompt / tools / tool_choice / tap / coordinates / shell / script`；
   - `request_id` 小写 UUID；`max_steps ≤ 15`；签名与 seq 已验。
2. 校验通过 → `toRemoteTask()` → 调 `RemoteTaskApi` / MCP `tools/call` 拿 `task_id`。
3. 订阅 `RemoteTaskLog` / `RemoteHistory`，把状态变化写 `task/outbox/<id>.jsonl`，更新 `state/state.json`。
4. `waiting_for_answer` 时不代答、不重试，把问题原样写回仓，等元宝或本人。
5. 失败一律分类（PERMISSION / NOT_FOUND / TRANSIENT / BLOCKED / AMBIGUOUS），`AMBIGUOUS` 禁止重试。

## 工具字典自动同步（阶段二）

bridge 启动时对 Mika 的 `McpServer` 发 `tools/list`，沿 `nextCursor` 取完分页，把 `name/description/inputSchema/annotations` 写 `relay/protocol/mika-tools.json`；收到 `notifications/tools/list_changed` 或缓存过期时重拉[citation:6]。`exposedTools` 常量表随之下线，不再手抄。

字典版本、上游 commit、schema 版本写进 `audit/` 每条记录（provenance），出错时能回答「当时字典是哪一版」。

## 明确不做

- 不把 139 个内部工具暴露给元宝；
- 不把 Mika 的系统提示词写进仓、也不把元宝侧提示词带进 Mika；
- 不实现 `/v1/chat/completions`、不伪造 SSE、不拼 `tool_calls`；
- 不让任何仓内文本改写 `ConfirmationGate` / 黑名单 / STOP。
