package ai.myclaw.android.agent

import ai.myclaw.android.data.MyClawDatabase
import ai.myclaw.android.data.SecureSettingsStore
import ai.myclaw.android.model.ApprovalDecision
import ai.myclaw.android.model.PendingApproval
import ai.myclaw.android.skills.PhoneSkillManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

interface SubagentExecutor {
    suspend fun delegate(parentSessionId: String, tasks: List<Pair<String, String>>): String
}

interface CronWorkScheduler {
    fun syncAllJobs()
}

class PhoneToolRegistry(
    private val context: Context,
    private val db: MyClawDatabase,
    private val skills: PhoneSkillManager,
    private val settings: SecureSettingsStore,
    private val requestApproval: suspend (PendingApproval) -> ApprovalDecision,
    private val cronSchedulerProvider: () -> CronWorkScheduler?,
    private val subagentExecutorProvider: () -> SubagentExecutor?
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cachedMcpTools: List<ToolSchemaSpec> = emptyList()

    suspend fun refreshMcpToolsIfConfigured() = withContext(Dispatchers.IO) {
        val url = settings.mcpHttpUrl.trim()
        if (url.isBlank()) {
            cachedMcpTools = emptyList()
            return@withContext
        }
        runCatching {
            val payload = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "tools/list")
                .put("params", JSONObject())
            val req = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val body = JSONObject(resp.body?.string().orEmpty())
                val toolsArr = body.optJSONObject("result")?.optJSONArray("tools") ?: JSONArray()
                val list = mutableListOf<ToolSchemaSpec>()
                for (i in 0 until toolsArr.length()) {
                    val t = toolsArr.getJSONObject(i)
                    val rawName = t.getString("name")
                    list += ToolSchemaSpec(
                        name = "mcp__remote__${rawName.replace(Regex("[^a-zA-Z0-9_]"), "_")}",
                        description = "[MCP] ${t.optString("description", rawName)}",
                        parametersJson = t.optJSONObject("inputSchema")
                            ?: JSONObject().put("type", "object").put("properties", JSONObject())
                    )
                }
                cachedMcpTools = list.sortedBy { it.name }
            }
        }
    }

    /**
     * Deterministically sorted tool schemas so cloud prompt caches remain byte-stable.
     */
    fun getSchemas(isSubagent: Boolean = false): List<ToolSchemaSpec> {
        val list = mutableListOf(
            schema(
                "clipboard_write",
                "Copy text to the Android device clipboard (operator-approved).",
                JSONObject().put("text", JSONObject().put("type", "string")),
                listOf("text")
            ),
            schema(
                "cron_manage",
                "List, create, toggle, or delete WorkManager scheduled phone automations.",
                JSONObject()
                    .put("action", JSONObject().put("type", "string"))
                    .put("id", JSONObject().put("type", "string"))
                    .put("name", JSONObject().put("type", "string"))
                    .put("intervalMinutes", JSONObject().put("type", "number"))
                    .put("prompt", JSONObject().put("type", "string")),
                listOf("action")
            ),
            schema(
                "device_status",
                "Inspect phone battery level, charging state, network status, Android SDK, and timezone.",
                JSONObject(),
                emptyList()
            ),
            schema(
                "file_list",
                "List files inside the app's sandboxed workspace directory.",
                JSONObject().put("path", JSONObject().put("type", "string")),
                emptyList()
            ),
            schema(
                "file_read",
                "Read UTF-8 text from a file inside the phone workspace.",
                JSONObject().put("path", JSONObject().put("type", "string")),
                listOf("path")
            ),
            schema(
                "file_write",
                "Write UTF-8 text to a file in the phone workspace (operator-approved).",
                JSONObject()
                    .put("path", JSONObject().put("type", "string"))
                    .put("content", JSONObject().put("type", "string")),
                listOf("path", "content")
            ),
            schema(
                "memory_recall",
                "Search curated on-device SQLite FTS4 memories.",
                JSONObject().put("query", JSONObject().put("type", "string")),
                emptyList()
            ),
            schema(
                "memory_store",
                "Save a durable preference, note, or project fact to on-device SQLite FTS4 memory.",
                JSONObject()
                    .put("category", JSONObject().put("type", "string"))
                    .put("content", JSONObject().put("type", "string"))
                    .put("importance", JSONObject().put("type", "number")),
                listOf("category", "content")
            ),
            schema(
                "session_search",
                "Full-text search (FTS4) across past conversation transcripts on this phone.",
                JSONObject().put("query", JSONObject().put("type", "string")),
                listOf("query")
            ),
            schema(
                "skill_manage",
                "List, read, create, or patch reusable SKILL.md playbooks on this phone.",
                JSONObject()
                    .put("action", JSONObject().put("type", "string"))
                    .put("name", JSONObject().put("type", "string"))
                    .put("description", JSONObject().put("type", "string"))
                    .put("body", JSONObject().put("type", "string"))
                    .put("appendNotes", JSONObject().put("type", "string")),
                listOf("action")
            ),
            schema(
                "web_fetch",
                "Fetch a public HTTP/HTTPS URL (SSRF-guarded) and extract readable text.",
                JSONObject().put("url", JSONObject().put("type", "string")),
                listOf("url")
            ),
            schema(
                "web_search",
                "Search the web via Brave Search API or DuckDuckGo fallback.",
                JSONObject().put("query", JSONObject().put("type", "string")),
                listOf("query")
            )
        )

        if (!isSubagent) {
            list += schema(
                "delegate_subagent",
                "Spawn one or more isolated coroutine subagents in parallel.",
                JSONObject().put("tasks", JSONObject().put("type", "array")),
                listOf("tasks")
            )
        }

        list += cachedMcpTools
        return list.sortedBy { it.name }
    }

    suspend fun executeTool(name: String, args: JSONObject, sessionId: String, isSubagent: Boolean): String =
        withContext(Dispatchers.IO) {
            if (name.startsWith("mcp__remote__")) {
                return@withContext callRemoteMcp(name.removePrefix("mcp__remote__"), args)
            }

            when (name) {
                "device_status" -> readDeviceStatus()

                "memory_store" -> {
                    val rec = db.storeMemory(
                        category = args.optString("category", "note"),
                        content = args.optString("content", ""),
                        importance = args.optInt("importance", 4)
                    )
                    "Stored memory ${rec.id} [${rec.category}] (★${rec.importance}): ${rec.content}"
                }

                "memory_recall" -> {
                    val items = db.searchMemories(args.optString("query", "").ifBlank { null }, 12)
                    if (items.isEmpty()) "No matching memories found."
                    else items.joinToString("\n") { "• [${it.category} ★${it.importance}] ${it.content}" }
                }

                "session_search" -> {
                    val hits = db.searchSessionsFts(args.optString("query", ""), 10)
                    if (hits.isEmpty()) "No past conversation matches."
                    else hits.joinToString("\n") { "• [${it.sessionTitle}] (${it.role}): ${it.snippet}" }
                }

                "skill_manage" -> {
                    when (args.optString("action", "list")) {
                        "list" -> skills.listSkills().joinToString("\n") {
                            "• ${it.name} (v${it.version}, ${it.origin}): ${it.description}"
                        }
                        "read" -> {
                            val s = skills.readSkill(args.optString("name", ""))
                            s?.let { "# ${it.name} (v${it.version})\n${it.description}\n\n${it.body}" }
                                ?: "Skill not found."
                        }
                        "create" -> {
                            val s = skills.createOrUpdateSkill(
                                rawName = args.optString("name", "custom-skill"),
                                description = args.optString("description", "Learned phone skill"),
                                body = args.optString("body", ""),
                                origin = "self-learned"
                            )
                            "Saved skill '${s.name}' (v${s.version})."
                        }
                        "patch" -> {
                            val s = skills.patchSkill(
                                rawName = args.optString("name", ""),
                                appendNotes = args.optString("appendNotes", "")
                            )
                            "Patched skill '${s.name}' -> v${s.version}."
                        }
                        else -> "Unknown skill_manage action."
                    }
                }

                "file_list" -> {
                    val dir = resolveSafeWorkspaceFile(skills.workspaceDir, args.optString("path", "."))
                    if (!dir.exists()) "(path does not exist)"
                    else dir.listFiles()?.sortedBy { it.name }
                        ?.joinToString("\n") { if (it.isDirectory) "${it.name}/" else "${it.name} (${it.length()} B)" }
                        ?.ifBlank { "(empty)" } ?: "(empty)"
                }

                "file_read" -> {
                    val f = resolveSafeWorkspaceFile(skills.workspaceDir, args.optString("path", ""))
                    if (!f.exists() || f.isDirectory) "File not found: ${args.optString("path")}"
                    else f.readText().take(24_000)
                }

                "file_write" -> {
                    val rel = args.optString("path", "")
                    val content = args.optString("content", "")
                    val approved = ensureApproved(
                        ruleKey = "tool:file_write",
                        toolOrCommand = "file_write($rel)",
                        summary = "Write ${content.length} chars to workspace/$rel"
                    )
                    if (!approved) return@withContext "Blocked: operator denied file_write($rel)."
                    val f = resolveSafeWorkspaceFile(skills.workspaceDir, rel)
                    f.parentFile?.mkdirs()
                    f.writeText(content)
                    "Wrote ${content.length} chars to workspace/$rel"
                }

                "clipboard_write" -> {
                    val text = args.optString("text", "")
                    val approved = ensureApproved(
                        ruleKey = "tool:clipboard_write",
                        toolOrCommand = "clipboard_write",
                        summary = "Copy ${text.length} chars to device clipboard"
                    )
                    if (!approved) return@withContext "Blocked: operator denied clipboard_write."
                    withContext(Dispatchers.Main) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("MyClaw", text))
                    }
                    "Copied ${text.length} chars to phone clipboard."
                }

                "web_fetch" -> {
                    val url = args.optString("url", "").trim()
                    assertSafePublicUrl(url)
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "MyClaw-Android/0.1")
                        .build()
                    http.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        val cleaned = raw
                            .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                            .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                            .replace(Regex("<[^>]+>"), " ")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        "HTTP ${resp.code}:\n${cleaned.take(6000)}"
                    }
                }

                "web_search" -> {
                    val q = args.optString("query", "").trim()
                    val braveKey = settings.braveApiKey
                    if (braveKey.isNotBlank()) {
                        val req = Request.Builder()
                            .url("https://api.search.brave.com/res/v1/web/search?q=${java.net.URLEncoder.encode(q, "UTF-8")}&count=5")
                            .header("X-Subscription-Token", braveKey)
                            .header("Accept", "application/json")
                            .build()
                        http.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val resArr = JSONObject(resp.body?.string().orEmpty())
                                    .optJSONObject("web")?.optJSONArray("results") ?: JSONArray()
                                val lines = (0 until resArr.length()).map { idx ->
                                    val r = resArr.getJSONObject(idx)
                                    "${idx + 1}. ${r.optString("title")} — ${r.optString("url")}\n   ${r.optString("description")}"
                                }
                                if (lines.isNotEmpty()) return@withContext lines.joinToString("\n")
                            }
                        }
                    }
                    val ddg = "https://html.duckduckgo.com/html/?q=${java.net.URLEncoder.encode(q, "UTF-8")}"
                    val req = Request.Builder().url(ddg).header("User-Agent", "Mozilla/5.0 MyClaw/0.1").build()
                    http.newCall(req).execute().use { resp ->
                        val html = resp.body?.string().orEmpty()
                        val regex = Regex("class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>")
                        val matches = regex.findAll(html).take(5).toList()
                        if (matches.isEmpty()) "No search results parsed for '$q'."
                        else matches.mapIndexed { idx, m ->
                            val title = m.groupValues[2].replace(Regex("<[^>]+>"), "").trim()
                            "${idx + 1}. $title — ${m.groupValues[1]}"
                        }.joinToString("\n")
                    }
                }

                "cron_manage" -> {
                    when (args.optString("action", "list")) {
                        "list" -> {
                            val jobs = db.listCronJobs()
                            if (jobs.isEmpty()) "No scheduled WorkManager automations."
                            else jobs.joinToString("\n") {
                                "• [${it.id}] ${it.name} (every ${it.intervalMinutes}m, ${if (it.enabled) "enabled" else "paused"})"
                            }
                        }
                        "create" -> {
                            val job = db.createCronJob(
                                name = args.optString("name", "Phone Routine"),
                                intervalMinutes = args.optLong("intervalMinutes", 60L),
                                prompt = args.optString("prompt", "!device")
                            )
                            cronSchedulerProvider()?.syncAllJobs()
                            "Created background WorkManager job ${job.id} (${job.name}, every ${job.intervalMinutes}m)."
                        }
                        "delete" -> {
                            val id = args.optString("id", "")
                            db.deleteCronJob(id)
                            cronSchedulerProvider()?.syncAllJobs()
                            "Deleted job $id."
                        }
                        else -> "Unsupported cron_manage action."
                    }
                }

                "delegate_subagent" -> {
                    if (isSubagent) return@withContext "Nested subagent delegation is disabled."
                    val arr = args.optJSONArray("tasks") ?: JSONArray()
                    val pairs = (0 until arr.length()).map { idx ->
                        val o = arr.getJSONObject(idx)
                        o.optString("role", "Subagent") to o.optString("task", "")
                    }
                    subagentExecutorProvider()?.delegate(sessionId, pairs) ?: "Subagent executor unavailable."
                }

                else -> "Unknown tool: $name"
            }
        }

    private suspend fun ensureApproved(ruleKey: String, toolOrCommand: String, summary: String): Boolean {
        if (db.hasApprovalRule(ruleKey)) return true
        val req = PendingApproval(
            id = "apr_${UUID.randomUUID().toString().take(6)}",
            source = "on-device",
            toolOrCommand = toolOrCommand,
            summary = summary,
            ruleKey = ruleKey
        )
        val decision = requestApproval(req)
        if (decision == ApprovalDecision.ALLOW_ALWAYS) {
            db.addApprovalRule(ruleKey)
        }
        return decision != ApprovalDecision.DENY
    }

    private fun readDeviceStatus(): String {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val netLabel = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            else -> "connected"
        }

        return """
            Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})
            Battery: ${if (pct >= 0) "$pct%" else "unknown"} (${if (charging) "charging" else "unplugged"})
            Network: $netLabel
            Timezone: ${TimeZone.getDefault().id}
            Workspace files: ${skills.workspaceDir.listFiles()?.size ?: 0}
        """.trimIndent()
    }

    private fun callRemoteMcp(remoteToolName: String, args: JSONObject): String {
        val url = settings.mcpHttpUrl.trim()
        if (url.isBlank()) return "No MCP HTTP URL configured."
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 2)
            .put("method", "tools/call")
            .put("params", JSONObject().put("name", remoteToolName).put("arguments", args))
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val body = JSONObject(resp.body?.string().orEmpty())
            val content = body.optJSONObject("result")?.optJSONArray("content") ?: JSONArray()
            return (0 until content.length())
                .joinToString("\n") { content.getJSONObject(it).optString("text") }
                .ifBlank { body.toString() }
        }
    }

    private fun schema(
        name: String,
        description: String,
        props: JSONObject,
        required: List<String>
    ): ToolSchemaSpec {
        val reqArr = JSONArray().apply { required.forEach { put(it) } }
        val params = JSONObject()
            .put("type", "object")
            .put("properties", props)
            .apply { if (required.isNotEmpty()) put("required", reqArr) }
        return ToolSchemaSpec(name, description, params)
    }

    companion object {
        fun resolveSafeWorkspaceFile(rootDir: File, requested: String): File {
            val rootCanonical = rootDir.canonicalFile
            val target = File(rootCanonical, requested.ifBlank { "." }).canonicalFile
            require(target.path == rootCanonical.path || target.path.startsWith(rootCanonical.path + File.separator)) {
                "Path '$requested' escapes phone workspace boundary."
            }
            return target
        }

        fun assertSafePublicUrl(rawUrl: String) {
            val uri = URI(rawUrl)
            val scheme = uri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") { "Unsupported URL scheme: $scheme" }
            val host = uri.host?.lowercase() ?: throw IllegalArgumentException("Missing URL host")
            val blocked = host == "localhost" ||
                host == "127.0.0.1" ||
                host == "::1" ||
                host == "0.0.0.0" ||
                host.startsWith("10.") ||
                host.startsWith("192.168.") ||
                host.startsWith("169.254.") ||
                Regex("^172\\.(1[6-9]|2\\d|3[0-1])\\..*").matches(host)
            require(!blocked) { "Blocked private/loopback URL host '$host' (SSRF guard)." }
        }
    }
}
