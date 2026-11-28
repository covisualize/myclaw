export type RunTerminalStatus = "completed" | "failed" | "timed_out" | "cancelled";

export interface AgentRunTerminalOutcome {
  status: RunTerminalStatus;
  finalResponse: string;
  iterationsUsed: number;
  toolCallsExecuted: number;
  errorMessage?: string;
  durationMs: number;
}

/**
 * Normalizes terminal run precedence in one place (mirroring OpenClaw's
 * agent-run-terminal-outcome invariant: cancellation > timeout > error > completed)
 * so CLI, Gateway, Cron, and Subagent projections never re-derive precedence.
 */
export function normalizeRunTerminalOutcome(input: {
  cancelled?: boolean;
  timedOut?: boolean;
  error?: unknown;
  finalResponse?: string;
  iterationsUsed: number;
  toolCallsExecuted: number;
  startedAtMs: number;
}): AgentRunTerminalOutcome {
  const durationMs = Math.max(0, Date.now() - input.startedAtMs);
  if (input.cancelled) {
    return {
      status: "cancelled",
      finalResponse: input.finalResponse || "Run cancelled by operator.",
      iterationsUsed: input.iterationsUsed,
      toolCallsExecuted: input.toolCallsExecuted,
      errorMessage: "Interrupted",
      durationMs
    };
  }
  if (input.timedOut) {
    return {
      status: "timed_out",
      finalResponse: input.finalResponse || "Run exceeded its execution deadline.",
      iterationsUsed: input.iterationsUsed,
      toolCallsExecuted: input.toolCallsExecuted,
      errorMessage: "Execution timed out",
      durationMs
    };
  }
  if (input.error) {
    const msg = input.error instanceof Error ? input.error.message : String(input.error);
    return {
      status: "failed",
      finalResponse: input.finalResponse || `Agent run failed: ${msg}`,
      iterationsUsed: input.iterationsUsed,
      toolCallsExecuted: input.toolCallsExecuted,
      errorMessage: msg,
      durationMs
    };
  }
  return {
    status: "completed",
    finalResponse: input.finalResponse ?? "",
    iterationsUsed: input.iterationsUsed,
    toolCallsExecuted: input.toolCallsExecuted,
    durationMs
  };
}
