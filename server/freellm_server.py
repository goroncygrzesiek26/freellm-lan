#!/usr/bin/env python3
"""
FreeLLM LAN — Standalone Server Edition (VPS / Docker / Linux / macOS)
Zero external dependencies (Python 3.9+ stdlib only).

Shares assets/catalog.json and assets/dashboard.html with the Android APK.
Supports:
  - POST /v1/chat/completions  (OpenAI non-stream & SSE)
  - POST /v1/responses         (OpenAI Responses API for Codex CLI — non-stream, SSE, tool calls)
  - POST /v1/messages          (Anthropic Messages API for Claude Code — non-stream, SSE, tool_use/tool_result)
  - POST /v1/messages/count_tokens
  - GET  /v1/models, GET /api/ping, GET / (web dashboard), /admin/*
  - /v1/v1/* double-prefix normalization
  - Multi-key pool per provider (round-robin + per-key cooldown + provider-diverse failover)
  - JSON & .env key pool import/export (100% compatible with FreeLLM LAN Android app)
  - Optional ADMIN_PASSWORD (HTTP Basic Auth for / and /admin/* on public VPS)
"""

import base64
import collections
import hmac
import http.server
import json
import os
import re
import secrets
import socket
import socketserver
import threading
import time
import urllib.error
import urllib.request

ROOT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS_DIR = os.path.join(ROOT_DIR, "assets")
DATA_DIR = os.environ.get("DATA_DIR", os.path.join(ROOT_DIR, "data"))
HOST = os.environ.get("HOST", "0.0.0.0")
PORT = int(os.environ.get("PORT", "8787"))
ADMIN_PASSWORD = os.environ.get("ADMIN_PASSWORD", "").strip()
PUBLIC_URL = os.environ.get("PUBLIC_URL", "").strip().rstrip("/")
CATALOG_FEED_URL = os.environ.get(
    "CATALOG_FEED_URL",
    "https://raw.githubusercontent.com/goroncygrzesiek26/freellm-lan/main/assets/catalog.json",
)
VERSION = "1.3.0-server"


def get_local_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def mask_key(k):
    if not k:
        return ""
    if len(k) <= 8:
        return "••••"
    return k[:4] + "••••" + k[-4:]


def truncate(s, n=160):
    s = re.sub(r"\s+", " ", str(s or "")).strip()
    return (s[:n] + "...") if len(s) > n else s


