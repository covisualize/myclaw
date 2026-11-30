package ai.myclaw.android.model

enum class EngineMode {
    ON_DEVICE,
    GATEWAY_BRIDGE
}

enum class AuthMode(val id: String, val label: String) {
    API_KEY("api_key", "API Key"),
    SUBSCRIPTION("subscription", "Subscription");

    companion object {
        fun fromId(raw: String?): AuthMode =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: API_KEY
    }
}

enum class ProviderKind(val id: String, val label: String) {
    AUTO("auto", "Auto Detect"),
    ANTHROPIC("anthropic", "Anthropic Claude"),
    OPENAI("openai", "OpenAI"),
    OPENROUTER("openrouter", "OpenRouter"),
    GEMINI("gemini", "Google Gemini"),
    OLLAMA("ollama", "Ollama (LAN / Cloud)"),
    LOCAL("local", "On-Device Local (Zero-Key)");

    val supportsSubscription: Boolean
        get() = when (this) {
            ANTHROPIC, OPENAI, GEMINI, OLLAMA -> true
            AUTO, OPENROUTER, LOCAL -> false
        }

    val subscriptionPlanLabel: String
        get() = when (this) {
            ANTHROPIC -> "Claude Pro / Max Subscription"
            OPENAI -> "ChatGPT Plus / Pro / Team Subscription"
            GEMINI -> "Google One AI Pro / Gemini CLI OAuth"
            OLLAMA -> "Ollama Cloud Subscription"
            OPENROUTER -> "OpenRouter Account (Prepaid Credits)"
            AUTO -> "Auto Detect (Subscriptions & Keys)"
            LOCAL -> "Free On-Device Mode"
        }

    fun recommendedModels(authMode: AuthMode): List<String> = when (this) {
        ANTHROPIC -> if (authMode == AuthMode.SUBSCRIPTION) {
            listOf("claude-sonnet-4-6", "claude-opus-4-7", "claude-sonnet-4-20250514")
        } else {
            listOf("claude-sonnet-4-20250514", "claude-sonnet-4-6", "claude-opus-4-7")
        }
        OPENAI -> if (authMode == AuthMode.SUBSCRIPTION) {
            listOf("gpt-5.4", "gpt-5.1-codex", "gpt-5-codex-mini")
        } else {
            listOf("gpt-4o-mini", "gpt-4.1", "o4-mini")
        }
        GEMINI -> if (authMode == AuthMode.SUBSCRIPTION) {
            listOf("gemini-2.5-pro", "gemini-2.5-flash", "gemini-3.1-pro-preview")
        } else {
            listOf("gemini-2.5-flash", "gemini-2.5-pro")
        }
        OLLAMA -> if (authMode == AuthMode.SUBSCRIPTION) {
            listOf("gpt-oss:120b", "deepseek-v3.1:671b", "qwen3-coder:480b", "gemma3:27b")
        } else {
            listOf("llama3.2", "qwen2.5-coder:7b", "gemma3:4b")
        }
        OPENROUTER -> listOf("openai/gpt-4o-mini", "anthropic/claude-sonnet-4", "google/gemini-2.5-flash")
        AUTO -> listOf("gpt-5.4", "claude-sonnet-4-6", "gemini-2.5-pro", "gpt-4o-mini")
        LOCAL -> listOf("local-on-device")
    }

    companion object {
        fun fromId(raw: String?): ProviderKind =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

data class ChatModelOption(val id: String, val label: String, val provider: ProviderKind? = null)
data class ChatModelPicker(
    val selectedId: String,
    val label: String,
    val options: List<ChatModelOption>,
    val changing: Boolean = false
)

data class OAuthCredentialRecord(
    val provider: ProviderKind,
    val accessToken: String,
    val refreshToken: String = "",
    val expiresAtMs: Long = 0L,
    val accountId: String = "",
    val email: String = "",
    val projectId: String = ""
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis(), bufferMs: Long = 5 * 60 * 1000L): Boolean {
        if (expiresAtMs <= 0L) return false
        return nowMs + bufferMs >= expiresAtMs
    }
}

data class OpenAiDeviceCodePrompt(
    val deviceAuthId: String,
    val userCode: String,
    val verificationUrl: String,
    val pollIntervalSeconds: Int
)

data class PkceSessionState(
    val provider: ProviderKind,
    val authorizeUrl: String,
    val codeVerifier: String,
    val state: String,
    val redirectUri: String
)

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
