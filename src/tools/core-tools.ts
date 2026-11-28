import { exec } from "node:child_process";
import { existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { dirname, relative, resolve, sep } from "node:path";
import type { ApprovalDecision, ApprovalManager, PendingApprovalRequest } from "../approvals/approval-manager.js";
import { computeNextRunIso, type CronScheduler } from "../cron/scheduler.js";
import type { ToolSchemaDef } from "../llm/providers.js";
import type { McpClientManager } from "../mcp/mcp-client.js";
import type { SkillManager } from "../skills/skill-manager.js";
import type { SqliteStore } from "../state/sqlite-store.js";

export interface SubagentDelegationTask {
  role: string;
  task: string;
}

export interface SubagentDelegateHandler {
  runSubagents(
    parentSessionId: string,
    tasks: SubagentDelegationTask[]
  ): Promise<Array<{ id: string; role: string; status: string; result: string }>>;
}

export interface ToolExecutionContext {
  sessionId: string;
  workspaceDir: string;
  isSubagent?: boolean;
  inlineApprovalHandler?: (req: PendingApprovalRequest) => Promise<ApprovalDecision>;
}

export interface RegisteredTool {
  schema: ToolSchemaDef;
  execute: (args: Record<string, unknown>, ctx: ToolExecutionContext) => Promise<string>;
}

export class ToolRegistry {
  private readonly builtins = new Map<string, RegisteredTool>();

  constructor(
    private readonly deps: {
      store: SqliteStore;
      skills: SkillManager;
      approvals: ApprovalManager;
      mcp: McpClientManager;
      getCronScheduler: () => CronScheduler | undefined;
      getSubagentHandler: () => SubagentDelegateHandler | undefined;
    }
  ) {
    this.registerCoreTools();
  }

  /**
   * Returns deterministically sorted schemas (built-in + connected MCP tools)
   * so model API tool lists never churn prompt caches.
   */
  public getSchemas(opts?: { isSubagent?: boolean }): ToolSchemaDef[] {
    const list: ToolSchemaDef[] = [];
    for (const [name, tool] of this.builtins.entries()) {
      if (opts?.isSubagent && name === "delegate_subagent") continue;
      list.push(tool.schema);
    }
    for (const mcpTool of this.deps.mcp.listTools()) {
      list.push({
        name: mcpTool.qualifiedName,
        description: mcpTool.description,
        parameters: mcpTool.inputSchema
      });
    }
    return list.sort((a, b) => a.name.localeCompare(b.name));
  }

  public async executeTool(
    name: string,
    rawArgs: Record<string, unknown>,
    ctx: ToolExecutionContext
  ): Promise<string> {
    if (name.startsWith("mcp__")) {
      return this.deps.mcp.invokeTool(name, rawArgs);
    }
    const tool = this.builtins.get(name);
    if (!tool) {
      throw new Error(`Unknown tool "${name}"`);
    }
    return tool.execute(rawArgs, ctx);
  }

  private register(tool: RegisteredTool): void {
    this.builtins.set(tool.schema.name, tool);
  }

  private registerCoreTools(): void {
    this.register({
      schema: {
        name: "exec_command",
        description: "Execute a shell command in the workspace. Side-effecting commands pass through operator approval.",
        parameters: {
          type: "object",
          properties: {
            command: { type: "string", description: "Shell command line to run" },
            timeoutSeconds: { type: "number", description: "Timeout in seconds (default 30)" }
          },
          required: ["command"]
        }
      },
      execute: async (args, ctx) => {
        const command = String(args.command ?? "").trim();
        if (!command) throw new Error("`command` is required.");
        const timeoutMs = Math.min(120_000, Math.max(1_000, Number(args.timeoutSeconds ?? 30) * 1000));

        const approval = await this.deps.approvals.checkOrRequestApproval({
          sessionId: ctx.sessionId,
          command,
          cwd: ctx.workspaceDir,
          inlineHandler: ctx.inlineApprovalHandler
        });
        if (!approval.approved) {
          return `Command blocked by approval gate: ${approval.reason}`;
        }

        mkdirSync(ctx.workspaceDir, { recursive: true });
        return runScrubbedShell(command, ctx.workspaceDir, timeoutMs);
      }
    });

    this.register({
      schema: {
        name: "list_dir",
        description: "List files and directories inside a workspace path.",
        parameters: {
          type: "object",
          properties: {
            path: { type: "string", description: "Relative path inside workspace (default '.')" }
          }
        }
      },
      execute: async (args, ctx) => {
        const target = resolveWorkspaceSafePath(ctx.workspaceDir, String(args.path ?? "."));
        if (!existsSync(target)) return `Path does not exist: ${String(args.path ?? ".")}`;
        const entries = readdirSync(target, { withFileTypes: true })
          .map((d) => {
            const suffix = d.isDirectory() ? "/" : "";
            return `${d.name}${suffix}`;
          })
          .sort((a, b) => a.localeCompare(b));
        return entries.length > 0 ? entries.join("\n") : "(empty directory)";
      }
    });

    this.register({
      schema: {
        name: "read_file",
        description: "Read UTF-8 text from a file inside the workspace.",
        parameters: {
          type: "object",
          properties: {
            path: { type: "string", description: "Relative file path in workspace" },
            maxBytes: { type: "number", description: "Max bytes to return (default 32768)" }
          },
          required: ["path"]
        }
      },
      execute: async (args, ctx) => {
        const target = resolveWorkspaceSafePath(ctx.workspaceDir, String(args.path ?? ""));
        if (!existsSync(target)) throw new Error(`File not found: ${String(args.path)}`);
        const st = statSync(target);
        if (st.isDirectory()) throw new Error(`Path is a directory: ${String(args.path)}`);
        const maxBytes = Math.min(200_000, Math.max(512, Number(args.maxBytes ?? 32_768)));
        const content = readFileSync(target, "utf8");
        return content.length > maxBytes
          ? `${content.slice(0, maxBytes)}\n...[truncated ${content.length - maxBytes} chars]`
          : content;
      }
    });

    this.register({
      schema: {
        name: "write_file",
        description: "Create or overwrite a UTF-8 file inside the workspace.",
        parameters: {
          type: "object",
          properties: {
            path: { type: "string", description: "Relative file path in workspace" },
            content: { type: "string", description: "File contents to write" }
          },
          required: ["path", "content"]
        }
      },
      execute: async (args, ctx) => {
        const rel = String(args.path ?? "");
        const target = resolveWorkspaceSafePath(ctx.workspaceDir, rel);
        mkdirSync(dirname(target), { recursive: true });
        const content = String(args.content ?? "");
        writeFileSync(target, content, "utf8");
        return `Wrote ${Buffer.byteLength(content, "utf8")} bytes to ${rel}`;
      }
    });

    this.register({
      schema: {
        name: "edit_file",
        description: "Replace an exact target snippet inside an existing workspace file.",
        parameters: {
          type: "object",
          properties: {
            path: { type: "string" },
            target: { type: "string", description: "Exact substring to replace" },
            replacement: { type: "string", description: "Replacement text" }
          },
          required: ["path", "target", "replacement"]
        }
      },
      execute: async (args, ctx) => {
        const rel = String(args.path ?? "");
        const file = resolveWorkspaceSafePath(ctx.workspaceDir, rel);
        if (!existsSync(file)) throw new Error(`File not found: ${rel}`);
        const original = readFileSync(file, "utf8");
        const needle = String(args.target ?? "");
        if (!needle || !original.includes(needle)) {
          throw new Error(`Exact target snippet not found in ${rel}`);
        }
        const updated = original.replace(needle, String(args.replacement ?? ""));
        writeFileSync(file, updated, "utf8");
        return `Updated ${rel}`;
      }
    });

    this.register({
      schema: {
        name: "memory_store",
        description: "Store a durable fact, user preference, or project decision in SQLite FTS5 memory.",
        parameters: {
          type: "object",
          properties: {
            category: { type: "string", description: "e.g. preference, project, architecture, workflow" },
            content: { type: "string", description: "Concise, self-contained fact to remember" },
            tags: { type: "array", items: { type: "string" } },
            importance: { type: "number", description: "1 (low) to 5 (critical)" }
          },
          required: ["category", "content"]
        }
      },
      execute: async (args, ctx) => {
        const item = this.deps.store.storeMemory({
          category: String(args.category ?? "general"),
          content: String(args.content ?? ""),
          tags: Array.isArray(args.tags) ? args.tags.map(String) : [],
          importance: Number(args.importance ?? 3),
          sourceSessionId: ctx.sessionId
        });
        return `Stored memory ${item.id} [${item.category}] (importance ${item.importance}): ${item.content}`;
      }
    });

    this.register({
      schema: {
        name: "memory_recall",
        description: "Search curated long-term memories using SQLite FTS5 (or omit query for top memories).",
        parameters: {
          type: "object",
          properties: {
            query: { type: "string", description: "Optional search keywords" },
            limit: { type: "number" }
          }
        }
      },
      execute: async (args) => {
        const items = this.deps.store.searchMemories(
          typeof args.query === "string" ? args.query : undefined,
          Number(args.limit ?? 10)
        );
        if (items.length === 0) return "No matching memories found.";
        return items
          .map((m) => `- [${m.id}] (${m.category}, ★${m.importance}): ${m.content}`)
          .join("\n");
      }
    });

    this.register({
      schema: {
        name: "session_search",
        description: "Full-text search (FTS5) across past conversation transcripts.",
        parameters: {
          type: "object",
          properties: {
            query: { type: "string", description: "Keywords to search across sessions" },
            limit: { type: "number" }
          },
          required: ["query"]
        }
      },
      execute: async (args) => {
        const hits = this.deps.store.searchSessionsFts(
          String(args.query ?? ""),
          Number(args.limit ?? 8)
        );
        if (hits.length === 0) return "No past session messages matched.";
        return hits
          .map((h) => `- [${h.sessionId} | ${h.sessionTitle}] (${h.role}): ${h.snippet}`)
          .join("\n");
      }
    });

    this.register({
      schema: {
        name: "skill_manage",
        description: "List, read, create, or self-improve reusable SKILL.md playbooks.",
        parameters: {
          type: "object",
          properties: {
            action: { type: "string", enum: ["list", "read", "create", "patch"] },
            name: { type: "string" },
            description: { type: "string" },
            body: { type: "string" },
            appendNotes: { type: "string" },
            replaceTarget: { type: "string" },
            replacement: { type: "string" }
          },
          required: ["action"]
        }
      },
      execute: async (args) => {
        const action = String(args.action ?? "list");
        if (action === "list") {
          const list = this.deps.skills.listSkills();
          return list
            .map((s) => `- **${s.name}** (v${s.version}, ${s.origin}, uses: ${s.usageCount}): ${s.description}`)
            .join("\n");
        }
        if (action === "read") {
          const doc = this.deps.skills.readSkill(String(args.name ?? ""));
          if (!doc) return `Skill "${String(args.name)}" not found.`;
          return `# Skill: ${doc.name} (v${doc.version})\n${doc.description}\n\n${doc.body}`;
        }
        if (action === "create") {
          const doc = this.deps.skills.createOrUpdateSkill({
            name: String(args.name ?? ""),
            description: String(args.description ?? "Learned skill"),
            body: String(args.body ?? ""),
            origin: "self-learned"
          });
          return `Saved skill "${doc.name}" (v${doc.version}).`;
        }
        if (action === "patch") {
          const doc = this.deps.skills.patchSkill({
            name: String(args.name ?? ""),
            appendNotes: typeof args.appendNotes === "string" ? args.appendNotes : undefined,
            replaceTarget: typeof args.replaceTarget === "string" ? args.replaceTarget : undefined,
            replacement: typeof args.replacement === "string" ? args.replacement : undefined,
            newDescription: typeof args.description === "string" ? args.description : undefined
          });
          return `Patched skill "${doc.name}" -> v${doc.version}.`;
        }
        throw new Error(`Unsupported skill_manage action: ${action}`);
      }
    });

    this.register({
      schema: {
        name: "web_fetch",
        description: "Fetch an HTTP/HTTPS URL (SSRF-guarded) and extract readable text.",
        parameters: {
          type: "object",
          properties: {
            url: { type: "string", description: "Public http(s) URL" },
            maxChars: { type: "number" }
          },
          required: ["url"]
        }
      },
      execute: async (args) => {
        const rawUrl = String(args.url ?? "").trim();
        assertSafePublicUrl(rawUrl);
        const resp = await fetch(rawUrl, {
          headers: { "User-Agent": "MyClaw/0.1 (+personal-agent)" },
          signal: AbortSignal.timeout(15_000)
        });
        const contentType = resp.headers.get("content-type") ?? "";
        const rawText = await resp.text();
        const cleaned = contentType.includes("html") ? htmlToReadableText(rawText) : rawText;
        const maxChars = Math.min(30_000, Math.max(500, Number(args.maxChars ?? 8_000)));
        return `HTTP ${resp.status} (${contentType}):\n${cleaned.slice(0, maxChars)}`;
      }
    });

    this.register({
      schema: {
        name: "web_search",
        description: "Search the web using Brave Search API (BRAVE_API_KEY) or DuckDuckGo HTML fallback.",
        parameters: {
          type: "object",
          properties: {
            query: { type: "string" },
            count: { type: "number" }
          },
          required: ["query"]
        }
      },
      execute: async (args) => {
        const query = String(args.query ?? "").trim();
        const count = Math.min(10, Math.max(1, Number(args.count ?? 5)));
        const braveKey = process.env.BRAVE_API_KEY?.trim();
        if (braveKey) {
          const u = new URL("https://api.search.brave.com/res/v1/web/search");
          u.searchParams.set("q", query);
          u.searchParams.set("count", String(count));
          const resp = await fetch(u, {
            headers: { "X-Subscription-Token": braveKey, Accept: "application/json" },
            signal: AbortSignal.timeout(12_000)
          });
          if (resp.ok) {
            const json = (await resp.json()) as {
              web?: { results?: Array<{ title: string; url: string; description?: string }> };
            };
            const hits = json.web?.results ?? [];
            return hits.map((h, i) => `${i + 1}. **${h.title}** — ${h.url}\n   ${h.description ?? ""}`).join("\n");
          }
        }
        const ddgUrl = `https://html.duckduckgo.com/html/?q=${encodeURIComponent(query)}`;
        const resp = await fetch(ddgUrl, {
          headers: { "User-Agent": "Mozilla/5.0 MyClaw/0.1" },
          signal: AbortSignal.timeout(12_000)
        });
        const html = await resp.text();
        const matches = [...html.matchAll(/class="result__a"[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/g)].slice(
          0,
          count
        );
        if (matches.length === 0) {
          return `No search results parsed for "${query}".`;
        }
        return matches
          .map((m, idx) => `${idx + 1}. ${stripHtmlTags(m[2]).trim()} — ${m[1]}`)
          .join("\n");
      }
    });

    this.register({
      schema: {
        name: "cron_manage",
        description: "List, create, enable, disable, delete, or immediately run scheduled cron automations.",
        parameters: {
          type: "object",
          properties: {
            action: { type: "string", enum: ["list", "create", "enable", "disable", "delete", "run_now"] },
            id: { type: "string" },
            name: { type: "string" },
            schedule: { type: "string", description: "'@every 30m' or 5-field cron '0 9 * * *'" },
            prompt: { type: "string" },
            deliveryChannel: { type: "string", description: "webchat | telegram | discord | slack | whatsapp" },
            deliveryTarget: { type: "string" }
          },
          required: ["action"]
        }
      },
      execute: async (args) => {
        const action = String(args.action ?? "list");
        if (action === "list") {
          const jobs = this.deps.store.listCronJobs();
          if (jobs.length === 0) return "No scheduled cron jobs.";
          return jobs
            .map(
              (j) =>
                `- [${j.id}] **${j.name}** (${j.enabled ? "enabled" : "disabled"}) schedule=\`${j.schedule}\` next=${j.nextRunAt} -> ${j.deliveryChannel}:${j.deliveryTarget}`
            )
            .join("\n");
        }
        if (action === "create") {
          const schedule = String(args.schedule ?? "").trim();
          const nextRunAt = computeNextRunIso(schedule);
          const job = this.deps.store.createCronJob({
            name: String(args.name ?? "Scheduled Task"),
            schedule,
            prompt: String(args.prompt ?? ""),
            deliveryChannel: String(args.deliveryChannel ?? "webchat"),
            deliveryTarget: String(args.deliveryTarget ?? "default"),
            nextRunAt
          });
          return `Created cron job ${job.id} ("${job.name}") nextRunAt=${job.nextRunAt}`;
        }
        if (action === "enable" || action === "disable") {
          const id = String(args.id ?? "");
          const existing = this.deps.store.listCronJobs().find((j) => j.id === id);
          if (!existing) return `Cron job "${id}" not found.`;
          const next = action === "enable" ? computeNextRunIso(existing.schedule) : undefined;
          this.deps.store.setCronJobEnabled(id, action === "enable", next);
          return `${action === "enable" ? "Enabled" : "Disabled"} cron job ${id}.`;
        }
        if (action === "delete") {
          const ok = this.deps.store.deleteCronJob(String(args.id ?? ""));
          return ok ? `Deleted cron job ${String(args.id)}.` : `Cron job ${String(args.id)} not found.`;
        }
        if (action === "run_now") {
          const sched = this.deps.getCronScheduler();
          if (!sched) return "Cron scheduler is not active in this process.";
          const res = await sched.runJobNow(String(args.id ?? ""));
          return `Triggered job ${String(args.id)} (${res.status}):\n${res.output}`;
        }
        throw new Error(`Unsupported cron_manage action: ${action}`);
      }
    });

    this.register({
      schema: {
        name: "delegate_subagent",
        description: "Spawn one or more isolated subagents in parallel to research or execute focused subtasks.",
        parameters: {
          type: "object",
          properties: {
            tasks: {
              type: "array",
              items: {
                type: "object",
                properties: {
                  role: { type: "string", description: "Short role title, e.g. 'Codebase Researcher'" },
                  task: { type: "string", description: "Clear, self-contained instructions" }
                },
                required: ["role", "task"]
              }
            }
          },
          required: ["tasks"]
        }
      },
      execute: async (args, ctx) => {
        const handler = this.deps.getSubagentHandler();
        if (!handler) throw new Error("Subagent orchestrator is unavailable.");
        const rawTasks = Array.isArray(args.tasks) ? args.tasks : [];
        const tasks: SubagentDelegationTask[] = rawTasks.map((t: Record<string, unknown>) => ({
          role: String(t.role ?? "Subagent"),
          task: String(t.task ?? "")
        }));
        if (tasks.length === 0) throw new Error("At least one subagent task is required.");
        const results = await handler.runSubagents(ctx.sessionId, tasks);
        return results
          .map((r) => `### Subagent [${r.id}] — ${r.role} (${r.status})\n${r.result}`)
          .join("\n\n");
      }
    });
  }
}

export function resolveWorkspaceSafePath(workspaceDir: string, requestedPath: string): string {
  const root = resolve(workspaceDir);
  const resolved = resolve(root, requestedPath || ".");
  const rel = relative(root, resolved);
  if (rel.startsWith("..") || rel.includes(`..${sep}`)) {
    throw new Error(`Path "${requestedPath}" escapes workspace boundary.`);
  }
  return resolved;
}

export function assertSafePublicUrl(rawUrl: string): URL {
  const parsed = new URL(rawUrl);
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new Error(`Unsupported URL protocol: ${parsed.protocol}`);
  }
  const host = parsed.hostname.toLowerCase();
  if (
    host === "localhost" ||
    host === "127.0.0.1" ||
    host === "::1" ||
    host === "0.0.0.0" ||
    host.startsWith("169.254.") ||
    host.startsWith("10.") ||
    host.startsWith("192.168.") ||
    /^172\.(1[6-9]|2\d|3[0-1])\./.test(host)
  ) {
    throw new Error(`Blocked private/loopback host "${host}" (SSRF guard).`);
  }
  return parsed;
}

function scrubSecretEnv(env: NodeJS.ProcessEnv): NodeJS.ProcessEnv {
  const clean: NodeJS.ProcessEnv = {};
  for (const [k, v] of Object.entries(env)) {
    if (/(API_KEY|SECRET|TOKEN|PASSWORD)/i.test(k)) continue;
    clean[k] = v;
  }
  return clean;
}

function runScrubbedShell(command: string, cwd: string, timeoutMs: number): Promise<string> {
  return new Promise((resolvePromise) => {
    exec(
      command,
      {
        cwd,
        timeout: timeoutMs,
        maxBuffer: 1024 * 1024,
        env: scrubSecretEnv(process.env)
      },
      (err, stdout, stderr) => {
        const out = [stdout?.trim(), stderr?.trim()].filter(Boolean).join("\n");
        if (err) {
          const code = typeof err.code === "number" ? `exit ${err.code}` : err.signal ?? "error";
          resolvePromise(`(${code})\n${(out || err.message).slice(0, 8000)}`);
          return;
        }
        resolvePromise((out || "(exit 0, no output)").slice(0, 8000));
      }
    );
  });
}

function stripHtmlTags(html: string): string {
  return html
    .replace(/<script[\s\S]*?<\/script>/gi, " ")
    .replace(/<style[\s\S]*?<\/style>/gi, " ")
    .replace(/<[^>]+>/g, " ")
    .replace(/&nbsp;/g, " ")
    .replace(/&amp;/g, "&")
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/\s+/g, " ");
}

function htmlToReadableText(html: string): string {
  return stripHtmlTags(html).trim();
}
