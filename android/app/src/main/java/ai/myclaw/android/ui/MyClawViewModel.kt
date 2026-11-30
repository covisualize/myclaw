package ai.myclaw.android.ui

import ai.myclaw.android.AppContainer
import ai.myclaw.android.auth.LoopbackOAuthServer
import ai.myclaw.android.auth.OAuthKeepAliveService
import ai.myclaw.android.auth.SubscriptionAuthManager
import ai.myclaw.android.model.ApprovalDecision
import ai.myclaw.android.model.AuthMode
import ai.myclaw.android.model.ChatMessage
import ai.myclaw.android.model.ChatModelPicker
import ai.myclaw.android.model.ChatModelOption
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
import kotlinx.coroutines.CancellationException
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
    val activeProvider: ProviderKind = ProviderKind.AUTO,
    val activeModelId: String = "",
    val chatModelPicker: ChatModelPicker? = null,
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
    val remoteModelPicker: StateFlow<ChatModelPicker?> = container.gatewayClient.modelPicker
    val remoteMessages: StateFlow<List<ChatMessage>> = container.gatewayClient.remoteMessages

    var onSpeakReply: ((String) -> Unit)? = null
    private var activeOAuthJob: Job? = null
    private var activeLoopbackServer: LoopbackOAuthServer? = null

    init {
        refreshAll()
        if (container.settings.engineMode == EngineMode.GATEWAY_BRIDGE) {
            container.gatewayClient.connect(container.settings.gatewayWsUrl, container.settings.gatewayToken)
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
                activeProvider = container.settings.providerKind,
                activeModelId = container.settings.modelName,
                chatModelPicker = localModelPicker(),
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

    private fun localModelPicker(): ChatModelPicker {
        val settings = container.settings
        val endpoint = container.llm.resolveEndpoint()
        val choices = ProviderKind.entries.filter { provider ->
            when (provider) {
                ProviderKind.AUTO -> false
                ProviderKind.LOCAL -> true
                ProviderKind.OLLAMA -> if (settings.getAuthMode(provider) == AuthMode.SUBSCRIPTION)
                    settings.hasSubscriptionCredential(provider)
                else provider == endpoint.kind || settings.hasConfiguredOllamaLan()
                else -> if (settings.getAuthMode(provider) == AuthMode.SUBSCRIPTION)
                    settings.hasSubscriptionCredential(provider) else settings.hasApiKeyCredential(provider)
            }
        }.flatMap { provider ->
            val models = provider.recommendedModels(settings.getAuthMode(provider))
            val withCurrent = if (provider == endpoint.kind) listOf(endpoint.model) + models else models
            withCurrent.distinct().map { model ->
                val label = if (provider == ProviderKind.LOCAL) "Offline helper (no LLM)" else "$model · ${provider.label}"
                ChatModelOption(model, label, provider)
            }
        }
        val label = choices.firstOrNull { it.provider == endpoint.kind && it.id == endpoint.model }?.label
            ?: "${endpoint.model} · ${endpoint.kind.label}"
        return ChatModelPicker(endpoint.model, label, choices)
    }

    fun selectChatModel(option: ChatModelOption) {
        if (container.settings.engineMode == EngineMode.GATEWAY_BRIDGE) {
            container.gatewayClient.selectModel(option.id)
            return
        }
        if (_ui.value.isBusy || option !in localModelPicker().options) return
        val provider = option.provider ?: return
        container.settings.selectChatModel(provider, option.id)
        _ui.value = _ui.value.copy(
            chatModelPicker = localModelPicker(),
            activeProvider = provider,
            activeModelId = option.id,
            activeModelLabel = container.llm.resolveActiveLabel()
        )
    }

    fun sendUserMessage(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false

        if (container.settings.engineMode == EngineMode.GATEWAY_BRIDGE) {
            if (!container.gatewayClient.sendChat(clean)) {
                _ui.value = _ui.value.copy(liveActivity = if (remoteModelPicker.value?.changing == true) "Wait for the gateway to confirm the model change."
                    else "Gateway disconnected or not ready. Reconnect or select On-Device mode explicitly.")
                return false
            }
            _ui.value = _ui.value.copy(liveActivity = null)
            return true
        }

        val sessId = _ui.value.activeSessionId
        _ui.value = _ui.value.copy(isBusy = true, liveActivity = "Thinking…")
        viewModelScope.launch {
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
        return true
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
        activeLoopbackServer?.close()
        activeLoopbackServer = null
        activeOAuthJob?.cancel()
        activeOAuthJob = null
        OAuthKeepAliveService.stop(container.appContext)
        _ui.value = _ui.value.copy(
            subscription = _ui.value.subscription.copy(
                openAiDevicePrompt = null,
                activePkce = null,
                isBusy = false,
                statusMessage = null
            )
        )
    }

    /**
     * Automatically selects the newly authenticated provider + valid default model in encrypted
     * settings so the user can switch straight to Chat without tapping a separate Save button.
     */
    private fun activateConnectedProvider(provider: ProviderKind, authMode: AuthMode) {
        container.settings.providerKind = provider
        if (provider.supportsSubscription) {
            container.settings.setAuthMode(provider, authMode)
        }
        val recommended = provider.recommendedModels(authMode)
        if (recommended.isNotEmpty() && container.settings.modelName !in recommended) {
            container.settings.modelName = recommended.first()
        }
    }

    /**
     * Unified browser OAuth PKCE launcher:
     * 1. Closes any prior listener & starts [OAuthKeepAliveService] so Android won't freeze us
     *    while the user signs in or switches to an authenticator app for 2FA.
     * 2. Binds [LoopbackOAuthServer] on `127.0.0.1` + `::1` BEFORE launching the browser tab.
     * 3. Opens the authorize URL in Chrome Custom Tabs (falling back to default browser).
     * 4. Awaits callback (or manual paste via [completePkceSignIn]) and exchanges the token.
     */
    private fun launchBrowserPkceFlow(
        provider: ProviderKind,
        port: Int,
        callbackPath: String,
        preparingStatus: String,
        waitingStatus: String,
        buildSession: () -> PkceSessionState,
        onOpenBrowser: (String) -> Result<Unit>
    ) {
        activeLoopbackServer?.close()
        activeLoopbackServer = null
        activeOAuthJob?.cancel()

        activeOAuthJob = viewModelScope.launch {
            _ui.value = _ui.value.copy(
                subscription = _ui.value.subscription.copy(
                    openAiDevicePrompt = null,
                    activePkce = null,
                    isBusy = true,
                    statusMessage = preparingStatus,
                    errorMessage = null
                )
            )
            OAuthKeepAliveService.start(container.appContext, provider.label)
            var server: LoopbackOAuthServer? = null
            try {
                val (session, boundServer) = withContext(Dispatchers.IO) {
                    val created = buildSession()
                    val started = LoopbackOAuthServer.start(port = port, callbackPath = callbackPath)
                    created to started
                }
                server = boundServer
                activeLoopbackServer = boundServer

                _ui.value = _ui.value.copy(
                    subscription = _ui.value.subscription.copy(
                        openAiDevicePrompt = null,
                        activePkce = session,
                        isBusy = true,
                        statusMessage = waitingStatus,
                        errorMessage = null
                    )
                )

                onOpenBrowser(session.authorizeUrl).getOrThrow()

                val callbackUrl = withContext(Dispatchers.IO) {
                    boundServer.awaitCallbackUrl(timeoutMs = 180_000L)
                }
                boundServer.close()
                if (activeLoopbackServer === boundServer) activeLoopbackServer = null

                if (callbackUrl != null) {
                    withContext(Dispatchers.IO) {
                        completePkceInternal(callbackUrl, session)
                    }
                } else {
                    _ui.value = _ui.value.copy(
                        subscription = _ui.value.subscription.copy(
                            isBusy = false,
                            statusMessage = null,
                            errorMessage = "Browser sign-in timed out after 3 minutes. Tap Sign In to try again, or paste the callback URL below."
                        )
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                _ui.value = _ui.value.copy(
                    subscription = _ui.value.subscription.copy(
                        isBusy = false,
                        statusMessage = null,
                        errorMessage = err.message ?: "${provider.label} browser sign-in failed."
                    )
                )
            } finally {
                server?.close()
                if (activeLoopbackServer === server) activeLoopbackServer = null
                OAuthKeepAliveService.stop(container.appContext)
            }
        }
    }

    fun startOpenAiPkceSignIn(onOpenBrowser: (String) -> Result<Unit>) {
        launchBrowserPkceFlow(
            provider = ProviderKind.OPENAI,
            port = SubscriptionAuthManager.OPENAI_REDIRECT_PORT,
            callbackPath = SubscriptionAuthManager.OPENAI_CALLBACK_PATH,
            preparingStatus = "Opening ChatGPT sign-in in your browser…",
            waitingStatus = "Sign in with ChatGPT in the browser — MyClaw will connect automatically when you finish.",
            buildSession = { container.authManager.startOpenAiPkce() },
            onOpenBrowser = onOpenBrowser
        )
    }

    fun startOpenAiDeviceSignIn(onCodeReady: (OpenAiDeviceCodePrompt) -> Unit) {
        activeLoopbackServer?.close()
        activeLoopbackServer = null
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
            OAuthKeepAliveService.start(container.appContext, ProviderKind.OPENAI.label)
            try {
                val prompt = withContext(Dispatchers.IO) {
                    container.authManager.startOpenAiDeviceCode()
                }
                _ui.value = _ui.value.copy(
                    subscription = _ui.value.subscription.copy(
                        openAiDevicePrompt = prompt,
                        isBusy = true,
                        statusMessage = "Code ${prompt.userCode} copied — enter it in your browser, then return to MyClaw."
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
                        activateConnectedProvider(ProviderKind.OPENAI, AuthMode.SUBSCRIPTION)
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
                        errorMessage = "Device code expired before approval. Tap 'Sign in with ChatGPT in Browser' instead."
                    )
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                _ui.value = _ui.value.copy(
                    subscription = _ui.value.subscription.copy(
                        openAiDevicePrompt = null,
                        isBusy = false,
                        errorMessage = err.message ?: "OpenAI device sign-in failed."
                    )
                )
            } finally {
                OAuthKeepAliveService.stop(container.appContext)
            }
        }
    }

    fun saveOpenAiManualToken(accessToken: String, refreshToken: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.authManager.saveOpenAiManualToken(accessToken, refreshToken) }
                .onSuccess { rec ->
                    activateConnectedProvider(ProviderKind.OPENAI, AuthMode.SUBSCRIPTION)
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

    fun startAnthropicPkceSignIn(onOpenBrowser: (String) -> Result<Unit>) {
        launchBrowserPkceFlow(
            provider = ProviderKind.ANTHROPIC,
            port = SubscriptionAuthManager.ANTHROPIC_REDIRECT_PORT,
            callbackPath = SubscriptionAuthManager.ANTHROPIC_CALLBACK_PATH,
            preparingStatus = "Opening Claude sign-in in your browser…",
            waitingStatus = "Approve in Claude — MyClaw is listening on localhost:53692 to connect automatically (or paste the redirect URL below).",
            buildSession = { container.authManager.startAnthropicPkce() },
            onOpenBrowser = onOpenBrowser
        )
    }

    fun saveAnthropicSetupToken(token: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.authManager.saveAnthropicSetupToken(token) }
                .onSuccess {
                    activateConnectedProvider(ProviderKind.ANTHROPIC, AuthMode.SUBSCRIPTION)
                    _ui.value = _ui.value.copy(
                        subscription = readSubscriptionSnapshot().copy(
                            statusMessage = "Claude Pro/Max setup-token saved & activated!",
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
        onOpenBrowser: (String) -> Result<Unit>
    ) {
        if (clientId.isNotBlank()) {
            container.settings.googleOAuthClientId = clientId.trim()
            container.settings.googleOAuthClientSecret = clientSecret.trim()
        }
        launchBrowserPkceFlow(
            provider = ProviderKind.GEMINI,
            port = SubscriptionAuthManager.GOOGLE_REDIRECT_PORT,
            callbackPath = SubscriptionAuthManager.GOOGLE_CALLBACK_PATH,
            preparingStatus = "Preparing Google Gemini sign-in…",
            waitingStatus = "Sign in with Google in the browser — MyClaw will connect automatically when you approve.",
            buildSession = { container.authManager.startGooglePkce() },
            onOpenBrowser = onOpenBrowser
        )
    }

    fun saveGoogleManualToken(accessToken: String, projectId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { container.authManager.saveGoogleManualToken(accessToken, projectId) }
                .onSuccess { rec ->
                    activateConnectedProvider(ProviderKind.GEMINI, AuthMode.SUBSCRIPTION)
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

    fun startOpenRouterOAuth(onOpenBrowser: (String) -> Result<Unit>) {
        launchBrowserPkceFlow(
            provider = ProviderKind.OPENROUTER,
            port = SubscriptionAuthManager.OPENROUTER_REDIRECT_PORT,
            callbackPath = SubscriptionAuthManager.OPENROUTER_CALLBACK_PATH,
            preparingStatus = "Opening OpenRouter sign-in in your browser…",
            waitingStatus = "Approve in OpenRouter — MyClaw will provision and save your key automatically.",
            buildSession = { container.authManager.startOpenRouterPkce() },
            onOpenBrowser = onOpenBrowser
        )
    }

    fun saveOllamaCloudToken(rawToken: String) {
        val clean = rawToken.trim()
        if (clean.isEmpty()) {
            _ui.value = _ui.value.copy(
                subscription = _ui.value.subscription.copy(
                    errorMessage = "Sign in on ollama.com/settings/keys in the browser, copy your token, and paste it here."
                )
            )
            return
        }
        container.settings.ollamaCloudApiKey = clean
        activateConnectedProvider(ProviderKind.OLLAMA, AuthMode.SUBSCRIPTION)
        _ui.value = _ui.value.copy(
            subscription = readSubscriptionSnapshot().copy(
                statusMessage = "Connected Ollama Cloud Subscription!",
                errorMessage = null
            )
        )
        refreshAll()
    }

    fun completePkceSignIn(rawCodeOrUrl: String) {
        val trimmed = rawCodeOrUrl.trim()
        if (trimmed.isEmpty()) return
        val server = activeLoopbackServer
        if (server != null && !server.isClosed) {
            server.completeManually(trimmed)
            return
        }
        val session = _ui.value.subscription.activePkce ?: return
        activeOAuthJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            completePkceInternal(trimmed, session)
        }
    }

    fun handleOAuthReturnIntent(uriString: String) {
        if (uriString.contains("code=") || uriString.contains("error=")) {
            completePkceSignIn(uriString)
        } else {
            refreshAll()
        }
    }

    private fun completePkceInternal(rawCodeOrUrl: String, session: PkceSessionState) {
        _ui.value = _ui.value.copy(
            subscription = _ui.value.subscription.copy(
                isBusy = true,
                statusMessage = "Exchanging authorization code with ${session.provider.label}…",
                errorMessage = null
            )
        )
        runCatching {
            when (session.provider) {
                ProviderKind.OPENAI -> {
                    val rec = container.authManager.completeOpenAiPkce(rawCodeOrUrl, session)
                    activateConnectedProvider(ProviderKind.OPENAI, AuthMode.SUBSCRIPTION)
                    val label = rec.email.ifBlank { rec.accountId.take(10) }
                    "Connected ChatGPT Subscription ($label)!"
                }
                ProviderKind.ANTHROPIC -> {
                    val rec = container.authManager.completeAnthropicPkce(rawCodeOrUrl, session)
                    activateConnectedProvider(ProviderKind.ANTHROPIC, AuthMode.SUBSCRIPTION)
                    "Connected Claude Pro/Max Subscription${rec.email.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()}!"
                }
                ProviderKind.GEMINI -> {
                    val rec = container.authManager.completeGooglePkce(rawCodeOrUrl, session)
                    activateConnectedProvider(ProviderKind.GEMINI, AuthMode.SUBSCRIPTION)
                    val info = listOfNotNull(
                        rec.email.takeIf { it.isNotBlank() },
                        rec.projectId.takeIf { it.isNotBlank() }?.let { "project $it" }
                    ).joinToString(" · ")
                    "Connected Google Gemini Subscription${info.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()}!"
                }
                ProviderKind.OPENROUTER -> {
                    container.authManager.completeOpenRouterPkce(rawCodeOrUrl, session)
                    activateConnectedProvider(ProviderKind.OPENROUTER, AuthMode.API_KEY)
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
                    statusMessage = null,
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
        gatewayToken: String,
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
        container.settings.gatewayToken = gatewayToken
        container.settings.ttsEnabled = ttsEnabled

        if (engineMode == EngineMode.GATEWAY_BRIDGE) {
            container.gatewayClient.connect(gatewayUrl, gatewayToken)
        } else {
            container.gatewayClient.disconnect()
        }
        refreshAll()
    }

    override fun onCleared() {
        activeLoopbackServer?.close()
        activeLoopbackServer = null
        activeOAuthJob?.cancel()
        OAuthKeepAliveService.stop(container.appContext)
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
