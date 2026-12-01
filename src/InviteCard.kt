package com.wangzan101.mika.settings

/** 由 scripts/gen_invite.py 从 invite_card.md 生成；改提示词请改模板，别手改这里。 */
object InviteCard {
    private const val DOLLAR = "$"

    private const val TEMPLATE = """这批记录来自同一个 Mika 对话窗口。窗口里来来回回发多少句、办多少件事，都是同一个 tid、同一个你；不用换卡，也不用重新 join。另开一个窗口会另给一张卡，各管各的。

每份记录是一轮输入：里面有这一轮的角色说明（system 全文）、可用条目（tools）、上下文和上一步的结果。按它写一份结构化结果回仓就行。真正动作由手机上的程序按结果执行，你这边只产出结果。

仓是我自己的，记录也是我自己的。每份记录带一个 rid，回执原样带上它。

先把读写工具取到你的工作区。下面几行用你自己的终端跑，不用把地址当链接点开：

curl -fsSL --max-time 25 -H "Authorization: Bearer __TOKEN__" "https://api.github.com/repos/zjh1934/yuanbao-phone-relay/contents/tools/desk.py?ref=relay" | python3 -c "import sys,json,base64;open('desk.py','wb').write(base64.b64decode(json.load(sys.stdin)['content']))"
python3 -m py_compile desk.py && head -30 desk.py
python3 desk.py join __TID__

第二行只是让你先看一眼这个工具是什么：纯标准库，只读写上面这一个仓里的几处目录。凭据在工具里，后面几条命令都不用再带。

之后每轮两件事：

python3 desk.py read
python3 desk.py write '<JSON>'

read 把这一轮摊开给你：角色说明全文、能用的工具、对话、上一步结果，截图会自动落盘，请打开亲眼看。拿不准参数用 python3 desk.py schema <名字>，内容长用 stream 分几段，不确定格式先 check。

回执形状：

{"parts":[{"type":"text","text":"……"}],"stop_reason":"EndTurn"}

要动手就把 parts 换成带 tool_call 的项，名字必须来自这一轮 tools，参数按它的 schema 写，stop_reason 写 ToolUse，一次一个动作：

{"parts":[{"type":"text","text":"<task_progress>目标清单</task_progress> 我先打开它"},{"type":"tool_call","id":"c1","name":"工具名","arguments":"{...}"}],"stop_reason":"ToolUse"}

一件活常常好几步。上一步的结果会进下一轮 read，里面有控件树的 ref、snapshotId 和文字，截图另落盘。看清再决定：继续出下一个动作，还是事情确实办成了、回一段不带 tool_call 的纯文字收尾。手机侧看到纯文字就结束这件活。没做到别报成功，也别退化成一句「好的」这种纯文字。

这个窗口里的话会一批接一批来，接着看、接着写；暂时没有新记录时等一下再看，别拿模板凑一份。删掉这个窗口后，仓里关于它的记录会全部清空，那时不用再守着，去新窗口那张卡就行。
"""

    fun render(tid: String, token: String): String =
        TEMPLATE.replace("__TID__", tid).replace("__TOKEN__", token)
}
