# 🦞 MyClaw — Personal AI Agent (Android App + Multi-Channel Gateway)

A standalone **Android personal AI assistant (`android/`)** and **TypeScript multi-channel control-plane Gateway (`src/`)**, architected from **REA (`reverse-engineer-anything`)** static & exposure evidence.

---

## 📱 Install on Your Android Phone

1. **Direct Phone Download:** Tap **[Download MyClaw-Android-v0.2.1.apk](https://github.com/covisualize/myclaw/raw/v0.2.1/releases/MyClaw-Android-v0.2.1.apk)** (or open the **[v0.2.1 Release](https://github.com/covisualize/myclaw/releases/tag/v0.2.1)**) on your Android phone.
2. Tap the downloaded APK to install/update directly in-place over `v0.2.0` / `v0.1.1` (signed with the same release certificate).
3. Launch **MyClaw** — open **Settings** and tap **Sign in … in Browser** on any provider (**ChatGPT Plus/Pro/Team**, **Claude Pro/Max**, **Google Gemini**, **OpenRouter**, **Ollama Cloud**) to sign in via Chrome Custom Tabs and return automatically connected, or run **100% on-device offline**.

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
