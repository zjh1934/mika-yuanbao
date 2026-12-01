# mika-yuanbao

Mika 的轻量二开仓。上游：[wangzan101/Mika](https://github.com/wangzan101/Mika)（Apache-2.0，HEAD `834f331`）。

## 这个仓里没有 4943 个文件

Mika 上游几天一版、2846 个 Kotlin、247 MB 资产。全量 fork 进私有仓，同步成本会吃掉全部耐心。这里只放**我们自己的东西**，构建时由 Actions 拉上游、贴补丁、出 APK：

```
bridge/                    会话桥（Go 原型，手机侧 companion）
plugins/com.mika.yuanbao-chat/   元宝会话通道插件 + 硬黑名单
patches/0001-chat-entry.md       唯一需要动 app/ 的改动设计
docs/阶段一验收.md
.github/workflows/build-apk.yml  CI 打包
LICENSE / NOTICE                从上游原样复制（Apache-2.0 义务）
upstream.md                      同步上游的操作步骤
```

## 架构一句话

**元宝是脑子，Mika 是手和眼，中转仓是唯一出入口。**

用户在二开 Mika 的聊天框里打字 → `chat/inbox/` → 元宝读、回 `chat/outbox/` → Mika 把回复显示在自己的聊天 UI 里 → 要动手时元宝另发 `task/inbox/` 任务包 → Mika 后台虚拟屏自己跑完 → 结果回 `task/outbox/`。

不模仿 OpenAI API、不伪造 SSE、不逐步下发点击。消息粒度是**一轮对话**，不是一次模型推理。详见中转仓 README 与 `bridge/README.md`。

## 元宝能改什么，不能改什么

| 随时可改（热更，不用打包） | 编译进 APK，AI 不可达 |
|---|---|
| `skills/` `knowledge/` `prompts/` | 永久黑名单 `deny_by_default` |
| App 白名单、调试开关、任务模板 | 验签公钥、kill switch |
| 读 `debug/` 脱敏日志做优化 | 签名配置、权限声明 |
| 提 `proposals/*.patch` | 让补丁生效（需本人批准） |

远程改写的边界：**元宝可以写补丁、可以改配置，但「让它在这台手机上跑起来」永远隔着一次人类批准**。

## 凭据

令牌按你说的放在 Workspace 的 `.secrets/` 里，你我与软件共用一份；但它**不进本仓任何一次 commit**。运行时从设备加密配置注入，CI 侧走 Actions Secrets。实测免费私有仓不带 Secret Scanning（422），所以没有自动兜底：令牌进 commit 就永久留在 git 历史里，只能靠 `.gitignore` 和这条纪律。

## 工具调用：模型输出意图，宿主执行

Mika 不是空的：它有 `AgentLoop`、`SystemPrompt.assemble()`、`ToolRegistry`、139 个 `tools/*.md` 和 P0–P3 提示词分层。外部脑子（元宝）**看不到**这些内部工具 —— `McpTaskTools.kt` 只暴露 7 个高层工具，注释原文：「具体怎么做由手机上的 Mika 自己决定」，且「付款和确认永远不通过 MCP 批准」。

所以 `bridge/intent.go` 只做**校验**（工具白名单、参数白名单、拒收提示词/坐标/shell 字段），通过后交给 `RemoteTaskApi`；`patches/0002-tool-intent.md` 是接线设计。工具字典 `relay/protocol/mika-tools.json` 由 MCP `tools/list` 自动同步，不手抄提示词。

两套系统提示词不合并：Mika 的控制平面编译进 APK，元宝侧的宿主平面不进仓，仓里只传数据。详见 `relay/protocol/prompt-layers.md`。

## 阶段一

见 `docs/阶段一验收.md`。第一个测试不是「发一条微信」，是「停在发送前」。
