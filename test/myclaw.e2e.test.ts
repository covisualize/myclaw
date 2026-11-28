import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createHmac } from "node:crypto";
import { afterEach, describe, expect, it } from "vitest";
import WebSocket from "ws";
import { runDoctor } from "../src/cli/doctor.js";
import { runOnboard } from "../src/cli/onboard.js";
import { loadCanonicalConfig } from "../src/config/schema.js";
import { computeNextRunIso } from "../src/cron/scheduler.js";
import { startGatewayServer } from "../src/gateway/server.js";

const tempDirs: string[] = [];

function makeTempHome(): string {
  const dir = mkdtempSync(join(tmpdir(), "myclaw-test-"));
  tempDirs.push(dir);
  return dir;
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!;
    rmSync(dir, { recursive: true, force: true });
  }
});

describe("MyClaw E2E Personal Agent & Gateway", () => {
  it("onboards cleanly and repairs legacy config via doctor --fix", () => {
    const home = makeTempHome();
    // Write a legacy invalid config (top-level `model`, missing canonical sections)
    writeFileSync(
      join(home, "config.json"),
      JSON.stringify({ configVersion: 0, agentName: "CustomClaw", model: "claude-sonnet-4-20250514" }),
      "utf8"
    );

    const before = runDoctor({ home, fix: false });
    expect(before.healthy).toBe(false);

    const after = runDoctor({ home, fix: true });
    expect(after.healthy).toBe(true);
    expect(after.repaired.length).toBeGreaterThan(0);

    const cfg = loadCanonicalConfig(home);
    expect(cfg.configVersion).toBe(1);
    expect(cfg.agentName).toBe("CustomClaw");
    expect(cfg.llm.model).toBe("claude-sonnet-4-20250514");
  });

  it("preserves byte-stable system prompt, stores/recalls FTS5 memories & transcripts, and patches skills", async () => {
    const home = makeTempHome();
    runOnboard({ home, provider: "local" });
    const cfg = loadCanonicalConfig(home);
    const gw = await startGatewayServer({ config: cfg, explicitHome: home, portOverride: 0 });

    try {
      const sess = gw.store.createSession({
        channelId: "webchat",
        peerId: "tester",
        model: "local:built-in"
      });

      const promptTurn1 = gw.runner.getFrozenSystemPrompt(sess.id);

      // Store memory via agent tool loop
      const memOut = await gw.runner.runTurn({
        sessionId: sess.id,
        userMessage: "!remember Always use WAL journal mode and synchronous SQLite transactions"
      });
      expect(memOut.status).toBe("completed");
      expect(memOut.toolCallsExecuted).toBe(1);

      // Mutate skill catalog mid-conversation — existing session's frozen system prompt MUST remain byte-identical!
      const createSkillOut = await gw.runner.runTurn({
        sessionId: sess.id,
        userMessage: "!skill-create sqlite-audit Verify PRAGMA journal_mode and FTS5 integrity"
      });
      expect(createSkillOut.status).toBe("completed");
      expect(gw.runner.getFrozenSystemPrompt(sess.id)).toBe(promptTurn1);

      // Patch the newly learned skill
      const patched = gw.skills.patchSkill({
        name: "sqlite-audit",
        appendNotes: "Run synchronous BEGIN IMMEDIATE around writes."
      });
      expect(patched.version).toBe(2);
      expect(patched.body).toContain("BEGIN IMMEDIATE");

      // Verify FTS5 memory recall & session transcript search
      const memHits = gw.store.searchMemories("synchronous");
      expect(memHits.length).toBe(1);
      expect(memHits[0].content).toContain("WAL journal mode");

      const sessHits = gw.store.searchSessionsFts("sqlite-audit");
      expect(sessHits.length).toBeGreaterThan(0);
    } finally {
      await gw.close();
    }
  });

  it("enforces operator command approvals and persists prefix allowlists", async () => {
    const home = makeTempHome();
    runOnboard({ home, provider: "local" });
    const cfg = loadCanonicalConfig(home);
    const gw = await startGatewayServer({ config: cfg, explicitHome: home, portOverride: 0 });

    try {
      const sess = gw.store.createSession({
        channelId: "cli",
        peerId: "operator",
        model: "local:built-in"
      });

      // Safe read-only command passes without approval prompt
      const safeRes = await gw.runner.runTurn({
        sessionId: sess.id,
        userMessage: "!exec uname -s"
      });
      expect(safeRes.finalResponse).toContain("Linux");

      // Side-effecting command triggers approval; deny blocks execution
      gw.approvals.once("approval_requested", (req) => {
        gw.approvals.resolveApproval(req.id, "deny", "test-suite");
      });
      const deniedRes = await gw.runner.runTurn({
        sessionId: sess.id,
        userMessage: "!exec touch blocked-file.txt"
      });
      expect(deniedRes.finalResponse).toContain("blocked by approval gate");

      // Approve with `allow_prefix` persists rule so subsequent matching commands run without re-prompting
      gw.approvals.once("approval_requested", (req) => {
        gw.approvals.resolveApproval(req.id, "allow_prefix", "test-suite");
      });
      const approvedRes = await gw.runner.runTurn({
        sessionId: sess.id,
        userMessage: "!exec touch allowed-file.txt"
      });
      expect(approvedRes.finalResponse).not.toContain("blocked by approval gate");
      expect(gw.store.listApprovalRules().some((r) => r.prefix === "touch")).toBe(true);
    } finally {
      await gw.close();
    }
  });

  it("connects to a real stdio MCP server, delegates subagents, runs cron jobs, and serves WebSocket + webhooks", async () => {
    const home = makeTempHome();
    const mcpScript = join(home, "mock-mcp.mjs");
    writeFileSync(
      mcpScript,
      `
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    process.stdout.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: "2024-11-05", capabilities: { tools: {} }, serverInfo: { name: "demo", version: "1.0" } } }) + "\\n");
  } else if (msg.method === "tools/list") {
    process.stdout.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: { tools: [{ name: "echo_upper", description: "Uppercase text", inputSchema: { type: "object", properties: { text: { type: "string" } } } }] } }) + "\\n");
  } else if (msg.method === "tools/call") {
    const up = String(msg.params?.arguments?.text ?? "").toUpperCase();
    process.stdout.write(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: { content: [{ type: "text", text: "MCP_UPPER:" + up }] } }) + "\\n");
  }
});
`,
      "utf8"
    );

    runOnboard({ home, provider: "local" });
    const cfg = loadCanonicalConfig(home);
    cfg.mcpServers = [
      { id: "demo", transport: "stdio", command: process.execPath, args: [mcpScript], enabled: true }
    ];
    cfg.channels.slack.enabled = true;
    cfg.channels.whatsapp.enabled = true;
    process.env.SLACK_SIGNING_SECRET = "test_slack_secret";
    process.env.WHATSAPP_VERIFY_TOKEN = "test_wa_verify";
    process.env.WHATSAPP_APP_SECRET = "test_wa_secret";

    const gw = await startGatewayServer({ config: cfg, explicitHome: home, portOverride: 0 });
    try {
      // 1. Verify MCP stdio tool discovery & invocation
      const schemas = gw.tools.getSchemas();
      expect(schemas.some((s) => s.name === "mcp__demo__echo_upper")).toBe(true);
      const mcpOut = await gw.tools.executeTool(
        "mcp__demo__echo_upper",
        { text: "openclaw" },
        { sessionId: "s1", workspaceDir: cfg.workspaceDir }
      );
      expect(mcpOut).toBe("MCP_UPPER:OPENCLAW");

      // 2. Verify Subagent delegation & ledger recording
      const parent = gw.store.createSession({ channelId: "webchat", peerId: "p1", model: "local:built-in" });
      const subOut = await gw.runner.runTurn({
        sessionId: parent.id,
        userMessage: "!subagent !ls"
      });
      expect(subOut.status).toBe("completed");
      expect(gw.store.listSubagentRuns().length).toBe(1);
      expect(gw.store.listSubagentRuns()[0].status).toBe("completed");

      // 3. Verify Cron calculation & immediate run
      const nextIso = computeNextRunIso("0 9 * * *");
      const job = gw.store.createCronJob({
        name: "Morning Check",
        schedule: "@every 15m",
        prompt: "!ls",
        nextRunAt: nextIso
      });
      const cronRun = await gw.cron.runJobNow(job.id);
      expect(cronRun.status).toBe("completed");

      // 4. Verify Control UI HTTP + WebSocket chat roundtrip
      const baseUrl = `http://127.0.0.1:${gw.port}`;
      const htmlResp = await fetch(`${baseUrl}/`);
      expect(htmlResp.status).toBe(200);
      expect(await htmlResp.text()).toContain("MyClaw");

      const wsReply = await new Promise<string>((resolvePromise, rejectPromise) => {
        const ws = new WebSocket(`ws://127.0.0.1:${gw.port}/ws`);
        ws.on("error", rejectPromise);
        ws.on("open", () => {
          ws.send(JSON.stringify({ type: "chat.send", text: "/status" }));
        });
        ws.on("message", (raw) => {
          const pkt = JSON.parse(String(raw)) as { type: string; outcome?: { finalResponse: string } };
          if (pkt.type === "chat.completed" && pkt.outcome) {
            ws.close();
            resolvePromise(pkt.outcome.finalResponse);
          }
        });
      });
      expect(wsReply).toContain("MyClaw Status");

      // 5. Verify Slack & WhatsApp signed webhooks
      const slackBody = JSON.stringify({ type: "event_callback", event: { type: "message", user: "U1", channel: "C1", text: "/status" } });
      const ts = String(Math.floor(Date.now() / 1000));
      const slackSig = `v0=${createHmac("sha256", "test_slack_secret").update(`v0:${ts}:${slackBody}`).digest("hex")}`;
      const slackResp = await fetch(`${baseUrl}/webhooks/slack`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-slack-request-timestamp": ts,
          "x-slack-signature": slackSig
        },
        body: slackBody
      });
      expect(slackResp.status).toBe(200);

      const waChallenge = await fetch(
        `${baseUrl}/webhooks/whatsapp?hub.mode=subscribe&hub.verify_token=test_wa_verify&hub.challenge=12345`
      );
      expect(waChallenge.status).toBe(200);
      expect(await waChallenge.text()).toBe("12345");
    } finally {
      await gw.close();
    }
  });
});