class ServerStore:
    def __init__(self, data_dir):
        self.data_dir = data_dir
        os.makedirs(self.data_dir, exist_ok=True)
        self.config_path = os.path.join(self.data_dir, "config.json")
        self.synced_catalog_path = os.path.join(self.data_dir, "catalog_synced.json")
        self.lock = threading.RLock()

        self.config = self._load_config()
        if os.environ.get("UNIFIED_KEY"):
            self.config["unifiedKey"] = os.environ["UNIFIED_KEY"].strip()
        if not self.config.get("unifiedKey"):
            self.config["unifiedKey"] = "fla_lan_" + secrets.token_hex(18)
            self._save_config()

        self.providers = {}
        self.models = []
        self.catalog_version = "bundled"
        self.metrics = {}
        self.key_cooldowns = {}
        self.key_rr = {}
        self.recent_logs = collections.deque(maxlen=60)
        self.total_requests = 0
        self.last_error = ""
        self.reload_catalog()

    def _load_config(self):
        if os.path.exists(self.config_path):
            try:
                with open(self.config_path, "r", encoding="utf-8") as f:
                    return json.load(f)
            except Exception:
                pass
        return {
            "unifiedKey": "",
            "routingMode": "smart",
            "pinnedModel": "auto",
            "requireAuth": True,
            "keys": {},
            "customProviders": [],
        }

    def _save_config(self):
        tmp = self.config_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(self.config, f, ensure_ascii=False, indent=2)
        os.replace(tmp, self.config_path)

    def reload_catalog(self):
        with self.lock:
            self.providers = {}
            self.models = []
            bundled_path = os.path.join(ASSETS_DIR, "catalog.json")
            try:
                with open(bundled_path, "r", encoding="utf-8") as f:
                    bundled = json.load(f)
            except Exception as e:
                self.last_error = f"Catalog load error: {e}"
                return

            if os.path.exists(self.synced_catalog_path):
                try:
                    with open(self.synced_catalog_path, "r", encoding="utf-8") as f:
                        synced = json.load(f)
                    self._apply_catalog(synced)
                    self._merge_missing_bundled(bundled)
                except Exception:
                    self._apply_catalog(bundled)
            else:
                self._apply_catalog(bundled)

            for cp in self.config.get("customProviders", []):
                pid = cp.get("id", "")
                burl = (cp.get("baseUrl") or "").rstrip("/")
                if not pid or not burl:
                    continue
                self.providers[pid] = {
                    "id": pid,
                    "name": cp.get("name") or pid,
                    "baseUrl": burl,
                    "keyless": bool(cp.get("keyless", False)),
                    "keyUrl": "",
                    "defaultKey": "",
                    "custom": True,
                }
                def_m = (cp.get("defaultModel") or "").strip()
                if def_m:
                    self.models.append({
                        "platform": pid,
                        "modelId": def_m,
                        "displayName": f"{def_m} ({cp.get('name') or pid})",
                        "intelligenceRank": 50,
                        "speedRank": 20,
                        "sizeLabel": "Custom",
                        "contextWindow": 128000,
                        "quotaLabel": "Custom endpoint",
                        "supportsTools": True,
                        "supportsVision": False,
                    })

    def _apply_catalog(self, cat):
        self.catalog_version = str(cat.get("version", "bundled"))
        for p in cat.get("providers", []):
            burl = (p.get("baseUrl") or "").rstrip("/")
            if not p.get("id") or not burl:
                continue
            self.providers[p["id"]] = {
                "id": p["id"],
                "name": p.get("name", p["id"]),
                "baseUrl": burl,
                "keyless": bool(p.get("keyless", False)),
                "keyUrl": p.get("keyUrl", ""),
                "defaultKey": p.get("defaultKey", ""),
                "custom": False,
            }
        for m in cat.get("models", []):
            pid = m.get("platform", "")
            mid = m.get("modelId", "")
            if pid not in self.providers or not mid or m.get("enabled") is False:
                continue
            self.models.append(m)

    def _merge_missing_bundled(self, bundled):
        added = set()
        for p in bundled.get("providers", []):
            pid = p.get("id", "")
            burl = (p.get("baseUrl") or "").rstrip("/")
            if not pid or not burl:
                continue
            if pid not in self.providers:
                self.providers[pid] = {
                    "id": pid,
                    "name": p.get("name", pid),
                    "baseUrl": burl,
                    "keyless": bool(p.get("keyless", False)),
                    "keyUrl": p.get("keyUrl", ""),
                    "defaultKey": p.get("defaultKey", ""),
                    "custom": False,
                }
                added.add(pid)
            elif p.get("defaultKey"):
                self.providers[pid]["defaultKey"] = p["defaultKey"]
        existing_plats = {m["platform"] for m in self.models}
        for m in bundled.get("models", []):
            pid = m.get("platform", "")
            if pid in self.providers and (pid not in existing_plats or pid in added):
                self.models.append(m)

    def sync_catalog(self):
        req = urllib.request.Request(CATALOG_FEED_URL, headers={"User-Agent": "FreeLLMLAN-Server/1.3"})
        with urllib.request.urlopen(req, timeout=20) as r:
            if r.status != 200:
                raise RuntimeError(f"HTTP {r.status}")
            feed = json.loads(r.read().decode("utf-8"))
        if not feed.get("models"):
            raise RuntimeError("Invalid catalog feed (empty models)")
        tmp = self.synced_catalog_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(feed, f, ensure_ascii=False, indent=2)
        os.replace(tmp, self.synced_catalog_path)
        self.reload_catalog()
        return self.catalog_version

    def get_keys(self, platform):
        with self.lock:
            return list(self.config.setdefault("keys", {}).get(platform, []))

    def add_key(self, platform, key):
        key = (key or "").strip()
        if not key:
            return
        with self.lock:
            ks = self.config.setdefault("keys", {}).setdefault(platform, [])
            if key not in ks:
                ks.append(key)
                self._save_config()

    def remove_key(self, platform, idx):
        with self.lock:
            ks = self.config.setdefault("keys", {}).get(platform, [])
            if 0 <= idx < len(ks):
                removed = ks.pop(idx)
                self.key_cooldowns.pop(f"{platform}::{removed}", None)
                if not ks:
                    self.config["keys"].pop(platform, None)
                self._save_config()

    def has_usable_auth(self, p):
        return bool(p and (self.get_keys(p["id"]) or p.get("keyless")))

    def pick_next_key(self, platform, tried_keys):
        with self.lock:
            ks = self.get_keys(platform)
            if not ks:
                return ""
            now = time.time()
            n = len(ks)
            start = self.key_rr.get(platform, 0) % n
            for i in range(n):
                idx = (start + i) % n
                k = ks[idx]
                if tried_keys and k in tried_keys:
                    continue
                if self.key_cooldowns.get(f"{platform}::{k}", 0) <= now:
                    self.key_rr[platform] = (idx + 1) % n
                    return k
            for i in range(n):
                idx = (start + i) % n
                k = ks[idx]
                if tried_keys and k in tried_keys:
                    continue
                self.key_rr[platform] = (idx + 1) % n
                return k
            return None

    def record_key_failure(self, platform, key, status):
        if not key:
            return
        now = time.time()
        with self.lock:
            if status == 429:
                self.key_cooldowns[f"{platform}::{key}"] = now + 90
            elif status in (401, 403):
                self.key_cooldowns[f"{platform}::{key}"] = now + 300
            elif status >= 500 or status == 0:
                self.key_cooldowns[f"{platform}::{key}"] = now + 20

    def record_key_success(self, platform, key):
        if not key:
            return
        with self.lock:
            self.key_cooldowns.pop(f"{platform}::{key}", None)

    def get_metrics(self, full_id):
        with self.lock:
            m = self.metrics.get(full_id)
            if not m:
                m = {"cooldownUntil": 0, "successCount": 0, "errorCount": 0, "rateLimitHits": 0, "avgLatencyMs": 0, "lastError": ""}
                self.metrics[full_id] = m
            return m

    def record_success(self, full_id, dt_ms):
        with self.lock:
            m = self.get_metrics(full_id)
            m["successCount"] += 1
            m["cooldownUntil"] = 0
            m["lastError"] = ""
            m["avgLatencyMs"] = dt_ms if m["avgLatencyMs"] == 0 else (m["avgLatencyMs"] * 3 + dt_ms) // 4

    def record_failure(self, full_id, status, err):
        with self.lock:
            m = self.get_metrics(full_id)
            m["errorCount"] += 1
            m["lastError"] = err or f"HTTP {status}"
            now = time.time()
            if status == 429:
                m["rateLimitHits"] += 1
                m["cooldownUntil"] = now + 90
            elif status >= 500 or status == 0:
                m["cooldownUntil"] = now + 30
            elif status in (401, 403):
                m["cooldownUntil"] = now + 300

    def add_log(self, endpoint, req_model, resolved, status, dt_ms, err=""):
        with self.lock:
            self.total_requests += 1
            self.recent_logs.appendleft({
                "ts": int(time.time() * 1000),
                "endpoint": endpoint,
                "requestedModel": req_model or "auto",
                "resolvedModel": resolved or "-",
                "status": status,
                "latencyMs": int(dt_ms),
                "error": err or "",
            })

    def add_custom_provider(self, cid, name, base_url, api_key, default_model):
        clean_id = re.sub(r"[^a-z0-9_-]", "", (cid or "").lower()) or f"custom_{int(time.time()) % 10000}"
        with self.lock:
            cps = [c for c in self.config.setdefault("customProviders", []) if c.get("id") != clean_id]
            cps.append({
                "id": clean_id,
                "name": (name or "").strip() or clean_id,
                "baseUrl": base_url.strip().rstrip("/"),
                "keyless": not bool((api_key or "").strip()),
                "defaultModel": (default_model or "").strip(),
            })
            self.config["customProviders"] = cps
            self._save_config()
            if (api_key or "").strip():
                self.add_key(clean_id, api_key.strip())
            self.reload_catalog()

    def delete_custom_provider(self, cid):
        with self.lock:
            self.config["customProviders"] = [c for c in self.config.get("customProviders", []) if c.get("id") != cid]
            self.config.setdefault("keys", {}).pop(cid, None)
            self._save_config()
            self.reload_catalog()

    def export_keys_json(self):
        with self.lock:
            keys_out = {pid: list(ks) for pid, ks in self.config.get("keys", {}).items() if ks}
            return {
                "format": "freellm-lan-keys-v1",
                "keys": keys_out,
                "customProviders": list(self.config.get("customProviders", [])),
            }

    def import_keys_bundle(self, raw):
        text = (raw or "").strip()
        if not text:
            raise ValueError("Empty input")
        added_keys = 0
        added_provs = 0
        if text.startswith("{"):
            root = json.loads(text)
            for cp in root.get("customProviders", []) or []:
                burl = (cp.get("baseUrl") or "").strip()
                if burl:
                    self.add_custom_provider(cp.get("id", ""), cp.get("name", ""), burl, cp.get("apiKey", ""), cp.get("defaultModel", ""))
                    added_provs += 1
            keys_obj = root.get("keys") if isinstance(root.get("keys"), dict) else root
            for pid, val in keys_obj.items():
                pid_l = pid.strip().lower()
                if pid_l in ("format", "customproviders"):
                    continue
                before = set(self.get_keys(pid_l))
                vals = val if isinstance(val, list) else ([val] if isinstance(val, str) else [])
                for k in vals:
                    ks = str(k).strip()
                    if ks and ks not in before:
                        self.add_key(pid_l, ks)
                        before.add(ks)
                        added_keys += 1
        else:
            for line in text.splitlines():
                l = line.strip()
                if not l or l.startswith("#"):
                    continue
                if l.startswith("export "):
                    l = l[7:].strip()
                if "=" not in l:
                    continue
                rk, val = l.split("=", 1)
                val = val.strip().strip('"').strip("'")
                if not val:
                    continue
                pid = re.sub(r"_[0-9]+$", "", rk.strip().lower().replace("_api_key", "").replace("_key", "").replace("_token", ""))
                pid = {"gemini": "google", "nvapi": "nvidia", "nvidia_nim": "nvidia", "hf": "huggingface"}.get(pid, pid)
                if val not in self.get_keys(pid):
                    self.add_key(pid, val)
                    added_keys += 1
        return {"ok": True, "addedKeys": added_keys, "addedProviders": added_provs}

    def build_state(self, host_header="", proto="http"):
        with self.lock:
            now = time.time()
            if PUBLIC_URL:
                base_url = f"{PUBLIC_URL}/v1"
            elif host_header:
                base_url = f"{proto}://{host_header}/v1"
            else:
                base_url = f"http://{get_local_ip()}:{PORT}/v1"

            p_list = []
            for p in self.providers.values():
                ks = self.get_keys(p["id"])
                k_objs = []
                for idx, k in enumerate(ks):
                    cd = max(0, int(self.key_cooldowns.get(f"{p['id']}::{k}", 0) - now))
                    k_objs.append({"index": idx, "masked": mask_key(k), "cooldownSec": cd})
                p_list.append({
                    "id": p["id"],
                    "name": p["name"],
                    "baseUrl": p["baseUrl"],
                    "keyless": p["keyless"],
                    "custom": p["custom"],
                    "keyUrl": p.get("keyUrl", ""),
                    "hasKey": bool(ks),
                    "keyCount": len(ks),
                    "keyMasked": mask_key(ks[0]) if ks else "",
                    "keys": k_objs,
                    "ready": bool(ks) or p["keyless"],
                })

            m_list = []
            ready_cnt = 0
            for m in self.models:
                p = self.providers.get(m["platform"])
                ready = self.has_usable_auth(p)
                if ready:
                    ready_cnt += 1
                fid = f"{m['platform']}:{m['modelId']}"
                mm = self.get_metrics(fid)
                m_list.append({
                    "id": fid,
                    "platform": m["platform"],
                    "modelId": m["modelId"],
                    "displayName": m.get("displayName", m["modelId"]),
                    "sizeLabel": m.get("sizeLabel", ""),
                    "contextWindow": m.get("contextWindow", 0),
                    "quotaLabel": m.get("quotaLabel", ""),
                    "intelligenceRank": m.get("intelligenceRank", 99),
                    "speedRank": m.get("speedRank", 20),
                    "supportsTools": m.get("supportsTools", False),
                    "supportsVision": m.get("supportsVision", False),
                    "ready": ready,
                    "cooldownSec": max(0, int(mm["cooldownUntil"] - now)),
                    "successCount": mm["successCount"],
                    "errorCount": mm["errorCount"],
                    "avgLatencyMs": mm["avgLatencyMs"],
                })

            return {
                "running": True,
                "serverMode": True,
                "port": PORT,
                "lanIp": get_local_ip(),
                "baseUrl": base_url,
                "unifiedKey": self.config["unifiedKey"],
                "routingMode": self.config.get("routingMode", "smart"),
                "pinnedModel": self.config.get("pinnedModel", "auto"),
                "batteryGuard": False,
                "requireAuth": bool(self.config.get("requireAuth", True)),
                "batteryPercent": -1,
                "charging": True,
                "totalRequests": self.total_requests,
                "catalogVersion": self.catalog_version,
                "lastError": self.last_error,
                "readyModelCount": ready_cnt,
                "totalModelCount": len(m_list),
                "providers": p_list,
                "models": m_list,
                "logs": list(self.recent_logs),
            }


