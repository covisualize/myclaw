import { EventEmitter } from "node:events";
import type { ApprovalDecision, PendingApprovalRequest } from "../approvals/approval-manager.js";
import type { MyClawConfig } from "../config/schema.js";
import type { CronAgentExecutor } from "../cron/scheduler.js";
import { completeTurn, type ChatTurnMessage, type ToolCallSpec } from "../llm/providers.js";
import type { SkillManager } from "../skills/skill-manager.js";
import type { CronJobRecord, SqliteStore, StoredMessage } from "../state/sqlite-store.js";
import type { SubagentDelegateHandler, SubagentDelegationTask, ToolRegistry } from "../tools/core-tools.js";
import { normalizeRunTerminalOutcome, type AgentRunTerminalOutcome } from "./terminal-outcome.js";

export class SharedIterationBudget {
  private used = 0;
  constructor(public readonly maxTotal: number) {}

  public get remaining(): number {
    return Math.max(0, this.maxTotal - this.used);
  }

  public consume(): boolean {
    if (this.used >= this.maxTotal) return false;
    this.used += 1;
    return true;
  }

  public get totalUsed(): number {
    return this.used;
  }
}

interface AgentTurn {
    sessionId: string;
    userMessage: string;
    isSubagent?: boolean;
    roleOverride?: string;
    sharedBudget?: SharedIterationBudget;
    events?: AgentRunEvents;
  }

export interface AgentRunEvents {
  onToken?: (delta: string) => void;
  onToolStart?: (toolName: string, args: Record<string, unknown>) => void;
  onToolEnd?: (toolName: string, outputPreview: string) => void;
  inlineApprovalHandler?: (req: PendingApprovalRequest) => Promise<ApprovalDecision>;
  signal?: AbortSignal;
}

/**
 * Core AgentRunner:
 * - Caches a byte-stable system prompt per session so conversation prefixes never churn mid-session.
 * - Enforces strict role alternation and single terminal outcome normalization.
 * - Shares IterationBudget with delegated parallel subagents.
 */
export class AgentRunner extends EventEmitter implements SubagentDelegateHandler, CronAgentExecutor {
  private readonly lanes = new Map<string, Promise<void>>();
  private readonly sessionSystemPrompts = new Map<string, string>();

  constructor(
    private config: MyClawConfig,
    private readonly store: SqliteStore,
    private readonly skills: SkillManager,
    private readonly tools: ToolRegistry
  ) {
    super();
  }

  public updateConfig(config: MyClawConfig): void {
    this.config = config;
  }

  /**
   * Builds the session's system prompt once and freezes its exact bytes for the life of the session
   * so Anthropic/OpenAI prefix caches stay warm across turns.
   */
  public getFrozenSystemPrompt(sessionId: string, roleOverride?: string): string {
    const existing = this.sessionSystemPrompts.get(sessionId);
    if (existing) return existing;

    const soul = this.skills.readSoul().trim();
    const skillCatalog = this.skills
      .listSkills()
      .map((s) => `- ${s.name}: ${s.description}`)
      .join("\n");

    const promptParts = [
      soul,
      roleOverride ? `## Active Role\n${roleOverride}` : "",
      `## Installed Skills Catalog (use \`skill_manage\` with action="read" to load full instructions; create/patch skills after complex multi-step workflows)\n${skillCatalog || "(none)"}`,
      `## Memory & Recall Guidance\nUse \`memory_recall\` and \`session_search\` when prior context helps, and \`memory_store\` to persist durable user preferences or architecture facts.`
    ].filter(Boolean);

    const frozen = promptParts.join("\n\n");
    this.sessionSystemPrompts.set(sessionId, frozen);
    return frozen;
  }

  public async inSession<T>(id: string, work: () => Promise<T>): Promise<T> {
    const prev = this.lanes.get(id) ?? Promise.resolve();
    const result = prev.then(work);
    const tail = result.then(() => undefined, () => undefined);
    this.lanes.set(id, tail);
    try {
      return await result;
    } finally {
      if (this.lanes.get(id) === tail) this.lanes.delete(id);
    }
  }

