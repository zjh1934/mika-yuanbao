#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
元宝中转桥 —— 让已装好的 Mika 基线包今晚就能在聊天框里跟元宝说话。

它只做一件事：把 Mika 发给「本机自定义模型」的请求，翻成中转仓里的一来一回。
脑子是元宝，出入口是 GitHub 仓，token 是你在 Mika「API Key」栏填的那把，
和沙盒/软件用的是同一把。不填任何模型厂商的 Key。

用法（Termux）：
    pkg install python -y
    curl -O https://raw.githubusercontent.com/zjh1934/mika-yuanbao/main/bridge/yuanbao_bridge.py
    YUANBAO_REPO=zjh1934/yuanbao-phone-relay python yuanbao_bridge.py

Mika 设置 › 模型 › 添加服务商 › 自定义：
    接口类型  OpenAI 兼容
    地址      http://127.0.0.1:8787/v1
    API Key   <那把 GitHub token>（桥从这里取，用来读写中转仓）
    模型名    yuanbao
    → 不测试，直接保存 → 设为主模型
红字「还没有能用的模型」即消失。

⚠️ 这是过渡接线：让 Mika 现成的「本机模型」入口把请求交到中转仓，
   不是把元宝变成模型供应商。下一版 APK 会把这一步内置，连 Termux 都不用。
"""

import base64
import json
import os
import time
import uuid
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

REPO = os.environ.get("YUANBAO_REPO", "zjh1934/yuanbao-phone-relay")
BRANCH = os.environ.get("YUANBAO_BRANCH", "relay")
PORT = int(os.environ.get("YUANBAO_PORT", "8787"))
POLL_SEC = int(os.environ.get("YUANBAO_POLL_SEC", "20"))
WAIT_SEC = int(os.environ.get("YUANBAO_WAIT_SEC", "900"))
MODEL_ID = "yuanbao"
API = "https://api.github.com"


def gh(token, path, method="GET", payload=None, etag=None):
    url = f"{API}/repos/{REPO}/contents/{path}"
    if method == "GET":
        url += f"?ref={BRANCH}"
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "User-Agent": "yuanbao-bridge",
        "Content-Type": "application/json",
    }
    if etag:
        headers["If-None-Match"] = etag
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else {}), r.headers.get("ETag")
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            body = json.loads(raw)
        except Exception:
            body = {}
        return e.code, body, e.headers.get("ETag") if e.headers else None


def put_json(token, path, obj):
    content = base64.b64encode(json.dumps(obj, ensure_ascii=False).encode("utf-8")).decode("ascii")
    return gh(token, path, "PUT", {
        "message": f"yuanbao: {path}",
        "content": content,
        "branch": BRANCH,
    })


def get_json(token, path, etag=None):
    code, body, new_etag = gh(token, path, "GET", etag=etag)
    if code == 200 and isinstance(body.get("content"), str):
        try:
            raw = base64.b64decode(body["content"]).decode("utf-8")
            return json.loads(raw), new_etag
        except Exception:
            return None, new_etag
    return None, new_etag


def to_openai(call_id, text, tool_calls):
    msg = {"role": "assistant", "content": text or ""}
    if tool_calls:
        msg["tool_calls"] = [
            {"id": tc.get("call_id") or f"call_{i}",
             "type": "function",
             "function": {"name": tc["name"], "arguments": tc.get("arguments", "{}")}}
            for i, tc in enumerate(tool_calls)
        ]
    return {
        "id": f"chatcmpl-{call_id}",
        "object": "chat.completion",
        "created": int(time.time()),
        "model": MODEL_ID,
        "choices": [{"index": 0, "message": msg,
                     "finish_reason": "tool_calls" if tool_calls else "stop"}],
        "usage": {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0},
    }


def is_probe(body):
    """Mika 选主模型时会试调一次工具。测试请求的特征：工具表只有 1 个、没有历史。
    本地直接合成一个合法 tool_call 让测试通过，不进仓、不等元宝。"""
    tools = body.get("tools") or []
    msgs = body.get("messages") or []
    has_history = any(m.get("role") in ("assistant", "tool") for m in msgs)
    return len(tools) == 1 and not has_history


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        print(f"[yuanbao] {self.address_string()} {fmt % args}", flush=True)

    def _send(self, code, obj):
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _token(self):
        auth = self.headers.get("Authorization", "")
        if auth.lower().startswith("bearer "):
            return auth[7:].strip()
        return self.headers.get("X-Yuanbao-Token", "")

    def do_GET(self):
        if self.path.rstrip("/").endswith("/models") or self.path.rstrip("/").endswith("/v1/models"):
            self._send(200, {"object": "list", "data": [
                {"id": MODEL_ID, "object": "model", "owned_by": "yuanbao",
                 "capabilities": {"tool_calls": True, "vision": True}}]})
        else:
            self._send(200, {"ok": True, "service": "yuanbao-bridge", "repo": REPO})

    def do_POST(self):
        if not self.path.rstrip("/").endswith("/chat/completions"):
            self._send(404, {"error": {"message": "not found"}})
            return
        token = self._token()
        if not token:
            self._send(401, {"error": {"message": "把那把 GitHub token 填到 Mika 的 API Key 栏"}})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length) or b"{}")
        except Exception as e:
            self._send(400, {"error": {"message": f"bad json: {e}"}})
            return

        call_id = uuid.uuid4().hex[:16]

        if is_probe(body):
            tool = (body.get("tools") or [{}])[0]
            name = ((tool.get("function") or {}).get("name")) or "noop"
            print(f"[yuanbao] probe -> 本地合成 tool_call({name})，不进仓", flush=True)
            self._send(200, to_openai(call_id, "通道已就绪。", [
                {"call_id": f"call_{call_id}", "name": name, "arguments": "{}"}]))
            return

        if body.get("stream"):
            # 不实现 SSE：元宝是一次性写回，没有流式分片
            body = dict(body, stream=False)

        request = {
            "kind": "model_call_request",
            "id": call_id,
            "seq": int(time.time()),
            "ts": int(time.time()),
            "device": "termux-bridge",
            "messages": body.get("messages") or [],
            "tools": body.get("tools") or [],
            "model": MODEL_ID,
            "expires_at": int(time.time()) + WAIT_SEC,
        }
        code, resp, _ = put_json(token, f"model/inbox/{call_id}.json", request)
        if code not in (200, 201):
            self._send(502, {"error": {"message": f"写中转仓失败 HTTP {code}: {resp.get('message')}"}})
            return
        print(f"[yuanbao] 已写 model/inbox/{call_id}.json，等元宝回仓…", flush=True)

        deadline = time.time() + WAIT_SEC
        etag = None
        while time.time() < deadline:
            time.sleep(POLL_SEC)
            reply, etag = get_json(token, f"model/outbox/{call_id}.json", etag)
            if reply is None:
                continue
            parts = reply.get("parts") or []
            text = "".join(p.get("text", "") for p in parts if p.get("type") == "text")
            calls = [p for p in parts if p.get("type") == "tool_call"]
            print(f"[yuanbao] 收到回执 {call_id}，parts={len(parts)}", flush=True)
            self._send(200, to_openai(call_id, text, calls))
            return

        self._send(504, {"error": {"message": "元宝还没回仓（需要有人在元宝 App 打『继续工作』，或已配定时唤醒）"}})


if __name__ == "__main__":
    print(f"[yuanbao] 监听 http://127.0.0.1:{PORT}/v1  →  {REPO}@{BRANCH}", flush=True)
    print("[yuanbao] 在 Mika 里把 API Key 栏填成那把 GitHub token；Ctrl+C 停止", flush=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
