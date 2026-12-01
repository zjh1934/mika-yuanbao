# 同步 Mika 上游

本仓不复制上游源码，只锁一个 commit。升级步骤：

```bash
git remote add upstream https://github.com/wangzan101/Mika.git
git fetch upstream --depth 1
git ls-remote upstream HEAD            # 记下新 HEAD，写进本文件
```

然后：

1. 在 `patches/0001-chat-entry.md` 里核对三个签名有没有变：`ChatViewModel` 发送入口、`RemoteTaskApi` 建任务方法、`RemoteTaskLog` 回执字段；
2. 手动触发 `.github/workflows/build-apk.yml`，`ref` 填新 commit；
3. 在**备用机**上装，跑一遍 `docs/阶段一验收.md`，全过再换主用；
4. 把新 HEAD 记到本文件末尾的「已验证版本」。

## 已验证版本

| 日期 | 上游 HEAD | 说明 |
|---|---|---|
| 2026-12-01 | `834f331afdd5f4d3e063da2fb49d13a3dac8fac7` | 仅做源码核验，尚未构建 APK |

## 原则

**没坏就不升。** 每次系统大版本更新后默认假设全坏，先跑自检十项再复用。四个 APK（Mika 二开版、ChatBus、Shizuku、Termux）和一份离线文档打包装网盘，别只依赖 GitHub。