  public runTurn(params: AgentTurn): Promise<AgentRunTerminalOutcome> {
    return this.inSession(params.sessionId, () => this.runTurnExclusive(params));
  }

  private async runTurnExclusive(params: AgentTurn): Promise<AgentRunTerminalOutcome> {
    const startedAtMs = Date.now();
    if (params.events?.signal?.aborted) {
      return normalizeRunTerminalOutcome({ cancelled: true, iterationsUsed: 0, toolCallsExecuted: 0, startedAtMs });
    }
    const budget = params.sharedBudget ?? new SharedIterationBudget(this.config.llm.maxIterations);
    let iterationsUsed = 0;
    let toolCallsExecuted = 0;

    const session =
      this.store.getSession(params.sessionId) ??
      this.store.createSession({
        id: params.sessionId,
        channelId: "internal",
        peerId: "system",
        model: this.config.llm.model
      });

    const systemPrompt = this.getFrozenSystemPrompt(session.id, params.roleOverride);
    this.store.appendMessage({
      sessionId: session.id,
      role: "user",
      content: params.userMessage
    });

    this.emit("turn_started", { sessionId: session.id, userMessage: params.userMessage });

    try {
      while (budget.remaining > 0) {
        if (params.events?.signal?.aborted) {
          return normalizeRunTerminalOutcome({
            cancelled: true,
            iterationsUsed,
            toolCallsExecuted,
            startedAtMs
          });
        }

        budget.consume();
        iterationsUsed += 1;

        const storedHistory = this.store.getSessionMessages(session.id);
        const turnMessages = buildTurnMessages(systemPrompt, storedHistory);
        const toolSchemas = this.tools.getSchemas({ isSubagent: params.isSubagent });

        const turnRes = await completeTurn({
          config: this.config.llm,
          sessionModelOverride: session.model,
          messages: turnMessages,
          tools: toolSchemas,
          signal: params.events?.signal,
          onToken: (delta) => {
            params.events?.onToken?.(delta);
            this.emit("token", { sessionId: session.id, delta });
          }
        });

        if (turnRes.toolCalls.length === 0) {
          const finalText = turnRes.content.trim() || "(completed)";
          this.store.appendMessage({
            sessionId: session.id,
            role: "assistant",
            content: finalText
          });
          const outcome = normalizeRunTerminalOutcome({
            finalResponse: finalText,
            iterationsUsed,
            toolCallsExecuted,
            startedAtMs
          });
          this.emit("turn_completed", { sessionId: session.id, outcome });
          return outcome;
        }

        // Record assistant tool_calls turn
        this.store.appendMessage({
          sessionId: session.id,
          role: "assistant",
          content: turnRes.content || "",
          toolCallsJson: JSON.stringify(turnRes.toolCalls)
        });

        // Execute each requested tool call in order and append tool result messages
        for (const tc of turnRes.toolCalls) {
          let parsedArgs: Record<string, unknown> = {};
          try {
            parsedArgs = JSON.parse(tc.argumentsJson || "{}") as Record<string, unknown>;
          } catch {
            parsedArgs = {};
          }

          params.events?.onToolStart?.(tc.name, parsedArgs);
          this.emit("tool_started", { sessionId: session.id, toolName: tc.name, args: parsedArgs });

          let toolOutput: string;
          try {
            toolOutput = await this.tools.executeTool(tc.name, parsedArgs, {
              sessionId: session.id,
              workspaceDir: this.config.workspaceDir,
              isSubagent: params.isSubagent,
              inlineApprovalHandler: params.events?.inlineApprovalHandler
            });
          } catch (toolErr) {
            const msg = toolErr instanceof Error ? toolErr.message : String(toolErr);
            toolOutput = `Tool error (${tc.name}): ${msg}`;
          }

          toolCallsExecuted += 1;
          this.store.appendMessage({
            sessionId: session.id,
            role: "tool",
            content: toolOutput,
            toolCallId: tc.id,
            toolName: tc.name
          });

          params.events?.onToolEnd?.(tc.name, toolOutput.slice(0, 280));
          this.emit("tool_finished", {
            sessionId: session.id,
            toolName: tc.name,
            preview: toolOutput.slice(0, 280)
          });
        }
      }

      const budgetMsg = "Reached maximum tool-calling iteration budget for this turn.";
      this.store.appendMessage({
        sessionId: session.id,
        role: "assistant",
        content: budgetMsg
      });
      return normalizeRunTerminalOutcome({
        timedOut: true,
        finalResponse: budgetMsg,
        iterationsUsed,
        toolCallsExecuted,
        startedAtMs
      });
    } catch (err) {
      if (params.events?.signal?.aborted) {
        return normalizeRunTerminalOutcome({
          cancelled: true,
          iterationsUsed,
          toolCallsExecuted,
          startedAtMs
        });
      }
      const outcome = normalizeRunTerminalOutcome({
        error: err,
        iterationsUsed,
        toolCallsExecuted,
        startedAtMs
      });
      this.emit("turn_completed", { sessionId: session.id, outcome });
      return outcome;
    }
  }

