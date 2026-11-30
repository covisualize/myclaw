package ai.myclaw.android.auth

import ai.myclaw.android.BuildConfig

import ai.myclaw.android.data.SecureSettingsStore
import ai.myclaw.android.model.AuthMode
import ai.myclaw.android.model.OAuthCredentialRecord
import ai.myclaw.android.model.OpenAiDeviceCodePrompt
import ai.myclaw.android.model.PkceSessionState
import ai.myclaw.android.model.ProviderKind
import kotlinx.coroutines.runBlocking
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

class SubscriptionAuthManager(
    private val settings: SecureSettingsStore,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build(),
    private val openAiAuthBaseUrl: String = DEFAULT_OPENAI_AUTH_BASE_URL,
    private val anthropicAuthorizeUrl: String = DEFAULT_ANTHROPIC_AUTHORIZE_URL,
    private val anthropicTokenUrls: List<String> = DEFAULT_ANTHROPIC_TOKEN_URLS,
    private val googleAuthUrl: String = DEFAULT_GOOGLE_AUTH_URL,
    private val googleTokenUrl: String = DEFAULT_GOOGLE_TOKEN_URL,
    private val googleUserInfoUrl: String = DEFAULT_GOOGLE_USERINFO_URL,
    private val googleCodeAssistEndpoints: List<String> = DEFAULT_GOOGLE_CODE_ASSIST_ENDPOINTS,
    private val googlePublicClientSourceUrls: List<String> = DEFAULT_GOOGLE_PUBLIC_CLIENT_SOURCE_URLS,
    private val openRouterBaseUrl: String = DEFAULT_OPENROUTER_BASE_URL
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val refreshLock = Any()

    // =========================================================================
    // 1. OpenAI ChatGPT Subscription (Browser PKCE OAuth + Device Code Fallback)
    // =========================================================================

    /**
     * Starts OpenAI's Authorization Code + PKCE browser flow (`localhost:1455/auth/callback`).
     * Verified live: `auth.openai.com/oauth/authorize` requires a >=16-byte state token and
     * redirects to `https://auth.openai.com/log-in` where the user signs in with ChatGPT.
     */
    fun startOpenAiPkce(): PkceSessionState {
        val (verifier, challenge) = generatePkcePair()
        val state = randomHex(16)
        val authorizeBase = "${openAiAuthBaseUrl.trimEnd('/')}/oauth/authorize"
        val query = buildQueryString(
            "response_type" to "code",
            "client_id" to OPENAI_CLIENT_ID,
            "redirect_uri" to OPENAI_REDIRECT_URI,
            "scope" to OPENAI_SCOPES,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "state" to state,
            "id_token_add_organizations" to "true",
            "codex_cli_simplified_flow" to "true",
            "originator" to OPENAI_ORIGINATOR
        )
        return PkceSessionState(
            provider = ProviderKind.OPENAI,
            authorizeUrl = "$authorizeBase?$query",
            codeVerifier = verifier,
            state = state,
            redirectUri = OPENAI_REDIRECT_URI
        )
    }

    fun completeOpenAiPkce(rawCodeOrRedirectUrl: String, session: PkceSessionState): OAuthCredentialRecord {
        val (code, returnedState) = parseCodeAndState(rawCodeOrRedirectUrl.trim())
        require(code.isNotEmpty()) {
            "No OpenAI authorization code found. Finish signing in with ChatGPT or paste the localhost:1455 redirect URL."
        }
        if (returnedState.isNotEmpty() && returnedState != session.state) {
            throw IllegalStateException("OpenAI OAuth state mismatch — please start a fresh sign-in.")
        }

        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", OPENAI_CLIENT_ID)
            .add("code", code)
            .add("code_verifier", session.codeVerifier)
            .add("redirect_uri", session.redirectUri)
            .build()

        val tokenReq = Request.Builder()
            .url("${openAiAuthBaseUrl.trimEnd('/')}/oauth/token")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("originator", OPENAI_ORIGINATOR)
            .header("User-Agent", OPENAI_ORIGINATOR)
            .post(form)
            .build()

        http.newCall(tokenReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("OpenAI OAuth token exchange failed (HTTP ${resp.code}): ${raw.take(240)}")
            }
            val json = JSONObject(raw)
            val access = json.optString("access_token", "").trim()
            val idToken = json.optString("id_token", "").trim()
            val refresh = json.optString("refresh_token", "").trim()
            val expiresInSec = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
            if (access.isEmpty()) {
                throw IllegalStateException("OpenAI OAuth response missing access_token.")
            }
            val accessClaims = extractOpenAiJwtClaims(access)
            val idClaims = if (idToken.isNotEmpty()) extractOpenAiJwtClaims(idToken) else OpenAiJwtClaims("", "", null)
            val accountId = accessClaims.accountId.ifEmpty { idClaims.accountId }
            val email = accessClaims.email.ifEmpty { idClaims.email }
            if (accountId.isEmpty()) {
                throw IllegalStateException(
                    "Signed in to OpenAI, but no ChatGPT Plus/Pro/Team subscription account ID was found on this account."
                )
            }
            val record = OAuthCredentialRecord(
                provider = ProviderKind.OPENAI,
                accessToken = access,
                refreshToken = refresh,
                expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L,
                accountId = accountId,
                email = email
            )
            settings.saveOAuthCredential(record)
            return record
        }
    }

    fun startOpenAiDeviceCode(): OpenAiDeviceCodePrompt {
        val body = JSONObject()
            .put("client_id", OPENAI_CLIENT_ID)
            .toString()
            .toRequestBody(jsonMedia)

        val req = Request.Builder()
            .url("${openAiAuthBaseUrl.trimEnd('/')}/api/accounts/deviceauth/usercode")
            .header("Content-Type", "application/json")
            .header("originator", OPENAI_ORIGINATOR)
            .header("User-Agent", OPENAI_ORIGINATOR)
            .post(body)
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("OpenAI device code request failed (HTTP ${resp.code}): ${raw.take(240)}")
            }
            val json = JSONObject(raw)
            val deviceAuthId = json.optString("device_auth_id", "").trim()
            val userCode = json.optString("user_code", "").trim()
                .ifEmpty { json.optString("usercode", "").trim() }
            if (deviceAuthId.isEmpty() || userCode.isEmpty()) {
                throw IllegalStateException("OpenAI device code response missing device_auth_id or user_code.")
            }
            val interval = json.optString("interval", "5").trim().toIntOrNull()?.coerceAtLeast(3)
                ?: json.optInt("interval", 5).coerceAtLeast(3)
            return OpenAiDeviceCodePrompt(
                deviceAuthId = deviceAuthId,
                userCode = userCode,
                verificationUrl = "${openAiAuthBaseUrl.trimEnd('/')}/codex/device",
                pollIntervalSeconds = interval
            )
        }
    }

    /**
     * Polls OpenAI's device-auth endpoint once.
     * Returns `null` while the user has not yet finished authorizing (HTTP 403/404),
     * or returns the saved [OAuthCredentialRecord] once approved and exchanged.
     */
    fun pollOpenAiDeviceCodeOnce(prompt: OpenAiDeviceCodePrompt): OAuthCredentialRecord? {
        val pollPayload = JSONObject()
            .put("device_auth_id", prompt.deviceAuthId)
            .put("user_code", prompt.userCode)
            .toString()
            .toRequestBody(jsonMedia)

        val pollReq = Request.Builder()
            .url("${openAiAuthBaseUrl.trimEnd('/')}/api/accounts/deviceauth/token")
            .header("Content-Type", "application/json")
            .header("originator", "openclaw")
            .header("User-Agent", "openclaw")
            .post(pollPayload)
            .build()

        val authCode: String
        val codeVerifier: String
        http.newCall(pollReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code == 403 || resp.code == 404) {
                return null
            }
            if (!resp.isSuccessful) {
                throw IllegalStateException("OpenAI device auth polling failed (HTTP ${resp.code}): ${raw.take(240)}")
            }
            val json = JSONObject(raw)
            authCode = json.optString("authorization_code", "").trim()
            codeVerifier = json.optString("code_verifier", "").trim()
            if (authCode.isEmpty() || codeVerifier.isEmpty()) {
                throw IllegalStateException("OpenAI device auth returned incomplete code payload.")
            }
        }

        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", authCode)
            .add("redirect_uri", "${openAiAuthBaseUrl.trimEnd('/')}/deviceauth/callback")
            .add("client_id", OPENAI_CLIENT_ID)
            .add("code_verifier", codeVerifier)
            .build()

        val tokenReq = Request.Builder()
            .url("${openAiAuthBaseUrl.trimEnd('/')}/oauth/token")
            .header("originator", "openclaw")
            .header("User-Agent", "openclaw")
            .post(form)
            .build()

        http.newCall(tokenReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("OpenAI OAuth token exchange failed (HTTP ${resp.code}): ${raw.take(240)}")
            }
            val json = JSONObject(raw)
            val access = json.optString("access_token", "").trim()
            val refresh = json.optString("refresh_token", "").trim()
            val expiresInSec = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
            if (access.isEmpty()) {
                throw IllegalStateException("OpenAI OAuth response missing access_token.")
            }
            val claims = extractOpenAiJwtClaims(access)
            if (claims.accountId.isEmpty()) {
                throw IllegalStateException("Failed to extract chatgpt_account_id from OpenAI token. Ensure your account has an active ChatGPT subscription.")
            }
            val record = OAuthCredentialRecord(
                provider = ProviderKind.OPENAI,
                accessToken = access,
                refreshToken = refresh,
                expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L,
                accountId = claims.accountId,
                email = claims.email
            )
            settings.saveOAuthCredential(record)
            return record
        }
    }

    fun saveOpenAiManualToken(rawAccessToken: String, rawRefreshToken: String = ""): OAuthCredentialRecord {
        val clean = rawAccessToken.trim()
        require(clean.isNotEmpty()) { "Paste a valid ChatGPT OAuth access token." }
        val claims = extractOpenAiJwtClaims(clean)
        require(claims.accountId.isNotEmpty()) {
            "Token does not contain a ChatGPT subscription account ID (chatgpt_account_id). Use 'Sign in with ChatGPT Subscription' instead."
        }
        val record = OAuthCredentialRecord(
            provider = ProviderKind.OPENAI,
            accessToken = clean,
            refreshToken = rawRefreshToken.trim(),
            expiresAtMs = claims.expSeconds?.let { it * 1000L } ?: 0L,
            accountId = claims.accountId,
            email = claims.email
        )
        settings.saveOAuthCredential(record)
        return record
    }

    fun resolveValidOpenAiCredential(): OAuthCredentialRecord {
        synchronized(refreshLock) {
            val current = settings.getOAuthCredential(ProviderKind.OPENAI)
                ?: throw IllegalStateException("ChatGPT Subscription is not connected yet. Open Settings → OpenAI → Subscription and tap 'Sign in with ChatGPT'.")
            if (!current.isExpired() || current.refreshToken.isBlank()) {
                return current
            }
            val form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", current.refreshToken)
                .add("client_id", OPENAI_CLIENT_ID)
                .build()
            val req = Request.Builder()
                .url("${openAiAuthBaseUrl.trimEnd('/')}/oauth/token")
                .header("originator", "openclaw")
                .header("User-Agent", "openclaw")
                .post(form)
                .build()

            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("ChatGPT OAuth refresh failed (HTTP ${resp.code}). Please sign in again in Settings.")
                }
                val json = JSONObject(raw)
                val nextAccess = json.optString("access_token", "").trim()
                if (nextAccess.isEmpty()) {
                    throw IllegalStateException("ChatGPT OAuth refresh returned an empty access_token.")
                }
                val nextRefresh = json.optString("refresh_token", "").trim().ifEmpty { current.refreshToken }
                val expiresInSec = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
                val claims = extractOpenAiJwtClaims(nextAccess)
                val updated = current.copy(
                    accessToken = nextAccess,
                    refreshToken = nextRefresh,
                    expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L,
                    accountId = claims.accountId.ifEmpty { current.accountId },
                    email = claims.email.ifEmpty { current.email }
                )
                settings.saveOAuthCredential(updated)
                return updated
            }
        }
    }

    // =========================================================================
    // 2. Anthropic Claude Subscription (Pro / Max — PKCE OAuth + setup-token)
    // =========================================================================

    fun startAnthropicPkce(): PkceSessionState {
        val (verifier, challenge) = generatePkcePair()
        val state = randomBase64Url(32)
        val query = buildQueryString(
            "code" to "true",
            "client_id" to ANTHROPIC_CLIENT_ID,
            "response_type" to "code",
            "redirect_uri" to ANTHROPIC_REDIRECT_URI,
            "scope" to ANTHROPIC_SCOPES,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "state" to state
        )
        return PkceSessionState(
            provider = ProviderKind.ANTHROPIC,
            authorizeUrl = "$anthropicAuthorizeUrl?$query",
            codeVerifier = verifier,
            state = state,
            redirectUri = ANTHROPIC_REDIRECT_URI
        )
    }

    fun completeAnthropicPkce(rawInput: String, session: PkceSessionState): OAuthCredentialRecord {
        val trimmed = rawInput.trim()
        require(trimmed.isNotEmpty()) { "Paste the authorization code shown after approving in Claude." }

        val (code, returnedState) = parseCodeAndState(trimmed)
        require(code.isNotEmpty()) { "Could not find an authorization code in the pasted text." }
        if (returnedState.isNotEmpty() && returnedState != session.state) {
            throw IllegalStateException("Anthropic OAuth state mismatch — start a fresh sign-in and paste the latest code.")
        }

        val payload = JSONObject()
            .put("grant_type", "authorization_code")
            .put("client_id", ANTHROPIC_CLIENT_ID)
            .put("code", code)
            .put("state", returnedState.ifEmpty { session.state })
            .put("redirect_uri", session.redirectUri)
            .put("code_verifier", session.codeVerifier)
            .toString()

        val tokenJson = postAnthropicTokenWithFallback(payload)
        val access = tokenJson.optString("access_token", "").trim()
        val refresh = tokenJson.optString("refresh_token", "").trim()
        val expiresIn = tokenJson.optLong("expires_in", 3600L).coerceAtLeast(60L)
        if (access.isEmpty()) {
            throw IllegalStateException("Anthropic OAuth response did not contain an access_token.")
        }

        val email = fetchAnthropicProfileEmail(access)
        val record = OAuthCredentialRecord(
            provider = ProviderKind.ANTHROPIC,
            accessToken = access,
            refreshToken = refresh,
            expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
            email = email
        )
        settings.saveOAuthCredential(record)
        return record
    }

    fun saveAnthropicSetupToken(rawToken: String) {
        val clean = rawToken.trim()
        require(clean.isNotEmpty()) { "Paste your Claude setup-token (sk-ant-oat01-...) or OAuth token." }
        require(!clean.startsWith("sk-ant-api")) {
            "That looks like a standard Console API key (sk-ant-api*). Switch to 'API Key' mode or paste a Claude subscription token (sk-ant-oat*)."
        }
        settings.anthropicSetupToken = clean
        settings.setAuthMode(ProviderKind.ANTHROPIC, AuthMode.SUBSCRIPTION)
    }

    fun resolveValidAnthropicSubscriptionToken(): String {
        synchronized(refreshLock) {
            val oauth = settings.getOAuthCredential(ProviderKind.ANTHROPIC)
            if (oauth != null) {
                if (!oauth.isExpired() || oauth.refreshToken.isBlank()) {
                    return oauth.accessToken
                }
                val refreshPayload = JSONObject()
                    .put("grant_type", "refresh_token")
                    .put("refresh_token", oauth.refreshToken)
                    .put("client_id", ANTHROPIC_CLIENT_ID)
                    .toString()
                val refreshed = runCatching { postAnthropicTokenWithFallback(refreshPayload) }.getOrNull()
                if (refreshed != null) {
                    val nextAccess = refreshed.optString("access_token", "").trim()
                    if (nextAccess.isNotEmpty()) {
                        val nextRefresh = refreshed.optString("refresh_token", "").trim().ifEmpty { oauth.refreshToken }
                        val expiresIn = refreshed.optLong("expires_in", 3600L).coerceAtLeast(60L)
                        val updated = oauth.copy(
                            accessToken = nextAccess,
                            refreshToken = nextRefresh,
                            expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
                        )
                        settings.saveOAuthCredential(updated)
                        return updated.accessToken
                    }
                }
                // Fall back to setup-token if present before failing
                if (settings.anthropicSetupToken.isNotBlank()) {
                    return settings.anthropicSetupToken
                }
                throw IllegalStateException("Claude Pro/Max OAuth token expired and refresh failed. Please re-authenticate in Settings.")
            }

            if (settings.anthropicSetupToken.isNotBlank()) {
                return settings.anthropicSetupToken
            }
            if (SecureSettingsStore.isLikelyAnthropicOAuthToken(settings.anthropicApiKey)) {
                return settings.anthropicApiKey
            }
            throw IllegalStateException("Claude Subscription is not configured. Sign in with Claude Pro/Max or paste a setup-token in Settings.")
        }
    }

    private fun postAnthropicTokenWithFallback(jsonBody: String): JSONObject {
        var lastError: Throwable? = null
        for (endpoint in anthropicTokenUrls) {
            try {
                // Anthropic's token host rejects `claude-code/*` UAs with HTTP 429;
                // Claude Code exchanges tokens with an axios User-Agent.
                val req = Request.Builder()
                    .url(endpoint)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("User-Agent", ANTHROPIC_TOKEN_USER_AGENT)
                    .post(jsonBody.toRequestBody(jsonMedia))
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        return JSONObject(raw)
                    }
                    lastError = IllegalStateException("HTTP ${resp.code} from $endpoint: ${raw.take(200)}")
                }
            } catch (err: Throwable) {
                lastError = err
            }
        }
        throw lastError ?: IllegalStateException("Anthropic OAuth token request failed.")
    }

    private fun fetchAnthropicProfileEmail(accessToken: String): String {
        return runCatching {
            val req = Request.Builder()
                .url("https://api.anthropic.com/api/oauth/profile")
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/json")
                .header("User-Agent", ANTHROPIC_TOKEN_USER_AGENT)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val json = JSONObject(resp.body?.string().orEmpty())
                json.optJSONObject("account")?.optString("email", "")?.trim()
                    ?.ifEmpty { json.optString("email", "").trim() }
                    .orEmpty()
            }
        }.getOrDefault("")
    }

    // =========================================================================
    // 3. Google Gemini Subscription (Google One AI Pro / Gemini CLI OAuth)
    // =========================================================================

    /**
     * Resolves the Google installed-app OAuth client. If the user hasn't entered a custom
     * Desktop OAuth Client ID, discovers the public installed-app client published in Google's
     * Apache-2.0 `google-gemini/gemini-cli` repository at runtime and caches it in encrypted
     * preferences so 1-tap browser sign-in works out of the box without shipping credentials.
     */
    fun ensureGoogleOAuthClientConfig(): Pair<String, String> {
        val existingId = settings.googleOAuthClientId.trim()
        if (existingId.isNotEmpty()) {
            return existingId to settings.googleOAuthClientSecret.trim()
        }
        for (sourceUrl in googlePublicClientSourceUrls) {
            val parsed = runCatching {
                val req = Request.Builder()
                    .url(sourceUrl)
                    .header("Accept", "text/plain, application/javascript, */*")
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    extractGooglePublicInstalledClient(resp.body?.string().orEmpty())
                }
            }.getOrNull()
            if (parsed != null) {
                settings.googleOAuthClientId = parsed.first
                settings.googleOAuthClientSecret = parsed.second
                return parsed
            }
        }
        throw IllegalStateException(
            "Could not auto-discover the Google Gemini OAuth client (check your internet connection, or expand Advanced to paste a Google Desktop OAuth Client ID)."
        )
    }

    fun startGooglePkce(): PkceSessionState {
        val (clientId, _) = ensureGoogleOAuthClientConfig()
        val (verifier, challenge) = generatePkcePair()
        val state = randomBase64Url(24)
        val query = buildQueryString(
            "client_id" to clientId,
            "response_type" to "code",
            "redirect_uri" to GOOGLE_REDIRECT_URI,
            "scope" to GOOGLE_SCOPES.joinToString(" "),
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "state" to state,
            "access_type" to "offline",
            "prompt" to "consent"
        )
        return PkceSessionState(
            provider = ProviderKind.GEMINI,
            authorizeUrl = "$googleAuthUrl?$query",
            codeVerifier = verifier,
            state = state,
            redirectUri = GOOGLE_REDIRECT_URI
        )
    }

    fun completeGooglePkce(rawCodeOrRedirectUrl: String, session: PkceSessionState): OAuthCredentialRecord {
        val (clientId, clientSecret) = ensureGoogleOAuthClientConfig()
        val (code, returnedState) = parseCodeAndState(rawCodeOrRedirectUrl.trim())
        require(code.isNotEmpty()) { "No authorization code found. Approve in Google or paste the localhost redirect URL." }
        if (returnedState.isNotEmpty() && returnedState != session.state) {
            throw IllegalStateException("Google OAuth state mismatch. Please start sign-in again.")
        }

        val formBuilder = FormBody.Builder()
            .add("client_id", clientId)
            .add("code", code)
            .add("grant_type", "authorization_code")
            .add("redirect_uri", session.redirectUri)
            .add("code_verifier", session.codeVerifier)
        if (clientSecret.isNotEmpty()) {
            formBuilder.add("client_secret", clientSecret)
        }

        val req = Request.Builder()
            .url(googleTokenUrl)
            .header("User-Agent", "google-api-nodejs-client/9.15.1")
            .post(formBuilder.build())
            .build()

        val access: String
        val refresh: String
        val expiresIn: Long
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Google OAuth token exchange failed (HTTP ${resp.code}): ${raw.take(240)}")
            }
            val json = JSONObject(raw)
            access = json.optString("access_token", "").trim()
            refresh = json.optString("refresh_token", "").trim()
            expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
            if (access.isEmpty()) {
                throw IllegalStateException("Google OAuth response missing access_token.")
            }
        }

        val email = fetchGoogleEmail(access)
        val configuredProject = settings.googleCustomProjectId
        val discoveredProject = runCatching {
            discoverGoogleCodeAssistProject(access, configuredProject)
        }.getOrDefault(configuredProject)

        val record = OAuthCredentialRecord(
            provider = ProviderKind.GEMINI,
            accessToken = access,
            refreshToken = refresh,
            expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
            email = email,
            projectId = discoveredProject
        )
        settings.saveOAuthCredential(record)
        return record
    }

    fun saveGoogleManualToken(rawAccessToken: String, projectIdOverride: String = ""): OAuthCredentialRecord {
        val clean = rawAccessToken.trim()
        require(clean.isNotEmpty()) { "Paste a valid Google OAuth access token." }
        val email = fetchGoogleEmail(clean)
        val preferredProject = projectIdOverride.trim().ifEmpty { settings.googleCustomProjectId }
        val discoveredProject = runCatching {
            discoverGoogleCodeAssistProject(clean, preferredProject)
        }.getOrDefault(preferredProject)
        val record = OAuthCredentialRecord(
            provider = ProviderKind.GEMINI,
            accessToken = clean,
            email = email,
            projectId = discoveredProject
        )
        settings.saveOAuthCredential(record)
        return record
    }

    fun resolveValidGoogleCredential(): OAuthCredentialRecord {
        synchronized(refreshLock) {
            var current = settings.getOAuthCredential(ProviderKind.GEMINI)
                ?: throw IllegalStateException("Google Gemini OAuth is not connected yet. Open Settings → Google Gemini → Subscription to sign in.")

            if (current.isExpired() && current.refreshToken.isNotBlank()) {
                val (clientId, clientSecret) = ensureGoogleOAuthClientConfig()
                val formBuilder = FormBody.Builder()
                    .add("client_id", clientId)
                    .add("grant_type", "refresh_token")
                    .add("refresh_token", current.refreshToken)
                if (clientSecret.isNotEmpty()) {
                    formBuilder.add("client_secret", clientSecret)
                }
                val req = Request.Builder()
                    .url(googleTokenUrl)
                    .header("User-Agent", "google-api-nodejs-client/9.15.1")
                    .post(formBuilder.build())
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Google OAuth token refresh failed (HTTP ${resp.code}). Please sign in again.")
                    }
                    val json = JSONObject(raw)
                    val nextAccess = json.optString("access_token", "").trim()
                    if (nextAccess.isEmpty()) {
                        throw IllegalStateException("Google OAuth refresh missing access_token.")
                    }
                    val nextRefresh = json.optString("refresh_token", "").trim().ifEmpty { current.refreshToken }
                    val expiresIn = json.optLong("expires_in", 3600L).coerceAtLeast(60L)
                    current = current.copy(
                        accessToken = nextAccess,
                        refreshToken = nextRefresh,
                        expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
                    )
                    settings.saveOAuthCredential(current)
                }
            }

            val explicitProject = settings.googleCustomProjectId
            if (explicitProject.isNotBlank() && current.projectId != explicitProject) {
                return current.copy(projectId = explicitProject)
            }
            if (current.projectId.isBlank()) {
                val proj = runCatching { discoverGoogleCodeAssistProject(current.accessToken, "") }.getOrDefault("")
                if (proj.isNotBlank()) {
                    current = current.copy(projectId = proj)
                    settings.saveOAuthCredential(current)
                }
            }
            return current
        }
    }

    private fun fetchGoogleEmail(accessToken: String): String {
        return runCatching {
            val req = Request.Builder()
                .url(googleUserInfoUrl)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                JSONObject(resp.body?.string().orEmpty()).optString("email", "").trim()
            }
        }.getOrDefault("")
    }

    fun discoverGoogleCodeAssistProject(accessToken: String, preferredProject: String = ""): String {
        val metadata = JSONObject()
            .put("ideType", "IDE_UNSPECIFIED")
            .put("platform", "PLATFORM_UNSPECIFIED")
            .put("pluginType", "GEMINI")
            .apply { if (preferredProject.isNotBlank()) put("duetProject", preferredProject) }

        val loadBody = JSONObject()
            .put("metadata", metadata)
            .apply { if (preferredProject.isNotBlank()) put("cloudaicompanionProject", preferredProject) }
            .toString()

        for (endpoint in googleCodeAssistEndpoints) {
            val base = endpoint.trimEnd('/')
            val loadReq = Request.Builder()
                .url("$base/v1internal:loadCodeAssist")
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/json")
                .header("User-Agent", "google-cloud-sdk vscode_cloudshelleditor/0.1")
                .header("X-Goog-Api-Client", "gl-node/22.0.0")
                .post(loadBody.toRequestBody(jsonMedia))
                .build()

            val data = runCatching {
                http.newCall(loadReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    JSONObject(resp.body?.string().orEmpty())
                }
            }.getOrNull() ?: continue

            val directProject = extractCompanionProjectId(data.opt("cloudaicompanionProject"))
            if (directProject.isNotBlank()) {
                return directProject
            }
            if (preferredProject.isNotBlank() && data.optJSONObject("currentTier") != null) {
                return preferredProject
            }

            // Provision default tier via v1internal:onboardUser when loadCodeAssist returns allowedTiers
            val allowedTiers = data.optJSONArray("allowedTiers")
            var chosenTier = "free-tier"
            if (allowedTiers != null) {
                for (i in 0 until allowedTiers.length()) {
                    val t = allowedTiers.optJSONObject(i) ?: continue
                    if (t.optBoolean("isDefault", false)) {
                        chosenTier = t.optString("id", "free-tier").ifBlank { "free-tier" }
                        break
                    }
                }
            }
            val onboardBody = JSONObject()
                .put("tierId", chosenTier)
                .put("metadata", metadata)
                .apply {
                    if (chosenTier != "free-tier" && preferredProject.isNotBlank()) {
                        put("cloudaicompanionProject", preferredProject)
                    }
                }
                .toString()

            val onboardedProject = runCatching {
                val onboardReq = Request.Builder()
                    .url("$base/v1internal:onboardUser")
                    .header("Authorization", "Bearer $accessToken")
                    .header("Content-Type", "application/json")
                    .post(onboardBody.toRequestBody(jsonMedia))
                    .build()
                http.newCall(onboardReq).execute().use { resp ->
                    if (!resp.isSuccessful) return@use ""
                    val lro = JSONObject(resp.body?.string().orEmpty())
                    extractCompanionProjectId(lro.optJSONObject("response")?.opt("cloudaicompanionProject"))
                }
            }.getOrDefault("")
            if (onboardedProject.isNotBlank()) {
                return onboardedProject
            }
            break
        }
        return preferredProject
    }

    private fun extractCompanionProjectId(raw: Any?): String = when (raw) {
        is String -> raw.trim()
        is JSONObject -> raw.optString("id", "").trim()
        else -> ""
    }

    // =========================================================================
    // 4. OpenRouter OAuth PKCE (1-Tap Mobile Key Provisioning)
    // =========================================================================

    fun startOpenRouterPkce(): PkceSessionState {
        val (verifier, challenge) = generatePkcePair()
        val state = randomBase64Url(16)
        val callback = OPENROUTER_REDIRECT_URI
        val query = buildQueryString(
            "callback_url" to callback,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256"
        )
        return PkceSessionState(
            provider = ProviderKind.OPENROUTER,
            authorizeUrl = "https://openrouter.ai/auth?$query",
            codeVerifier = verifier,
            state = state,
            redirectUri = callback
        )
    }

    fun completeOpenRouterPkce(rawCodeOrUrl: String, session: PkceSessionState): String {
        val (code, _) = parseCodeAndState(rawCodeOrUrl.trim())
        require(code.isNotEmpty()) { "No OpenRouter authorization code received." }

        val payload = JSONObject()
            .put("code", code)
            .put("code_verifier", session.codeVerifier)
            .put("code_challenge_method", "S256")
            .toString()

        val req = Request.Builder()
            .url("${openRouterBaseUrl.trimEnd('/')}/auth/keys")
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(jsonMedia))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("OpenRouter OAuth key exchange failed (HTTP ${resp.code}): ${raw.take(200)}")
            }
            val key = JSONObject(raw).optString("key", "").trim()
            if (key.isEmpty()) {
                throw IllegalStateException("OpenRouter OAuth response missing key.")
            }
            settings.openrouterApiKey = key
            return key
        }
    }

    // =========================================================================
    // On-Phone Loopback OAuth Callback Listener (127.0.0.1 / ::1)
    // =========================================================================

    /**
     * Convenience wrapper over [LoopbackOAuthServer] that handles Chrome pre-connects,
     * `/favicon.ico`, and IPv4/IPv6 loopback cleanly.
     */
    fun awaitLoopbackRedirectUrl(
        port: Int,
        timeoutMs: Int = 180_000,
        callbackPath: String = "*"
    ): String? {
        return runCatching {
            LoopbackOAuthServer.start(port = port, callbackPath = callbackPath).use { server ->
                runBlocking { server.awaitCallbackUrl(timeoutMs.toLong()) }
            }
        }.getOrNull()
    }

    // =========================================================================
    // Static / Pure Helpers (JWT + PKCE + URL Parsing)
    // =========================================================================

    data class OpenAiJwtClaims(
        val accountId: String,
        val email: String,
        val expSeconds: Long?
    )

    companion object {
        const val OPENAI_CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
        const val OPENAI_ORIGINATOR = "openclaw"
        const val OPENAI_REDIRECT_PORT = 1455
        const val OPENAI_CALLBACK_PATH = "/auth/callback"
        const val OPENAI_REDIRECT_URI = "http://localhost:1455/auth/callback"
        const val OPENAI_SCOPES = "openid profile email offline_access"
        const val DEFAULT_OPENAI_AUTH_BASE_URL = "https://auth.openai.com"

        const val ANTHROPIC_CLIENT_ID = "9d1c250a-e61b-44d9-88ed-5944d1962f5e"
        const val ANTHROPIC_REDIRECT_PORT = 53692
        const val ANTHROPIC_CALLBACK_PATH = "/callback"
        const val ANTHROPIC_REDIRECT_URI = "http://localhost:53692/callback"
        const val ANTHROPIC_SCOPES =
            "org:create_api_key user:profile user:inference user:sessions:claude_code user:mcp_servers user:file_upload"
        const val ANTHROPIC_TOKEN_USER_AGENT = "axios/1.7.9"
        const val DEFAULT_ANTHROPIC_AUTHORIZE_URL = "https://claude.ai/oauth/authorize"
        val DEFAULT_ANTHROPIC_TOKEN_URLS = listOf(
            "https://platform.claude.com/v1/oauth/token"
        )

        const val GOOGLE_REDIRECT_PORT = 8085
        const val GOOGLE_CALLBACK_PATH = "/oauth2callback"
        const val GOOGLE_REDIRECT_URI = "http://localhost:8085/oauth2callback"
        const val GOOGLE_AI_STUDIO_KEYS_URL = "https://aistudio.google.com/apikey"
        const val DEFAULT_GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
        const val DEFAULT_GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
        const val DEFAULT_GOOGLE_USERINFO_URL = "https://www.googleapis.com/oauth2/v1/userinfo?alt=json"
        val DEFAULT_GOOGLE_PUBLIC_CLIENT_SOURCE_URLS = listOf(
            "https://raw.githubusercontent.com/google-gemini/gemini-cli/main/packages/core/src/code_assist/oauth2.ts",
            "https://unpkg.com/@google/gemini-cli-core/dist/src/code_assist/oauth2.js"
        )
        val DEFAULT_GOOGLE_CODE_ASSIST_ENDPOINTS = listOf(
            "https://cloudcode-pa.googleapis.com",
            "https://daily-cloudcode-pa.sandbox.googleapis.com"
        )
        val GOOGLE_SCOPES = listOf(
            "https://www.googleapis.com/auth/cloud-platform",
            "https://www.googleapis.com/auth/userinfo.email",
            "https://www.googleapis.com/auth/userinfo.profile"
        )

        const val OPENROUTER_REDIRECT_PORT = 3000
        const val OPENROUTER_CALLBACK_PATH = "/callback"
        const val OPENROUTER_REDIRECT_URI = "http://localhost:3000/callback"
        const val DEFAULT_OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"

        const val OLLAMA_CLOUD_KEYS_URL = "https://ollama.com/settings/keys"

        private val secureRandom = SecureRandom()
        private val googleClientIdAssignedRegex = Regex("""OAUTH_CLIENT_ID\s*=\s*["']([^"']+)["']""")
        private val googleClientIdPatternRegex = Regex("""(\d+-[a-z0-9]+\.apps\.googleusercontent\.com)""")
        private val googleClientSecretAssignedRegex = Regex("""OAUTH_CLIENT_SECRET\s*=\s*["']([^"']+)["']""")
        private val googleClientSecretPatternRegex = Regex("""(GOCSPX-[A-Za-z0-9_-]+)""")

        fun extractGooglePublicInstalledClient(source: String): Pair<String, String>? {
            if (source.isBlank()) return null
            val clientId = googleClientIdAssignedRegex.find(source)?.groupValues?.getOrNull(1)?.trim()
                ?: googleClientIdPatternRegex.find(source)?.groupValues?.getOrNull(1)?.trim()
                ?: return null
            val clientSecret = googleClientSecretAssignedRegex.find(source)?.groupValues?.getOrNull(1)?.trim()
                ?: googleClientSecretPatternRegex.find(source)?.groupValues?.getOrNull(1)?.trim()
                .orEmpty()
            return clientId to clientSecret
        }

        fun generatePkcePair(): Pair<String, String> {
            val verifier = randomBase64Url(32)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(StandardCharsets.US_ASCII))
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            return verifier to challenge
        }

        fun randomBase64Url(byteCount: Int): String {
            val bytes = ByteArray(byteCount)
            secureRandom.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun randomHex(byteCount: Int): String {
            val bytes = ByteArray(byteCount)
            secureRandom.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun extractOpenAiJwtClaims(jwt: String): OpenAiJwtClaims {
            val parts = jwt.trim().split('.')
            if (parts.size != 3) return OpenAiJwtClaims("", "", null)
            return runCatching {
                val payloadSegment = parts[1]
                val padded = payloadSegment + "=".repeat((4 - payloadSegment.length % 4) % 4)
                val decoded = String(Base64.getUrlDecoder().decode(padded), StandardCharsets.UTF_8)
                val obj = JSONObject(decoded)
                val authObj = obj.optJSONObject("https://api.openai.com/auth")
                val profileObj = obj.optJSONObject("https://api.openai.com/profile")
                val orgAccountId = authObj?.optJSONArray("organizations")
                    ?.optJSONObject(0)
                    ?.optString("id", "")
                    ?.trim()
                    .orEmpty()
                val accountId = authObj?.optString("chatgpt_account_id", "")?.trim()
                    ?.ifEmpty { orgAccountId }
                    .orEmpty()
                val email = profileObj?.optString("email", "")?.trim()
                    ?.ifEmpty { obj.optString("email", "").trim() }
                    .orEmpty()
                val exp = if (obj.has("exp")) obj.optLong("exp") else null
                OpenAiJwtClaims(accountId = accountId, email = email, expSeconds = exp)
            }.getOrDefault(OpenAiJwtClaims("", "", null))
        }

        fun parseCodeAndState(input: String): Pair<String, String> {
            val clean = input.trim()
            if (clean.startsWith("http://") || clean.startsWith("https://") || clean.startsWith("${BuildConfig.OAUTH_RETURN_SCHEME}://")) {
                return runCatching {
                    val uri = URI(clean)
                    val params = parseQueryParams(uri.rawQuery.orEmpty())
                    val error = params["error"]
                    if (!error.isNullOrBlank()) {
                        val desc = params["error_description"]?.takeIf { it.isNotBlank() }
                        throw IllegalStateException(
                            "OAuth error returned by provider: ${if (desc != null) "$error ($desc)" else error}"
                        )
                    }
                    (params["code"].orEmpty()) to (params["state"].orEmpty())
                }.getOrElse { e ->
                    if (e is IllegalStateException) throw e
                    "" to ""
                }
            }
            if (clean.contains("code=")) {
                val params = parseQueryParams(clean.substringAfter('?'))
                val error = params["error"]
                if (!error.isNullOrBlank()) {
                    throw IllegalStateException("OAuth error returned by provider: $error")
                }
                if (!params["code"].isNullOrBlank()) {
                    return params["code"].orEmpty() to params["state"].orEmpty()
                }
            }
            if (clean.contains('#')) {
                val splits = clean.split('#', limit = 2)
                return splits[0].trim() to splits[1].trim()
            }
            return clean to ""
        }

        private fun parseQueryParams(rawQuery: String): Map<String, String> {
            if (rawQuery.isBlank()) return emptyMap()
            return rawQuery.split('&').mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8.name())
                val v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
                k to v
            }.toMap()
        }

        private fun buildQueryString(vararg pairs: Pair<String, String>): String =
            pairs.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(v, StandardCharsets.UTF_8.name())}"
            }
    }
}
