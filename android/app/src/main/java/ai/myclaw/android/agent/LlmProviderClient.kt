package ai.myclaw.android.agent

import ai.myclaw.android.data.SecureSettingsStore
import ai.myclaw.android.model.ChatMessage
import ai.myclaw.android.model.ProviderKind
import ai.myclaw.android.model.ToolCallSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ToolSchemaSpec(
    val name: String,
    val description: String,
    val parametersJson: JSONObject
)

data class LlmTurnResponse(
    val content: String,
    val toolCalls: List<ToolCallSpec>,
    val providerUsed: String,
    val modelUsed: String
)

class LlmProviderClient(
    private val settings: SecureSettingsStore,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun resolveActiveLabel(): String {
        val (kind, model, _) = resolveEndpoint()
        return "${kind.id}:$model"
    }

    private fun resolveEndpoint(): Triple<ProviderKind, String, String> {
        val chosen = settings.providerKind
        val model = settings.modelName.trim()

        if (chosen == ProviderKind.AUTO) {
            if (settings.anthropicApiKey.isNotBlank()) {
                val m = if (model.startsWith("claude")) model else "claude-sonnet-4-20250514"
                return Triple(ProviderKind.ANTHROPIC, m, "https://api.anthropic.com/v1")
            }
            if (settings.openaiApiKey.isNotBlank()) {
                return Triple(ProviderKind.OPENAI, model.ifBlank { "gpt-4o-mini" }, "https://api.openai.com/v1")
            }
            if (settings.geminiApiKey.isNotBlank()) {
                val m = if (model.startsWith("gemini")) model else "gemini-2.5-flash"
                return Triple(ProviderKind.GEMINI, m, "https://generativelanguage.googleapis.com/v1beta/openai")
            }
            if (settings.openrouterApiKey.isNotBlank()) {
                val m = if (model.contains("/")) model else "openai/gpt-4o-mini"
                return Triple(ProviderKind.OPENROUTER, m, "https://openrouter.ai/api/v1")
            }
            return Triple(ProviderKind.LOCAL, "local-on-device", "local://phone")
        }

        return when (chosen) {
            ProviderKind.ANTHROPIC -> Triple(
                ProviderKind.ANTHROPIC,
                if (model.startsWith("claude")) model else "claude-sonnet-4-20250514",
                "https://api.anthropic.com/v1"
            )
            ProviderKind.OPENAI -> Triple(
                ProviderKind.OPENAI,
                model.ifBlank { "gpt-4o-mini" },
                "https://api.openai.com/v1"
            )
            ProviderKind.OPENROUTER -> Triple(
                ProviderKind.OPENROUTER,
                if (model.contains("/")) model else "openai/gpt-4o-mini",
                "https://openrouter.ai/api/v1"
            )
            ProviderKind.GEMINI -> Triple(
                ProviderKind.GEMINI,
                if (model.startsWith("gemini")) model else "gemini-2.5-flash",
                "https://generativelanguage.googleapis.com/v1beta/openai"
            )
            ProviderKind.OLLAMA -> Triple(
                ProviderKind.OLLAMA,
                model.ifBlank { "llama3.2" },
                settings.ollamaBaseUrl.trimEnd('/')
            )
            ProviderKind.LOCAL, ProviderKind.AUTO -> Triple(
                ProviderKind.LOCAL,
                "local-on-device",
                "local://phone"
            )
        }
    }

    fun completeTurn(
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSchemaSpec>
    ): LlmTurnResponse {
        val (kind, model, baseUrl) = resolveEndpoint()
        if (kind == ProviderKind.LOCAL) {
            return runLocalTurn(history, tools)
        }
        if (kind == ProviderKind.ANTHROPIC) {
            return callAnthropic(model, baseUrl, systemPrompt, history, tools)
        }
        val key = when (kind) {
            ProviderKind.OPENAI -> settings.openaiApiKey
            ProviderKind.OPENROUTER -> settings.openrouterApiKey
            ProviderKind.GEMINI -> settings.geminiApiKey
            ProviderKind.OLLAMA -> "ollama"
            else -> ""
        }
        if (key.isBlank() && kind != ProviderKind.OLLAMA) {
            throw IllegalStateException("Missing API key for ${kind.label}. Add it in Settings or switch to On-Device Local mode.")
        }
        return callOpenAiCompatible(kind, model, baseUrl, key, systemPrompt, history, tools)
    }

    private fun callOpenAiCompatible(
        kind: ProviderKind,
        model: String,
        baseUrl: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSchemaSpec>
    ): LlmTurnResponse {
        val messagesArr = JSONArray()
        messagesArr.put(JSONObject().put("role", "system").put("content", systemPrompt))

        for (m in history) {
            if (!m.toolCallsJson.isNullOrBlank() && m.role == "assistant") {
                val rawCalls = JSONArray(m.toolCallsJson)
                val formattedCalls = JSONArray()
                for (i in 0 until rawCalls.length()) {
                    val tc = rawCalls.getJSONObject(i)
                    formattedCalls.put(
                        JSONObject()
                            .put("id", tc.getString("id"))
                            .put("type", "function")
                            .put(
                                "function",
                                JSONObject()
                                    .put("name", tc.getString("name"))
                                    .put("arguments", tc.optString("argumentsJson", "{}"))
                            )
                    )
                }
                messagesArr.put(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", if (m.content.isBlank()) JSONObject.NULL else m.content)
                        .put("tool_calls", formattedCalls)
                )
            } else if (m.role == "tool") {
                messagesArr.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", m.toolCallId ?: "")
                        .put("content", m.content)
                )
            } else {
                messagesArr.put(JSONObject().put("role", m.role).put("content", m.content))
            }
        }

        val sortedTools = tools.sortedBy { it.name }
        val toolsArr = JSONArray()
        for (t in sortedTools) {
            toolsArr.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", t.name)
                            .put("description", t.description)
                            .put("parameters", t.parametersJson)
                    )
            )
        }

        val payload = JSONObject()
            .put("model", model)
            .put("messages", messagesArr)
            .put("temperature", 0.2)
            .apply { if (toolsArr.length() > 0) put("tools", toolsArr) }

        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()

        http.newCall(req).execute().use { resp ->
            val bodyText = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("${kind.label} HTTP ${resp.code}: ${bodyText.take(300)}")
            }
            val json = JSONObject(bodyText)
            val msgObj = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val content = if (msgObj.isNull("content")) "" else msgObj.optString("content", "")
            val toolCalls = mutableListOf<ToolCallSpec>()
            val tcArr = msgObj.optJSONArray("tool_calls")
            if (tcArr != null) {
                for (i in 0 until tcArr.length()) {
                    val item = tcArr.getJSONObject(i)
                    val fn = item.getJSONObject("function")
                    toolCalls += ToolCallSpec(
                        id = item.getString("id"),
                        name = fn.getString("name"),
                        argumentsJson = fn.optString("arguments", "{}")
                    )
                }
            }
            return LlmTurnResponse(content, toolCalls, kind.id, model)
        }
    }

    private fun callAnthropic(
        model: String,
        baseUrl: String,
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSchemaSpec>
    ): LlmTurnResponse {
        val key = settings.anthropicApiKey
        if (key.isBlank()) {
            throw IllegalStateException("Missing Anthropic API key in Settings.")
        }

        val messagesArr = JSONArray()
        for (m in history) {
            when (m.role) {
                "user" -> messagesArr.put(JSONObject().put("role", "user").put("content", m.content))
                "assistant" -> {
                    val blocks = JSONArray()
                    if (m.content.isNotBlank()) {
                        blocks.put(JSONObject().put("type", "text").put("text", m.content))
                    }
                    if (!m.toolCallsJson.isNullOrBlank()) {
                        val rawCalls = JSONArray(m.toolCallsJson)
                        for (i in 0 until rawCalls.length()) {
                            val tc = rawCalls.getJSONObject(i)
                            val inputObj = runCatching { JSONObject(tc.optString("argumentsJson", "{}")) }
                                .getOrDefault(JSONObject())
                            blocks.put(
                                JSONObject()
                                    .put("type", "tool_use")
                                    .put("id", tc.getString("id"))
                                    .put("name", tc.getString("name"))
                                    .put("input", inputObj)
                            )
                        }
                    }
                    messagesArr.put(JSONObject().put("role", "assistant").put("content", blocks))
                }
                "tool" -> {
                    val resultBlock = JSONObject()
                        .put("type", "tool_result")
                        .put("tool_use_id", m.toolCallId ?: "")
                        .put("content", m.content)
                    val prev = if (messagesArr.length() > 0) messagesArr.getJSONObject(messagesArr.length() - 1) else null
                    if (prev != null && prev.optString("role") == "user" && prev.opt("content") is JSONArray) {
                        prev.getJSONArray("content").put(resultBlock)
                    } else {
                        messagesArr.put(JSONObject().put("role", "user").put("content", JSONArray().put(resultBlock)))
                    }
                }
            }
        }

        val sortedTools = tools.sortedBy { it.name }
        val toolsArr = JSONArray()
        sortedTools.forEachIndexed { idx, t ->
            val obj = JSONObject()
                .put("name", t.name)
                .put("description", t.description)
                .put("input_schema", t.parametersJson)
            if (idx == sortedTools.lastIndex) {
                obj.put("cache_control", JSONObject().put("type", "ephemeral"))
            }
            toolsArr.put(obj)
        }

        val systemArr = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", systemPrompt)
                .put("cache_control", JSONObject().put("type", "ephemeral"))
        )

        val payload = JSONObject()
            .put("model", model)
            .put("max_tokens", 4096)
            .put("temperature", 0.2)
            .put("system", systemArr)
            .put("messages", messagesArr)
            .apply { if (toolsArr.length() > 0) put("tools", toolsArr) }

        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/messages")
            .header("x-api-key", key)
            .header("anthropic-version", "2023-06-01")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()

        http.newCall(req).execute().use { resp ->
            val bodyText = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Anthropic HTTP ${resp.code}: ${bodyText.take(300)}")
            }
            val json = JSONObject(bodyText)
            val contentArr = json.optJSONArray("content") ?: JSONArray()
            val textBuilder = StringBuilder()
            val toolCalls = mutableListOf<ToolCallSpec>()
            for (i in 0 until contentArr.length()) {
                val block = contentArr.getJSONObject(i)
                when (block.optString("type")) {
                    "text" -> textBuilder.append(block.optString("text"))
                    "tool_use" -> toolCalls += ToolCallSpec(
                        id = block.getString("id"),
                        name = block.getString("name"),
                        argumentsJson = (block.optJSONObject("input") ?: JSONObject()).toString()
                    )
                }
            }
            return LlmTurnResponse(textBuilder.toString(), toolCalls, "anthropic", model)
        }
    }

    private fun runLocalTurn(history: List<ChatMessage>, tools: List<ToolSchemaSpec>): LlmTurnResponse {
        val last = history.lastOrNull()
            ?: return LlmTurnResponse("Ready on device.", emptyList(), "local", "local-on-device")

        if (last.role == "tool") {
            val toolMsgs = history.takeLastWhile { it.role == "tool" }
            val joined = toolMsgs.joinToString("\n\n") { t ->
                "• ${t.toolName ?: "tool"}:\n${t.content.take(1500)}"
            }
            return LlmTurnResponse("Completed on-device tool run:\n\n$joined", emptyList(), "local", "local-on-device")
        }

        val text = last.content.trim()
        val available = tools.map { it.name }.toSet()
        val callId = "call_${System.currentTimeMillis()}"

        fun singleTool(name: String, args: JSONObject) = LlmTurnResponse(
            content = "",
            toolCalls = listOf(ToolCallSpec(callId, name, args.toString())),
            providerUsed = "local",
            modelUsed = "local-on-device"
        )

        if (text.equals("!device", ignoreCase = true) && "device_status" in available) {
            return singleTool("device_status", JSONObject())
        }
        if (text.startsWith("!remember ", ignoreCase = true) && "memory_store" in available) {
            return singleTool(
                "memory_store",
                JSONObject().put("category", "phone-note").put("content", text.substring(10).trim()).put("importance", 4)
            )
        }
        if (text.startsWith("!recall", ignoreCase = true) && "memory_recall" in available) {
            return singleTool("memory_recall", JSONObject().put("query", text.removePrefix("!recall").trim()))
        }
        if (text.startsWith("!search ", ignoreCase = true) && "session_search" in available) {
            return singleTool("session_search", JSONObject().put("query", text.substring(8).trim()))
        }
        if (text.startsWith("!fetch ", ignoreCase = true) && "web_fetch" in available) {
            return singleTool("web_fetch", JSONObject().put("url", text.substring(7).trim()))
        }
        if (text.startsWith("!websearch ", ignoreCase = true) && "web_search" in available) {
            return singleTool("web_search", JSONObject().put("query", text.substring(11).trim()))
        }
        if (text.startsWith("!write ", ignoreCase = true) && "file_write" in available) {
            val rest = text.substring(7).trim()
            val sp = rest.indexOf(' ')
            val path = if (sp == -1) rest else rest.substring(0, sp)
            val body = if (sp == -1) "Created by MyClaw Android" else rest.substring(sp + 1)
            return singleTool("file_write", JSONObject().put("path", path).put("content", body))
        }
        if (text.startsWith("!ls", ignoreCase = true) && "file_list" in available) {
            return singleTool("file_list", JSONObject())
        }
        if (text.startsWith("!clipboard ", ignoreCase = true) && "clipboard_write" in available) {
            return singleTool("clipboard_write", JSONObject().put("text", text.substring(11).trim()))
        }
        if (text.startsWith("!skill-create ", ignoreCase = true) && "skill_manage" in available) {
            val parts = text.substring(14).trim().split(Regex("\\s+"), limit = 2)
            val slug = parts.getOrElse(0) { "mobile-workflow" }
            val body = parts.getOrElse(1) { "Reusable phone workflow." }
            return singleTool(
                "skill_manage",
                JSONObject()
                    .put("action", "create")
                    .put("name", slug)
                    .put("description", "Learned phone workflow: $slug")
                    .put("body", "# $slug\n\n$body")
            )
        }
        if (text.startsWith("!subagent ", ignoreCase = true) && "delegate_subagent" in available) {
            val tasks = JSONArray().put(
                JSONObject().put("role", "Phone Subagent").put("task", text.substring(10).trim())
            )
            return singleTool("delegate_subagent", JSONObject().put("tasks", tasks))
        }

        // Natural intent shortcuts in offline zero-key mode
        val rememberMatch = Regex("^remember\\s+that\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)
        if (rememberMatch != null && "memory_store" in available) {
            return singleTool(
                "memory_store",
                JSONObject()
                    .put("category", "preference")
                    .put("content", rememberMatch.groupValues[1].trim())
                    .put("importance", 4)
            )
        }
        val urlMatch = Regex("(https?://\\S+)").find(text)
        if (urlMatch != null && "web_fetch" in available) {
            return singleTool("web_fetch", JSONObject().put("url", urlMatch.groupValues[1]))
        }

        val helpReply = """
            🦞 **MyClaw Android** is running natively on your phone (zero-key offline mode).
            Add an API key (**Anthropic**, **OpenAI**, **Gemini**, **OpenRouter**, or **Ollama LAN**) in **Settings** anytime for full cloud reasoning, or connect to your **MyClaw Gateway**!

            Try live on-device tools right now:
            • `!device` — Check battery, network & phone runtime status
            • `!remember I prefer concise bullet-point summaries`
            • `!recall summaries` or `!search battery`
            • `!write notes/todo.md Buy espresso beans` (triggers live phone approval card!)
            • `!subagent !device` — Spawn an isolated coroutine subagent
            • Paste or **Share** any `https://...` link to fetch & inspect it
        """.trimIndent()
        return LlmTurnResponse(helpReply, emptyList(), "local", "local-on-device")
    }
}
