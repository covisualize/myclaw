package ai.myclaw.android.ui

import ai.myclaw.android.auth.OAuthBrowserLauncher
import ai.myclaw.android.auth.SubscriptionAuthManager
import ai.myclaw.android.model.ApprovalDecision
import ai.myclaw.android.model.AuthMode
import ai.myclaw.android.model.ChatMessage
import ai.myclaw.android.model.ChatModelOption
import ai.myclaw.android.model.ChatModelPicker
import ai.myclaw.android.model.EngineMode
import ai.myclaw.android.model.LicenseNotice
import ai.myclaw.android.model.PendingApproval
import ai.myclaw.android.model.ProviderKind
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val ClawColorScheme = darkColorScheme(
    primary = Color(0xFFFF5A36),
    onPrimary = Color.White,
    secondary = Color(0xFFFF8A65),
    background = Color(0xFF0B0F17),
    surface = Color(0xFF121826),
    surfaceVariant = Color(0xFF182132),
    onBackground = Color(0xFFE6EDF7),
    onSurface = Color(0xFFE6EDF7),
    onSurfaceVariant = Color(0xFF9AA8C0)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyClawApp(
    vm: MyClawViewModel,
    initialDraft: String,
    onConsumeInitialDraft: () -> Unit,
    onLaunchVoiceInput: ((String) -> Unit) -> Unit
) {
    val ui by vm.ui.collectAsState()
    val approvals by vm.allPendingApprovals.collectAsState()
    val gwConnected by vm.gatewayConnected.collectAsState()
    val gwStatus by vm.gatewayStatus.collectAsState()
    val remoteMsgs by vm.remoteMessages.collectAsState()
    val remoteModelPicker by vm.remoteModelPicker.collectAsState()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showSessionsSheet by remember { mutableStateOf(false) }
    var draftText by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(initialDraft) {
        if (initialDraft.isNotBlank()) {
            draftText = initialDraft
            selectedTab = 0
            onConsumeInitialDraft()
        }
    }

    MaterialTheme(colorScheme = ClawColorScheme) {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    title = {
                        Column {
                            Text(
                                text = "🦞 ${ui.agentName}",
                                fontWeight = FontWeight.Bold,
                                fontSize = 18.sp
                            )
                            val modeTag = if (ui.engineMode == EngineMode.GATEWAY_BRIDGE) {
                                if (gwConnected) "Gateway Connected" else gwStatus
                            } else {
                                ui.activeModelLabel
                            }
                            Text(
                                text = modeTag,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = { showSessionsSheet = true }) {
                            Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Sessions")
                        }
                        IconButton(onClick = { vm.createNewSession() }) {
                            Icon(Icons.Default.Add, contentDescription = "New Session")
                        }
                    }
                )
            },
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Default.Email, contentDescription = null) },
                        label = { Text("Chat") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Default.Info, contentDescription = null) },
                        label = { Text("Memory") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(Icons.Default.Star, contentDescription = null) },
                        label = { Text("Skills") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        icon = { Icon(Icons.Default.DateRange, contentDescription = null) },
                        label = { Text("Automate") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 4,
                        onClick = { selectedTab = 4 },
                        icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                        label = { Text("Settings") }
                    )
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .background(MaterialTheme.colorScheme.background)
            ) {
                if (approvals.isNotEmpty()) {
                    ApprovalBanner(
                        approvals = approvals,
                        onDecision = { req, dec -> vm.resolveApproval(req, dec) }
                    )
                }

                val activeMessages = if (ui.engineMode == EngineMode.GATEWAY_BRIDGE) {
                    remoteMsgs
                } else {
                    ui.messages
                }

                when (selectedTab) {
                    0 -> ChatTab(
                        messages = activeMessages,
                        picker = if (ui.engineMode == EngineMode.GATEWAY_BRIDGE) remoteModelPicker else ui.chatModelPicker,
                        pickerEnabled = if (ui.engineMode == EngineMode.GATEWAY_BRIDGE) gwConnected else !ui.isBusy,
                        pickerPlaceholder = if (ui.engineMode == EngineMode.GATEWAY_BRIDGE) {
                            if (gwConnected) "Gateway controls model" else "Gateway disconnected"
                        } else "Loading model…",
                        onModelSelect = vm::selectChatModel,
                        onModelSettings = if (ui.engineMode == EngineMode.ON_DEVICE) ({ selectedTab = 4 }) else null,
                        liveActivity = ui.liveActivity,
                        draft = draftText,
                        onDraftChange = { draftText = it },
                        onSend = {
                            if (vm.sendUserMessage(draftText)) draftText = ""
                        },
                        onQuickPrompt = { vm.sendUserMessage(it) },
                        onVoiceClick = {
                            onLaunchVoiceInput { spoken ->
                                draftText = if (draftText.isBlank()) spoken else "$draftText $spoken"
                            }
                        }
                    )
                    1 -> MemoryTab(ui = ui, vm = vm)
                    2 -> SkillsTab(ui = ui, vm = vm)
                    3 -> AutomateTab(ui = ui, vm = vm)
                    4 -> SettingsTab(ui = ui, vm = vm, gwStatus = gwStatus)
                }
            }
        }

        if (showSessionsSheet) {
            ModalBottomSheet(
                onDismissRequest = { showSessionsSheet = false },
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Conversations", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    Spacer(Modifier.height(10.dp))
                    ui.sessions.forEach { sess ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clickable {
                                    vm.selectSession(sess.id)
                                    showSessionsSheet = false
                                },
                            colors = CardDefaults.cardColors(
                                containerColor = if (sess.id == ui.activeSessionId)
                                    Color(0xFF2B1E1B) else MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                Text(sess.title, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "${sess.id} · ${sess.messageCount} msgs",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun ApprovalBanner(
    approvals: List<PendingApproval>,
    onDecision: (PendingApproval, ApprovalDecision) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF2B1D0E))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        approvals.forEach { req ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "⚠ Approval Required (${req.source}): ${req.toolOrCommand}",
                    color = Color(0xFFFBBF24),
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
                Text(req.summary, fontSize = 12.sp, color = Color(0xFFE6EDF7))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { onDecision(req, ApprovalDecision.ALLOW_ONCE) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) { Text("Approve Once", fontSize = 12.sp) }

                    OutlinedButton(
                        onClick = { onDecision(req, ApprovalDecision.ALLOW_ALWAYS) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) { Text("Always Allow", fontSize = 12.sp) }

                    TextButton(
                        onClick = { onDecision(req, ApprovalDecision.DENY) }
                    ) { Text("Deny", color = Color(0xFFEF4444), fontSize = 12.sp) }
                }
            }
        }
    }
}

@Composable
private fun ChatTab(
    messages: List<ChatMessage>,
    picker: ChatModelPicker?,
    pickerEnabled: Boolean,
    pickerPlaceholder: String,
    onModelSelect: (ChatModelOption) -> Unit,
    onModelSettings: (() -> Unit)?,
    liveActivity: String?,
    draft: String,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onQuickPrompt: (String) -> Unit,
    onVoiceClick: () -> Unit
) {
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    var modelMenuOpen by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.padding(horizontal = 12.dp)) {
            AssistChip(
                enabled = pickerEnabled && picker != null && !picker.changing && picker.options.isNotEmpty(),
                onClick = { modelMenuOpen = true },
                label = {
                    Text(
                        text = if (picker?.changing == true) "Switching model…" else "Model: ${picker?.label ?: pickerPlaceholder}",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            )
            DropdownMenu(expanded = modelMenuOpen && pickerEnabled, onDismissRequest = { modelMenuOpen = false }) {
                picker?.options.orEmpty().forEach { option ->
                    val selected = picker != null && option.id == picker.selectedId && option.label == picker.label
                    DropdownMenuItem(
                        text = { Text(if (selected) "✓ ${option.label}" else option.label) },
                        onClick = { modelMenuOpen = false; onModelSelect(option) }
                    )
                }
                if (onModelSettings != null) {
                    DropdownMenuItem(
                        text = { Text("Manage providers in Settings") },
                        onClick = { modelMenuOpen = false; onModelSettings() }
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                "📱 Device Status" to "!device",
                "⚡ /status" to "/status",
                "🧠 /skills" to "/skills",
                "🔒 Test Approval" to "!write notes/phone.txt Hello from MyClaw Android",
                "🤖 Subagent" to "!subagent !device"
            ).forEach { (label, prompt) ->
                AssistChip(
                    onClick = { onQuickPrompt(prompt) },
                    label = { Text(label, fontSize = 12.sp) }
                )
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            if (messages.isEmpty()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            Text("👋 Welcome to MyClaw on Android", fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Runs natively on your phone with SQLite FTS4 memory, self-improving skills, WorkManager automations, and optional WebSocket Gateway sync. Tap a chip above or ask anything!",
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            items(messages.filter { it.role != "system" && (it.content.isNotBlank() || it.role == "tool") }) { m ->
                val isUser = m.role == "user"
                val isTool = m.role == "tool"
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                ) {
                    Surface(
                        color = when {
                            isUser -> Color(0xFF23314D)
                            isTool -> Color(0xFF101926)
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.widthIn(max = 320.dp)
                    ) {
                        Column(Modifier.padding(11.dp)) {
                            if (isTool) {
                                Text(
                                    text = "⚙ ${m.toolName ?: "tool"}",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = Color(0xFFFF8A65)
                                )
                            }
                            Text(
                                text = m.content,
                                fontSize = if (isTool) 12.sp else 14.sp,
                                fontFamily = if (isTool) FontFamily.Monospace else FontFamily.Default
                            )
                        }
                    }
                }
            }
        }

        if (liveActivity != null) {
            Text(
                text = "⏳ $liveActivity",
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = Color(0xFFFBBF24),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onVoiceClick) {
                Text("🎙", fontSize = 18.sp)
            }
            OutlinedTextField(
                value = draft,
                onValueChange = onDraftChange,
                placeholder = { Text("Ask MyClaw…", fontSize = 14.sp) },
                modifier = Modifier.weight(1f),
                maxLines = 4
            )
            Spacer(Modifier.width(6.dp))
            IconButton(
                onClick = onSend,
                enabled = draft.isNotBlank(),
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = Color.White)
            }
        }
    }
}

@Composable
private fun MemoryTab(ui: UiSnapshot, vm: MyClawViewModel) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("preference") }
    var content by rememberSaveable { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("SQLite FTS4 Memory & Session Search", fontWeight = FontWeight.Bold, fontSize = 17.sp)

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search memories & transcripts…") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            Button(onClick = { vm.runFtsSearch(searchQuery) }) {
                Icon(Icons.Default.Search, contentDescription = "Search")
            }
        }

        if (ui.ftsMemoryHits.isNotEmpty() || ui.ftsSessionHits.isNotEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("FTS4 Matches", fontWeight = FontWeight.SemiBold)
                    ui.ftsMemoryHits.forEach { m ->
                        Text("• [Memory · ${m.category}] ${m.content}", fontSize = 13.sp)
                    }
                    ui.ftsSessionHits.forEach { h ->
                        Text("• [Chat · ${h.sessionTitle}] ${h.snippet}", fontSize = 13.sp)
                    }
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Save Curated Memory", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = category,
                    onValueChange = { category = it },
                    label = { Text("Category") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("Fact or preference to remember") },
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        if (content.isNotBlank()) {
                            vm.addMemory(category, content, 4)
                            content = ""
                        }
                    }
                ) { Text("Store in SQLite") }
            }
        }

        Text("Stored Memories (${ui.memories.size})", fontWeight = FontWeight.SemiBold)
        ui.memories.forEach { m ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("${m.category} · ★${m.importance}", fontSize = 11.sp, color = Color(0xFFFF8A65))
                        Text(m.content, fontSize = 14.sp)
                    }
                    IconButton(onClick = { vm.deleteMemory(m.id) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete")
                    }
                }
            }
        }
    }
}

