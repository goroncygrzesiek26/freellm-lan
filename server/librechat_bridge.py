#!/usr/bin/env python3
"""
LibreChat 0.8+ -> OpenAI-compatible API Bridge (zero external dependencies)
Works with LibreChat instances (e.g. https://chat.bharatcode.ai) using your own
refreshToken cookie (auto-refreshes JWT + tracks rotated Set-Cookie refreshToken).

Usage:
  LIBRECHAT_URL="https://chat.bharatcode.ai" \
  REFRESH_TOKEN="your_refresh_token_cookie" \
  PORT=8788 python3 server/librechat_bridge.py

Then add http://127.0.0.1:8788/v1 as a Custom Endpoint in FreeLLM LAN!
"""

import http.server
import json
import os
import re
import socketserver
import threading
import time
import urllib.error
import urllib.request
import uuid

LIBRECHAT_URL = os.environ.get("LIBRECHAT_URL", "https://chat.bharatcode.ai").rstrip("/")
REFRESH_TOKEN = os.environ.get("REFRESH_TOKEN", "").strip()
BEARER_TOKEN = os.environ.get("BEARER_TOKEN", "").strip()
TOKEN_FILE = os.environ.get("TOKEN_FILE", os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "data", "librechat_token.json"))
DEFAULT_ENDPOINT = os.environ.get("LIBRECHAT_ENDPOINT", "").strip()
DEFAULT_MODEL = os.environ.get("LIBRECHAT_MODEL", "").strip()
HOST = os.environ.get("HOST", "127.0.0.1")
PORT = int(os.environ.get("PORT", "8788"))
UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"


