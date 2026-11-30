import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { existsSync, readFileSync } from "node:fs";
import { dirname, extname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { WebSocketServer, WebSocket } from "ws";
import { controlRequestAllowed, isLoopbackHost } from "./access.js";
import { gatewayModels, OPENCLAW_DEFAULT_MODEL } from "./model-picker.js";
import { OpenClawBridge } from "./openclaw-bridge.js";
import { normalizeRunTerminalOutcome } from "../agents/terminal-outcome.js";
import { randomUUID } from "node:crypto";
import { AgentRunner } from "../agents/agent-runner.js";
import { ApprovalManager, type ApprovalDecision } from "../approvals/approval-manager.js";
import { DiscordAdapter } from "../channels/discord.js";
import { ChannelRouter } from "../channels/router.js";
import { SlackAdapter } from "../channels/slack.js";
import { TelegramAdapter } from "../channels/telegram.js";
import { WhatsAppAdapter } from "../channels/whatsapp.js";
import { resolvePaths, type MyClawConfig } from "../config/schema.js";
import { computeNextRunIso, CronScheduler } from "../cron/scheduler.js";
import { resolveProvider } from "../llm/providers.js";
import { McpClientManager } from "../mcp/mcp-client.js";
import { SkillManager } from "../skills/skill-manager.js";
import { SqliteStore } from "../state/sqlite-store.js";
import { ToolRegistry } from "../tools/core-tools.js";

export interface GatewayRuntime {
  server: Server;
  store: SqliteStore;
  skills: SkillManager;
  approvals: ApprovalManager;
  mcp: McpClientManager;
  tools: ToolRegistry;
  runner: AgentRunner;
  router: ChannelRouter;
  cron: CronScheduler;
  port: number;
  host: string;
  close: () => Promise<void>;
}

export async function startGatewayServer(params: {
  config: MyClawConfig;
  explicitHome?: string;
  portOverride?: number;
}): Promise<GatewayRuntime> {
  const { config } = params;
  const host = config.gateway.host;
  if (!isLoopbackHost(host)) throw new Error("Gateway must bind to loopback; use an authenticated TLS proxy for remote access.");
  const controlToken = process.env.MYCLAW_GATEWAY_TOKEN?.trim() ?? "";
  if (controlToken && !/^[A-Za-z0-9_-]{32,}$/.test(controlToken)) {
    throw new Error("MYCLAW_GATEWAY_TOKEN must contain at least 32 URL-safe characters.");
  }
  const openClaw = OpenClawBridge.fromEnv();
  const namespace = openClaw ? "openclaw-" : "";
  const picker = gatewayModels(openClaw ? process.env.MYCLAW_OPENCLAW_MODELS : process.env.MYCLAW_GATEWAY_MODELS,
    !!openClaw, config.llm);
  const isWebSession = (s: { channelId: string; peerId: string }) =>
    s.channelId === "webchat" && s.peerId.startsWith("openclaw-") === !!openClaw;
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
  const telegram = new TelegramAdapter(config.channels.telegram, store);
  const discord = new DiscordAdapter(config.channels.discord);
  const slack = new SlackAdapter(config.channels.slack);
  const whatsapp = new WhatsAppAdapter(config.channels.whatsapp);

  router.registerAdapter(telegram);
  router.registerAdapter(discord);
  router.registerAdapter(slack);
  router.registerAdapter(whatsapp);

  const cron = new CronScheduler(store, runner, router, 5_000);
  cronRef = cron;

  // Ensure a default webchat session exists so Control UI opens ready to chat
  const defaultSession = store.getOrCreateBoundSession({
    channelId: "webchat",
    peerId: `${namespace}default`,
    model: openClaw ? "openclaw/default" : config.llm.model,
    title: "Personal Assistant"
  });

  const uiPublicDir = resolveUiPublicDir();
  const clients = new Map<WebSocket, string>();
  const pickerFor = (id: string) => {
    const stored = store.getSession(id)?.model ?? picker.defaultId;
    const selectedId = openClaw && !picker.has(stored) ? picker.defaultId : stored;
    return { selectedId, label: picker.currentLabel(selectedId), options: picker.options };
  };
  const getWebSession = (id: string) => {
    const session = store.getSession(id);
    return session && isWebSession(session) ? session : undefined;
  };
  const createWebSession = (title?: string, model?: string) => store.createSession({
    channelId: "webchat",
    peerId: `${namespace}web_${randomUUID()}`,
    model: openClaw ? "openclaw/default" : model || config.llm.model,
    title: title?.trim() || "New Conversation"
  });

  const broadcast = (payload: Record<string, unknown>, sessionId?: string) => {
    const raw = JSON.stringify(payload);
    for (const [ws, watched] of clients) {
      if ((!sessionId || watched === sessionId) && ws.readyState === WebSocket.OPEN) {
        ws.send(raw);
      }
    }
  };

  const buildSnapshot = () => {
    const resolvedProvider = resolveProvider(config.llm);
    return {
      agentName: config.agentName,
      provider: openClaw ? "openclaw" : resolvedProvider.kind,
      model: openClaw ? "openclaw/default" : resolvedProvider.model,
      approvalMode: config.approvals.mode,
      defaultSessionId: defaultSession.id,
      modelPicker: pickerFor(defaultSession.id),
      sessions: store.listSessions(100).filter(isWebSession).slice(0, 30),
      memories: store.searchMemories(undefined, 25),
      skills: skills.listSkills().map((s) => ({
        name: s.name,
        description: s.description,
        version: s.version,
        origin: s.origin,
        usageCount: s.usageCount
      })),
      cronJobs: store.listCronJobs(),
      subagentRuns: store.listSubagentRuns(20),
      pendingApprovals: approvals.listPending().filter(req => getWebSession(req.sessionId)),
      approvalRules: store.listApprovalRules(),
      channels: [
        { id: "webchat", displayName: "Web Control UI", enabled: true, connected: true, detail: "WebSocket active" },
        ...router.listChannelStatuses()
      ],
      mcpServers: mcp.getStatusSummary(),
      tools: tools.getSchemas().map((t) => ({ name: t.name, description: t.description })),
      soul: skills.readSoul()
    };
  };

  router.setWebBroadcast((envelope) => {
    broadcast({ type: "channel.outbound", envelope });
    broadcast({ type: "gateway.snapshot", state: buildSnapshot() });
  });

  approvals.on("approval_requested", (request) => {
    if (getWebSession(request.sessionId)) broadcast({ type: "approval.requested", request }, request.sessionId);
  });
  approvals.on("approval_resolved", (evt) => {
    if (evt.request && getWebSession(evt.request.sessionId)) broadcast({ type: "approval.resolved", ...evt }, evt.request.sessionId);
    broadcast({ type: "gateway.snapshot", state: buildSnapshot() });
  });
  runner.on("token", (evt) => broadcast({ type: "chat.token", ...evt }, evt.sessionId));
  runner.on("tool_started", (evt) => broadcast({ type: "chat.tool_start", ...evt }, evt.sessionId));
  runner.on("tool_finished", (evt) => broadcast({ type: "chat.tool_end", ...evt }, evt.sessionId));
  runner.on("subagent_started", () => broadcast({ type: "gateway.snapshot", state: buildSnapshot() }));
  runner.on("subagent_completed", () => broadcast({ type: "gateway.snapshot", state: buildSnapshot() }));

  const server = createServer(async (req, res) => {
    try {
      const path = new URL(req.url ?? "/", "http://localhost").pathname;
      if (!["/webhooks/slack", "/webhooks/whatsapp"].includes(path) && !controlRequestAllowed(req, controlToken)) {
        sendJson(res, 403, { error: "Gateway control access denied" });
        return;
      }
      await handleHttpRequest(req, res, {
        config,
        store,
        skills,
        approvals,
        runner,
        router,
        cron,
        slack,
        whatsapp,
        uiPublicDir,
        getWebSession,
        createWebSession,
        buildSnapshot,
        broadcast
      });
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      sendJson(res, 500, { error: msg });
    }
  });

  const wss = new WebSocketServer({ noServer: true, maxPayload: 256 * 1024 });
  server.on("upgrade", (req, socket, head) => {
    if (req.url !== "/ws" || !controlRequestAllowed(req, controlToken)) {
      socket.end("HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
      return;
    }
    wss.handleUpgrade(req, socket, head, ws => wss.emit("connection", ws));
  });
  wss.on("connection", (ws) => {
    clients.set(ws, defaultSession.id);
    ws.send(JSON.stringify({ type: "gateway.snapshot", state: buildSnapshot() }));

    ws.on("close", () => {
      clients.delete(ws);
    });

    ws.on("message", async (raw) => {
      try {
        const msg = JSON.parse(String(raw)) as Record<string, unknown>;
        const type = String(msg.type ?? "");

        if (type === "session.create") {
          const created = createWebSession(typeof msg.title === "string" ? msg.title : undefined);
          clients.set(ws, created.id);
          ws.send(JSON.stringify({ type: "session.created", session: created }));
          broadcast({ type: "gateway.snapshot", state: buildSnapshot() });
          return;
        }

        if (type === "session.watch") {
          const session = getWebSession(String(msg.sessionId ?? ""));
          if (!session) throw new Error("Unknown webchat session");
          clients.set(ws, session.id);
          ws.send(JSON.stringify({ type: "session.history", sessionId: session.id,
            messages: store.getSessionMessages(session.id), modelPicker: pickerFor(session.id) }));
          return;
        }

        if (type === "model.select") {
          const id = typeof msg.modelId === "string" ? msg.modelId : "";
          const sessionId = clients.get(ws);
          if (!sessionId || !getWebSession(sessionId) || !picker.has(id)) {
            throw new Error("That model is not enabled on this gateway.");
          }
          const result = await runner.inSession(sessionId, async () => {
            store.updateSessionModel(sessionId, id);
            return pickerFor(sessionId);
          });
          broadcast({ type: "model.changed", sessionId, modelPicker: result }, sessionId);
          return;
        }

        if (type === "approval.resolve") {
          const id = String(msg.approvalId ?? "");
          const decision = String(msg.decision ?? "deny") as ApprovalDecision;
          const sessionId = clients.get(ws);
          if (!sessionId || !approvals.resolveApproval(id, decision, "gateway-operator", { sessionId })) {
            throw new Error("Approval unavailable for this session");
          }
          return;
        }

        if (type === "chat.send") {
          const text = String(msg.text ?? "").trim();
          if (!text) return;
          const requestedSessionId = typeof msg.sessionId === "string" ? msg.sessionId : undefined;
          const sess = getWebSession(requestedSessionId ?? clients.get(ws) ?? defaultSession.id);
          if (!sess) throw new Error("Unknown webchat session");
          clients.set(ws, sess.id);
          if (openClaw) {
            const result = await runner.inSession(sess.id, async () => {
              const startedAtMs = Date.now();
              store.appendMessage({ sessionId: sess.id, role: "user", content: text });
              const meta = { startedAtMs, iterationsUsed: 0, toolCallsExecuted: 0 };
              let outcome;
              try {
                const selected = pickerFor(sess.id).selectedId;
                const override = selected === OPENCLAW_DEFAULT_MODEL ? undefined : selected;
                outcome = normalizeRunTerminalOutcome({ ...meta, finalResponse: await openClaw.complete(sess.id, text, override) });
              } catch (error) {
                const timedOut = error instanceof Error && error.name === "TimeoutError";
                outcome = normalizeRunTerminalOutcome({ ...meta, error, timedOut,
                  finalResponse: timedOut ? "OpenClaw timed out. Check the upstream session before retrying." :
                    error instanceof Error && error.message.startsWith("OpenClaw") ? error.message :
                    "Could not reach OpenClaw. Check the gateway connection." });
              }
              store.appendMessage({ sessionId: sess.id, role: "assistant", content: outcome.finalResponse });
              return { outcome, messages: store.getSessionMessages(sess.id) };
            });
            broadcast({ type: "chat.completed", sessionId: sess.id, ...result }, sess.id);
            broadcast({ type: "gateway.snapshot", state: buildSnapshot() });
            return;
          }

          if (text.startsWith("/")) {
            const sp = text.indexOf(" ");
            const cmd = (sp === -1 ? text.slice(1) : text.slice(1, sp)).toLowerCase();
            const argsText = sp === -1 ? "" : text.slice(sp + 1).trim();
            // Approval is out-of-band: a live turn may be waiting on it.
            if (cmd === "approve" || cmd === "deny") {
              const reply = await router.executeSlashCommand(sess.channelId, sess.peerId, cmd, argsText);
              ws.send(JSON.stringify({ type: "gateway.notice", message: reply }));
              return;
            }
            const native = ["help", "new", "reset", "model", "memory", "search", "skills", "cron", "status"];
            const skill = !native.includes(cmd) ? skills.readSkill(cmd) : undefined;
            const cmdReply = skill
              ? (await runner.runTurn({ sessionId: sess.id,
                  userMessage: `Execute skill "${skill.name}":\n\n${skill.body}\n\nUser arguments: ${argsText || "(none)"}`
                })).finalResponse
              : await runner.inSession(sess.id, async () => {
                  store.appendMessage({ sessionId: sess.id, role: "user", content: text });
                  const reply = await router.executeSlashCommand(sess.channelId, sess.peerId, cmd, argsText);
                  store.appendMessage({ sessionId: sess.id, role: "assistant", content: reply });
                  return reply;
                });
            broadcast({
              type: "chat.completed",
              sessionId: sess.id,
              outcome: { status: "completed", finalResponse: cmdReply },
              messages: store.getSessionMessages(sess.id)
            }, sess.id);
            broadcast({ type: "gateway.snapshot", state: buildSnapshot() });
            return;
          }

          const outcome = await runner.runTurn({
            sessionId: sess.id,
            userMessage: text
          });
          broadcast({
            type: "chat.completed",
            sessionId: sess.id,
            outcome,
            messages: store.getSessionMessages(sess.id)
          }, sess.id);
          broadcast({ type: "gateway.snapshot", state: buildSnapshot() });
        }
      } catch (wsErr) {
        const errText = wsErr instanceof Error ? wsErr.message : String(wsErr);
        ws.send(JSON.stringify({ type: "gateway.error", error: errText }));
      }
    });
  });

  await router.startAll();
  cron.start();

  const desiredPort = params.portOverride ?? config.gateway.port;

  await new Promise<void>((resolveListen, rejectListen) => {
    server.once("error", rejectListen);
    server.listen(desiredPort, host, () => resolveListen());
  });

  const addr = server.address();
  const actualPort = typeof addr === "object" && addr ? addr.port : desiredPort;

  return {
    server,
    store,
    skills,
    approvals,
    mcp,
    tools,
    runner,
    router,
    cron,
    port: actualPort,
    host,
    close: async () => {
      cron.stop();
      await router.stopAll();
      mcp.closeAll();
      for (const ws of clients.keys()) ws.close();
      wss.close();
      await new Promise<void>((r) => server.close(() => r()));
      store.close();
    }
  };
}

async function handleHttpRequest(
  req: IncomingMessage,
  res: ServerResponse,
  ctx: {
    config: MyClawConfig;
    store: SqliteStore;
    skills: SkillManager;
    approvals: ApprovalManager;
    runner: AgentRunner;
    router: ChannelRouter;
    cron: CronScheduler;
    slack: SlackAdapter;
    whatsapp: WhatsAppAdapter;
    uiPublicDir: string;
    getWebSession: (id: string) => ReturnType<SqliteStore["getSession"]>;
    createWebSession: (title?: string, model?: string) => ReturnType<SqliteStore["createSession"]>;
    buildSnapshot: () => Record<string, unknown>;
    broadcast: (payload: Record<string, unknown>) => void;
  }
): Promise<void> {
  const url = new URL(req.url ?? "/", `http://${req.headers.host ?? "127.0.0.1"}`);
  const method = req.method ?? "GET";

  if (method === "GET" && url.pathname === "/api/health") {
    sendJson(res, 200, { ok: true, service: "myclaw-gateway", protocolVersion: 1 });
    return;
  }

  if (method === "GET" && url.pathname === "/api/snapshot") {
    sendJson(res, 200, ctx.buildSnapshot());
    return;
  }

  const sessMsgMatch = url.pathname.match(/^\/api\/sessions\/([^/]+)\/messages$/);
  if (method === "GET" && sessMsgMatch) {
    const id = decodeURIComponent(sessMsgMatch[1]);
    if (!ctx.getWebSession(id)) {
      sendJson(res, 404, { error: "Unknown webchat session" });
      return;
    }
    sendJson(res, 200, { messages: ctx.store.getSessionMessages(id) });
    return;
  }

  if (method === "POST" && url.pathname === "/api/sessions") {
    const body = await readJsonBody(req);
    const created = ctx.createWebSession(
      typeof body.title === "string" ? body.title : undefined,
      typeof body.model === "string" ? body.model : undefined
    );
    ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
    sendJson(res, 201, { session: created });
    return;
  }

  if (method === "GET" && url.pathname === "/api/memories") {
    const q = url.searchParams.get("q") ?? undefined;
    sendJson(res, 200, { memories: ctx.store.searchMemories(q, 30) });
    return;
  }

  if (method === "POST" && url.pathname === "/api/memories") {
    const body = await readJsonBody(req);
    const item = ctx.store.storeMemory({
      category: String(body.category ?? "note"),
      content: String(body.content ?? ""),
      tags: Array.isArray(body.tags) ? body.tags.map(String) : [],
      importance: Number(body.importance ?? 3)
    });
    ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
    sendJson(res, 201, { memory: item });
    return;
  }

  const delMemMatch = url.pathname.match(/^\/api\/memories\/([^/]+)$/);
  if (method === "DELETE" && delMemMatch) {
    const ok = ctx.store.deleteMemory(decodeURIComponent(delMemMatch[1]));
    ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
    sendJson(res, 200, { deleted: ok });
    return;
  }

  if (method === "GET" && url.pathname === "/api/search") {
    const q = url.searchParams.get("q") ?? "";
    sendJson(res, 200, {
      sessionHits: ctx.store.searchSessionsFts(q, 15),
      memoryHits: ctx.store.searchMemories(q, 15)
    });
    return;
  }

  const skillMatch = url.pathname.match(/^\/api\/skills\/([^/]+)$/);
  if (method === "GET" && skillMatch) {
    const doc = ctx.skills.readSkill(decodeURIComponent(skillMatch[1]));
    if (!doc) {
      sendJson(res, 404, { error: "Skill not found" });
      return;
    }
    sendJson(res, 200, { skill: doc });
    return;
  }

  if (method === "POST" && url.pathname === "/api/skills") {
    const body = await readJsonBody(req);
    const doc = ctx.skills.createOrUpdateSkill({
      name: String(body.name ?? ""),
      description: String(body.description ?? ""),
      body: String(body.body ?? ""),
      origin: "operator"
    });
    ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
    sendJson(res, 201, { skill: doc });
    return;
  }

  if (method === "PUT" && url.pathname === "/api/soul") {
    const body = await readJsonBody(req);
    ctx.skills.writeSoul(String(body.content ?? ""));
    ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
    sendJson(res, 200, { ok: true });
    return;
  }

  if (method === "POST" && url.pathname === "/api/cron") {
    const body = await readJsonBody(req);
    const action = String(body.action ?? "create");
    if (action === "create") {
      const schedule = String(body.schedule ?? "@every 1h");
      const nextRunAt = computeNextRunIso(schedule);
      const job = ctx.store.createCronJob({
        name: String(body.name ?? "Scheduled Task"),
        schedule,
        prompt: String(body.prompt ?? ""),
        deliveryChannel: String(body.deliveryChannel ?? "webchat"),
        deliveryTarget: String(body.deliveryTarget ?? "default"),
        nextRunAt
      });
      ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
      sendJson(res, 201, { job });
      return;
    }
    if (action === "toggle") {
      const id = String(body.id ?? "");
      const enabled = Boolean(body.enabled);
      const existing = ctx.store.listCronJobs().find((j) => j.id === id);
      const next = enabled && existing ? computeNextRunIso(existing.schedule) : undefined;
      ctx.store.setCronJobEnabled(id, enabled, next);
      ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
      sendJson(res, 200, { ok: true });
      return;
    }
    if (action === "run_now") {
      const resRun = await ctx.cron.runJobNow(String(body.id ?? ""));
      ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
      sendJson(res, 200, resRun);
      return;
    }
    if (action === "delete") {
      ctx.store.deleteCronJob(String(body.id ?? ""));
      ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
      sendJson(res, 200, { ok: true });
      return;
    }
  }

  if (method === "POST" && url.pathname === "/api/subagents") {
    const body = await readJsonBody(req);
    const parentId = String(body.sessionId ?? ctx.store.listSessions(1)[0]?.id ?? "web_root");
    const tasks = Array.isArray(body.tasks)
      ? body.tasks.map((t: Record<string, unknown>) => ({
          role: String(t.role ?? "Worker"),
          task: String(t.task ?? "")
        }))
      : [];
    const results = await ctx.runner.runSubagents(parentId, tasks);
    ctx.broadcast({ type: "gateway.snapshot", state: ctx.buildSnapshot() });
    sendJson(res, 200, { results });
    return;
  }

  const aprMatch = url.pathname.match(/^\/api\/approvals\/([^/]+)$/);
  if (method === "POST" && aprMatch) {
    const body = await readJsonBody(req);
    const ok = ctx.approvals.resolveApproval(
      decodeURIComponent(aprMatch[1]),
      String(body.decision ?? "deny") as ApprovalDecision,
      "rest-api",
      { channelId: "webchat", sessionId: String(body.sessionId ?? "") }
    );
    sendJson(res, 200, { resolved: ok });
    return;
  }

  // Messaging Channel Webhooks
  if (method === "POST" && url.pathname === "/webhooks/slack") {
    const raw = await readRawBody(req);
    const out = await ctx.slack.handleWebhookPayload(raw, {
      timestamp: typeof req.headers["x-slack-request-timestamp"] === "string"
        ? req.headers["x-slack-request-timestamp"]
        : undefined,
      signature: typeof req.headers["x-slack-signature"] === "string"
        ? req.headers["x-slack-signature"]
        : undefined
    });
    sendJson(res, out.status, out.body);
    return;
  }

  if (url.pathname === "/webhooks/whatsapp") {
    if (method === "GET") {
      const check = ctx.whatsapp.verifyChallenge(url.searchParams);
      res.writeHead(check.status, { "Content-Type": "text/plain" });
      res.end(check.body);
      return;
    }
    if (method === "POST") {
      const raw = await readRawBody(req);
      const out = await ctx.whatsapp.handleWebhookPost(
        raw,
        typeof req.headers["x-hub-signature-256"] === "string"
          ? req.headers["x-hub-signature-256"]
          : undefined
      );
      sendJson(res, out.status, { ok: out.status === 200 });
      return;
    }
  }

  // Serve Static Control UI
  const relPath = url.pathname === "/" ? "index.html" : url.pathname.replace(/^\/+/, "");
  const safeFile = resolve(ctx.uiPublicDir, relPath);
  if (safeFile.startsWith(ctx.uiPublicDir) && existsSync(safeFile)) {
    const ext = extname(safeFile);
    const mime =
      ext === ".html"
        ? "text/html; charset=utf-8"
        : ext === ".css"
          ? "text/css; charset=utf-8"
          : ext === ".js"
            ? "application/javascript; charset=utf-8"
            : "application/octet-stream";
    res.writeHead(200, { "Content-Type": mime });
    res.end(readFileSync(safeFile));
    return;
  }

  sendJson(res, 404, { error: "Not found" });
}

function resolveUiPublicDir(): string {
  const here = dirname(fileURLToPath(import.meta.url));
  const candidate = resolve(here, "../ui/public");
  if (existsSync(candidate)) return candidate;
  return resolve(here, "../../src/ui/public");
}

function sendJson(res: ServerResponse, status: number, body: unknown): void {
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
  res.end(JSON.stringify(body));
}

function readRawBody(req: IncomingMessage): Promise<string> {
  return new Promise((resolvePromise, rejectPromise) => {
    const chunks: Buffer[] = [];
    req.on("data", (c: Buffer) => chunks.push(c));
    req.on("end", () => resolvePromise(Buffer.concat(chunks).toString("utf8")));
    req.on("error", rejectPromise);
  });
}

async function readJsonBody(req: IncomingMessage): Promise<Record<string, unknown>> {
  const raw = await readRawBody(req);
  if (!raw.trim()) return {};
  return JSON.parse(raw) as Record<string, unknown>;
}
