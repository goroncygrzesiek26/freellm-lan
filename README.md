# FreeLLM LAN

Lightweight (~57 KB), open-source native Android app that turns your phone into a local **OpenAI- and Anthropic-compatible LLM router & LAN server** with smart `"auto"` routing, multi-key pooling, automatic failover, and a built-in web dashboard.

Provider and model catalog metadata is derived from [tashfeenahmed/freellmapi](https://github.com/tashfeenahmed/freellmapi) (MIT License).

## Features

- **OpenAI & Anthropic API endpoints** on your local Wi-Fi (`0.0.0.0:8787`):
  - `POST /v1/chat/completions` (non-streaming & SSE `text/event-stream`)
  - `POST /v1/responses` (OpenAI Responses API for Codex CLI & modern OpenAI SDKs — non-streaming, SSE, & tool calls)
  - `POST /v1/messages` (Anthropic Messages API for Claude Code — live OpenAI↔Anthropic translation, SSE, & full `tool_use` / `tool_result` support)
  - `GET /v1/models`
  - `GET /api/ping`
  - `GET /connect` (ready-to-copy `curl`, Python OpenAI, and Python Anthropic snippets)
  - `GET /` (full web dashboard accessible from any device on your LAN)
- **Smart `"model": "auto"` router & provider-diverse failover:**
  - 3 routing profiles: **Smart** (55% intelligence / 35% reliability / 10% speed), **Fast** (55% speed / 35% reliability / 10% intelligence), and **Reliable** (70% reliability / 15% speed / 15% intelligence).
  - Automatic cooldowns on `429` / `5xx` / auth errors and automatic failover across different providers.
- **Multi-Key Pool per provider (Round-Robin + Key Failover):**
  - Add multiple API keys for the same provider (e.g., Google AI Studio, Groq, NVIDIA NIM, OpenRouter, Cerebras, Mistral).
  - Requests rotate round-robin across active keys; if key #1 hits `429`, only that key enters cooldown and the router immediately retries on key #2 of the same provider before failing over.
- **Keyless & BYOK catalog (self-hosted & auto-updated):**
  - 47 preconfigured providers & 400+ live chat models (including 6 keyless gateways: OVHcloud, Kilo Gateway, LLM7.io, AI Horde, Airforce, Pollinations).
  - Add custom OpenAI-compatible endpoints (e.g., local Ollama).
  - Self-hosted catalog updated daily via GitHub Actions (`scripts/update_catalog.py`) by probing public `/v1/models` endpoints directly — one-tap OTA sync in the app with zero external dependencies.
- **Bilingual UI (PL / EN) & Remote VPS Manager:**
  - Automatic system language detection plus instant `PL / EN` toggle in the dashboard.
  - Built-in **Local / Remote VPS** switcher in the Android app so you can manage your cloud VPS (`https://...` + `ADMIN_PASSWORD`) directly from your phone without a browser.
- **Android background reliability:**
  - Runs inside a `ForegroundService` (`connectedDevice`) with live notification, `WifiLock` + `WakeLock`, and **Battery Guard** (auto-stops at ≤10% battery unless charging).
  - Unified LAN API key (`Authorization: Bearer` or `X-API-Key`).

## Building

Requires Android Build Tools (`aapt2`, `d8`, `zipalign`, `apksigner`), JDK 11+, `keytool`, `python3`, and an `android.jar` (API 33/34+).

```bash
ANDROID_JAR=/path/to/android.jar ./build.sh
```

The signed APK is output to `build/FreeLLM-LAN-<versionName>-signed.apk` (read from `AndroidManifest.xml`).

## VPS / Docker Server Edition

Run the exact same router, catalog, multi-key pool, and web dashboard 24/7 on any Linux VPS or homelab — **zero Python dependencies** (`python3` stdlib only):

### Option 1: Docker Compose
```bash
git clone https://github.com/goroncygrzesiek26/freellm-lan.git
cd freellm-lan
# Optional: set ADMIN_PASSWORD in docker-compose.yml before exposing publicly
docker compose up -d
```

### Option 2: Plain Python 3 (Ubuntu / Debian / Alpine)
```bash
ADMIN_PASSWORD="your-dashboard-password" PORT=8787 python3 server/freellm_server.py
```

- Dashboard: `http://<your-vps-ip>:8787/` (import your Android app's JSON key export in **Keys → Import**!)
- OpenAI / Codex / Claude Code base URL: `http://<your-vps-ip>:8787/v1`

## License

MIT License — see [LICENSE](LICENSE).
