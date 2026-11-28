import { pathToFileURL } from "node:url";
import { loadCanonicalConfig, resolvePaths, type ProviderKind } from "../config/schema.js";
import { computeNextRunIso } from "../cron/scheduler.js";
import { startGatewayServer } from "../gateway/server.js";
import { SkillManager } from "../skills/skill-manager.js";
import { SqliteStore } from "../state/sqlite-store.js";
import { runDoctor } from "./doctor.js";
import { runOnboard } from "./onboard.js";
import { startInteractiveTui } from "./tui.js";

export async function runCli(argv: string[]): Promise<void> {
  const { positional, flags } = parseArgv(argv);
  const cmd = positional[0] ?? "help";
  const home = typeof flags.home === "string" ? flags.home : undefined;

  if (cmd === "help" || flags.help) {
    printHelp();
    return;
  }

  if (cmd === "version" || flags.version) {
    console.log("myclaw 0.1.0");
    return;
  }

  if (cmd === "onboard") {
    const res = runOnboard({
      home,
      agentName: typeof flags.name === "string" ? flags.name : undefined,
      provider: typeof flags.provider === "string" ? (flags.provider as ProviderKind) : undefined,
      model: typeof flags.model === "string" ? flags.model : undefined,
      port: typeof flags.port === "string" ? Number(flags.port) : undefined
    });
    console.log(`✓ MyClaw onboarded!`);
    console.log(`  Config:    ${res.configPath}`);
    console.log(`  SQLite DB: ${res.stateDbPath}`);
    console.log(`  Workspace: ${res.workspaceDir}`);
    console.log(`  Skills:    ${res.skillsCount} ready`);
    return;
  }

  if (cmd === "doctor") {
    const res = runDoctor({ home, fix: Boolean(flags.fix) });
    for (const r of res.repaired) {
      console.log(`🔧 Repaired: ${r}`);
    }
    for (const c of res.checks) {
      const icon = c.status === "ok" ? "✓" : c.status === "warn" ? "⚠" : "✗";
      console.log(`${icon} [${c.name}] ${c.detail}`);
    }
    if (!res.healthy) {
      process.exitCode = 1;
    }
    return;
  }

  if (cmd === "chat" || cmd === "tui") {
    const cfg = loadCanonicalConfig(home);
    await startInteractiveTui({ config: cfg, explicitHome: home });
    return;
  }

  if (cmd === "ask") {
    const prompt = positional.slice(1).join(" ").trim();
    if (!prompt) {
      console.error("Usage: myclaw ask <prompt>");
      process.exitCode = 1;
      return;
    }
    const cfg = loadCanonicalConfig(home);
    const gw = await startGatewayServer({ config: cfg, explicitHome: home, portOverride: 0 });
    try {
      const sess = gw.store.createSession({
        channelId: "cli-oneshot",
        peerId: "operator",
        model: cfg.llm.model,
        title: prompt.slice(0, 50)
      });
      const outcome = await gw.runner.runTurn({ sessionId: sess.id, userMessage: prompt });
      console.log(outcome.finalResponse);
    } finally {
      await gw.close();
    }
    return;
  }

  if (cmd === "gateway") {
    const cfg = loadCanonicalConfig(home);
    const portOverride = typeof flags.port === "string" ? Number(flags.port) : undefined;
    const gw = await startGatewayServer({ config: cfg, explicitHome: home, portOverride });
    console.log(`🦞 MyClaw Gateway & Control UI listening on http://${gw.host}:${gw.port}`);
    console.log(`   WebSocket RPC: ws://${gw.host}:${gw.port}/ws`);

    const shutdown = async () => {
      console.log("\nShutting down MyClaw Gateway…");
      await gw.close();
      process.exit(0);
    };
    process.once("SIGINT", () => void shutdown());
    process.once("SIGTERM", () => void shutdown());
    return;
  }

  if (cmd === "status") {
    const cfg = loadCanonicalConfig(home);
    const paths = resolvePaths(home, cfg);
    const store = new SqliteStore(paths.stateDbPath);
    const skills = new SkillManager(paths.skillsDir, paths.soulPath, store);
    console.log(`Agent:     ${cfg.agentName}`);
    console.log(`Model:     ${cfg.llm.provider}:${cfg.llm.model}`);
    console.log(`Sessions:  ${store.listSessions(1000).length}`);
    console.log(`Memories:  ${store.searchMemories(undefined, 1000).length}`);
    console.log(`Skills:    ${skills.listSkills().length}`);
    console.log(`Cron Jobs: ${store.listCronJobs().length}`);
    store.close();
    return;
  }

  if (cmd === "skills") {
    const cfg = loadCanonicalConfig(home);
    const paths = resolvePaths(home, cfg);
    const store = new SqliteStore(paths.stateDbPath);
    const skills = new SkillManager(paths.skillsDir, paths.soulPath, store);
    for (const s of skills.listSkills()) {
      console.log(`- ${s.name} (v${s.version}, ${s.origin}): ${s.description}`);
    }
    store.close();
    return;
  }

  if (cmd === "cron") {
    const sub = positional[1] ?? "list";
    const cfg = loadCanonicalConfig(home);
    const paths = resolvePaths(home, cfg);
    const store = new SqliteStore(paths.stateDbPath);
    try {
      if (sub === "add") {
        const schedule = String(flags.schedule ?? "@every 1h");
        const job = store.createCronJob({
          name: String(flags.name ?? "CLI Scheduled Task"),
          schedule,
          prompt: String(flags.prompt ?? "Run daily briefing"),
          deliveryChannel: String(flags.channel ?? "webchat"),
          deliveryTarget: String(flags.target ?? "default"),
          nextRunAt: computeNextRunIso(schedule)
        });
        console.log(`Created cron job ${job.id} (${job.name}) -> next: ${job.nextRunAt}`);
      } else {
        for (const j of store.listCronJobs()) {
          console.log(
            `[${j.id}] ${j.name} | ${j.schedule} | ${j.enabled ? "enabled" : "disabled"} | next=${j.nextRunAt}`
          );
        }
      }
    } finally {
      store.close();
    }
    return;
  }

  console.error(`Unknown command "${cmd}". Run \`myclaw help\`.`);
  process.exitCode = 1;
}

