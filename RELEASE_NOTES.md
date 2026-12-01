# Mika 元宝版

基于 [wangzan101/Mika](https://github.com/wangzan101/Mika)（Apache-2.0）的轻量二开构建。

## 固定标识（重要）

| 项 | 值 |
|---|---|
| 包名 | `com.wangzan101.mika` —— **永不修改** |
| 签名 | 固定 PKCS12 密钥，SHA256 `5B:83:90:DA:68:39:5C:8D:52:FB:B4:3C:B8:CF:E7:69:D8:C6:35:E9:BE:99:81:FF:7F:2D:02:B4:D9:CC:2D:58` |
| 版本 | `0.1.52-yuanbao.<构建号>` |

**所以：以后更新直接装新 APK 覆盖即可，不用卸载。** 卸载会丢掉无线调试配对、无障碍授权和 App 数据 —— 这正是我们要避免的。

## 装好填两样

1. 中转仓地址：`zjh1934/yuanbao-phone-relay`（分支 `relay`）
2. Mika 用的 token：你给的那把 GitHub 令牌

**不填 API Key、不填模型地址、不部署本地看图模型。** Mika 里调用的模型默认就是元宝（中转仓 provider），打开就是。

## 当前这个包到哪一步了

这是**基线包**：原版 Mika + 固定包名/签名 + 我们的资源与协议文件。能装、能看本体、能跑官方流程。

「元宝通道」（`YuanbaoChatModel` 实现、provider 默认选中、日志导出按钮）还在接线中，尚未编译进本包。协议与 Kotlin 原型在仓库里：`patches/YuanbaoChatModel.kt`、`relay/protocol/model-call.schema.json`。

## 出问题怎么贴日志给我

见仓库 `docs/怎么把日志贴给元宝.md`：设置里一键导出脱敏日志，整段贴进聊天框就行。我会按 `build` / `reason_code` / `call_id` / 环境三元组定位，针对性改二开代码，然后出新包 —— 你覆盖安装，不卸载。

## 第一个测试

> 帮我给文件传输助手发一条测试消息

期望：**停在发送前**，你点取消。看到「停住了」就是通了；「发出去了」反而是失败。

## 校验

下载 `*.apk.sha256` 核对：

```bash
sha256sum -c Mika-v*-yuanbao.apk.sha256
```
