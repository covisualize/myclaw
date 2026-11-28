import type { CronJobRecord, SqliteStore } from "../state/sqlite-store.js";

export interface CronDeliverySink {
  deliver(channelId: string, target: string, text: string): Promise<void>;
}

export interface CronAgentExecutor {
  runScheduledPrompt(job: CronJobRecord): Promise<{ status: string; output: string }>;
}

/**
 * Computes next execution timestamp for either `@every <Ns|Nm|Nh>` intervals
 * or standard 5-field cron expressions (`min hour dom month dow`).
 */
export function computeNextRunIso(schedule: string, fromDate = new Date()): string {
  const trimmed = schedule.trim();
  const everyMatch = trimmed.match(/^@every\s+(\d+)\s*(s|m|h|d)$/i);
  if (everyMatch) {
    const amount = Number(everyMatch[1]);
    const unit = everyMatch[2].toLowerCase();
    const mult =
      unit === "s" ? 1000 : unit === "m" ? 60_000 : unit === "h" ? 3_600_000 : 86_400_000;
    if (amount <= 0) throw new Error(`Invalid @every interval: ${schedule}`);
    return new Date(fromDate.getTime() + amount * mult).toISOString();
  }

  const fields = trimmed.split(/\s+/);
  if (fields.length !== 5) {
    throw new Error(
      `Invalid schedule "${schedule}". Expected "@every <Ns|Nm|Nh>" or 5-field cron "min hour dom month dow".`
    );
  }

  const [minSet, hourSet, domSet, monSet, dowSet] = [
    parseCronField(fields[0], 0, 59),
    parseCronField(fields[1], 0, 23),
    parseCronField(fields[2], 1, 31),
    parseCronField(fields[3], 1, 12),
    parseCronField(fields[4], 0, 6)
  ];

  // Search minute-by-minute up to 366 days ahead
  const probe = new Date(fromDate.getTime());
  probe.setUTCSeconds(0, 0);
  probe.setUTCMinutes(probe.getUTCMinutes() + 1);

  const maxIterations = 366 * 24 * 60;
  for (let i = 0; i < maxIterations; i++) {
    if (
      monSet.has(probe.getUTCMonth() + 1) &&
      domSet.has(probe.getUTCDate()) &&
      dowSet.has(probe.getUTCDay()) &&
      hourSet.has(probe.getUTCHours()) &&
      minSet.has(probe.getUTCMinutes())
    ) {
      return probe.toISOString();
    }
    probe.setUTCMinutes(probe.getUTCMinutes() + 1);
  }

  throw new Error(`Unable to find next matching timestamp within 366 days for "${schedule}".`);
}

function parseCronField(expr: string, min: number, max: number): Set<number> {
  const values = new Set<number>();
  for (const part of expr.split(",")) {
    const stepParts = part.split("/");
    const rangeExpr = stepParts[0];
    const step = stepParts[1] ? Number(stepParts[1]) : 1;
    if (!Number.isInteger(step) || step <= 0) {
      throw new Error(`Invalid cron step "${part}"`);
    }

    let start = min;
    let end = max;
    if (rangeExpr !== "*") {
      if (rangeExpr.includes("-")) {
        const [a, b] = rangeExpr.split("-").map(Number);
        if (!Number.isInteger(a) || !Number.isInteger(b) || a < min || b > max || a > b) {
          throw new Error(`Invalid cron range "${part}"`);
        }
        start = a;
        end = b;
      } else {
        const val = Number(rangeExpr);
        if (!Number.isInteger(val) || val < min || val > max) {
          throw new Error(`Invalid cron value "${part}"`);
        }
        start = val;
        end = stepParts[1] ? max : val;
      }
    }

    for (let v = start; v <= end; v += step) {
      values.add(v);
    }
  }
  return values;
}

export class CronScheduler {
  private timer?: NodeJS.Timeout;
  private running = false;

  constructor(
    private readonly store: SqliteStore,
    private readonly executor: CronAgentExecutor,
    private readonly delivery: CronDeliverySink,
    private readonly pollMs = 5_000
  ) {}

  public start(): void {
    if (this.timer) return;
    this.timer = setInterval(() => {
      void this.tick();
    }, this.pollMs);
  }

  public stop(): void {
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = undefined;
    }
  }

  public async tick(): Promise<number> {
    if (this.running) return 0;
    this.running = true;
    let executed = 0;
    try {
      const now = new Date();
      const due = this.store.listDueCronJobs(now.toISOString());
      for (const job of due) {
        await this.executeJob(job);
        executed++;
      }
    } finally {
      this.running = false;
    }
    return executed;
  }

  public async runJobNow(jobId: string): Promise<{ status: string; output: string }> {
    const job = this.store.listCronJobs().find((j) => j.id === jobId);
    if (!job) throw new Error(`Cron job "${jobId}" not found.`);
    return this.executeJob(job);
  }

  private async executeJob(job: CronJobRecord): Promise<{ status: string; output: string }> {
    const startedAt = new Date();
    const res = await this.executor.runScheduledPrompt(job);
    const nextRunAt = computeNextRunIso(job.schedule, new Date());
    this.store.updateCronJobRun({
      id: job.id,
      lastRunAt: startedAt.toISOString(),
      nextRunAt,
      lastStatus: res.status,
      lastOutput: res.output
    });

    const formatted = `⏰ Scheduled job **${job.name}** (${res.status}):\n${res.output}`;
    await this.delivery.deliver(job.deliveryChannel, job.deliveryTarget, formatted);
    return res;
  }
}