function parseArgv(argv: string[]): { positional: string[]; flags: Record<string, string | boolean> } {
  const positional: string[] = [];
  const flags: Record<string, string | boolean> = {};
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg.startsWith("--")) {
      const eq = arg.indexOf("=");
      if (eq !== -1) {
        flags[arg.slice(2, eq)] = arg.slice(eq + 1);
      } else {
        const key = arg.slice(2);
        const next = argv[i + 1];
        if (next && !next.startsWith("--")) {
          flags[key] = next;
          i++;
        } else {
          flags[key] = true;
        }
      }
    } else if (arg === "-h") {
      flags.help = true;
    } else if (arg === "-v") {
      flags.version = true;
    } else {
      positional.push(arg);
    }
  }
  return { positional, flags };
}

function printHelp(): void {
  console.log(`🦞 MyClaw — Personal AI Assistant & Multi-Channel Control Plane

Usage:
  myclaw onboard [--home <dir>] [--name <name>] [--provider <auto|openai|anthropic|openrouter|ollama|local>] [--model <id>]
  myclaw doctor [--fix] [--home <dir>]
  myclaw chat [--home <dir>]                 Interactive terminal TUI/REPL
  myclaw ask "<prompt>" [--home <dir>]       Single-turn CLI prompt
  myclaw gateway [--port <port>] [--home <dir>]  Start HTTP/WS Gateway + Web Control UI
  myclaw skills [--home <dir>]               List workspace & self-learned skills
  myclaw cron [list|add --name N --schedule S --prompt P]
  myclaw status [--home <dir>]
`);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  void runCli(process.argv.slice(2));
}
