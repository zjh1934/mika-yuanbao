#!/usr/bin/env python3
"""Mika 打工台客户端 —— 给一个零上下文、但**持续在岗**的新对话用。

只用 Python 标准库，不装任何东西，不需要懂 GitHub API，不需要读工程文档。

    python3 desk.py read                  # 看当前这一轮（集中入口），并认领它
    python3 desk.py schema <工具名>      # 按需查某一个工具的参数
    python3 desk.py stream '一段话'      # 复杂任务分多段：边写边显示，先不收尾
    python3 desk.py check '<JSON>'       # 只校验不提交
    python3 desk.py write '<JSON>'       # 收尾这一轮（整条回执；有 stream 时自动补 final）
    python3 desk.py say '……'             # 主动插一句话给用户
    python3 desk.py daemon               # 常驻：后台一直盯着新轮次，直到 work/STOP.json 才停

**你不是计件工。** 交完一轮继续在岗等下一轮：Mika 每步工具结果回来会开新的 rid，
守望自动把它顶成下一轮。一个复杂任务本来就是多轮、多段、多回执。
只有元宝这边显式写 work/STOP.json 才停；守望进程永不退出。

`read` 记下认领凭证，`write` 核对它，换轮就拒 —— 防止把这句回给别的轮。

凭据从环境变量 YUANBAO_TOKEN 读，不写进任何文件、不进仓。
所有「该怎么做」的规矩都在 work/next_round.json 自带的 system 字段里 ——
那是 Mika 自己写给模型的，本脚本只负责搬文件，不解释、不追加规矩。

下载（私有仓主路径，即时最新；公开仓备用，偶发慢、可能滞后）：

    curl -fsSL --max-time 25 -H "Authorization: Bearer $YUANBAO_TOKEN" \
      "https://api.github.com/repos/zjh1934/yuanbao-phone-relay/contents/tools/desk.py?ref=relay" \
      | python3 -c "import sys,json,base64;open('desk.py','wb').write(base64.b64decode(json.load(sys.stdin)['content']))"

    curl -fsSL --max-time 20 --retry 2 -o desk.py \
      https://raw.githubusercontent.com/zjh1934/mika-yuanbao/main/tools/desk.py
"""
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.request

REPO = "zjh1934/yuanbao-phone-relay"
BRANCH = "relay"
NEXT = "work/next_round.json"
CUR = ".desk_current.json"          # 本地认领凭证：read 认领，write 核对
ANSWERS = "work/answers"
STREAM = "work/stream"
LIVE = "work/live.md"
STOP = "work/STOP.json"
PUSH = "push"
TOKEN = os.environ.get("YUANBAO_TOKEN", "").strip()
API = "https://api.github.com/repos/%s/contents" % REPO


def req(path, method="GET", body=None, etag=None):
    url = "%s/%s" % (API, path)
    if method == "GET":
        url += "?ref=%s&_=%d" % (BRANCH, int(time.time() * 1000))
    headers = {
        "Authorization": "Bearer " + TOKEN,
        "Accept": "application/vnd.github+json",
        "User-Agent": "mika-desk",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    if etag:
        headers["If-None-Match"] = etag
    if body is not None:
        headers["Content-Type"] = "application/json"
    r = urllib.request.Request(
        url, data=json.dumps(body).encode() if body is not None else None,
        method=method, headers=headers,
    )
    try:
        with urllib.request.urlopen(r, timeout=45) as resp:
            raw = resp.read()
            return resp.status, (json.loads(raw) if raw else {}), resp.headers
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read()), e.headers
        except Exception:
            return e.code, {}, e.headers
    except Exception as e:
        return -1, {"message": str(e)}, {}


def text_of(path):
    c, m, _ = req(path)
    if c != 200 or not isinstance(m, dict):
        return None
    try:
        return base64.b64decode(m.get("content", "")).decode("utf-8")
    except Exception:
        return None


def put_new(path, text, msg):
    c, m, _ = req(path)
    if c == 200:
        return False, "已经写过了，别重复交（%s）" % path
    body = {"message": msg, "content": base64.b64encode(text.encode()).decode(),
            "branch": BRANCH}
    c2, _, _ = req(path, "PUT", body)
    if c2 in (200, 201):
        return True, "已送达"
    if c2 in (409, 422):
        return False, "并发写冲突，稍等一秒再交一次"
    return False, "没送达，HTTP %s" % c2


