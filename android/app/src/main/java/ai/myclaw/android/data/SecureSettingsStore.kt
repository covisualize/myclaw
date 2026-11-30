package ai.myclaw.android.data

import ai.myclaw.android.model.AuthMode
import ai.myclaw.android.model.EngineMode
import ai.myclaw.android.model.LicenseNotice
import ai.myclaw.android.model.OAuthCredentialRecord
import ai.myclaw.android.model.ProviderKind
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject

class SecureSettingsStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = createEncryptedPrefs(appContext)

    var agentName: String
        get() = prefs.getString("agent_name", "MyClaw") ?: "MyClaw"
        set(value) = prefs.edit().putString("agent_name", value.trim().ifBlank { "MyClaw" }).apply()

    var engineMode: EngineMode
        get() = runCatching {
            EngineMode.valueOf(prefs.getString("engine_mode", EngineMode.ON_DEVICE.name)!!)
        }.getOrDefault(EngineMode.ON_DEVICE)
        set(value) = prefs.edit().putString("engine_mode", value.name).apply()

    var providerKind: ProviderKind
        get() = ProviderKind.fromId(prefs.getString("provider_kind", ProviderKind.AUTO.id))
        set(value) = prefs.edit().putString("provider_kind", value.id).apply()

    var modelName: String
        get() = prefs.getString("model_name", "gpt-4o-mini") ?: "gpt-4o-mini"
        set(value) = prefs.edit().putString("model_name", value.trim().ifBlank { "gpt-4o-mini" }).apply()

    fun selectChatModel(provider: ProviderKind, model: String) {
        prefs.edit().putString("provider_kind", provider.id).putString("model_name", model).apply()
    }

    var anthropicApiKey: String
        get() = prefs.getString("anthropic_api_key", "") ?: ""
        set(value) = prefs.edit().putString("anthropic_api_key", value.trim()).apply()

    var anthropicSetupToken: String
        get() = prefs.getString("anthropic_setup_token", "") ?: ""
        set(value) = prefs.edit().putString("anthropic_setup_token", value.trim()).apply()

    var openaiApiKey: String
        get() = prefs.getString("openai_api_key", "") ?: ""
        set(value) = prefs.edit().putString("openai_api_key", value.trim()).apply()

    var openrouterApiKey: String
        get() = prefs.getString("openrouter_api_key", "") ?: ""
        set(value) = prefs.edit().putString("openrouter_api_key", value.trim()).apply()

    var geminiApiKey: String
        get() = prefs.getString("gemini_api_key", "") ?: ""
        set(value) = prefs.edit().putString("gemini_api_key", value.trim()).apply()

    var googleCustomProjectId: String
        get() = prefs.getString("google_custom_project_id", "") ?: ""
        set(value) = prefs.edit().putString("google_custom_project_id", value.trim()).apply()

    var googleOAuthClientId: String
        get() = prefs.getString("google_oauth_client_id", "") ?: ""
        set(value) = prefs.edit().putString("google_oauth_client_id", value.trim()).apply()

    var googleOAuthClientSecret: String
        get() = prefs.getString("google_oauth_client_secret", "") ?: ""
        set(value) = prefs.edit().putString("google_oauth_client_secret", value.trim()).apply()

    var ollamaBaseUrl: String
        get() = prefs.getString("ollama_base_url", "http://192.168.1.10:11434/v1") ?: "http://192.168.1.10:11434/v1"
        set(value) = prefs.edit().putString("ollama_base_url", value.trim()).apply()

    fun hasConfiguredOllamaLan(): Boolean = prefs.contains("ollama_base_url") && ollamaBaseUrl.isNotBlank()

    var ollamaCloudApiKey: String
        get() = prefs.getString("ollama_cloud_api_key", "") ?: ""
        set(value) = prefs.edit().putString("ollama_cloud_api_key", value.trim()).apply()

    var braveApiKey: String
        get() = prefs.getString("brave_api_key", "") ?: ""
        set(value) = prefs.edit().putString("brave_api_key", value.trim()).apply()

    var mcpHttpUrl: String
        get() = prefs.getString("mcp_http_url", "") ?: ""
        set(value) = prefs.edit().putString("mcp_http_url", value.trim()).apply()

    var gatewayWsUrl: String
        get() = prefs.getString("gateway_ws_url", "ws://10.0.2.2:18789/ws") ?: "ws://10.0.2.2:18789/ws"
        set(value) = prefs.edit().putString("gateway_ws_url", value.trim()).apply()

    var gatewayToken: String
        get() = prefs.getString("gateway_token", "") ?: ""
        set(value) = prefs.edit().putString("gateway_token", value.trim()).apply()

    var ttsEnabled: Boolean
        get() = prefs.getBoolean("tts_enabled", false)
        set(value) = prefs.edit().putBoolean("tts_enabled", value).apply()

    fun getAuthMode(provider: ProviderKind): AuthMode {
        if (!provider.supportsSubscription) return AuthMode.API_KEY
        val stored = prefs.getString("auth_mode_${provider.id}", null)
        if (stored != null) return AuthMode.fromId(stored)
        // Auto-select SUBSCRIPTION when a subscription credential is already present and no API key is set.
        if (hasSubscriptionCredential(provider) && !hasApiKeyCredential(provider)) {
            return AuthMode.SUBSCRIPTION
        }
        return AuthMode.API_KEY
    }

    fun setAuthMode(provider: ProviderKind, mode: AuthMode) {
        prefs.edit().putString("auth_mode_${provider.id}", mode.id).apply()
    }

    fun getOAuthCredential(provider: ProviderKind): OAuthCredentialRecord? {
        val raw = prefs.getString("oauth_cred_${provider.id}", null)?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val access = obj.optString("accessToken", "").trim()
            if (access.isEmpty()) return null
            OAuthCredentialRecord(
                provider = provider,
                accessToken = access,
                refreshToken = obj.optString("refreshToken", "").trim(),
                expiresAtMs = obj.optLong("expiresAtMs", 0L),
                accountId = obj.optString("accountId", "").trim(),
                email = obj.optString("email", "").trim(),
                projectId = obj.optString("projectId", "").trim()
            )
        }.getOrNull()
    }

    fun saveOAuthCredential(record: OAuthCredentialRecord) {
        val json = JSONObject()
            .put("accessToken", record.accessToken.trim())
            .put("refreshToken", record.refreshToken.trim())
            .put("expiresAtMs", record.expiresAtMs)
            .put("accountId", record.accountId.trim())
            .put("email", record.email.trim())
            .put("projectId", record.projectId.trim())
        prefs.edit()
            .putString("oauth_cred_${record.provider.id}", json.toString())
            .putString("auth_mode_${record.provider.id}", AuthMode.SUBSCRIPTION.id)
            .apply()
    }

    fun clearSubscription(provider: ProviderKind) {
        val editor = prefs.edit().remove("oauth_cred_${provider.id}")
        when (provider) {
            ProviderKind.ANTHROPIC -> editor.remove("anthropic_setup_token")
            ProviderKind.OLLAMA -> editor.remove("ollama_cloud_api_key")
            else -> {}
        }
        editor.apply()
    }

    fun hasSubscriptionCredential(provider: ProviderKind): Boolean = when (provider) {
        ProviderKind.ANTHROPIC ->
            getOAuthCredential(ProviderKind.ANTHROPIC) != null ||
                anthropicSetupToken.isNotBlank() ||
                isLikelyAnthropicOAuthToken(anthropicApiKey)
        ProviderKind.OPENAI -> getOAuthCredential(ProviderKind.OPENAI) != null
        ProviderKind.GEMINI -> getOAuthCredential(ProviderKind.GEMINI) != null
        ProviderKind.OLLAMA -> ollamaCloudApiKey.isNotBlank()
        else -> false
    }

    fun hasApiKeyCredential(provider: ProviderKind): Boolean = when (provider) {
        ProviderKind.ANTHROPIC -> anthropicApiKey.isNotBlank() && !isLikelyAnthropicOAuthToken(anthropicApiKey)
        ProviderKind.OPENAI -> openaiApiKey.isNotBlank()
        ProviderKind.GEMINI -> geminiApiKey.isNotBlank()
        ProviderKind.OPENROUTER -> openrouterApiKey.isNotBlank()
        ProviderKind.OLLAMA -> ollamaBaseUrl.isNotBlank()
        else -> false
    }

    fun subscriptionSummary(provider: ProviderKind): String? = when (provider) {
        ProviderKind.ANTHROPIC -> {
            val oauth = getOAuthCredential(ProviderKind.ANTHROPIC)
            when {
                oauth != null -> buildString {
                    append("Claude Pro/Max OAuth connected")
                    if (oauth.email.isNotBlank()) append(" (${oauth.email})")
                }
                anthropicSetupToken.isNotBlank() -> "Claude setup-token saved (${maskSecret(anthropicSetupToken)})"
                isLikelyAnthropicOAuthToken(anthropicApiKey) -> "Claude setup-token detected (${maskSecret(anthropicApiKey)})"
                else -> null
            }
        }
        ProviderKind.OPENAI -> getOAuthCredential(ProviderKind.OPENAI)?.let { cred ->
            buildString {
                append("ChatGPT Subscription connected")
                val label = cred.email.ifBlank { cred.accountId.take(12) }
                if (label.isNotBlank()) append(" ($label)")
            }
        }
        ProviderKind.GEMINI -> getOAuthCredential(ProviderKind.GEMINI)?.let { cred ->
            buildString {
                append("Google Gemini OAuth connected")
                val proj = googleCustomProjectId.ifBlank { cred.projectId }
                val details = listOfNotNull(
                    cred.email.takeIf { it.isNotBlank() },
                    proj.takeIf { it.isNotBlank() }?.let { "proj:$it" }
                ).joinToString(" · ")
                if (details.isNotBlank()) append(" ($details)")
            }
        }
        ProviderKind.OLLAMA -> ollamaCloudApiKey.takeIf { it.isNotBlank() }?.let {
            "Ollama Cloud Subscription active (${maskSecret(it)})"
        }
        else -> null
    }

    fun loadThirdPartyLicenses(): List<LicenseNotice> {
        val files = runCatching { appContext.assets.list("licenses")?.toList().orEmpty() }.getOrDefault(emptyList())
        return files
            .filter { it.endsWith(".txt", ignoreCase = true) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.removeSuffix(".txt") })
            .mapNotNull { fileName ->
                runCatching {
                    val text = appContext.assets.open("licenses/$fileName").bufferedReader().use { it.readText() }
                    LicenseNotice(title = fileName.removeSuffix(".txt"), body = text)
                }.getOrNull()
            }
    }

    private fun createEncryptedPrefs(ctx: Context): SharedPreferences {
        return runCatching {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                ctx,
                "myclaw_secure_settings",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }.getOrElse {
            ctx.getSharedPreferences("myclaw_fallback_settings", Context.MODE_PRIVATE)
        }
    }

    companion object {
        fun isLikelyAnthropicOAuthToken(raw: String): Boolean {
            val t = raw.trim()
            if (t.isEmpty() || t.startsWith("sk-ant-api")) return false
            return t.startsWith("sk-ant-") || t.startsWith("cc-") || t.startsWith("eyJ")
        }

        private fun maskSecret(secret: String): String {
            val clean = secret.trim()
            if (clean.length <= 10) return "••••"
            return "${clean.take(7)}…${clean.takeLast(4)}"
        }
    }
}
