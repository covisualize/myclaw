package ai.myclaw.android.ui

import ai.myclaw.android.AppContainer
import ai.myclaw.android.auth.SubscriptionAuthManager
import ai.myclaw.android.model.ApprovalDecision
import ai.myclaw.android.model.AuthMode
import ai.myclaw.android.model.ChatMessage
import ai.myclaw.android.model.CronJobRecord
import ai.myclaw.android.model.EngineMode
import ai.myclaw.android.model.LicenseNotice
import ai.myclaw.android.model.MemoryRecord
import ai.myclaw.android.model.OpenAiDeviceCodePrompt
import ai.myclaw.android.model.PendingApproval
import ai.myclaw.android.model.PkceSessionState
import ai.myclaw.android.model.ProviderKind
import ai.myclaw.android.model.SessionRecord
import ai.myclaw.android.model.SessionSearchHit
import ai.myclaw.android.model.SkillDoc
import ai.myclaw.android.model.SubagentRunRecord
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SubscriptionUiState(
    val authModes: Map<ProviderKind, AuthMode> = emptyMap(),
    val summaries: Map<ProviderKind, String> = emptyMap(),
    val openAiDevicePrompt: OpenAiDeviceCodePrompt? = null,
    val activePkce: PkceSessionState? = null,
    val isBusy: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

data class UiSnapshot(
    val agentName: String = "MyClaw",
    val engineMode: EngineMode = EngineMode.ON_DEVICE,
    val activeModelLabel: String = "local:local-on-device",
    val sessions: List<SessionRecord> = emptyList(),
    val activeSessionId: String = "",
    val messages: List<ChatMessage> = emptyList(),
    val isBusy: Boolean = false,
    val liveActivity: String? = null,
    val memories: List<MemoryRecord> = emptyList(),
    val ftsSessionHits: List<SessionSearchHit> = emptyList(),
    val ftsMemoryHits: List<MemoryRecord> = emptyList(),
    val skills: List<SkillDoc> = emptyList(),
    val soulContent: String = "",
    val cronJobs: List<CronJobRecord> = emptyList(),
    val subagents: List<SubagentRunRecord> = emptyList(),
    val licenses: List<LicenseNotice> = emptyList(),
    val ttsEnabled: Boolean = false,
    val subscription: SubscriptionUiState = SubscriptionUiState()
)

class MyClawViewModel(val container: AppContainer) : ViewModel() {

    private val _ui = MutableStateFlow(UiSnapshot())
    val ui: StateFlow<UiSnapshot> = _ui

    val allPendingApprovals: StateFlow<List<PendingApproval>> = combine(
        container.localApprovals,
        container.gatewayClient.remoteApprovals
    ) { local, remote -> local + remote }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val gatewayConnected: StateFlow<Boolean> = container.gatewayClient.connected
    val gatewayStatus: StateFlow<String> = container.gatewayClient.statusDetail
    val remoteMessages: StateFlow<List<ChatMessage>> = container.gatewayClient.remoteMessages

    var onSpeakReply: ((String) -> Unit)? = null
    private var activeOAuthJob: Job? = null

    init {
        refreshAll()
        if (container.settings.engineMode == EngineMode.GATEWAY_BRIDGE) {
            container.gatewayClient.connect(container.settings.gatewayWsUrl)
        }
    }

    private fun readSubscriptionSnapshot(): SubscriptionUiState {
        val modes = ProviderKind.entries
            .filter { it.supportsSubscription }
            .associateWith { container.settings.getAuthMode(it) }
        val summaries = ProviderKind.entries
            .mapNotNull { p -> container.settings.subscriptionSummary(p)?.let { p to it } }
            .toMap()
        return _ui.value.subscription.copy(
            authModes = modes,
            summaries = summaries
        )
    }

    fun refreshAll(selectSessionId: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val defaultSession = container.db.ensureDefaultSession(container.llm.resolveActiveLabel())
            val sessions = container.db.listSessions()
            val chosenId = selectSessionId
                ?: _ui.value.activeSessionId.takeIf { id -> sessions.any { it.id == id } }
                ?: defaultSession.id
            val msgs = container.db.getMessages(chosenId)
            _ui.value = _ui.value.copy(
                agentName = container.settings.agentName,
                engineMode = container.settings.engineMode,
                activeModelLabel = container.llm.resolveActiveLabel(),
                sessions = sessions,
                activeSessionId = chosenId,
                messages = msgs,
                memories = container.db.searchMemories(null, 30),
                skills = container.skills.listSkills(),
                soulContent = container.skills.readSoul(),
                cronJobs = container.db.listCronJobs(),
                subagents = container.db.listSubagentRuns(),
                licenses = container.settings.loadThirdPartyLicenses(),
                ttsEnabled = container.settings.ttsEnabled,
                subscription = readSubscriptionSnapshot()
            )
        }
    }

    fun createNewSession() {
        viewModelScope.launch(Dispatchers.IO) {
            val s = container.db.createSession("New Conversation", container.llm.resolveActiveLabel())
            refreshAll(selectSessionId = s.id)
        }
    }

    fun selectSession(id: String) {
        refreshAll(selectSessionId = id)
    }

    fun sendUserMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        if (container.settings.engineMode == EngineMode.GATEWAY_BRIDGE && container.gatewayClient.connected.value) {
            container.gatewayClient.sendChat(clean)
            return
        }

        val sessId = _ui.value.activeSessionId
        viewModelScope.launch {
            _ui.value = _ui.value.copy(isBusy = true, liveActivity = "Thinking…")
            container.tools.refreshMcpToolsIfConfigured()
            val outcome = container.runner.runTurn(
                sessionId = sessId,
                userMessage = clean,
                onToolActivity = { status ->
                    _ui.value = _ui.value.copy(liveActivity = status)
                }
            )
            _ui.value = _ui.value.copy(isBusy = false, liveActivity = null)
            refreshAll(selectSessionId = sessId)
            if (container.settings.ttsEnabled && outcome.finalResponse.isNotBlank()) {
                onSpeakReply?.invoke(outcome.finalResponse)
            }
        }
    }

    fun resolveApproval(req: PendingApproval, decision: ApprovalDecision) {
        if (req.source == "gateway") {
            container.gatewayClient.resolveRemoteApproval(req.id, decision)
        } else {
            container.resolveLocalApproval(req.id, decision)
        }
    }

    fun runFtsSearch(query: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val sHits = container.db.searchSessionsFts(query, 15)
            val mHits = container.db.searchMemories(query, 15)
            _ui.value = _ui.value.copy(ftsSessionHits = sHits, ftsMemoryHits = mHits)
        }
    }

    fun addMemory(category: String, content: String, importance: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            container.db.storeMemory(category, content, importance)
            refreshAll()
        }
    }

    fun deleteMemory(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            container.db.deleteMemory(id)
            refreshAll()
        }
    }

    fun saveSkill(name: String, description: String, body: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.skills.createOrUpdateSkill(name, description, body, "operator") }
            refreshAll()
        }
    }

    fun saveSoul(content: String) {
        viewModelScope.launch(Dispatchers.IO) {
            container.skills.writeSoul(content)
            refreshAll()
        }
    }

    fun createCronJob(name: String, intervalMinutes: Long, prompt: String) {
        viewModelScope.launch(Dispatchers.IO) {
            container.db.createCronJob(name, intervalMinutes, prompt)
            container.cronScheduler.syncAllJobs()
            refreshAll()
        }
    }

    fun toggleCronJob(id: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            container.db.setCronJobEnabled(id, enabled)
            container.cronScheduler.syncAllJobs()
            refreshAll()
        }
    }

    fun runCronNow(id: String) {
        container.cronScheduler.runNow(id)
    }

    fun deleteCronJob(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            container.db.deleteCronJob(id)
            container.cronScheduler.syncAllJobs()
            refreshAll()
        }
    }

    fun spawnSubagent(role: String, task: String) {
        val parent = _ui.value.activeSessionId
        viewModelScope.launch {
            _ui.value = _ui.value.copy(isBusy = true, liveActivity = "Running subagent ($role)…")
            container.runner.delegate(parent, listOf(role to task))
            _ui.value = _ui.value.copy(isBusy = false, liveActivity = null)
            refreshAll()
        }
    }

    // =========================================================================
    // Subscription Authentication Flows (OpenAI, Anthropic, Google, Ollama, OpenRouter)
    // =========================================================================

    fun setProviderAuthMode(provider: ProviderKind, mode: AuthMode) {
        container.settings.setAuthMode(provider, mode)
        refreshAll()
    }

    fun clearAuthFeedback() {
        _ui.value = _ui.value.copy(
            subscription = _ui.value.subscription.copy(statusMessage = null, errorMessage = null)
        )
    }

    fun cancelActiveOAuthFlow() {
        activeOAuthJob?.cancel()
        activeOAuthJob = null
        _ui.value = _ui.value.copy(
            subscription = _ui.value.subscription.copy(
                openAiDevicePrompt = null,
                activePkce = null,
                isBusy = false,
                statusMessage = null
            )
        )
    }

    fun startOpenAiDeviceSignIn(onCodeReady: (OpenAiDeviceCodePrompt) -> Unit) {
        activeOAuthJob?.cancel()
        activeOAuthJob = viewModelScope.launch {
            _ui.value = _ui.value.copy(
                subscription = _ui.value.subscription.copy(
                    isBusy = true,
                    errorMessage = null,
                    statusMessage = "Requesting ChatGPT device sign-in code…",
                    activePkce = null
                )
            )
            try {
                val prompt = withContext(Dispatchers.IO) {
                    container.authManager.startOpenAiDeviceCode()
                }
                _ui.value = _ui.value.copy(
                    subscription = _ui.value.subscription.copy(
                        openAiDevicePrompt = prompt,
                        isBusy = true,
                        statusMessage = "Enter code ${prompt.userCode} on OpenAI, then return to MyClaw — waiting for approval…"
                    )
                )
                onCodeReady(prompt)

                val deadlineMs = System.currentTimeMillis() + 10 * 60 * 1000L
                val intervalMs = (prompt.pollIntervalSeconds.coerceAtLeast(3) * 1000L)
                while (isActive && System.currentTimeMillis() < deadlineMs) {
                    delay(intervalMs)
                    val record = withContext(Dispatchers.IO) {
                        container.authManager.pollOpenAiDeviceCodeOnce(prompt)
                    }
                    if (record != null) {
                        if (container.settings.providerKind == ProviderKind.OPENAI || container.settings.providerKind == ProviderKind.AUTO) {
                            if (!container.settings.modelName.startsWith("gpt-5")) {
                                container.settings.modelName = "gpt-5.4"
                            }
                        }
                        _ui.value = _ui.value.copy(
                            subscription = readSubscriptionSnapshot().copy(
                                openAiDevicePrompt = null,
                                isBusy = false,
                                statusMessage = "Connected ChatGPT Subscription (${record.email.ifBlank { record.accountId.take(10) }})!",
                                errorMessage = null
                            )
                        )
                        refreshAll()
                        return@launch
                    }
                }
                _ui.value = _ui.value.copy(
                    subscription = _ui.value.subscription.copy(
                        openAiDevicePrompt = null,
                        isBusy = false,
                        errorMessage = "Device code expired before approval. Tap 'Sign in with ChatGPT' to try again."
                    )
                )
            } catch (err: Throwable) {
                if (!isActive) return@launch
                _ui.value = _ui.value.copy(
                    subscription = _ui.value.subscription.copy(
                        openAiDevicePrompt = null,
                        isBusy = false,
                        errorMessage = err.message ?: "OpenAI sign-in failed."
                    )
                )
            }
        }
    }

    fun saveOpenAiManualToken(accessToken: String, refreshToken: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.authManager.saveOpenAiManualToken(accessToken, refreshToken) }
                .onSuccess { rec ->
                    _ui.value = _ui.value.copy(
                        subscription = readSubscriptionSnapshot().copy(
                            statusMessage = "Saved ChatGPT Subscription token (${rec.accountId.take(10)}).",
                            errorMessage = null
                        )
                    )
                    refreshAll()
                }
                .onFailure { err ->
                    _ui.value = _ui.value.copy(
                        subscription = _ui.value.subscription.copy(
                            errorMessage = err.message ?: "Invalid ChatGPT token."
                        )
                    )
                }
        }
    }

    fun startAnthropicPkceSignIn(onOpenBrowser: (String) -> Unit) {
        activeOAuthJob?.cancel()
        val session = container.authManager.startAnthropicPkce()
        _ui.value = _ui.value.copy(
            subscription = _ui.value.subscription.copy(
                openAiDevicePrompt = null,
                activePkce = session,
                isBusy = false,
                statusMessage = "Approve in Claude, copy the code shown on screen, and paste it below.",
                errorMessage = null
            )
        )
        onOpenBrowser(session.authorizeUrl)
    }

    fun saveAnthropicSetupToken(token: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.authManager.saveAnthropicSetupToken(token) }
                .onSuccess {
                    _ui.value = _ui.value.copy(
                        subscription = readSubscriptionSnapshot().copy(
                            statusMessage = "Claude Pro/Max setup-token saved!",
                            errorMessage = null
                        )
                    )
                    refreshAll()
                }
                .onFailure { err ->
                    _ui.value = _ui.value.copy(
                        subscription = _ui.value.subscription.copy(
                            errorMessage = err.message ?: "Invalid Claude token."
                        )
                    )
                }
        }
    }

    fun startGoogleGeminiOAuth(
        clientId: String,
        clientSecret: String,
        onOpenBrowser: (String) -> Unit
    ) {
        activeOAuthJob?.cancel()
        container.settings.googleOAuthClientId = clientId
        container.settings.googleOAuthClientSecret = clientSecret
        val session = runCatching { container.authManager.startGooglePkce() }.getOrElse { err ->
            _ui.value = _ui.value.copy(
                subscription = _ui.value.subscription.copy(
                    isBusy = false,
                    errorMessage = err.message ?: "Enter your Google OAuth Client ID first."
                )
            )
            return
        }
        _ui.value = _ui.value.copy(
            subscription = _ui.value.subscription.copy(
                openAiDevicePrompt = null,
                activePkce = session,
                isBusy = true,
                statusMessage = "Approve in Google — MyClaw is listening on localhost:8085 (or paste the redirect URL below).",
                errorMessage = null
            )
        )
        activeOAuthJob = viewModelScope.launch(Dispatchers.IO) {
            // Start loopback listener before browser finishes redirect
            val redirectUrl = container.authManager.awaitLoopbackRedirectUrl(
                port = SubscriptionAuthManager.GOOGLE_REDIRECT_PORT,
                timeoutMs = 180_000
            )
            if (redirectUrl != null && isActive) {
                completePkceInternal(redirectUrl, session)
            }
        }
        onOpenBrowser(session.authorizeUrl)
    }

    fun saveGoogleManualToken(accessToken: String, projectId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.authManager.saveGoogleManualToken(accessToken, projectId) }
                .onSuccess { rec ->
                    _ui.value = _ui.value.copy(
                        subscription = readSubscriptionSnapshot().copy(
                            statusMessage = "Connected Google Gemini OAuth token${rec.projectId.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()}!",
                            errorMessage = null
                        )
                    )
                    refreshAll()
                }
                .onFailure { err ->
                    _ui.value = _ui.value.copy(
                        subscription = _ui.value.subscription.copy(
                            errorMessage = err.message ?: "Invalid Google OAuth token."
                        )
                    )
                }
        }
    }

    fun startOpenRouterOAuth(onOpenBrowser: (String) -> Unit) {
        activeOAuthJob?.cancel()
        val session = container.authManager.startOpenRouterPkce()
        _ui.value = _ui.value.copy(
            subscription = _ui.value.subscription.copy(
                openAiDevicePrompt = null,
                activePkce = session,
                isBusy = true,
                statusMessage = "Approve in OpenRouter — MyClaw is listening on localhost:3000 (or paste the callback URL below).",
                errorMessage = null
            )
        )
        activeOAuthJob = viewModelScope.launch(Dispatchers.IO) {
            val redirectUrl = container.authManager.awaitLoopbackRedirectUrl(
                port = SubscriptionAuthManager.OPENROUTER_REDIRECT_PORT,
                timeoutMs = 180_000
            )
            if (redirectUrl != null && isActive) {
                completePkceInternal(redirectUrl, session)
            }
        }
        onOpenBrowser(session.authorizeUrl)
    }

    fun completePkceSignIn(rawCodeOrUrl: String) {
        val session = _ui.value.subscription.activePkce ?: return
        activeOAuthJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            completePkceInternal(rawCodeOrUrl, session)
        }
    }

    private fun completePkceInternal(rawCodeOrUrl: String, session: PkceSessionState) {
        _ui.value = _ui.value.copy(
            subscription = _ui.value.subscription.copy(
                isBusy = true,
                statusMessage = "Exchanging authorization code…",
                errorMessage = null
            )
        )
        runCatching {
            when (session.provider) {
                ProviderKind.ANTHROPIC -> {
                    val rec = container.authManager.completeAnthropicPkce(rawCodeOrUrl, session)
                    "Connected Claude Pro/Max Subscription${rec.email.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()}!"
                }
                ProviderKind.GEMINI -> {
                    val rec = container.authManager.completeGooglePkce(rawCodeOrUrl, session)
                    val info = listOfNotNull(
                        rec.email.takeIf { it.isNotBlank() },
                        rec.projectId.takeIf { it.isNotBlank() }?.let { "project $it" }
                    ).joinToString(" · ")
                    "Connected Google Gemini Subscription${info.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()}!"
                }
                ProviderKind.OPENROUTER -> {
                    container.authManager.completeOpenRouterPkce(rawCodeOrUrl, session)
                    "OpenRouter account connected & key saved!"
                }
                else -> "Connected!"
            }
        }.onSuccess { message ->
            _ui.value = _ui.value.copy(
                subscription = readSubscriptionSnapshot().copy(
                    activePkce = null,
                    isBusy = false,
                    statusMessage = message,
                    errorMessage = null
                )
            )
            refreshAll()
        }.onFailure { err ->
            _ui.value = _ui.value.copy(
                subscription = _ui.value.subscription.copy(
                    isBusy = false,
                    errorMessage = err.message ?: "OAuth sign-in failed."
                )
            )
        }
    }

    fun signOutSubscription(provider: ProviderKind) {
        container.settings.clearSubscription(provider)
        _ui.value = _ui.value.copy(
            subscription = readSubscriptionSnapshot().copy(
                statusMessage = "Signed out of ${provider.label} subscription.",
                errorMessage = null
            )
        )
        refreshAll()
    }

    fun saveSettings(
        engineMode: EngineMode,
        provider: ProviderKind,
        model: String,
        anthropicKey: String,
        anthropicSetupToken: String,
        openaiKey: String,
        geminiKey: String,
        googleProjectId: String,
        googleOAuthClientId: String,
        googleOAuthClientSecret: String,
        openrouterKey: String,
        ollamaUrl: String,
        ollamaCloudKey: String,
        braveKey: String,
        mcpUrl: String,
        gatewayUrl: String,
        ttsEnabled: Boolean
    ) {
        container.settings.engineMode = engineMode
        container.settings.providerKind = provider
        container.settings.modelName = model
        container.settings.anthropicApiKey = anthropicKey
        container.settings.anthropicSetupToken = anthropicSetupToken
        container.settings.openaiApiKey = openaiKey
        container.settings.geminiApiKey = geminiKey
        container.settings.googleCustomProjectId = googleProjectId
        container.settings.googleOAuthClientId = googleOAuthClientId
        container.settings.googleOAuthClientSecret = googleOAuthClientSecret
        container.settings.openrouterApiKey = openrouterKey
        container.settings.ollamaBaseUrl = ollamaUrl
        container.settings.ollamaCloudApiKey = ollamaCloudKey
        container.settings.braveApiKey = braveKey
        container.settings.mcpHttpUrl = mcpUrl
        container.settings.gatewayWsUrl = gatewayUrl
        container.settings.ttsEnabled = ttsEnabled

        if (engineMode == EngineMode.GATEWAY_BRIDGE) {
            container.gatewayClient.connect(gatewayUrl)
        } else {
            container.gatewayClient.disconnect()
        }
        refreshAll()
    }

    override fun onCleared() {
        activeOAuthJob?.cancel()
        super.onCleared()
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return MyClawViewModel(container) as T
                }
            }
    }
}
