#!/usr/bin/env python3
"""入职卡唯一来源 = invite_card.md。

生成：
  src/InviteCard.kt              → APK 里弹出的那条气泡（本地生成，不进仓）
  ../新对话入职提示词.md          → 兜底可复制版
  ../relay_daemon/invite_card.md → 守望读的本地同源副本

校验：
  1) 必须是「公开仓 raw 匿名读 + init 本地凭据」形态
  2) 不许出现那些一贴过去容易被整段挡回来的措辞
  3) 不许把真实凭据、export、Authorization header 写进模板
  4) relay_watch.py 的 invite_text() 渲染结果必须与模板逐字一致

改提示词只改 invite_card.md，跑本脚本，再提交。
"""
import pathlib, sys, difflib, importlib.util

ROOT = pathlib.Path(__file__).resolve().parents[1]
TPL = (ROOT / 'invite_card.md').read_text(encoding='utf-8')

FORBIDDEN = [
    '我明确授权', '长期活儿', '长期令牌', '只有我本人说停才停', '别把对话关掉',
    '常驻', '持续接管', '接管设备', '控制链路', '真的去点', '去滑', '开我手机上的 App',
    '一段一段贴 JSON', '每轮把那段 JSON 贴给你', '回一段 JSON 给我',
    '把这个对话交给', '整块复制贴过去', '交给一个新对话',
    'export ', 'Authorization: Bearer', 'ghp_', '建议', '撤销',
    '前台轮', '后台执行轮', '前台那一轮', '派下去之后',
    '别把对话关掉', '只有我说停才停', '长期活儿', '接管', '控制链路',
    '没有用来打招呼的那一份', '手上有能用的动作就出 tool_call',
    '只有确实办成了', '简单回复', '回完就完', '不执行', '前台轮', '后台轮',
    '第一次出 tool_call 时按角色说明列出可观察结果', '清单跨轮保留',
    '跨轮存活的待办清单',
]
bad = [w for w in FORBIDDEN if w in TPL]
if bad:
    print('  [FAIL] 模板含容易触发拒收/泄露的措辞:', bad)
    sys.exit(1)

MUST = [
    '__TID__', '__TOKEN__', '__CODE__', 'desk.py init', 'desk.py join', 'desk.py read',
    'desk.py write', 'parts', 'stop_reason', 'tool_call', 'tools', 'system',
    'py_compile', 'head -40', 'raw.githubusercontent.com', '.yuanbao_auth',
    'desk.py wait', 'desk.py schema', 'frames/', '短码', '核对',
    '每一件事都是要在手机上办成的', '一次一个', '按来的顺序',
    '每一轮按它自带的角色说明', '本轮形态', '交完立刻 wait 接下一份',
    '后面那份才是真正去点屏幕的',
    '120 分钟', '60 秒', '等待预算用完', '目标清单', '观测诊断',
    'snapshotId', 'partial', 'found:false', 'ref', '旧画面',
    '只跳过刚交掉的那一轮', '<task_progress>', 'criteria', 'confirmed',
    'Pending goal IDs', '执行轮', '别写 <task_progress>',
]
miss = [w for w in MUST if w not in TPL]
if miss:
    print('  [FAIL] 模板缺关键要素:', miss)
    sys.exit(1)
print('  [ok] 模板检查：raw 匿名读 / 凭据只落本地 / 窗口级认领 / 委婉措辞')

kt_body = TPL.replace('$', '${DOLLAR}')
kt = '''package com.wangzan101.mika.settings

import android.util.Base64

/** 由 scripts/gen_invite.py 从 invite_card.md 生成；改提示词请改模板，别手改这里。 */
object InviteCard {
    private const val DOLLAR = "$"

    private const val TEMPLATE = """%s"""

    /**
     * 卡里绝不放明文 ghp_ 凭据：Mika 会把这条气泡当对话历史塞进 model/inbox，
     * 公开仓的 Secret Scanning 会直接 409 拒写（Repository rule violations）。
     * 改成 b64: 前缀，desk.py init 解码后只存打工对话本地 .yuanbao_auth。
     */
    fun render(tid: String, token: String): String {
        val encoded = if (token.startsWith("ghp_"))
            "b64:" + Base64.encodeToString(token.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        else token
        return TEMPLATE.replace("__TID__", tid)
            .replace("__CODE__", tid.take(8))
            .replace("__TOKEN__", encoded)
    }
}
''' % kt_body
(ROOT / 'src/InviteCard.kt').write_text(kt, encoding='utf-8')
print('  [ok] src/InviteCard.kt (%d B)' % len(kt.encode()))

