package ai.myclaw.android.ui

import ai.myclaw.android.AppContainer
import ai.myclaw.android.model.ApprovalDecision
import ai.myclaw.android.model.ChatMessage
import ai.myclaw.android.model.CronJobRecord
import ai.myclaw.android.model.EngineMode
import ai.myclaw.android.model.LicenseNotice
import ai.myclaw.android.model.MemoryRecord
import ai.myclaw.android.model.PendingApproval
import ai.myclaw.android.model.ProviderKind
import ai.myclaw.android.model.SessionRecord
import ai.myclaw.android.model.SessionSearchHit
import ai.myclaw.android.model.SkillDoc
import ai.myclaw.android.model.SubagentRunRecord
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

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
    val ttsEnabled: Boolean = false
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

    init {
        refreshAll()
        if (container.settings.engineMode == EngineMode.GATEWAY_BRIDGE) {
            container.gatewayClient.connect(container.settings.gatewayWsUrl)
        }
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
                ttsEnabled = container.settings.ttsEnabled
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

    fun saveSettings(
        engineMode: EngineMode,
        provider: ProviderKind,
        model: String,
        anthropicKey: String,
        openaiKey: String,
        geminiKey: String,
        openrouterKey: String,
        ollamaUrl: String,
        braveKey: String,
        mcpUrl: String,
        gatewayUrl: String,
        ttsEnabled: Boolean
    ) {
        container.settings.engineMode = engineMode
        container.settings.providerKind = provider
        container.settings.modelName = model
        container.settings.anthropicApiKey = anthropicKey
        container.settings.openaiApiKey = openaiKey
        container.settings.geminiApiKey = geminiKey
        container.settings.openrouterApiKey = openrouterKey
        container.settings.ollamaBaseUrl = ollamaUrl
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
