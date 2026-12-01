# Mika 元宝版

基于 [wangzan101/Mika](https://github.com/wangzan101/Mika)（Apache-2.0）的源码级二开。装上新包后，Mika 的模型槽位由元宝经中转仓驱动，用户只填一次 token。

## 目录

```
src/YuanbaoRelay.kt                     内置接线（唯一新增 Kotlin 文件）
scripts/apply_yuanbao_patch.py         出包时对上游源码做四处精确替换
scripts/pin_build.py                   固定包名 / 签名 / 版本号
signing/                               固定调试签名密钥
.github/workflows/build-debug.yml      CI 出包与 Release
docs/装好之后填什么.md                 用户侧操作
docs/固定包名与签名.md                 覆盖安装的依据
docs/这次改了什么.md                   当前源码状态
LICENSE / NOTICE                       上游许可证文件
```

## 上游同步

`build-debug.yml` 按固定 SHA 拉取上游，然后由 `apply_yuanbao_patch.py` 现贴现用；仓库里不存上游源码副本，同步上游时只需核对四处锚点。

## 固定标识

```
applicationId = com.wangzan101.mika
版本名        = 0.1.52-yuanbao.<构建号>
签名 SHA256   = 5B:83:90:DA:68:39:5C:8D:52:FB:B4:3C:B8:CF:E7:69:D8:C6:35:E9:BE:99:81:FF:7F:2D:02:B4:D9:CC:2D:58
```

同包名同签名 → 新版直接覆盖安装，无线调试配对、无障碍授权、App 数据都在。

## 出包

`.github/workflows/build-debug.yml` 手动触发或打 `v*` tag，构建完成后 APK 与 `.sha256` 挂到 Releases。仓库公开，下载无需登录。
