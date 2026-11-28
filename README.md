# 🦞 MyClaw — Personal AI Assistant & Control Plane

A clean, standalone TypeScript / Node 22+ personal AI agent and multi-channel control-plane gateway built from **REA (`reverse-engineer-anything`)** static & exposure evidence on shipped `openclaw@2026.11.11`.

## Highlights

- **CLI / TUI + Web Control UI Dashboard**: Interactive terminal REPL (`myclaw chat`), one-shot prompts (`myclaw ask`), and a live WebSocket Control UI (`myclaw gateway`) at `http://127.0.0.1:18789`.
- **SQLite WAL + FTS5 Recall**: Built on Node 22's native `node:sqlite` (`DatabaseSync`) with synchronous `BEGIN IMMEDIATE` write sections, FTS5 BM25 session search (`messages_fts`), and curated memory (`memories_fts`).
- **Self-Improving Skills & Byte-Stable Prompt Cache**: `agentskills.io`-compatible `SKILL.md` discovery, creation, and patching (`skill_manage`), while freezing per-session system prompt bytes and sorting tool schemas deterministically so cloud LLM prefix caches stay warm.
- **Cross-Surface Operator Approvals**: Smart read-only vs side-effecting command classification (`ApprovalManager`) resolvable interactively from the TUI, Web Control UI banner, or `/approve <id>` across messaging channels, with persisted allowlist prefixes in SQLite.
- **Transport-Only Messaging Gateway**: Central `ChannelRouter` + pure protocol adapters for **Telegram** (Bot API long-polling + inline keyboards), **Discord** (Gateway v10 WS + REST), **Slack** (HMAC-SHA256 Events webhook + Web API), **WhatsApp Cloud** (hub challenge + HMAC webhook + Graph API), and **WebChat**.
- **Core Tools, MCP, Cron & Subagents**: Workspace-safe file tools, SSRF-guarded `web_fetch` + `web_search`, built-in `stdio` & `http` **MCP Client** (`mcp__<server>__<tool>`), 5-field/`@every` **Cron Scheduler**, and parallel **Subagent Delegation** with shared iteration budgets.

## Quick Start

```bash
npm install
npm run build

# Initialize config.json, SQLite DB, SOUL.md, and starter skills
./bin/myclaw.mjs onboard

# Validate or migrate configuration & state
./bin/myclaw.mjs doctor --fix

# Start interactive terminal TUI
./bin/myclaw.mjs chat

# Start HTTP + WebSocket Gateway & Web Control UI (default port 18789)
./bin/myclaw.mjs gateway
```

## Model Providers

Set `ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, or `OPENROUTER_API_KEY` in your environment (never stored in `config.json`), or switch per-session with `/model anthropic:claude-sonnet-4-20250514`, `/model openai:gpt-4o`, or `/model ollama:llama3.2`. When no cloud key is present, MyClaw runs in its built-in zero-key `local` mode so every tool, channel, memory, skill, subagent, and cron workflow works offline out of the box.
