# mika-yuanbao

Mika 的轻量二开仓。上游：[wangzan101/Mika](https://github.com/wangzan101/Mika)（Apache-2.0，HEAD `834f331`）。

## 这个仓里没有 4943 个文件

Mika 上游几天一版、2846 个 Kotlin、约 247 MB 资产。全量 fork 进私有仓，同步成本会吃掉全部耐心。这里只放**我们自己的东西**，构建时由 Actions 拉上游、贴补丁、出 APK：

```
patches/YuanbaoChatModel.kt       核心：实现 ChatModel 接口，把模型槽位换成元宝
patches/0001-chat-entry.md         provider 注册点改动设计
patches/0002-tool-intent.md        早期 MCP 接线设计（现降为兜底参考）
bridge/                           会话桥原型（Go）：读写中转仓、验签、幂等、熔断
plugins/com.mika.yuanbao-chat/     插件清单 + 硬黑名单（编译进 APK）
device/relay-config.example.json   装好填什么
docs/                             装填说明、感知循环规约、阶段一验收
.github/workflows/                CI 打包
LICENSE / NOTICE                  从上游原样复制（Apache-2.0 义务）
upstream.md                       同步上游的操作步骤
```

## 架构一句话

**元宝坐进 Mika 的 `ChatModel` 槽位，中转仓是唯一出入口。**

`ChatModel.complete(system, messages, tools): ModelReply` 是纯 Kotlin 接口，不要求 URL / API Key / HTTP。我们实现一个 `YuanbaoChatModel`：把请求写 `model/inbox/` → 挂起等元宝写回 `model/outbox/` → 还原成 `ModelReply` 交还 Agent Loop。**聊天与干活是同一次调用**。

- **不填 API Key**（官方本来也支持「不填 Key」的账号登录，我们把账号换成中转仓 + 一把 token）
- **不部署本地看图模型**（`Capabilities.vision=true`，截图按需上传，元宝云端看）
- **就一个脑子**（旁支问询由确定性代码固定应答，不是第二个模型）
- **高频点击由 `do_steps`（≤20 步）/ `do_each` 批量执行器承担**，执行期间不调元宝；需要判断才停在批边界回仓

详见中转仓 README 与 `docs/感知循环.md`。

## 工具调用：模型输出意图，宿主执行

Mika 不是空的：它有 `AgentLoop`、`SystemPrompt.assemble()`、`ToolRegistry`、139 个 `tools/*.md` 和 P0–P3 提示词分层。这些**不进仓改写、不由元宝替换**；`system` / `tools` 只是作为 `complete()` 的请求上下文（按 hash 版本化）供元宝阅读，元宝按它输出合法的 `tool_calls`。

`bridge/intent.go` 做校验（工具白名单、参数白名单、拒收提示词/坐标/shell 字段）；`patches/0002-tool-intent.md` 是早期 MCP 接线设计，现降为兜底参考。真正生效的边界是 Mika 本地的 `ConfirmationGate` + 黑名单 + STOP，编译进 APK，AI 不可达。

## 元宝能改什么，不能改什么

| 随时可改（热更，不用打包） | 编译进 APK，AI 不可达 |
|---|---|
| `skills/` `knowledge/` `prompts/` 补充 | 永久黑名单 `deny_by_default` |
| App 白名单、调试开关、任务模板 | 验签公钥、kill switch |
| 读 `debug/` 脱敏日志做优化 | 签名配置、权限声明 |
| 提 `proposals/*.patch` | 让补丁生效（需本人批准） |

远程改写的边界：**元宝可以写补丁、可以改配置，但「让它在这台手机上跑起来」永远隔着一次人类批准**。

## 凭据

令牌按你说的放在 Workspace 的 `.secrets/` 里，你我与软件共用一份；但它**不进本仓任何一次 commit**。运行时从设备加密配置注入，CI 侧走 Actions Secrets。实测免费私有仓不带 Secret Scanning（422），所以没有自动兜底：令牌进 commit 就永久留在 git 历史里，只能靠 `.gitignore` 和这条纪律。

## 今晚就能在 Mika 里对话（过渡接线）

`docs/今晚就能在Mika里跟元宝说话.md` + `bridge/yuanbao_bridge.py`：借 Mika 现成的「自定义本机模型」入口，把请求交到中转仓，**不填任何厂商 API Key**，API Key 栏填的就是那把 GitHub token。适用于已装好的基线包，不用重装。`docs/元宝侧怎么回仓.md` 是我被唤醒后的执行说明。

## 固定标识：以后更新不用卸载重装

| 项 | 值 |
|---|---|
| 包名 | `com.wangzan101.mika`（沿用上游，**永不修改**） |
| 签名 | 固定 PKCS12（`signing/yuanbao.p12`），避免 CI 每次生成新 debug keystore 导致 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` |
| 版本 | `versionCode=10000+构建号`，`versionName=0.1.52-yuanbao.N` |
| 发布 | CI 直接发到 Releases，APK + `.sha256`，登录 GitHub 后可下 |

见 `docs/固定包名与签名.md`、`RELEASE_NOTES.md`。

## 日志回贴闭环

设置 › 元宝通道 › 导出日志 → 整段贴进聊天框；截图与使用感受也照常贴。我按 `build` / `reason_code` / `call_id` / env 三元组定位 → 改代码 → 出新包 → 你覆盖安装。导出前本地脱敏，OTP / 金额 / 聊天正文 / 原始截图不进文本。见 `docs/怎么把日志贴给元宝.md`、`patches/0004-log-export.md`。

## 默认模型就是元宝

`patches/0003-default-model.md`：跳过「添加模型 / 填 API Key」引导，`ModelRole.Main` 与 `Vision` 都注册 `YuanbaoChatModel`，`Light` 不注册。打开就是我，不填任何厂商 Key。

## 阶段一

见 `docs/阶段一验收.md`。第一个测试不是「发一条微信」，是「停在发送前」。装好只填**两样**：中转仓地址 + token。
