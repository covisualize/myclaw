import { existsSync, mkdirSync, readFileSync, writeFileSync, copyFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";

export const CANONICAL_CONFIG_VERSION = 1;

export type ProviderKind = "auto" | "openai" | "anthropic" | "openrouter" | "ollama" | "local";

export interface ModelConfig {
  provider: ProviderKind;
  model: string;
  baseUrl?: string;
  apiKeyEnv?: string;
  maxIterations: number;
  maxTokens: number;
  temperature: number;
}

export interface ApprovalPolicyConfig {
  mode: "smart" | "always-ask" | "autonomous";
  timeoutMs: number;
}

export interface McpServerConfig {
  id: string;
  transport: "stdio" | "http";
  command?: string;
  args?: string[];
  env?: Record<string, string>;
  url?: string;
  enabled: boolean;
}

export interface TelegramChannelConfig {
  enabled: boolean;
  botTokenEnv: string;
  allowFrom: string[];
  pollIntervalMs: number;
}

export interface DiscordChannelConfig {
  enabled: boolean;
  botTokenEnv: string;
  allowFrom: string[];
}

export interface SlackChannelConfig {
  enabled: boolean;
  botTokenEnv: string;
  signingSecretEnv: string;
  allowFrom: string[];
}

export interface WhatsAppChannelConfig {
  enabled: boolean;
  accessTokenEnv: string;
  phoneNumberId: string;
  verifyTokenEnv: string;
  appSecretEnv: string;
  allowFrom: string[];
}

export interface GatewayConfig {
  host: string;
  port: number;
  authTokenEnv?: string;
}

export interface MyClawConfig {
  configVersion: number;
  agentName: string;
  workspaceDir: string;
  llm: ModelConfig;
  approvals: ApprovalPolicyConfig;
  gateway: GatewayConfig;
  channels: {
    telegram: TelegramChannelConfig;
    discord: DiscordChannelConfig;
    slack: SlackChannelConfig;
    whatsapp: WhatsAppChannelConfig;
  };
  mcpServers: McpServerConfig[];
}

export interface MyClawPaths {
  homeDir: string;
  configPath: string;
  stateDbPath: string;
  workspaceDir: string;
  soulPath: string;
  skillsDir: string;
  logsDir: string;
}

export function resolveMyClawHome(explicitHome?: string): string {
  const fromEnv = process.env.MYCLAW_HOME?.trim();
  if (explicitHome?.trim()) return resolve(explicitHome.trim());
  if (fromEnv) return resolve(fromEnv);
  return join(homedir(), ".myclaw");
}

export function resolvePaths(explicitHome?: string, config?: Partial<MyClawConfig>): MyClawPaths {
  const homeDir = resolveMyClawHome(explicitHome);
  const workspaceDir = config?.workspaceDir
    ? resolve(config.workspaceDir)
    : join(homeDir, "workspace");
  return {
    homeDir,
    configPath: join(homeDir, "config.json"),
    stateDbPath: join(homeDir, "state", "myclaw.sqlite"),
    workspaceDir,
    soulPath: join(workspaceDir, "SOUL.md"),
    skillsDir: join(homeDir, "skills"),
    logsDir: join(homeDir, "logs")
  };
}

export function createDefaultConfig(explicitHome?: string): MyClawConfig {
  const homeDir = resolveMyClawHome(explicitHome);
  return {
    configVersion: CANONICAL_CONFIG_VERSION,
    agentName: "MyClaw",
    workspaceDir: join(homeDir, "workspace"),
    llm: {
      provider: "auto",
      model: "gpt-4o-mini",
      maxIterations: 24,
      maxTokens: 4096,
      temperature: 0.2
    },
    approvals: {
      mode: "smart",
      timeoutMs: 120_000
    },
    gateway: {
      host: "127.0.0.1",
      port: 18789
    },
    channels: {
      telegram: {
        enabled: false,
        botTokenEnv: "TELEGRAM_BOT_TOKEN",
        allowFrom: [],
        pollIntervalMs: 2500
      },
      discord: {
        enabled: false,
        botTokenEnv: "DISCORD_BOT_TOKEN",
        allowFrom: []
      },
      slack: {
        enabled: false,
        botTokenEnv: "SLACK_BOT_TOKEN",
        signingSecretEnv: "SLACK_SIGNING_SECRET",
        allowFrom: []
      },
      whatsapp: {
        enabled: false,
        accessTokenEnv: "WHATSAPP_ACCESS_TOKEN",
        phoneNumberId: "",
        verifyTokenEnv: "WHATSAPP_VERIFY_TOKEN",
        appSecretEnv: "WHATSAPP_APP_SECRET",
        allowFrom: []
      }
    },
    mcpServers: []
  };
}

export interface ConfigValidationIssue {
  path: string;
  message: string;
  fixable: boolean;
}

/**
 * Runtime reads canonical config only; doctor --fix repairs legacy/incomplete files.
 */
export function validateCanonicalConfig(raw: unknown): {
  valid: boolean;
  issues: ConfigValidationIssue[];
  config?: MyClawConfig;
} {
  const issues: ConfigValidationIssue[] = [];
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    return {
      valid: false,
      issues: [{ path: "<root>", message: "Config root must be a JSON object.", fixable: true }]
    };
  }
  const obj = raw as Record<string, unknown>;
  if (obj.configVersion !== CANONICAL_CONFIG_VERSION) {
    issues.push({
      path: "configVersion",
      message: `Expected configVersion === ${CANONICAL_CONFIG_VERSION}, got ${String(obj.configVersion)}`,
      fixable: true
    });
  }
  if ("model" in obj && !("llm" in obj)) {
    issues.push({
      path: "model",
      message: "Legacy top-level `model` key found; canonical config nests model settings under `llm`.",
      fixable: true
    });
  }
  if (!obj.llm || typeof obj.llm !== "object") {
    issues.push({ path: "llm", message: "Missing canonical `llm` section.", fixable: true });
  }
  if (!obj.gateway || typeof obj.gateway !== "object") {
    issues.push({ path: "gateway", message: "Missing canonical `gateway` section.", fixable: true });
  }
  if (!obj.approvals || typeof obj.approvals !== "object") {
    issues.push({ path: "approvals", message: "Missing canonical `approvals` section.", fixable: true });
  }
  if (!obj.channels || typeof obj.channels !== "object") {
    issues.push({ path: "channels", message: "Missing canonical `channels` section.", fixable: true });
  }
  if (!Array.isArray(obj.mcpServers)) {
    issues.push({ path: "mcpServers", message: "`mcpServers` must be an array.", fixable: true });
  }

  if (issues.length > 0) {
    return { valid: false, issues };
  }
  return { valid: true, issues: [], config: obj as unknown as MyClawConfig };
}

