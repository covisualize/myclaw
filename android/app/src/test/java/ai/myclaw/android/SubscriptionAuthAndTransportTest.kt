package ai.myclaw.android

import ai.myclaw.android.agent.LlmProviderClient
import ai.myclaw.android.agent.ToolSchemaSpec
import ai.myclaw.android.auth.SubscriptionAuthManager
import ai.myclaw.android.data.SecureSettingsStore
import ai.myclaw.android.model.AuthMode
import ai.myclaw.android.model.ChatMessage
import ai.myclaw.android.model.ProviderKind
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SubscriptionAuthAndTransportTest {

    private fun buildTestJwt(accountId: String, email: String): String {
        val header = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val payload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(
                JSONObject()
                    .put("https://api.openai.com/auth", JSONObject().put("chatgpt_account_id", accountId))
                    .put("https://api.openai.com/profile", JSONObject().put("email", email))
                    .put("exp", (System.currentTimeMillis() / 1000L) + 3600L)
                    .toString()
                    .toByteArray(StandardCharsets.UTF_8)
            )
        return "$header.$payload.sig"
    }

    private fun buildMockHttp(
        handler: (Request, String) -> Pair<Int, String>
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            val bodyStr = req.body?.let { rb ->
                val buf = Buffer()
                rb.writeTo(buf)
                buf.readUtf8()
            }.orEmpty()
            val (code, respBody) = handler(req, bodyStr)
            val contentType = if (respBody.startsWith("data:")) "text/event-stream" else "application/json"
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code in 200..299) "OK" else "ERR")
                .body(respBody.toResponseBody(contentType.toMediaType()))
                .build()
        }
        .build()

    @Test
    fun openAiChatGptSubscriptionDeviceCodeAndCodexSseInferenceWorkEndToEnd() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = SecureSettingsStore(ctx)
        val jwt = buildTestJwt("acct_chatgpt_plus_99", "alice@example.com")
        val pollCount = AtomicInteger(0)
        var capturedAuthHeader = ""
        var capturedAccountIdHeader = ""
        var capturedBetaHeader = ""
        var capturedBody = ""

        val mockHttp = buildMockHttp { req, body ->
            when (req.url.encodedPath) {
                "/api/accounts/deviceauth/usercode" -> 200 to JSONObject()
                    .put("device_auth_id", "dev_123")
                    .put("user_code", "ABCD-EFGH")
                    .put("interval", "3")
                    .toString()
                "/api/accounts/deviceauth/token" -> {
                    if (pollCount.incrementAndGet() == 1) {
                        403 to """{"error":"authorization_pending"}"""
                    } else {
                        200 to JSONObject()
                            .put("authorization_code", "auth_code_xyz")
                            .put("code_verifier", "verifier_xyz")
                            .toString()
                    }
                }
                "/oauth/token" -> 200 to JSONObject()
                    .put("access_token", jwt)
                    .put("refresh_token", "rt_openai_1")
                    .put("expires_in", 3600)
                    .toString()
                "/backend-api/codex/responses" -> {
                    capturedAuthHeader = req.header("Authorization").orEmpty()
                    capturedAccountIdHeader = req.header("chatgpt-account-id").orEmpty()
                    capturedBetaHeader = req.header("OpenAI-Beta").orEmpty()
                    capturedBody = body
                    val sse = buildString {
                        append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"Hello from \"}\n\n")
                        append("data: {\"type\":\"response.output_text.delta\",\"delta\":\"ChatGPT Plus!\"}\n\n")
                        append("data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"function_call\",\"call_id\":\"call_dev_1\",\"name\":\"device_status\",\"arguments\":\"{}\"}}\n\n")
                        append("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}\n\n")
                    }
                    200 to sse
                }
                else -> 404 to "{}"
            }
        }

        val auth = SubscriptionAuthManager(settings, http = mockHttp)
        val prompt = auth.startOpenAiDeviceCode()
        assertEquals("ABCD-EFGH", prompt.userCode)
        assertNull(auth.pollOpenAiDeviceCodeOnce(prompt)) // 403 -> still waiting

        val cred = auth.pollOpenAiDeviceCodeOnce(prompt)
        assertNotNull(cred)
        assertEquals("acct_chatgpt_plus_99", cred!!.accountId)
        assertEquals("alice@example.com", cred.email)
        assertEquals(AuthMode.SUBSCRIPTION, settings.getAuthMode(ProviderKind.OPENAI))

        settings.providerKind = ProviderKind.OPENAI
        settings.modelName = "gpt-5.4"
        val client = LlmProviderClient(settings, auth, http = mockHttp)
        assertEquals("openai·sub:gpt-5.4", client.resolveActiveLabel())

        val resp = client.completeTurn(
            systemPrompt = "You are MyClaw.",
            history = listOf(ChatMessage("m1", "s1", 1, "user", "Check device")),
            tools = listOf(ToolSchemaSpec("device_status", "Read phone status", JSONObject().put("type", "object")))
        )

        assertEquals("Bearer $jwt", capturedAuthHeader)
        assertEquals("acct_chatgpt_plus_99", capturedAccountIdHeader)
        assertEquals("responses=experimental", capturedBetaHeader)
        val sent = JSONObject(capturedBody)
        assertEquals(false, sent.getBoolean("store"))
        assertEquals(true, sent.getBoolean("stream"))
        assertEquals("Hello from ChatGPT Plus!", resp.content)
        assertEquals(1, resp.toolCalls.size)
        assertEquals("device_status", resp.toolCalls.first().name)
        assertEquals("openai-sub", resp.providerUsed)
    }

    @Test
    fun anthropicSubscriptionUsesBearerOAuthHeadersClaudeCodePrefixAndToolNameRoundTrip() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = SecureSettingsStore(ctx)
        var capturedReq: Request? = null
        var capturedPayload = JSONObject()

        val mockHttp = buildMockHttp { req, body ->
            when (req.url.encodedPath) {
                "/v1/oauth/token" -> 200 to JSONObject()
                    .put("access_token", "sk-ant-oat01-oauth-token")
                    .put("refresh_token", "rt_ant_1")
                    .put("expires_in", 3600)
                    .toString()
                "/api/oauth/profile" -> 200 to JSONObject()
                    .put("account", JSONObject().put("email", "claude-max@example.com"))
                    .toString()
                "/v1/messages" -> {
                    capturedReq = req
                    capturedPayload = JSONObject(body)
                    200 to JSONObject()
                        .put(
                            "content",
                            JSONArray()
                                .put(JSONObject().put("type", "text").put("text", "Checking battery."))
                                .put(
                                    JSONObject()
                                        .put("type", "tool_use")
                                        .put("id", "tu_1")
                                        .put("name", "mcp__device_status")
                                        .put("input", JSONObject())
                                )
                        )
                        .toString()
                }
                else -> 404 to "{}"
            }
        }

        val auth = SubscriptionAuthManager(settings = settings, http = mockHttp)
        val pkce = auth.startAnthropicPkce()
        val cred = auth.completeAnthropicPkce("code_abc#${pkce.state}", pkce)
        assertEquals("sk-ant-oat01-oauth-token", cred.accessToken)
        assertEquals("claude-max@example.com", cred.email)

        settings.providerKind = ProviderKind.ANTHROPIC
        settings.modelName = "claude-sonnet-4-6"
        val client = LlmProviderClient(settings, auth, http = mockHttp)
        val resp = client.completeTurn(
            systemPrompt = "You are a phone agent.",
            history = listOf(ChatMessage("m1", "s1", 1, "user", "Battery?")),
            tools = listOf(ToolSchemaSpec("device_status", "Battery info", JSONObject().put("type", "object")))
        )

        val req = requireNotNull(capturedReq)
        assertEquals("Bearer sk-ant-oat01-oauth-token", req.header("Authorization"))
        assertNull(req.header("x-api-key"))
        assertTrue(req.header("anthropic-beta").orEmpty().contains("oauth-2025-04-20"))
        assertEquals("cli", req.header("x-app"))

        val systemArr = capturedPayload.getJSONArray("system")
        assertEquals(LlmProviderClient.CLAUDE_CODE_SYSTEM_PREFIX, systemArr.getJSONObject(0).getString("text"))
        val sentTools = capturedPayload.getJSONArray("tools")
        assertEquals("mcp__device_status", sentTools.getJSONObject(0).getString("name"))

        assertEquals("Checking battery.", resp.content)
        assertEquals(1, resp.toolCalls.size)
        assertEquals("device_status", resp.toolCalls.first().name)
        assertEquals("anthropic-sub", resp.providerUsed)
    }

    @Test
    fun googleGeminiSubscriptionOAuthDiscoversProjectAndCallsCodeAssist() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = SecureSettingsStore(ctx)
        var capturedAuth = ""
        var capturedBody = JSONObject()

        val mockHttp = buildMockHttp { req, body ->
            when (req.url.encodedPath) {
                "/token" -> 200 to JSONObject()
                    .put("access_token", "ya29.test_google_token")
                    .put("refresh_token", "1//test_refresh")
                    .put("expires_in", 3600)
                    .toString()
                "/oauth2/v1/userinfo" -> 200 to JSONObject().put("email", "dev@gmail.com").toString()
                "/v1internal:loadCodeAssist" -> 200 to JSONObject()
                    .put("cloudaicompanionProject", "my-gemini-project-42")
                    .toString()
                "/v1internal:generateContent" -> {
                    capturedAuth = req.header("Authorization").orEmpty()
                    capturedBody = JSONObject(body)
                    200 to JSONObject().put(
                        "response",
                        JSONObject().put(
                            "candidates",
                            JSONArray().put(
                                JSONObject().put(
                                    "content",
                                    JSONObject().put(
                                        "parts",
                                        JSONArray()
                                            .put(JSONObject().put("text", "Gemini Pro ready!"))
                                            .put(
                                                JSONObject().put(
                                                    "functionCall",
                                                    JSONObject()
                                                        .put("name", "memory_recall")
                                                        .put("args", JSONObject().put("query", "coffee"))
                                                )
                                            )
                                    )
                                )
                            )
                        )
                    ).toString()
                }
                else -> 404 to "{}"
            }
        }

        settings.googleOAuthClientId = "test-google-oauth-client-id"
        val auth = SubscriptionAuthManager(settings = settings, http = mockHttp)
        val pkce = auth.startGooglePkce()
        val redirectUrl = "http://localhost:8085/oauth2callback?code=goog_code_7&state=${pkce.state}"
        val cred = auth.completeGooglePkce(redirectUrl, pkce)
        assertEquals("dev@gmail.com", cred.email)
        assertEquals("my-gemini-project-42", cred.projectId)

        settings.providerKind = ProviderKind.GEMINI
        settings.modelName = "gemini-2.5-pro"
        val client = LlmProviderClient(settings, auth, http = mockHttp)
        val resp = client.completeTurn(
            systemPrompt = "Be helpful.",
            history = listOf(ChatMessage("m1", "s1", 1, "user", "What coffee do I like?")),
            tools = listOf(ToolSchemaSpec("memory_recall", "Search memory", JSONObject().put("type", "object")))
        )

        assertEquals("Bearer ya29.test_google_token", capturedAuth)
        assertEquals("my-gemini-project-42", capturedBody.getString("project"))
        assertEquals("gemini-2.5-pro", capturedBody.getString("model"))
        assertEquals("Gemini Pro ready!", resp.content)
        assertEquals(1, resp.toolCalls.size)
        assertEquals("memory_recall", resp.toolCalls.first().name)
        assertEquals("gemini-sub", resp.providerUsed)
    }

    @Test
    fun ollamaCloudSubscriptionOpenRouterPkceAndLoopbackRedirectCaptureWork() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = SecureSettingsStore(ctx)
        var capturedUrl = ""
        var capturedAuth = ""

        val mockHttp = buildMockHttp { req, _ ->
            when (req.url.encodedPath) {
                "/api/v1/auth/keys" -> 200 to JSONObject().put("key", "sk-or-v1-pkce-provisioned").toString()
                "/v1/chat/completions" -> {
                    capturedUrl = req.url.toString()
                    capturedAuth = req.header("Authorization").orEmpty()
                    200 to JSONObject().put(
                        "choices",
                        JSONArray().put(
                            JSONObject().put(
                                "message",
                                JSONObject().put("content", "Ollama Cloud online!")
                            )
                        )
                    ).toString()
                }
                else -> 404 to "{}"
            }
        }

        val auth = SubscriptionAuthManager(settings = settings, http = mockHttp)

        // 1. OpenRouter PKCE key exchange
        val orPkce = auth.startOpenRouterPkce()
        val provisionedKey = auth.completeOpenRouterPkce("http://localhost:3000/callback?code=or_code_99", orPkce)
        assertEquals("sk-or-v1-pkce-provisioned", provisionedKey)
        assertEquals("sk-or-v1-pkce-provisioned", settings.openrouterApiKey)

        // 2. Ollama Cloud Subscription routing
        settings.ollamaCloudApiKey = "ollama_cloud_sub_secret"
        settings.setAuthMode(ProviderKind.OLLAMA, AuthMode.SUBSCRIPTION)
        settings.providerKind = ProviderKind.OLLAMA
        settings.modelName = "gpt-oss:120b"

        val client = LlmProviderClient(settings, auth, http = mockHttp)
        assertEquals("ollama·sub:gpt-oss:120b", client.resolveActiveLabel())
        val resp = client.completeTurn(
            systemPrompt = "Hi",
            history = listOf(ChatMessage("m1", "s1", 1, "user", "Ping")),
            tools = emptyList()
        )
        assertEquals("https://ollama.com/v1/chat/completions", capturedUrl)
        assertEquals("Bearer ollama_cloud_sub_secret", capturedAuth)
        assertEquals("Ollama Cloud online!", resp.content)
        assertEquals("ollama-cloud", resp.providerUsed)

        // 3. On-phone loopback redirect listener captures callback URL live
        val freePort = ServerSocket(0).use { it.localPort }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit<String?> {
                auth.awaitLoopbackRedirectUrl(freePort, timeoutMs = 5_000)
            }
            Thread.sleep(100)
            val conn = URL("http://127.0.0.1:$freePort/oauth2callback?code=live_cb_77&state=st_1")
                .openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            conn.disconnect()
            val captured = future.get(5, TimeUnit.SECONDS)
            assertNotNull(captured)
            assertTrue(captured!!.contains("code=live_cb_77"))
            assertFalse(captured.isBlank())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun openAiBrowserPkceFlowUsesPort1455LongHexStateAndExchangesToken() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = SecureSettingsStore(ctx)
        val jwt = buildTestJwt("acct_browser_pkce_77", "browser-user@example.com")
        var capturedTokenForm = ""

        val mockHttp = buildMockHttp { req, body ->
            when (req.url.encodedPath) {
                "/oauth/token" -> {
                    capturedTokenForm = body
                    200 to JSONObject()
                        .put("access_token", jwt)
                        .put("refresh_token", "rt_browser_pkce_1")
                        .put("expires_in", 3600)
                        .toString()
                }
                else -> 404 to "{}"
            }
        }

        val auth = SubscriptionAuthManager(settings = settings, http = mockHttp)
        val session = auth.startOpenAiPkce()
        assertEquals("http://localhost:1455/auth/callback", session.redirectUri)
        assertEquals(32, session.state.length) // >=16 random bytes hex required by auth.openai.com
        assertTrue(session.authorizeUrl.startsWith("https://auth.openai.com/oauth/authorize?"))
        assertTrue(session.authorizeUrl.contains("codex_cli_simplified_flow=true"))
        assertTrue(session.authorizeUrl.contains("id_token_add_organizations=true"))

        val record = auth.completeOpenAiPkce(
            "http://localhost:1455/auth/callback?code=oai_pkce_code_1&state=${session.state}",
            session
        )
        assertEquals("acct_browser_pkce_77", record.accountId)
        assertEquals("browser-user@example.com", record.email)
        assertTrue(capturedTokenForm.contains("grant_type=authorization_code"))
        assertTrue(capturedTokenForm.contains("code=oai_pkce_code_1"))
    }

    @Test
    fun loopbackServerSurvivesChromeSpeculativePreconnectFaviconAndRebind() {
        val freePort = ServerSocket(0).use { it.localPort }

        // First bind, then immediately re-bind on the exact same port (simulating retry/cancel)
        val first = ai.myclaw.android.auth.LoopbackOAuthServer.start(freePort, "/auth/callback")
        assertFalse(first.isClosed)
        val second = ai.myclaw.android.auth.LoopbackOAuthServer.start(freePort, "/auth/callback")
        assertTrue(first.isClosed)

        val pool = Executors.newSingleThreadExecutor()
        try {
            val waitFuture = pool.submit<String?> {
                kotlinx.coroutines.runBlocking { second.awaitCallbackUrl(5_000L) }
            }

            // 1. Chrome speculative empty TCP pre-connect (opens and immediately closes)
            java.net.Socket("127.0.0.1", freePort).close()

            // 2. Browser requests /favicon.ico -> 404, server MUST keep waiting for real callback
            val fav = URL("http://127.0.0.1:$freePort/favicon.ico").openConnection() as HttpURLConnection
            assertEquals(404, fav.responseCode)
            fav.disconnect()

            // 3. Real OAuth redirect arrives with code & state -> 200 HTML with myclaw://oauth/callback
            val cb = URL("http://127.0.0.1:$freePort/auth/callback?code=chrome_ok_9&state=s99")
                .openConnection() as HttpURLConnection
            assertEquals(200, cb.responseCode)
            val html = cb.inputStream.bufferedReader().use { it.readText() }
            assertTrue(html.contains("myclaw://oauth/callback"))
            cb.disconnect()

            val resultUrl = waitFuture.get(5, TimeUnit.SECONDS)
            assertEquals("http://localhost:$freePort/auth/callback?code=chrome_ok_9&state=s99", resultUrl)
        } finally {
            second.close()
            pool.shutdownNow()
        }
    }

    @Test
    fun googleGeminiAutoDiscoversInstalledClientWhenBlankAndAnthropicUsesLocalhostCallback() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = SecureSettingsStore(ctx)
        settings.googleOAuthClientId = ""
        settings.googleOAuthClientSecret = ""

        val mockHttp = buildMockHttp { req, _ ->
            when (req.url.encodedPath) {
                "/gemini-cli/oauth2.ts" -> 200 to """
                    const OAUTH_CLIENT_ID = "998877-autotestclient.apps.googleusercontent.com";
                    const OAUTH_CLIENT_SECRET = "synthetic_test_installed_secret";
                """.trimIndent()
                else -> 404 to "{}"
            }
        }

        val auth = SubscriptionAuthManager(
            settings = settings,
            http = mockHttp,
            googlePublicClientSourceUrls = listOf("https://example.test/gemini-cli/oauth2.ts")
        )
        val googleSession = auth.startGooglePkce()
        assertTrue(googleSession.authorizeUrl.contains("998877-autotestclient.apps.googleusercontent.com"))
        assertEquals("http://localhost:8085/oauth2callback", googleSession.redirectUri)

        val anthropicSession = auth.startAnthropicPkce()
        assertEquals("http://localhost:53692/callback", anthropicSession.redirectUri)
        assertTrue(anthropicSession.authorizeUrl.contains("claude.ai/oauth/authorize"))
    }
}
