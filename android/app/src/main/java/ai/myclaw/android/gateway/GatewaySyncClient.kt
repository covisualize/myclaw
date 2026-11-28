package ai.myclaw.android.gateway

import ai.myclaw.android.model.ApprovalDecision
import ai.myclaw.android.model.ChatMessage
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
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _statusDetail = MutableStateFlow("Disconnected")
    val statusDetail: StateFlow<String> = _statusDetail.asStateFlow()

    private val _remoteMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val remoteMessages: StateFlow<List<ChatMessage>> = _remoteMessages.asStateFlow()

    private val _remoteApprovals = MutableStateFlow<List<PendingApproval>>(emptyList())
    val remoteApprovals: StateFlow<List<PendingApproval>> = _remoteApprovals.asStateFlow()

    private var remoteSessionId: String? = null

    fun connect(wsUrl: String) {
        disconnect()
        val clean = wsUrl.trim()
        if (clean.isBlank()) {
            _statusDetail.value = "Empty Gateway URL"
            return
        }
        _statusDetail.value = "Connecting to $clean…"
        val req = runCatching { Request.Builder().url(clean).build() }.getOrElse { err ->
            _statusDetail.value = "Invalid URL: ${err.message}"
            return
        }

        ws = http.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    _connected.value = true
                    _statusDetail.value = "Connected ($clean)"
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching { handlePacket(JSONObject(text)) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    _connected.value = false
                    _statusDetail.value = "Closed ($code)"
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    _connected.value = false
                    _statusDetail.value = "Error: ${t.message ?: t::class.simpleName}"
                }
            }
        )
    }

    fun disconnect() {
        ws?.close(1000, "client disconnect")
        ws = null
        _connected.value = false
        _statusDetail.value = "Disconnected"
    }

    fun sendChat(text: String) {
        val current = _remoteMessages.value.toMutableList()
        current += ChatMessage(
            id = "local_${System.currentTimeMillis()}",
            sessionId = remoteSessionId ?: "default",
            seq = current.size + 1,
            role = "user",
            content = text
        )
        _remoteMessages.value = current

        val pkt = JSONObject()
            .put("type", "chat.send")
            .put("text", text)
            .apply { if (remoteSessionId != null) put("sessionId", remoteSessionId) }
        ws?.send(pkt.toString())
    }

    fun resolveRemoteApproval(approvalId: String, decision: ApprovalDecision) {
        val pkt = JSONObject()
            .put("type", "approval.resolve")
            .put("approvalId", approvalId)
            .put("decision", decision.wire)
        ws?.send(pkt.toString())
        _remoteApprovals.value = _remoteApprovals.value.filterNot { it.id == approvalId }
    }

    private fun handlePacket(pkt: JSONObject) {
        when (pkt.optString("type")) {
            "gateway.snapshot" -> {
                val state = pkt.optJSONObject("state") ?: return
                val sessions = state.optJSONArray("sessions")
                if (sessions != null && sessions.length() > 0 && remoteSessionId == null) {
                    remoteSessionId = sessions.getJSONObject(0).optString("id")
                }
                val aprArr = state.optJSONArray("pendingApprovals")
                if (aprArr != null) {
                    val list = mutableListOf<PendingApproval>()
                    for (i in 0 until aprArr.length()) {
                        val a = aprArr.getJSONObject(i)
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

            "chat.completed" -> {
                remoteSessionId = pkt.optString("sessionId", remoteSessionId ?: "default")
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
