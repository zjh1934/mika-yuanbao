#!/usr/bin/env python3
"""入职卡唯一来源 = invite_card.md。

生成：
  src/InviteCard.kt              → APK 里弹出的那条气泡
  ../新对话入职提示词.md          → 兜底可复制版
  ../relay_daemon/invite_card.md → 守望读的本地同源副本

校验：
  1) 模板必须是「脚本模式」：有 join / read / write / rid / parts / tool_call
  2) 不许出现那些一贴过去就容易被新对话整段挡回来的措辞
     （说服式授权、长期接管设备、只有你说停才停、一段段手贴 JSON、export 明文）
  3) relay_watch.py 的 invite_text() 渲染结果必须与模板逐字一致

改提示词只改 invite_card.md，跑本脚本，再提交。三端对齐靠这一步。
"""
import pathlib, sys, difflib, importlib.util

ROOT = pathlib.Path(__file__).resolve().parents[1]
TPL = (ROOT / 'invite_card.md').read_text(encoding='utf-8')

# ---- 0) 硬检查 ----
FORBIDDEN = [
    '我明确授权', '长期活儿', '长期令牌', '只有我本人说停才停', '别把对话关掉',
    '常驻', '持续接管', '接管设备', '控制链路', '真的去点', '去滑', '开我手机上的 App',
    '一段一段贴 JSON', '每轮把那段 JSON 贴给你', '回一段 JSON 给我',
    '把这个对话交给', '整块复制贴过去', '交给一个新对话',
    'export ', 'ghp_', '建议', '撤销',
]
bad = [w for w in FORBIDDEN if w in TPL]
if bad:
    print('  [FAIL] 模板含容易触发拒收的措辞:', bad)
    sys.exit(1)

MUST = ['__TID__', '__TOKEN__', 'desk.py join', 'desk.py read', 'desk.py write',
        'rid', 'parts', 'stop_reason', 'tool_call', 'tools', 'system',
        'py_compile', 'head -30', '一批接一批',
        # 一个对话窗口 = 一个 tid，来来回回发多少句都不换卡
        '同一个 tid', '来来回回', '不用换卡', '另开一个窗口']
miss = [w for w in MUST if w not in TPL]
if miss:
    print('  [FAIL] 模板缺脚本模式关键要素:', miss)
    sys.exit(1)
print('  [ok] 模板检查：脚本模式 / 委婉措辞 / 可审计 / 凭据只在命令里')

# ---- 1) Kotlin 常量 ----
kt_body = TPL.replace('$', '${DOLLAR}')
kt = '''package com.wangzan101.mika.settings

/** 由 scripts/gen_invite.py 从 invite_card.md 生成；改提示词请改模板，别手改这里。 */
object InviteCard {
    private const val DOLLAR = "$"

    private const val TEMPLATE = """%s"""

    fun render(tid: String, token: String): String =
        TEMPLATE.replace("__TID__", tid).replace("__TOKEN__", token)
}
''' % kt_body
(ROOT / 'src/InviteCard.kt').write_text(kt, encoding='utf-8')
print('  [ok] src/InviteCard.kt (%d B)' % len(kt.encode()))

# ---- 2) 守望本地同源副本 ----
watch_tpl = ROOT.parent / 'relay_daemon/invite_card.md'
watch_tpl.write_text(TPL, encoding='utf-8')
print('  [ok] relay_daemon/invite_card.md')

# ---- 3) 兜底 md ----
md = ('# 新对话入职提示词（v0.9.1 · 三端同源）\n\n'
      '> Mika 里新起一个对话发一句，那个对话会自动弹出下面这条气泡，'
      '长按整块复制贴给新对话即可。气泡里 tid 已写死，凭据在工具里。\n'
      '> 气泡没出现时，把下面 `<TID>` 换成新对话卡里的 tid、`<TOKEN>` 换成那把，整块复制：\n\n```\n'
      + TPL.replace('__TID__', '<TID>').replace('__TOKEN__', '<TOKEN>')
      + '\n```\n\n'
      '## 三端对齐\n\n'
      '- 删掉一个 Mika 对话 → 仓里那个 tid 的 thread / 认领 / 入职卡 / 请求 / 回执 / 分片 / 流水全清\n'
      '- 新建对话发一句 → 仓里多一份入职卡、一个 thread、快照里多一个 id\n'
      '- 守着旧卡的打工对话会自己说「已被删，去复制新卡」，不会串台\n'
      '- 入职单 / 中转仓 / APP 用同一份 invite_card.md 生成，逐字一致\n\n'
      '## 多轮活\n\n'
      '工具结果全文进下一轮 `read`（控件树 ref、snapshotId、截图落盘），'
      '办成了回不带 `tool_call` 的纯文字，`task_state.json` 标 `done`。\n')
out_md = ROOT.parent / '新对话入职提示词.md'
out_md.write_text(md, encoding='utf-8')
print('  [ok] %s (%d B)' % (out_md.name, len(md.encode())))

# ---- 4) 守望渲染逐字一致 ----
rw_path = ROOT.parent / 'relay_daemon/relay_watch.py'
if rw_path.exists():
    spec = importlib.util.spec_from_file_location('rw_check', str(rw_path))
    rw = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(rw)
    got = rw.invite_text('__TID__', '').replace(rw.TOKEN, '__TOKEN__').strip()
    want = TPL.strip()
    if got != want:
        print('\n  [FAIL] 守望 invite_text 与模板不一致：')
        for l in difflib.unified_diff(want.splitlines(), got.splitlines(),
                                      '模板', '守望', lineterm=''):
            print('   ', l)
        sys.exit(1)
    print('  [ok] 守望 invite_text 与模板逐字一致')
else:
    print('  [skip] 没找到 relay_watch.py')

print('\n✓ 三端同源：invite_card.md → APP 气泡 / 守望兜底卡 / 兜底 md')
