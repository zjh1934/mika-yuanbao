# 0001 · 唯一需要动 `app/` 的地方：聊天入口

按源码核验结论，Mika 的 VirtualDisplay、无障碍节点缓存、Agent Loop、模型网关、安全闸**都不改**。二开只需在聊天层加一个「元宝通道」开关：

## 改动点（三处，尽量小）

1. **新增会话模式**：在聊天界面的模型/通道选择器里加一项 `元宝（中转仓）`。选中后，`ChatViewModel` 不再调 `ChatModel.infer()`，改调 ChatBus：
   - 发送 → `POST http://127.0.0.1:8765/say`
   - 接收 → 轮询 `GET http://127.0.0.1:8765/replies?since=<lastSeq>`，把 `text` 当普通助手消息渲染进现有消息列表
2. **任务包订阅**：`ChatBus.handoffToAgentLoop()` 落盘的 `pending.json`，由现有 `RemoteTaskApi` / `RemoteTasks` 读取执行；执行结果走 `RemoteTaskLog` 回写 `task/outbox/`。**复用现成链路，不新写执行器。**
3. **状态栏**：把 `/health` 的 `reason` 映射成三色状态（绿在飞 / 黄等待确认 / 红停摆+E码），沿用 Mika 现有的悬浮胶囊样式。

## 明确不做

- 不动 `core/model/OpenAiCompatModel.kt` —— 不为元宝伪造一个 OpenAI 端点
- 不动 `core/model/SseStallWatch.kt` —— 不需要为分钟级响应伪造心跳
- 不动 `core/safety/gate/*` —— 确认闸与不可逆检测原样保留
- 不动 `core/learn/skills/*` —— 技能照样本地固化，元宝只触发与验收

## 为什么这样最省

Mika 上游 v0.1.43 抓取时仍在几小时前发版，2846 个 Kotlin 文件。把改动收敛到「一个会话模式 + 一个订阅点」，上游合并冲突几乎为零；`plugins/` 与 `bridge/` 独立演进。

## 待核（推代码前要读真实签名）

- `ChatViewModel` 实际类名与发送入口
- `RemoteTaskApi.kt` 建任务的方法签名
- `RemoteTaskLog.kt` / `RunRecordExport.kt` 的回执字段
- 悬浮胶囊状态接口

> 本文件是改动设计，不是 `.patch`。读到真实签名后在此目录生成可 apply 的补丁。