@Composable
private fun SkillsTab(ui: UiSnapshot, vm: MyClawViewModel) {
    var name by rememberSaveable { mutableStateOf("") }
    var desc by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }
    var soulDraft by remember(ui.soulContent) { mutableStateOf(ui.soulContent) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Self-Improving Skills (${ui.skills.size})", fontWeight = FontWeight.Bold, fontSize = 17.sp)

        ui.skills.forEach { sk ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text("${sk.name} (v${sk.version} · ${sk.origin})", fontWeight = FontWeight.Bold)
                    Text(sk.description, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Create / Update Skill (SKILL.md)", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Slug (e.g. travel-pack)") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = desc, onValueChange = { desc = it }, label = { Text("When to use") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = body, onValueChange = { body = it }, label = { Text("Markdown steps") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
                Button(
                    onClick = {
                        if (name.isNotBlank() && body.isNotBlank()) {
                            vm.saveSkill(name, desc.ifBlank { "Custom phone skill" }, body)
                            name = ""
                            desc = ""
                            body = ""
                        }
                    }
                ) { Text("Save Skill") }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("On-Device SOUL.md", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = soulDraft,
                    onValueChange = { soulDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 5
                )
                Button(onClick = { vm.saveSoul(soulDraft) }) { Text("Save SOUL.md") }
            }
        }
    }
}

@Composable
private fun AutomateTab(ui: UiSnapshot, vm: MyClawViewModel) {
    var cronName by rememberSaveable { mutableStateOf("") }
    var intervalMins by rememberSaveable { mutableStateOf("60") }
    var cronPrompt by rememberSaveable { mutableStateOf("/daily-phone-briefing") }

    var subRole by rememberSaveable { mutableStateOf("Phone Researcher") }
    var subTask by rememberSaveable { mutableStateOf("!device") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("WorkManager Cron & Subagents", fontWeight = FontWeight.Bold, fontSize = 17.sp)

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Schedule Background Routine", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(value = cronName, onValueChange = { cronName = it }, label = { Text("Job Name") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = intervalMins, onValueChange = { intervalMins = it }, label = { Text("Interval Minutes (min 15)") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = cronPrompt, onValueChange = { cronPrompt = it }, label = { Text("Agent Prompt") }, modifier = Modifier.fillMaxWidth())
                Button(
                    onClick = {
                        val mins = intervalMins.toLongOrNull() ?: 60L
                        vm.createCronJob(cronName.ifBlank { "Phone Briefing" }, mins, cronPrompt)
                        cronName = ""
                    }
                ) { Text("Schedule with WorkManager") }
            }
        }

        ui.cronJobs.forEach { job ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("${job.name} (every ${job.intervalMinutes}m)", fontWeight = FontWeight.Bold)
                        Switch(checked = job.enabled, onCheckedChange = { vm.toggleCronJob(job.id, it) })
                    }
                    Text("Prompt: ${job.prompt}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!job.lastStatus.isNullOrBlank()) {
                        Text("Last: ${job.lastStatus} — ${job.lastOutput?.take(120).orEmpty()}", fontSize = 12.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.runCronNow(job.id) }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Run Now")
                        }
                        TextButton(onClick = { vm.deleteCronJob(job.id) }) {
                            Text("Delete", color = Color(0xFFEF4444))
                        }
                    }
                }
            }
        }

        HorizontalDivider()

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Spawn Parallel Subagent", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(value = subRole, onValueChange = { subRole = it }, label = { Text("Subagent Role") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = subTask, onValueChange = { subTask = it }, label = { Text("Task") }, modifier = Modifier.fillMaxWidth())
                Button(onClick = { vm.spawnSubagent(subRole, subTask) }) { Text("Delegate Subagent") }
            }
        }

        ui.subagents.forEach { r ->
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("${r.role} · ${r.status} (${r.durationMs}ms)", fontWeight = FontWeight.Bold)
                    Text("Task: ${r.task}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!r.result.isNullOrBlank()) {
                        Text(r.result.take(240), fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsTab(ui: UiSnapshot, vm: MyClawViewModel, gwStatus: String) {
    val ctx = LocalContext.current
    val s = vm.container.settings
    val subState = ui.subscription

    var mode by remember { mutableStateOf(s.engineMode) }
    var provider by remember { mutableStateOf(s.providerKind) }
    var model by remember { mutableStateOf(s.modelName) }
    var anthropicKey by remember { mutableStateOf(s.anthropicApiKey) }
    var anthropicSetupToken by remember { mutableStateOf(s.anthropicSetupToken) }
    var openaiKey by remember { mutableStateOf(s.openaiApiKey) }
    var openaiManualToken by remember { mutableStateOf("") }
    var showOpenAiAlt by remember { mutableStateOf(false) }
    var geminiKey by remember { mutableStateOf(s.geminiApiKey) }
    var googleProjectId by remember { mutableStateOf(s.googleCustomProjectId) }
    var googleOAuthClientId by remember { mutableStateOf(s.googleOAuthClientId) }
    var googleOAuthClientSecret by remember { mutableStateOf(s.googleOAuthClientSecret) }
    var googleManualToken by remember { mutableStateOf("") }
    var showGoogleAdvanced by remember { mutableStateOf(false) }
    var openrouterKey by remember { mutableStateOf(s.openrouterApiKey) }
    var ollamaUrl by remember { mutableStateOf(s.ollamaBaseUrl) }
    var ollamaCloudKey by remember { mutableStateOf(s.ollamaCloudApiKey) }
    var braveKey by remember { mutableStateOf(s.braveApiKey) }
    var mcpUrl by remember { mutableStateOf(s.mcpHttpUrl) }
    var gatewayUrl by remember { mutableStateOf(s.gatewayWsUrl) }
    var gatewayToken by remember { mutableStateOf(s.gatewayToken) }
    var tts by remember { mutableStateOf(s.ttsEnabled) }
    var pkceCodeDraft by remember { mutableStateOf("") }
    var savedBanner by remember { mutableStateOf(false) }
    var selectedLicense by remember { mutableStateOf<LicenseNotice?>(null) }
    var showLicensesList by remember { mutableStateOf(false) }

    // Keep local Settings fields synced whenever an OAuth sign-in auto-activates a provider/model/key
    LaunchedEffect(subState.statusMessage, ui.activeProvider, ui.activeModelId) {
        if (subState.statusMessage != null) {
            provider = s.providerKind
            model = s.modelName
            if (s.openrouterApiKey.isNotBlank()) openrouterKey = s.openrouterApiKey
            if (s.googleOAuthClientId.isNotBlank()) googleOAuthClientId = s.googleOAuthClientId
            if (s.googleOAuthClientSecret.isNotBlank()) googleOAuthClientSecret = s.googleOAuthClientSecret
        }
    }

    fun launchBrowserForOAuth(url: String): Result<Unit> = OAuthBrowserLauncher.open(ctx, url)

    fun openExternalUrl(url: String) {
        OAuthBrowserLauncher.open(ctx, url)
    }

    fun copyToClipboard(label: String, text: String) {
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        }
    }

    val activeAuthMode = if (provider.supportsSubscription) {
        subState.authModes[provider] ?: s.getAuthMode(provider)
    } else {
        AuthMode.API_KEY
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Engine, Subscriptions & Encrypted Keys", fontWeight = FontWeight.Bold, fontSize = 17.sp)

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Execution Mode", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = mode == EngineMode.ON_DEVICE,
                        onClick = { mode = EngineMode.ON_DEVICE },
                        label = { Text("On-Device Agent") }
                    )
                    FilterChip(
                        selected = mode == EngineMode.GATEWAY_BRIDGE,
                        onClick = { mode = EngineMode.GATEWAY_BRIDGE },
                        label = { Text("Gateway Bridge") }
                    )
                }

                if (mode == EngineMode.GATEWAY_BRIDGE) {
                    OutlinedTextField(
                        value = gatewayUrl,
                        onValueChange = { gatewayUrl = it },
                        label = { Text("MyClaw Gateway WebSocket URL") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = gatewayToken,
                        onValueChange = { gatewayToken = it },
                        label = { Text("Gateway operator token (remote wss://)") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Gateway Status: $gwStatus", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                HorizontalDivider()

                Text("LLM Provider", fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ProviderKind.entries.forEach { p ->
                        val hasSub = subState.summaries.containsKey(p)
                        FilterChip(
                            selected = provider == p,
                            onClick = {
                                provider = p
                                vm.clearAuthFeedback()
                                val targetAuth = if (p.supportsSubscription) {
                                    subState.authModes[p] ?: s.getAuthMode(p)
                                } else {
                                    AuthMode.API_KEY
                                }
                                val recs = p.recommendedModels(targetAuth)
                                if (recs.isNotEmpty() && p != ProviderKind.AUTO) {
                                    model = recs.first()
                                }
                            },
                            label = {
                                Text(
                                    if (hasSub) "✓ ${p.label}" else p.label,
                                    fontSize = 12.sp
                                )
                            }
                        )
                    }
                }

                // Auth Mode Selector (Subscription vs API Key) for every subscription-capable provider
                if (provider.supportsSubscription) {
                    Text("Authentication Method (${provider.label})", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = activeAuthMode == AuthMode.SUBSCRIPTION,
                            onClick = {
                                vm.setProviderAuthMode(provider, AuthMode.SUBSCRIPTION)
                                val recs = provider.recommendedModels(AuthMode.SUBSCRIPTION)
                                if (recs.isNotEmpty()) model = recs.first()
                            },
                            label = {
                                Text(
                                    if (provider == ProviderKind.OLLAMA) "Ollama Cloud Subscription" else "Subscription (OAuth)",
                                    fontSize = 12.sp
                                )
                            }
                        )
                        FilterChip(
                            selected = activeAuthMode == AuthMode.API_KEY,
                            onClick = {
                                vm.setProviderAuthMode(provider, AuthMode.API_KEY)
                                val recs = provider.recommendedModels(AuthMode.API_KEY)
                                if (recs.isNotEmpty()) model = recs.first()
                            },
                            label = {
                                Text(
                                    if (provider == ProviderKind.OLLAMA) "LAN (Self-Hosted)" else "API Key",
                                    fontSize = 12.sp
                                )
                            }
                        )
                    }
                }

                // Live OAuth / Subscription status & error banners
                subState.statusMessage?.let { msg ->
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF132A20))) {
                        Text(msg, fontSize = 12.sp, color = Color(0xFF4ADE80), modifier = Modifier.padding(10.dp))
                    }
                }
                subState.errorMessage?.let { err ->
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF31161A))) {
                        Text(err, fontSize = 12.sp, color = Color(0xFFFCA5A5), modifier = Modifier.padding(10.dp))
                    }
                }

                // Provider-specific Subscription & Credential Cards
                when (provider) {
                    ProviderKind.AUTO -> {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Connected Subscriptions & Providers", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text(
                                    "Auto Detect uses your connected Subscriptions or API Keys automatically. Tap any provider below to sign in with your subscription:",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                listOf(
                                    ProviderKind.ANTHROPIC,
                                    ProviderKind.OPENAI,
                                    ProviderKind.GEMINI,
                                    ProviderKind.OLLAMA,
                                    ProviderKind.OPENROUTER
                                ).forEach { p ->
                                    val subSummary = subState.summaries[p]
                                    val hasKey = s.hasApiKeyCredential(p)
                                    val statusText = when {
                                        subSummary != null -> "✓ $subSummary"
                                        hasKey && p != ProviderKind.OLLAMA -> "✓ API Key configured"
                                        p == ProviderKind.OPENROUTER -> "Prepaid credits / OAuth PKCE"
                                        else -> "Tap to connect ${p.subscriptionPlanLabel}"
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.surface)
                                            .clickable {
                                                provider = p
                                                if (p.supportsSubscription) {
                                                    vm.setProviderAuthMode(p, AuthMode.SUBSCRIPTION)
                                                    model = p.recommendedModels(AuthMode.SUBSCRIPTION).first()
                                                }
                                            }
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(p.label, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                                            Text(
                                                statusText,
                                                fontSize = 11.sp,
                                                color = if (subSummary != null || (hasKey && p != ProviderKind.OLLAMA)) Color(0xFF4ADE80) else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text("Configure →", fontSize = 11.sp, color = Color(0xFFFF8A65))
                                    }
                                }
                            }
                        }
                    }

                    ProviderKind.OPENAI -> {
                        if (activeAuthMode == AuthMode.SUBSCRIPTION) {
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(ProviderKind.OPENAI.subscriptionPlanLabel, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    val connected = subState.summaries[ProviderKind.OPENAI]
                                    if (connected != null) {
                                        Text("✓ $connected", color = Color(0xFF4ADE80), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                        OutlinedButton(onClick = { vm.signOutSubscription(ProviderKind.OPENAI) }) {
                                            Text("Sign Out ChatGPT Subscription")
                                        }
                                    } else {
                                        Text(
                                            "Tap below to open OpenAI in your browser, sign in with your ChatGPT Plus, Pro, or Team account, and automatically return connected.",
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    Button(
                                        onClick = {
                                            pkceCodeDraft = ""
                                            vm.startOpenAiPkceSignIn { url -> launchBrowserForOAuth(url) }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            if (connected != null) "Reconnect ChatGPT in Browser"
                                            else "Sign in with ChatGPT in Browser"
                                        )
                                    }

                                    if (subState.activePkce?.provider == ProviderKind.OPENAI) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(onClick = {
                                                subState.activePkce.authorizeUrl.let { openExternalUrl(it) }
                                            }) {
                                                Text("Re-open Browser")
                                            }
                                            TextButton(onClick = { vm.cancelActiveOAuthFlow() }) {
                                                Text("Cancel")
                                            }
                                        }
                                        OutlinedTextField(
                                            value = pkceCodeDraft,
                                            onValueChange = { pkceCodeDraft = it },
                                            label = { Text("Fallback: Paste localhost:1455 redirect URL if needed") },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        if (pkceCodeDraft.isNotBlank()) {
                                            Button(onClick = {
                                                vm.completePkceSignIn(pkceCodeDraft)
                                                pkceCodeDraft = ""
                                            }) {
                                                Text("Complete ChatGPT Sign-In")
                                            }
                                        }
                                    }

                                    val devicePrompt = subState.openAiDevicePrompt
                                    if (devicePrompt != null) {
                                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))) {
                                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Text("One-Time Device Code (copied)", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                Text(
                                                    devicePrompt.userCode,
                                                    fontSize = 24.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = Color(0xFFFF8A65)
                                                )
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Button(onClick = {
                                                        copyToClipboard("OpenAI Device Code", devicePrompt.userCode)
                                                        openExternalUrl(devicePrompt.verificationUrl)
                                                    }) {
                                                        Text("Open OpenAI Device Page")
                                                    }
                                                    TextButton(onClick = { vm.cancelActiveOAuthFlow() }) {
                                                        Text("Cancel")
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    TextButton(onClick = { showOpenAiAlt = !showOpenAiAlt }) {
                                        Text(
                                            if (showOpenAiAlt) "Hide alternative sign-in options"
                                            else "Alternative: Device code or manual token",
                                            fontSize = 11.sp
                                        )
                                    }
                                    if (showOpenAiAlt) {
                                        OutlinedButton(
                                            onClick = {
                                                vm.startOpenAiDeviceSignIn { prompt ->
                                                    copyToClipboard("OpenAI Device Code", prompt.userCode)
                                                    openExternalUrl(prompt.verificationUrl)
                                                }
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text("Use 1-Time Device Code in Browser")
                                        }
                                        OutlinedTextField(
                                            value = openaiManualToken,
                                            onValueChange = { openaiManualToken = it },
                                            label = { Text("ChatGPT OAuth Access Token (JWT)") },
                                            visualTransformation = PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedButton(
                                            onClick = {
                                                vm.saveOpenAiManualToken(openaiManualToken, "")
                                                openaiManualToken = ""
                                            },
                                            enabled = openaiManualToken.isNotBlank()
                                        ) {
                                            Text("Save Manual Token")
                                        }
                                    }
                                }
                            }
                        } else {
                            OutlinedTextField(
                                value = openaiKey,
                                onValueChange = { openaiKey = it },
                                label = { Text("OpenAI API Key (Keystore Encrypted)") },
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    ProviderKind.ANTHROPIC -> {
                        if (activeAuthMode == AuthMode.SUBSCRIPTION) {
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(ProviderKind.ANTHROPIC.subscriptionPlanLabel, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    val connected = subState.summaries[ProviderKind.ANTHROPIC]
                                    if (connected != null) {
                                        Text("✓ $connected", color = Color(0xFF4ADE80), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                        OutlinedButton(onClick = {
                                            vm.signOutSubscription(ProviderKind.ANTHROPIC)
                                            anthropicSetupToken = ""
                                        }) {
                                            Text("Sign Out Claude Subscription")
                                        }
                                    } else {
                                        Text(
                                            "Tap below to open Claude in your browser, sign in with your Claude Pro or Max account, and return automatically connected.",
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    Button(
                                        onClick = {
                                            pkceCodeDraft = ""
                                            vm.startAnthropicPkceSignIn { url -> launchBrowserForOAuth(url) }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            if (connected != null) "Reconnect Claude in Browser"
                                            else "Sign in with Claude in Browser"
                                        )
                                    }

                                    if (subState.activePkce?.provider == ProviderKind.ANTHROPIC) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(onClick = {
                                                subState.activePkce.authorizeUrl.let { openExternalUrl(it) }
                                            }) {
                                                Text("Re-open Browser")
                                            }
                                            TextButton(onClick = { vm.cancelActiveOAuthFlow() }) {
                                                Text("Cancel")
                                            }
                                        }
                                        OutlinedTextField(
                                            value = pkceCodeDraft,
                                            onValueChange = { pkceCodeDraft = it },
                                            label = { Text("Fallback: Paste redirect URL or authorization code") },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        if (pkceCodeDraft.isNotBlank()) {
                                            Button(onClick = {
                                                vm.completePkceSignIn(pkceCodeDraft)
                                                pkceCodeDraft = ""
                                            }) {
                                                Text("Complete Claude Sign-In")
                                            }
                                        }
                                    }

                                    HorizontalDivider()
                                    Text("Or paste a Claude Setup-Token", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                    OutlinedTextField(
                                        value = anthropicSetupToken,
                                        onValueChange = { anthropicSetupToken = it },
                                        label = { Text("Claude setup-token (sk-ant-oat01-...)") },
                                        visualTransformation = PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedButton(
                                        onClick = { vm.saveAnthropicSetupToken(anthropicSetupToken) },
                                        enabled = anthropicSetupToken.isNotBlank()
                                    ) {
                                        Text("Save Claude Setup-Token")
                                    }
                                }
                            }
                        } else {
                            OutlinedTextField(
                                value = anthropicKey,
                                onValueChange = { anthropicKey = it },
                                label = { Text("Anthropic API Key (sk-ant-api...)") },
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    ProviderKind.GEMINI -> {
                        if (activeAuthMode == AuthMode.SUBSCRIPTION) {
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(ProviderKind.GEMINI.subscriptionPlanLabel, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    val connected = subState.summaries[ProviderKind.GEMINI]
                                    if (connected != null) {
                                        Text("✓ $connected", color = Color(0xFF4ADE80), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                        OutlinedButton(onClick = { vm.signOutSubscription(ProviderKind.GEMINI) }) {
                                            Text("Sign Out Google Gemini OAuth")
                                        }
                                    } else {
                                        Text(
                                            "Tap below to open Google Sign-In in your browser, approve with your Google account, and automatically return connected.",
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    Button(
                                        onClick = {
                                            pkceCodeDraft = ""
                                            vm.startGoogleGeminiOAuth(
                                                clientId = googleOAuthClientId,
                                                clientSecret = googleOAuthClientSecret
                                            ) { url -> launchBrowserForOAuth(url) }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            if (connected != null) "Reconnect Google in Browser"
                                            else "Sign in with Google in Browser"
                                        )
                                    }

                                    if (subState.activePkce?.provider == ProviderKind.GEMINI) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(onClick = {
                                                subState.activePkce.authorizeUrl.let { openExternalUrl(it) }
                                            }) {
                                                Text("Re-open Browser")
                                            }
                                            TextButton(onClick = { vm.cancelActiveOAuthFlow() }) {
                                                Text("Cancel")
                                            }
                                        }
                                        OutlinedTextField(
                                            value = pkceCodeDraft,
                                            onValueChange = { pkceCodeDraft = it },
                                            label = { Text("Fallback: Paste localhost:8085 redirect URL if needed") },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        if (pkceCodeDraft.isNotBlank()) {
                                            Button(onClick = {
                                                vm.completePkceSignIn(pkceCodeDraft)
                                                pkceCodeDraft = ""
                                            }) {
                                                Text("Complete Google Sign-In")
                                            }
                                        }
                                    }

                                    TextButton(onClick = { showGoogleAdvanced = !showGoogleAdvanced }) {
                                        Text(
                                            if (showGoogleAdvanced) "Hide advanced Google OAuth options"
                                            else "Advanced: Custom OAuth Client / Project ID / Manual Token",
                                            fontSize = 11.sp
                                        )
                                    }
                                    if (showGoogleAdvanced) {
                                        OutlinedTextField(
                                            value = googleOAuthClientId,
                                            onValueChange = { googleOAuthClientId = it },
                                            label = { Text("Custom Google OAuth Client ID (optional)") },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedTextField(
                                            value = googleOAuthClientSecret,
                                            onValueChange = { googleOAuthClientSecret = it },
                                            label = { Text("Custom Google OAuth Client Secret (optional)") },
                                            visualTransformation = PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedTextField(
                                            value = googleProjectId,
                                            onValueChange = { googleProjectId = it },
                                            label = { Text("Google Cloud Project ID (optional override)") },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedTextField(
                                            value = googleManualToken,
                                            onValueChange = { googleManualToken = it },
                                            label = { Text("Google OAuth Access Token (ya29....)") },
                                            visualTransformation = PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        OutlinedButton(
                                            onClick = {
                                                vm.saveGoogleManualToken(googleManualToken, googleProjectId)
                                                googleManualToken = ""
                                            },
                                            enabled = googleManualToken.isNotBlank()
                                        ) {
                                            Text("Save Google OAuth Token")
                                        }
                                    }
                                }
                            }
                        } else {
                            OutlinedButton(
                                onClick = { openExternalUrl(SubscriptionAuthManager.GOOGLE_AI_STUDIO_KEYS_URL) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Get Free Gemini Key in Browser (AI Studio)")
                            }
                            OutlinedTextField(
                                value = geminiKey,
                                onValueChange = { geminiKey = it },
                                label = { Text("Google AI Studio API Key") },
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    ProviderKind.OLLAMA -> {
                        if (activeAuthMode == AuthMode.SUBSCRIPTION) {
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(ProviderKind.OLLAMA.subscriptionPlanLabel, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    val connected = subState.summaries[ProviderKind.OLLAMA]
                                    if (connected != null) {
                                        Text("✓ $connected", color = Color(0xFF4ADE80), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                        OutlinedButton(onClick = {
                                            vm.signOutSubscription(ProviderKind.OLLAMA)
                                            ollamaCloudKey = ""
                                        }) {
                                            Text("Sign Out Ollama Cloud")
                                        }
                                    } else {
                                        Text(
                                            "Sign in to ollama.com in your browser, copy your Cloud Subscription token, and tap Connect below.",
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Button(
                                        onClick = { openExternalUrl(SubscriptionAuthManager.OLLAMA_CLOUD_KEYS_URL) },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Sign in to Ollama in Browser")
                                    }
                                    OutlinedTextField(
                                        value = ollamaCloudKey,
                                        onValueChange = { ollamaCloudKey = it },
                                        label = { Text("Ollama Cloud Subscription Token (Encrypted)") },
                                        visualTransformation = PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedButton(
                                        onClick = { vm.saveOllamaCloudToken(ollamaCloudKey) },
                                        enabled = ollamaCloudKey.isNotBlank(),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Connect Ollama Cloud Token")
                                    }
                                }
                            }
                        } else {
                            OutlinedTextField(
                                value = ollamaUrl,
                                onValueChange = { ollamaUrl = it },
                                label = { Text("Ollama LAN Base URL") },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    ProviderKind.OPENROUTER -> {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("OpenRouter Account (1-Tap Browser Sign-In)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                Text(
                                    "Tap below to sign in to OpenRouter in your browser — MyClaw automatically receives and encrypts your key when you approve.",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Button(
                                    onClick = {
                                        pkceCodeDraft = ""
                                        vm.startOpenRouterOAuth { url -> launchBrowserForOAuth(url) }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        if (openrouterKey.isNotBlank()) "Reconnect OpenRouter in Browser"
                                        else "Sign in with OpenRouter in Browser"
                                    )
                                }
                                if (subState.activePkce?.provider == ProviderKind.OPENROUTER) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = {
                                            subState.activePkce.authorizeUrl.let { openExternalUrl(it) }
                                        }) {
                                            Text("Re-open Browser")
                                        }
                                        TextButton(onClick = { vm.cancelActiveOAuthFlow() }) {
                                            Text("Cancel")
                                        }
                                    }
                                    OutlinedTextField(
                                        value = pkceCodeDraft,
                                        onValueChange = { pkceCodeDraft = it },
                                        label = { Text("Fallback: Paste localhost:3000 callback URL if needed") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (pkceCodeDraft.isNotBlank()) {
                                        Button(onClick = {
                                            vm.completePkceSignIn(pkceCodeDraft)
                                            pkceCodeDraft = ""
                                        }) {
                                            Text("Complete OpenRouter Sign-In")
                                        }
                                    }
                                }
                                OutlinedTextField(
                                    value = openrouterKey,
                                    onValueChange = { openrouterKey = it },
                                    label = { Text("OpenRouter API Key (Keystore Encrypted)") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }

                    ProviderKind.LOCAL -> {
                        Text(
                            "On-Device Local mode runs zero-key deterministic phone tools completely offline.",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Model ID + 1-tap Recommended Model Chips
                if (provider != ProviderKind.LOCAL) {
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text("Model ID") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    val recommended = provider.recommendedModels(activeAuthMode)
                    if (recommended.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            recommended.forEach { rec ->
                                AssistChip(
                                    onClick = { model = rec },
                                    label = { Text(rec, fontSize = 11.sp) }
                                )
                            }
                        }
                    }
                }

                HorizontalDivider()

                OutlinedTextField(
                    value = braveKey,
                    onValueChange = { braveKey = it },
                    label = { Text("Brave Search API Key (optional)") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = mcpUrl,
                    onValueChange = { mcpUrl = it },
                    label = { Text("MCP HTTP Server URL (optional)") },
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Read Assistant Replies Aloud (TTS)")
                    Switch(checked = tts, onCheckedChange = { tts = it })
                }

                Button(
                    onClick = {
                        vm.saveSettings(
                            engineMode = mode,
                            provider = provider,
                            model = model,
                            anthropicKey = anthropicKey,
                            anthropicSetupToken = anthropicSetupToken,
                            openaiKey = openaiKey,
                            geminiKey = geminiKey,
                            googleProjectId = googleProjectId,
                            googleOAuthClientId = googleOAuthClientId,
                            googleOAuthClientSecret = googleOAuthClientSecret,
                            openrouterKey = openrouterKey,
                            ollamaUrl = ollamaUrl,
                            ollamaCloudKey = ollamaCloudKey,
                            braveKey = braveKey,
                            mcpUrl = mcpUrl,
                            gatewayUrl = gatewayUrl,
                            gatewayToken = gatewayToken,
                            ttsEnabled = tts
                        )
                        savedBanner = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save Encrypted Settings")
                }

                if (savedBanner) {
                    Text("✓ Settings encrypted and applied.", color = Color(0xFF2ECC71), fontSize = 12.sp)
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showLicensesList = true }
        ) {
            Box(Modifier.padding(14.dp)) {
                Text("Licenses", fontWeight = FontWeight.SemiBold)
            }
        }
    }

    if (showLicensesList) {
        ModalBottomSheet(onDismissRequest = { showLicensesList = false }) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Third-Party Open Source Licenses", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                ui.licenses.forEach { lic ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedLicense = lic },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Box(Modifier.padding(12.dp)) {
                            Text(lic.title, fontWeight = FontWeight.Medium)
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    selectedLicense?.let { lic ->
        ModalBottomSheet(onDismissRequest = { selectedLicense = null }) {
            Column(
                Modifier
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(lic.title, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Spacer(Modifier.height(8.dp))
                Text(lic.body, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
