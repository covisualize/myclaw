import { EventEmitter } from "node:events";
import { randomUUID } from "node:crypto";
import type { ApprovalPolicyConfig } from "../config/schema.js";
import type { SqliteStore } from "../state/sqlite-store.js";

export type ApprovalDecision = "allow_once" | "allow_prefix" | "deny";

export interface PendingApprovalRequest {
  id: string;
  sessionId: string;
  command: string;
  cwd: string;
  suggestedPrefix: string;
  reason: string;
  createdAt: string;
}

const SAFE_READONLY_BINARIES = new Set([
  "ls",
  "pwd",
  "whoami",
  "date",
  "uname",
  "cat",
  "head",
  "tail",
  "wc",
  "echo",
  "which",
  "stat",
  "file",
  "rg",
  "grep"
]);

const SAFE_GIT_SUBCOMMANDS = new Set(["status", "log", "diff", "branch", "rev-parse", "show", "remote"]);

/**
 * Typed operator approval gate shared across CLI, Control UI WebSocket, and Messaging Channels.
 * Channels map structured approval envelopes without raw product-string guessing.
 */
export class ApprovalManager extends EventEmitter {
  private readonly pending = new Map<
    string,
    {
      request: PendingApprovalRequest;
      resolve: (decision: ApprovalDecision) => void;
      timer: NodeJS.Timeout;
    }
  >();

  constructor(
    private policy: ApprovalPolicyConfig,
    private readonly store: SqliteStore
  ) {
    super();
  }

  public updatePolicy(policy: ApprovalPolicyConfig): void {
    this.policy = policy;
  }

  public classifyCommand(command: string): { needsApproval: boolean; reason: string; suggestedPrefix: string } {
    const trimmed = command.trim();
    const suggestedPrefix = deriveCommandPrefix(trimmed);

    if (this.policy.mode === "autonomous") {
      return { needsApproval: false, reason: "policy:autonomous", suggestedPrefix };
    }

    const rules = this.store.listApprovalRules();
    for (const rule of rules) {
      if (trimmed === rule.prefix || trimmed.startsWith(`${rule.prefix} `)) {
        return { needsApproval: false, reason: `allowlist:${rule.prefix}`, suggestedPrefix };
      }
    }

    if (this.policy.mode === "always-ask") {
      return { needsApproval: true, reason: "policy:always-ask", suggestedPrefix };
    }

    // In `smart` mode, reject shell chaining/redirections from fast-path and allow simple read-only inspections.
    if (/[;&|`$<>()]|\r|\n/.test(trimmed)) {
      return {
        needsApproval: true,
        reason: "Command contains shell chaining, redirection, or subshell operators.",
        suggestedPrefix
      };
    }

    const tokens = trimmed.split(/\s+/);
    const bin = tokens[0] ?? "";
    if (SAFE_READONLY_BINARIES.has(bin)) {
      return { needsApproval: false, reason: `readonly:${bin}`, suggestedPrefix };
    }
    if (bin === "git" && tokens[1] && SAFE_GIT_SUBCOMMANDS.has(tokens[1])) {
      return { needsApproval: false, reason: `readonly:git ${tokens[1]}`, suggestedPrefix };
    }

    return {
      needsApproval: true,
      reason: `Command "${bin}" may modify files, processes, or network state.`,
      suggestedPrefix
    };
  }

  public async checkOrRequestApproval(params: {
    sessionId: string;
    command: string;
    cwd: string;
    inlineHandler?: (req: PendingApprovalRequest) => Promise<ApprovalDecision>;
  }): Promise<{ approved: boolean; reason: string }> {
    const check = this.classifyCommand(params.command);
    if (!check.needsApproval) {
      return { approved: true, reason: check.reason };
    }

    const request: PendingApprovalRequest = {
      id: `apr_${randomUUID().slice(0, 8)}`,
      sessionId: params.sessionId,
      command: params.command,
      cwd: params.cwd,
      suggestedPrefix: check.suggestedPrefix,
      reason: check.reason,
      createdAt: new Date().toISOString()
    };

    if (params.inlineHandler && this.listenerCount("approval_requested") === 0) {
      const decision = await params.inlineHandler(request);
      if (decision === "allow_prefix") {
        this.store.addApprovalRule(request.suggestedPrefix, "cli-operator");
      }
      return {
        approved: decision !== "deny",
        reason: decision === "deny" ? "Denied by operator" : `Approved (${decision})`
      };
    }

    const decision = await new Promise<ApprovalDecision>((resolve) => {
      const timer = setTimeout(() => {
        this.pending.delete(request.id);
        this.emit("approval_resolved", { id: request.id, decision: "deny", reason: "timeout" });
        resolve("deny");
      }, this.policy.timeoutMs);

      this.pending.set(request.id, { request, resolve, timer });
      this.emit("approval_requested", request);

      if (params.inlineHandler) {
        void params.inlineHandler(request).then((d) => {
          this.resolveApproval(request.id, d, "inline-operator");
        });
      }
    });

    return {
      approved: decision !== "deny",
      reason: decision === "deny" ? "Denied or timed out awaiting operator approval" : `Approved (${decision})`
    };
  }

  public resolveApproval(id: string, decision: ApprovalDecision, actor = "operator", scope?: { sessionId?: string; channelId?: string; peerId?: string }): boolean {
    const entry = this.pending.get(id);
    if (!entry || !["allow_once", "allow_prefix", "deny"].includes(decision)) return false;
    if (scope) {
      const session = this.store.getSession(entry.request.sessionId);
      if (!session ||
          (scope.sessionId !== undefined && session.id !== scope.sessionId) ||
          (scope.channelId !== undefined && session.channelId !== scope.channelId) ||
          (scope.peerId !== undefined && session.peerId !== scope.peerId)) return false;
    }
    clearTimeout(entry.timer);
    this.pending.delete(id);

    if (decision === "allow_prefix") {
      this.store.addApprovalRule(entry.request.suggestedPrefix, actor);
    }
    entry.resolve(decision);
    this.emit("approval_resolved", { id, decision, actor, request: entry.request });
    return true;
  }

  public listPending(): PendingApprovalRequest[] {
    return Array.from(this.pending.values()).map((e) => e.request);
  }
}

export function deriveCommandPrefix(command: string): string {
  const parts = command.trim().split(/\s+/).filter(Boolean);
  if (parts.length === 0) return "";
  if (parts.length >= 2 && ["git", "npm", "pnpm", "node", "npx", "docker", "gh"].includes(parts[0])) {
    return `${parts[0]} ${parts[1]}`;
  }
  return parts[0];
}
