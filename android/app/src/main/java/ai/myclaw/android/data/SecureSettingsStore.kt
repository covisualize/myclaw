package ai.myclaw.android.data

import ai.myclaw.android.model.EngineMode
import ai.myclaw.android.model.LicenseNotice
import ai.myclaw.android.model.ProviderKind
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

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

    var anthropicApiKey: String
        get() = prefs.getString("anthropic_api_key", "") ?: ""
        set(value) = prefs.edit().putString("anthropic_api_key", value.trim()).apply()

    var openaiApiKey: String
        get() = prefs.getString("openai_api_key", "") ?: ""
        set(value) = prefs.edit().putString("openai_api_key", value.trim()).apply()

    var openrouterApiKey: String
        get() = prefs.getString("openrouter_api_key", "") ?: ""
        set(value) = prefs.edit().putString("openrouter_api_key", value.trim()).apply()

    var geminiApiKey: String
        get() = prefs.getString("gemini_api_key", "") ?: ""
        set(value) = prefs.edit().putString("gemini_api_key", value.trim()).apply()

    var ollamaBaseUrl: String
        get() = prefs.getString("ollama_base_url", "http://192.168.1.10:11434/v1") ?: "http://192.168.1.10:11434/v1"
        set(value) = prefs.edit().putString("ollama_base_url", value.trim()).apply()

    var braveApiKey: String
        get() = prefs.getString("brave_api_key", "") ?: ""
        set(value) = prefs.edit().putString("brave_api_key", value.trim()).apply()

    var mcpHttpUrl: String
        get() = prefs.getString("mcp_http_url", "") ?: ""
        set(value) = prefs.edit().putString("mcp_http_url", value.trim()).apply()

    var gatewayWsUrl: String
        get() = prefs.getString("gateway_ws_url", "ws://10.0.2.2:18789/ws") ?: "ws://10.0.2.2:18789/ws"
        set(value) = prefs.edit().putString("gateway_ws_url", value.trim()).apply()

    var ttsEnabled: Boolean
        get() = prefs.getBoolean("tts_enabled", false)
        set(value) = prefs.edit().putBoolean("tts_enabled", value).apply()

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
}
