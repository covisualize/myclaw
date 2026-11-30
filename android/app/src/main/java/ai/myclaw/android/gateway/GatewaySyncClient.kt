package ai.myclaw.android.gateway

import ai.myclaw.android.model.ApprovalDecision
import ai.myclaw.android.model.ChatMessage
import ai.myclaw.android.model.ChatModelOption
import ai.myclaw.android.model.ChatModelPicker
import ai.myclaw.android.model.PendingApproval
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GatewaySyncClient {
    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _statusDetail = MutableStateFlow("Disconnected")
    val statusDetail: StateFlow<String> = _statusDetail.asStateFlow()

    private val _remoteMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val remoteMessages: StateFlow<List<ChatMessage>> = _remoteMessages.asStateFlow()

    private val _remoteApprovals = MutableStateFlow<List<PendingApproval>>(emptyList())
    val remoteApprovals: StateFlow<List<PendingApproval>> = _remoteApprovals.asStateFlow()

    private val _modelPicker = MutableStateFlow<ChatModelPicker?>(null)
    val modelPicker: StateFlow<ChatModelPicker?> = _modelPicker.asStateFlow()

    private var awaitingInitialHistory = true
    private var gatewayIdentity: String? = null
    private var remoteSessionId: String? = null

    @Synchronized
    fun connect(wsUrl: String, token: String = "") {
        disconnect()
        awaitingInitialHistory = true
        val clean = wsUrl.trim()
        if (clean.isBlank()) {
            _statusDetail.value = "Empty Gateway URL"
            return
        }
        if (token.isNotBlank() && !clean.startsWith("wss://", ignoreCase = true)) {
            _statusDetail.value = "A gateway token requires a wss:// URL"
            return
        }
        if (gatewayIdentity != clean) {
            gatewayIdentity = clean
            remoteSessionId = null
            _remoteMessages.value = emptyList()
            _remoteApprovals.value = emptyList()
        }
        _statusDetail.value = "Connecting to gateway…"
        val req = runCatching {
            Request.Builder().url(clean).apply {
                if (token.isNotBlank()) header("Authorization", "Bearer ${token.trim()}")
            }.build()
        }.getOrElse {
            _statusDetail.value = "Invalid gateway URL"
            return
        }

        ws = http.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    synchronized(this@GatewaySyncClient) {
                        if (ws !== webSocket) return
                        _connected.value = true
                        _statusDetail.value = "Connected"
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    synchronized(this@GatewaySyncClient) {
                        if (ws === webSocket) runCatching { handlePacket(JSONObject(text)) }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    synchronized(this@GatewaySyncClient) {
                        if (ws !== webSocket) return
                        _connected.value = false
                        _modelPicker.value = null
                        _statusDetail.value = "Closed ($code)"
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    synchronized(this@GatewaySyncClient) {
                        if (ws !== webSocket) return
                        _connected.value = false
                        _modelPicker.value = null
                        _statusDetail.value = "Connection failed" + (response?.let { " (HTTP ${it.code})" } ?: "")
                    }
                }
            }
        )
    }

    @Synchronized
    fun disconnect() {
        val previous = ws
        ws = null
        previous?.close(1000, "client disconnect")
        _connected.value = false
        _modelPicker.value = null
        _statusDetail.value = "Disconnected"
    }

    @Synchronized
    fun sendChat(text: String): Boolean {
        val socket = ws ?: return false
        val id = remoteSessionId ?: return false
        if (!_connected.value || _modelPicker.value?.changing == true) return false
        val pkt = JSONObject().put("type", "chat.send").put("text", text).put("sessionId", id)
        if (!socket.send(pkt.toString())) return false
        val current = _remoteMessages.value
        _remoteMessages.value = current + ChatMessage(
            id = "local_${System.nanoTime()}", sessionId = id, seq = current.size + 1,
            role = "user", content = text
        )
        return true
    }

    @Synchronized
    fun selectModel(modelId: String): Boolean {
        val socket = ws ?: return false
        val state = _modelPicker.value ?: return false
        if (!_connected.value || state.changing || state.options.none { it.id == modelId }) return false
        if (state.selectedId == modelId) return true
        val queued = socket.send(JSONObject().put("type", "model.select").put("modelId", modelId).toString())
        if (queued) _modelPicker.value = state.copy(changing = true)
        return queued
    }

    private fun updateModelPicker(json: JSONObject?, acknowledge: Boolean = false) {
        if (json == null) return
        val choices = json.optJSONArray("options") ?: return
        val options = (0 until choices.length()).mapNotNull { i ->
            val model = choices.optJSONObject(i) ?: return@mapNotNull null
            val id = model.optString("id")
            if (id.isBlank()) null else ChatModelOption(id, model.optString("label", id))
        }
        val selectedId = json.optString("selectedId")
        _modelPicker.value = ChatModelPicker(selectedId, json.optString("label", selectedId), options,
            changing = !acknowledge && _modelPicker.value?.changing == true)
    }

    fun resolveRemoteApproval(approvalId: String, decision: ApprovalDecision) {
        val pkt = JSONObject()
            .put("type", "approval.resolve")
            .put("approvalId", approvalId)
            .put("decision", decision.wire)
        ws?.send(pkt.toString())
    }

    private fun handlePacket(pkt: JSONObject) {
        when (pkt.optString("type")) {
            "gateway.snapshot" -> {
                val state = pkt.optJSONObject("state") ?: return
                val stableId = state.optString("defaultSessionId").takeIf { it.isNotBlank() }
                if (stableId != null && remoteSessionId != stableId) {
                    remoteSessionId = stableId
                    awaitingInitialHistory = true
                    _remoteMessages.value = emptyList()
                }
                remoteSessionId?.let { id ->
                    if (awaitingInitialHistory) {
                        ws?.send(JSONObject().put("type", "session.watch").put("sessionId", id).toString())
                        awaitingInitialHistory = false
                    }
                }
                updateModelPicker(state.optJSONObject("modelPicker"))
                val aprArr = state.optJSONArray("pendingApprovals")
                if (aprArr != null) {
                    val list = mutableListOf<PendingApproval>()
                    for (i in 0 until aprArr.length()) {
                        val a = aprArr.getJSONObject(i)
                        if (a.optString("sessionId") != remoteSessionId) continue
                        list += PendingApproval(
                            id = a.optString("id"),
                            source = "gateway",
                            toolOrCommand = a.optString("command"),
                            summary = a.optString("reason", "Remote Gateway shell command"),
                            ruleKey = a.optString("suggestedPrefix", "")
                        )
                    }
                    _remoteApprovals.value = list
                }
            }

            "approval.requested" -> {
                val r = pkt.optJSONObject("request") ?: return
                if (r.optString("sessionId") != remoteSessionId) return
                val item = PendingApproval(
                    id = r.optString("id"),
                    source = "gateway",
                    toolOrCommand = r.optString("command"),
                    summary = r.optString("reason", "Remote Gateway shell command"),
                    ruleKey = r.optString("suggestedPrefix", "")
                )
                _remoteApprovals.value = (_remoteApprovals.value.filterNot { it.id == item.id } + item)
            }

            "approval.resolved" -> {
                val id = pkt.optString("id")
                _remoteApprovals.value = _remoteApprovals.value.filterNot { it.id == id }
            }

            "model.changed" -> {
                if (pkt.optString("sessionId") == remoteSessionId) updateModelPicker(pkt.optJSONObject("modelPicker"), acknowledge = true)
            }
            "gateway.error" -> {
                _modelPicker.value = _modelPicker.value?.copy(changing = false)
                _statusDetail.value = pkt.optString("error", "Gateway request failed")
            }
            "gateway.notice" -> _statusDetail.value = pkt.optString("message", "Gateway notice")
            "chat.completed", "session.history" -> {
                if (pkt.optString("sessionId") != remoteSessionId) return
                updateModelPicker(pkt.optJSONObject("modelPicker"))
                val arr = pkt.optJSONArray("messages") ?: return
                val msgs = mutableListOf<ChatMessage>()
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    msgs += ChatMessage(
                        id = m.optString("id", "m_$i"),
                        sessionId = m.optString("sessionId", "default"),
                        seq = m.optInt("seq", i + 1),
                        role = m.optString("role", "assistant"),
                        content = m.optString("content", ""),
                        toolName = if (m.isNull("toolName")) null else m.optString("toolName")
                    )
                }
                _remoteMessages.value = msgs
            }
        }
    }
}