def load_round(fresh=True):
    """fresh=True 读仓里的权威版本；fresh=False 读本地认领的那一份（不联网）。"""
    if not fresh and os.path.exists(CUR):
        try:
            return json.load(open(CUR, encoding="utf-8"))
        except Exception:
            pass
    t = text_of(NEXT)
    if not t:
        return None
    try:
        return json.loads(t)
    except Exception:
        return None


def claim(round_obj):
    json.dump(round_obj, open(CUR, "w", encoding="utf-8"),
              ensure_ascii=False, indent=2)


def cmd_read():
    r = load_round()
    if not r or not r.get("rid"):
        print("现在没有活。直接结束这一轮，不用等、不用找别的文件。")
        return
    claim(r)      # 认领：write 时会回来核对，防止期间换了轮次
    print("=" * 60)
    print("这一轮要回的请求 id：%s" % r["rid"])
    print("同一件活的第 %s 轮 · 后面还排着 %s 条（工具结果回来会再开新轮）"
          % (r.get("task_step", "?"), r.get("pending_count", 0)))
    print("状态：在岗，交完继续等下一轮，不结束对话")
    print("=" * 60)
    print("\n【规矩全文 —— 照它来，别自己另加规矩】\n")
    print(r.get("system", ""))
    print("\n【这一轮你能用的工具】（%s 个）" % len(r.get("tools", [])))
    for t in r.get("tools", []):
        d = (t.get("description") or "").replace("\n", " ")[:110]
        print("  - %-28s %s" % (t.get("name", ""), d))
    print("\n  要写某个工具的参数时：python3 desk.py schema <工具名>")
    print("\n【用户这一句】\n%s" % r.get("user", ""))
    print("\n【最近的对话】")
    for m in r.get("messages", [])[-8:]:
        parts = []
        for p in m.get("parts", []):
            k = p.get("type")
            if k == "text":
                parts.append("文字:" + (p.get("text") or "")[:260])
            elif k == "tool_call":
                parts.append("工具调用:%s %s" % (p.get("name"), (p.get("arguments") or "")[:160]))
            elif k == "tool_result":
                parts.append("工具结果:" + (p.get("content") or "")[:200])
            elif k == "image":
                parts.append("[图片，已落盘，见下方]")
        print("  [%s] %s" % (m.get("role"), " | ".join(parts)))

    # 屏幕截图在 messages 的 image part 里，不在 attachments。落盘给模型亲眼看。
    os.makedirs("frames", exist_ok=True)
    n = 0
    for mi, m in enumerate(r.get("messages", [])):
        for pi, p in enumerate(m.get("parts", [])):
            if p.get("type") == "image" and p.get("base64"):
                ext = ".png" if "png" in (p.get("mime") or "") else ".jpg"
                fn = "frames/round_%s_%s%s" % (r["rid"][:8], n, ext)
                try:
                    open(fn, "wb").write(base64.b64decode(p["base64"]))
                    print("\n  🖼 图片已落盘：%s  (%sx%s) —— 请打开亲眼看，再描述"
                          % (os.path.abspath(fn), p.get("w", "?"), p.get("h", "?")))
                    n += 1
                except Exception as e:
                    print("  图片落盘失败", e)

    print("\n【交回执的格式】")
    print(json.dumps(r.get("output_shape", {}), ensure_ascii=False, indent=2))
    for ex in r.get("output_examples", []):
        print("\n  例子（%s）：\n  %s" % (ex.get("when", ""), ex.get("json", "")))
    print("\n【交差命令】")
    print("  整条收尾： python3 desk.py write '<上面那种 JSON>'")
    print("  内容长就分多段： python3 desk.py stream '第一段' → stream '第二段' → write 收尾")
    print("  不确定格式： python3 desk.py check '<JSON>'（只校验不提交）")
    print("\n这是同一件活的第 %s 轮。交完**继续在岗**，守望会自动把下一轮顶上来；"
          % r.get("task_step", "?"))
    print("只有元宝这边写 work/STOP.json 才停。想不出来就先不写，别拿模板凑一句。")


