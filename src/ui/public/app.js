const state = {
  snapshot: null,
  activeSessionId: null,
  messages: [],
  pendingApprovals: new Map(),
  ws: null
};

const $ = (id) => document.getElementById(id);

function connectWebSocket() {
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  const ws = new WebSocket(`${proto}//${location.host}/ws`);
  state.ws = ws;

  ws.addEventListener("open", () => {
    $("wsDot").classList.add("online");
    $("wsStatusText").textContent = "Gateway Connected";
    if (state.activeSessionId) loadSessionMessages(state.activeSessionId);
  });

  ws.addEventListener("close", () => {
    $("wsDot").classList.remove("online");
    $("wsStatusText").textContent = "Reconnecting…";
    setTimeout(connectWebSocket, 2000);
  });

  ws.addEventListener("message", (ev) => {
    const pkt = JSON.parse(ev.data);
    if (pkt.type === "gateway.snapshot") {
      state.snapshot = pkt.state;
      state.pendingApprovals.clear();
      for (const req of pkt.state.pendingApprovals || []) {
        state.pendingApprovals.set(req.id, req);
      }
      if (!state.activeSessionId && pkt.state.sessions?.length) {
        state.activeSessionId = pkt.state.defaultSessionId || pkt.state.sessions[0].id;
        void loadSessionMessages(state.activeSessionId);
      }
      renderSnapshot();
      renderApprovals();
    } else if (pkt.type === "session.created") {
      state.activeSessionId = pkt.session.id;
      state.messages = [];
      renderChat();
    } else if (pkt.type === "chat.tool_start" && pkt.sessionId === state.activeSessionId) {
      const box = $("liveActivity");
      box.classList.remove("hidden");
      box.textContent = `⚙ Running tool ${pkt.toolName}(${JSON.stringify(pkt.args)})…`;
    } else if (pkt.type === "chat.tool_end" && pkt.sessionId === state.activeSessionId) {
      const box = $("liveActivity");
      box.textContent = `✓ ${pkt.toolName}: ${pkt.preview}`;
    } else if (pkt.type === "gateway.error" || pkt.type === "gateway.notice") {
      const box = $("liveActivity");
      box.classList.remove("hidden");
      box.textContent = pkt.error || pkt.message;
    } else if (pkt.type === "chat.completed" || pkt.type === "session.history") {
      $("liveActivity").classList.add("hidden");
      if (pkt.sessionId === state.activeSessionId) {
        state.messages = pkt.messages || [];
        renderChat();
      }
    } else if (pkt.type === "channel.outbound") {
      if (state.activeSessionId) {
        void loadSessionMessages(state.activeSessionId);
      }
    } else if (pkt.type === "approval.requested") {
      state.pendingApprovals.set(pkt.request.id, pkt.request);
      renderApprovals();
    } else if (pkt.type === "approval.resolved") {
      state.pendingApprovals.delete(pkt.id);
      renderApprovals();
    }
  });
}

function loadSessionMessages(sessionId) {
  if (state.ws?.readyState === WebSocket.OPEN) {
    state.ws.send(JSON.stringify({ type: "session.watch", sessionId }));
  }
  renderApprovals();
}

function renderApprovals() {
  const banner = $("approvalBanner");
  const list = Array.from(state.pendingApprovals.values()).filter(req => req.sessionId === state.activeSessionId);
  if (list.length === 0) {
    banner.classList.add("hidden");
    banner.innerHTML = "";
    return;
  }
  banner.classList.remove("hidden");
  banner.innerHTML = list
    .map(
      (req) => `
      <div class="approval-card">
        <div>
          <strong>⚠️ Approval Required (${escapeHtml(req.id)})</strong> —
          <code>${escapeHtml(req.command)}</code>
          <span class="muted">(${escapeHtml(req.reason)})</span>
        </div>
        <div class="approval-actions">
          <button class="btn-primary" onclick="window.resolveApproval('${req.id}', 'allow_once')">Approve Once</button>
          <button class="chip-btn" onclick="window.resolveApproval('${req.id}', 'allow_prefix')">Always Allow "${escapeHtml(req.suggestedPrefix)}"</button>
          <button class="btn-danger" onclick="window.resolveApproval('${req.id}', 'deny')">Deny</button>
        </div>
      </div>`
    )
    .join("");
}

window.resolveApproval = (approvalId, decision) => {
  state.ws?.send(JSON.stringify({ type: "approval.resolve", approvalId, decision }));
};

