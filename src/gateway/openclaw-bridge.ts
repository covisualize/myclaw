import { isLoopbackHost } from "./access.js";

/** API reference verified in covisualize/openclaw at 8d67c40939bed439a968b44185dd1b06df40619a. */
export class OpenClawBridge {
  private constructor(private readonly endpoint: URL, private readonly token: string) {}

  public static fromEnv(env: NodeJS.ProcessEnv = process.env): OpenClawBridge | undefined {
    const address = env.MYCLAW_OPENCLAW_URL?.trim();
    if (!address) return undefined;
    const url = new URL(address);
    const token = env.MYCLAW_OPENCLAW_TOKEN?.trim();
    if (!["http:", "https:"].includes(url.protocol) || !isLoopbackHost(url.hostname) ||
        url.username || url.password || url.pathname !== "/" || url.search || url.hash) {
      throw new Error("MYCLAW_OPENCLAW_URL must be a loopback origin, such as http://127.0.0.1:18790");
    }
    if (!token) throw new Error("MYCLAW_OPENCLAW_TOKEN is required for OpenClaw bridge mode");
    return new OpenClawBridge(new URL("/v1/chat/completions", url), token);
  }

  public async complete(sessionId: string, message: string, modelOverride?: string): Promise<string> {
    const response = await fetch(this.endpoint, {
      method: "POST",
      redirect: "error",
      headers: {
        Authorization: `Bearer ${this.token}`, "Content-Type": "application/json",
        ...(modelOverride ? { "x-openclaw-model": modelOverride } : {})
      },
      signal: AbortSignal.timeout(120_000),
      body: JSON.stringify({
        model: "openclaw/default",
        user: `myclaw:${sessionId}`,
        messages: [{ role: "user", content: message }]
      })
    });
    if (!response.ok) throw new Error(`OpenClaw request failed (HTTP ${response.status})`);
    const payload = await response.json() as { choices?: Array<{ message?: { content?: unknown } }> };
    const content = payload.choices?.[0]?.message?.content;
    if (typeof content !== "string" || !content.trim()) throw new Error("OpenClaw returned no final text");
    return content;
  }
}
