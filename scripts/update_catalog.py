#!/usr/bin/env python3
"""
Self-reliant catalog generator for FreeLLM LAN.
Zero external dependencies (Python 3 stdlib only).

Sources (in priority order):
1. catalog/providers.json         -> Authoritative provider definitions (baseUrl, keyless, defaultKey, keyUrl)
2. Direct live /v1/models probes  -> Real-time discovery for public/keyless providers (kilo, ovh, llm7, aihorde, airforce, pollinations, openrouter)
3. Existing assets/catalog.json   -> Preserves BYOK models & rank metadata offline
4. Optional MIT upstream metadata -> Soft-fail enrichment for BYOK models & benchmark ranks
"""

import datetime
import json
import os
import re
import sys
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROVIDERS_PATH = os.path.join(ROOT, "catalog", "providers.json")
CATALOG_PATH = os.path.join(ROOT, "assets", "catalog.json")
UPSTREAM_FEED_URL = "https://api.freellmapi.co/v1/latest"
UA = "FreeLLMLAN-CatalogBot/1.1 (+https://github.com/goroncygrzesiek26/freellm-lan)"

NON_CHAT_RE = re.compile(
    r"(whisper|tts|embed|rerank|bge-|flux|sdxl|dall-e|sana|kontext|translate|"
    r"moderation|audio|voxtral|solaria|fim|ocr|speech|imagen|stable-diffusion|"
    r"midjourney|veo|sora|lyria|chirp|music|guard|shield)",
    re.IGNORECASE,
)


def fetch_json(url, timeout=15):
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def is_chat_model(model_id, display_name=""):
    text = f"{model_id} {display_name}"
    return not NON_CHAT_RE.search(text)


def clean_display_name(model_id, raw_name, suffix):
    name = (raw_name or "").strip()
    if not name or name == model_id:
        base = model_id.split("/")[-1].replace(":free", "").replace("-", " ").replace("_", " ").strip()
        name = base[:1].upper() + base[1:] if base else model_id
    if suffix and suffix.lower() not in name.lower():
        name = f"{name} ({suffix})"
    return name


def infer_rank(model_id, existing_meta):
    if existing_meta:
        return existing_meta.get("intelligenceRank", 60), existing_meta.get("speedRank", 12)
    low = model_id.lower()
    if any(k in low for k in ("ultra", "405b", "397b", "550b", "deepseek-v4", "deepseek-r1", "kimi-k2", "qwen3.8", "qwen3.6", "claude", "gpt-5", "gpt-6", "gemini-3", "gemini-2.5-pro")):
        return 22, 14
    if any(k in low for k in ("120b", "70b", "72b", "large", "codestral", "super", "nemotron-3.5", "gemma-4-31b", "gemma-4-26b")):
        return 32, 10
    if any(k in low for k in ("32b", "30b", "27b", "24b", "20b", "flash", "mini", "lightning", "auto/free", "openrouter/free")):
        return 42, 6
    return 65, 12


def discover_kilo(meta_map):
    raw = fetch_json("https://api.kilo.ai/api/gateway/v1/models")
    out = []
    for m in raw.get("data", []):
        mid = m.get("id", "")
        if not mid or not (":free" in mid or "/free" in mid):
            continue
        if not is_chat_model(mid, m.get("name", "")):
            continue
        ex = meta_map.get(("kilo", mid))
        ir, sr = infer_rank(mid, ex)
        ctx = m.get("context_length") or (m.get("top_provider") or {}).get("context_length") or (ex.get("contextWindow", 128000) if ex else 128000)
        out.append({
            "platform": "kilo",
            "modelId": mid,
            "displayName": clean_display_name(mid, m.get("name"), "Kilo Free"),
            "intelligenceRank": ir,
            "speedRank": sr,
            "sizeLabel": ex.get("sizeLabel", "Free") if ex else "Free",
            "contextWindow": int(ctx) if ctx else 128000,
            "quotaLabel": "Keyless free (200 req/hr/IP)",
            "supportsTools": True,
            "supportsVision": "vl" in mid.lower() or "vision" in mid.lower() or "omni" in mid.lower(),
        })
    return out


