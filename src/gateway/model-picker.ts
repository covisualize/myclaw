import { resolveProvider } from "../llm/providers.js";
import type { ModelConfig } from "../config/schema.js";

export const OPENCLAW_DEFAULT_MODEL = "openclaw/default";

export function gatewayModels(raw: string | undefined, openClaw: boolean, llm: ModelConfig) {
  const defaultId = openClaw ? OPENCLAW_DEFAULT_MODEL : llm.model;
  const allowed = (openClaw
    ? /^[a-z0-9][a-z0-9._-]*\/[a-z0-9][a-z0-9._:/-]*$/i
    : /^(openai|anthropic|openrouter|ollama|local):[a-z0-9][a-z0-9._:/-]*$/i);
  const ids = [...new Set([defaultId, ...(raw ?? "").split(",").map(s => s.trim())
    .filter(id => allowed.test(id) && id.length <= 128)])].slice(0, 30);
  const display = (id: string) => {
    if (openClaw) return id === defaultId ? "OpenClaw default" : id;
    const resolved = resolveProvider(llm, id);
    return resolved.kind === "local" ? "Offline helper (no LLM)" : `${resolved.kind}: ${resolved.model}`;
  };
  return {
    defaultId,
    has: (id: string) => ids.includes(id),
    options: ids.map(id => ({ id, label: display(id) })),
    currentLabel: display
  };
}
