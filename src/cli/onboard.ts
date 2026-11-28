import { existsSync, mkdirSync } from "node:fs";
import {
  createDefaultConfig,
  loadCanonicalConfig,
  resolvePaths,
  saveCanonicalConfig,
  type ProviderKind
} from "../config/schema.js";
import { SkillManager } from "../skills/skill-manager.js";
import { SqliteStore } from "../state/sqlite-store.js";

export interface OnboardOptions {
  home?: string;
  agentName?: string;
  provider?: ProviderKind;
  model?: string;
  port?: number;
}

export function runOnboard(opts: OnboardOptions): {
  configPath: string;
  stateDbPath: string;
  workspaceDir: string;
  skillsCount: number;
} {
  const base = existsSync(resolvePaths(opts.home).configPath)
    ? loadCanonicalConfig(opts.home)
    : createDefaultConfig(opts.home);

  if (opts.agentName) base.agentName = opts.agentName;
  if (opts.provider) base.llm.provider = opts.provider;
  if (opts.model) base.llm.model = opts.model;
  if (opts.port) base.gateway.port = opts.port;

  saveCanonicalConfig(base, opts.home);
  const paths = resolvePaths(opts.home, base);
  mkdirSync(paths.workspaceDir, { recursive: true });
  mkdirSync(paths.logsDir, { recursive: true });

  const store = new SqliteStore(paths.stateDbPath);
  const skills = new SkillManager(paths.skillsDir, paths.soulPath, store);
  const skillsCount = skills.listSkills().length;
  store.close();

  return {
    configPath: paths.configPath,
    stateDbPath: paths.stateDbPath,
    workspaceDir: paths.workspaceDir,
    skillsCount
  };
}
