import { createServer } from "node:http";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { once } from "node:events";
import { afterEach, expect, it, vi } from "vitest";
import WebSocket from "ws";
import { runOnboard } from "../src/cli/onboard.js";
import { loadCanonicalConfig } from "../src/config/schema.js";
import { startGatewayServer } from "../src/gateway/server.js";

const cleanup: Array<() => unknown> = [];
afterEach(async () => {
  for (const f of cleanup.splice(0).reverse()) await f();
  vi.unstubAllEnvs();
});
const token = "fixture_gateway_token_012345678901";
function fixture() {
  vi.stubEnv("MYCLAW_GATEWAY_TOKEN", "");
  vi.stubEnv("MYCLAW_OPENCLAW_URL", "");
  vi.stubEnv("MYCLAW_OPENCLAW_MODELS", "");
  vi.stubEnv("MYCLAW_GATEWAY_MODELS", "");
  const home = mkdtempSync(join(tmpdir(), "myclaw-boundary-"));
  cleanup.push(() => rmSync(home, {recursive:true, force:true}));
  runOnboard({ home, provider: "local" });
  return { home, config: loadCanonicalConfig(home) };
}
async function gateway(f: ReturnType<typeof fixture>) {
  const gw = await startGatewayServer({ config:f.config, explicitHome:f.home, portOverride:0 });
  cleanup.push(() => gw.close());
  return gw;
}
async function model(reply: (body: any) => Promise<object | number> | object | number) {
  const inputs: any[] = [];
  const http = createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = JSON.parse(Buffer.concat(chunks).toString());
    inputs.push({body, path:req.url, authorization:req.headers.authorization,
      ...(req.headers["x-openclaw-model"] ? { override: req.headers["x-openclaw-model"] } : {})});
    const message = await reply(body);
    if (typeof message === "number") { res.writeHead(message); res.end("private fixture details"); return; }
    res.setHeader("Content-Type", "application/json");
    res.end(JSON.stringify({choices:[{message}]}));
  });
  http.listen(0,"127.0.0.1");
  await once(http,"listening");
  cleanup.push(() => {
    http.closeAllConnections();
    return new Promise<void>(resolve => http.close(() => resolve()));
  });
  return { url: `http://127.0.0.1:${(http.address() as {port:number}).port}`, inputs };
}

async function client(port: number, options?: WebSocket.ClientOptions) {
  const ws = new WebSocket(`ws://127.0.0.1:${port}/ws`, options);
  const packets: any[] = [];
  ws.on("message", raw => packets.push(JSON.parse(raw.toString())));
  cleanup.push(async () => {
    if (ws.readyState === WebSocket.CLOSED) return;
    const closed = once(ws,"close");
    ws.terminate();
    await closed;
  });
  await once(ws,"open");
  return { ws, packets, send: (pkt: object) => ws.send(JSON.stringify(pkt)),
    next: async (type: string, index=0) => {
      await vi.waitFor(() => expect(packets.filter(p => p.type===type).length).toBeGreaterThan(index));
      return packets.filter(p=>p.type===type)[index];
    } };
}

it("serialises the real WebSocket chat path through a model/tool/model turn and restores the transcript", async () => {
  const f = fixture();
  let release!: () => void;
  const gate = new Promise<void>(resolve => { release=resolve; });
  const stub = await model(async body => {
    const last = body.messages.at(-1);
    if (last.role==="tool") return {content:"reply one"};
    if (last.content==="two") return {content:"reply two"};
    await gate;
    return {content:null, tool_calls:[{id:"fixture",type:"function",function:{name:"file_list",arguments:"{}"}}]};
  });
  cleanup.push(() => release());
  f.config.llm = {...f.config.llm, provider:"ollama", model:"test", baseUrl:stub.url+"/v1"};
  const gw = await gateway(f);
  const a = await client(gw.port);
  const sessionId = (await a.next("gateway.snapshot")).state.defaultSessionId;
  a.send({type:"chat.send", text:"one"});
  try {
    await vi.waitFor(() => expect(stub.inputs).toHaveLength(1));
    a.send({type:"chat.send", text:"two"});
    a.send({type:"session.watch", sessionId});
    expect((await a.next("session.history")).messages.map((m:any)=>m.content)).toEqual(["one"]);
    expect(stub.inputs).toHaveLength(1);
  } finally { release(); }
  expect((await a.next("chat.completed")).outcome.finalResponse).toBe("reply one");
  expect((await a.next("chat.completed",1)).outcome.finalResponse).toBe("reply two");
  expect(stub.inputs[1].body.messages.at(-1)).toMatchObject({role:"tool",tool_call_id:"fixture"});
  a.ws.close();
  const b = await client(gw.port);
  expect((await b.next("gateway.snapshot")).state.defaultSessionId).toBe(sessionId);
  b.send({type:"session.watch",sessionId});
  expect((await b.next("session.history")).messages.filter((m:any)=>m.content && m.role!=="tool")
    .map((m:any)=>m.content)).toEqual(["one","reply one","two","reply two"]);
});

it("enforces the operator bearer on HTTP/WS and rejects non-loopback listeners", async () => {
  const f = fixture();
  vi.stubEnv("MYCLAW_GATEWAY_TOKEN", token);
  await expect(startGatewayServer({config:{...f.config,gateway:{...f.config.gateway,host:"0.0.0.0"}}}))
    .rejects.toThrow("must bind to loopback");
  const gw = await gateway(f);
  const url = `http://127.0.0.1:${gw.port}/api/snapshot`;
  const headers = {Authorization:`Bearer ${token}`};
  expect((await fetch(url)).status).toBe(403);
  expect((await fetch(url,{headers})).status).toBe(200);
  expect((await fetch(url,{headers:{...headers,Origin:"https://unrelated.invalid"}})).status).toBe(403);
  const denied = new WebSocket(`ws://127.0.0.1:${gw.port}/ws`);
  expect(await new Promise(resolve => {
    denied.once("unexpected-response",(_,r)=>{r.resume();resolve(r.statusCode);});
    denied.once("error",()=>resolve(undefined));
  })).toBe(403);
  const a = await client(gw.port,{headers});
  expect((await a.next("gateway.snapshot")).state.defaultSessionId).toBeTruthy();
});