def discover_ovh(meta_map):
    raw = fetch_json("https://oai.endpoints.kepler.ai.cloud.ovh.net/v1/models")
    out = []
    for m in raw.get("data", []):
        mid = m.get("id", "")
        if not mid or not is_chat_model(mid):
            continue
        ex = meta_map.get(("ovh", mid))
        ir, sr = infer_rank(mid, ex)
        ctx = m.get("context_length") or (ex.get("contextWindow", 128000) if ex else 128000)
        out.append({
            "platform": "ovh",
            "modelId": mid,
            "displayName": clean_display_name(mid, None, "OVH"),
            "intelligenceRank": ir,
            "speedRank": sr,
            "sizeLabel": ex.get("sizeLabel", "Chat") if ex else "Chat",
            "contextWindow": int(ctx) if ctx else 128000,
            "quotaLabel": "Keyless anonymous (2 req/min/IP)",
            "supportsTools": True,
            "supportsVision": "vl" in mid.lower() or "vision" in mid.lower() or "omni" in mid.lower(),
        })
    return out


def discover_llm7(meta_map):
    raw = fetch_json("https://api.llm7.io/v1/models")
    out = []
    for m in raw.get("data", []):
        mid = m.get("id", "")
        if not mid or m.get("usage_based_only", True) or m.get("tier") != "turbo":
            continue
        if not is_chat_model(mid):
            continue
        ex = meta_map.get(("llm7", mid))
        ir, sr = infer_rank(mid, ex)
        ctx = (m.get("context_window") or {}).get("tokens") or (ex.get("contextWindow", 32000) if ex else 32000)
        out.append({
            "platform": "llm7",
            "modelId": mid,
            "displayName": clean_display_name(mid, None, "LLM7"),
            "intelligenceRank": ir,
            "speedRank": sr,
            "sizeLabel": ex.get("sizeLabel", "Turbo") if ex else "Turbo",
            "contextWindow": int(ctx) if ctx else 32000,
            "quotaLabel": "Keyless free (~1 req/s)",
            "supportsTools": bool(m.get("tools_calling", True)),
            "supportsVision": bool((m.get("capabilities") or {}).get("vision", False)),
        })
    return out


def discover_aihorde(meta_map):
    raw = fetch_json("https://oai.aihorde.net/v1/models")
    out = []
    for m in raw.get("data", []):
        mid = m.get("id", "")
        if not mid or not is_chat_model(mid):
            continue
        ex = meta_map.get(("aihorde", mid))
        ir, sr = infer_rank(mid, ex)
        ctx = m.get("context_length") or (ex.get("contextWindow", 8192) if ex else 8192)
        out.append({
            "platform": "aihorde",
            "modelId": mid,
            "displayName": clean_display_name(mid, None, "AI Horde"),
            "intelligenceRank": max(ir, 55),
            "speedRank": max(sr, 25),
            "sizeLabel": ex.get("sizeLabel", "Community") if ex else "Community",
            "contextWindow": int(ctx) if ctx else 8192,
            "quotaLabel": "Keyless volunteer crowd",
            "supportsTools": False,
            "supportsVision": False,
        })
    return out


def discover_airforce(meta_map):
    raw = fetch_json("https://api.airforce/v1/models")
    out = []
    for m in raw.get("data", []):
        mid = m.get("id", "")
        if not mid or not m.get("supports_chat") or m.get("supports_images") or m.get("tier") != "free":
            continue
        if not is_chat_model(mid):
            continue
        ex = meta_map.get(("airforce", mid))
        ir, sr = infer_rank(mid, ex)
        ctx = m.get("context_length") or (ex.get("contextWindow", 64000) if ex else 64000)
        out.append({
            "platform": "airforce",
            "modelId": mid,
            "displayName": clean_display_name(mid, None, "Airforce"),
            "intelligenceRank": ir,
            "speedRank": sr,
            "sizeLabel": ex.get("sizeLabel", "Free") if ex else "Free",
            "contextWindow": int(ctx) if ctx else 64000,
            "quotaLabel": "Keyless free (rate-limited)",
            "supportsTools": True,
            "supportsVision": False,
        })
    return out


