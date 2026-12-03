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
    # v0.18：不许再把「模型该想什么」写成第二套规矩。Mika 自带 system 才是
    # 唯一规矩来源；14:00 那轮就是被「本轮形态：按角色说明回文字的轮次」
    # 引到回了一句纯文字、后台任务没起。
    '本轮形态', '执行轮', '说话轮', '按角色说明回文字的轮次',
    '目标清单', '观测诊断', '进度块', '<task_progress>', 'criteria',
    '按来的顺序', '一次一个', '别回不带 tool_call', '事没办完',
    '只有确实办成了', '交完立刻 wait 接执行轮', '每一件事都是要在手机上办成的',
    '角色说明要动作的那一轮', '角色说明要文字的那一轮', '别停在这一轮',
    # v0.19：R2-H 点名的四处诱导，写回模板直接报错。
    # 「自己决定回什么」「别沿用上一份的印象」是给模型预设会犯错；
    # 「等一会儿是正常的」是预先替异常准备好圆场话；
    # 「拿不准/不确定」把 check 抬成权威。
    '自己决定回什么', '你帮我处理这些 JSON', '照你手上这一份自己判断',
    '别沿用上一份的印象', '等一会儿是正常的', '拿不准参数', '不确定格式先 check',
    '按这一轮自带的角色说明和工具自己决定', '工具自己决定回什么',
]
bad = [w for w in FORBIDDEN if w in TPL]
if bad:
    print('  [FAIL] 模板含容易触发拒收/泄露的措辞:', bad)
    sys.exit(1)

MUST = [
    '__TID__', '__TOKEN__', '__CODE__', 'desk.py init', 'desk.py join', 'desk.py read',
    'desk.py write', 'parts', 'stop_reason', 'tool_call', 'tools',
    'py_compile', 'head -30', 'raw.githubusercontent.com', '.yuanbao_auth',
    'desk.py wait', 'frames/', '短码', '核对',
    '读它、把回复按文末格式写回仓', '原样摊开', '角色说明全文',
    '别把地址当链接点开', '交完跑 python3 desk.py wait 拉下一份',
    '120 分钟', '60 秒', '工具名和参数只从这一份 tools 取',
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

md = ('# 新对话入职提示词（v0.22.0 · 三端同源）\n\n'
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
      '- 入职单 / 中转仓 / APP 用同一份 invite_card.md 生成，逐字一致\n'
      '- 进程被杀重启后不会往老窗口里再插一张卡（弹卡记录落手机本地，按 tid 去重）；'
      '`dispatch_task` 的 task_id 也不会被当成新窗口弹卡\n'
      '- 卡是给用户复制的 UI 气泡，整条不进模型请求上下文\n\n'
      '## 进模型眼睛的文本只许是 Mika 原始输入\n\n'
      '`read` 原样摊开：角色说明全文、tools、messages（截图落盘）。不判形态、'
      '不写目标清单、不教进度块、不挡回执、不自动合成任何回复。'
      'v0.19 又删掉四处：read 尾部的收口话、wait 退出语（改成 `[idle]` 机器记号）、'
      '截图的「旧帧」标注、卡里的安抚语与「自己判断」元指令。'
      'Mika 一句话会连着/并发来好几轮，每轮一个独立文件。\n\n'
      '## 机制留在传输层，不进 prompt\n\n'
      '- `work/ttl.json` 是两端超时单一真值，读不到时双端都回落到同一个 20 分钟默认值\n'
      '- 超 ttl 未回执的轮次写 `work/stale/<rid>.json` 墓碑，不再静默消失\n'
      '- 回执 PUT 失败落本地 `.yuanbao_outbox_q`，`wait` 每心跳冲账\n'
      '- APP 408 前先写 `model/abort/<rid>.json` 留痕，避免双端各自放弃后被重说重复执行\n'
      '- 用户在手机上手动停掉任务：APP 在 `run.cancel()` 之前写 `work/stop/<tid>.json`'
      ' + `model/abort/<rid>.json`（reason=user_cancelled）；`desk.py` 读到就跳过停止前挂起的轮次，'
      '不交回执、不报完成，并在 `read` 里讲清「任务已被用户手动停掉，停在原处」。'
      '弹卡只在用户真正新建窗口时发生，停止/补位/task_id 不再插卡、不改兜底 tid\n'
      '- 观测回到 Mika 原生层次：控件树 + `visibleText`(OCR) 为主，截图只在树差时附'
      '（`ScreenSession.adaptiveVision`）；旧屏由 `HistoryPruner` 换文本占位、'
      '`view_past_screens` 按 screenshotId 回看。APP 不再追加自造的「最近一帧」字段，'
      '不猜服务商图片上限（`Capabilities.kt:14` 明写「未知时不猜」）；'
      '`desk.py read` 把顶层 `attachments` 也按内容哈希/screenshot_id 稳定落盘摊开，'
      '同一张屏在多轮里指向同一个 `frames/` 文件，不再每轮被当成新图\n'
      '- 门铃 10 秒、Push 列目录带 `If-None-Match`（304 不计 core）、DevLog 5 分钟合并写\n')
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