def cmd_schema(name):
    r = load_round(fresh=False)
    if not r or not r.get("rid"):
        print("先 read 认领这一轮")
        return
    for t in r.get("tools", []):
        if t.get("name") == name:
            print(json.dumps(t.get("schema") or t.get("parametersJsonSchema") or {},
                             ensure_ascii=False, indent=2))
            return
    print("这一轮没有叫 %s 的工具。可用的：%s"
          % (name, [t.get("name") for t in r.get("tools", [])]))


def cmd_write(payload, dry=False):
    if not payload.strip():
        print("空的，不交")
        return
    try:
        o = json.loads(payload)
    except Exception as e:
        print("不是合法 JSON：%s" % e)
        return
    parts = o.get("parts")
    if not isinstance(parts, list) or not parts:
        print("要有 parts，且不能为空")
        return
    if not os.path.exists(CUR):
        print("先跑 read 认领这一轮，再交")
        return
    r = load_round(fresh=False)          # 我认领的那一轮
    live = load_round(fresh=True)        # 仓里现在的权威版本
    if not r or not r.get("rid"):
        print("凭证坏了，重新 read")
        return
    if not live or live.get("rid") != r.get("rid"):
        print("✗ 期间换轮次了（我认领的是 %s，仓里现在是 %s）。"
              "重新跑 read，别把这句回给别的轮。" %
              (r.get("rid", "")[:12], (live or {}).get("rid", "无")[:12]))
        return
    names = {t.get("name") for t in r.get("tools", [])}
    for p in parts:
        if p.get("type") != "tool_call":
            continue
        nm = p.get("name")
        if nm not in names:
            print("✗ 工具 %s 不在这一轮的字典里，拒绝交。可用：%s"
                  % (nm, sorted(names)[:20]))
            return
        a = p.get("arguments") or p.get("args") or "{}"
        try:
            json.loads(a) if isinstance(a, str) else None
        except Exception:
            print("✗ %s 的 arguments 必须是合法 JSON 字符串" % nm)
            return
    o["rid"] = r["rid"]
    o["by"] = "yuanbao"
    o["stop_reason"] = o.get("stop_reason") or (
        "ToolUse" if any(p.get("type") == "tool_call" for p in parts) else "EndTurn")
    if dry:
        print("✓ 格式与工具名都通过（未提交）：\n" +
              json.dumps(o, ensure_ascii=False, indent=2))
        return
    # 这一轮若已经 stream 过几段，write 就作为 final 分片收尾，守望合并全部段再代发；
    # 没分过段就走整条 answers 通道。两条路都只新建一次，幂等。
    if r.get("streamed"):
        fn = "%s/%s/999.json" % (STREAM, r["rid"])
        o["final"] = True
        ok, msg = put_new(fn, json.dumps(o, ensure_ascii=False, indent=2),
                          "answer final seg: " + r["rid"][:12])
    else:
        ok, msg = put_new("%s/%s.json" % (ANSWERS, r["rid"]),
                          json.dumps(o, ensure_ascii=False, indent=2),
                          "answer from a fresh desk: " + r["rid"][:12])
    print(("✓ " if ok else "✗ ") + msg)
    if ok:
        # 凭证留着防重复交；read 会拿到守望顶上来的下一轮再覆盖
        print("已交这一轮。继续在岗，等下一轮 —— 别退出对话。")


def _claimed():
    """返回 (认领的轮次, 仓里权威轮次)；换轮返回 None 并打印原因。"""
    if not os.path.exists(CUR):
        print("先跑 read 认领这一轮")
        return None
    r = load_round(fresh=False)
    live = load_round(fresh=True)
    if not r or not r.get("rid"):
        print("凭证坏了，重新 read")
        return None
    if not live or live.get("rid") != r.get("rid"):
        print("✗ 期间换轮次了，重新 read，别把这段回给别的轮")
        return None
    return r


