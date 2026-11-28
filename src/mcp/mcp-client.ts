import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import type { McpServerConfig } from "../config/schema.js";

export interface McpRemoteTool {
  serverId: string;
  remoteName: string;
  qualifiedName: string;
  description: string;
  inputSchema: Record<string, unknown>;
}

interface PendingRpc {
  resolve: (val: unknown) => void;
  reject: (err: Error) => void;
  timer: NodeJS.Timeout;
}

class StdioMcpConnection {
  private proc?: ChildProcessWithoutNullStreams;
  private nextId = 1;
  private buffer = "";
  private readonly pending = new Map<number, PendingRpc>();
  public tools: McpRemoteTool[] = [];

  constructor(private readonly cfg: McpServerConfig) {}

  public async connect(): Promise<void> {
    if (!this.cfg.command) {
      throw new Error(`MCP server "${this.cfg.id}" missing stdio command.`);
    }
    this.proc = spawn(this.cfg.command, this.cfg.args ?? [], {
      stdio: ["pipe", "pipe", "pipe"],
      env: { ...process.env, ...(this.cfg.env ?? {}) }
    });

    this.proc.stdout.setEncoding("utf8");
    this.proc.stdout.on("data", (chunk: string) => this.onData(chunk));
    this.proc.on("exit", (code) => {
      for (const [, p] of this.pending) {
        clearTimeout(p.timer);
        p.reject(new Error(`MCP server "${this.cfg.id}" exited (${String(code)})`));
      }
      this.pending.clear();
    });

    await this.request("initialize", {
      protocolVersion: "2024-11-05",
      capabilities: {},
      clientInfo: { name: "myclaw", version: "0.1.0" }
    });
    this.notify("notifications/initialized", {});
    const listRes = (await this.request("tools/list", {})) as {
      tools?: Array<{ name: string; description?: string; inputSchema?: Record<string, unknown> }>;
    };
    this.tools = (listRes?.tools ?? [])
      .map((t) => ({
        serverId: this.cfg.id,
        remoteName: t.name,
        qualifiedName: `mcp__${sanitizeId(this.cfg.id)}__${sanitizeId(t.name)}`,
        description: `[MCP:${this.cfg.id}] ${t.description ?? t.name}`,
        inputSchema: t.inputSchema ?? { type: "object", properties: {} }
      }))
      .sort((a, b) => a.qualifiedName.localeCompare(b.qualifiedName));
  }

  public async callTool(remoteName: string, args: Record<string, unknown>): Promise<string> {
    const res = (await this.request("tools/call", {
      name: remoteName,
      arguments: args
    })) as { content?: Array<{ type?: string; text?: string }>; isError?: boolean };

    const text = (res?.content ?? [])
      .map((c) => (typeof c.text === "string" ? c.text : JSON.stringify(c)))
      .join("\n");
    if (res?.isError) {
      throw new Error(text || `MCP tool ${remoteName} returned an error`);
    }
    return text || JSON.stringify(res);
  }

  public close(): void {
    if (this.proc && !this.proc.killed) {
      this.proc.kill("SIGTERM");
    }
  }

  private onData(chunk: string): void {
    this.buffer += chunk;
    let idx = this.buffer.indexOf("\n");
    while (idx !== -1) {
      const line = this.buffer.slice(0, idx).trim();
      this.buffer = this.buffer.slice(idx + 1);
      if (line.startsWith("{")) {
        try {
          const msg = JSON.parse(line) as {
            id?: number;
            result?: unknown;
            error?: { message?: string };
          };
          if (typeof msg.id === "number") {
            const entry = this.pending.get(msg.id);
            if (entry) {
              clearTimeout(entry.timer);
              this.pending.delete(msg.id);
              if (msg.error) {
                entry.reject(new Error(msg.error.message ?? "MCP RPC error"));
              } else {
                entry.resolve(msg.result);
              }
            }
          }
        } catch {
          // Ignore non-JSON diagnostic lines on stdout
        }
      }
      idx = this.buffer.indexOf("\n");
    }
  }

  private notify(method: string, params: Record<string, unknown>): void {
    if (!this.proc?.stdin.writable) return;
    this.proc.stdin.write(JSON.stringify({ jsonrpc: "2.0", method, params }) + "\n");
  }

  private request(method: string, params: Record<string, unknown>, timeoutMs = 15_000): Promise<unknown> {
    return new Promise((resolve, reject) => {
      if (!this.proc?.stdin.writable) {
        reject(new Error(`MCP server "${this.cfg.id}" stdin is not writable`));
        return;
      }
      const id = this.nextId++;
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`MCP request "${method}" timed out on server "${this.cfg.id}"`));
      }, timeoutMs);
      this.pending.set(id, { resolve, reject, timer });
      this.proc.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
    });
  }
}

class HttpMcpConnection {
  private nextId = 1;
  public tools: McpRemoteTool[] = [];

  constructor(private readonly cfg: McpServerConfig) {}

