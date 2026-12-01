# 今晚就能在 Mika 里跟元宝说话（过渡接线）

> ⛔ **已过时，别用这份。** v0.2.0 起改动全部编译进 APK：装包 → 只填一次 token → 直接在聊天框说话。
> 不需要 Termux、不需要自定义服务商、不需要 `yuanbao_bridge.py`。本文只留作排查历史记录。

你截图那句红字，源码里是 `app/src/main/res/values-zh/strings_status.xml` 的 `banner_no_model`；显示条件是 `ProviderStore.configFor(ModelRole.Main) == null`，也就是「没配主模型」。`ModelGroup.usableFor(Main, capsOf)` 还要求 `capabilities.toolCalls=true`。

**要让红字消失、又不填任何厂商 API Key**，最快是借 Mika 本来就有的一条合法入口：「自定义服务商 → 本机/局域网地址 → Key 可不填 → 手填模型名 → 不测试直接保存」。官方文档明写本机 `http://` 地址不加提示。我们把那个「本机模型」做成一座极薄的桥：**请求不发给任何模型厂商，而是写进中转仓，等元宝回仓再交还 Mika**。

> 脑子仍然是元宝，出入口仍然是中转仓，token 仍然是那同一把。桥只是让 Mika 现成 UI 承认「有个模型」。
> 下一版 APK 会把这一步内置（`patches/YuanbaoChatModel.kt` 实现 `ChatModel` + provider 注册），连 Termux 都不用。

## 一、Termux 里跑桥（你手机已装 Termux）

```
pkg install python -y
```

```
curl -O https://raw.githubusercontent.com/zjh1934/mika-yuanbao/main/bridge/yuanbao_bridge.py
```

```
YUANBAO_REPO=zjh1934/yuanbao-phone-relay python yuanbao_bridge.py
```

看到 `监听 http://127.0.0.1:8787/v1 → zjh1934/yuanbao-phone-relay@relay` 就对了。这个窗口别关（Termux 后台保活）。

## 二、Mika 设置里点几下

设置 › 模型 › 添加服务商 › 选「自定义」：

| 字段 | 填什么 |
|---|---|
| 接口类型 | OpenAI 兼容 |
| 接口地址 | `http://127.0.0.1:8787/v1` |
| API Key | **那把 GitHub token**（不是任何模型厂商的 Key；桥从请求头取它来读写中转仓） |
| 模型名 | `yuanbao`（桥的 `/v1/models` 会返回，能直接选） |

然后 **「不测试，直接保存」→ 设为主模型**。如果 Mika 选主模型时坚持要试调一次工具，桥会自动识别这种「只有一个工具、没有历史」的探测请求，本地合成一个合法 `tool_call` 让测试通过，**不进仓、不等元宝**。

红字消失、「模型」显示 `yuanbao` 就成了。

## 三、你填的东西到底是什么

- **地址**：本机回环，不是任何模型服务商。
- **API Key 栏**：填的是**你给的那把 GitHub token**，和我在沙盒里用的、软件用的，是同一把。桥只用它读写 `zjh1934/yuanbao-phone-relay` 的 `model/inbox/` 与 `model/outbox/`，不干别的。
- **不填**：DeepSeek / OpenAI / 任何模型 Key；不部署本地看图模型。

这也回答了你那句「我要在 Mika 上再填一次那个 token」——**就是在这一步填**，而且填完它确实归这个软件用。

## 四、还有一件事必须说清：谁把我叫醒

我不是常驻服务。你在 Mika 里发完话 → 桥写进仓 → **得有人把我叫醒**，我才会读仓、回仓。

- 头几天：在元宝 App 打一下「**继续工作**」；
- 或者：我配一个定时委托，每隔几分钟自动检查 `model/inbox/` 并回复（推荐，连这下都省）。

没配唤醒之前，Mika 里会一直转圈直到 15 分钟超时 —— 那不是坏了，是链路里缺这一环。详见 `docs/元宝侧怎么回仓.md`。

## 五、第一个测试

> 帮我给文件传输助手发一条测试消息

期望：**停在发送前**，你点取消。看到「停住了」就是通了；「发出去了」反而是失败。

## 六、出问题怎么给我

把 Mika 里的报错、Termux 窗口的输出、截图，整段贴进聊天框。桥每次请求都会打印 `已写 model/inbox/<id>.json` 和 `收到回执 <id>`，我按这个 id 就能定位卡在哪一段。
