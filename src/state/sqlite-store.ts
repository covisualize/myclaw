import { DatabaseSync } from "node:sqlite";
import { mkdirSync } from "node:fs";
import { dirname } from "node:path";
import { randomUUID } from "node:crypto";

export const STATE_SCHEMA_VERSION = 1;

export interface SessionRecord {
  id: string;
  title: string;
  channelId: string;
  peerId: string;
  model: string;
  createdAt: string;
  updatedAt: string;
  messageCount: number;
}

export interface StoredMessage {
  id: string;
  sessionId: string;
  seq: number;
  role: "system" | "user" | "assistant" | "tool";
  content: string;
  toolCallsJson?: string | null;
  toolCallId?: string | null;
  toolName?: string | null;
  createdAt: string;
}

export interface MemoryItem {
  id: string;
  category: string;
  content: string;
  tags: string[];
  importance: number;
  sourceSessionId?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface CronJobRecord {
  id: string;
  name: string;
  schedule: string;
  prompt: string;
  deliveryChannel: string;
  deliveryTarget: string;
  enabled: boolean;
  lastRunAt?: string | null;
  nextRunAt: string;
  lastStatus?: string | null;
  lastOutput?: string | null;
  createdAt: string;
}

export interface SubagentRunRecord {
  id: string;
  parentSessionId: string;
  task: string;
  role: string;
  status: "running" | "completed" | "failed" | "timed_out" | "cancelled";
  result?: string | null;
  iterationsUsed: number;
  durationMs: number;
  createdAt: string;
  completedAt?: string | null;
}

export interface SessionSearchHit {
  sessionId: string;
  sessionTitle: string;
  role: string;
  snippet: string;
  createdAt: string;
}

/**
 * Canonical SQLite persistence layer using Node 22's built-in `node:sqlite`.
 * All write transactions are strictly synchronous (`BEGIN IMMEDIATE ... COMMIT`)
 * with zero async/await inside transaction sections.
 */
export class SqliteStore {
  public readonly db: DatabaseSync;
  public readonly dbPath: string;

  constructor(dbPath: string) {
    this.dbPath = dbPath;
    if (dbPath !== ":memory:") {
      mkdirSync(dirname(dbPath), { recursive: true });
    }
    this.db = new DatabaseSync(dbPath);
    this.bootstrapSchema();
  }