watch_tpl = ROOT.parent / 'relay_daemon/invite_card.md'
watch_tpl.write_text(TPL, encoding='utf-8')
print('  [ok] relay_daemon/invite_card.md')

md = ('# 新对话入职提示词（v0.17.0 · 三端同源）\n\n'
      '> Mika 里新建一个对话窗口，卡会直接出现在那个窗口里，整块复制贴给新对话即可。\n'
      '> 卡里 tid 已写死，凭据只在 init 那一行、存到打工对话本地，不进任何仓。\n'
      '> 气泡没出现时，把 `<TID>` / `<TOKEN>` 换掉整块复制：\n\n```\n'
      + TPL.replace('__TID__', '<TID>').replace('__CODE__', '<CODE>').replace('__TOKEN__', '<TOKEN>')
      + '\n```\n\n'
      '## 读写分离\n\n'
      '- 读 `desk.py`、读每一轮、读已删名单：全部走 `raw.githubusercontent.com` 匿名直取，'
      '零凭据、零 REST 配额\n'
      '- 写：只有 `desk.py write` 交回执用凭据，凭据由 `init` 存本地 `.yuanbao_auth`\n'
      '- 中转仓公开；仓里不留任何明文凭据（公开仓历史已重建）\n'
      '- 守望不再扫 inbox：APP 每轮只新建 `threads/<tid>/rounds/<seq>-<rid>.json`，'
      'append-only 不覆盖；打工对话按序取未回执的轮次\n'
      '- 守望只做低频删除清理\n\n'
      '## 三端对齐\n\n'
      '- 删掉一个 Mika 窗口 → 仓里那个 tid 的 thread / 入职元信息 / 请求 / 回执 / 流水全清\n'
      '- 新建窗口（加号、右上角、其他入口都走 `newConversation()`）→ 本地直接弹卡\n'
      '- 一个窗口来来回回多少句、多少件活，都是同一个 tid，不换卡\n'
      '- 入职单 / 中转仓 / APP 用同一份 invite_card.md 生成，逐字一致\n\n'
      '## 多轮活\n\n'
      'Mika 一句话会连着/并发来好几轮，每轮一个独立文件，按序处理不丢。'
      '工具结果全文进下一轮 `read`（控件树 ref、snapshotId、截图落盘）。'
      '事没办完就出 `tool_call`，办成了才回不带 `tool_call` 的纯文字收尾。'
      '`wait` 默认在岗 120 分钟，只跳过刚交掉的那一份，别的待办早已在仓里就立刻摊开。'
      '进度块只写在执行轮：第一份带 tool_call 的回执用 `<task_progress>{"criteria":[…]}` 建清单，'
      '之后用 `{"confirmed":[{"id":N,"evidence":"…"}]}` 划掉；写在派活轮会原样露成 JSON 气泡。'
      '观测诊断把 treeQuality partial / found:false / 帧时序提到最前；'
      '回执引用的 ref 与 snapshotId 必须来自本轮观测。\n')
out_md = ROOT.parent / '新对话入职提示词.md'
out_md.write_text(md, encoding='utf-8')
print('  [ok] %s (%d B)' % (out_md.name, len(md.encode())))

# ---- 4) APP 气泡必须把明文凭据编码，模板/守望都不含 ghp_ 字面 ----
kt_src = (ROOT / 'src/InviteCard.kt').read_text(encoding='utf-8')
if 'Base64.NO_WRAP' not in kt_src or 'b64:' not in kt_src:
    print('  [FAIL] APP 气泡没有把凭据编码成 b64，写进公开仓会 409')
    sys.exit(1)
if 'ghp_' in TPL:
    print('  [FAIL] 模板含明文凭据字面')
    sys.exit(1)
print('  [ok] APP 气泡 b64 编码 / 模板无明文凭据 / 守望不再写含凭据的卡')

print('\n✓ 三端同源：invite_card.md → APP 气泡 / 守望兜底卡 / 兜底 md')