function renderSnapshot() {
  const s = state.snapshot;
  if (!s) return;

  $("agentNameHeading").textContent = s.agentName || "MyClaw";
  $("modelBadge").textContent = `${s.provider}:${s.model} · ${s.approvalMode}`;

  // Sessions sidebar
  $("sessionList").innerHTML = (s.sessions || [])
    .map(
      (sess) => `
      <div class="session-item ${sess.id === state.activeSessionId ? "active" : ""}" data-sess="${sess.id}">
        <div>${escapeHtml(sess.title)}</div>
        <div class="meta">${escapeHtml(sess.channelId)} · ${sess.messageCount} msgs</div>
      </div>`
    )
    .join("");

  document.querySelectorAll(".session-item").forEach((el) => {
    el.addEventListener("click", () => {
      state.activeSessionId = el.dataset.sess;
      renderSnapshot();
      void loadSessionMessages(state.activeSessionId);
    });
  });

  const activeSess = (s.sessions || []).find((x) => x.id === state.activeSessionId);
  if (activeSess) {
    $("activeSessionTitle").textContent = activeSess.title;
    $("activeSessionMeta").textContent = `Session ${activeSess.id} · Channel ${activeSess.channelId} · Model ${activeSess.model}`;
  }

  // Memories
  $("memoriesList").innerHTML =
    (s.memories || [])
      .map(
        (m) => `
      <div class="item-box">
        <div class="row-top">
          <span class="badge">${escapeHtml(m.category)} · ★${m.importance}</span>
          <button class="btn-danger" onclick="window.deleteMemory('${m.id}')">Delete</button>
        </div>
        <div>${escapeHtml(m.content)}</div>
      </div>`
      )
      .join("") || '<div class="muted">No curated memories yet.</div>';

  // Skills & SOUL
  $("skillsList").innerHTML = (s.skills || [])
    .map(
      (sk) => `
      <div class="item-box">
        <div class="row-top">
          <strong>${escapeHtml(sk.name)}</strong>
          <span class="badge">v${sk.version} · ${escapeHtml(sk.origin)} · ${sk.usageCount} uses</span>
        </div>
        <div class="muted">${escapeHtml(sk.description)}</div>
      </div>`
    )
    .join("");

  if (document.activeElement !== $("soulEditor")) {
    $("soulEditor").value = s.soul || "";
  }

  // Cron Jobs
  $("cronList").innerHTML =
    (s.cronJobs || [])
      .map(
        (j) => `
      <div class="item-box">
        <div class="row-top">
          <strong>${escapeHtml(j.name)}</strong>
          <span class="badge ${j.enabled ? "ok" : ""}">${escapeHtml(j.schedule)}</span>
        </div>
        <div class="muted">${escapeHtml(j.prompt)}</div>
        <div class="muted small" style="margin-top:4px">Next: ${escapeHtml(j.nextRunAt)} ${j.lastStatus ? `· Last: ${escapeHtml(j.lastStatus)}` : ""}</div>
        <div style="display:flex; gap:6px; margin-top:6px">
          <button class="btn-mini" onclick="window.cronAction('run_now', '${j.id}')">Run Now</button>
          <button class="btn-mini" onclick="window.cronAction('toggle', '${j.id}', ${!j.enabled})">${j.enabled ? "Disable" : "Enable"}</button>
          <button class="btn-danger" onclick="window.cronAction('delete', '${j.id}')">Delete</button>
        </div>
      </div>`
      )
      .join("") || '<div class="muted">No scheduled automations yet.</div>';

  // Subagents
  $("subagentsList").innerHTML =
    (s.subagentRuns || [])
      .map(
        (r) => `
      <div class="item-box">
        <div class="row-top">
          <strong>${escapeHtml(r.role)}</strong>
          <span class="badge ${r.status === "completed" ? "ok" : ""}">${escapeHtml(r.status)} · ${r.durationMs}ms</span>
        </div>
        <div class="muted small">Task: ${escapeHtml(r.task)}</div>
        ${r.result ? `<div style="margin-top:4px; white-space:pre-wrap">${escapeHtml(r.result.slice(0, 320))}</div>` : ""}
      </div>`
      )
      .join("") || '<div class="muted">No subagent runs yet.</div>';

  // Channels & Tools
  $("channelsList").innerHTML = (s.channels || [])
    .map(
      (c) => `
      <div class="item-box">
        <div class="row-top">
          <strong>${escapeHtml(c.displayName)} (${escapeHtml(c.id)})</strong>
          <span class="badge ${c.connected ? "ok" : ""}">${c.connected ? "connected" : c.enabled ? "configured" : "disabled"}</span>
        </div>
        <div class="muted small">${escapeHtml(c.detail || "")}</div>
      </div>`
    )
    .join("");

  $("approvalRulesList").innerHTML =
    (s.approvalRules || [])
      .map((r) => `<div class="item-box"><code>${escapeHtml(r.prefix)}</code> <span class="muted small">by ${escapeHtml(r.createdBy)}</span></div>`)
      .join("") || '<div class="muted">No persistent prefix rules yet.</div>';

  $("mcpList").innerHTML =
    (s.mcpServers || [])
      .map(
        (m) => `
      <div class="item-box">
        <div class="row-top">
          <strong>MCP: ${escapeHtml(m.id)}</strong>
          <span class="badge ${m.status === "connected" ? "ok" : ""}">${escapeHtml(m.status)} (${m.toolCount} tools)</span>
        </div>
      </div>`
      )
      .join("") || '<div class="muted">No external MCP servers configured in config.json.</div>';

  $("toolsList").innerHTML = (s.tools || [])
    .map(
      (t) => `
      <div class="item-box">
        <strong><code>${escapeHtml(t.name)}</code></strong>
        <div class="muted small">${escapeHtml(t.description)}</div>
      </div>`
    )
    .join("");
}

