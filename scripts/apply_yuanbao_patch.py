#!/usr/bin/env python3
"""把「元宝版」焊进 Mika 上游源码：复制 5 个新 Kotlin 文件 + 5 处精确文本替换。

上游源码 clone 到 upstream/，本脚本现贴现用；同步上游时只需核对锚点。
锚点缺失即报错退出。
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

# 1b) 新文件：元宝主动插话（仓里写一句 → 直接进当前对话，不等前台刷新）
dst2 = APP / "settings/YuanbaoPush.kt"
shutil.copy(ROOT / "src/YuanbaoPush.kt", dst2)
print(f"  [ok]   {dst2.relative_to(UP)} ({dst2.stat().st_size} bytes)")

# 1c) 新文件：门铃（ntfy 长连，写仓即叮）+ 开发者日志（每 3 分钟追加上传 devlog/）
for name in ("YuanbaoBell.kt", "YuanbaoDevLog.kt"):
    d = APP / "settings" / name
    shutil.copy(ROOT / "src" / name, d)
    print(f"  [ok]   {d.relative_to(UP)} ({d.stat().st_size} bytes)")

# 1d) 新文件：对话生命周期（删对话 → 仓里全清；存活快照 → 三端对齐）
dl = APP / "settings/YuanbaoLifecycle.kt"
shutil.copy(ROOT / "src/YuanbaoLifecycle.kt", dl)
print(f"  [ok]   {dl.relative_to(UP)} ({dl.stat().st_size} bytes)")

# 1e) 新文件：入职卡正文（由 gen_invite.py 从 invite_card.md 生成，三端同源）
ic = APP / "settings/InviteCard.kt"
shutil.copy(ROOT / "src/InviteCard.kt", ic)
print(f"  [ok]   {ic.relative_to(UP)} ({ic.stat().st_size} bytes)")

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
        ensureYuanbao() // 注入内置主模型
    }""",
)

# 3) buildModel 提前返回：这条 config 不进任何 HTTP 模型适配器，直接坐进 ChatModel 槽位
patch(
    "app/src/main/java/com/wangzan101/mika/settings/ProviderModelFactory.kt",
    """internal fun ProviderStore.buildModel(cfg: ProviderConfig, apiKey: String?, endpoint: ModelEndpoint?, setup: ClientSetup): ChatModel {
    val (kind, adapterBase) = adapterFor(cfg, endpoint)""",
    """internal fun ProviderStore.buildModel(cfg: ProviderConfig, apiKey: String?, endpoint: ModelEndpoint?, setup: ClientSetup): ChatModel {
    if (cfg.providerId == YUANBAO_PROVIDER_ID) return YuanbaoRelayModel() // 中转仓驱动
    val (kind, adapterBase) = adapterFor(cfg, endpoint)""",
)

# 4) MainActivity：启动时注入 Application 引用 + 首启唯一一次 token 拦截
patch(
    "app/src/main/java/com/wangzan101/mika/ui/MainActivity.kt",
    "import com.wangzan101.mika.settings.ProviderStore\n",
    """import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.YuanbaoRuntime
import com.wangzan101.mika.settings.YuanbaoPush
import com.wangzan101.mika.settings.YuanbaoTokenScreen
import com.wangzan101.mika.settings.YuanbaoTokenStore
""",
)
patch(
    "app/src/main/java/com/wangzan101/mika/ui/MainActivity.kt",
    """        val store = ProviderStore.get(this)
        setContent {
""",
    """        YuanbaoRuntime.init(this)
        YuanbaoPush.start(this) // 元宝随时插话，不等用户打字
        val store = ProviderStore.get(this)
        val needToken = !YuanbaoTokenStore(this).ready()
        setContent {
            if (needToken) {
                YuanbaoTokenScreen(onSaved = { recreate() })
                return@setContent
            }
""",
)

# 5a) 所有「新建对话窗口」入口最终都走 newConversation()：加号、右上角、
#     侧栏、定时、分支、文件库…。id 一生成就发卡，不等用户发第一句。
patch(
    "app/src/main/java/com/wangzan101/mika/chat/ConversationStore.kt",
    """    fun newConversation(): String = UUID.randomUUID().toString()""",
    """    fun newConversation(): String = UUID.randomUUID().toString().also {
        com.wangzan101.mika.settings.YuanbaoLifecycle.onOpened(it)
    }""",
)

# 5b) 切回一个已有窗口也补一次（cardOk 按 tid 去重，不会重复弹）。
#     setCurrent 是 @Synchronized，onOpened 只往 worker 丢任务立刻返回。
patch(
    "app/src/main/java/com/wangzan101/mika/chat/ConversationStore.kt",
    """        _current.value = target
    }

    private fun readCurrent(): CurrentChat? {""",
    """        _current.value = target
        if (target is CurrentChat.Open) {
            com.wangzan101.mika.settings.YuanbaoLifecycle.onOpened(target.id)
        }
    }

    private fun readCurrent(): CurrentChat? {""",
)

# 5) 删除对话的那一刻就告诉仓：用全限定名，不改上游 import；onDeleted 内部全异步，不挡 @Synchronized
patch(
    "app/src/main/java/com/wangzan101/mika/chat/ConversationStore.kt",
    """fun delete(conversationId: String) {
        bumpArchiveVersion(conversationId)""",
    """fun delete(conversationId: String) {
        com.wangzan101.mika.settings.YuanbaoLifecycle.onDeleted(conversationId)
        bumpArchiveVersion(conversationId)""",
)

print("yuanbao patch applied OK")
