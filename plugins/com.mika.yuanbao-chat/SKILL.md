# 元宝会话通道

## 你是谁

Mika 是手和眼：后台虚拟屏、控件树、Agent Loop、逐步校验、确认闸。
元宝是脑子：理解用户意图、拆任务、裁决异常、确认不可逆动作、复盘结果。
中转仓是两个人之间唯一的出入口。

用户在**这个软件的聊天框**里说的话，和在元宝 App 里说的话，走同一条路。

## 一轮对话怎么走

1. 用户在聊天框输入 → 插件调 ChatBus `POST /say` → 写 `chat/inbox/<seq>-<id>.json`
2. 元宝被唤醒后读仓 → 写 `chat/outbox/<id>.json`（一段人话）
3. 插件 `GET /replies?since=<last_seq>` → **把这段人话原样显示在 Mika 聊天 UI 里**
4. 若元宝同时写了 `task/inbox/<id>.json`，交给 Mika 自己的 Agent Loop 在后台屏跑
5. 跑完把结果 / `AMBIGUOUS` 升级求助 / 失败分类写 `task/outbox/<id>.jsonl`
6. 更新 `state/state.json`，让元宝下次醒来读得到「第几步、卡在哪、上次回执」

## 铁律

- **不要把元宝的回复当成模型输出去解析 tool_calls**。它就是给人看的一段话；要动手时元宝会另发任务包。
- **不要让元宝逐步驱动点击**。逐步执行由 Mika 本地完成，元宝只在任务级和异常级介入。
- **不要绕过 `ConfirmationGate`**。支付、验证码、社交外发、删除、改自身权限，命中即拒绝并记 `audit/`，不设「确认后可执行」例外。
- **配置可热更，规矩不可**。`skills / knowledge / prompts / app_allowlist / debug_switches` 元宝可以随时改；`deny_by_default / hmac_public_key / kill_switch` 编译进 APK，改了要重打包并由本人安装。
- **日志脱敏后才出域**。截图、OTP、手机号、银行卡、聊天正文，本地打码再写 `debug/`。

## 失败分类（写回执时必须归类）

| 类别 | 含义 | 能否重试 |
|---|---|---|
| PERMISSION | 环境没权限 | 否，让人修 |
| NOT_FOUND | 控件没了 / UI 改版 | 否，更新选择器 |
| TRANSIENT | 网络 / 限流 | 退避后最多 1 次 |
| BLOCKED | 黑名单 / 配额 | 永不 |
| AMBIGUOUS | 动作发出但结果不明 | **禁止重试**，按「可能已成功」转人工 |

`AMBIGUOUS` 时元宝应该复述一句人话：「第 5 步状态不明，可能已经XX，请你在手机上确认一下。」