function renderChat() {
  const container = $("chatMessages");
  if (!state.messages.length) {
    container.innerHTML = `<div class="msg assistant">👋 Welcome to <strong>MyClaw</strong>! Ask anything, run <code>/help</code>, or click one of the quick action chips above.</div>`;
    return;
  }
  container.innerHTML = state.messages
    .filter((m) => m.role !== "system" && (m.content || m.role === "tool"))
    .map((m) => {
      const label = m.role === "tool" ? `[Tool: ${m.toolName || "result"}]\n` : "";
      return `<div class="msg ${m.role}">${escapeHtml(label + m.content)}</div>`;
    })
    .join("");
  container.scrollTop = container.scrollHeight;
}

window.deleteMemory = async (id) => {
  await fetch(`/api/memories/${encodeURIComponent(id)}`, { method: "DELETE" });
};

window.cronAction = async (action, id, enabled) => {
  await fetch("/api/cron", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ action, id, enabled })
  });
};

// Navigation Tabs
document.querySelectorAll(".nav-btn").forEach((btn) => {
  btn.addEventListener("click", () => {
    document.querySelectorAll(".nav-btn").forEach((b) => b.classList.remove("active"));
    document.querySelectorAll(".tab-view").forEach((v) => v.classList.remove("active"));
    btn.classList.add("active");
    $(`tab-${btn.dataset.tab}`).classList.add("active");
  });
});

// Quick Prompt Chips
document.querySelectorAll(".chip-btn[data-prompt]").forEach((btn) => {
  btn.addEventListener("click", () => {
    sendChat(btn.dataset.prompt);
  });
});

$("newSessionBtn").addEventListener("click", () => {
  state.ws?.send(JSON.stringify({ type: "session.create", title: "New Conversation" }));
});

$("chatForm").addEventListener("submit", (e) => {
  e.preventDefault();
  const input = $("chatInput");
  const text = input.value.trim();
  if (!text) return;
  input.value = "";
  sendChat(text);
});

$("chatInput").addEventListener("keydown", (e) => {
  if (e.key === "Enter" && !e.shiftKey) {
    e.preventDefault();
    $("chatForm").requestSubmit();
  }
});

function sendChat(text) {
  state.messages.push({ role: "user", content: text });
  renderChat();
  state.ws?.send(
    JSON.stringify({
      type: "chat.send",
      sessionId: state.activeSessionId,
      text
    })
  );
}

$("ftsSearchBtn").addEventListener("click", async () => {
  const q = $("ftsQueryInput").value.trim();
  if (!q) return;
  const resp = await fetch(`/api/search?q=${encodeURIComponent(q)}`);
  const data = await resp.json();
  const sessHtml = (data.sessionHits || []).map(
    (h) => `<div class="item-box"><span class="badge">session:${escapeHtml(h.sessionTitle)}</span><div>${escapeHtml(h.snippet)}</div></div>`
  );
  const memHtml = (data.memoryHits || []).map(
    (m) => `<div class="item-box"><span class="badge">memory:${escapeHtml(m.category)}</span><div>${escapeHtml(m.content)}</div></div>`
  );
  $("ftsResults").innerHTML = [...memHtml, ...sessHtml].join("") || '<div class="muted">No FTS5 matches found.</div>';
});

$("memoryForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  await fetch("/api/memories", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      category: $("memCategory").value.trim(),
      importance: Number($("memImportance").value),
      content: $("memContent").value.trim()
    })
  });
  $("memContent").value = "";
});

$("skillForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  await fetch("/api/skills", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      name: $("skillName").value.trim(),
      description: $("skillDesc").value.trim(),
      body: $("skillBody").value.trim()
    })
  });
  $("skillName").value = "";
  $("skillDesc").value = "";
  $("skillBody").value = "";
});

$("saveSoulBtn").addEventListener("click", async () => {
  await fetch("/api/soul", {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ content: $("soulEditor").value })
  });
});

$("cronForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  await fetch("/api/cron", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      action: "create",
      name: $("cronName").value.trim(),
      schedule: $("cronSchedule").value.trim(),
      deliveryChannel: $("cronChannel").value,
      deliveryTarget: $("cronTarget").value.trim() || "default",
      prompt: $("cronPrompt").value.trim()
    })
  });
  $("cronName").value = "";
  $("cronPrompt").value = "";
});

$("subagentForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  await fetch("/api/subagents", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      sessionId: state.activeSessionId,
      tasks: [{ role: $("subRole").value.trim(), task: $("subTask").value.trim() }]
    })
  });
});

function escapeHtml(str) {
  return String(str ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

connectWebSocket();
