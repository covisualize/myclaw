import type { AgentRunner } from "../agents/agent-runner.js";
import type { ApprovalManager, PendingApprovalRequest } from "../approvals/approval-manager.js";
import type { MyClawConfig } from "../config/schema.js";
import type { CronDeliverySink } from "../cron/scheduler.js";
import type { SkillManager } from "../skills/skill-manager.js";
import type { SqliteStore } from "../state/sqlite-store.js";
import type { ChannelAdapter, InboundEnvelope, OutboundMessageEnvelope } from "./types.js";

/**
 * Central ChannelRouter owns product command trees, approval resolution, and session bindings.
 * Channel adapters remain pure transport layers.
 */
export class ChannelRouter implements CronDeliverySink {
  private readonly adapters = new Map<string, ChannelAdapter>();
  private webBroadcast?: (envelope: OutboundMessageEnvelope) => void;

  constructor(
    private config: MyClawConfig,
    private readonly store: SqliteStore,
    private readonly runner: AgentRunner,
    private readonly approvals: ApprovalManager,
    private readonly skills: SkillManager
  ) {
    this.approvals.on("approval_requested", (req: PendingApprovalRequest) => {
      void this.notifyApprovalRequest(req);
    });
  }

  public setWebBroadcast(fn: (env: OutboundMessageEnvelope) => void): void {
    this.webBroadcast = fn;
  }

  public registerAdapter(adapter: ChannelAdapter): void {
    this.adapters.set(adapter.id, adapter);
  }

  public async startAll(): Promise<void> {
    for (const adapter of this.adapters.values()) {
      await adapter.start(async (env) => {
        await this.handleInbound(env);
      });
    }
  }

  public async stopAll(): Promise<void> {
    for (const adapter of this.adapters.values()) {
      await adapter.stop();
    }
  }

  public listChannelStatuses(): Array<{
    id: string;
    displayName: string;
    enabled: boolean;
    connected: boolean;
    detail?: string;
  }> {
    return Array.from(this.adapters.values())
      .map((a) => a.getStatus())
      .sort((a, b) => a.id.localeCompare(b.id));
  }

  public async handleInbound(env: InboundEnvelope): Promise<string> {
    if (env.kind === "approval_action") {
      const ok = this.approvals.resolveApproval(
        env.approvalId,
        env.decision,
        `${env.channelId}:${env.senderId}`,
        { channelId: env.channelId, peerId: env.peerId }
      );
      const reply = ok
        ? `Resolved approval \`${env.approvalId}\` -> **${env.decision}**.`
        : `Approval \`${env.approvalId}\` is no longer pending.`;
      await this.deliverToPeer(env.channelId, env.peerId, {
        channelId: env.channelId,
        peerId: env.peerId,
        text: reply
      });
      return reply;
    }

    if (env.kind === "command") {
      const reply = await this.executeSlashCommand(env.channelId, env.peerId, env.commandName, env.argsText);
      await this.deliverToPeer(env.channelId, env.peerId, {
        channelId: env.channelId,
        peerId: env.peerId,
        text: reply
      });
      return reply;
    }

    // Check if raw user text starts with `/` when arriving from plain-text channels
    const trimmed = env.text.trim();
    if (trimmed.startsWith("/")) {
      const spaceIdx = trimmed.indexOf(" ");
      const cmd = (spaceIdx === -1 ? trimmed.slice(1) : trimmed.slice(1, spaceIdx)).toLowerCase();
      const args = spaceIdx === -1 ? "" : trimmed.slice(spaceIdx + 1).trim();
      const reply = await this.executeSlashCommand(env.channelId, env.peerId, cmd, args);
      await this.deliverToPeer(env.channelId, env.peerId, {
        channelId: env.channelId,
        peerId: env.peerId,
        text: reply
      });
      return reply;
    }

    const session = this.store.getOrCreateBoundSession({
      channelId: env.channelId,
      peerId: env.peerId,
      model: this.config.llm.model
    });

    const outcome = await this.runner.runTurn({
      sessionId: session.id,
      userMessage: env.text
    });

    await this.deliverToPeer(env.channelId, env.peerId, {
      channelId: env.channelId,
      peerId: env.peerId,
      text: outcome.finalResponse
    });
    return outcome.finalResponse;
  }

