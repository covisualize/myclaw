package ai.myclaw.android.model

enum class EngineMode {
    ON_DEVICE,
    GATEWAY_BRIDGE
}

enum class ProviderKind(val id: String, val label: String) {
    AUTO("auto", "Auto Detect"),
    ANTHROPIC("anthropic", "Anthropic Claude"),
    OPENAI("openai", "OpenAI"),
    OPENROUTER("openrouter", "OpenRouter"),
    GEMINI("gemini", "Google Gemini"),
    OLLAMA("ollama", "Ollama (LAN)"),
    LOCAL("local", "On-Device Local (Zero-Key)");

    companion object {
        fun fromId(raw: String?): ProviderKind =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class ApprovalDecision(val wire: String) {
    ALLOW_ONCE("allow_once"),
    ALLOW_ALWAYS("allow_prefix"),
    DENY("deny")
}

data class SessionRecord(
    val id: String,
    val title: String,
    val model: String,
    val createdAt: String,
    val updatedAt: String,
    val messageCount: Int
)

data class ToolCallSpec(
    val id: String,
    val name: String,
    val argumentsJson: String
)

data class ChatMessage(
    val id: String,
    val sessionId: String,
    val seq: Int,
    val role: String, // system | user | assistant | tool
    val content: String,
    val toolCallsJson: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val createdAt: String = ""
)

data class MemoryRecord(
    val id: String,
    val category: String,
    val content: String,
    val importance: Int,
    val updatedAt: String
)

data class SessionSearchHit(
    val sessionId: String,
    val sessionTitle: String,
    val role: String,
    val snippet: String
)

data class SkillDoc(
    val name: String,
    val description: String,
    val body: String,
    val version: Int,
    val origin: String,
    val usageCount: Int
)

data class CronJobRecord(
    val id: String,
    val name: String,
    val intervalMinutes: Long,
    val prompt: String,
    val enabled: Boolean,
    val lastStatus: String?,
    val lastOutput: String?,
    val updatedAt: String
)

data class SubagentRunRecord(
    val id: String,
    val parentSessionId: String,
    val role: String,
    val task: String,
    val status: String,
    val result: String?,
    val durationMs: Long,
    val createdAt: String
)

data class PendingApproval(
    val id: String,
    val source: String, // "on-device" | "gateway"
    val toolOrCommand: String,
    val summary: String,
    val ruleKey: String
)

data class LicenseNotice(
    val title: String,
    val body: String
)

enum class TerminalStatus(val wire: String) {
    COMPLETED("completed"),
    FAILED("failed"),
    TIMED_OUT("timed_out"),
    CANCELLED("cancelled")
}

data class RunTerminalOutcome(
    val status: TerminalStatus,
    val finalResponse: String,
    val iterationsUsed: Int,
    val toolCallsExecuted: Int,
    val durationMs: Long
)

/**
 * Single terminal outcome normalizer (cancelled > timed_out > failed > completed)
 * shared across chat turns, WorkManager cron runs, and subagents.
 */
fun normalizeTerminalOutcome(
    cancelled: Boolean = false,
    timedOut: Boolean = false,
    error: Throwable? = null,
    finalResponse: String = "",
    iterationsUsed: Int,
    toolCallsExecuted: Int,
    startedAtMs: Long
): RunTerminalOutcome {
    val elapsed = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
    return when {
        cancelled -> RunTerminalOutcome(
            status = TerminalStatus.CANCELLED,
            finalResponse = finalResponse.ifBlank { "Run cancelled." },
            iterationsUsed = iterationsUsed,
            toolCallsExecuted = toolCallsExecuted,
            durationMs = elapsed
        )
        timedOut -> RunTerminalOutcome(
            status = TerminalStatus.TIMED_OUT,
            finalResponse = finalResponse.ifBlank { "Reached maximum tool-calling iteration budget." },
            iterationsUsed = iterationsUsed,
            toolCallsExecuted = toolCallsExecuted,
            durationMs = elapsed
        )
        error != null -> RunTerminalOutcome(
            status = TerminalStatus.FAILED,
            finalResponse = finalResponse.ifBlank { "Agent error: ${error.message ?: error::class.simpleName}" },
            iterationsUsed = iterationsUsed,
            toolCallsExecuted = toolCallsExecuted,
            durationMs = elapsed
        )
        else -> RunTerminalOutcome(
            status = TerminalStatus.COMPLETED,
            finalResponse = finalResponse,
            iterationsUsed = iterationsUsed,
            toolCallsExecuted = toolCallsExecuted,
            durationMs = elapsed
        )
    }
}
