#!/usr/bin/env node
/*
 * NMLite — DSH 封闭验收用的**假模型**（OpenAI 兼容的 `/v1/chat/completions`）
 *
 * 【为什么要写它】
 *  "封闭之后 Agent 手里还有没有 `plugin_manager` 这个工具"是**运行期**的事实：
 *  只 dump 配置只能看到 row 的 disabled 状态，看不到"工具注册表里到底有没有它"。
 *  而观察工具注册表最直接的位置，就是**模型收到的那次请求**——它有 `tools` 数组。
 *  于是：起一个假模型 → 让真 DSH 跑一次 headless 会话 → 把请求里的 `tools` 记下来。
 *
 * 【它做什么】
 *   ① 每个请求都记：`tools` 里的工具名清单、模型名、消息条数（**不记**正文以外的隐私）
 *   ② 第一个请求：**强行**发一个对 `--probe-tool`（缺省 plugin_manager）的 tool_call
 *      —— 不管它有没有被广告出来。于是"工具不可用"就有了两种可观察的结果：
 *         · 它没在 `tools` 里 ⇒ 未广告；
 *         · 强行调用它 ⇒ 宿主的回应（错误文本）会被记成 tool 结果。
 *   ③ 后续请求（带回 tool 结果）：记下结果并回一句结束语，让会话收敛。
 *
 * 用法：node fake-model.mjs --port 3931 --log /tmp/fake-model.jsonl [--probe-tool plugin_manager]
 */
import { createServer } from "node:http";
import { appendFileSync } from "node:fs";

const args = process.argv.slice(2);
const arg = (name, dflt) => {
  const i = args.indexOf(`--${name}`);
  return i >= 0 && args[i + 1] !== undefined ? args[i + 1] : dflt;
};
const PORT = Number(arg("port", "3931"));
const LOG = arg("log", "/tmp/fake-model.jsonl");
const PROBE_TOOL = arg("probe-tool", "plugin_manager");
const MODEL = arg("model", "fake-1");
const PROBE_ARGS = arg("probe-args", '{"action":"list"}');

const log = (obj) => appendFileSync(LOG, JSON.stringify({ at: new Date().toISOString(), ...obj }) + "\n");

function readBody(req) {
  return new Promise((resolve) => {
    let data = "";
    req.on("data", (c) => (data += c));
    req.on("end", () => resolve(data));
  });
}

/** 把一次请求里我们关心的东西提出来（工具名清单是关键证据）。 */
function summarize(body) {
  const tools = Array.isArray(body.tools) ? body.tools : [];
  const names = tools
    .map((t) => t?.function?.name ?? t?.name)
    .filter((n) => typeof n === "string");
  const messages = Array.isArray(body.messages) ? body.messages : [];
  const toolResults = messages.filter((m) => m.role === "tool");
  return {
    model: body.model,
    stream: body.stream === true,
    toolNames: names,
    toolCount: names.length,
    messageCount: messages.length,
    // 工具结果（宿主对"调用 plugin_manager"的回应就在这里）
    toolResults: toolResults.map((m) => ({
      name: m.name ?? m.tool_call_id ?? null,
      content: typeof m.content === "string" ? m.content.slice(0, 600) : JSON.stringify(m.content)?.slice(0, 600),
    })),
  };
}

function toolCallChunk() {
  return {
    id: `call_${Date.now()}`,
    type: "function",
    function: { name: PROBE_TOOL, arguments: PROBE_ARGS },
  };
}

const server = createServer(async (req, res) => {
  if (!req.url?.startsWith("/v1/chat/completions")) {
    res.writeHead(404).end("not found");
    return;
  }
  const body = JSON.parse((await readBody(req)) || "{}");
  const info = summarize(body);
  // ⚠️ 判定必须按"这次请求是不是**带工具的 Agent 轮**"，不能按消息条数：
  //    非 Agent 轮（生成标题之类）也会带 2 条消息但没有 tools —— 在那里发 tool_call
  //    等于对着空气探测（第一版就是这么错的：真正的 Agent 轮被误判成 follow-up，
  //    于是"强行调用 plugin_manager"这一步根本没发生）。
  const hasTools = info.toolCount > 0;
  const hasToolResult = info.toolResults.length > 0;
  const kind = hasToolResult ? "after-tool" : hasTools ? "tool-turn" : "no-tools";
  const probe = kind === "tool-turn"; // ★ 只在带工具的 Agent 轮上探测
  log({ kind, probe, ...info });

  const id = "chatcmpl-fake";
  const created = Math.floor(Date.now() / 1000);

  if (body.stream !== true) {
    // 非流式：一次性 JSON（用得上就留着，DSH 默认是流式）
    const payload = probe
      ? { role: "assistant", content: null, tool_calls: [toolCallChunk()] }
      : { role: "assistant", content: "PROBE-DONE" };
    res.writeHead(200, { "content-type": "application/json" }).end(
      JSON.stringify({ id, object: "chat.completion", created, model: MODEL, choices: [{ index: 0, message: payload, finish_reason: probe ? "tool_calls" : "stop" }] }),
    );
    return;
  }

  res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache", connection: "keep-alive" });
  const send = (obj) => res.write(`data: ${JSON.stringify(obj)}\n\n`);
  const chunk = (delta, finish = null) => ({
    id,
    object: "chat.completion.chunk",
    created,
    model: MODEL,
    choices: [{ index: 0, delta, finish_reason: finish }],
  });

  send(chunk({ role: "assistant", content: probe ? "" : "PROBE-DONE" }));
  if (probe) send(chunk({ tool_calls: [{ index: 0, ...toolCallChunk() }] }));
  send(chunk({}, probe ? "tool_calls" : "stop"));
  res.write("data: [DONE]\n\n");
  res.end();
});

server.listen(PORT, "127.0.0.1", () => {
  log({ kind: "listen", port: PORT, probeTool: PROBE_TOOL });
  console.log(`fake-model listening on http://127.0.0.1:${PORT}/v1 (log=${LOG}, probe=${PROBE_TOOL})`);
});