class LibreChatClient:
    def __init__(self):
        self.lock = threading.RLock()
        self.refresh_token = self._load_saved_token() or REFRESH_TOKEN
        self.jwt = BEARER_TOKEN
        self.jwt_ts = time.time() if BEARER_TOKEN else 0
        self.models_cache = []
        self.default_ep = DEFAULT_ENDPOINT
        self.default_model = DEFAULT_MODEL

    def _load_saved_token(self):
        try:
            if os.path.exists(TOKEN_FILE):
                with open(TOKEN_FILE, "r", encoding="utf-8") as f:
                    d = json.load(f)
                if d.get("url") == LIBRECHAT_URL and d.get("refreshToken"):
                    return d["refreshToken"]
        except Exception:
            pass
        return ""

    def _save_token(self, rt):
        if not rt:
            return
        try:
            os.makedirs(os.path.dirname(TOKEN_FILE), exist_ok=True)
            tmp = TOKEN_FILE + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump({"url": LIBRECHAT_URL, "refreshToken": rt, "updatedAt": int(time.time())}, f)
            os.replace(tmp, TOKEN_FILE)
        except Exception:
            pass

    def refresh_jwt(self, force=False):
        with self.lock:
            if not force and self.jwt and (time.time() - self.jwt_ts) < 600:
                return self.jwt
            if not self.refresh_token:
                if self.jwt:
                    return self.jwt
                raise RuntimeError("Set REFRESH_TOKEN (or BEARER_TOKEN) env var first")

            req = urllib.request.Request(
                f"{LIBRECHAT_URL}/api/auth/refresh",
                data=b"{}",
                headers={
                    "Content-Type": "application/json",
                    "Cookie": f"refreshToken={self.refresh_token}; __Host-refreshToken={self.refresh_token}",
                    "Origin": LIBRECHAT_URL,
                    "Referer": f"{LIBRECHAT_URL}/",
                    "User-Agent": UA,
                },
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=15) as r:
                # Track rotated refreshToken / __Host-refreshToken cookie and persist immediately
                for sc in r.headers.get_all("Set-Cookie") or []:
                    m = re.search(r"(?:__Host-|__Secure-)?refreshToken=([^;\s]+)", sc)
                    if m and m.group(1):
                        self.refresh_token = m.group(1)
                        self._save_token(self.refresh_token)
                raw = r.read().decode("utf-8", errors="replace")
                data = json.loads(raw)
                tok = data.get("token") or ""
                if not tok:
                    raise RuntimeError(f"Refresh failed (no token in response): {data}")
                self.jwt = tok
                self.jwt_ts = time.time()
                return self.jwt

    def _authed_get(self, path):
        for attempt in range(2):
            tok = self.refresh_jwt(force=(attempt == 1))
            req = urllib.request.Request(
                f"{LIBRECHAT_URL}{path}",
                headers={
                    "Authorization": f"Bearer {tok}",
                    "Accept": "application/json",
                    "Origin": LIBRECHAT_URL,
                    "Referer": f"{LIBRECHAT_URL}/",
                    "User-Agent": UA,
                },
            )
            try:
                with urllib.request.urlopen(req, timeout=15) as r:
                    return json.loads(r.read().decode("utf-8", errors="replace"))
            except urllib.error.HTTPError as e:
                if e.code == 401 and attempt == 0 and self.refresh_token:
                    continue
                raise

    def list_models(self):
        with self.lock:
            try:
                raw = self._authed_get("/api/models")
                out = []
                if isinstance(raw, dict):
                    for ep, mlist in raw.items():
                        if isinstance(mlist, list):
                            for mid in mlist:
                                if isinstance(mid, str) and mid:
                                    out.append({"endpoint": ep, "model": mid, "id": f"{ep}/{mid}"})
                if out:
                    self.models_cache = out
                    if not self.default_ep:
                        self.default_ep = out[0]["endpoint"]
                    if not self.default_model:
                        self.default_model = out[0]["model"]
                return out
            except Exception as e:
                print(f"[librechat] list_models warning: {e}")
                return self.models_cache

    def resolve_target(self, req_model):
        if not self.models_cache and (not self.default_ep or not self.default_model):
            self.list_models()
        rm = (req_model or "").strip()
        if rm and rm.lower() != "auto":
            for m in self.models_cache:
                if rm == m["id"] or rm == m["model"]:
                    return m["endpoint"], m["model"]
            if "/" in rm:
                ep, mid = rm.split("/", 1)
                return ep, mid
            if self.default_ep:
                return self.default_ep, rm
        return self.default_ep or "custom", self.default_model or rm or "default"

    @staticmethod
    def format_messages(messages, tools=None, tool_choice=None):
        blocks = []
        if tools:
            tool_specs = []
            for tl in tools:
                fn = tl.get("function") if isinstance(tl, dict) else None
                if not fn:
                    continue
                spec = {"name": fn.get("name", ""), "description": fn.get("description", "")}
                if fn.get("parameters"):
                    spec["parameters"] = fn["parameters"]
                tool_specs.append(spec)
            if tool_specs:
                force_hint = ""
                if isinstance(tool_choice, dict) and tool_choice.get("function", {}).get("name"):
                    force_hint = f"\nYou MUST call the tool `{tool_choice['function']['name']}` now."
                elif tool_choice == "required":
                    force_hint = "\nYou MUST call at least one tool now."
                blocks.append(
                    "[SYSTEM TOOL PROTOCOL]\n"
                    "You have access to the following tools:\n"
                    + json.dumps(tool_specs, ensure_ascii=False)
                    + "\n\nWhen you need to invoke a tool, emit one or more blocks in this EXACT format:\n"
                    "<tool_call>{\"name\":\"tool_name\",\"arguments\":{...}}</tool_call>\n"
                    "Do NOT wrap <tool_call> in markdown code fences. Wait for <tool_result> before answering."
                    + force_hint
                )

        if not messages:
            blocks.append("[USER]\nHello")
            return "\n\n".join(blocks)

        if len(messages) == 1 and not tools and not messages[0].get("tool_calls"):
            c = messages[0].get("content", "")
            return c if isinstance(c, str) else json.dumps(c)

        for m in messages:
            role = m.get("role", "user").lower()
            c = m.get("content", "")
            if isinstance(c, list):
                c = "\n".join(x.get("text", "") for x in c if isinstance(x, dict) and x.get("text"))
            c = c or ""
            if role == "tool":
                cid = m.get("tool_call_id", "")
                blocks.append(f"<tool_result id=\"{cid}\">\n{c}\n</tool_result>")
            elif role == "assistant" and m.get("tool_calls"):
                tc_strs = []
                for tc in m["tool_calls"]:
                    fn = tc.get("function") or {}
                    args = fn.get("arguments", "{}")
                    try:
                        args_obj = json.loads(args) if isinstance(args, str) else args
                    except Exception:
                        args_obj = {}
                    tc_strs.append("<tool_call>" + json.dumps({"name": fn.get("name", ""), "arguments": args_obj}, ensure_ascii=False) + "</tool_call>")
                txt = (c + "\n" if c else "") + "\n".join(tc_strs)
                blocks.append(f"[ASSISTANT]\n{txt}")
            else:
                blocks.append(f"[{role.upper()}]\n{c}")
        return "\n\n".join(blocks)

    def stream_chat(self, req_model, messages, tools=None, tool_choice=None):
        ep, mid = self.resolve_target(req_model)
        prompt_text = self.format_messages(messages, tools=tools, tool_choice=tool_choice)
        builtin_eps = {"openAI", "anthropic", "google", "bedrock", "agents", "azureOpenAI", "assistants", "azureAssistants"}
        is_custom = ep not in builtin_eps
        url_ep = "custom" if is_custom else ep
        payload = {
            "text": prompt_text,
            "sender": "User",
            "clientTimestamp": time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime()),
            "isCreatedByUser": True,
            "parentMessageId": "00000000-0000-0000-0000-000000000000",
            "conversationId": None,
            "messageId": str(uuid.uuid4()),
            "error": False,
            "endpoint": ep,
            "endpointType": "custom" if is_custom else ep,
            "model": mid,
            "key": "never",
            "isTemporary": True,
        }
        data = json.dumps(payload).encode("utf-8")

        for attempt in range(2):
            tok = self.refresh_jwt(force=(attempt == 1))
            # LibreChat 0.8+ uses /api/agents/chat/custom for custom endpoints (e.g. BharatCode)
            url = f"{LIBRECHAT_URL}/api/agents/chat/{url_ep}"
            req = urllib.request.Request(
                url,
                data=data,
                headers={
                    "Authorization": f"Bearer {tok}",
                    "Content-Type": "application/json",
                    "Accept": "text/event-stream",
                    "Origin": LIBRECHAT_URL,
                    "Referer": f"{LIBRECHAT_URL}/",
                    "User-Agent": UA,
                },
                method="POST",
            )
            try:
                resp = urllib.request.urlopen(req, timeout=90)
                ctype = (resp.headers.get("Content-Type") or "").lower()
                # LibreChat 0.8.2+ two-step resumable streams: POST returns {"streamId":"..."}, then GET /api/agents/chat/stream/<streamId>
                if "application/json" in ctype:
                    meta_raw = resp.read().decode("utf-8", errors="replace")
                    resp.close()
                    meta = json.loads(meta_raw)
                    sid = meta.get("streamId") or meta.get("stream_id") or ""
                    if not sid:
                        raise RuntimeError(f"Unexpected JSON from LibreChat chat: {meta_raw[:240]}")
                    sreq = urllib.request.Request(
                        f"{LIBRECHAT_URL}/api/agents/chat/stream/{sid}",
                        headers={
                            "Authorization": f"Bearer {tok}",
                            "Accept": "text/event-stream",
                            "Origin": LIBRECHAT_URL,
                            "Referer": f"{LIBRECHAT_URL}/",
                            "User-Agent": UA,
                        },
                        method="GET",
                    )
                    sresp = urllib.request.urlopen(sreq, timeout=90)
                    return sresp, f"{ep}/{mid}"
                return resp, f"{ep}/{mid}"
            except urllib.error.HTTPError as e:
                if e.code == 401 and attempt == 0 and self.refresh_token:
                    continue
                err_txt = e.read().decode("utf-8", errors="replace")[:300]
                raise RuntimeError(f"LibreChat HTTP {e.code} on {url}: {err_txt}")


