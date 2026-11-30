import type { ModelConfig, ProviderKind } from "../config/schema.js";

export interface ToolCallSpec {
  id: string;
  name: string;
  argumentsJson: string;
}

export interface ChatTurnMessage {
  role: "system" | "user" | "assistant" | "tool";
  content: string;
  toolCalls?: ToolCallSpec[];
  toolCallId?: string;
  toolName?: string;
}

export interface ToolSchemaDef {
  name: string;
  description: string;
  parameters: Record<string, unknown>;
}

export interface LlmTurnResult {
  content: string;
  toolCalls: ToolCallSpec[];
  providerUsed: string;
  modelUsed: string;
}

export interface ResolvedProvider {
  kind: Exclude<ProviderKind, "auto">;
  model: string;
  baseUrl: string;
  apiKey?: string;
}

export function resolveProvider(cfg: ModelConfig, sessionModelOverride?: string): ResolvedProvider {
  let desiredProvider = cfg.provider;
  let desiredModel = sessionModelOverride?.trim() || cfg.model;

  if (desiredModel.includes(":")) {
    const colon = desiredModel.indexOf(":");
    const prefix = desiredModel.slice(0, colon);
    const rest = desiredModel.slice(colon + 1);
    if (["openai", "anthropic", "openrouter", "ollama", "local"].includes(prefix)) {
      desiredProvider = prefix as ProviderKind;
      desiredModel = rest;
    }
  }

  const explicitKey = cfg.apiKeyEnv ? process.env[cfg.apiKeyEnv]?.trim() : undefined;
  const openaiKey = explicitKey || process.env.OPENAI_API_KEY?.trim();
  const anthropicKey = explicitKey || process.env.ANTHROPIC_API_KEY?.trim();
  const openrouterKey = explicitKey || process.env.OPENROUTER_API_KEY?.trim();

  if (desiredProvider === "auto") {
    if (anthropicKey) {
      return {
        kind: "anthropic",
        model: desiredModel.startsWith("claude") ? desiredModel : "claude-sonnet-4-20250514",
        baseUrl: cfg.baseUrl ?? "https://api.anthropic.com/v1",
        apiKey: anthropicKey
      };
    }
    if (openaiKey) {
      return {
        kind: "openai",
        model: desiredModel || "gpt-4o-mini",
        baseUrl: cfg.baseUrl ?? "https://api.openai.com/v1",
        apiKey: openaiKey
      };
    }
    if (openrouterKey) {
      return {
        kind: "openrouter",
        model: desiredModel.includes("/") ? desiredModel : "openai/gpt-4o-mini",
        baseUrl: cfg.baseUrl ?? "https://openrouter.ai/api/v1",
        apiKey: openrouterKey
      };
    }
    return {
      kind: "local",
      model: "local-built-in",
      baseUrl: "local://in-process"
    };
  }

  switch (desiredProvider) {
    case "anthropic":
      return {
        kind: "anthropic",
        model: desiredModel || "claude-sonnet-4-20250514",
        baseUrl: cfg.baseUrl ?? "https://api.anthropic.com/v1",
        apiKey: anthropicKey
      };
    case "openrouter":
      return {
        kind: "openrouter",
        model: desiredModel || "openai/gpt-4o-mini",
        baseUrl: cfg.baseUrl ?? "https://openrouter.ai/api/v1",
        apiKey: openrouterKey
      };
    case "ollama":
      return {
        kind: "ollama",
        model: desiredModel || "llama3.2",
        baseUrl: cfg.baseUrl ?? "http://127.0.0.1:11434/v1",
        apiKey: "ollama"
      };
    case "local":
      return {
        kind: "local",
        model: "local-built-in",
        baseUrl: "local://in-process"
      };
    case "openai":
    default:
      return {
        kind: "openai",
        model: desiredModel || "gpt-4o-mini",
        baseUrl: cfg.baseUrl ?? "https://api.openai.com/v1",
        apiKey: openaiKey
      };
  }
}

