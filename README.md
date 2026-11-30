# 🦞 MyClaw — Personal AI Agent (Android App + Multi-Channel Gateway)

A standalone **Android personal AI assistant (`android/`)** and **TypeScript multi-channel control-plane Gateway (`src/`)**, architected from **REA (`reverse-engineer-anything`)** static & exposure evidence.

---

## 📱 Install on Your Android Phone

1. **Direct Phone Download:** Tap **[Download MyClaw-Android-v0.2.1.apk](https://github.com/covisualize/myclaw/raw/v0.2.1/releases/MyClaw-Android-v0.2.1.apk)** (or open the **[v0.2.1 Release](https://github.com/covisualize/myclaw/releases/tag/v0.2.1)**) on your Android phone.
2. Tap the downloaded APK to install/update directly in-place over `v0.2.0` / `v0.1.1` (signed with the same release certificate).
3. Launch **MyClaw** — open **Settings** and tap **Sign in … in Browser** on any provider (**ChatGPT Plus/Pro/Team**, **Claude Pro/Max**, **Google Gemini**, **OpenRouter**, **Ollama Cloud**) to sign in via Chrome Custom Tabs and return automatically connected, or run **100% on-device offline**.

**v0.2.2 Preview:** the Android preview APK builds from the current source and
contains the chat model picker. It installs separately as **MyClaw Preview**
and does not move or replace the chats, credentials, or settings in the existing
app. A signed production upgrade requires the original MyClaw release key.
Do not uninstall v0.2.1 to install the preview.

### Android App Capabilities (`android/`)
- **1-Tap Browser OAuth & Subscription Auth (`SubscriptionAuthManager.kt`, `LoopbackOAuthServer.kt`, `OAuthBrowserLauncher.kt`)**:
  - **OpenAI ChatGPT Subscription (Plus / Pro / Team)**: 1-tap **Browser PKCE OAuth** (`auth.openai.com/oauth/authorize` → `localhost:1455/auth/callback`) via Chrome Custom Tabs + Device Code fallback + `chatgpt.com/backend-api/codex/responses` SSE inference (`gpt-5.4`, `gpt-5.1-codex`, `gpt-5-codex-mini`).
  - **Anthropic Claude Subscription (Pro / Max)**: 1-tap **Browser PKCE OAuth** (`claude.ai/oauth/authorize` → `localhost:53692/callback`) + `claude setup-token` (`sk-ant-oat01-...`) with Bearer auth, auto refresh, and Claude Code identity headers (`claude-sonnet-4-6`, `claude-opus-4-7`).
  - **Google Gemini Subscription (Google One AI Pro / Gemini CLI OAuth)**: 1-tap **Browser PKCE OAuth** (`accounts.google.com` → `localhost:8085/oauth2callback`) with automatic public installed-app client discovery + `loadCodeAssist` project provisioning + `cloudcode-pa.googleapis.com` `v1internal` inference.
  - **Ollama Cloud Subscription & Self-Hosted LAN**: Open `ollama.com/settings/keys` in Chrome Custom Tabs + 1-tap **Connect Ollama Cloud Token** (`https://ollama.com/v1`), or route to self-hosted LAN Ollama.
  - **OpenRouter**: 1-tap **Browser PKCE OAuth** (`openrouter.ai/auth` → `localhost:3000/callback`) via Chrome Custom Tabs or manual API key.
- **Hybrid Execution Engine**:
  - **On-Device Agent Mode**: Runs the full conversation & tool-calling loop natively on your phone (`OnDeviceAgentRunner.kt`) with byte-stable per-session system prompts (`cache_control: {"type": "ephemeral"}` on Anthropic) and deterministically sorted tool schemas.
  - **Gateway Bridge Mode**: Live WebSocket sync (`GatewaySyncClient.kt`) to your self-hosted MyClaw Gateway, including **approving or denying remote server shell commands directly from your phone**.
- **On-Device SQLite WAL + FTS4 Recall (`MyClawDatabase.kt`)**: Full-text search across past phone conversations (`messages_fts`) and curated memories (`memories_fts`) using synchronous SQLite transactions.
- **Self-Improving Skills & `SOUL.md` (`PhoneSkillManager.kt`)**: `agentskills.io`-compatible `SKILL.md` playbooks created and refined directly on your device.
- **13 Phone-Native & Agent Tools (`PhoneToolRegistry.kt`)**: `device_status` (battery/network/SDK), `memory_store`, `memory_recall`, `session_search`, `skill_manage`, `file_list`, `file_read`, `file_write` (approval-gated), `clipboard_write` (approval-gated), `web_fetch` (SSRF-guarded), `web_search` (Brave / DuckDuckGo), `cron_manage`, `delegate_subagent`, plus remote HTTP **MCP** tools (`mcp__remote__*`).
- **WorkManager Cron Automations & Parallel Subagents (`PhoneCronScheduler.kt`)**: Periodic background routines via Android `WorkManager` delivering native notifications, plus parallel coroutine subagents sharing an `IterationBudget`.
- **Voice, TTS & Android Share Sheet (`MainActivity.kt`)**: Tap the mic to speak prompts, toggle Text-to-Speech read-aloud, or **Share** any URL/text from Chrome or other apps straight into MyClaw.
- **Keystore Encryption (`SecureSettingsStore.kt`)**: OAuth tokens and API keys are stored in Android `EncryptedSharedPreferences` (`AES256_GCM` / `AES256_SIV`).

### Build Android APK from Source
```bash
cd android
gradle :app:testReleaseUnitTest :app:assembleRelease
```

---

## 🖥️ TypeScript Gateway, CLI & Web Control UI (`src/`)

```bash
npm install
npm run build

./bin/myclaw.mjs onboard
./bin/myclaw.mjs doctor --fix
./bin/myclaw.mjs chat      # Interactive terminal TUI
./bin/myclaw.mjs gateway   # HTTP/WS Gateway + Web Control UI (port 18789)
```

### Gateway access and reconnects

The gateway binds to loopback. Tokenless access is for a trusted development
machine; never forward that listener without authentication. On a real phone,
use a private TLS proxy, set a strong `MYCLAW_GATEWAY_TOKEN` (at least 32 URL-safe
characters) for the gateway, and enter the matching token and `wss://…/ws` in
Android. Preserve the Authorization header and do not log it. Token mode
protects the control HTTP and WebSocket routes. The built-in browser UI in
token mode needs an authenticated proxy that supplies the header for both
HTTP and WebSocket requests. Signed messaging webhooks retain provider auth.

Bridge mode keeps the draft if disconnected and never silently changes engines.
The built-in offline provider is a rules-based helper, not an on-device LLM.

### Use the actual OpenClaw harness

This optional adapter follows
[covisualize/openclaw at `8d67c409`](https://github.com/covisualize/openclaw/blob/8d67c40939bed439a968b44185dd1b06df40619a/docs/gateway/openai-http-api.md).
Run the fork separately on the same machine on another loopback port, for
example 18790, with bearer authentication and
`gateway.http.endpoints.chatCompletions.enabled=true`. Its bearer is operator
authority: start with a dedicated OpenClaw profile and restrict its tools before
connecting it. Do not expose that listener publicly.

Set `MYCLAW_OPENCLAW_URL=http://127.0.0.1:18790` and give the fork's bearer to
the MyClaw **server only** as `MYCLAW_OPENCLAW_TOKEN`. Use a different
`MYCLAW_GATEWAY_TOKEN` for Android. Android Bridge and Web UI chat then forward
each new turn under a stable separated session identity, leaving prompts,
context and tools to OpenClaw. MyClaw mirrors visible text, does not replay
the transcript to OpenClaw, and does not fall back if a request fails. Existing
native chat histories remain separate. Approval handling stays on the OpenClaw
side; its tool progress and approval prompts are not mirrored. Cron, messaging
channels and standalone phone mode still use MyClaw's native paths.

### Android chat model picker

Tap **Model** at the top of Chat. In On-Device mode it shows the offline helper
and model presets for providers configured on your phone. Pick a preset to use
for the next turn; sign-in, API keys and custom model names remain in Settings.
A preset is not a guarantee that your provider account has access to that model.

In Gateway Bridge mode the server supplies the choices. Set
`MYCLAW_GATEWAY_MODELS` to a comma-separated list of native gateway models
(e.g. `openai:gpt-4o-mini,ollama:qwen2.5:7b`) or, when the upstream OpenClaw
bridge is enabled, set `MYCLAW_OPENCLAW_MODELS` to comma-separated provider/model
IDs configured in that OpenClaw instance. The configured default is always
available. A confirmed selection affects future turns for that gateway session,
does not create a new conversation and survives reconnect. Use an Android
build and gateway from this version together.
