#!/usr/bin/env python3
"""Mika 打工台客户端 —— 一个零上下文的新对话，认领一个 Mika 对话，然后一直在岗。

只用 Python 标准库，不装任何东西，不需要懂 GitHub API，不需要读工程文档。

第一次（每个打工对话只做一次）：

    python3 desk.py claim              # 自动认领一个还没人管的 Mika 对话
    python3 desk.py claim <thread>     # 或明确认领某一个
    python3 desk.py threads            # 看所有对话：谁被认领了、谁还空着

之后每次被叫醒：

    python3 desk.py read               # 看我认领的那个对话的当前一轮，并认领它
    python3 desk.py schema <工具名>    # 按需查某一个工具的参数
    python3 desk.py stream '一段话'    # 复杂任务分多段：边写边显示，先不收尾
    python3 desk.py write '<JSON>'     # 收尾这一轮（有 stream 时自动补 final）
    python3 desk.py check '<JSON>'     # 只校验不提交
    python3 desk.py release [thread]  # 卡住时释放认领
    python3 desk.py say '……'           # 主动插一句话（带 thread，落到我这个对话）
    python3 desk.py daemon             # 后台常驻盯新轮次

**不抢单。** 一个 Mika 对话只服务一个打工对话。`join <tid>` 里的 tid 是 APP 直接给到那个 Mika 对话里的，
不需要 threads 列表、不需要抢 unclaimed；claim 一旦写入谁都不能覆盖，只有 release 能解。

**你不是计件工。** 交完一轮继续在岗等下一轮：Mika 每步工具结果回来会开新的 rid，
守望自动把它顶成同一对话的下一轮。一个复杂任务本来就是多轮、多段、多回执。
**但你只服务你认领的那一个 Mika 对话** —— 别的对话由别的打工对话负责，互不串台。
只有元宝这边显式写 work/STOP.json 才停；守望进程永不退出。

`read` 里的 `system` 是 Mika 自己拼给模型的原文（identity + principles + 按工具组拼的段落），
**那就是你要遵守的全部规矩**。这段脚本不解释它、不改写它、不另加一份。

凭据从环境变量 YUANBAO_TOKEN 读，不写进任何文件、不进仓。
下载（私有仓主路径，即时最新；公开仓备用，偶发慢、可能滞后）：

    curl -fsSL --max-time 25 -H "Authorization: Bearer $YUANBAO_TOKEN" \
      "https://api.github.com/repos/zjh1934/yuanbao-phone-relay/contents/tools/desk.py?ref=relay" \
      | python3 -c "import sys,json,base64;open('desk.py','wb').write(base64.b64decode(json.load(sys.stdin)['content']))"

    curl -fsSL --max-time 20 --retry 2 -o desk.py \
      https://raw.githubusercontent.com/zjh1934/mika-yuanbao/main/tools/desk.py
"""
import base64
import contextlib
import io
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

REPO = "zjh1934/yuanbao-phone-relay"
BRANCH = "relay"
THREADS = "threads"                 # threads/<tid>/next_round.json 等
CLAIMS = "work/claims"              # work/claims/<tid>.json：谁先写谁拥有
UNCLAIMED = "work/unclaimed.json"   # 只看，不抢
INVITES = "work/invites"            # 每个 Mika 对话一份入职卡（APP/守望生成，带 tid）
CONVOS = "work/conversations.json"  # APP 写的本地存活对话快照
TOMBSTONES = "work/tombstones"      # 删除对话的即时信号
LIVE = "work/live.md"
STOP = "work/STOP.json"
PUSH = "push"
CUR = ".desk_current.json"          # 认领的「这一轮」
WHO = ".desk_thread.json"           # 认领的「哪个对话」
IDFILE = ".desk_id"                 # 这个打工对话的稳定身份（同目录多条命令共用一个）


def self_id():
    e = os.environ.get("YUANBAO_DESK_ID")
    if e:
        return e
    if os.path.exists(IDFILE):
        try:
            return json.load(open(IDFILE, encoding="utf-8"))["id"]
        except Exception:
            pass
    import uuid
    v = "desk-" + uuid.uuid4().hex[:12]
    json.dump({"id": v}, open(IDFILE, "w", encoding="utf-8"))
    return v