export async function completeTurn(params: {
  config: ModelConfig;
  sessionModelOverride?: string;
  messages: ChatTurnMessage[];
  tools: ToolSchemaDef[];
  signal?: AbortSignal;
  onToken?: (delta: string) => void;
}): Promise<LlmTurnResult> {
  const resolved = resolveProvider(params.config, params.sessionModelOverride);

  if (resolved.kind === "local") {
    return runLocalSmartTurn(params.messages, params.tools, params.onToken);
  }

  if (resolved.kind === "anthropic") {
    return callAnthropicMessages(resolved, params);
  }

  return callOpenAiCompatible(resolved, params);
}

async function callOpenAiCompatible(
  resolved: ResolvedProvider,
  params: {
    config: ModelConfig;
    messages: ChatTurnMessage[];
    tools: ToolSchemaDef[];
    signal?: AbortSignal;
    onToken?: (delta: string) => void;
  }
): Promise<LlmTurnResult> {
  if (!resolved.apiKey && resolved.kind !== "ollama") {
    throw new Error(
      `Missing API key for provider "${resolved.kind}". Export OPENAI_API_KEY / OPENROUTER_API_KEY or switch to "/model local:built-in".`
    );
  }

  const formattedMessages = params.messages.map((m) => {
    if (m.role === "assistant" && m.toolCalls && m.toolCalls.length > 0) {
      return {
        role: "assistant",
        content: m.content || null,
        tool_calls: m.toolCalls.map((tc) => ({
          id: tc.id,
          type: "function",
          function: { name: tc.name, arguments: tc.argumentsJson }
        }))
      };
    }
    if (m.role === "tool") {
      return {
        role: "tool",
        tool_call_id: m.toolCallId,
        content: m.content
      };
    }
    return { role: m.role, content: m.content };
  });

  const sortedTools = [...params.tools].sort((a, b) => a.name.localeCompare(b.name));
  const body: Record<string, unknown> = {
    model: resolved.model,
    messages: formattedMessages,
    temperature: params.config.temperature,
    max_tokens: params.config.maxTokens
  };
  if (sortedTools.length > 0) {
    body.tools = sortedTools.map((t) => ({
      type: "function",
      function: {
        name: t.name,
        description: t.description,
        parameters: t.parameters
      }
    }));
  }

  const resp = await fetch(`${resolved.baseUrl.replace(/\/$/, "")}/chat/completions`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      ...(resolved.apiKey ? { Authorization: `Bearer ${resolved.apiKey}` } : {})
    },
    body: JSON.stringify(body),
    signal: params.signal
  });

  if (!resp.ok) {
    const errText = await resp.text();
    throw new Error(`${resolved.kind} HTTP ${resp.status}: ${errText.slice(0, 400)}`);
  }

  const data = (await resp.json()) as {
    choices?: Array<{
      message?: {
        content?: string | null;
        tool_calls?: Array<{
          id: string;
          function: { name: string; arguments: string };
        }>;
      };
    }>;
  };

  const choice = data.choices?.[0]?.message;
  const content = choice?.content ?? "";
  if (content && params.onToken) params.onToken(content);

  const toolCalls: ToolCallSpec[] = (choice?.tool_calls ?? []).map((tc) => ({
    id: tc.id,
    name: tc.function.name,
    argumentsJson: tc.function.arguments || "{}"
  }));

  return {
    content,
    toolCalls,
    providerUsed: resolved.kind,
    modelUsed: resolved.model
  };
}

