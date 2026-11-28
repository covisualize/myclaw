import { createInterface } from "node:readline/promises";
import { stdin as input, stdout as output } from "node:process";
import { AgentRunner } from "../agents/agent-runner.js";
import { ApprovalManager, type ApprovalDecision, type PendingApprovalRequest } from "../approvals/approval-manager.js";
import { ChannelRouter } from "../channels/router.js";
import { resolvePaths, type MyClawConfig } from "../config/schema.js";
import { CronScheduler } from "../cron/scheduler.js";
import { resolveProvider } from "../llm/providers.js";
import { McpClientManager } from "../mcp/mcp-client.js";
import { SkillManager } from "../skills/skill-manager.js";
import { SqliteStore } from "../state/sqlite-store.js";
import { ToolRegistry } from "../tools/core-tools.js";

const ANSI = {
  reset: "\x1b[0m",
  bold: "\x1b[1m",
  dim: "\x1b[2m",
  orange: "\x1b[38;5;209m",
  cyan: "\x1b[36m",
  green: "\x1b[32m",
  yellow: "\x1b[33m"
};

export async function startInteractiveTui(params: {
  config: MyClawConfig;
  explicitHome?: string;
}): Promise<void> {
  const { config } = params;
  const paths = resolvePaths(params.explicitHome, config);
  const store = new SqliteStore(paths.stateDbPath);
  const skills = new SkillManager(paths.skillsDir, paths.soulPath, store);
  const approvals = new ApprovalManager(config.approvals, store);
  const mcp = new McpClientManager();
  await mcp.connectAll(config.mcpServers);

  let cronRef: CronScheduler | undefined;
  let runnerRef: AgentRunner | undefined;

  const tools = new ToolRegistry({
    store,
    skills,
    approvals,
    mcp,
    getCronScheduler: () => cronRef,
    getSubagentHandler: () => runnerRef
  });

  const runner = new AgentRunner(config, store, skills, tools);
  runnerRef = runner;
  const router = new ChannelRouter(config, store, runner, approvals, skills);
  const cron = new CronScheduler(
    store,
    runner,
    {
      deliver: async (_ch, _target, text) => {
        output.write(`\n${ANSI.yellow}${text}${ANSI.reset}\n`);
      }
    },
    5_000
  );
  cronRef = cron;
  cron.start();

  const resolvedProvider = resolveProvider(config.llm);
  let activeSession = store.getOrCreateBoundSession({
    channelId: "cli",
    peerId: "local-operator",
    model: config.llm.model,
    title: "CLI Session"
  });

  const rl = createInterface({ input, output });

  output.write(
    [
      `${ANSI.orange}${ANSI.bold}╭──────────────────────────────────────────────────────────╮${ANSI.reset}`,
      `${ANSI.orange}${ANSI.bold}│ 🦞 ${config.agentName.padEnd(18)} Personal AI Assistant (TUI)       │${ANSI.reset}`,
      `${ANSI.orange}${ANSI.bold}╰──────────────────────────────────────────────────────────╯${ANSI.reset}`,
      `${ANSI.dim}Session: ${activeSession.id} · Model: ${resolvedProvider.kind}:${resolvedProvider.model} · Approvals: ${config.approvals.mode}${ANSI.reset}`,
      `${ANSI.dim}Type /help for slash commands, or /quit to exit.${ANSI.reset}\n\n`
    ].join("\n")
  );

  const inlineApprovalHandler = async (req: PendingApprovalRequest): Promise<ApprovalDecision> => {
    output.write(
      `\n${ANSI.yellow}${ANSI.bold}⚠ Approval Required (${req.id})${ANSI.reset}\n` +
        `  Command: ${ANSI.cyan}${req.command}${ANSI.reset}\n` +
        `  Reason:  ${req.reason}\n`
    );
    const ans = (
      await rl.question(`  Allow? [y = once / a = always allow "${req.suggestedPrefix}" / N = deny]: `)
    )
      .trim()
      .toLowerCase();
    if (ans === "a" || ans === "always") return "allow_prefix";
    if (ans === "y" || ans === "yes") return "allow_once";
    return "deny";
  };

  try {
    while (true) {
      const line = (await rl.question(`${ANSI.orange}${ANSI.bold}you › ${ANSI.reset}`)).trim();
      if (!line) continue;
      if (line === "/quit" || line === "/exit") break;

      if (line === "/sessions") {
        const list = store.listSessions(15);
        for (const s of list) {
          const mark = s.id === activeSession.id ? "*" : " ";
          output.write(`${mark} ${s.id}  [${s.channelId}]  ${s.title} (${s.messageCount} msgs)\n`);
        }
        continue;
      }

      if (line.startsWith("/switch ")) {
        const id = line.slice(8).trim();
        const found = store.getSession(id);
        if (!found) {
          output.write(`Session "${id}" not found.\n`);
        } else {
          activeSession = found;
          output.write(`Switched to session ${found.id} (${found.title}).\n`);
        }
        continue;
      }

      if (line.startsWith("/")) {
        const sp = line.indexOf(" ");
        const cmd = (sp === -1 ? line.slice(1) : line.slice(1, sp)).toLowerCase();
        const args = sp === -1 ? "" : line.slice(sp + 1).trim();
        const reply = await router.executeSlashCommand("cli", "local-operator", cmd, args);
        if (cmd === "new" || cmd === "reset") {
          activeSession = store.getOrCreateBoundSession({
            channelId: "cli",
            peerId: "local-operator",
            model: config.llm.model
          });
        }
        output.write(`\n${reply}\n\n`);
        continue;
      }

      let streamed = false;
      const outcome = await runner.runTurn({
        sessionId: activeSession.id,
        userMessage: line,
        events: {
          inlineApprovalHandler,
          onToolStart: (toolName, args) => {
            output.write(`${ANSI.dim}  ┊ ⚙ ${toolName}(${JSON.stringify(args)})${ANSI.reset}\n`);
          },
          onToolEnd: (toolName, preview) => {
            output.write(`${ANSI.dim}  ┊ ✓ ${toolName}: ${preview.replace(/\s+/g, " ").slice(0, 120)}${ANSI.reset}\n`);
          },
          onToken: (delta) => {
            if (!streamed) {
              output.write(`\n${ANSI.green}${ANSI.bold}claw › ${ANSI.reset}`);
              streamed = true;
            }
            output.write(delta);
          }
        }
      });

      if (!streamed) {
        output.write(`\n${ANSI.green}${ANSI.bold}claw › ${ANSI.reset}${outcome.finalResponse}`);
      }
      output.write("\n\n");
    }
  } finally {
    cron.stop();
    mcp.closeAll();
    rl.close();
    store.close();
  }
}
