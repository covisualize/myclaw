import { timingSafeEqual } from "node:crypto";
import type { IncomingMessage } from "node:http";

export function isLoopbackHost(host: string): boolean {
  return ["localhost", "127.0.0.1", "::1", "[::1]"].includes(host.toLowerCase());
}

export function controlRequestAllowed(req: IncomingMessage, token: string): boolean {
  const { origin, host } = req.headers;
  if (!host || req.headers["sec-fetch-site"] === "cross-site") return false;
  try {
    if (origin) {
      const parsed = new URL(origin);
      if (!["http:", "https:"].includes(parsed.protocol) || parsed.host !== host) return false;
    }
    if (token) {
      const expected = Buffer.from(`Bearer ${token}`);
      const actual = Buffer.from(req.headers.authorization ?? "");
      return expected.length === actual.length && timingSafeEqual(expected, actual);
    }
    const remote = req.socket.remoteAddress;
    return !!remote && (isLoopbackHost(remote) || remote === "::ffff:127.0.0.1") &&
      isLoopbackHost(new URL(`http://${host}`).hostname);
  } catch {
    return false;
  }
}
