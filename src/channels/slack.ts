import { createHmac, timingSafeEqual } from "node:crypto";
import type { SlackChannelConfig } from "../config/schema.js";
import { chunkText, type ChannelAdapter, type InboundEnvelope, type OutboundMessageEnvelope } from "./types.js";

/**
 * Pure Slack Events API webhook + Web API (`chat.postMessage`) transport adapter.
 */
export class SlackAdapter implements ChannelAdapter {
  public readonly id = "slack";
  public readonly displayName = "Slack";
  private onInboundHandler?: (env: InboundEnvelope) => Promise<void>;

  constructor(private readonly cfg: SlackChannelConfig) {}

  private get botToken(): string | undefined {
    return process.env[this.cfg.botTokenEnv]?.trim();
  }

  private get signingSecret(): string | undefined {
    return process.env[this.cfg.signingSecretEnv]?.trim();
  }

  public async start(onInbound: (env: InboundEnvelope) => Promise<void>): Promise<void> {
    this.onInboundHandler = onInbound;
  }

  public async stop(): Promise<void> {
    this.onInboundHandler = undefined;
  }

  public getStatus() {
    const ready = this.cfg.enabled && Boolean(this.botToken);
    return {
      id: this.id,
      displayName: this.displayName,
      enabled: this.cfg.enabled,
      connected: ready,
      detail: !this.cfg.enabled
        ? "Disabled in config.json"
        : ready
          ? "Webhook active at POST /webhooks/slack"
          : `Missing env ${this.cfg.botTokenEnv}`
    };
  }

  public verifySignature(rawBody: string, timestampHeader?: string, signatureHeader?: string): boolean {
    if (!this.signingSecret) return false;
    if (!timestampHeader || !signatureHeader) return false;
    const base = `v0:${timestampHeader}:${rawBody}`;
    const expected = `v0=${createHmac("sha256", this.signingSecret).update(base).digest("hex")}`;
    const a = Buffer.from(expected);
    const b = Buffer.from(signatureHeader);
    return a.length === b.length && timingSafeEqual(a, b);
  }

  public async handleWebhookPayload(
    rawBody: string,
    headers: { timestamp?: string; signature?: string }
  ): Promise<{ status: number; body: Record<string, unknown> }> {
    const parsed = JSON.parse(rawBody) as {
      type?: string;
      challenge?: string;
      event?: { type?: string; user?: string; bot_id?: string; text?: string; channel?: string };
    };

    if (parsed.type === "url_verification") {
      return { status: 200, body: { challenge: parsed.challenge ?? "" } };
    }

    if (this.signingSecret && !this.verifySignature(rawBody, headers.timestamp, headers.signature)) {
      return { status: 401, body: { error: "invalid_slack_signature" } };
    }

    const ev = parsed.event;
    if (ev?.type === "message" && !ev.bot_id && ev.user && ev.channel && ev.text) {
      if (this.cfg.allowFrom.length === 0 || this.cfg.allowFrom.includes(ev.user)) {
        if (this.onInboundHandler) {
          void this.onInboundHandler({
            kind: "message",
            channelId: this.id,
            peerId: ev.channel,
            senderId: ev.user,
            text: ev.text
          });
        }
      }
    }
    return { status: 200, body: { ok: true } };
  }

  public async send(envelope: OutboundMessageEnvelope): Promise<void> {
    if (!this.botToken) return;
    for (const chunk of chunkText(envelope.text, 3800)) {
      await fetch("https://slack.com/api/chat.postMessage", {
        method: "POST",
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          Authorization: `Bearer ${this.botToken}`
        },
        body: JSON.stringify({
          channel: envelope.peerId,
          text: chunk
        })
      });
    }
  }
}