def discover_pollinations(meta_map):
    raw = fetch_json("https://text.pollinations.ai/models")
    items = raw if isinstance(raw, list) else raw.get("data", [])
    out = []
    seen = set()
    for m in items:
        mid = m.get("name") or m.get("id") or ""
        if not mid or mid in seen:
            continue
        tier = (m.get("tier") or "").lower()
        if tier and tier not in ("anonymous", "free"):
            continue
        if not is_chat_model(mid, m.get("description", "")):
            continue
        seen.add(mid)
        ex = meta_map.get(("pollinations", mid))
        ir, sr = infer_rank(mid, ex)
        out.append({
            "platform": "pollinations",
            "modelId": mid,
            "displayName": clean_display_name(mid, m.get("description"), "Pollinations"),
            "intelligenceRank": ir,
            "speedRank": sr,
            "sizeLabel": "Keyless",
            "contextWindow": 128000,
            "quotaLabel": "Keyless anonymous",
            "supportsTools": True,
            "supportsVision": "image" in (m.get("input_modalities") or []),
        })
    # Ensure reliable openai alias is present if anonymous list is small
    if "openai" not in seen:
        out.append({
            "platform": "pollinations",
            "modelId": "openai",
            "displayName": "Pollinations OpenAI (Keyless)",
            "intelligenceRank": 50,
            "speedRank": 5,
            "sizeLabel": "Keyless",
            "contextWindow": 128000,
            "quotaLabel": "Keyless anonymous",
            "supportsTools": True,
            "supportsVision": False,
        })
    return out


def discover_openrouter(meta_map):
    raw = fetch_json("https://openrouter.ai/api/v1/models")
    out = []
    for m in raw.get("data", []):
        mid = m.get("id", "")
        if not mid or not (mid.endswith(":free") or mid == "openrouter/free"):
            continue
        if not is_chat_model(mid, m.get("name", "")):
            continue
        ex = meta_map.get(("openrouter", mid))
        ir, sr = infer_rank(mid, ex)
        ctx = m.get("context_length") or (ex.get("contextWindow", 128000) if ex else 128000)
        out.append({
            "platform": "openrouter",
            "modelId": mid,
            "displayName": clean_display_name(mid, m.get("name"), "OpenRouter Free"),
            "intelligenceRank": ir,
            "speedRank": sr,
            "sizeLabel": ex.get("sizeLabel", "Free") if ex else "Free",
            "contextWindow": int(ctx) if ctx else 128000,
            "quotaLabel": "Free tier (50 req/day)",
            "supportsTools": True,
            "supportsVision": "image" in str((m.get("architecture") or {}).get("input_modalities", "")).lower(),
        })
    return out


def discover_xkiro(meta_map):
    raw = fetch_json("https://api.xkiro.com/v1/models")
    out = []
    for m in raw.get("data", []):
        mid = m.get("id", "")
        if not mid or ":free" not in mid:
            continue
        if not is_chat_model(mid, m.get("name") or ""):
            continue
        ex = meta_map.get(("xkiro", mid))
        ir, sr = infer_rank(mid, ex)
        ctx = m.get("context_length") or (ex.get("contextWindow", 262144) if ex else 262144)
        out.append({
            "platform": "xkiro",
            "modelId": mid,
            "displayName": clean_display_name(mid, m.get("name"), "xKiro Free"),
            "intelligenceRank": ir,
            "speedRank": sr,
            "sizeLabel": ex.get("sizeLabel", "Free") if ex else "Free",
            "contextWindow": int(ctx) if ctx else 262144,
            "quotaLabel": "xKiro free tier",
            "supportsTools": True,
            "supportsVision": "vl" in mid.lower() or "omni" in mid.lower(),
        })
    return out


def discover_unorouter(meta_map):
    raw = fetch_json("https://api.unorouter.com/v1/models")
    out = []
    for m in raw.get("data", []):
        mid = m.get("id", "")
        if not mid or ":free" not in mid.lower():
            continue
        eps = set(m.get("supported_endpoint_types") or [])
        if eps and ("openai" not in eps or any(x in eps for x in ("embedding", "image-generation", "audio", "tts"))):
            continue
        if not is_chat_model(mid, m.get("name") or ""):
            continue
        ex = meta_map.get(("unorouter", mid))
        ir, sr = infer_rank(mid, ex)
        ctx = 1000000 if "[1m]" in mid.lower() else (m.get("context_length") or (ex.get("contextWindow", 128000) if ex else 128000))
        out.append({
            "platform": "unorouter",
            "modelId": mid,
            "displayName": clean_display_name(mid, m.get("name"), "UnoRouter Free"),
            "intelligenceRank": ir,
            "speedRank": sr,
            "sizeLabel": ex.get("sizeLabel", "Free") if ex else "Free",
            "contextWindow": int(ctx) if ctx else 128000,
            "quotaLabel": "UnoRouter free tier",
            "supportsTools": True,
            "supportsVision": "vl" in mid.lower() or "vision" in mid.lower() or "omni" in mid.lower(),
        })
    return out


