import { existsSync, readFileSync } from "node:fs";
import {
  migrateConfigWithDoctor,
  resolvePaths,
  validateCanonicalConfig
} from "../config/schema.js";
import { resolveProvider } from "../llm/providers.js";
import { SkillManager } from "../skills/skill-manager.js";
import { SqliteStore } from "../state/sqlite-store.js";

export interface DoctorCheckResult {
  name: string;
  status: "ok" | "warn" | "error";
  detail: string;
}

export function runDoctor(opts: { home?: string; fix?: boolean }): {
  healthy: boolean;
  checks: DoctorCheckResult[];
  repaired: string[];
} {
  const repaired: string[] = [];
  const checks: DoctorCheckResult[] = [];
  const initialPaths = resolvePaths(opts.home);

  if (opts.fix) {
    const mig = migrateConfigWithDoctor(opts.home);
    if (mig.migrated) {
      repaired.push(...mig.repairedIssues);
      if (mig.backupPath) {
        repaired.push(`Saved config backup to ${mig.backupPath}`);
      }
    }
  }

  if (!existsSync(initialPaths.configPath)) {
    checks.push({
      name: "config.schema",
      status: "error",
      detail: `Missing ${initialPaths.configPath} (run \`myclaw onboard\` or \`myclaw doctor --fix\`)`
    });
    return { healthy: false, checks, repaired };
  }

  const raw = JSON.parse(readFileSync(initialPaths.configPath, "utf8")) as unknown;
  const validation = validateCanonicalConfig(raw);
  if (!validation.valid || !validation.config) {
    checks.push({
      name: "config.schema",
      status: "error",
      detail: validation.issues.map((i) => `${i.path}: ${i.message}`).join("; ")
    });
    return { healthy: false, checks, repaired };
  }

  const cfg = validation.config;
  const paths = resolvePaths(opts.home, cfg);
  checks.push({
    name: "config.schema",
    status: "ok",
    detail: `Canonical v${cfg.configVersion} valid`
  });

  const store = new SqliteStore(paths.stateDbPath);
  const stateVer = store.getStateVersion();
  checks.push({
    name: "sqlite.state_store",
    status: stateVer >= 1 ? "ok" : "error",
    detail: `SQLite WAL + FTS5 ready (schema v${stateVer})`
  });

  const skills = new SkillManager(paths.skillsDir, paths.soulPath, store);
  const skillDocs = skills.listSkills();
  checks.push({
    name: "workspace.skills_and_soul",
    status: existsSync(paths.soulPath) ? "ok" : "warn",
    detail: `SOUL.md present; ${skillDocs.length} skill(s) indexed`
  });

  const resolvedProvider = resolveProvider(cfg.llm);
  checks.push({
    name: "llm.provider",
    status: "ok",
    detail: `Resolved ${resolvedProvider.kind}:${resolvedProvider.model}`
  });

  store.close();
  const healthy = checks.every((c) => c.status !== "error");
  return { healthy, checks, repaired };
}