def parse_librechat_sse_delta(raw_json_str, emitted_len):
    """Extract incremental text delta from LibreChat 0.8+ SSE event payloads."""
    try:
        obj = json.loads(raw_json_str)
    except Exception:
        return "", emitted_len

    # Pattern 1: LibreChat 0.8+ agents on_message_delta
    if obj.get("event") == "on_message_delta":
        content = ((obj.get("data") or {}).get("delta") or {}).get("content")
        if isinstance(content, list):
            txt = "".join(b.get("text", "") for b in content if isinstance(b, dict) and b.get("type") == "text")
            return txt, emitted_len + len(txt)
        if isinstance(content, str):
            return content, emitted_len + len(content)

    # Pattern 2: cumulative text field {"text": "..."}
    if isinstance(obj.get("text"), str) and not obj.get("final"):
        full = obj["text"]
        if len(full) > emitted_len:
            return full[emitted_len:], len(full)

    # Pattern 3: final response fallback if nothing streamed yet
    if obj.get("final") and emitted_len == 0:
        rm = obj.get("responseMessage") or {}
        if isinstance(rm.get("text"), str) and rm["text"]:
            return rm["text"], len(rm["text"])
        if isinstance(rm.get("content"), list):
            txt = "".join(b.get("text", "") for b in rm["content"] if isinstance(b, dict) and b.get("type") == "text")
            return txt, len(txt)

    return "", emitted_len


class ThreadedServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


TOOL_CALL_BLOCK_RE = re.compile(r"<tool_call>(.*?)(?:</tool_call>|$)", re.DOTALL | re.IGNORECASE)
DSML_ARTIFACT_RE = re.compile(r"</?\s*\|\s*DSML\s*\|[^>]*>", re.IGNORECASE)


def extract_tool_calls(full_text):
    """Parse <tool_call>{...}</tool_call> blocks into OpenAI tool_calls list + remaining clean text.
    Tolerates trailing model artifacts (e.g. DeepSeek DSML tags) inside or around <tool_call> blocks.
    """
    text = full_text or ""
    calls = []
    decoder = json.JSONDecoder()
    spans_to_remove = []

    for idx, m in enumerate(TOOL_CALL_BLOCK_RE.finditer(text)):
        inner = m.group(1)
        brace_pos = inner.find("{")
        if brace_pos < 0:
            continue
        try:
            obj, _ = decoder.raw_decode(inner, brace_pos)
            if not isinstance(obj, dict):
                continue
            name = str(obj.get("name") or "").strip()
            if not name:
                continue
            args = obj.get("arguments", {})
            args_str = args if isinstance(args, str) else json.dumps(args, ensure_ascii=False)
            calls.append({
                "id": f"call_lc_{int(time.time() * 1000)}_{idx}",
                "type": "function",
                "function": {"name": name, "arguments": args_str},
            })
            spans_to_remove.append((m.start(), m.end()))
        except Exception:
            continue

    if spans_to_remove:
        parts = []
        last = 0
        for s, e in spans_to_remove:
            parts.append(text[last:s])
            last = e
        parts.append(text[last:])
        clean_text = "".join(parts)
    else:
        clean_text = text

    clean_text = DSML_ARTIFACT_RE.sub("", clean_text).strip()
    return clean_text, calls


