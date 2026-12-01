#!/usr/bin/env python3
"""把「元宝版」焊进 Mika 上游源码：复制 1 个新 Kotlin 文件 + 3 处精确文本替换。

上游源码一行不改地 clone 到 upstream/，本脚本现贴现用；同步上游不会冲突。
所有替换都断言原文存在，上游变了就立刻报错，绝不静默产出半截包。
"""
import pathlib
import shutil
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]
UP = ROOT / "upstream"
APP = UP / "app/src/main/java/com/wangzan101/mika"

def patch(rel, old, new):
    p = UP / rel
    s = p.read_text(encoding="utf-8")
    if new.strip() in s:
        print(f"  [skip] {rel} (already patched)")
        return
    if old not in s:
        sys.exit(f"!! ANCHOR MISSING in {rel}:\n{old[:300]}\n-- 上游改过，需人工核对后再出包")
    p.write_text(s.replace(old, new, 1), encoding="utf-8")
    print(f"  [ok]   {rel}")

# 1) 新文件：内置中转模型 + token 加密存储 + 首启一次拦截 + 主模型注入
dst = APP / "settings/YuanbaoRelay.kt"
dst.parent.mkdir(parents=True, exist_ok=True)
shutil.copy(ROOT / "src/YuanbaoRelay.kt", dst)
print(f"  [ok]   {dst.relative_to(UP)} ({dst.stat().st_size} bytes)")

# 2) ProviderStore 启动后注入内置主模型 → 「还没有能用的模型」红字消失
patch(
    "app/src/main/java/com/wangzan101/mika/settings/ProviderStore.kt",
    """    init {
        dir.mkdirs()
        load()
    }""",
    """    init {
        dir.mkdirs()
        load()
        ensureYuanbao() // 元宝版：注入内置主模型，用户不需要添加任何服务商
    }""",
)

# 3) buildModel 提前返回：这条 config 不进任何 HTTP 模型适配器，直接坐进 ChatModel 槽位
patch(
    "app/src/main/java/com/wangzan101/mika/settings/ProviderModelFactory.kt",
    """internal fun ProviderStore.buildModel(cfg: ProviderConfig, apiKey: String?, endpoint: ModelEndpoint?, setup: ClientSetup): ChatModel {
    val (kind, adapterBase) = adapterFor(cfg, endpoint)""",
    """internal fun ProviderStore.buildModel(cfg: ProviderConfig, apiKey: String?, endpoint: ModelEndpoint?, setup: ClientSetup): ChatModel {
    if (cfg.providerId == YUANBAO_PROVIDER_ID) return YuanbaoRelayModel() // 元宝版：唯一脑子
    val (kind, adapterBase) = adapterFor(cfg, endpoint)""",
)

# 4) MainActivity：启动时注入 Application 引用 + 首启唯一一次 token 拦截
patch(
    "app/src/main/java/com/wangzan101/mika/ui/MainActivity.kt",
    "import com.wangzan101.mika.settings.ProviderStore\n",
    """import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.YuanbaoRuntime
import com.wangzan101.mika.settings.YuanbaoTokenScreen
import com.wangzan101.mika.settings.YuanbaoTokenStore
""",
)
patch(
    "app/src/main/java/com/wangzan101/mika/ui/MainActivity.kt",
    """        val store = ProviderStore.get(this)
        setContent {
""",
    """        val store = ProviderStore.get(this)
        YuanbaoRuntime.init(this)
        setContent {
            // 元宝版：只在没填 token 时拦这一次；填完 recreate()，以后直接进聊天框
            if (!YuanbaoTokenStore(this@MainActivity).ready()) {
                YuanbaoTokenScreen(onSaved = { recreate() })
                return@setContent
            }
""",
)

# 5) 把「模型」设置页里误导性的「添加」按钮保留即可（用户不需要点它），
#    但注入后 configFor(Main) 已非空，红字 banner 不再出现，无需改 UI。

print("yuanbao patch applied OK")