LIVE_DISCOVERERS = {
    "kilo": discover_kilo,
    "ovh": discover_ovh,
    "llm7": discover_llm7,
    "aihorde": discover_aihorde,
    "airforce": discover_airforce,
    "pollinations": discover_pollinations,
    "openrouter": discover_openrouter,
    "xkiro": discover_xkiro,
    "unorouter": discover_unorouter,
}


def main():
    with open(PROVIDERS_PATH, "r", encoding="utf-8") as f:
        providers = json.load(f)["providers"]
    provider_ids = {p["id"] for p in providers}

    # 1. Load existing catalog as baseline
    existing_catalog = {"version": "", "providers": [], "models": []}
    if os.path.exists(CATALOG_PATH):
        with open(CATALOG_PATH, "r", encoding="utf-8") as f:
            existing_catalog = json.load(f)

    models_by_key = {}
    for m in existing_catalog.get("models", []):
        pid, mid = m.get("platform", ""), m.get("modelId", "")
        if pid in provider_ids and mid and is_chat_model(mid, m.get("displayName", "")):
            models_by_key[(pid, mid)] = m

    # 2. Optional MIT upstream enrichment (soft-fail — never blocks catalog updates)
    try:
        upstream = fetch_json(UPSTREAM_FEED_URL, timeout=15)
        added_up = 0
        for m in upstream.get("models", []):
            pid = m.get("platform", "")
            mid = m.get("modelId", "")
            if pid not in provider_ids or pid in LIVE_DISCOVERERS:
                continue
            if not mid or (m.get("enabled") is False):
                continue
            if not is_chat_model(mid, m.get("displayName", "")):
                continue
            key = (pid, mid)
            if key not in models_by_key:
                added_up += 1
            models_by_key[key] = {
                "platform": pid,
                "modelId": mid,
                "displayName": m.get("displayName") or mid,
                "intelligenceRank": int(m.get("intelligenceRank", 99)),
                "speedRank": int(m.get("speedRank", 20)),
                "sizeLabel": m.get("sizeLabel", ""),
                "contextWindow": int(m.get("contextWindow", 0) or 0),
                "quotaLabel": m.get("quotaLabel", ""),
                "supportsTools": bool(m.get("supportsTools", False)),
                "supportsVision": bool(m.get("supportsVision", False)),
            }
        print(f"[upstream] enriched BYOK catalog (+{added_up} new)")
    except Exception as e:
        print(f"[upstream] skipped (non-fatal): {e}")

    # 3. Direct live discovery for public /v1/models providers
    for pid, fn in LIVE_DISCOVERERS.items():
        if pid not in provider_ids:
            continue
        try:
            discovered = fn(models_by_key)
            if discovered:
                # Replace stale entries for this live-discovered provider
                for k in [k for k in list(models_by_key.keys()) if k[0] == pid]:
                    del models_by_key[k]
                for m in discovered:
                    models_by_key[(pid, m["modelId"])] = m
                print(f"[live:{pid}] OK -> {len(discovered)} chat models")
            else:
                print(f"[live:{pid}] returned 0 models; keeping baseline")
        except Exception as e:
            print(f"[live:{pid}] failed ({e}); keeping baseline")

    # 4. Sort deterministically
    providers.sort(key=lambda p: (not p.get("keyless", False), p["name"].lower()))
    final_models = sorted(
        models_by_key.values(),
        key=lambda m: (m.get("intelligenceRank", 999), m["platform"], m["modelId"].lower()),
    )

    # 5. Bump version only if providers or models actually changed
    changed = (
        providers != existing_catalog.get("providers")
        or final_models != existing_catalog.get("models")
    )
    today_ver = datetime.datetime.now(datetime.timezone.utc).strftime("%Y.%m.%d")
    version = today_ver if changed else (existing_catalog.get("version") or today_ver)

    out = {
        "version": version,
        "source": "https://github.com/goroncygrzesiek26/freellm-lan",
        "providers": providers,
        "models": final_models,
    }
    with open(CATALOG_PATH, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
        f.write("\n")

    keyless_ids = {p["id"] for p in providers if p.get("keyless")}
    keyless_count = sum(1 for m in final_models if m["platform"] in keyless_ids)
    print(f"DONE: version={version}, providers={len(providers)} ({len(keyless_ids)} keyless), models={len(final_models)} ({keyless_count} keyless), changed={changed}")


if __name__ == "__main__":
    main()
