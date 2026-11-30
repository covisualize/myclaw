package ai.myclaw.android.agent

import ai.myclaw.android.data.MyClawDatabase
import ai.myclaw.android.model.RunTerminalOutcome
import ai.myclaw.android.model.normalizeTerminalOutcome
import ai.myclaw.android.skills.PhoneSkillManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SharedIterationBudget(private val maxIterations: Int) {
    private val used = AtomicInteger(0)

    fun tryConsume(): Boolean {
        while (true) {
            val cur = used.get()
            if (cur >= maxIterations) return false
            if (used.compareAndSet(cur, cur + 1)) return true
        }
    }
}

/**
 * On-device conversation loop:
 * - Freezes exact per-session system prompt bytes so prompt caches never churn mid-conversation.
 * - Shares IterationBudget across delegated parallel coroutine subagents.
 */
class OnDeviceAgentRunner(
    private val db: MyClawDatabase,
    private val skills: PhoneSkillManager,
    private val llm: LlmProviderClient,
    private val tools: PhoneToolRegistry
) : SubagentExecutor {

    private data class SessionLane(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val sessionLocks = ConcurrentHashMap<String, SessionLane>()
    private val frozenPrompts = ConcurrentHashMap<String, String>()

    fun getFrozenSystemPrompt(sessionId: String, roleNote: String? = null): String {
        return frozenPrompts.computeIfAbsent(sessionId) {
            val soul = skills.readSoul().trim()
            val catalog = skills.listSkills().joinToString("\n") { "- ${it.name}: ${it.description}" }
            buildString {
                append(soul)
                if (!roleNote.isNullOrBlank()) {
                    append("\n\n## Active Subagent Role\n").append(roleNote)
                }
                append("\n\n## Installed Skills\n").append(catalog.ifBlank { "(none)" })
            }
        }
    }

    suspend fun runTurn(
        sessionId: String,
        userMessage: String,
        isSubagent: Boolean = false,
        roleNote: String? = null,
        sharedBudget: SharedIterationBudget? = null,
        onToolActivity: ((String) -> Unit)? = null
    ): RunTerminalOutcome {
        val lane = sessionLocks.compute(sessionId) { _, current ->
            (current ?: SessionLane()).also { it.users += 1 }
        }!!
        try {
            return lane.mutex.withLock {
                runTurnExclusive(sessionId, userMessage, isSubagent, roleNote, sharedBudget, onToolActivity)
            }
        } finally {
            sessionLocks.compute(sessionId) { _, current ->
                if (current !== lane) current else {
                    lane.users -= 1
                    lane.takeIf { it.users > 0 }
                }
            }
        }
    }


    private suspend fun runTurnExclusive(
        sessionId: String,
        userMessage: String,
        isSubagent: Boolean = false,
        roleNote: String? = null,
        sharedBudget: SharedIterationBudget? = null,
        onToolActivity: ((String) -> Unit)? = null
    ): RunTerminalOutcome = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val budget = sharedBudget ?: SharedIterationBudget(16)
        var iterations = 0
        var toolCount = 0

        // Slash command fast-path for mobile ergonomics
        val trimmed = userMessage.trim()
        if (trimmed.startsWith("/") && !isSubagent) {
            db.appendMessage(sessionId, "user", trimmed)
            val reply = handleSlashCommand(sessionId, trimmed)
            db.appendMessage(sessionId, "assistant", reply)
            return@withContext normalizeTerminalOutcome(
                finalResponse = reply,
                iterationsUsed = 0,
                toolCallsExecuted = 0,
                startedAtMs = startedAt
            )
        }

        val endpoint = llm.resolveEndpoint()
        val systemPrompt = getFrozenSystemPrompt(sessionId, roleNote)
        db.appendMessage(sessionId, "user", userMessage)

        try {
            while (budget.tryConsume()) {
                iterations += 1
                val history = db.getMessages(sessionId)
                val schemas = tools.getSchemas(isSubagent = isSubagent)
                val turn = llm.completeTurn(systemPrompt, history, schemas, endpoint)

                if (turn.toolCalls.isEmpty()) {
                    val reply = turn.content.trim().ifBlank { "(completed)" }
                    db.appendMessage(sessionId, "assistant", reply)
                    return@withContext normalizeTerminalOutcome(
                        finalResponse = reply,
                        iterationsUsed = iterations,
                        toolCallsExecuted = toolCount,
                        startedAtMs = startedAt
                    )
                }

                val callsJson = JSONArray().apply {
                    turn.toolCalls.forEach { tc ->
                        put(
                            JSONObject()
                                .put("id", tc.id)
                                .put("name", tc.name)
                                .put("argumentsJson", tc.argumentsJson)
                        )
                    }
                }.toString()

                db.appendMessage(sessionId, "assistant", turn.content, toolCallsJson = callsJson)

                for (tc in turn.toolCalls) {
                    onToolActivity?.invoke("Running ${tc.name}…")
                    val parsedArgs = runCatching { JSONObject(tc.argumentsJson) }.getOrDefault(JSONObject())
                    val output = runCatching {
                        tools.executeTool(tc.name, parsedArgs, sessionId, isSubagent)
                    }.getOrElse { err ->
                        "Tool error (${tc.name}): ${err.message}"
                    }
                    toolCount += 1
                    db.appendMessage(
                        sessionId = sessionId,
                        role = "tool",
                        content = output,
                        toolCallId = tc.id,
                        toolName = tc.name
                    )
                    onToolActivity?.invoke("Completed ${tc.name}")
                }
            }

            val msg = "Reached maximum tool-calling iteration budget."
            db.appendMessage(sessionId, "assistant", msg)
            normalizeTerminalOutcome(
                timedOut = true,
                finalResponse = msg,
                iterationsUsed = iterations,
                toolCallsExecuted = toolCount,
                startedAtMs = startedAt
            )
        } catch (err: Throwable) {
            val outcome = normalizeTerminalOutcome(
                error = err,
                iterationsUsed = iterations,
                toolCallsExecuted = toolCount,
                startedAtMs = startedAt
            )
            db.appendMessage(sessionId, "assistant", outcome.finalResponse)
            outcome
        }
    }

    override suspend fun delegate(parentSessionId: String, tasks: List<Pair<String, String>>): String =
        coroutineScope {
            val shared = SharedIterationBudget(16)
            val jobs = tasks.map { (role, task) ->
                async(Dispatchers.IO) {
                    val subId = db.recordSubagentStart(parentSessionId, role, task)
                    val childSession = db.createSession("[Subagent] $role", llm.resolveActiveLabel(), explicitId = subId)
                    val outcome = runTurn(
                        sessionId = childSession.id,
                        userMessage = task,
                        isSubagent = true,
                        roleNote = "Focused mobile subagent ($role).",
                        sharedBudget = shared
                    )
                    db.completeSubagentRun(subId, outcome.status.wire, outcome.finalResponse, outcome.durationMs)
                    "### Subagent [$subId] — $role (${outcome.status.wire})\n${outcome.finalResponse}"
                }
            }
            jobs.awaitAll().joinToString("\n\n")
        }

    private suspend fun handleSlashCommand(sessionId: String, raw: String): String {
        val parts = raw.substring(1).split(Regex("\\s+"), limit = 2)
        val cmd = parts.getOrElse(0) { "" }.lowercase()
        val arg = parts.getOrElse(1) { "" }.trim()

        return when (cmd) {
            "help" -> """
                **MyClaw Mobile Slash Commands**
                • `/status` — Active model, memory count & skill count
                • `/skills` — List installed & self-learned skills
                • `/memory [query]` — Search on-device SQLite FTS4 memories
                • `/search <query>` — Search past phone conversations
                • `/<skill-name>` — Execute an installed skill playbook
            """.trimIndent()

            "status" -> {
                "• Model: `${llm.resolveActiveLabel()}`\n" +
                    "• Memories: ${db.searchMemories(null, 500).size}\n" +
                    "• Skills: ${skills.listSkills().size}\n" +
                    "• Cron Automations: ${db.listCronJobs().size}"
            }

            "skills" -> skills.listSkills().joinToString("\n") {
                "• **${it.name}** (v${it.version}, ${it.origin}): ${it.description}"
            }

            "memory" -> {
                val list = db.searchMemories(arg.ifBlank { null }, 10)
                if (list.isEmpty()) "No memories stored yet."
                else list.joinToString("\n") { "• [${it.category} ★${it.importance}] ${it.content}" }
            }

            "search" -> {
                if (arg.isBlank()) "Usage: `/search <keywords>`"
                else {
                    val hits = db.searchSessionsFts(arg, 8)
                    if (hits.isEmpty()) "No transcript matches for '$arg'."
                    else hits.joinToString("\n") { "• [${it.sessionTitle}] (${it.role}): ${it.snippet}" }
                }
            }

            else -> {
                val skill = skills.readSkill(cmd)
                if (skill != null) {
                    val injected = "Execute skill '${skill.name}':\n\n${skill.body}\n\nArguments: ${arg.ifBlank { "(none)" }}"
                    runTurn(sessionId, injected, isSubagent = true).finalResponse
                } else {
                    "Unknown command `/$cmd`. Type `/help`."
                }
            }
        }
    }
}
