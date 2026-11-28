import type { TelegramChannelConfig } from "../config/schema.js";
import type { SqliteStore } from "../state/sqlite-store.js";
import {
  chunkText,
  type ChannelAdapter,
  type InboundEnvelope,
  type OutboundMessageEnvelope,
  type PresentationAction
} from "./types.js";

/**
 * Pure Telegram transport adapter:
 * - Persists `getUpdates` offset in SQLite `kv_state` (`telegram:update_offset`).
 * - Encodes typed PresentationActions into Telegram `inline_keyboard` without guessing product strings.
 */
export class TelegramAdapter implements ChannelAdapter {
  public readonly id = "telegram";
  public readonly displayName = "Telegram";
  private timer?: NodeJS.Timeout;
  private connected = false;
  private polling = false;

  constructor(
    private readonly cfg: TelegramChannelConfig,
    private readonly store: SqliteStore
  ) {}

  private get token(): string | undefined {
    return process.env[this.cfg.botTokenEnv]?.trim();
  }

  public async start(onInbound: (env: InboundEnvelope) => Promise<void>): Promise<void> {
    if (!this.cfg.enabled || !this.token) {
      this.connected = false;
      return;
    }
    this.connected = true;
    this.timer = setInterval(() => {
      void this.pollOnce(onInbound);
    }, Math.max(1000, this.cfg.pollIntervalMs));
  }

  public async stop(): Promise<void> {
    this.connected = false;
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = undefined;
    }
  }

  public getStatus() {
    const hasToken = Boolean(this.token);
    return {
      id: this.id,
      displayName: this.displayName,
      enabled: this.cfg.enabled,
      connected: this.connected,
      detail: !this.cfg.enabled
        ? "Disabled in config.json"
        : hasToken
          ? "Long-polling Bot API"
          : `Missing env ${this.cfg.botTokenEnv}`
    };
  }

  public async send(envelope: OutboundMessageEnvelope): Promise<void> {
    if (!this.token) return;
    const chunks = chunkText(envelope.text, 4000);
    const replyMarkup = envelope.actions ? buildInlineKeyboard(envelope.actions) : undefined;

    for (let i = 0; i < chunks.length; i++) {
      const isLast = i === chunks.length - 1;
      await fetch(`https://api.telegram.org/bot${this.token}/sendMessage`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          chat_id: envelope.peerId,
          text: chunks[i],
          ...(isLast && replyMarkup ? { reply_markup: replyMarkup } : {})
        })
      });
    }
  }

  private async pollOnce(onInbound: (env: InboundEnvelope) => Promise<void>): Promise<void> {
    if (this.polling || !this.token) return;
    this.polling = true;
    try {
      const offset = (this.store.getKv<number>("telegram:update_offset") ?? 0) + 1;
      const resp = await fetch(`https://api.telegram.org/bot${this.token}/getUpdates?timeout=0&offset=${offset}`);
      if (!resp.ok) return;
      const data = (await resp.json()) as {
        ok?: boolean;
        result?: Array<{
          update_id: number;
          message?: { chat: { id: number }; from?: { id: number }; text?: string };
          callback_query?: {
            id: string;
            from: { id: number };
            message?: { chat: { id: number } };
            data?: string;
          };
        }>;
      };
      for (const upd of data.result ?? []) {
        this.store.setKv("telegram:update_offset", upd.update_id);

        if (upd.callback_query?.data && upd.callback_query.message) {
          const senderId = String(upd.callback_query.from.id);
          if (!this.isAllowed(senderId)) continue;
          const peerId = String(upd.callback_query.message.chat.id);
          const decoded = decodeCallbackEnvelope(upd.callback_query.data, peerId, senderId);
          if (decoded) {
            await onInbound(decoded);
          }
          continue;
        }

        if (upd.message?.text) {
          const senderId = String(upd.message.from?.id ?? upd.message.chat.id);
          if (!this.isAllowed(senderId)) continue;
          await onInbound({
            kind: "message",
            channelId: this.id,
            peerId: String(upd.message.chat.id),
            senderId,
            text: upd.message.text
          });
        }
      }
    } catch {
      // Transient network errors retry on next poll tick
    } finally {
      this.polling = false;
    }
  }

  private isAllowed(senderId: string): boolean {
    return this.cfg.allowFrom.length === 0 || this.cfg.allowFrom.includes(senderId);
  }
}

function buildInlineKeyboard(actions: PresentationAction[]) {
  const row = actions.map((a) => {
    if (a.kind === "url") {
      return { text: a.label, url: a.url };
    }
    if (a.kind === "approval") {
      return { text: a.label, callback_data: `apr|${a.approvalId}|${a.decision}` };
    }
    return { text: a.label, callback_data: `cmd|${a.commandName}` };
  });
  return { inline_keyboard: [row] };
}

function decodeCallbackEnvelope(raw: string, peerId: string, senderId: string): InboundEnvelope | undefined {
  const parts = raw.split("|");
  if (parts[0] === "apr" && parts[1] && parts[2]) {
    const decision = parts[2] as "allow_once" | "allow_prefix" | "deny";
    if (decision === "allow_once" || decision === "allow_prefix" || decision === "deny") {
      return {
        kind: "approval_action",
        channelId: "telegram",
        peerId,
        senderId,
        approvalId: parts[1],
        decision
      };
    }
  }
  if (parts[0] === "cmd" && parts[1]) {
    return {
      kind: "command",
      channelId: "telegram",
      peerId,
      senderId,
      commandName: parts[1],
      argsText: ""
    };
  }
  return undefined;
}
