export type PresentationAction =
  | {
      kind: "approval";
      approvalId: string;
      decision: "allow_once" | "allow_prefix" | "deny";
      label: string;
    }
  | {
      kind: "command";
      commandName: "new" | "status" | "skills" | "cron";
      label: string;
    }
  | {
      kind: "url";
      url: string;
      label: string;
    };

export interface OutboundMessageEnvelope {
  channelId: string;
  peerId: string;
  text: string;
  actions?: PresentationAction[];
}

export type InboundEnvelope =
  | {
      kind: "message";
      channelId: string;
      peerId: string;
      senderId: string;
      text: string;
    }
  | {
      kind: "command";
      channelId: string;
      peerId: string;
      senderId: string;
      commandName: string;
      argsText: string;
    }
  | {
      kind: "approval_action";
      channelId: string;
      peerId: string;
      senderId: string;
      approvalId: string;
      decision: "allow_once" | "allow_prefix" | "deny";
    };

export interface ChannelAdapter {
  readonly id: string;
  readonly displayName: string;
  start(onInbound: (env: InboundEnvelope) => Promise<void>): Promise<void>;
  stop(): Promise<void>;
  send(envelope: OutboundMessageEnvelope): Promise<void>;
  getStatus(): { id: string; displayName: string; enabled: boolean; connected: boolean; detail?: string };
}

export function chunkText(text: string, maxLen: number): string[] {
  if (text.length <= maxLen) return [text];
  const chunks: string[] = [];
  let offset = 0;
  while (offset < text.length) {
    chunks.push(text.slice(offset, offset + maxLen));
    offset += maxLen;
  }
  return chunks;
}
