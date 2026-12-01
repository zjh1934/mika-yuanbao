#!/usr/bin/env python3
"""固定包名/签名/版本 —— 出包前 patch 上游 app/build.gradle.kts。

不修改上游源码仓库；每次 CI 拉固定 SHA 后现贴现用，同步上游不会冲突。
"""
import os
import re

p = os.environ.get("GRADLE_FILE", "upstream/app/build.gradle.kts")
s = open(p, encoding="utf-8").read()
n = int(os.environ.get("RUN_NO", "1"))

# 1) 固定 applicationId：沿用上游，永不修改。
#    改包名会让覆盖安装失败，且上游存在硬编码包名 / FileProvider authority 的风险。
assert 'applicationId = "com.wangzan101.mika"' in s, \
    "upstream applicationId changed - review before pinning"
s = s.replace(
    'applicationId = "com.wangzan101.mika"',
    'applicationId = "com.wangzan101.mika" // PINNED: 元宝版固定包名，永不修改（覆盖安装前提）',
    1,
)

# 2) 固定签名：不用 AGP 每次 runner 新生成的 debug.keystore
injected = """
// ---- yuanbao: 固定签名（覆盖安装不卸载、不丢数据） ----
val yuanbaoSigning = java.util.Properties().apply {
    rootProject.file("signing/keystore.properties").inputStream().use { load(it) }
}
"""
s = s.replace("android {\n", injected + "\nandroid {\n", 1)
s = s.replace("android {\n", """android {
    signingConfigs {
        create("yuanbao") {
            storeFile = rootProject.file(yuanbaoSigning.getProperty("storeFile"))
            storePassword = yuanbaoSigning.getProperty("storePassword")
            keyAlias = yuanbaoSigning.getProperty("keyAlias")
            keyPassword = yuanbaoSigning.getProperty("keyPassword")
            storeType = yuanbaoSigning.getProperty("storeType")
        }
    }
""", 1)
s = s.replace(
    "buildTypes {\n",
    'buildTypes {\n        getByName("debug") { signingConfig = signingConfigs.getByName("yuanbao") }\n',
    1,
)

# 3) 版本：versionCode 单调递增，versionName 带 -yuanbao.N 便于关于页识别
s = re.sub(r"versionCode = \d+", f"versionCode = {10000 + n}", s, count=1)
s = re.sub(r'versionName = "[^"]+"', f'versionName = "0.1.52-yuanbao.{n}"', s, count=1)

open(p, "w", encoding="utf-8").write(s)
print("pinned: applicationId=com.wangzan101.mika, signing=yuanbao, "
      f"versionCode={10000 + n}, versionName=0.1.52-yuanbao.{n}")
for line in s.splitlines():
    if "PINNED" in line or "versionCode =" in line or "versionName =" in line:
        print("  ", line.strip())
