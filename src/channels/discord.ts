import WebSocket from "ws";
import type { DiscordChannelConfig } from "../config/schema.js";
import { chunkText, type ChannelAdapter, type InboundEnvelope, type OutboundMessageEnvelope } from "./types.js";

/**
 * Pure Discord Gateway v10 WebSocket + REST v10 transport adapter.
 */
export class DiscordAdapter implements ChannelAdapter {
  public readonly id = "discord";
  public readonly displayName = "Discord";
  private ws?: WebSocket;
  private heartbeatTimer?: NodeJS.Timeout;
  private connected = false;
  private seq: number | null = null;

  constructor(private readonly cfg: DiscordChannelConfig) {}

  private get token(): string | undefined {
    return process.env[this.cfg.botTokenEnv]?.trim();
  }

  public async start(onInbound: (env: InboundEnvelope) => Promise<void>): Promise<void> {
    if (!this.cfg.enabled || !this.token) {
      this.connected = false;
      return;
    }

    this.ws = new WebSocket("wss://gateway.discord.gg/?v=10&encoding=json");
    this.ws.on("open", () => {
      this.connected = true;
    });
    this.ws.on("close", () => {
      this.connected = false;
      if (this.heartbeatTimer) clearInterval(this.heartbeatTimer);
    });
    this.ws.on("error", () => {
      this.connected = false;
    });
    this.ws.on("message", (raw) => {
      try {
        const pkt = JSON.parse(String(raw)) as {
          op: number;
          s?: number | null;
          t?: string;
          d?: Record<string, unknown>;
        };
        if (typeof pkt.s === "number") this.seq = pkt.s;
        if (pkt.op === 10 && pkt.d) {
          const interval = Number(pkt.d.heartbeat_interval ?? 41250);
          if (this.heartbeatTimer) clearInterval(this.heartbeatTimer);
          this.heartbeatTimer = setInterval(() => {
            this.ws?.send(JSON.stringify({ op: 1, d: this.seq }));
          }, interval);
          // Intents: GUILDS (1) | DIRECT_MESSAGES (4096) | GUILD_MESSAGES (512) | MESSAGE_CONTENT (32768) = 37377
          this.ws?.send(
            JSON.stringify({
              op: 2,
              d: {
                token: this.token,
                intents: 37377,
                properties: { os: "linux", browser: "myclaw", device: "myclaw" }
              }
            })
          );
        }
        if (pkt.t === "MESSAGE_CREATE" && pkt.d) {
          const author = pkt.d.author as { id?: string; bot?: boolean } | undefined;
          if (!author?.id || author.bot) return;
          if (this.cfg.allowFrom.length > 0 && !this.cfg.allowFrom.includes(author.id)) return;
          const content = String(pkt.d.content ?? "").trim();
          const channelId = String(pkt.d.channel_id ?? "");
          if (content && channelId) {
            void onInbound({
              kind: "message",
              channelId: this.id,
              peerId: channelId,
              senderId: author.id,
              text: content
            });
          }
        }
      } catch {
        // Ignore malformed frame
      }
    });
  }

  public async stop(): Promise<void> {
    this.connected = false;
    if (this.heartbeatTimer) clearInterval(this.heartbeatTimer);
    this.ws?.close();
  }

  public getStatus() {
    return {
      id: this.id,
      displayName: this.displayName,
      enabled: this.cfg.enabled,
      connected: this.connected,
      detail: !this.cfg.enabled
        ? "Disabled in config.json"
        : this.token
          ? "Discord Gateway v10"
          : `Missing env ${this.cfg.botTokenEnv}`
    };
  }

  public async send(envelope: OutboundMessageEnvelope): Promise<void> {
    if (!this.token) return;
    for (const chunk of chunkText(envelope.text, 1950)) {
      await fetch(`https://discord.com/api/v10/channels/${envelope.peerId}/messages`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bot ${this.token}`
        },
        body: JSON.stringify({ content: chunk })
      });
    }
  }
}
