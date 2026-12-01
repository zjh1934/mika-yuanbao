#!/usr/bin/env python3
"""Mika 打工台客户端 —— 给一个零上下文的新对话用。

只用 Python 标准库，不装任何东西，不需要懂 GitHub API，不需要读工程文档。

几条命令：

    python3 desk.py read                        # 看这一轮（唯一要读的东西），并认领它
    python3 desk.py schema phone_observe       # 按需查某一个工具的参数
    python3 desk.py check '<JSON>'             # 只校验不提交，想先试格式时用
    python3 desk.py write '<JSON>'             # 交回执
    python3 desk.py say '想主动说的话'          # 可选：主动插一句话给用户

`read` 会记下这一轮的认领凭证；`write` 会核对它，若期间仓里换了别的轮次就拒绝交，
避免「读了 A、回给了 B」。这是唯一一处状态，别的都不用记。

凭据从环境变量 YUANBAO_TOKEN 读，不写进任何文件、不进仓。
所有「该怎么做」的规矩都在 work/next_round.json 自带的 system 字段里 ——
那是 Mika 自己写给模型的，本脚本只负责搬文件，不解释、不追加规矩。

下载（公开仓偶发慢，带超时重试；不行就用私有仓备用路径）：

    curl -fsSL --max-time 20 --retry 2 -o desk.py \
      https://raw.githubusercontent.com/zjh1934/mika-yuanbao/main/tools/desk.py

    curl -fsSL --max-time 20 -H "Authorization: Bearer $YUANBAO_TOKEN" \
      "https://api.github.com/repos/zjh1934/yuanbao-phone-relay/contents/tools/desk.py?ref=relay" \
      | python3 -c "import sys,json,base64;open('desk.py','wb').write(base64.b64decode(json.load(sys.stdin)['content']))"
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
    print("还有 %s 条在排队" % r.get("pending_count", 0))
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
    print("  python3 desk.py write '<上面那种 JSON>'")
    print("\n没有活、或想不出来，就什么都不写，直接结束这一轮。别拿模板凑一句。")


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
    ok, msg = put_new("%s/%s.json" % (ANSWERS, r["rid"]),
                      json.dumps(o, ensure_ascii=False, indent=2),
                      "answer from a fresh desk: " + r["rid"][:12])
    print(("✓ " if ok else "✗ ") + msg)
    if ok:
        # 凭证留着，防止重复交；read 会拿到仓里更新后的下一轮再覆盖它
        print("交完了，结束这一轮。守望会校验并送回 Mika。")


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
    elif cmd == "say" and rest:
        cmd_say(" ".join(rest))
    else:
        print(__doc__)
    return 0


if __name__ == "__main__":
    sys.exit(main())
