package ai.myclaw.android.agent

import ai.myclaw.android.auth.SubscriptionAuthManager
import ai.myclaw.android.data.SecureSettingsStore
import ai.myclaw.android.model.AuthMode
import ai.myclaw.android.model.ChatMessage
import ai.myclaw.android.model.ProviderKind
import ai.myclaw.android.model.ToolCallSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.StringReader
import java.util.UUID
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

data class ResolvedEndpoint(
    val kind: ProviderKind,
    val authMode: AuthMode,
    val model: String,
    val baseUrl: String
)

class LlmProviderClient(
    private val settings: SecureSettingsStore,
    private val authManager: SubscriptionAuthManager = SubscriptionAuthManager(settings),
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build(),
    private val openAiApiBaseUrl: String = "https://api.openai.com/v1",
    private val openAiCodexBaseUrl: String = "https://chatgpt.com/backend-api",
    private val anthropicBaseUrl: String = "https://api.anthropic.com/v1",
    private val geminiApiBaseUrl: String = "https://generativelanguage.googleapis.com/v1beta/openai",
    private val googleCodeAssistBaseUrl: String = "https://cloudcode-pa.googleapis.com",
    private val openRouterBaseUrl: String = "https://openrouter.ai/api/v1",
    private val ollamaCloudBaseUrl: String = "https://ollama.com/v1"
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun resolveActiveLabel(): String {
        val ep = resolveEndpoint()
        val suffix = if (ep.authMode == AuthMode.SUBSCRIPTION) "·sub" else ""
        return "${ep.kind.id}$suffix:${ep.model}"
    }

    fun resolveEndpoint(): ResolvedEndpoint {
        val chosen = settings.providerKind
        val model = settings.modelName.trim()

        if (chosen == ProviderKind.AUTO) {
            // Check configured providers in priority order, honoring each provider's selected AuthMode.
            val candidates = listOf(
                ProviderKind.ANTHROPIC,
                ProviderKind.OPENAI,
                ProviderKind.GEMINI,
                ProviderKind.OPENROUTER,
                ProviderKind.OLLAMA
            )
            for (cand in candidates) {
                val mode = settings.getAuthMode(cand)
                val ready = when {
                    mode == AuthMode.SUBSCRIPTION && settings.hasSubscriptionCredential(cand) -> true
                    mode == AuthMode.API_KEY && cand != ProviderKind.OLLAMA && settings.hasApiKeyCredential(cand) -> true
                    settings.hasSubscriptionCredential(cand) -> true
                    cand != ProviderKind.OLLAMA && settings.hasApiKeyCredential(cand) -> true
                    else -> false
                }
                if (ready) {
                    val effectiveMode = if (mode == AuthMode.SUBSCRIPTION && settings.hasSubscriptionCredential(cand)) {
                        AuthMode.SUBSCRIPTION
                    } else if (mode == AuthMode.API_KEY && cand != ProviderKind.OLLAMA && settings.hasApiKeyCredential(cand)) {
                        AuthMode.API_KEY
                    } else if (settings.hasSubscriptionCredential(cand)) {
                        AuthMode.SUBSCRIPTION
                    } else {
                        AuthMode.API_KEY
                    }
                    return buildEndpoint(cand, effectiveMode, model)
                }
            }
            return ResolvedEndpoint(ProviderKind.LOCAL, AuthMode.API_KEY, "local-on-device", "local://phone")
        }

        if (chosen == ProviderKind.LOCAL) {
            return ResolvedEndpoint(ProviderKind.LOCAL, AuthMode.API_KEY, "local-on-device", "local://phone")
        }

        val authMode = settings.getAuthMode(chosen)
        return buildEndpoint(chosen, authMode, model)
    }

    private fun buildEndpoint(kind: ProviderKind, authMode: AuthMode, requestedModel: String): ResolvedEndpoint {
        return when (kind) {
            ProviderKind.ANTHROPIC -> {
                val defaultModel = if (authMode == AuthMode.SUBSCRIPTION) "claude-sonnet-4-6" else "claude-sonnet-4-20250514"
                val m = if (requestedModel.startsWith("claude")) requestedModel else defaultModel
                ResolvedEndpoint(ProviderKind.ANTHROPIC, authMode, m, anthropicBaseUrl)
            }
            ProviderKind.OPENAI -> {
                if (authMode == AuthMode.SUBSCRIPTION) {
                    val m = if (isLikelyChatGptSubscriptionModel(requestedModel)) requestedModel else "gpt-5.4"
                    ResolvedEndpoint(ProviderKind.OPENAI, AuthMode.SUBSCRIPTION, m, openAiCodexBaseUrl)
                } else {
                    val m = if (requestedModel.isNotBlank() && !requestedModel.startsWith("claude") && !requestedModel.startsWith("gemini") && !requestedModel.contains("/")) {
                        requestedModel
                    } else {
                        "gpt-4o-mini"
                    }
                    ResolvedEndpoint(ProviderKind.OPENAI, AuthMode.API_KEY, m, openAiApiBaseUrl)
                }
            }
            ProviderKind.GEMINI -> {
                val defaultModel = if (authMode == AuthMode.SUBSCRIPTION) "gemini-2.5-pro" else "gemini-2.5-flash"
                val m = if (requestedModel.startsWith("gemini")) requestedModel else defaultModel
                val url = if (authMode == AuthMode.SUBSCRIPTION) googleCodeAssistBaseUrl else geminiApiBaseUrl
                ResolvedEndpoint(ProviderKind.GEMINI, authMode, m, url)
            }
            ProviderKind.OPENROUTER -> {
                val m = if (requestedModel.contains("/")) requestedModel else "openai/gpt-4o-mini"
                ResolvedEndpoint(ProviderKind.OPENROUTER, AuthMode.API_KEY, m, openRouterBaseUrl)
            }
            ProviderKind.OLLAMA -> {
                if (authMode == AuthMode.SUBSCRIPTION) {
                    val m = if (requestedModel.isNotBlank() && !requestedModel.startsWith("gpt-4") && !requestedModel.startsWith("claude") && !requestedModel.startsWith("gemini")) {
                        requestedModel
                    } else {
                        "gpt-oss:120b"
                    }
                    ResolvedEndpoint(ProviderKind.OLLAMA, AuthMode.SUBSCRIPTION, m, ollamaCloudBaseUrl)
                } else {
                    val m = requestedModel.ifBlank { "llama3.2" }
                    ResolvedEndpoint(ProviderKind.OLLAMA, AuthMode.API_KEY, m, settings.ollamaBaseUrl.trimEnd('/'))
                }
            }
            ProviderKind.LOCAL, ProviderKind.AUTO ->
                ResolvedEndpoint(ProviderKind.LOCAL, AuthMode.API_KEY, "local-on-device", "local://phone")
        }
    }

    fun completeTurn(
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSchemaSpec>,
        ep: ResolvedEndpoint = resolveEndpoint()
    ): LlmTurnResponse {
        if (ep.kind == ProviderKind.LOCAL) {
            return runLocalTurn(history, tools)
        }

        return when (ep.kind) {
            ProviderKind.ANTHROPIC -> callAnthropic(ep, systemPrompt, history, tools)
            ProviderKind.OPENAI -> {
                if (ep.authMode == AuthMode.SUBSCRIPTION) {
                    callOpenAiChatGptSubscription(ep, systemPrompt, history, tools)
                } else {
                    val key = settings.openaiApiKey
                    if (key.isBlank()) {
                        throw IllegalStateException("Missing OpenAI API key. Add it in Settings or switch OpenAI to Subscription mode.")
                    }
                    callOpenAiCompatible(ep.kind, ep.model, ep.baseUrl, key, systemPrompt, history, tools)
                }
            }
            ProviderKind.GEMINI -> {
                if (ep.authMode == AuthMode.SUBSCRIPTION) {
                    callGoogleCodeAssist(ep, systemPrompt, history, tools)
                } else {
                    val key = settings.geminiApiKey
                    if (key.isBlank()) {
                        throw IllegalStateException("Missing Google Gemini API key. Add it in Settings or switch Gemini to Subscription mode.")
                    }
                    callOpenAiCompatible(ep.kind, ep.model, ep.baseUrl, key, systemPrompt, history, tools)
                }
            }
            ProviderKind.OLLAMA -> {
                if (ep.authMode == AuthMode.SUBSCRIPTION) {
                    val key = settings.ollamaCloudApiKey
                    if (key.isBlank()) {
                        throw IllegalStateException("Missing Ollama Cloud subscription token. Add it in Settings → Ollama → Subscription.")
                    }
                    callOpenAiCompatible(ep.kind, ep.model, ep.baseUrl, key, systemPrompt, history, tools, providerTag = "ollama-cloud")
                } else {
                    callOpenAiCompatible(ep.kind, ep.model, ep.baseUrl, "ollama", systemPrompt, history, tools)
                }
            }
            ProviderKind.OPENROUTER -> {
                val key = settings.openrouterApiKey
                if (key.isBlank()) {
                    throw IllegalStateException("Missing OpenRouter API key. Tap 'Connect OpenRouter Account' or paste a key in Settings.")
                }
                callOpenAiCompatible(ep.kind, ep.model, ep.baseUrl, key, systemPrompt, history, tools)
            }
            ProviderKind.LOCAL, ProviderKind.AUTO -> runLocalTurn(history, tools)
        }
    }

    // =========================================================================
    // OpenAI ChatGPT Subscription Transport (Codex Responses SSE)
    // =========================================================================

    private fun callOpenAiChatGptSubscription(
        ep: ResolvedEndpoint,
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSchemaSpec>
    ): LlmTurnResponse {
        val cred = authManager.resolveValidOpenAiCredential()
        val payload = buildChatGptResponsesPayload(ep.model, systemPrompt, history, tools)
        val url = resolveCodexResponsesUrl(ep.baseUrl)
        val sessionId = history.firstOrNull()?.sessionId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cred.accessToken}")
            .header("chatgpt-account-id", cred.accountId)
            .header("OpenAI-Beta", "responses=experimental")
            .header("originator", "openclaw")
            .header("User-Agent", "openclaw (android)")
            .header("accept", "text/event-stream")
            .header("content-type", "application/json")
            .header("session_id", sessionId)
            .header("x-client-request-id", sessionId)
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException(formatChatGptResponsesError(resp.code, raw))
            }
            return parseCodexSseResponse(raw, ep.model)
        }
    }

    // =========================================================================
    // Anthropic Messages API (Supports both API Key & Claude Pro/Max OAuth)
    // =========================================================================

    private fun callAnthropic(
        ep: ResolvedEndpoint,
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSchemaSpec>
    ): LlmTurnResponse {
        val useOAuth = ep.authMode == AuthMode.SUBSCRIPTION ||
            SecureSettingsStore.isLikelyAnthropicOAuthToken(settings.anthropicApiKey)

        val token = if (useOAuth) {
            authManager.resolveValidAnthropicSubscriptionToken()
        } else {
            settings.anthropicApiKey.also {
                if (it.isBlank()) {
                    throw IllegalStateException("Missing Anthropic API key. Add it in Settings or switch Anthropic to Subscription mode.")
                }
            }
        }

        // Map wire tool names back to canonical MyClaw tool names when OAuth prefixes them with `mcp__`.
        val wireToOriginalTool = mutableMapOf<String, String>()
        val originalToWireTool = mutableMapOf<String, String>()
        val sortedTools = tools.sortedBy { it.name }
        for (t in sortedTools) {
            val wireName = if (useOAuth) toAnthropicOAuthToolName(t.name) else t.name
            wireToOriginalTool[wireName] = t.name
            originalToWireTool[t.name] = wireName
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
                            val origName = tc.getString("name")
                            val wireName = originalToWireTool[origName] ?: if (useOAuth) toAnthropicOAuthToolName(origName) else origName
                            val inputObj = runCatching { JSONObject(tc.optString("argumentsJson", "{}")) }
                                .getOrDefault(JSONObject())
                            blocks.put(
                                JSONObject()
                                    .put("type", "tool_use")
                                    .put("id", tc.getString("id"))
                                    .put("name", wireName)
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

        val toolsArr = JSONArray()
        sortedTools.forEachIndexed { idx, t ->
            val wireName = originalToWireTool[t.name] ?: t.name
            val obj = JSONObject()
                .put("name", wireName)
                .put("description", t.description)
                .put("input_schema", t.parametersJson)
            if (idx == sortedTools.lastIndex) {
                obj.put("cache_control", JSONObject().put("type", "ephemeral"))
            }
            toolsArr.put(obj)
        }

        val systemArr = JSONArray()
        if (useOAuth) {
            // Claude subscription OAuth tokens require the Claude Code identity prefix block.
            systemArr.put(
                JSONObject()
                    .put("type", "text")
                    .put("text", CLAUDE_CODE_SYSTEM_PREFIX)
            )
        }
        systemArr.put(
            JSONObject()
                .put("type", "text")
                .put("text", systemPrompt)
                .put("cache_control", JSONObject().put("type", "ephemeral"))
        )

        val payload = JSONObject()
            .put("model", ep.model)
            .put("max_tokens", 4096)
            .put("temperature", 0.2)
            .put("system", systemArr)
            .put("messages", messagesArr)
            .apply { if (toolsArr.length() > 0) put("tools", toolsArr) }

        val reqBuilder = Request.Builder()
            .url("${ep.baseUrl.trimEnd('/')}/messages")
            .header("anthropic-version", "2023-06-01")
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMedia))

        if (useOAuth) {
            reqBuilder
                .header("Authorization", "Bearer $token")
                .header("anthropic-beta", ANTHROPIC_OAUTH_BETAS)
                .header("User-Agent", "claude-code/$CLAUDE_CODE_VERSION (external, cli)")
                .header("x-app", "cli")
                .header("anthropic-dangerous-direct-browser-access", "true")
        } else {
            reqBuilder
                .header("x-api-key", token)
                .header("anthropic-beta", ANTHROPIC_DEFAULT_BETAS)
        }

        http.newCall(reqBuilder.build()).execute().use { resp ->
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
                    "tool_use" -> {
                        val wireName = block.getString("name")
                        val canonicalName = wireToOriginalTool[wireName]
                            ?: if (useOAuth) wireName.removePrefix("mcp__") else wireName
                        toolCalls += ToolCallSpec(
                            id = block.getString("id"),
                            name = canonicalName,
                            argumentsJson = (block.optJSONObject("input") ?: JSONObject()).toString()
                        )
                    }
                }
            }
            val tag = if (useOAuth) "anthropic-sub" else "anthropic"
            return LlmTurnResponse(textBuilder.toString(), toolCalls, tag, ep.model)
        }
    }

    // =========================================================================
    // Google Gemini Subscription Transport (Cloud Code Assist v1internal)
    // =========================================================================

    private fun callGoogleCodeAssist(
        ep: ResolvedEndpoint,
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSchemaSpec>
    ): LlmTurnResponse {
        val cred = authManager.resolveValidGoogleCredential()
        val payload = buildGoogleCodeAssistPayload(
            model = ep.model,
            projectId = cred.projectId,
            systemPrompt = systemPrompt,
            history = history,
            tools = tools
        )
        val req = Request.Builder()
            .url("${ep.baseUrl.trimEnd('/')}/v1internal:generateContent")
            .header("Authorization", "Bearer ${cred.accessToken}")
            .header("Content-Type", "application/json")
            .header("User-Agent", "google-cloud-sdk vscode_cloudshelleditor/0.1")
            .header("X-Goog-Api-Client", "gl-node/22.0.0")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Google Gemini OAuth HTTP ${resp.code}: ${raw.take(300)}")
            }
            return parseGoogleCodeAssistResponse(raw, ep.model)
        }
    }

    // =========================================================================
    // OpenAI-Compatible Chat Completions (OpenAI API, Gemini API, OpenRouter, Ollama)
    // =========================================================================

    private fun callOpenAiCompatible(
        kind: ProviderKind,
        model: String,
        baseUrl: String,
        apiKey: String,
        systemPrompt: String,
        history: List<ChatMessage>,
        tools: List<ToolSchemaSpec>,
        providerTag: String = kind.id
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
            return LlmTurnResponse(content, toolCalls, providerTag, model)
        }
    }

    // =========================================================================
    // Offline Zero-Key On-Device Fallback
    // =========================================================================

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
            Connect a **Subscription** (**ChatGPT Plus/Pro**, **Claude Pro/Max**, **Google Gemini OAuth**, **Ollama Cloud**) or an **API Key** in **Settings** anytime!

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

    companion object {
        const val CLAUDE_CODE_SYSTEM_PREFIX = "You are Claude Code, Anthropic's official CLI for Claude."
        const val CLAUDE_CODE_VERSION = "2.1.74"
        const val ANTHROPIC_DEFAULT_BETAS = "fine-grained-tool-streaming-2025-05-14,interleaved-thinking-2025-05-14"
        const val ANTHROPIC_OAUTH_BETAS = "claude-code-20250219,oauth-2025-04-20,$ANTHROPIC_DEFAULT_BETAS"

        fun toAnthropicOAuthToolName(name: String): String = when {
            name.startsWith("mcp__") -> name
            name.startsWith("mcp_") -> "mcp__" + name.removePrefix("mcp_")
            else -> "mcp__$name"
        }

        fun isLikelyChatGptSubscriptionModel(model: String): Boolean {
            val m = model.trim().lowercase()
            return m.startsWith("gpt-5") || m.contains("codex")
        }

        fun resolveCodexResponsesUrl(baseUrl: String): String {
            val normalized = baseUrl.trimEnd('/')
            return when {
                normalized.endsWith("/codex/responses") -> normalized
                normalized.endsWith("/codex") -> "$normalized/responses"
                else -> "$normalized/codex/responses"
            }
        }

        fun buildChatGptResponsesPayload(
            model: String,
            systemPrompt: String,
            history: List<ChatMessage>,
            tools: List<ToolSchemaSpec>
        ): JSONObject {
            val inputArr = JSONArray()
            for (m in history) {
                when (m.role) {
                    "user" -> inputArr.put(
                        JSONObject()
                            .put("type", "message")
                            .put("role", "user")
                            .put(
                                "content",
                                JSONArray().put(
                                    JSONObject()
                                        .put("type", "input_text")
                                        .put("text", m.content.ifBlank { " " })
                                )
                            )
                    )
                    "assistant" -> {
                        if (m.content.isNotBlank()) {
                            inputArr.put(
                                JSONObject()
                                    .put("type", "message")
                                    .put("role", "assistant")
                                    .put("status", "completed")
                                    .put(
                                        "content",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("type", "output_text")
                                                .put("text", m.content)
                                                .put("annotations", JSONArray())
                                        )
                                    )
                            )
                        }
                        if (!m.toolCallsJson.isNullOrBlank()) {
                            val rawCalls = JSONArray(m.toolCallsJson)
                            for (i in 0 until rawCalls.length()) {
                                val tc = rawCalls.getJSONObject(i)
                                inputArr.put(
                                    JSONObject()
                                        .put("type", "function_call")
                                        .put("call_id", tc.getString("id").substringBefore('|'))
                                        .put("name", tc.getString("name"))
                                        .put("arguments", tc.optString("argumentsJson", "{}"))
                                )
                            }
                        }
                    }
                    "tool" -> inputArr.put(
                        JSONObject()
                            .put("type", "function_call_output")
                            .put("call_id", (m.toolCallId ?: "").substringBefore('|'))
                            .put("output", m.content.ifBlank { "(no output)" })
                    )
                }
            }

            val sortedTools = tools.sortedBy { it.name }
            val toolsArr = JSONArray()
            for (t in sortedTools) {
                toolsArr.put(
                    JSONObject()
                        .put("type", "function")
                        .put("name", t.name)
                        .put("description", t.description)
                        .put("parameters", t.parametersJson)
                        .put("strict", false)
                )
            }

            return JSONObject()
                .put("model", model)
                .put("store", false)
                .put("stream", true)
                .put("instructions", systemPrompt.ifBlank { "You are a helpful assistant." })
                .put("input", inputArr)
                .apply {
                    if (toolsArr.length() > 0) {
                        put("tools", toolsArr)
                        put("tool_choice", "auto")
                        put("parallel_tool_calls", true)
                    }
                }
        }

        fun parseCodexSseResponse(sseBody: String, model: String): LlmTurnResponse {
            val textDelta = StringBuilder()
            val completedTexts = mutableListOf<String>()
            val completedTools = mutableListOf<ToolCallSpec>()
            val seenCallIds = mutableSetOf<String>()

            val reader = BufferedReader(StringReader(sseBody))
            val dataLines = mutableListOf<String>()

            fun flushEvent() {
                if (dataLines.isEmpty()) return
                val joined = dataLines.joinToString("\n").trim()
                dataLines.clear()
                if (joined.isEmpty() || joined == "[DONE]") return

                val ev = runCatching { JSONObject(joined) }.getOrNull() ?: return
                when (ev.optString("type")) {
                    "error" -> {
                        val msg = ev.optString("message")
                            .ifBlank { ev.optJSONObject("error")?.optString("message").orEmpty() }
                            .ifBlank { joined.take(200) }
                        throw IllegalStateException("ChatGPT Codex error: $msg")
                    }
                    "response.failed" -> {
                        val err = ev.optJSONObject("response")?.optJSONObject("error")
                        val msg = err?.optString("message").orEmpty().ifBlank { "ChatGPT Codex response failed" }
                        throw IllegalStateException(msg)
                    }
                    "response.output_text.delta" -> {
                        textDelta.append(ev.optString("delta", ""))
                    }
                    "response.output_item.done" -> {
                        val item = ev.optJSONObject("item") ?: return
                        when (item.optString("type")) {
                            "message" -> {
                                val parts = item.optJSONArray("content")
                                if (parts != null) {
                                    val sb = StringBuilder()
                                    for (i in 0 until parts.length()) {
                                        val p = parts.getJSONObject(i)
                                        val pType = p.optString("type")
                                        if (pType == "output_text" || pType == "text") {
                                            sb.append(p.optString("text"))
                                        }
                                    }
                                    if (sb.isNotEmpty()) completedTexts += sb.toString()
                                }
                            }
                            "function_call" -> {
                                val callId = item.optString("call_id").ifBlank { item.optString("id") }
                                    .ifBlank { "call_${UUID.randomUUID().toString().take(8)}" }
                                val name = item.optString("name", "").trim()
                                val args = item.optString("arguments", "{}").ifBlank { "{}" }
                                if (name.isNotEmpty() && seenCallIds.add(callId)) {
                                    completedTools += ToolCallSpec(callId, name, args)
                                }
                            }
                        }
                    }
                    "response.completed", "response.done" -> {
                        val outputArr = ev.optJSONObject("response")?.optJSONArray("output") ?: return
                        for (i in 0 until outputArr.length()) {
                            val item = outputArr.optJSONObject(i) ?: continue
                            when (item.optString("type")) {
                                "message" -> if (completedTexts.isEmpty() && textDelta.isEmpty()) {
                                    val parts = item.optJSONArray("content")
                                    if (parts != null) {
                                        val sb = StringBuilder()
                                        for (j in 0 until parts.length()) {
                                            val p = parts.getJSONObject(j)
                                            if (p.optString("type") in setOf("output_text", "text")) {
                                                sb.append(p.optString("text"))
                                            }
                                        }
                                        if (sb.isNotEmpty()) completedTexts += sb.toString()
                                    }
                                }
                                "function_call" -> {
                                    val callId = item.optString("call_id").ifBlank { item.optString("id") }
                                        .ifBlank { "call_${UUID.randomUUID().toString().take(8)}" }
                                    val name = item.optString("name", "").trim()
                                    val args = item.optString("arguments", "{}").ifBlank { "{}" }
                                    if (name.isNotEmpty() && seenCallIds.add(callId)) {
                                        completedTools += ToolCallSpec(callId, name, args)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            reader.useLines { lines ->
                for (line in lines) {
                    if (line.isBlank()) {
                        flushEvent()
                    } else if (line.startsWith("data:")) {
                        dataLines += line.removePrefix("data:").trim()
                    }
                }
            }
            flushEvent()

            val finalText = if (completedTexts.isNotEmpty()) {
                completedTexts.joinToString("\n\n")
            } else {
                textDelta.toString()
            }
            return LlmTurnResponse(finalText, completedTools, "openai-sub", model)
        }

        private fun formatChatGptResponsesError(httpCode: Int, raw: String): String {
            return runCatching {
                val err = JSONObject(raw).optJSONObject("error")
                val msg = err?.optString("message").orEmpty()
                val plan = err?.optString("plan_type").orEmpty()
                if (httpCode == 429 && plan.isNotBlank()) {
                    "ChatGPT Subscription ($plan) usage limit reached. $msg".trim()
                } else if (msg.isNotBlank()) {
                    "ChatGPT Subscription HTTP $httpCode: $msg"
                } else {
                    "ChatGPT Subscription HTTP $httpCode: ${raw.take(240)}"
                }
            }.getOrElse { "ChatGPT Subscription HTTP $httpCode: ${raw.take(240)}" }
        }

        fun buildGoogleCodeAssistPayload(
            model: String,
            projectId: String,
            systemPrompt: String,
            history: List<ChatMessage>,
            tools: List<ToolSchemaSpec>
        ): JSONObject {
            val contents = JSONArray()
            for (m in history) {
                when (m.role) {
                    "user" -> contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", m.content.ifBlank { " " })))
                    )
                    "assistant" -> {
                        val parts = JSONArray()
                        if (m.content.isNotBlank()) {
                            parts.put(JSONObject().put("text", m.content))
                        }
                        if (!m.toolCallsJson.isNullOrBlank()) {
                            val rawCalls = JSONArray(m.toolCallsJson)
                            for (i in 0 until rawCalls.length()) {
                                val tc = rawCalls.getJSONObject(i)
                                val argsObj = runCatching { JSONObject(tc.optString("argumentsJson", "{}")) }
                                    .getOrDefault(JSONObject())
                                parts.put(
                                    JSONObject().put(
                                        "functionCall",
                                        JSONObject()
                                            .put("name", tc.getString("name"))
                                            .put("args", argsObj)
                                    )
                                )
                            }
                        }
                        if (parts.length() > 0) {
                            contents.put(JSONObject().put("role", "model").put("parts", parts))
                        }
                    }
                    "tool" -> {
                        val fnResp = JSONObject().put(
                            "functionResponse",
                            JSONObject()
                                .put("name", m.toolName ?: "tool")
                                .put("response", JSONObject().put("output", m.content))
                        )
                        val prev = if (contents.length() > 0) contents.getJSONObject(contents.length() - 1) else null
                        if (prev != null && prev.optString("role") == "user" && prev.optJSONArray("parts")?.optJSONObject(0)?.has("functionResponse") == true) {
                            prev.getJSONArray("parts").put(fnResp)
                        } else {
                            contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(fnResp)))
                        }
                    }
                }
            }
            if (contents.length() == 0) {
                contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", " "))))
            }

            val innerReq = JSONObject()
                .put("contents", contents)
                .put("generationConfig", JSONObject().put("temperature", 0.2))

            if (systemPrompt.isNotBlank()) {
                innerReq.put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                )
            }

            val sortedTools = tools.sortedBy { it.name }
            if (sortedTools.isNotEmpty()) {
                val decls = JSONArray()
                for (t in sortedTools) {
                    decls.put(
                        JSONObject()
                            .put("name", t.name)
                            .put("description", t.description)
                            .put("parameters", t.parametersJson)
                    )
                }
                innerReq.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
            }

            return JSONObject()
                .put("model", model.removePrefix("google/"))
                .put("user_prompt_id", UUID.randomUUID().toString())
                .put("request", innerReq)
                .apply { if (projectId.isNotBlank()) put("project", projectId) }
        }

        fun parseGoogleCodeAssistResponse(rawJson: String, model: String): LlmTurnResponse {
            val root = JSONObject(rawJson)
            val inner = root.optJSONObject("response") ?: root
            val candidates = inner.optJSONArray("candidates")
            val parts = candidates?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            val textBuilder = StringBuilder()
            val toolCalls = mutableListOf<ToolCallSpec>()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    if (p.has("text") && !p.optBoolean("thought", false)) {
                        textBuilder.append(p.optString("text", ""))
                    }
                    val fnCall = p.optJSONObject("functionCall")
                    if (fnCall != null) {
                        val name = fnCall.optString("name", "").trim()
                        if (name.isNotEmpty()) {
                            val id = fnCall.optString("id", "").ifBlank { "gemini_call_${i}_${System.currentTimeMillis()}" }
                            val args = (fnCall.optJSONObject("args") ?: JSONObject()).toString()
                            toolCalls += ToolCallSpec(id, name, args)
                        }
                    }
                }
            }
            return LlmTurnResponse(textBuilder.toString(), toolCalls, "gemini-sub", model)
        }
    }
}