  public async executeSlashCommand(
    channelId: string,
    peerId: string,
    cmd: string,
    argsText: string
  ): Promise<string> {
    switch (cmd) {
      case "help":
        return [
          "**MyClaw Commands**",
          "- `/new` (or `/reset`) — Start a fresh bound conversation",
          "- `/model [provider:model]` — Inspect or switch session model",
          "- `/memory [query]` — Search SQLite FTS5 memories",
          "- `/search <query>` — Search past conversation transcripts",
          "- `/skills` — List installed & self-learned skills",
          "- `/cron` — List scheduled automations",
          "- `/approve <id>` / `/deny <id>` — Resolve a pending command approval",
          "- `/status` — Show gateway, session, and channel status"
        ].join("\n");

      case "new":
      case "reset": {
        const fresh = this.store.createSession({
          channelId,
          peerId,
          model: this.config.llm.model,
          title: "New Conversation"
        });
        return `Started fresh session \`${fresh.id}\` (model: \`${fresh.model}\`).`;
      }

      case "model": {
        const sess = this.store.getOrCreateBoundSession({
          channelId,
          peerId,
          model: this.config.llm.model
        });
        if (!argsText) {
          return `Current session \`${sess.id}\` model: \`${sess.model}\` (provider mode: \`${this.config.llm.provider}\`).`;
        }
        this.store.updateSessionModel(sess.id, argsText);
        return `Updated session \`${sess.id}\` model to \`${argsText}\`.`;
      }

      case "memory": {
        const items = this.store.searchMemories(argsText || undefined, 10);
        if (items.length === 0) return "No memories stored yet.";
        return items.map((m) => `- [${m.id}] (${m.category}, ★${m.importance}) ${m.content}`).join("\n");
      }

      case "search": {
        if (!argsText) return "Usage: `/search <keywords>`";
        const hits = this.store.searchSessionsFts(argsText, 8);
        if (hits.length === 0) return `No transcript hits for "${argsText}".`;
        return hits.map((h) => `- [${h.sessionId}] (${h.role}): ${h.snippet}`).join("\n");
      }

      case "skills": {
        const docs = this.skills.listSkills();
        return docs.map((s) => `- **${s.name}** (v${s.version}, ${s.origin}): ${s.description}`).join("\n");
      }

      case "cron": {
        const jobs = this.store.listCronJobs();
        if (jobs.length === 0) return "No scheduled cron jobs.";
        return jobs
          .map((j) => `- [${j.id}] **${j.name}** \`${j.schedule}\` (${j.enabled ? "enabled" : "disabled"}) next: ${j.nextRunAt}`)
          .join("\n");
      }

      case "approve": {
        const [id, flag] = argsText.split(/\s+/);
        if (!id) return "Usage: `/approve <approval_id> [prefix]`";
        const decision = flag === "prefix" ? "allow_prefix" : "allow_once";
        const ok = this.approvals.resolveApproval(id, decision, `${channelId}:${peerId}`, { channelId, peerId });
        return ok ? `Approved \`${id}\` (${decision}).` : `Approval \`${id}\` not found or expired.`;
      }

      case "deny": {
        const id = argsText.trim();
        if (!id) return "Usage: `/deny <approval_id>`";
        const ok = this.approvals.resolveApproval(id, "deny", `${channelId}:${peerId}`, { channelId, peerId });
        return ok ? `Denied \`${id}\`.` : `Approval \`${id}\` not found or expired.`;
      }

      case "status": {
        const sess = this.store.getOrCreateBoundSession({
          channelId,
          peerId,
          model: this.config.llm.model
        });
        const channels = this.listChannelStatuses()
          .map((c) => `${c.id}:${c.connected ? "online" : c.enabled ? "configured" : "off"}`)
          .join(", ");
        return [
          `**MyClaw Status**`,
          `- Bound Session: \`${sess.id}\` (${sess.messageCount} msgs, model \`${sess.model}\`)`,
          `- Memories: ${this.store.searchMemories(undefined, 1000).length} | Skills: ${this.skills.listSkills().length} | Cron Jobs: ${this.store.listCronJobs().length}`,
          `- Channels: ${channels || "webchat:online"}`
        ].join("\n");
      }

      default: {
        // Check if `/skillname` matches a workspace skill (inject as user prompt so system prompt stays byte-stable!)
        const skill = this.skills.readSkill(cmd);
        if (skill) {
          const sess = this.store.getOrCreateBoundSession({
            channelId,
            peerId,
            model: this.config.llm.model
          });
          const injectedPrompt = `Execute skill "${skill.name}":\n\n${skill.body}\n\nUser arguments: ${argsText || "(none)"}`;
          const outcome = await this.runner.runTurn({
            sessionId: sess.id,
            userMessage: injectedPrompt
          });
          return outcome.finalResponse;
        }
        return `Unknown command \`/${cmd}\`. Run \`/help\` for available commands.`;
      }
    }
  }

  public async deliver(channelId: string, target: string, text: string): Promise<void> {
    await this.deliverToPeer(channelId, target, {
      channelId,
      peerId: target,
      text
    });
  }

  private async notifyApprovalRequest(req: PendingApprovalRequest): Promise<void> {
    const sess = this.store.getSession(req.sessionId);
    if (!sess || sess.channelId === "internal" || sess.channelId === "cli") return;

    const env: OutboundMessageEnvelope = {
      channelId: sess.channelId,
      peerId: sess.peerId,
      text: `⚠️ **Operator Approval Required** (\`${req.id}\`)\nCommand: \`${req.command}\`\nReason: ${req.reason}\nReply \`/approve ${req.id}\` or \`/deny ${req.id}\`.`,
      actions: [
        { kind: "approval", approvalId: req.id, decision: "allow_once", label: "Approve Once" },
        { kind: "approval", approvalId: req.id, decision: "allow_prefix", label: `Always Allow "${req.suggestedPrefix}"` },
        { kind: "approval", approvalId: req.id, decision: "deny", label: "Deny" }
      ]
    };
    await this.deliverToPeer(sess.channelId, sess.peerId, env);
  }

  private async deliverToPeer(
    channelId: string,
    peerId: string,
    envelope: OutboundMessageEnvelope
  ): Promise<void> {
    if (channelId === "webchat") {
      this.webBroadcast?.(envelope);
      return;
    }
    const adapter = this.adapters.get(channelId);
    if (adapter) {
      await adapter.send(envelope);
    }
  }
}
