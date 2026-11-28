import { createHmac, timingSafeEqual } from "node:crypto";
import type { WhatsAppChannelConfig } from "../config/schema.js";
import { chunkText, type ChannelAdapter, type InboundEnvelope, type OutboundMessageEnvelope } from "./types.js";

/**
 * Pure WhatsApp Cloud API webhook + Graph API v21.0 transport adapter.
 */
export class WhatsAppAdapter implements ChannelAdapter {
  public readonly id = "whatsapp";
  public readonly displayName = "WhatsApp Cloud";
  private onInboundHandler?: (env: InboundEnvelope) => Promise<void>;

  constructor(private readonly cfg: WhatsAppChannelConfig) {}

  private get accessToken(): string | undefined {
    return process.env[this.cfg.accessTokenEnv]?.trim();
  }

  private get verifyToken(): string | undefined {
    return process.env[this.cfg.verifyTokenEnv]?.trim();
  }

  private get appSecret(): string | undefined {
    return process.env[this.cfg.appSecretEnv]?.trim();
  }

  public async start(onInbound: (env: InboundEnvelope) => Promise<void>): Promise<void> {
    this.onInboundHandler = onInbound;
  }

  public async stop(): Promise<void> {
    this.onInboundHandler = undefined;
  }

  public getStatus() {
    const ready = this.cfg.enabled && Boolean(this.accessToken) && Boolean(this.cfg.phoneNumberId);
    return {
      id: this.id,
      displayName: this.displayName,
      enabled: this.cfg.enabled,
      connected: ready,
      detail: !this.cfg.enabled
        ? "Disabled in config.json"
        : ready
          ? "Webhook active at /webhooks/whatsapp"
          : `Requires ${this.cfg.accessTokenEnv} + phoneNumberId`
    };
  }

  public verifyChallenge(query: URLSearchParams): { status: number; body: string } {
    const mode = query.get("hub.mode");
    const token = query.get("hub.verify_token");
    const challenge = query.get("hub.challenge") ?? "";
    if (mode === "subscribe" && this.verifyToken && token === this.verifyToken) {
      return { status: 200, body: challenge };
    }
    return { status: 403, body: "Forbidden" };
  }

  public verifySignature(rawBody: string, signatureHeader?: string): boolean {
    if (!this.appSecret) return true;
    if (!signatureHeader) return false;
    const expected = `sha256=${createHmac("sha256", this.appSecret).update(rawBody).digest("hex")}`;
    const a = Buffer.from(expected);
    const b = Buffer.from(signatureHeader);
    return a.length === b.length && timingSafeEqual(a, b);
  }

  public async handleWebhookPost(rawBody: string, signatureHeader?: string): Promise<{ status: number }> {
    if (!this.verifySignature(rawBody, signatureHeader)) {
      return { status: 401 };
    }
    const payload = JSON.parse(rawBody) as {
      entry?: Array<{
        changes?: Array<{
          value?: {
            messages?: Array<{ from?: string; text?: { body?: string } }>;
          };
        }>;
      }>;
    };

    for (const entry of payload.entry ?? []) {
      for (const change of entry.changes ?? []) {
        for (const msg of change.value?.messages ?? []) {
          const from = msg.from?.trim();
          const text = msg.text?.body?.trim();
          if (!from || !text) continue;
          if (this.cfg.allowFrom.length > 0 && !this.cfg.allowFrom.includes(from)) continue;
          if (this.onInboundHandler) {
            void this.onInboundHandler({
              kind: "message",
              channelId: this.id,
              peerId: from,
              senderId: from,
              text
            });
          }
        }
      }
    }
    return { status: 200 };
  }

  public async send(envelope: OutboundMessageEnvelope): Promise<void> {
    if (!this.accessToken || !this.cfg.phoneNumberId) return;
    for (const chunk of chunkText(envelope.text, 3900)) {
      await fetch(`https://graph.facebook.com/v21.0/${this.cfg.phoneNumberId}/messages`, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Authorization: `Bearer ${this.accessToken}`
        },
        body: JSON.stringify({
          messaging_product: "whatsapp",
          to: envelope.peerId,
          type: "text",
          text: { body: chunk }
        })
      });
    }
  }
}