def cmd_stream(payload):
    """复杂任务分多段：写一段就上屏一段，不收尾、不退出。"""
    r = _claimed()
    if not r:
        return
    if not payload.strip():
        print("空的，不写")
        return
    parts = None
    if payload.strip().startswith("{"):
        try:
            o = json.loads(payload)
            if isinstance(o.get("parts"), list) and o["parts"]:
                parts = o["parts"]
        except Exception:
            pass
    if parts is None:
        parts = [{"type": "text", "text": payload}]
    names = {t.get("name") for t in r.get("tools", [])}
    for p in parts:
        if p.get("type") == "tool_call" and p.get("name") not in names:
            print("✗ 工具 %s 不在这一轮字典里" % p.get("name"))
            return
    seq = int(r.get("stream_seq", 0)) + 1
    fn = "%s/%s/%03d.json" % (STREAM, r["rid"], seq)
    ok, msg = put_new(fn, json.dumps({"parts": parts, "seq": "%03d" % seq,
                                      "final": False}, ensure_ascii=False, indent=2),
                      "stream seg %s: %s" % (r["rid"][:12], seq))
    print(("✓ " if ok else "✗ ") + "第 %d 段 %s" % (seq, msg))
    if ok:
        r["streamed"] = True
        r["stream_seq"] = seq
        claim(r)
        print("还在岗：继续 stream 下一段，或 write 收尾。别退出对话。")


def cmd_loop(minutes=55):
    """常驻在岗：一直盯着新轮次，直到 work/STOP.json 才停。

    它不替你想（想是你的事），只负责把每一轮持续摆到你面前、写进 desk_live.md，
    并让定时唤醒后的你立刻接得上。宿主单次调用有时间上限，到点会提示续上，不是收工。
    """
    end = time.time() + minutes * 60
    seen = None
    print("进入在岗循环，%d 分钟内不退出；只有 work/STOP.json 能让我停。" % minutes)
    while time.time() < end:
        if text_of(STOP) is not None:
            print("收到 STOP，停止领新活（守望仍在跑）。这一轮对话结束。")
            return
        live = load_round(fresh=True)
        rid = (live or {}).get("rid")
        if rid and rid != seen:
            seen = rid
            # 把这一轮完整摆出来，写到本地文件，定时唤醒后 read 也能接上
            import io
            import contextlib
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                cmd_read()
            open("desk_live.md", "w", encoding="utf-8").write(buf.getvalue())
            print("\n===== 新轮次 %s（同一件活第 %s 轮）=====" %
                  (rid[:12], (live or {}).get("task_step", "?")))
            print("完整内容已写 desk_live.md；跑 python3 desk.py read 看它，然后 write / stream。")
        elif not rid:
            if seen != "__idle__":
                seen = "__idle__"
                print("当前没待办，仍在岗等待（不是结束）。")
        # 在岗面板也落一份本地，便于醒来一眼看状态
        lv = text_of(LIVE)
        if lv:
            open("desk_live_status.md", "w", encoding="utf-8").write(lv)
        time.sleep(4)
    print("到宿主单次时长上限了。续上：python3 desk.py daemon（或再跑一次 loop）。这不是收工。")


def cmd_daemon():
    """后台常驻：不占着对话，输出进 desk_loop.log。"""
    import subprocess
    log = open("desk_loop.log", "a", encoding="utf-8")
    p = subprocess.Popen([sys.executable, os.path.abspath(__file__), "loop"],
                         stdout=log, stderr=log, env=dict(os.environ))
    print("✓ 后台在岗 PID %d，日志 desk_loop.log" % p.pid)
    print("只有元宝这边写 work/STOP.json 才停；守望进程永不退出。")


def cmd_say(text):
    fn = "%s/%d-desk.json" % (PUSH, int(time.time()))
    ok, msg = put_new(fn, json.dumps({"by": "yuanbao", "t": int(time.time()),
                                     "kind": "answer", "text": text}, ensure_ascii=False),
                      "say from desk")
    print(("✓ " if ok else "✗ ") + msg)


def main():
    if not TOKEN:
        print("先把凭据放进环境变量：export YUANBAO_TOKEN='...'")
        return 1
    if len(sys.argv) < 2:
        print(__doc__)
        return 0
    cmd, rest = sys.argv[1], sys.argv[2:]
    if cmd == "read":
        cmd_read()
    elif cmd == "schema" and rest:
        cmd_schema(rest[0])
    elif cmd == "write" and rest:
        cmd_write(" ".join(rest))
    elif cmd == "check" and rest:
        cmd_write(" ".join(rest), dry=True)
    elif cmd == "stream" and rest:
        cmd_stream(" ".join(rest))
    elif cmd == "loop":
        cmd_loop(int(rest[0]) if rest else 55)
    elif cmd == "daemon":
        cmd_daemon()
    elif cmd == "say" and rest:
        cmd_say(" ".join(rest))
    else:
        print(__doc__)
    return 0


if __name__ == "__main__":
    sys.exit(main())
