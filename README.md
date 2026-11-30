# 🦞 MyClaw — Personal AI Agent (Android App + Multi-Channel Gateway)

A standalone **Android personal AI assistant (`android/`)** and **TypeScript multi-channel control-plane Gateway (`src/`)**, architected from **REA (`reverse-engineer-anything`)** static & exposure evidence.

---

## 📱 Install on Your Android Phone

1. **Direct Phone Download:** Tap **[Download MyClaw-Android-v0.2.0.apk](https://github.com/covisualize/myclaw/raw/v0.2.0/releases/MyClaw-Android-v0.2.0.apk)** (or open the **[v0.2.0 Release](https://github.com/covisualize/myclaw/releases/tag/v0.2.0)**) on your Android phone.
2. Tap the downloaded APK to install/update directly in-place over `v0.1.1` (signed with the same release certificate).
3. Launch **MyClaw** — open **Settings** to sign in with your existing **Subscriptions** (**ChatGPT Plus/Pro/Team**, **Claude Pro/Max**, **Google Gemini OAuth**, **Ollama Cloud**), use **API Keys** (including 1-tap **OpenRouter** OAuth PKCE), run **100% on-device offline**, or connect to a remote **MyClaw Gateway** over WebSocket (`ws://` / `wss://`).

### Android App Capabilities (`android/`)
- **Subscription & API-Key Multi-Provider Auth (`SubscriptionAuthManager.kt`, `LlmProviderClient.kt`)**:
  - **OpenAI ChatGPT Subscription (Plus / Pro / Team)**: Native in-app **Device Code OAuth** (`auth.openai.com`) + automatic token refresh + `chatgpt.com/backend-api/codex/responses` SSE inference (`gpt-5.4`, `gpt-5.1-codex`, `gpt-5-codex-mini`).
  - **Anthropic Claude Subscription (Pro / Max)**: In-app **Claude PKCE OAuth** + `claude setup-token` (`sk-ant-oat01-...`) support with Bearer auth, auto refresh, and Claude Code identity headers (`claude-sonnet-4-6`, `claude-opus-4-7`).
  - **Google Gemini Subscription (Google One AI Pro / Gemini CLI OAuth)**: In-app **Google OAuth PKCE** with on-phone `localhost:8085` loopback callback capture + `loadCodeAssist` project discovery + `cloudcode-pa.googleapis.com` `v1internal` inference.
  - **Ollama Cloud Subscription & Self-Hosted LAN**: Toggle between **Ollama Cloud** (`https://ollama.com/v1`) and self-hosted LAN Ollama.
  - **OpenRouter**: 1-tap **OAuth PKCE** (`localhost:3000`) or manual API key (prepaid credits).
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
