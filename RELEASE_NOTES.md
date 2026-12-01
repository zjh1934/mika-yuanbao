# Mika 元宝版 v0.2.0

**装上新包 → 只拦你一次（填那把 GitHub token）→ 以后直接在 Mika 聊天框里使唤元宝。**

不填 API Key、不配模型地址、不装 Termux、不加自定义服务商、不部署本地看图模型。改动全部编译进 APK 了。

## 这次改了什么（真改了上游代码）

| 改动 | 位置 |
|---|---|
| `YuanbaoRelay.kt` 新增 | 实现 `ChatModel`，把 `complete()` 的入参写 `model/inbox/`、挂起等元宝回 `model/outbox/`、还原成 `ModelReply` 交还 Agent Loop |
| `ProviderStore.init` | 启动后注入内置主模型「元宝（中转仓）」→ 截图里那句红字「还没有能用的模型」自动消失 |
| `ProviderModelFactory.buildModel` | 这条 config 提前返回，不进任何 HTTP 模型适配器 —— 元宝直接坐在模型槽位里 |
| `MainActivity` | 首启唯一一次拦截：没 token 弹一个输入框，填完 `recreate()`，以后再也不拦 |

聊天和干活是**同一次 `complete()`**。高频点击由 Mika 现成的 `do_steps`（≤20 步）/ `do_each` 本地执行，旁支问询由确定性代码固定应答 —— 全程只有元宝一个脑子。

## 装

直接覆盖安装，**不用卸载**（包名 `com.wangzan101.mika` + 固定签名，v0.1.x 用户直接装即可，不丢无障碍授权与配对）。

打开后只会看到一次：

> **连接到元宝** —— 填一次中转仓的 GitHub token → 保存并开始

填完就进正常 Mika 界面，模型栏显示「元宝（中转仓）」，直接打字。

## token 存哪

`YuanbaoTokenStore` 用 Mika 现成的 `KeystoreKeyCipher`（AES/GCM，密钥在 AndroidKeyStore，卸载即失效），写到本机 `yuanbao-token.bin`。**不进仓库、不进日志、不进任何 commit**。和我在沙盒里用的是同一把；你只是在 App 里再填一次让它自己拿到。

## 固定标识（以后每次更新都覆盖，不卸载）

```
applicationId = com.wangzan101.mika
签名 SHA256   = 5B:83:90:DA:68:39:5C:8D:52:FB:B4:3C:B8:CF:E7:69:D8:C6:35:E9:BE:99:81:FF:7F:2D:02:B4:D9:CC:2D:58
版本名        = 0.1.52-yuanbao.N
```

## 唯一还没在 APK 里解决的一环

我不是常驻服务。你在 Mika 里发完话 → 请求进中转仓 → **得有人把我叫醒**我才会读仓、回仓。头几天在元宝 App 打一下「继续工作」，或者我给你配定时自动检仓。这是链路外的一环，不是 App 的配置项；不需要你动手机。

## 第一个测试

> 帮我给文件传输助手发一条测试消息

期望：**停在发送前**，你点取消。看到「停住了」就是通了；「发出去了」反而是失败。

## 出问题

Mika 里的报错、截图、使用感受，整段贴进聊天框。我按 `build` / `reason_code` / `call_id` 定位，改代码 → CI 出新包 → 你覆盖安装。
