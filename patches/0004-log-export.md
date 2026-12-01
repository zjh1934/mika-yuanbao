# 0004 · 一键导出脱敏日志，方便贴给元宝

用户会「把日志贴给你，针对性排错」，也会贴截图和使用感受。所以 App 里要有一个**一次点击就能拿到可贴文本**的入口，而不是让人去翻文件。

## 入口

`app/settings/ui/` 增加「元宝通道」设置区，两项：

- **导出运行日志** → 生成文本 → `Intent.ACTION_SEND`（`text/plain`）→ 分享到 Mika 聊天框 / 元宝 App / 任意地方
- **复制诊断头** → 只复制 `[mika-yuanbao log export]` 头部，便于快速贴一句

## 文本来源

| 段 | 来源 |
|---|---|
| 头 | `BuildConfig.VERSION_NAME`（含 `-yuanbao.N`）、`Build.MODEL`、`Build.VERSION.RELEASE`、`provider`、`context_version`、`last_call_id`、`reason_code` |
| `[env]` | `state/state.json` 的 `environment` 三元组 + 电量 / 锁屏 / 网络 |
| `[loop]` | `state.loop`：`step` / `observe_mode` / `screenshot_count` / `observation_tokens_total` / `compacted` / `ambiguous` / `screen_summary` |
| `[recent calls]` | 最近 20 条 `model/inbox` + `model/outbox` 的配对记录（in/out token 估算、延迟、parts 形状、错误码） |
| `[audit]` | 最近 20 行 `audit/`，含 `call_id` / `seq` / `dictionary_version` / `reason_code` |

格式与排查顺序见 `docs/怎么把日志贴给元宝.md`。

## 脱敏（本地做，导出前）

`core/run/record/Redactor.kt` 上游已有脱敏设施，复用并补三条：

1. OTP / 密码 / 手机号 / 银行卡 / 金额 / 聊天正文原文 / 通知内容 —— **整段不导出**；
2. 控件树全文不导出，只留 `screen_summary` 一句概括；
3. **原始截图不进导出文本**。用户想给我看图时自己主动贴那一张，主动权在用户。

`debug/` 目录本来就写回中转仓，元宝会自己读做优化；手动导出用于「我看到的和你说的不一致」时对齐设备那一刻的完整快照。

## 与固定签名/包名的关系

日志头里的 `build=0.1.52-yuanbao.N` 是定位关键：我改完代码 → CI 出 `N+1` 版 → 你**覆盖安装**（同包名同签名，不卸载）→ 再贴一次日志，就能对比同一台设备前后差异，不会被「重新配对/重新授权」的噪声污染。

## 还没做完

本补丁是设计说明，尚未编译进当前 Release 的基线包。接线顺序：`0003-default-model` → `YuanbaoChatModel.kt` 可编译化 → `0004-log-export`。