it("keeps approval decisions scoped to the active chat", async () => {
  const f = fixture();
  f.config.approvals.mode = "always-ask";
  const gw = await gateway(f);
  const a = await client(gw.port);
  const b = await client(gw.port);
  const sessionId = (await a.next("gateway.snapshot")).state.defaultSessionId;
  b.send({type:"session.create",title:"Separate chat"});
  await b.next("session.created");
  const outcome = gw.approvals.checkOrRequestApproval({sessionId,command:"echo harmless",cwd:f.config.workspaceDir});
  const {request} = await a.next("approval.requested");
  expect(b.packets.some(p=>p.type==="approval.requested")).toBe(false);
  b.send({type:"approval.resolve",approvalId:request.id,decision:"deny"});
  expect((await b.next("gateway.error")).error).toMatch(/unavailable/);
  expect(gw.approvals.listPending()).toHaveLength(1);
  a.send({type:"approval.resolve",approvalId:request.id,decision:"deny"});
  expect((await outcome).approved).toBe(false);
});

it("forwards only the new turn to OpenClaw using one identity across reconnect, with no fallback", async () => {
  const f = fixture();
  const upstream = await model(body => body.messages[0].content==="failure" ? 503 : {content:"upstream reply"});
  vi.stubEnv("MYCLAW_OPENCLAW_URL",upstream.url);
  vi.stubEnv("MYCLAW_OPENCLAW_TOKEN","upstream-test-token");
  const gw = await gateway(f);
  const a = await client(gw.port);
  const { defaultSessionId:sessionId, model: activeModel } = (await a.next("gateway.snapshot")).state;
  expect(activeModel).toBe("openclaw/default");
  a.send({type:"chat.send",text:"hello"});
  expect((await a.next("chat.completed")).outcome.finalResponse).toBe("upstream reply");
  a.ws.close();
  const b = await client(gw.port);
  b.send({type:"chat.send",sessionId,text:"failure"});
  expect((await b.next("chat.completed")).outcome).toMatchObject({status:"failed",finalResponse:"OpenClaw request failed (HTTP 503)"});
  expect(upstream.inputs).toEqual(["hello","failure"].map(content=>({
    path:"/v1/chat/completions",authorization:"Bearer upstream-test-token",
    body:{model:"openclaw/default",user:`myclaw:${sessionId}`,messages:[{role:"user",content}]}
  })));
});


it("selects an allowlisted native model, uses the exact tag and persists across reconnect", async () => {
  const f = fixture();
  vi.stubEnv("MYCLAW_GATEWAY_MODELS", "ollama:qwen2.5:7b");
  const upstream = await model(body => ({content: body.model}));
  f.config.llm = {...f.config.llm, provider:"ollama", model:"fixture-default", baseUrl:upstream.url+"/v1"};
  const gw = await gateway(f);
  const a = await client(gw.port);
  const state = (await a.next("gateway.snapshot")).state;
  expect(state.modelPicker.options.map((m:any)=>m.id)).toEqual(["fixture-default","ollama:qwen2.5:7b"]);
  a.send({type:"model.select",modelId:"ollama:not-listed"});
  expect((await a.next("gateway.error")).error).toMatch(/not enabled/);
  a.send({type:"model.select",modelId:"ollama:qwen2.5:7b"});
  expect((await a.next("model.changed")).modelPicker.selectedId).toBe("ollama:qwen2.5:7b");
  a.send({type:"chat.send",text:"which model"});
  expect((await a.next("chat.completed")).outcome.finalResponse).toBe("qwen2.5:7b");
  a.ws.close();

  const b = await client(gw.port);
  expect((await b.next("gateway.snapshot")).state.modelPicker.selectedId).toBe("ollama:qwen2.5:7b");
  b.send({type:"session.create",title:"New chat"});
  await b.next("session.created");
  b.send({type:"chat.send",text:"model in fresh chat"});
  expect((await b.next("chat.completed")).outcome.finalResponse).toBe("fixture-default");
});

it("passes the selected OpenClaw provider/model as an override without changing the agent or session", async () => {
  const f = fixture();
  const upstream = await model(() => ({content:"reply"}));
  vi.stubEnv("MYCLAW_OPENCLAW_URL",upstream.url);
  vi.stubEnv("MYCLAW_OPENCLAW_TOKEN","upstream-test-token");
  vi.stubEnv("MYCLAW_OPENCLAW_MODELS","openai/gpt-fixture");
  const gw = await gateway(f);
  const a = await client(gw.port);
  const { state } = await a.next("gateway.snapshot");
  a.send({type:"model.select",modelId:"openai/gpt-fixture"});
  a.send({type:"chat.send",text:"first"});
  await a.next("chat.completed");
  a.send({type:"model.select",modelId:"openclaw/default"});
  await a.next("model.changed",1);
  a.send({type:"chat.send",text:"second"});
  await a.next("chat.completed",1);
  expect(upstream.inputs.map(x=>x.override)).toEqual(["openai/gpt-fixture",undefined]);
  expect(upstream.inputs.map(x=>x.body.model)).toEqual(["openclaw/default","openclaw/default"]);
  expect(upstream.inputs.map(x=>x.body.user)).toEqual(Array(2).fill(`myclaw:${state.defaultSessionId}`));
});