export function loadCanonicalConfig(explicitHome?: string): MyClawConfig {
  const paths = resolvePaths(explicitHome);
  if (!existsSync(paths.configPath)) {
    const defaults = createDefaultConfig(explicitHome);
    saveCanonicalConfig(defaults, explicitHome);
    return defaults;
  }
  const rawText = readFileSync(paths.configPath, "utf8");
  const parsed = JSON.parse(rawText) as unknown;
  const check = validateCanonicalConfig(parsed);
  if (!check.valid || !check.config) {
    const summary = check.issues.map((i) => `${i.path}: ${i.message}`).join("; ");
    throw new Error(
      `Invalid configuration at ${paths.configPath} (${summary}). Run \`myclaw doctor --fix\` to migrate/repair.`
    );
  }
  return check.config;
}

export function saveCanonicalConfig(config: MyClawConfig, explicitHome?: string): void {
  const paths = resolvePaths(explicitHome, config);
  mkdirSync(dirname(paths.configPath), { recursive: true });
  writeFileSync(paths.configPath, JSON.stringify(config, null, 2) + "\n", "utf8");
}

export function migrateConfigWithDoctor(
  explicitHome?: string
): { migrated: boolean; backupPath?: string; repairedIssues: string[]; config: MyClawConfig } {
  const paths = resolvePaths(explicitHome);
  const defaults = createDefaultConfig(explicitHome);

  if (!existsSync(paths.configPath)) {
    saveCanonicalConfig(defaults, explicitHome);
    return { migrated: true, repairedIssues: ["Created missing canonical config.json"], config: defaults };
  }

  let parsed: Record<string, unknown> = {};
  const repairedIssues: string[] = [];
  try {
    parsed = JSON.parse(readFileSync(paths.configPath, "utf8")) as Record<string, unknown>;
  } catch {
    repairedIssues.push("Backed up corrupt JSON and restored canonical structure");
  }

  const check = validateCanonicalConfig(parsed);
  if (check.valid && check.config) {
    return { migrated: false, repairedIssues: [], config: check.config };
  }

  const backupPath = `${paths.configPath}.bak.${Date.now()}`;
  copyFileSync(paths.configPath, backupPath);

  const legacyModel = typeof parsed.model === "string" ? parsed.model : undefined;
  const rawLlm = (parsed.llm && typeof parsed.llm === "object" ? parsed.llm : {}) as Partial<ModelConfig>;
  const rawGateway = (parsed.gateway && typeof parsed.gateway === "object" ? parsed.gateway : {}) as Partial<GatewayConfig>;
  const rawApprovals = (parsed.approvals && typeof parsed.approvals === "object"
    ? parsed.approvals
    : {}) as Partial<ApprovalPolicyConfig>;
  const rawChannels = (parsed.channels && typeof parsed.channels === "object"
    ? parsed.channels
    : {}) as Partial<MyClawConfig["channels"]>;

  const migratedConfig: MyClawConfig = {
    configVersion: CANONICAL_CONFIG_VERSION,
    agentName: typeof parsed.agentName === "string" ? parsed.agentName : defaults.agentName,
    workspaceDir: typeof parsed.workspaceDir === "string" ? parsed.workspaceDir : defaults.workspaceDir,
    llm: {
      ...defaults.llm,
      ...rawLlm,
      ...(legacyModel ? { model: legacyModel } : {})
    },
    approvals: {
      ...defaults.approvals,
      ...rawApprovals
    },
    gateway: {
      ...defaults.gateway,
      ...rawGateway
    },
    channels: {
      telegram: { ...defaults.channels.telegram, ...(rawChannels.telegram ?? {}) },
      discord: { ...defaults.channels.discord, ...(rawChannels.discord ?? {}) },
      slack: { ...defaults.channels.slack, ...(rawChannels.slack ?? {}) },
      whatsapp: { ...defaults.channels.whatsapp, ...(rawChannels.whatsapp ?? {}) }
    },
    mcpServers: Array.isArray(parsed.mcpServers) ? (parsed.mcpServers as McpServerConfig[]) : []
  };

  for (const issue of check.issues) {
    repairedIssues.push(`${issue.path}: ${issue.message}`);
  }
  saveCanonicalConfig(migratedConfig, explicitHome);
  return { migrated: true, backupPath, repairedIssues, config: migratedConfig };
}