class ModelRouter:
    def __init__(self, store):
        self.store = store

    def _score(self, m, mode, now):
        intel = 1.0 / (1.0 + max(0, m.get("intelligenceRank", 99)) * 0.04)
        speed = 1.0 / (1.0 + max(0, m.get("speedRank", 20)) * 0.05)
        mm = self.store.get_metrics(f"{m['platform']}:{m['modelId']}")
        tot = mm["successCount"] + mm["errorCount"]
        rel = 0.80 if tot == 0 else (mm["successCount"] + 1.0) / (tot + 2.0)
        rel -= min(0.4, mm["rateLimitHits"] * 0.08)
        if mm["avgLatencyMs"] > 0:
            speed = (speed + 1.0 / (1.0 + mm["avgLatencyMs"] / 4000.0)) * 0.5
        if mm["cooldownUntil"] > now:
            rel -= 0.5
        if mode == "fast":
            return 0.55 * speed + 0.35 * rel + 0.10 * intel
        if mode == "reliable":
            return 0.70 * rel + 0.15 * speed + 0.15 * intel
        return 0.55 * intel + 0.35 * rel + 0.10 * speed

    def select_candidates(self, req_model, needs_tools=False):
        req = (req_model or "auto").strip() or "auto"
        pinned = self.store.config.get("pinnedModel", "auto")
        if req.lower() == "auto" and pinned.lower() != "auto":
            req = pinned
        now = time.time()
        mode = self.store.config.get("routingMode", "smart")

        if req.lower() != "auto" and ":" in req:
            pid, mid = req.split(":", 1)
            p = self.store.providers.get(pid)
            if p and self.store.has_usable_auth(p):
                matched = next((m for m in self.store.models if m["platform"] == pid and m["modelId"] == mid), None)
                if not matched:
                    matched = {"platform": pid, "modelId": mid, "displayName": mid}
                return [(p, matched, 1.0)]

        if req.lower() != "auto":
            exact = []
            for m in self.store.models:
                if m["modelId"].lower() == req.lower() or m.get("displayName", "").lower() == req.lower():
                    p = self.store.providers.get(m["platform"])
                    if p and self.store.has_usable_auth(p):
                        exact.append((p, m, self._score(m, mode, now)))
            if exact:
                exact.sort(key=lambda x: x[2], reverse=True)
                return exact

        ready, cooled = [], []
        for m in self.store.models:
            p = self.store.providers.get(m["platform"])
            if not p or not self.store.has_usable_auth(p):
                continue
            fid = f"{m['platform']}:{m['modelId']}"
            sc = self._score(m, mode, now)
            has_user_key = bool(self.store.get_keys(p["id"])) or bool(p.get("custom") or p.get("isCustom"))
            if has_user_key:
                sc += 0.60 if needs_tools else 0.35
            if needs_tools and not m.get("supportsTools", True):
                sc -= 0.50
            if self.store.get_metrics(fid)["cooldownUntil"] > now:
                cooled.append((p, m, sc))
            else:
                ready.append((p, m, sc))
        ready.sort(key=lambda x: x[2], reverse=True)
        cooled.sort(key=lambda x: x[2], reverse=True)
        return ready + cooled

    def _open_upstream(self, provider, path, payload_dict, api_key):
        url = provider["baseUrl"] + path
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "User-Agent": "FreeLLMLAN-Server/1.3",
        }
        key = api_key or provider.get("defaultKey", "")
        if key:
            headers["Authorization"] = f"Bearer {key}"
        data = json.dumps(payload_dict).encode("utf-8")
        req = urllib.request.Request(url, data=data, headers=headers, method="POST")
        return urllib.request.urlopen(req, timeout=180)

    def execute_non_stream(self, req_body, endpoint_tag):
        req_model = req_body.get("model", "auto")
        needs_tools = bool(req_body.get("tools"))
        cands = self.select_candidates(req_model, needs_tools=needs_tools)
        if not cands:
            err = "No ready models available."
            self.store.add_log(endpoint_tag, req_model, "-", 503, 0, err)
            return 503, None, None, err, 0

        tries, max_tries = 0, 12
        failed_provs = set()
        last_status, last_err = 502, "All upstream candidates failed"
        t_total = time.time()

        for p, m, _ in cands:
            if tries >= max_tries:
                break
            if p["id"] in failed_provs:
                continue
            fid = f"{m['platform']}:{m['modelId']}"
            tried_keys = set()
            key_budget = max(1, len(self.store.get_keys(p["id"])))
            for _ in range(key_budget):
                if tries >= max_tries:
                    break
                api_key = self.store.pick_next_key(p["id"], tried_keys)
                if api_key is None:
                    break
                if api_key:
                    tried_keys.add(api_key)
                tries += 1
                t0 = time.time()
                payload = dict(req_body)
                payload["model"] = m["modelId"]
                payload["stream"] = False
                try:
                    with self._open_upstream(p, "/chat/completions", payload, api_key) as r:
                        body = r.read().decode("utf-8", errors="replace")
                        dt = int((time.time() - t0) * 1000)
                        self.store.record_key_success(p["id"], api_key)
                        self.store.record_success(fid, dt)
                        self.store.add_log(endpoint_tag, req_model, fid, r.status, dt, "")
                        return r.status, body, fid, "", dt
                except urllib.error.HTTPError as e:
                    code = e.code
                    ebody = e.read().decode("utf-8", errors="replace")
                    last_status = code
                    last_err = f"{fid} HTTP {code}: {truncate(ebody)}"
                    self.store.record_key_failure(p["id"], api_key, code)
                    if code in (429, 401, 403):
                        continue
                    self.store.record_failure(fid, code, last_err)
                    if code >= 500:
                        failed_provs.add(p["id"])
                    break
                except Exception as e:
                    last_status = 502
                    last_err = f"{fid} error: {e}"
                    self.store.record_failure(fid, 0, last_err)
                    failed_provs.add(p["id"])
                    break
            if p["id"] not in failed_provs and last_status in (429, 401, 403):
                self.store.record_failure(fid, last_status, last_err)
                failed_provs.add(p["id"])

        dt_tot = int((time.time() - t_total) * 1000)
        self.store.add_log(endpoint_tag, req_model, "failover-exhausted", last_status, dt_tot, last_err)
        return last_status, None, None, last_err, dt_tot

    def _stream_failover(self, oai_req, endpoint_tag, on_stream_open):
        req_model = oai_req.get("model", "auto")
        needs_tools = bool(oai_req.get("tools"))
        cands = self.select_candidates(req_model, needs_tools=needs_tools)
        if not cands:
            return False
        tries, max_tries = 0, 12
        failed_provs = set()
        t_total = time.time()
        last_status, last_err = 502, "All streaming candidates failed"
        for p, m, _ in cands:
            if tries >= max_tries:
                break
            if p["id"] in failed_provs:
                continue
            fid = f"{m['platform']}:{m['modelId']}"
            tried_keys = set()
            key_budget = max(1, len(self.store.get_keys(p["id"])))
            last_code = 0
            for _ in range(key_budget):
                if tries >= max_tries:
                    break
                api_key = self.store.pick_next_key(p["id"], tried_keys)
                if api_key is None:
                    break
                if api_key:
                    tried_keys.add(api_key)
                tries += 1
                t0 = time.time()
                payload = dict(oai_req)
                payload["model"] = m["modelId"]
                payload["stream"] = True
                try:
                    resp = self._open_upstream(p, "/chat/completions", payload, api_key)
                    try:
                        on_stream_open(resp, fid)
                    except (BrokenPipeError, ConnectionResetError):
                        dt = int((time.time() - t0) * 1000)
                        self.store.add_log(endpoint_tag, req_model, fid, 499, dt, "Client closed stream")
                        return True
                    finally:
                        resp.close()
                    dt = int((time.time() - t0) * 1000)
                    self.store.record_key_success(p["id"], api_key)
                    self.store.record_success(fid, dt)
                    self.store.add_log(endpoint_tag, req_model, fid, 200, dt, "")
                    return True
                except urllib.error.HTTPError as e:
                    last_code = e.code
                    ebody = e.read().decode("utf-8", errors="replace")
                    last_status = last_code
                    last_err = f"{fid} HTTP {last_code}: {truncate(ebody)}"
                    self.store.record_key_failure(p["id"], api_key, last_code)
                    if last_code in (429, 401, 403):
                        continue
                    self.store.record_failure(fid, last_code, last_err)
                    if last_code >= 500:
                        failed_provs.add(p["id"])
                    break
                except Exception as e:
                    last_status = 502
                    last_err = f"{fid} error: {e}"
                    self.store.record_failure(fid, 0, last_err)
                    failed_provs.add(p["id"])
                    break
            if p["id"] not in failed_provs and last_code in (429, 401, 403):
                self.store.record_failure(fid, last_code, last_err)
                failed_provs.add(p["id"])
        dt_tot = int((time.time() - t_total) * 1000)
        self.store.add_log(endpoint_tag, req_model, "stream-failed", last_status, dt_tot, last_err)
        return False

    # -------- Translators: Responses API (/v1/responses) & Anthropic (/v1/messages) --------

    @staticmethod
    def _extract_text(content):
        if content is None:
            return ""
        if isinstance(content, str):
            return content
        if isinstance(content, list):
            parts = []
            for el in content:
                if isinstance(el, str):
                    parts.append(el)
                elif isinstance(el, dict) and (el.get("type") in ("text", "input_text", "output_text") or "text" in el):
                    parts.append(str(el.get("text", "")))
            return "\n".join(parts)
        return str(content)

    def responses_to_oai(self, req):
        oai = {"model": req.get("model", "auto"), "stream": bool(req.get("stream", False))}
        if req.get("max_output_tokens") is not None:
            oai["max_tokens"] = int(req["max_output_tokens"])
        elif req.get("max_tokens") is not None:
            oai["max_tokens"] = int(req["max_tokens"])
        for k in ("temperature", "top_p"):
            if req.get(k) is not None:
                oai[k] = req[k]
        msgs = []
        if (req.get("instructions") or "").strip():
            msgs.append({"role": "system", "content": req["instructions"].strip()})
        inp = req.get("input")
        if isinstance(inp, str):
            msgs.append({"role": "user", "content": inp})
        elif isinstance(inp, list):
            for i, it in enumerate(inp):
                if isinstance(it, str):
                    msgs.append({"role": "user", "content": it})
                    continue
                if not isinstance(it, dict):
                    continue
                tp = it.get("type", "message")
                if tp == "function_call":
                    tc = {
                        "id": it.get("call_id") or it.get("id") or f"call_{i}",
                        "type": "function",
                        "function": {"name": it.get("name", ""), "arguments": it.get("arguments", "{}")},
                    }
                    if msgs and msgs[-1].get("role") == "assistant":
                        msgs[-1].setdefault("tool_calls", []).append(tc)
                    else:
                        msgs.append({"role": "assistant", "content": None, "tool_calls": [tc]})
                elif tp == "function_call_output":
                    out_v = it.get("output", "")
                    msgs.append({"role": "tool", "tool_call_id": it.get("call_id", ""), "content": out_v if isinstance(out_v, str) else json.dumps(out_v)})
                elif tp == "message" or "role" in it:
                    role = "system" if it.get("role") == "developer" else it.get("role", "user")
                    msgs.append({"role": role, "content": self._extract_text(it.get("content"))})
        oai["messages"] = msgs
        if req.get("tools"):
            oai_tools = []
            for tl in req["tools"]:
                if isinstance(tl, dict) and tl.get("type") == "function":
                    if "function" in tl:
                        oai_tools.append(tl)
                    else:
                        fn = {"name": tl.get("name", "")}
                        if "description" in tl:
                            fn["description"] = tl["description"]
                        if "parameters" in tl:
                            fn["parameters"] = tl["parameters"]
                        oai_tools.append({"type": "function", "function": fn})
            if oai_tools:
                oai["tools"] = oai_tools
        if req.get("tool_choice") is not None:
            tc = req["tool_choice"]
            if isinstance(tc, str):
                oai["tool_choice"] = tc
            elif isinstance(tc, dict) and tc.get("type") == "function" and tc.get("name"):
                oai["tool_choice"] = {"type": "function", "function": {"name": tc["name"]}}
        return oai

    def oai_to_responses(self, oai_body, resolved_model):
        oai = json.loads(oai_body)
        now = int(time.time())
        ts = int(time.time() * 1000)
        output, full_text = [], []
        ch = (oai.get("choices") or [{}])[0]
        msg = ch.get("message") or {}
        text = msg.get("content") or ""
        tcs = msg.get("tool_calls") or []
        if text or not tcs:
            full_text.append(text)
            output.append({
                "id": f"msg_{ts}", "type": "message", "status": "completed", "role": "assistant",
                "content": [{"type": "output_text", "text": text, "annotations": []}],
            })
        for i, tc in enumerate(tcs):
            fn = tc.get("function") or {}
            output.append({
                "id": f"fc_{ts}_{i}", "type": "function_call", "status": "completed",
                "call_id": tc.get("id", f"call_{i}"), "name": fn.get("name", ""), "arguments": fn.get("arguments", "{}"),
            })
        u = oai.get("usage") or {}
        in_t, out_t = int(u.get("prompt_tokens", 0) or 0), int(u.get("completion_tokens", 0) or 0)
        return {
            "id": f"resp_{ts}", "object": "response", "created_at": now, "status": "completed",
            "error": None, "model": resolved_model or oai.get("model", "auto"),
            "output": output, "output_text": "".join(full_text),
            "usage": {"input_tokens": in_t, "output_tokens": out_t, "total_tokens": in_t + out_t},
        }

    def anthropic_to_oai(self, anth):
        oai = {"model": anth.get("model", "auto"), "stream": bool(anth.get("stream", False))}
        if anth.get("max_tokens") is not None:
            oai["max_tokens"] = int(anth["max_tokens"])
        for k in ("temperature", "top_p"):
            if anth.get(k) is not None:
                oai[k] = anth[k]
        if anth.get("stop_sequences"):
            oai["stop"] = anth["stop_sequences"]
        msgs = []
        sys_txt = self._extract_text(anth.get("system"))
        if sys_txt:
            msgs.append({"role": "system", "content": sys_txt})
        for i, m in enumerate(anth.get("messages") or []):
            role = m.get("role", "user")
            c = m.get("content")
            if isinstance(c, list):
                tparts, tcalls, tresults = [], [], []
                for j, blk in enumerate(c):
                    if not isinstance(blk, dict):
                        continue
                    bt = blk.get("type", "")
                    if bt == "text":
                        tparts.append(blk.get("text", ""))
                    elif bt == "tool_use":
                        inp = blk.get("input", {})
                        tcalls.append({
                            "id": blk.get("id", f"toolu_{i}_{j}"),
                            "type": "function",
                            "function": {"name": blk.get("name", ""), "arguments": json.dumps(inp) if not isinstance(inp, str) else inp},
                        })
                    elif bt == "tool_result":
                        tresults.append({"role": "tool", "tool_call_id": blk.get("tool_use_id", ""), "content": self._extract_text(blk.get("content"))})
                if tparts or tcalls:
                    om = {"role": role, "content": "\n".join(tparts) if tparts else None}
                    if tcalls:
                        om["tool_calls"] = tcalls
                    msgs.append(om)
                msgs.extend(tresults)
            else:
                msgs.append({"role": role, "content": self._extract_text(c)})
        oai["messages"] = msgs
        if anth.get("tools"):
            oai_tools = []
            for tl in anth["tools"]:
                if isinstance(tl, dict) and tl.get("name"):
                    fn = {"name": tl["name"]}
                    if "description" in tl:
                        fn["description"] = tl["description"]
                    if "input_schema" in tl:
                        fn["parameters"] = tl["input_schema"]
                    elif "parameters" in tl:
                        fn["parameters"] = tl["parameters"]
                    oai_tools.append({"type": "function", "function": fn})
            if oai_tools:
                oai["tools"] = oai_tools
        tc = anth.get("tool_choice")
        if isinstance(tc, dict):
            tct = tc.get("type")
            if tct == "auto":
                oai["tool_choice"] = "auto"
            elif tct == "any":
                oai["tool_choice"] = "required"
            elif tct == "none":
                oai["tool_choice"] = "none"
            elif tct == "tool" and tc.get("name"):
                oai["tool_choice"] = {"type": "function", "function": {"name": tc["name"]}}
        return oai

    def oai_to_anthropic(self, oai_body, resolved_model):
        oai = json.loads(oai_body)
        ts = int(time.time() * 1000)
        ch = (oai.get("choices") or [{}])[0]
        msg = ch.get("message") or {}
        text = msg.get("content") or ""
        tcs = msg.get("tool_calls") or []
        content = []
        if text or not tcs:
            content.append({"type": "text", "text": text})
        for i, tc in enumerate(tcs):
            fn = tc.get("function") or {}
            try:
                parsed = json.loads(fn.get("arguments") or "{}")
            except Exception:
                parsed = {}
            content.append({"type": "tool_use", "id": tc.get("id", f"toolu_{ts}_{i}"), "name": fn.get("name", ""), "input": parsed})
        fr = ch.get("finish_reason", "stop")
        stop_reason = "tool_use" if (tcs or fr == "tool_calls") else ("max_tokens" if fr == "length" else "end_turn")
        u = oai.get("usage") or {}
        return {
            "id": f"msg_{ts}", "type": "message", "role": "assistant",
            "model": resolved_model or oai.get("model", "auto"),
            "content": content, "stop_reason": stop_reason, "stop_sequence": None,
            "usage": {"input_tokens": int(u.get("prompt_tokens", 0) or 0), "output_tokens": int(u.get("completion_tokens", 0) or 0)},
        }


class ThreadedHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def make_handler(store, router):
    class Handler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass

        def _send_cors(self):
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Authorization, Content-Type, X-API-Key, anthropic-version, anthropic-beta")

        def _send_json(self, code, obj, extra_headers=None):
            raw = (obj if isinstance(obj, str) else json.dumps(obj, ensure_ascii=False)).encode("utf-8")
            self.send_response(code)
            self._send_cors()
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            if extra_headers:
                for k, v in extra_headers.items():
                    self.send_header(k, v)
            self.end_headers()
            self.wfile.write(raw)

        def _send_html(self, code, html):
            raw = html.encode("utf-8")
            self.send_response(code)
            self._send_cors()
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _start_sse(self, resolved_model):
            self.send_response(200)
            self._send_cors()
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "close")
            self.send_header("X-FreeLLM-Model", resolved_model)
            self.end_headers()
            self.close_connection = True

        def _sse_event(self, event_name, payload_obj):
            chunk = f"event: {event_name}\ndata: {json.dumps(payload_obj, ensure_ascii=False)}\n\n".encode("utf-8")
            self.wfile.write(chunk)
            self.wfile.flush()

        def _read_body(self):
            cl = int(self.headers.get("Content-Length", "0") or "0")
            return self.rfile.read(cl).decode("utf-8", errors="replace") if cl > 0 else ""

        def _check_admin_auth(self):
            if not ADMIN_PASSWORD:
                return True
            auth = self.headers.get("Authorization", "")
            if auth.startswith("Basic "):
                try:
                    decoded = base64.b64decode(auth[6:]).decode("utf-8")
                    pw = decoded.split(":", 1)[1] if ":" in decoded else decoded
                    if hmac.compare_digest(pw, ADMIN_PASSWORD):
                        return True
                except Exception:
                    pass
            self.send_response(401)
            self.send_header("WWW-Authenticate", 'Basic realm="FreeLLM LAN Admin"')
            self.send_header("Content-Length", "12")
            self.end_headers()
            self.wfile.write(b"Unauthorized")
            return False

        def _check_api_auth(self):
            if not store.config.get("requireAuth", True):
                return True
            uk = store.config["unifiedKey"]
            auth = self.headers.get("Authorization", "")
            if auth.startswith("Bearer ") and hmac.compare_digest(auth[7:].strip(), uk):
                return True
            xkey = self.headers.get("X-API-Key", "").strip()
            if xkey and hmac.compare_digest(xkey, uk):
                return True
            return False

        def _req_proto(self):
            xfp = (self.headers.get("X-Forwarded-Proto") or "").lower()
            if xfp == "https" or "https" in (self.headers.get("CF-Visitor") or "").lower():
                return "https"
            return "http"

        def _norm_path(self):
            p = self.path.split("?", 1)[0]
            if p.startswith("/v1/v1/"):
                p = p[3:]
            return p

        def do_OPTIONS(self):
            self.send_response(204)
            self._send_cors()
            self.send_header("Content-Length", "0")
            self.end_headers()

        def do_GET(self):
            path = self._norm_path()
            if path == "/api/ping":
                st = store.build_state(self.headers.get("Host", ""))
                self._send_json(200, {"ok": True, "service": "FreeLLM LAN", "version": VERSION, "modelsReady": st["readyModelCount"]})
                return
            if path in ("/", "/index.html"):
                if not self._check_admin_auth():
                    return
                with open(os.path.join(ASSETS_DIR, "dashboard.html"), "r", encoding="utf-8") as f:
                    self._send_html(200, f.read())
                return
            if path == "/admin/state":
                if not self._check_admin_auth():
                    return
                self._send_json(200, store.build_state(self.headers.get("Host", ""), self._req_proto()))
                return
            if path == "/admin/export-keys":
                if not self._check_admin_auth():
                    return
                self._send_json(200, json.dumps(store.export_keys_json(), indent=2))
                return
            if path == "/v1/models":
                if not self._check_api_auth():
                    self._send_json(401, {"error": {"message": "Invalid API key", "type": "authentication_error"}})
                    return
                data = [{"id": "auto", "object": "model", "owned_by": "freellm-lan"}]
                for m in store.models:
                    p = store.providers.get(m["platform"])
                    if store.has_usable_auth(p):
                        data.append({"id": f"{m['platform']}:{m['modelId']}", "object": "model", "owned_by": m["platform"]})
                self._send_json(200, {"object": "list", "data": data})
                return
            self._send_json(404, {"error": {"message": f"Not Found: {path}"}})

        def do_POST(self):
            path = self._norm_path()
            body = self._read_body()
            if path.startswith("/admin/"):
                if not self._check_admin_auth():
                    return
                self._handle_admin_post(path, body)
                return
            if path.startswith("/v1/"):
                if not self._check_api_auth():
                    self._send_json(401, {"error": {"message": "Invalid API key", "type": "authentication_error"}})
                    return
                if path == "/v1/chat/completions":
                    self._handle_oai_chat(body)
                    return
                if path == "/v1/responses":
                    self._handle_oai_responses(body)
                    return
                if path == "/v1/messages":
                    self._handle_anthropic(body)
                    return
                if path == "/v1/messages/count_tokens":
                    self._send_json(200, {"input_tokens": max(1, len(body) // 4)})
                    return
            self._send_json(404, {"error": {"message": f"Unknown endpoint: {path}"}})

        def _handle_admin_post(self, path, body):
            try:
                req = json.loads(body) if body else {}
            except Exception:
                req = {}
            host_h = self.headers.get("Host", "")
            proto = self._req_proto()
            if path == "/admin/keys":
                plat = req.get("platform", "")
                if req.get("action") == "remove":
                    store.remove_key(plat, int(req.get("index", 0)))
                else:
                    store.add_key(plat, req.get("apiKey", ""))
                self._send_json(200, store.build_state(host_h, proto))
                return
            if path == "/admin/settings":
                if "routingMode" in req and req["routingMode"] in ("smart", "fast", "reliable"):
                    store.config["routingMode"] = req["routingMode"]
                if "pinnedModel" in req:
                    store.config["pinnedModel"] = (req["pinnedModel"] or "auto").strip() or "auto"
                if "requireAuth" in req:
                    store.config["requireAuth"] = bool(req["requireAuth"])
                if req.get("regenerateKey"):
                    store.config["unifiedKey"] = "fla_lan_" + secrets.token_hex(18)
                store._save_config()
                self._send_json(200, store.build_state(host_h, proto))
                return
            if path == "/admin/custom-provider":
                if req.get("action") == "delete":
                    store.delete_custom_provider(req.get("id", ""))
                else:
                    store.add_custom_provider(req.get("id", ""), req.get("name", ""), req.get("baseUrl", ""), req.get("apiKey", ""), req.get("defaultModel", ""))
                self._send_json(200, store.build_state(host_h, proto))
                return
            if path == "/admin/import-keys":
                try:
                    raw = req["raw"] if "raw" in req else body
                    res = store.import_keys_bundle(raw)
                    res["state"] = store.build_state(host_h, proto)
                    self._send_json(200, res)
                except Exception as e:
                    self._send_json(400, {"ok": False, "error": str(e)})
                return
            if path == "/admin/sync-catalog":
                try:
                    ver = store.sync_catalog()
                    self._send_json(200, {"ok": True, "version": ver})
                except Exception as e:
                    self._send_json(502, {"ok": False, "error": str(e)})
                return
            if path == "/admin/test-key":
                plat = req.get("platform", "")
                m = next((x for x in store.models if x["platform"] == plat), None)
                if not m:
                    self._send_json(200, {"ok": False, "message": "No models for provider"})
                    return
                st, _, fid, err, dt = router.execute_non_stream(
                    {"model": f"{plat}:{m['modelId']}", "max_tokens": 16, "messages": [{"role": "user", "content": "Say OK"}]},
                    "/admin/test-key",
                )
                ok = 200 <= st < 300
                self._send_json(200, {"ok": ok, "status": st, "latencyMs": dt, "model": fid, "message": f"OK ({dt} ms)" if ok else err})
                return
            if path == "/admin/chat-test":
                prompt = req.get("prompt") or req.get("message") or "Reply with OK."
                st, rbody, fid, err, dt = router.execute_non_stream(
                    {"model": req.get("model", "auto"), "max_tokens": 256, "messages": [{"role": "user", "content": prompt}]},
                    "/admin/chat-test",
                )
                if 200 <= st < 300 and rbody:
                    try:
                        reply = json.loads(rbody)["choices"][0]["message"].get("content", "")
                    except Exception:
                        reply = rbody
                    self._send_json(200, {"ok": True, "status": st, "resolvedModel": fid, "latencyMs": dt, "reply": reply})
                else:
                    self._send_json(200, {"ok": False, "status": st, "error": err})
                return
            self._send_json(404, {"error": "Unknown admin path"})

        def _handle_oai_chat(self, body):
            try:
                req = json.loads(body)
            except Exception:
                self._send_json(400, {"error": {"message": "Invalid JSON"}})
                return
            if req.get("stream"):
                def on_open(resp, fid):
                    self._start_sse(fid)
                    while True:
                        chunk = resp.read(2048)
                        if not chunk:
                            break
                        self.wfile.write(chunk)
                        self.wfile.flush()
                if not router._stream_failover(req, "/v1/chat/completions", on_open):
                    self._send_json(502, {"error": {"message": "All upstream streaming candidates failed", "type": "upstream_error"}})
                return
            st, rbody, fid, err, _ = router.execute_non_stream(req, "/v1/chat/completions")
            if 200 <= st < 300 and rbody:
                self._send_json(st, rbody, {"X-FreeLLM-Model": fid})
            else:
                self._send_json(st or 502, {"error": {"message": err, "type": "upstream_error"}})

        def _handle_oai_responses(self, body):
            try:
                req = json.loads(body)
            except Exception:
                self._send_json(400, {"error": {"message": "Invalid JSON"}})
                return
            oai_req = router.responses_to_oai(req)
            if req.get("stream"):
                def on_open(resp, fid):
                    self._start_sse(fid)
                    now = int(time.time())
                    ts = int(time.time() * 1000)
                    resp_id, msg_id = f"resp_{ts}", f"msg_{ts}"
                    base = {"id": resp_id, "object": "response", "created_at": now, "status": "in_progress", "error": None, "model": fid, "output": []}
                    self._sse_event("response.created", {"type": "response.created", "response": base})
                    self._sse_event("response.in_progress", {"type": "response.in_progress", "response": base})
                    text_started, next_idx, text_idx = False, 0, 0
                    full_text = []
                    tcs = {}
                    for raw_line in resp:
                        line = raw_line.decode("utf-8", errors="replace").strip()
                        if not line.startswith("data:"):
                            continue
                        d = line[5:].strip()
                        if not d or d == "[DONE]":
                            break
                        try:
                            delta = (json.loads(d).get("choices") or [{}])[0].get("delta") or {}
                        except Exception:
                            continue
                        txt = delta.get("content") or ""
                        if txt:
                            if not text_started:
                                text_started = True
                                text_idx = next_idx
                                next_idx += 1
                                self._sse_event("response.output_item.added", {"type": "response.output_item.added", "output_index": text_idx, "item": {"id": msg_id, "type": "message", "status": "in_progress", "role": "assistant", "content": []}})
                                self._sse_event("response.content_part.added", {"type": "response.content_part.added", "item_id": msg_id, "output_index": text_idx, "content_index": 0, "part": {"type": "output_text", "text": "", "annotations": []}})
                            full_text.append(txt)
                            self._sse_event("response.output_text.delta", {"type": "response.output_text.delta", "item_id": msg_id, "output_index": text_idx, "content_index": 0, "delta": txt})
                        for ti, tc in enumerate(delta.get("tool_calls") or []):
                            idx = tc.get("index", ti)
                            fn = tc.get("function") or {}
                            if idx not in tcs:
                                out_idx = next_idx
                                next_idx += 1
                                item_id = f"fc_{ts}_{idx}"
                                call_id = tc.get("id", f"call_{idx}")
                                fname = fn.get("name", "")
                                tcs[idx] = {"item_id": item_id, "out_idx": out_idx, "call_id": call_id, "name": fname, "args": []}
                                self._sse_event("response.output_item.added", {"type": "response.output_item.added", "output_index": out_idx, "item": {"id": item_id, "type": "function_call", "status": "in_progress", "call_id": call_id, "name": fname, "arguments": ""}})
                            elif fn.get("name") and not tcs[idx]["name"]:
                                tcs[idx]["name"] = fn["name"]
                            ad = fn.get("arguments") or ""
                            if ad:
                                tcs[idx]["args"].append(ad)
                                self._sse_event("response.function_call_arguments.delta", {"type": "response.function_call_arguments.delta", "item_id": tcs[idx]["item_id"], "output_index": tcs[idx]["out_idx"], "delta": ad})
                    final_out = []
                    ft = "".join(full_text)
                    if text_started:
                        self._sse_event("response.output_text.done", {"type": "response.output_text.done", "item_id": msg_id, "output_index": text_idx, "content_index": 0, "text": ft})
                        part = {"type": "output_text", "text": ft, "annotations": []}
                        self._sse_event("response.content_part.done", {"type": "response.content_part.done", "item_id": msg_id, "output_index": text_idx, "content_index": 0, "part": part})
                        done_msg = {"id": msg_id, "type": "message", "status": "completed", "role": "assistant", "content": [part]}
                        self._sse_event("response.output_item.done", {"type": "response.output_item.done", "output_index": text_idx, "item": done_msg})
                        final_out.append(done_msg)
                    for tc in tcs.values():
                        astr = "".join(tc["args"])
                        self._sse_event("response.function_call_arguments.done", {"type": "response.function_call_arguments.done", "item_id": tc["item_id"], "output_index": tc["out_idx"], "arguments": astr})
                        done_fc = {"id": tc["item_id"], "type": "function_call", "status": "completed", "call_id": tc["call_id"], "name": tc["name"], "arguments": astr}
                        self._sse_event("response.output_item.done", {"type": "response.output_item.done", "output_index": tc["out_idx"], "item": done_fc})
                        final_out.append(done_fc)
                    comp = {"id": resp_id, "object": "response", "created_at": now, "status": "completed", "error": None, "model": fid, "output": final_out, "output_text": ft, "usage": {"input_tokens": 0, "output_tokens": 0, "total_tokens": 0}}
                    self._sse_event("response.completed", {"type": "response.completed", "response": comp})
                if not router._stream_failover(oai_req, "/v1/responses", on_open):
                    self._send_json(502, {"error": {"message": "All upstream streaming candidates failed", "type": "upstream_error"}})
                return
            st, rbody, fid, err, _ = router.execute_non_stream(oai_req, "/v1/responses")
            if 200 <= st < 300 and rbody:
                self._send_json(200, router.oai_to_responses(rbody, fid), {"X-FreeLLM-Model": fid})
            else:
                self._send_json(st or 502, {"error": {"message": err, "type": "upstream_error"}})

        def _handle_anthropic(self, body):
            try:
                req = json.loads(body)
            except Exception:
                self._send_json(400, {"type": "error", "error": {"type": "invalid_request_error", "message": "Invalid JSON"}})
                return
            oai_req = router.anthropic_to_oai(req)
            if req.get("stream"):
                def on_open(resp, fid):
                    self._start_sse(fid)
                    ts = int(time.time() * 1000)
                    self._sse_event("message_start", {"type": "message_start", "message": {"id": f"msg_{ts}", "type": "message", "role": "assistant", "model": fid, "content": [], "stop_reason": None, "stop_sequence": None, "usage": {"input_tokens": 0, "output_tokens": 0}}})
                    next_blk, text_open, text_idx = 0, False, -1
                    tc_blks = {}
                    for raw_line in resp:
                        line = raw_line.decode("utf-8", errors="replace").strip()
                        if not line.startswith("data:"):
                            continue
                        d = line[5:].strip()
                        if not d or d == "[DONE]":
                            break
                        try:
                            delta = (json.loads(d).get("choices") or [{}])[0].get("delta") or {}
                        except Exception:
                            continue
                        txt = delta.get("content") or ""
                        if txt:
                            if not text_open:
                                text_open = True
                                text_idx = next_blk
                                next_blk += 1
                                self._sse_event("content_block_start", {"type": "content_block_start", "index": text_idx, "content_block": {"type": "text", "text": ""}})
                            self._sse_event("content_block_delta", {"type": "content_block_delta", "index": text_idx, "delta": {"type": "text_delta", "text": txt}})
                        tcs = delta.get("tool_calls") or []
                        if tcs:
                            if text_open:
                                self._sse_event("content_block_stop", {"type": "content_block_stop", "index": text_idx})
                                text_open = False
                            for ti, tc in enumerate(tcs):
                                idx = tc.get("index", ti)
                                fn = tc.get("function") or {}
                                if idx not in tc_blks:
                                    b_idx = next_blk
                                    next_blk += 1
                                    tc_blks[idx] = b_idx
                                    self._sse_event("content_block_start", {"type": "content_block_start", "index": b_idx, "content_block": {"type": "tool_use", "id": tc.get("id", f"toolu_{ts}_{idx}"), "name": fn.get("name", ""), "input": {}}})
                                partial = fn.get("arguments") or ""
                                if partial:
                                    self._sse_event("content_block_delta", {"type": "content_block_delta", "index": tc_blks[idx], "delta": {"type": "input_json_delta", "partial_json": partial}})
                    if text_open:
                        self._sse_event("content_block_stop", {"type": "content_block_stop", "index": text_idx})
                    for b_idx in tc_blks.values():
                        self._sse_event("content_block_stop", {"type": "content_block_stop", "index": b_idx})
                    self._sse_event("message_delta", {"type": "message_delta", "delta": {"stop_reason": "tool_use" if tc_blks else "end_turn", "stop_sequence": None}, "usage": {"output_tokens": 0}})
                    self._sse_event("message_stop", {"type": "message_stop"})
                if not router._stream_failover(oai_req, "/v1/messages", on_open):
                    self._send_json(502, {"type": "error", "error": {"type": "api_error", "message": "All upstream streaming candidates failed"}})
                return
            st, rbody, fid, err, _ = router.execute_non_stream(oai_req, "/v1/messages")
            if 200 <= st < 300 and rbody:
                self._send_json(200, router.oai_to_anthropic(rbody, fid), {"X-FreeLLM-Model": fid})
            else:
                self._send_json(st or 502, {"type": "error", "error": {"type": "api_error", "message": err}})

    return Handler


def main():
    store = ServerStore(DATA_DIR)
    router = ModelRouter(store)
    httpd = ThreadedHTTPServer((HOST, PORT), make_handler(store, router))
    st = store.build_state()
    print(f"FreeLLM LAN Server v{VERSION} listening on http://{HOST}:{PORT}")
    print(f"  Dashboard : http://{get_local_ip()}:{PORT}/" + (" (Basic Auth enabled)" if ADMIN_PASSWORD else " (open — set ADMIN_PASSWORD for public VPS!)"))
    print(f"  API Base  : {st['baseUrl']}")
    print(f"  API Key   : {mask_key(st['unifiedKey'])} (saved in {store.config_path})")
    print(f"  Models    : {st['readyModelCount']} ready / {st['totalModelCount']} total (catalog v{st['catalogVersion']})")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        httpd.shutdown()


if __name__ == "__main__":
    main()
