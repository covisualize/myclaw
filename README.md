# 🦞 MyClaw — Personal AI Agent (Android App + Multi-Channel Gateway)

A standalone **Android personal AI assistant (`android/`)** and **TypeScript multi-channel control-plane Gateway (`src/`)**, architected from **REA (`reverse-engineer-anything`)** static & exposure evidence.

---

## 📱 Install on Your Android Phone

1. **Direct Phone Download:** Tap **[Download MyClaw-Android-v0.1.0.apk (7.8 MB)](https://github.com/covisualize/myclaw/raw/v0.1.0/releases/MyClaw-Android-v0.1.0.apk)** (or open the **[v0.1.0 Release](https://github.com/covisualize/myclaw/releases/tag/v0.1.0)**) on your Android phone.
2. Tap the downloaded APK to install (enable *"Install unknown apps"* for your browser if prompted). SHA-256: `1e8092b3d56c1b30a9ef23ebb9986a7cdb35abc54e8cae3cfeac4abef8ce721f`.
3. Launch **MyClaw** — it works **100% on-device immediately** in zero-key offline mode, or open the **Settings** tab to add your encrypted API key (**Anthropic**, **OpenAI**, **Google Gemini**, **OpenRouter**, or **Ollama LAN**) or connect to a remote **MyClaw Gateway** over WebSocket (`ws://` / `wss://`).

### Android App Capabilities (`android/`)
- **Hybrid Execution Engine**:
  - **On-Device Agent Mode**: Runs the full conversation & tool-calling loop natively on your phone (`OnDeviceAgentRunner.kt`) with byte-stable per-session system prompts (`cache_control: {"type": "ephemeral"}` on Anthropic) and deterministically sorted tool schemas.
  - **Gateway Bridge Mode**: Live WebSocket sync (`GatewaySyncClient.kt`) to your self-hosted MyClaw Gateway, including **approving or denying remote server shell commands directly from your phone**.
- **On-Device SQLite WAL + FTS4 Recall (`MyClawDatabase.kt`)**: Full-text search across past phone conversations (`messages_fts`) and curated memories (`memories_fts`) using synchronous SQLite transactions.
- **Self-Improving Skills & `SOUL.md` (`PhoneSkillManager.kt`)**: `agentskills.io`-compatible `SKILL.md` playbooks created and refined directly on your device.
- **13 Phone-Native & Agent Tools (`PhoneToolRegistry.kt`)**: `device_status` (battery/network/SDK), `memory_store`, `memory_recall`, `session_search`, `skill_manage`, `file_list`, `file_read`, `file_write` (approval-gated), `clipboard_write` (approval-gated), `web_fetch` (SSRF-guarded), `web_search` (Brave / DuckDuckGo), `cron_manage`, `delegate_subagent`, plus remote HTTP **MCP** tools (`mcp__remote__*`).
- **WorkManager Cron Automations & Parallel Subagents (`PhoneCronScheduler.kt`)**: Periodic background routines via Android `WorkManager` delivering native notifications, plus parallel coroutine subagents sharing an `IterationBudget`.
- **Voice, TTS & Android Share Sheet (`MainActivity.kt`)**: Tap the mic to speak prompts, toggle Text-to-Speech read-aloud, or **Share** any URL/text from Chrome or other apps straight into MyClaw.
- **Keystore Encryption (`SecureSettingsStore.kt`)**: API keys are stored in Android `EncryptedSharedPreferences` (`AES256_GCM` / `AES256_SIV`).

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