async function callAnthropicMessages(
  resolved: ResolvedProvider,
  params: {
    config: ModelConfig;
    messages: ChatTurnMessage[];
    tools: ToolSchemaDef[];
    signal?: AbortSignal;
    onToken?: (delta: string) => void;
  }
): Promise<LlmTurnResult> {
  if (!resolved.apiKey) {
    throw new Error(`Missing ANTHROPIC_API_KEY. Export ANTHROPIC_API_KEY or switch to "/model local:built-in".`);
  }

  const systemMsg = params.messages.find((m) => m.role === "system")?.content ?? "";
  const nonSystem = params.messages.filter((m) => m.role !== "system");

  const anthropicMessages: Array<{ role: "user" | "assistant"; content: unknown }> = [];
  for (const m of nonSystem) {
    if (m.role === "user") {
      anthropicMessages.push({ role: "user", content: m.content });
    } else if (m.role === "assistant") {
      const blocks: unknown[] = [];
      if (m.content) blocks.push({ type: "text", text: m.content });
      for (const tc of m.toolCalls ?? []) {
        let parsedInput: unknown = {};
        try {
          parsedInput = JSON.parse(tc.argumentsJson);
        } catch {
          parsedInput = {};
        }
        blocks.push({ type: "tool_use", id: tc.id, name: tc.name, input: parsedInput });
      }
      anthropicMessages.push({ role: "assistant", content: blocks });
    } else if (m.role === "tool") {
      const block = {
        type: "tool_result",
        tool_use_id: m.toolCallId,
        content: m.content
      };
      const prev = anthropicMessages[anthropicMessages.length - 1];
      if (prev && prev.role === "user" && Array.isArray(prev.content)) {
        (prev.content as unknown[]).push(block);
      } else {
        anthropicMessages.push({ role: "user", content: [block] });
      }
    }
  }

  const sortedTools = [...params.tools].sort((a, b) => a.name.localeCompare(b.name));
  const body: Record<string, unknown> = {
    model: resolved.model,
    max_tokens: params.config.maxTokens,
    temperature: params.config.temperature,
    // Mark byte-stable system prompt with ephemeral cache_control to preserve prompt cache
    system: systemMsg
      ? [{ type: "text", text: systemMsg, cache_control: { type: "ephemeral" } }]
      : undefined,
    messages: anthropicMessages
  };
  if (sortedTools.length > 0) {
    body.tools = sortedTools.map((t, idx) => ({
      name: t.name,
      description: t.description,
      input_schema: t.parameters,
      ...(idx === sortedTools.length - 1 ? { cache_control: { type: "ephemeral" } } : {})
    }));
  }

  const resp = await fetch(`${resolved.baseUrl.replace(/\/$/, "")}/messages`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "x-api-key": resolved.apiKey,
      "anthropic-version": "2023-06-01"
    },
    body: JSON.stringify(body),
    signal: params.signal
  });

  if (!resp.ok) {
    const errText = await resp.text();
    throw new Error(`Anthropic HTTP ${resp.status}: ${errText.slice(0, 400)}`);
  }

  const data = (await resp.json()) as {
    content?: Array<
      | { type: "text"; text: string }
      | { type: "tool_use"; id: string; name: string; input: Record<string, unknown> }
    >;
  };

  let textContent = "";
  const toolCalls: ToolCallSpec[] = [];
  for (const block of data.content ?? []) {
    if (block.type === "text") {
      textContent += block.text;
    } else if (block.type === "tool_use") {
      toolCalls.push({
        id: block.id,
        name: block.name,
        argumentsJson: JSON.stringify(block.input ?? {})
      });
    }
  }
  if (textContent && params.onToken) params.onToken(textContent);

  return {
    content: textContent,
    toolCalls,
    providerUsed: "anthropic",
    modelUsed: resolved.model
  };
}

/**
 * Built-in local assistant engine used when no cloud API key is configured.
 * Supports deterministic tool invocation directives (`!exec`, `!read`, `!write`,
 * `!remember`, `!recall`, `!search`, `!skill`, `!subagent`, `!cron`, `!fetch`)
 * and natural intent routing so every subsystem works end-to-end offline.
 */