SELF = self_id()
TOKEN = os.environ.get("YUANBAO_TOKEN", "").strip()
API = "https://api.github.com/repos/%s/contents" % REPO


def req(path, method="GET", body=None):
    url = "%s/%s" % (API, path)
    if method == "GET":
        url += "?ref=%s&_=%d" % (BRANCH, int(time.time() * 1000))
    elif "?" not in path:
        url += "?ref=%s" % BRANCH
    headers = {
        "Authorization": "Bearer " + TOKEN,
        "Accept": "application/vnd.github+json",
        "User-Agent": "mika-desk",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    if body is not None:
        headers["Content-Type"] = "application/json"
    r = urllib.request.Request(
        url, data=json.dumps(body).encode() if body is not None else None,
        method=method, headers=headers)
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
    c, _, _ = req(path)
    if c == 200:
        return False, "已经存在"
    body = {"message": msg, "content": base64.b64encode(text.encode()).decode(),
            "branch": BRANCH}
    c2, _, _ = req(path, "PUT", body)
    if c2 in (200, 201):
        return True, "已写入"
    if c2 in (409, 422):
        cur = text_of(path)
        if cur is not None:
            return False, "已被别人先写"
        c3, _, _ = req(path, "PUT", body)
        if c3 in (200, 201):
            return True, "已写入（重试）"
    return False, "HTTP %s" % c2


def put_seg(path, obj, tag):
    payload = json.dumps(obj, ensure_ascii=False, indent=2)
    for _ in range(3):
        ok, msg = put_new(path, payload, "%s %s" % (tag, path.rsplit('/', 1)[-1]))
        if ok:
            return True, msg
        cur = text_of(path)
        if cur:
            try:
                if json.loads(cur) == obj:
                    return True, "并发已落盘，内容一致"
            except Exception:
                pass
        time.sleep(0.7)
    return False, "三次没写成（%s）" % msg


def is_gone(tid):
    """三端对齐：这个 Mika 对话是不是已经被用户在手机上删掉了。"""
    t = text_of(CONVOS)
    if t:
        try:
            d = json.loads(t)
            if isinstance(d, dict) and d.get("by") == "mika-app":
                alive = d.get("alive")
                if isinstance(alive, list) and alive and tid not in {str(x) for x in alive}:
                    return True
        except Exception:
            pass
    return bool(text_of("%s/%s.json" % (TOMBSTONES, tid)))


def forget_local():
    for f in (WHO, CUR):
        try:
            if os.path.exists(f):
                os.remove(f)
        except Exception:
            pass


def my_thread():
    if not os.path.exists(WHO):
        return None
    try:
        return json.load(open(WHO, encoding="utf-8")).get("thread")
    except Exception:
        return None


def claim_of(tid):
    t = text_of("%s/%s.json" % (CLAIMS, tid))
    if not t:
        return None
    try:
        return json.loads(t)
    except Exception:
        return None


def load_round(tid, fresh=True):
    if not fresh and os.path.exists(CUR):
        try:
            return json.load(open(CUR, encoding="utf-8"))
        except Exception:
            pass
    t = text_of("%s/%s/next_round.json" % (THREADS, tid))
    if not t:
        return None
    try:
        return json.loads(t)
    except Exception:
        return None


def claim(r):
    json.dump(r, open(CUR, "w", encoding="utf-8"), ensure_ascii=False, indent=2)


# ---------------------------------------------------------------- 命令

def cmd_threads():
    print("=== 所有 Mika 对话（thread）===\n")
    c, listing, _ = req(THREADS)
    rows = [x["name"] for x in listing if isinstance(listing, list)
            and x.get("type") == "dir"] if c == 200 else []
    if not rows:
        print("  （还没有任何对话）")
    free = []
    for tid in sorted(rows):
        cl = claim_of(tid)
        nxt = load_round(tid, fresh=True)
        pending = (nxt or {}).get("pending_count", 0)
        cur = "我认领的" if cl and cl.get("by") == SELF and my_thread() == tid else (
            "别人认领了 (%s)" % (cl or {}).get("by", "?")[:12] if cl else "** 没人认领 **")
        if not cl:
            free.append(tid)
        print("  %-28s %-22s 待办 %s  当前 rid %s" %
              (tid[:28], cur, pending, (nxt or {}).get("rid", "无")[:12]))
    print("\n  还空着的对话：%s" % (", ".join(free) or "无"))
    print("\n  直连：python3 desk.py join <tid>（tid 在 Mika 入职卡上）")


def cmd_join(arg=None):
    """直连一个 Mika 对话：claim 只新建、绝不覆盖；已被别人服务就明确回，不抢。"""
    tid = arg
    if not tid:
        print("用法：python3 desk.py join <tid>")
        print("tid 在 Mika 那个对话里——APP 会自动插一条「入职卡」气泡，整块复制就能看到。")
        print("也可以：python3 desk.py invites 看当前待绑定的对话。")
        return
    tid = re.sub(r'[^A-Za-z0-9_.-]', '_', tid)[:64]
    if is_gone(tid):
        print("✗ 这个 Mika 对话已被你删掉，仓里关于它的东西都清干净了。")
        print("  去 Mika 新起一个对话，复制它里面那条新的入职卡，再 join 新的 tid。")
        return
    c = claim_of(tid)
    if c and c.get("by") != SELF:
        print("✗ 对话 %s 已由 %s 服务，我不抢。" % (tid[:20], c.get("by", "?")[:20]))
        print("  去 Mika 再起一个新对话，复制那边自动给的新入职卡（tid 不同），再 join。")
        return
    if not c:
        ok, msg = put_new("%s/%s.json" % (CLAIMS, tid),
                          json.dumps({"by": SELF, "thread": tid, "ts": int(time.time())},
                                     ensure_ascii=False, indent=2),
                          "desk join " + tid[:20])
        if not ok:
            # 并发下别人先写了：读回确认，不是自己就退，不覆盖
            c = claim_of(tid)
            if not c or c.get("by") != SELF:
                print("✗ 没抢到：%s（已有 %s）" % (msg, (c or {}).get("by", "无")))
                return
    json.dump({"thread": tid, "by": SELF, "ts": int(time.time())},
              open(WHO, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    print("✓ 已直连对话 %s。从此只服务它，不抢别人的。" % tid)
    print("  下一步：python3 desk.py read")


def cmd_claim(arg=None):
    """兼容旧命令：带 tid 等同 join；不带参数不再抢单。"""
    if arg:
        return cmd_join(arg)
    print("现在不抢单了。用 python3 desk.py join <tid>，tid 在 Mika 对话里那条入职卡上。")


def cmd_invites():
    c, listing, _ = req(INVITES)
    rows = [x["name"] for x in listing if isinstance(listing, list)
            and x["name"].endswith(".json")] if c == 200 else []
    print("=== 待绑定的 Mika 对话（在 Mika 里复制入职卡拿 tid）===")
    for n in sorted(rows):
        t = text_of(INVITES + "/" + n)
        try:
            o = json.loads(t) if t else {}
        except Exception:
            o = {}
        cl = claim_of(n[:-5])
        print("  %s | %s | %s" % (n[:-5][:24], "已绑定 " + str((cl or {}).get("by", ""))[:16] if cl else "空着", (o.get("user") or "")[:40]))
    if not rows:
        print("  （还没有。去 Mika 发一句话，APP 会自动生成）")


def cmd_read():
    tid = my_thread()
    if not tid:
        print("还没认领对话。先：python3 desk.py join <tid>")
        return
    if is_gone(tid):
        print("这个 Mika 对话已被你删掉，仓里关于它的东西都清干净了。别再守着它。")
        print("本地认领已释放。去 Mika 新起的对话里复制新的入职卡，python3 desk.py join <新 tid>。")
        forget_local()
        return
    c = claim_of(tid)
    if not c or c.get("by") != SELF:
        print("✗ %s 不是我认领的（认领者 %s）。别串台。" % (tid, (c or {}).get("by", "无")))
        return
    if text_of(STOP):
        print("收到 STOP。停止领新活，这一轮对话结束。")
        return
    r = load_round(tid, fresh=True)

    def state_line(st):
        if not st:
            return "working（状态卡还没建）"
        return "%s · 第 %s 步 · %s" % (st.get("status"), st.get("step", "?"),
                                     st.get("done_reason") or st.get("last_rid", "")[:12])

    st = r.get("task_state") if r else None
    if not r or not r.get("rid"):
        st = st or task_state_of(tid)
        print("对话 %s 当前没有待办。任务状态：%s" % (tid, state_line(st)))
        if (st or {}).get("status") == "done":
            print("  这件活已经结束。等 Mika 里下一句新指令，守望会顶出新的一轮。")
        elif (st or {}).get("status") == "interrupted":
            print("  上一轮被 APP 超时停住了，别接着做；等新指令。")
        else:
            print("  还在推进中，守望正把下一步顶上来。继续等：python3 desk.py loop 或 daemon。")
        return
    claim(r)
    print("=" * 64)
    print("对话 %s · 这一轮 %s" % (tid[:28], r["rid"]))
    print("同一件活的第 %s 步 · 任务状态：%s · 被跳过的前序轮 %s" %
          (r.get("task_step", "?"), state_line(st), r.get("superseded_count", 0)))
    print("=" * 64)
    print("\n【Mika 自带的 system 原文 —— 你要遵守的全部规矩】\n")
    print(r.get("system", ""))
    print("\n【这一轮能用的工具】（%s 个）" % len(r.get("tools", [])))
    for t in r.get("tools", []):
        d = (t.get("description") or "").replace("\n", " ")[:110]
        print("  - %-28s %s" % (t.get("name", ""), d))
    print("\n  查参数：python3 desk.py schema <工具名>")
    print("\n【用户这一句】\n%s" % r.get("user", ""))

    if r.get("is_followup"):
        print("\n【这一轮的性质】上一步的工具结果回来了，这是同一件活的下一步。")
        print("  先读下面【工具结果】全文（里面有 screen.tree / treeChanges 的 ref 与 snapshotId），")
        print("  再决定：继续出下一个 tool_call，或者这件活已经办成、直接回纯文字结束。")
        print("  只看开头几行就往下写，会丢掉可点的 ref，手机就会点错或原地打转。")
        lt = r.get("last_tool") or {}
        if lt:
            print("  最后一条工具结果：call_id=%s · is_error=%s · 长度 %s 字" %
                  (lt.get("call_id"), lt.get("is_error"), lt.get("content_len")))

    print("\n【这一轮的完整上下文（工具结果不截断）】")
    for m in r.get("messages", []):
        print("  --- [%s] ---" % m.get("role"))
        for p in m.get("parts", []):
            k = p.get("type")
            if k == "text":
                print("  文字: " + (p.get("text") or "")[:4000])
            elif k == "thinking":
                print("  思考: " + (p.get("text") or "")[:1000])
            elif k == "tool_call":
                print("  工具调用: %s(id=%s, args=%s)" %
                      (p.get("name"), p.get("id"), (p.get("args") or p.get("arguments") or "")[:2000]))
            elif k == "tool_result":
                print("  工具结果(call_id=%s, is_error=%s):" %
                      (p.get("call_id") or p.get("callId"), p.get("is_error")))
                print("  " + (p.get("content") or "")[:20000].replace("\n", "\n  "))
            elif k == "image":
                print("  [图片，见下方落盘路径]")
    os.makedirs("frames", exist_ok=True)
    n = 0
    for mi, m in enumerate(r.get("messages", [])):
        for pi, p in enumerate(m.get("parts", [])):
            if p.get("type") == "image" and p.get("base64"):
                ext = ".png" if "png" in (p.get("mime") or "") else ".jpg"
                fn = "frames/round_%s_%s%s" % (r["rid"][:8], n, ext)
                try:
                    open(fn, "wb").write(base64.b64decode(p["base64"]))
                    print("\n  🖼 图片已落盘：%s (%sx%s, screenshot_id=%s) —— 打开亲眼看再描述"
                          % (os.path.abspath(fn), p.get("w", "?"), p.get("h", "?"),
                             p.get("screenshot_id")))
                    n += 1
                except Exception as e:
                    print("  图片落盘失败", e)
    print("\n【回执的文件形状（纯格式，不是规矩）】")
    print(json.dumps(r.get("output_shape", {}), ensure_ascii=False, indent=2))
    print("\n【交差】")
    print("  整条收尾： python3 desk.py write '<JSON>'")
    print("  内容长就分多段： stream '第一段' → stream '第二段' → write 收尾")
    print("  不确定格式： check '<JSON>'（只校验不提交）")
    if (st or {}).get("status") == "done":
        print("\n这件活的状态卡已经是 done。别再给它出工具调用，等下一句新指令。")
    else:
        print("\n交完继续等同一件活的下一步结果；Mika 把工具结果送回来时守望会顶新一轮。")


def task_state_of(tid):
    t = text_of("%s/%s/task_state.json" % (THREADS, tid))
    if not t:
        return None
    try:
        return json.loads(t)
    except Exception:
        return None


def _claimed():
    tid = my_thread()
    if not tid:
        print("先 claim 认领一个对话")
        return None
    c = claim_of(tid)
    if not c or c.get("by") != SELF:
        print("✗ %s 不是我认领的，别串台" % tid)
        return None
    if not os.path.exists(CUR):
        print("先跑 read 认领这一轮")
        return None
    r = load_round(tid, fresh=False)
    live = load_round(tid, fresh=True)
    if not r or not r.get("rid"):
        print("凭证坏了，重新 read")
        return None
    if not live or live.get("rid") != r.get("rid"):
        print("✗ 期间换轮次了（我认领 %s，仓里现在 %s）。重新 read。"
              % (r.get("rid", "")[:12], (live or {}).get("rid", "无")[:12]))
        return None
    return tid, r


def cmd_schema(name):
    got = _claimed()
    if not got:
        return
    _, r = got
    for t in r.get("tools", []):
        if t.get("name") == name:
            print(json.dumps(t.get("schema") or t.get("parametersJsonSchema") or {},
                             ensure_ascii=False, indent=2))
            return
    print("这一轮没有叫 %s 的工具。可用：%s" %
          (name, [t.get("name") for t in r.get("tools", [])]))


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
    got = _claimed()
    if not got:
        return
    tid, r = got
    names = {t.get("name") for t in r.get("tools", [])}
    for p in parts:
        if p.get("type") != "tool_call":
            continue
        if p.get("name") not in names:
            print("✗ 工具 %s 不在这一轮字典里，拒绝交。可用：%s" % (p.get("name"), sorted(names)[:20]))
            return
        a = p.get("arguments") or p.get("args") or "{}"
        try:
            json.loads(a) if isinstance(a, str) else None
        except Exception:
            print("✗ %s 的 arguments 必须是合法 JSON 字符串" % p.get("name"))
            return
    o["rid"] = r["rid"]
    o["thread"] = tid
    o["by"] = SELF
    o["stop_reason"] = o.get("stop_reason") or (
        "ToolUse" if any(p.get("type") == "tool_call" for p in parts) else "EndTurn")
    if dry:
        print("✓ 格式与工具名都通过（未提交）：\n" + json.dumps(o, ensure_ascii=False, indent=2))
        return
    if r.get("streamed"):
        seq = int(r.get("stream_seq", 0)) + 1
        ok, msg = put_seg("%s/%s/stream/%s/%03d.json" % (THREADS, tid, r["rid"], seq),
                          {**o, "final": True}, "answer final seg")
    else:
        ok, msg = put_new("%s/%s/answers/%s.json" % (THREADS, tid, r["rid"]),
                          json.dumps(o, ensure_ascii=False, indent=2),
                          "answer %s %s" % (tid[:16], r["rid"][:12]))
    print(("✓ " if ok else "✗ ") + msg)
    if ok:
        print("已交这一轮。继续在岗等下一轮 —— 别退出对话。")


def cmd_stream(payload):
    got = _claimed()
    if not got:
        return
    tid, r = got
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
    ok, msg = put_seg("%s/%s/stream/%s/%03d.json" % (THREADS, tid, r["rid"], seq),
                      {"parts": parts, "seq": "%03d" % seq, "final": False},
                      "stream seg " + r["rid"][:12])
    print(("✓ " if ok else "✗ ") + "第 %d 段 %s" % (seq, msg))
    if ok:
        r["streamed"] = True
        r["stream_seq"] = seq
        claim(r)
        print("还在岗：继续 stream 下一段，或 write 收尾。")



def delete_file(path, msg):
    c, meta, _ = req(path)
    if c != 200 or not isinstance(meta, dict) or not meta.get("sha"):
        return False, "文件不存在或取不到 sha"
    c2, _, _ = req(path + "?_=" + str(int(time.time() * 1000)), "DELETE",
                   {"message": msg, "sha": meta["sha"], "branch": BRANCH})
    return c2 in (200, 201), "HTTP %s" % c2


def cmd_release(arg=None):
    """释放认领：换打工对话 / 身份重建后卡住时用。只删 claim，不动任何消息。"""
    tid = arg or my_thread()
    if not tid:
        print("说清要释放哪个对话：python3 desk.py release <thread>")
        return
    c = claim_of(tid)
    if not c:
        print("本来就没被认领。")
        return
    ok, msg = delete_file("%s/%s.json" % (CLAIMS, tid), "desk release " + tid[:20])
    print(("✓ 已释放 %s（原认领者 %s）" % (tid, c.get("by", "?")))
          if ok else "✗ 没删掉：" + msg)

def cmd_say(text):
    tid = my_thread() or ""
    ok, msg = put_new("%s/%d-desk.json" % (PUSH, int(time.time())),
                      json.dumps({"by": SELF, "t": int(time.time()), "kind": "answer",
                                  "thread": tid, "text": text}, ensure_ascii=False),
                      "say from desk")
    print(("✓ " if ok else "✗ ") + msg)


def cmd_loop(minutes=55):
    tid = my_thread()
    if not tid:
        print("先 claim")
        return
    end = time.time() + minutes * 60
    seen = None
    print("对话 %s 在岗循环，%d 分钟内不退出；只有 work/STOP.json 能让我停。" % (tid[:20], minutes))
    while time.time() < end:
        if text_of(STOP):
            print("收到 STOP，停止领新活（守望仍在跑）。")
            return
        live = load_round(tid, fresh=True)
        rid = (live or {}).get("rid")
        if rid and rid != seen:
            seen = rid
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                cmd_read()
            open("desk_live.md", "w", encoding="utf-8").write(buf.getvalue())
            print("\n===== 新轮次 %s（第 %s 轮）=====" % (rid[:12], (live or {}).get("task_step", "?")))
            print("完整内容已写 desk_live.md；python3 desk.py read → write / stream")
        elif not rid and seen != "__idle__":
            seen = "__idle__"
            st = task_state_of(tid) or {}
            print("当前没待办，仍在岗等待。任务状态：%s %s" %
                  (st.get("status", "?"), st.get("done_reason", "")))
            if st.get("status") == "done":
                print("  这件活已经收尾，等 Mika 里下一句新指令。")
        lv = text_of(LIVE)
        if lv:
            open("desk_live_status.md", "w", encoding="utf-8").write(lv)
        time.sleep(4)
    print("到宿主单次时长上限。续上：python3 desk.py daemon。这不是收工。")


def cmd_daemon():
    import subprocess
    log = open("desk_loop.log", "a", encoding="utf-8")
    p = subprocess.Popen([sys.executable, os.path.abspath(__file__), "loop"],
                         stdout=log, stderr=log, env=dict(os.environ))
    print("✓ 后台在岗 PID %d，日志 desk_loop.log" % p.pid)
    print("只有元宝这边写 work/STOP.json 才停；守望进程永不退出。")


def main():
    if not TOKEN:
        print("先把凭据放进环境变量：export YUANBAO_TOKEN='...'")
        return 1
    if len(sys.argv) < 2:
        print(__doc__)
        return 0
    cmd, rest = sys.argv[1], sys.argv[2:]
    if cmd == "threads":
        cmd_threads()
    elif cmd == "invites":
        cmd_invites()
    elif cmd == "join" and rest:
        cmd_join(rest[0])
    elif cmd == "claim":
        cmd_claim(rest[0] if rest else None)
    elif cmd == "read":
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
    elif cmd == "release":
        cmd_release(rest[0] if rest else None)
    elif cmd == "say" and rest:
        cmd_say(" ".join(rest))
    else:
        print(__doc__)
    return 0


if __name__ == "__main__":
    sys.exit(main())