  public async runSubagents(
    parentSessionId: string,
    tasks: SubagentDelegationTask[]
  ): Promise<Array<{ id: string; role: string; status: string; result: string }>> {
    const sharedBudget = new SharedIterationBudget(Math.max(6, this.config.llm.maxIterations));

    const executions = tasks.map(async (item) => {
      const rec = this.store.createSubagentRun({
        parentSessionId,
        task: item.task,
        role: item.role
      });
      this.emit("subagent_started", rec);

      const childSession = this.store.createSession({
        id: `sess_${rec.id}`,
        title: `[Subagent] ${item.role}`,
        channelId: "subagent",
        peerId: parentSessionId,
        model: this.config.llm.model
      });

      const outcome = await this.runTurn({
        sessionId: childSession.id,
        userMessage: item.task,
        isSubagent: true,
        roleOverride: `You are a focused subagent (${item.role}) delegated by parent session ${parentSessionId}. Complete the assigned task concisely and return concrete findings.`,
        sharedBudget
      });

      this.store.completeSubagentRun({
        id: rec.id,
        status: outcome.status,
        result: outcome.finalResponse,
        iterationsUsed: outcome.iterationsUsed,
        durationMs: outcome.durationMs
      });
      this.emit("subagent_completed", { id: rec.id, role: item.role, outcome });

      return {
        id: rec.id,
        role: item.role,
        status: outcome.status,
        result: outcome.finalResponse
      };
    });

    return Promise.all(executions);
  }

  public async runScheduledPrompt(job: CronJobRecord): Promise<{ status: string; output: string }> {
    const cronSession = this.store.getOrCreateBoundSession({
      channelId: "cron",
      peerId: job.id,
      model: this.config.llm.model,
      title: `[Cron] ${job.name}`
    });
    const outcome = await this.runTurn({
      sessionId: cronSession.id,
      userMessage: job.prompt
    });
    return { status: outcome.status, output: outcome.finalResponse };
  }
}

function buildTurnMessages(systemPrompt: string, history: StoredMessage[]): ChatTurnMessage[] {
  const out: ChatTurnMessage[] = [{ role: "system", content: systemPrompt }];
  for (const m of history) {
    let toolCalls: ToolCallSpec[] | undefined;
    if (m.toolCallsJson) {
      try {
        toolCalls = JSON.parse(m.toolCallsJson) as ToolCallSpec[];
      } catch {
        toolCalls = undefined;
      }
    }
    out.push({
      role: m.role,
      content: m.content,
      toolCalls,
      toolCallId: m.toolCallId ?? undefined,
      toolName: m.toolName ?? undefined
    });
  }
  return out;
}