  public async connect(): Promise<void> {
    if (!this.cfg.url) {
      throw new Error(`MCP server "${this.cfg.id}" missing HTTP url.`);
    }
    await this.request("initialize", {
      protocolVersion: "2024-11-05",
      capabilities: {},
      clientInfo: { name: "myclaw", version: "0.1.0" }
    });
    const listRes = (await this.request("tools/list", {})) as {
      tools?: Array<{ name: string; description?: string; inputSchema?: Record<string, unknown> }>;
    };
    this.tools = (listRes?.tools ?? [])
      .map((t) => ({
        serverId: this.cfg.id,
        remoteName: t.name,
        qualifiedName: `mcp__${sanitizeId(this.cfg.id)}__${sanitizeId(t.name)}`,
        description: `[MCP:${this.cfg.id}] ${t.description ?? t.name}`,
        inputSchema: t.inputSchema ?? { type: "object", properties: {} }
      }))
      .sort((a, b) => a.qualifiedName.localeCompare(b.qualifiedName));
  }

  public async callTool(remoteName: string, args: Record<string, unknown>): Promise<string> {
    const res = (await this.request("tools/call", {
      name: remoteName,
      arguments: args
    })) as { content?: Array<{ text?: string }>; isError?: boolean };
    const text = (res?.content ?? [])
      .map((c) => (typeof c.text === "string" ? c.text : JSON.stringify(c)))
      .join("\n");
    if (res?.isError) {
      throw new Error(text || `MCP HTTP tool ${remoteName} failed`);
    }
    return text || JSON.stringify(res);
  }

  private async request(method: string, params: Record<string, unknown>): Promise<unknown> {
    const id = this.nextId++;
    const resp = await fetch(this.cfg.url!, {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      body: JSON.stringify({ jsonrpc: "2.0", id, method, params })
    });
    if (!resp.ok) {
      throw new Error(`MCP HTTP ${resp.status} from ${this.cfg.url}`);
    }
    const body = (await resp.json()) as { result?: unknown; error?: { message?: string } };
    if (body.error) {
      throw new Error(body.error.message ?? "MCP HTTP RPC error");
    }
    return body.result;
  }
}

export class McpClientManager {
  private readonly stdioConns = new Map<string, StdioMcpConnection>();
  private readonly httpConns = new Map<string, HttpMcpConnection>();
  private readonly serverStates = new Map<string, { status: "connected" | "error" | "disabled"; error?: string; toolCount: number }>();

  public async connectAll(configs: McpServerConfig[]): Promise<void> {
    for (const cfg of configs) {
      if (!cfg.enabled) {
        this.serverStates.set(cfg.id, { status: "disabled", toolCount: 0 });
        continue;
      }
      try {
        if (cfg.transport === "stdio") {
          const conn = new StdioMcpConnection(cfg);
          await conn.connect();
          this.stdioConns.set(cfg.id, conn);
          this.serverStates.set(cfg.id, { status: "connected", toolCount: conn.tools.length });
        } else {
          const conn = new HttpMcpConnection(cfg);
          await conn.connect();
          this.httpConns.set(cfg.id, conn);
          this.serverStates.set(cfg.id, { status: "connected", toolCount: conn.tools.length });
        }
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        this.serverStates.set(cfg.id, { status: "error", error: msg, toolCount: 0 });
      }
    }
  }

  /**
   * Sorted deterministically so tool definitions in model API payloads remain cache-stable.
   */
  public listTools(): McpRemoteTool[] {
    const all: McpRemoteTool[] = [];
    for (const c of this.stdioConns.values()) all.push(...c.tools);
    for (const c of this.httpConns.values()) all.push(...c.tools);
    return all.sort((a, b) => a.qualifiedName.localeCompare(b.qualifiedName));
  }

  public async invokeTool(qualifiedName: string, args: Record<string, unknown>): Promise<string> {
    const tool = this.listTools().find((t) => t.qualifiedName === qualifiedName);
    if (!tool) {
      throw new Error(`Unknown MCP tool: ${qualifiedName}`);
    }
    const stdio = this.stdioConns.get(tool.serverId);
    if (stdio) return stdio.callTool(tool.remoteName, args);
    const http = this.httpConns.get(tool.serverId);
    if (http) return http.callTool(tool.remoteName, args);
    throw new Error(`MCP server "${tool.serverId}" is not connected.`);
  }

  public getStatusSummary(): Array<{ id: string; status: string; toolCount: number; error?: string }> {
    return Array.from(this.serverStates.entries())
      .map(([id, st]) => ({ id, ...st }))
      .sort((a, b) => a.id.localeCompare(b.id));
  }

  public closeAll(): void {
    for (const c of this.stdioConns.values()) c.close();
    this.stdioConns.clear();
    this.httpConns.clear();
  }
}

function sanitizeId(raw: string): string {
  return raw.replace(/[^a-zA-Z0-9_]/g, "_");
}