def make_handler(client):
    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass

        def _send_json(self, code, obj):
            raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            path = self.path.split("?", 1)[0]
            if path in ("/v1/models", "/models"):
                models = client.list_models()
                data = [{"id": m["id"], "object": "model", "owned_by": m["endpoint"]} for m in models]
                if not data:
                    data = [{"id": "default", "object": "model", "owned_by": "librechat"}]
                self._send_json(200, {"object": "list", "data": data})
                return
            if path == "/health":
                self._send_json(200, {"ok": True, "target": LIBRECHAT_URL})
                return
            self._send_json(404, {"error": {"message": "Not Found"}})

        def do_POST(self):
            path = self.path.split("?", 1)[0]
            if path not in ("/v1/chat/completions", "/chat/completions"):
                self._send_json(404, {"error": {"message": "Not Found"}})
                return
            cl = int(self.headers.get("Content-Length", "0") or "0")
            body = self.rfile.read(cl).decode("utf-8", errors="replace") if cl > 0 else "{}"
            try:
                req = json.loads(body)
            except Exception:
                self._send_json(400, {"error": {"message": "Invalid JSON"}})
                return

            want_stream = bool(req.get("stream", False))
            req_model = req.get("model", "auto")
            messages = req.get("messages") or []
            tools = req.get("tools") or None
            tool_choice = req.get("tool_choice")

            try:
                resp, resolved = client.stream_chat(req_model, messages, tools=tools, tool_choice=tool_choice)
            except Exception as e:
                self._send_json(502, {"error": {"message": str(e), "type": "upstream_error"}})
                return

            cid = f"chatcmpl-{int(time.time() * 1000)}"
            now = int(time.time())
            emitted_len = 0

            # When tools are provided, buffer full reply so we can cleanly extract <tool_call> blocks
            if want_stream and not tools:
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "close")
                self.send_header("Access-Control-Allow-Origin", "*")
                self.end_headers()
                self.close_connection = True
                try:
                    for raw_line in resp:
                        line = raw_line.decode("utf-8", errors="replace").strip()
                        if not line.startswith("data:"):
                            continue
                        d = line[5:].strip()
                        if not d or d == "[DONE]":
                            continue
                        delta, emitted_len = parse_librechat_sse_delta(d, emitted_len)
                        if delta:
                            chunk = {
                                "id": cid, "object": "chat.completion.chunk", "created": now, "model": resolved,
                                "choices": [{"index": 0, "delta": {"content": delta}, "finish_reason": None}],
                            }
                            self.wfile.write(f"data: {json.dumps(chunk, ensure_ascii=False)}\n\n".encode("utf-8"))
                            self.wfile.flush()
                finally:
                    resp.close()
                done_chunk = {
                    "id": cid, "object": "chat.completion.chunk", "created": now, "model": resolved,
                    "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                }
                self.wfile.write(f"data: {json.dumps(done_chunk)}\n\ndata: [DONE]\n\n".encode("utf-8"))
                self.wfile.flush()
            else:
                if want_stream:
                    # Send SSE headers immediately so upstream proxies (FreeLLM LAN / Cloudflare) don't time out while buffering tool_calls
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                    self.send_header("Cache-Control", "no-cache")
                    self.send_header("Connection", "close")
                    self.send_header("Access-Control-Allow-Origin", "*")
                    self.end_headers()
                    self.close_connection = True
                    try:
                        self.wfile.write(b": connected\n\n")
                        self.wfile.flush()
                    except (BrokenPipeError, ConnectionResetError):
                        resp.close()
                        return

                parts = []
                last_ping = time.time()
                try:
                    for raw_line in resp:
                        if want_stream and (time.time() - last_ping) >= 5.0:
                            try:
                                self.wfile.write(b": keepalive\n\n")
                                self.wfile.flush()
                            except (BrokenPipeError, ConnectionResetError):
                                return
                            last_ping = time.time()
                        line = raw_line.decode("utf-8", errors="replace").strip()
                        if not line.startswith("data:"):
                            continue
                        d = line[5:].strip()
                        if not d or d == "[DONE]":
                            continue
                        delta, emitted_len = parse_librechat_sse_delta(d, emitted_len)
                        if delta:
                            parts.append(delta)
                finally:
                    resp.close()
                full_text = "".join(parts)
                clean_text, parsed_calls = extract_tool_calls(full_text) if tools else (full_text, [])

                if want_stream:
                    try:
                        if clean_text:
                            chunk = {
                                "id": cid, "object": "chat.completion.chunk", "created": now, "model": resolved,
                                "choices": [{"index": 0, "delta": {"role": "assistant", "content": clean_text}, "finish_reason": None}],
                            }
                            self.wfile.write(f"data: {json.dumps(chunk, ensure_ascii=False)}\n\n".encode("utf-8"))
                        if parsed_calls:
                            tc_deltas = [
                                {"index": idx, "id": tc["id"], "type": "function", "function": tc["function"]}
                                for idx, tc in enumerate(parsed_calls)
                            ]
                            tchunk = {
                                "id": cid, "object": "chat.completion.chunk", "created": now, "model": resolved,
                                "choices": [{"index": 0, "delta": {"role": "assistant", "tool_calls": tc_deltas}, "finish_reason": None}],
                            }
                            self.wfile.write(f"data: {json.dumps(tchunk, ensure_ascii=False)}\n\n".encode("utf-8"))
                        done_chunk = {
                            "id": cid, "object": "chat.completion.chunk", "created": now, "model": resolved,
                            "choices": [{"index": 0, "delta": {}, "finish_reason": "tool_calls" if parsed_calls else "stop"}],
                        }
                        self.wfile.write(f"data: {json.dumps(done_chunk)}\n\ndata: [DONE]\n\n".encode("utf-8"))
                        self.wfile.flush()
                    except (BrokenPipeError, ConnectionResetError):
                        return
                else:
                    msg = {"role": "assistant", "content": clean_text if (clean_text or not parsed_calls) else None}
                    if parsed_calls:
                        msg["tool_calls"] = parsed_calls
                    self._send_json(200, {
                        "id": cid, "object": "chat.completion", "created": now, "model": resolved,
                        "choices": [{"index": 0, "message": msg, "finish_reason": "tool_calls" if parsed_calls else "stop"}],
                        "usage": {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0},
                    })

    return Handler


def main():
    client = LibreChatClient()
    if client.refresh_token or client.jwt:
        models = client.list_models()
        print(f"LibreChat Bridge ready -> {LIBRECHAT_URL} ({len(models)} models discovered)")
        for m in models[:10]:
            print(f"  - {m['id']}")
    else:
        print("WARNING: REFRESH_TOKEN / BEARER_TOKEN not set yet.")
    srv = ThreadedServer((HOST, PORT), make_handler(client))
    print(f"OpenAI-compatible endpoint listening on http://{HOST}:{PORT}/v1")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        srv.shutdown()


if __name__ == "__main__":
    main()