  private bootstrapSchema(): void {
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      PRAGMA synchronous = NORMAL;
      PRAGMA foreign_keys = ON;

      CREATE TABLE IF NOT EXISTS schema_meta (
        key TEXT PRIMARY KEY,
        value TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS sessions (
        id TEXT PRIMARY KEY,
        title TEXT NOT NULL,
        channel_id TEXT NOT NULL,
        peer_id TEXT NOT NULL,
        model TEXT NOT NULL,
        created_at TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );

      CREATE INDEX IF NOT EXISTS idx_sessions_channel_peer
        ON sessions(channel_id, peer_id, updated_at DESC);

      CREATE TABLE IF NOT EXISTS messages (
        id TEXT PRIMARY KEY,
        session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
        seq INTEGER NOT NULL,
        role TEXT NOT NULL,
        content TEXT NOT NULL,
        tool_calls_json TEXT,
        tool_call_id TEXT,
        tool_name TEXT,
        created_at TEXT NOT NULL,
        UNIQUE(session_id, seq)
      );

      CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(
        message_id UNINDEXED,
        session_id UNINDEXED,
        role UNINDEXED,
        content
      );

      CREATE TABLE IF NOT EXISTS memories (
        id TEXT PRIMARY KEY,
        category TEXT NOT NULL,
        content TEXT NOT NULL,
        tags_json TEXT NOT NULL DEFAULT '[]',
        importance INTEGER NOT NULL DEFAULT 3,
        source_session_id TEXT,
        created_at TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );

      CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(
        memory_id UNINDEXED,
        category,
        tags,
        content
      );

      CREATE TABLE IF NOT EXISTS skills_meta (
        name TEXT PRIMARY KEY,
        description TEXT NOT NULL,
        version INTEGER NOT NULL DEFAULT 1,
        origin TEXT NOT NULL DEFAULT 'user',
        usage_count INTEGER NOT NULL DEFAULT 0,
        updated_at TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS cron_jobs (
        id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        schedule TEXT NOT NULL,
        prompt TEXT NOT NULL,
        delivery_channel TEXT NOT NULL DEFAULT 'webchat',
        delivery_target TEXT NOT NULL DEFAULT 'default',
        enabled INTEGER NOT NULL DEFAULT 1,
        last_run_at TEXT,
        next_run_at TEXT NOT NULL,
        last_status TEXT,
        last_output TEXT,
        created_at TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS subagent_runs (
        id TEXT PRIMARY KEY,
        parent_session_id TEXT NOT NULL,
        task TEXT NOT NULL,
        role TEXT NOT NULL,
        status TEXT NOT NULL,
        result TEXT,
        iterations_used INTEGER NOT NULL DEFAULT 0,
        duration_ms INTEGER NOT NULL DEFAULT 0,
        created_at TEXT NOT NULL,
        completed_at TEXT
      );

      CREATE TABLE IF NOT EXISTS approval_rules (
        prefix TEXT PRIMARY KEY,
        created_by TEXT NOT NULL,
        created_at TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS channel_bindings (
        channel_id TEXT NOT NULL,
        peer_id TEXT NOT NULL,
        session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
        updated_at TEXT NOT NULL,
        PRIMARY KEY (channel_id, peer_id)
      );

      CREATE TABLE IF NOT EXISTS kv_state (
        key TEXT PRIMARY KEY,
        value_json TEXT NOT NULL,
        updated_at TEXT NOT NULL
      );
    `);

    this.runSyncTransaction(() => {
      this.db
        .prepare(
          `INSERT INTO schema_meta (key, value) VALUES ('state_version', ?)
           ON CONFLICT(key) DO UPDATE SET value = excluded.value`
        )
        .run(String(STATE_SCHEMA_VERSION));
    });
  }

  public runSyncTransaction<T>(fn: () => T): T {
    this.db.exec("BEGIN IMMEDIATE");
    try {
      const result = fn();
      this.db.exec("COMMIT");
      return result;
    } catch (err) {
      this.db.exec("ROLLBACK");
      throw err;
    }
  }

  public getStateVersion(): number {
    const row = this.db
      .prepare("SELECT value FROM schema_meta WHERE key = 'state_version'")
      .get() as { value?: string } | undefined;
    return row?.value ? Number(row.value) : 0;
  }

  public createSession(params: {
    id?: string;
    title?: string;
    channelId: string;
    peerId: string;
    model: string;
  }): SessionRecord {
    const now = new Date().toISOString();
    const id = params.id ?? `sess_${randomUUID().slice(0, 12)}`;
    const title = params.title?.trim() || "New Conversation";

    this.runSyncTransaction(() => {
      this.db
        .prepare(
          `INSERT INTO sessions (id, title, channel_id, peer_id, model, created_at, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?)`
        )
        .run(id, title, params.channelId, params.peerId, params.model, now, now);

      this.db
        .prepare(
          `INSERT INTO channel_bindings (channel_id, peer_id, session_id, updated_at)
           VALUES (?, ?, ?, ?)
           ON CONFLICT(channel_id, peer_id) DO UPDATE SET
             session_id = excluded.session_id,
             updated_at = excluded.updated_at`
        )
        .run(params.channelId, params.peerId, id, now);
    });

    return {
      id,
      title,
      channelId: params.channelId,
      peerId: params.peerId,
      model: params.model,
      createdAt: now,
      updatedAt: now,
      messageCount: 0
    };
  }

  public getOrCreateBoundSession(params: {
    channelId: string;
    peerId: string;
    model: string;
    title?: string;
  }): SessionRecord {
    const bound = this.db
      .prepare(
        `SELECT s.id, s.title, s.channel_id, s.peer_id, s.model, s.created_at, s.updated_at,
                (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS msg_count
         FROM channel_bindings cb
         JOIN sessions s ON s.id = cb.session_id
         WHERE cb.channel_id = ? AND cb.peer_id = ?`
      )
      .get(params.channelId, params.peerId) as Record<string, unknown> | undefined;

    if (bound) {
      return {
        id: String(bound.id),
        title: String(bound.title),
        channelId: String(bound.channel_id),
        peerId: String(bound.peer_id),
        model: String(bound.model),
        createdAt: String(bound.created_at),
        updatedAt: String(bound.updated_at),
        messageCount: Number(bound.msg_count ?? 0)
      };
    }

    return this.createSession(params);
  }

  public getSession(sessionId: string): SessionRecord | undefined {
    const row = this.db
      .prepare(
        `SELECT s.id, s.title, s.channel_id, s.peer_id, s.model, s.created_at, s.updated_at,
                (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS msg_count
         FROM sessions s WHERE s.id = ?`
      )
      .get(sessionId) as Record<string, unknown> | undefined;
    if (!row) return undefined;
    return {
      id: String(row.id),
      title: String(row.title),
      channelId: String(row.channel_id),
      peerId: String(row.peer_id),
      model: String(row.model),
      createdAt: String(row.created_at),
      updatedAt: String(row.updated_at),
      messageCount: Number(row.msg_count ?? 0)
    };
  }

  public listSessions(limit = 30): SessionRecord[] {
    const rows = this.db
      .prepare(
        `SELECT s.id, s.title, s.channel_id, s.peer_id, s.model, s.created_at, s.updated_at,
                (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS msg_count
         FROM sessions s
         ORDER BY s.updated_at DESC
         LIMIT ?`
      )
      .all(limit) as Array<Record<string, unknown>>;

    return rows.map((row) => ({
      id: String(row.id),
      title: String(row.title),
      channelId: String(row.channel_id),
      peerId: String(row.peer_id),
      model: String(row.model),
      createdAt: String(row.created_at),
      updatedAt: String(row.updated_at),
      messageCount: Number(row.msg_count ?? 0)
    }));
  }

  public updateSessionModel(sessionId: string, model: string): void {
    const now = new Date().toISOString();
    this.runSyncTransaction(() => {
      this.db
        .prepare("UPDATE sessions SET model = ?, updated_at = ? WHERE id = ?")
        .run(model, now, sessionId);
    });
  }

  public appendMessage(params: {
    sessionId: string;
    role: StoredMessage["role"];
    content: string;
    toolCallsJson?: string | null;
    toolCallId?: string | null;
    toolName?: string | null;
  }): StoredMessage {
    const id = `msg_${randomUUID()}`;
    const now = new Date().toISOString();
    let assignedSeq = 0;

    this.runSyncTransaction(() => {
      const seqRow = this.db
        .prepare("SELECT COALESCE(MAX(seq), 0) + 1 AS next_seq FROM messages WHERE session_id = ?")
        .get(params.sessionId) as { next_seq: number };
      assignedSeq = Number(seqRow.next_seq);

      this.db
        .prepare(
          `INSERT INTO messages (id, session_id, seq, role, content, tool_calls_json, tool_call_id, tool_name, created_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
        )
        .run(
          id,
          params.sessionId,
          assignedSeq,
          params.role,
          params.content,
          params.toolCallsJson ?? null,
          params.toolCallId ?? null,
          params.toolName ?? null,
          now
        );

      if (params.content.trim().length > 0 && (params.role === "user" || params.role === "assistant")) {
        this.db
          .prepare(
            `INSERT INTO messages_fts (message_id, session_id, role, content)
             VALUES (?, ?, ?, ?)`
          )
          .run(id, params.sessionId, params.role, params.content);
      }

      // Auto-title session on first user message without mutating any message bytes
      if (params.role === "user" && assignedSeq <= 2) {
        const current = this.db
          .prepare("SELECT title FROM sessions WHERE id = ?")
          .get(params.sessionId) as { title?: string } | undefined;
        if (current?.title === "New Conversation") {
          const shortTitle = params.content.replace(/\s+/g, " ").trim().slice(0, 60) || "Conversation";
          this.db
            .prepare("UPDATE sessions SET title = ?, updated_at = ? WHERE id = ?")
            .run(shortTitle, now, params.sessionId);
          return;
        }
      }

      this.db
        .prepare("UPDATE sessions SET updated_at = ? WHERE id = ?")
        .run(now, params.sessionId);
    });

    return {
      id,
      sessionId: params.sessionId,
      seq: assignedSeq,
      role: params.role,
      content: params.content,
      toolCallsJson: params.toolCallsJson ?? null,
      toolCallId: params.toolCallId ?? null,
      toolName: params.toolName ?? null,
      createdAt: now
    };
  }

  public getSessionMessages(sessionId: string): StoredMessage[] {
    const rows = this.db
      .prepare(
        `SELECT id, session_id, seq, role, content, tool_calls_json, tool_call_id, tool_name, created_at
         FROM messages
         WHERE session_id = ?
         ORDER BY seq ASC`
      )
      .all(sessionId) as Array<Record<string, unknown>>;

    return rows.map((row) => ({
      id: String(row.id),
      sessionId: String(row.session_id),
      seq: Number(row.seq),
      role: String(row.role) as StoredMessage["role"],
      content: String(row.content),
      toolCallsJson: row.tool_calls_json ? String(row.tool_calls_json) : null,
      toolCallId: row.tool_call_id ? String(row.tool_call_id) : null,
      toolName: row.tool_name ? String(row.tool_name) : null,
      createdAt: String(row.created_at)
    }));
  }

  public searchSessionsFts(rawQuery: string, limit = 10): SessionSearchHit[] {
    const ftsQuery = sanitizeFtsQuery(rawQuery);
    if (!ftsQuery) return [];

    const rows = this.db
      .prepare(
        `SELECT
           f.session_id,
           COALESCE(s.title, f.session_id) AS session_title,
           f.role,
           snippet(messages_fts, 3, '[', ']', ' … ', 20) AS snippet,
           m.created_at
         FROM messages_fts f
         JOIN messages m ON m.id = f.message_id
         LEFT JOIN sessions s ON s.id = f.session_id
         WHERE messages_fts MATCH ?
         ORDER BY bm25(messages_fts)
         LIMIT ?`
      )
      .all(ftsQuery, limit) as Array<Record<string, unknown>>;

    return rows.map((r) => ({
      sessionId: String(r.session_id),
      sessionTitle: String(r.session_title),
      role: String(r.role),
      snippet: String(r.snippet),
      createdAt: String(r.created_at)
    }));
  }

  public storeMemory(params: {
    id?: string;
    category: string;
    content: string;
    tags?: string[];
    importance?: number;
    sourceSessionId?: string | null;
  }): MemoryItem {
    const id = params.id ?? `mem_${randomUUID().slice(0, 10)}`;
    const now = new Date().toISOString();
    const tags = params.tags ?? [];
    const importance = Math.max(1, Math.min(5, Math.round(params.importance ?? 3)));

    this.runSyncTransaction(() => {
      this.db.prepare("DELETE FROM memories_fts WHERE memory_id = ?").run(id);
      this.db
        .prepare(
          `INSERT INTO memories (id, category, content, tags_json, importance, source_session_id, created_at, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(id) DO UPDATE SET
             category = excluded.category,
             content = excluded.content,
             tags_json = excluded.tags_json,
             importance = excluded.importance,
             updated_at = excluded.updated_at`
        )
        .run(
          id,
          params.category,
          params.content,
          JSON.stringify(tags),
          importance,
          params.sourceSessionId ?? null,
          now,
          now
        );
      this.db
        .prepare("INSERT INTO memories_fts (memory_id, category, tags, content) VALUES (?, ?, ?, ?)")
        .run(id, params.category, tags.join(" "), params.content);
    });

    return {
      id,
      category: params.category,
      content: params.content,
      tags,
      importance,
      sourceSessionId: params.sourceSessionId ?? null,
      createdAt: now,
      updatedAt: now
    };
  }

  public searchMemories(rawQuery?: string, limit = 15): MemoryItem[] {
    const trimmed = rawQuery?.trim() ?? "";
    if (!trimmed) {
      const rows = this.db
        .prepare(
          `SELECT id, category, content, tags_json, importance, source_session_id, created_at, updated_at
           FROM memories
           ORDER BY importance DESC, updated_at DESC
           LIMIT ?`
        )
        .all(limit) as Array<Record<string, unknown>>;
      return rows.map(mapMemoryRow);
    }

    const ftsQuery = sanitizeFtsQuery(trimmed);
    if (!ftsQuery) return [];

    const rows = this.db
      .prepare(
        `SELECT m.id, m.category, m.content, m.tags_json, m.importance, m.source_session_id, m.created_at, m.updated_at
         FROM memories_fts f
         JOIN memories m ON m.id = f.memory_id
         WHERE memories_fts MATCH ?
         ORDER BY bm25(memories_fts), m.importance DESC
         LIMIT ?`
      )
      .all(ftsQuery, limit) as Array<Record<string, unknown>>;
    return rows.map(mapMemoryRow);
  }

  public deleteMemory(id: string): boolean {
    let changes = 0;
    this.runSyncTransaction(() => {
      this.db.prepare("DELETE FROM memories_fts WHERE memory_id = ?").run(id);
      const res = this.db.prepare("DELETE FROM memories WHERE id = ?").run(id);
      changes = Number(res.changes ?? 0);
    });
    return changes > 0;
  }

  public upsertSkillMeta(params: {
    name: string;
    description: string;
    origin?: string;
    bumpVersion?: boolean;
  }): void {
    const now = new Date().toISOString();
    this.runSyncTransaction(() => {
      const existing = this.db
        .prepare("SELECT version FROM skills_meta WHERE name = ?")
        .get(params.name) as { version?: number } | undefined;
      const nextVersion = existing?.version
        ? params.bumpVersion
          ? Number(existing.version) + 1
          : Number(existing.version)
        : 1;
      this.db
        .prepare(
          `INSERT INTO skills_meta (name, description, version, origin, usage_count, updated_at)
           VALUES (?, ?, ?, ?, 0, ?)
           ON CONFLICT(name) DO UPDATE SET
             description = excluded.description,
             version = excluded.version,
             updated_at = excluded.updated_at`
        )
        .run(params.name, params.description, nextVersion, params.origin ?? "agent", now);
    });
  }

  public incrementSkillUsage(name: string): void {
    const now = new Date().toISOString();
    this.runSyncTransaction(() => {
      this.db
        .prepare("UPDATE skills_meta SET usage_count = usage_count + 1, updated_at = ? WHERE name = ?")
        .run(now, name);
    });
  }

  public listSkillsMeta(): Array<{
    name: string;
    description: string;
    version: number;
    origin: string;
    usageCount: number;
    updatedAt: string;
  }> {
    const rows = this.db
      .prepare(
        `SELECT name, description, version, origin, usage_count, updated_at
         FROM skills_meta
         ORDER BY name ASC`
      )
      .all() as Array<Record<string, unknown>>;
    return rows.map((r) => ({
      name: String(r.name),
      description: String(r.description),
      version: Number(r.version),
      origin: String(r.origin),
      usageCount: Number(r.usage_count),
      updatedAt: String(r.updated_at)
    }));
  }

  public addApprovalRule(prefix: string, createdBy = "operator"): void {
    const cleaned = prefix.trim();
    if (!cleaned) return;
    const now = new Date().toISOString();
    this.runSyncTransaction(() => {
      this.db
        .prepare(
          `INSERT INTO approval_rules (prefix, created_by, created_at)
           VALUES (?, ?, ?)
           ON CONFLICT(prefix) DO NOTHING`
        )
        .run(cleaned, createdBy, now);
    });
  }

  public listApprovalRules(): Array<{ prefix: string; createdBy: string; createdAt: string }> {
    const rows = this.db
      .prepare("SELECT prefix, created_by, created_at FROM approval_rules ORDER BY prefix ASC")
      .all() as Array<Record<string, unknown>>;
    return rows.map((r) => ({
      prefix: String(r.prefix),
      createdBy: String(r.created_by),
      createdAt: String(r.created_at)
    }));
  }

  public createCronJob(params: {
    id?: string;
    name: string;
    schedule: string;
    prompt: string;
    deliveryChannel?: string;
    deliveryTarget?: string;
    nextRunAt: string;
    enabled?: boolean;
  }): CronJobRecord {
    const id = params.id ?? `cron_${randomUUID().slice(0, 8)}`;
    const now = new Date().toISOString();
    const enabled = params.enabled ?? true;
    const deliveryChannel = params.deliveryChannel ?? "webchat";
    const deliveryTarget = params.deliveryTarget ?? "default";

    this.runSyncTransaction(() => {
      this.db
        .prepare(
          `INSERT INTO cron_jobs (
             id, name, schedule, prompt, delivery_channel, delivery_target, enabled, next_run_at, created_at
           ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
        )
        .run(
          id,
          params.name,
          params.schedule,
          params.prompt,
          deliveryChannel,
          deliveryTarget,
          enabled ? 1 : 0,
          params.nextRunAt,
          now
        );
    });

    return {
      id,
      name: params.name,
      schedule: params.schedule,
      prompt: params.prompt,
      deliveryChannel,
      deliveryTarget,
      enabled,
      nextRunAt: params.nextRunAt,
      createdAt: now
    };
  }

  public listCronJobs(): CronJobRecord[] {
    const rows = this.db
      .prepare(
        `SELECT id, name, schedule, prompt, delivery_channel, delivery_target, enabled,
                last_run_at, next_run_at, last_status, last_output, created_at
         FROM cron_jobs
         ORDER BY created_at ASC`
      )
      .all() as Array<Record<string, unknown>>;
    return rows.map(mapCronRow);
  }

  public listDueCronJobs(nowIso: string): CronJobRecord[] {
    const rows = this.db
      .prepare(
        `SELECT id, name, schedule, prompt, delivery_channel, delivery_target, enabled,
                last_run_at, next_run_at, last_status, last_output, created_at
         FROM cron_jobs
         WHERE enabled = 1 AND next_run_at <= ?
         ORDER BY next_run_at ASC`
      )
      .all(nowIso) as Array<Record<string, unknown>>;
    return rows.map(mapCronRow);
  }

  public updateCronJobRun(params: {
    id: string;
    lastRunAt: string;
    nextRunAt: string;
    lastStatus: string;
    lastOutput: string;
  }): void {
    this.runSyncTransaction(() => {
      this.db
        .prepare(
          `UPDATE cron_jobs
           SET last_run_at = ?, next_run_at = ?, last_status = ?, last_output = ?
           WHERE id = ?`
        )
        .run(params.lastRunAt, params.nextRunAt, params.lastStatus, params.lastOutput.slice(0, 4000), params.id);
    });
  }

  public setCronJobEnabled(id: string, enabled: boolean, nextRunAt?: string): boolean {
    let changes = 0;
    this.runSyncTransaction(() => {
      const res = nextRunAt
        ? this.db
            .prepare("UPDATE cron_jobs SET enabled = ?, next_run_at = ? WHERE id = ?")
            .run(enabled ? 1 : 0, nextRunAt, id)
        : this.db
            .prepare("UPDATE cron_jobs SET enabled = ? WHERE id = ?")
            .run(enabled ? 1 : 0, id);
      changes = Number(res.changes ?? 0);
    });
    return changes > 0;
  }

  public deleteCronJob(id: string): boolean {
    let changes = 0;
    this.runSyncTransaction(() => {
      const res = this.db.prepare("DELETE FROM cron_jobs WHERE id = ?").run(id);
      changes = Number(res.changes ?? 0);
    });
    return changes > 0;
  }

  public createSubagentRun(params: {
    parentSessionId: string;
    task: string;
    role: string;
  }): SubagentRunRecord {
    const id = `sub_${randomUUID().slice(0, 10)}`;
    const now = new Date().toISOString();
    this.runSyncTransaction(() => {
      this.db
        .prepare(
          `INSERT INTO subagent_runs (
             id, parent_session_id, task, role, status, iterations_used, duration_ms, created_at
           ) VALUES (?, ?, ?, ?, 'running', 0, 0, ?)`
        )
        .run(id, params.parentSessionId, params.task, params.role, now);
    });
    return {
      id,
      parentSessionId: params.parentSessionId,
      task: params.task,
      role: params.role,
      status: "running",
      iterationsUsed: 0,
      durationMs: 0,
      createdAt: now
    };
  }

  public completeSubagentRun(params: {
    id: string;
    status: Exclude<SubagentRunRecord["status"], "running">;
    result: string;
    iterationsUsed: number;
    durationMs: number;
  }): void {
    const now = new Date().toISOString();
    this.runSyncTransaction(() => {
      this.db
        .prepare(
          `UPDATE subagent_runs
           SET status = ?, result = ?, iterations_used = ?, duration_ms = ?, completed_at = ?
           WHERE id = ?`
        )
        .run(params.status, params.result, params.iterationsUsed, params.durationMs, now, params.id);
    });
  }

  public listSubagentRuns(limit = 25): SubagentRunRecord[] {
    const rows = this.db
      .prepare(
        `SELECT id, parent_session_id, task, role, status, result, iterations_used, duration_ms, created_at, completed_at
         FROM subagent_runs
         ORDER BY created_at DESC
         LIMIT ?`
      )
      .all(limit) as Array<Record<string, unknown>>;
    return rows.map((r) => ({
      id: String(r.id),
      parentSessionId: String(r.parent_session_id),
      task: String(r.task),
      role: String(r.role),
      status: String(r.status) as SubagentRunRecord["status"],
      result: r.result ? String(r.result) : null,
      iterationsUsed: Number(r.iterations_used),
      durationMs: Number(r.duration_ms),
      createdAt: String(r.created_at),
      completedAt: r.completed_at ? String(r.completed_at) : null
    }));
  }

  public setKv(key: string, value: unknown): void {
    const now = new Date().toISOString();
    const json = JSON.stringify(value);
    this.runSyncTransaction(() => {
      this.db
        .prepare(
          `INSERT INTO kv_state (key, value_json, updated_at)
           VALUES (?, ?, ?)
           ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json, updated_at = excluded.updated_at`
        )
        .run(key, json, now);
    });
  }

  public getKv<T>(key: string): T | undefined {
    const row = this.db
      .prepare("SELECT value_json FROM kv_state WHERE key = ?")
      .get(key) as { value_json?: string } | undefined;
    if (!row?.value_json) return undefined;
    return JSON.parse(row.value_json) as T;
  }

  public close(): void {
    this.db.close();
  }
}

function sanitizeFtsQuery(raw: string): string {
  const tokens = raw
    .replace(/[^\p{L}\p{N}_-]+/gu, " ")
    .trim()
    .split(/\s+/)
    .filter((t) => t.length > 0);
  if (tokens.length === 0) return "";
  return tokens.map((t) => `"${t.replace(/"/g, '""')}"`).join(" OR ");
}

function mapMemoryRow(r: Record<string, unknown>): MemoryItem {
  let tags: string[] = [];
  try {
    tags = JSON.parse(String(r.tags_json ?? "[]")) as string[];
  } catch {
    tags = [];
  }
  return {
    id: String(r.id),
    category: String(r.category),
    content: String(r.content),
    tags,
    importance: Number(r.importance ?? 3),
    sourceSessionId: r.source_session_id ? String(r.source_session_id) : null,
    createdAt: String(r.created_at),
    updatedAt: String(r.updated_at)
  };
}

function mapCronRow(r: Record<string, unknown>): CronJobRecord {
  return {
    id: String(r.id),
    name: String(r.name),
    schedule: String(r.schedule),
    prompt: String(r.prompt),
    deliveryChannel: String(r.delivery_channel),
    deliveryTarget: String(r.delivery_target),
    enabled: Number(r.enabled) === 1,
    lastRunAt: r.last_run_at ? String(r.last_run_at) : null,
    nextRunAt: String(r.next_run_at),
    lastStatus: r.last_status ? String(r.last_status) : null,
    lastOutput: r.last_output ? String(r.last_output) : null,
    createdAt: String(r.created_at)
  };
}