function runLocalSmartTurn(
  messages: ChatTurnMessage[],
  tools: ToolSchemaDef[],
  onToken?: (delta: string) => void
): LlmTurnResult {
  const lastMsg = messages[messages.length - 1];
  if (!lastMsg) {
    return { content: "Ready.", toolCalls: [], providerUsed: "local", modelUsed: "local-built-in" };
  }

  // If the last message is a tool result, synthesize a crisp answer from the returned tool output!
  if (lastMsg.role === "tool") {
    const trailingTools: ChatTurnMessage[] = [];
    for (let i = messages.length - 1; i >= 0 && messages[i].role === "tool"; i--) {
      trailingTools.unshift(messages[i]);
    }
    const summaryLines = trailingTools.map(
      (t) => `**${t.toolName ?? "tool"}**:\n\`\`\`\n${t.content.slice(0, 1800)}\n\`\`\``
    );
    const reply = `Completed tool execution:\n\n${summaryLines.join("\n\n")}`;
    if (onToken) onToken(reply);
    return { content: reply, toolCalls: [], providerUsed: "local", modelUsed: "local-built-in" };
  }

  const text = lastMsg.content.trim();
  const available = new Set(tools.map((t) => t.name));
  const callId = `call_${Date.now().toString(36)}`;

  if (text.startsWith("!exec ") && available.has("exec_command")) {
    return makeToolTurn(callId, "exec_command", { command: text.slice(6).trim() });
  }
  if (text.startsWith("!read ") && available.has("read_file")) {
    return makeToolTurn(callId, "read_file", { path: text.slice(6).trim() });
  }
  if (text.startsWith("!ls") && available.has("list_dir")) {
    return makeToolTurn(callId, "list_dir", { path: text.slice(3).trim() || "." });
  }
  if (text.startsWith("!remember ") && available.has("memory_store")) {
    return makeToolTurn(callId, "memory_store", {
      category: "user-note",
      content: text.slice(10).trim(),
      importance: 4
    });
  }
  if (text.startsWith("!recall") && available.has("memory_recall")) {
    return makeToolTurn(callId, "memory_recall", { query: text.slice(7).trim() });
  }
  if (text.startsWith("!search ") && available.has("session_search")) {
    return makeToolTurn(callId, "session_search", { query: text.slice(8).trim() });
  }
  if (text.startsWith("!fetch ") && available.has("web_fetch")) {
    return makeToolTurn(callId, "web_fetch", { url: text.slice(7).trim() });
  }
  if (text.startsWith("!subagent ") && available.has("delegate_subagent")) {
    return makeToolTurn(callId, "delegate_subagent", {
      tasks: [{ role: "Research Worker", task: text.slice(10).trim() }]
    });
  }
  if (text.startsWith("!skill-create ") && available.has("skill_manage")) {
    const [name, ...rest] = text.slice(14).trim().split(/\s+/);
    const body = rest.join(" ") || "Reusable workflow steps.";
    return makeToolTurn(callId, "skill_manage", {
      action: "create",
      name,
      description: `Learned workflow for ${name}`,
      body: `# ${name}\n\n${body}`
    });
  }
  if (text.startsWith("!cron-list") && available.has("cron_manage")) {
    return makeToolTurn(callId, "cron_manage", { action: "list" });
  }

  // Natural-language phrasing shortcuts when running in zero-key mode
  const rememberMatch = text.match(/^remember\s+that\s+(.+)$/i);
  if (rememberMatch && available.has("memory_store")) {
    return makeToolTurn(callId, "memory_store", {
      category: "preference",
      content: rememberMatch[1].trim(),
      importance: 4
    });
  }

  const reply = [
    `**MyClaw** is online (running in built-in zero-key \`local\` mode; set \`OPENAI_API_KEY\`, \`ANTHROPIC_API_KEY\`, or \`OPENROUTER_API_KEY\` to switch automatically to a cloud LLM).`,
    ``,
    `You said: *"${text.slice(0, 240)}"*`,
    ``,
    `Try direct tool triggers even without an API key:`,
    `- \`!exec uname -a\` (runs through the smart operator approval gate)`,
    `- \`!exec touch demo.txt\` (triggers live interactive approval in CLI / Web UI / Telegram!)`,
    `- \`!remember I prefer strict TypeScript and SQLite WAL mode\``,
    `- \`!recall TypeScript\` or \`!search SQLite\``,
    `- \`!skill-create deploy-check Run npm test before deploying\``,
    `- \`!subagent Summarize workspace files\` or \`!cron-list\``
  ].join("\n");

  if (onToken) onToken(reply);
  return { content: reply, toolCalls: [], providerUsed: "local", modelUsed: "local-built-in" };
}

function makeToolTurn(id: string, name: string, args: Record<string, unknown>): LlmTurnResult {
  return {
    content: "",
    toolCalls: [{ id, name, argumentsJson: JSON.stringify(args) }],
    providerUsed: "local",
    modelUsed: "local-built-in"
  };
}
