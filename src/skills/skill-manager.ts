import { existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import type { SqliteStore } from "../state/sqlite-store.js";

export interface SkillDocument {
  name: string;
  description: string;
  body: string;
  filePath: string;
  version: number;
  origin: string;
  usageCount: number;
}

const DEFAULT_SOUL_MD = `# SOUL.md — Personal Assistant Identity & Rules

You are **MyClaw**, a local-first personal AI assistant running on the user's own infrastructure.

## Operating Principles
1. **Act, verify, and cite evidence.** Prefer reading files, searching past sessions/memories, and verifying commands over guessing.
2. **Respect safety and operator trust.** Sensitive shell commands pass through operator approval; never attempt to bypass boundaries or print raw secrets.
3. **Continuous self-improvement.** Store durable user preferences or project facts with \`memory_store\`, and capture repeatable multi-step workflows as reusable skills with \`skill_manage\`.
`;

const STARTER_SKILLS: Array<{ name: string; description: string; body: string }> = [
  {
    name: "daily-briefing",
    description: "Compile a concise daily engineering and workspace status briefing from memories, git status, and scheduled jobs.",
    body: `# Daily Briefing Workflow

1. Recall recent high-importance memories with \`memory_recall\`.
2. Inspect active workspace status (e.g., \`list_dir\` or \`exec_command\` with \`git status -sb\`).
3. Check active scheduled automations with \`cron_manage\` (\`action: "list"\`).
4. Summarize priorities, blockers, and suggested next actions concisely.`
  },
  {
    name: "repo-investigator",
    description: "Systematically map an unfamiliar codebase or package artifact, recording architecture facts to memory.",
    body: `# Repository Investigator

1. List top-level manifests (\`package.json\`, \`pyproject.toml\`, \`Cargo.toml\`) with \`list_dir\` and \`read_file\`.
2. Identify entry points, state storage, and test commands before proposing edits.
3. Persist reusable architectural facts via \`memory_store\` under category \`architecture\`.`
  }
];

export class SkillManager {
  constructor(
    private readonly skillsDir: string,
    private readonly soulPath: string,
    private readonly store: SqliteStore
  ) {
    this.ensureBootstrapped();
  }

  public ensureBootstrapped(): void {
    mkdirSync(this.skillsDir, { recursive: true });
    mkdirSync(join(this.soulPath, ".."), { recursive: true });

    if (!existsSync(this.soulPath)) {
      writeFileSync(this.soulPath, DEFAULT_SOUL_MD, "utf8");
    }

    for (const starter of STARTER_SKILLS) {
      const dir = join(this.skillsDir, starter.name);
      const mdPath = join(dir, "SKILL.md");
      if (!existsSync(mdPath)) {
        mkdirSync(dir, { recursive: true });
        writeFileSync(mdPath, serializeSkillMd(starter.name, starter.description, starter.body), "utf8");
        this.store.upsertSkillMeta({
          name: starter.name,
          description: starter.description,
          origin: "bundled",
          bumpVersion: false
        });
      }
    }
  }

  public readSoul(): string {
    if (!existsSync(this.soulPath)) return DEFAULT_SOUL_MD;
    return readFileSync(this.soulPath, "utf8");
  }

  public writeSoul(content: string): void {
    mkdirSync(join(this.soulPath, ".."), { recursive: true });
    writeFileSync(this.soulPath, content, "utf8");
  }

  /**
   * Deterministic lexicographical skill list so system prompt / catalog bytes remain cache-stable.
   */
  public listSkills(): SkillDocument[] {
    if (!existsSync(this.skillsDir)) return [];
    const metaMap = new Map(this.store.listSkillsMeta().map((m) => [m.name, m]));
    const entries = readdirSync(this.skillsDir, { withFileTypes: true })
      .filter((d) => d.isDirectory())
      .map((d) => d.name)
      .sort((a, b) => a.localeCompare(b));

    const docs: SkillDocument[] = [];
    for (const dirName of entries) {
      const filePath = join(this.skillsDir, dirName, "SKILL.md");
      if (!existsSync(filePath)) continue;
      const raw = readFileSync(filePath, "utf8");
      const parsed = parseSkillMd(raw, dirName);
      const meta = metaMap.get(parsed.name);
      docs.push({
        name: parsed.name,
        description: parsed.description,
        body: parsed.body,
        filePath,
        version: meta?.version ?? 1,
        origin: meta?.origin ?? "user",
        usageCount: meta?.usageCount ?? 0
      });
    }
    return docs.sort((a, b) => a.name.localeCompare(b.name));
  }

  public readSkill(name: string): SkillDocument | undefined {
    const clean = sanitizeSkillName(name);
    const filePath = join(this.skillsDir, clean, "SKILL.md");
    if (!existsSync(filePath)) return undefined;
    const raw = readFileSync(filePath, "utf8");
    const parsed = parseSkillMd(raw, clean);
    this.store.incrementSkillUsage(parsed.name);
    const meta = this.store.listSkillsMeta().find((m) => m.name === parsed.name);
    return {
      name: parsed.name,
      description: parsed.description,
      body: parsed.body,
      filePath,
      version: meta?.version ?? 1,
      origin: meta?.origin ?? "user",
      usageCount: meta?.usageCount ?? 1
    };
  }

  public createOrUpdateSkill(params: {
    name: string;
    description: string;
    body: string;
    origin?: string;
  }): SkillDocument {
    const clean = sanitizeSkillName(params.name);
    if (!clean) {
      throw new Error("Skill name must contain letters, digits, or hyphens.");
    }
    const dir = join(this.skillsDir, clean);
    const filePath = join(dir, "SKILL.md");
    const existed = existsSync(filePath);
    mkdirSync(dir, { recursive: true });
    writeFileSync(filePath, serializeSkillMd(clean, params.description.trim(), params.body.trim()), "utf8");
    this.store.upsertSkillMeta({
      name: clean,
      description: params.description.trim(),
      origin: params.origin ?? "self-learned",
      bumpVersion: existed
    });
    const meta = this.store.listSkillsMeta().find((m) => m.name === clean);
    return {
      name: clean,
      description: params.description.trim(),
      body: params.body.trim(),
      filePath,
      version: meta?.version ?? 1,
      origin: meta?.origin ?? "self-learned",
      usageCount: meta?.usageCount ?? 0
    };
  }

  public patchSkill(params: {
    name: string;
    appendNotes?: string;
    replaceTarget?: string;
    replacement?: string;
    newDescription?: string;
  }): SkillDocument {
    const existing = this.readSkill(params.name);
    if (!existing) {
      throw new Error(`Skill "${params.name}" does not exist.`);
    }
    let nextBody = existing.body;
    if (params.replaceTarget) {
      if (!nextBody.includes(params.replaceTarget)) {
        throw new Error(`Target snippet not found in skill "${existing.name}".`);
      }
      nextBody = nextBody.replace(params.replaceTarget, params.replacement ?? "");
    }
    if (params.appendNotes?.trim()) {
      nextBody = `${nextBody.trimEnd()}\n\n## Learned Refinement\n${params.appendNotes.trim()}\n`;
    }
    return this.createOrUpdateSkill({
      name: existing.name,
      description: params.newDescription?.trim() || existing.description,
      body: nextBody,
      origin: existing.origin
    });
  }
}

export function sanitizeSkillName(raw: string): string {
  return raw
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9_-]+/g, "-")
    .replace(/^-+|-+$/g, "");
}

export function serializeSkillMd(name: string, description: string, body: string): string {
  const escapedDesc = description.replace(/\r?\n/g, " ").trim();
  return `---\nname: ${name}\ndescription: ${escapedDesc}\n---\n\n${body.trim()}\n`;
}

export function parseSkillMd(raw: string, fallbackName: string): {
  name: string;
  description: string;
  body: string;
} {
  const match = raw.match(/^---\r?\n([\s\S]*?)\r?\n---\r?\n?([\s\S]*)$/);
  if (!match) {
    return {
      name: fallbackName,
      description: "Custom workspace skill",
      body: raw.trim()
    };
  }
  const frontmatter = match[1];
  const body = match[2].trim();
  let name = fallbackName;
  let description = "Custom workspace skill";
  for (const line of frontmatter.split(/\r?\n/)) {
    const idx = line.indexOf(":");
    if (idx <= 0) continue;
    const key = line.slice(0, idx).trim();
    const val = line.slice(idx + 1).trim().replace(/^["']|["']$/g, "");
    if (key === "name" && val) name = val;
    if (key === "description" && val) description = val;
  }
  return { name, description, body };
}
