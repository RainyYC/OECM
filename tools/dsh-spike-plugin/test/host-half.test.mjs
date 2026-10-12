/*
 * OECM — P6 插件宿主半边的测试（**零依赖**：Node 自带的 node:test）
 *
 * ⚠️ 为什么这个模块没有测试框架也要有测试：
 *    宿主半边里最要紧的两件事都**看不见**——
 *    ① 令牌只在宿主进程里流转（一旦漏进响应体，面板会照常工作，没人会发现）
 *    ② 四类错误必须可区分（混成一句"取数失败"，运维就得挨个猜）
 *    这两条都只能靠断言钉住。
 *
 * 跑法：node --test tools/dsh-spike-plugin/test/*.test.mjs
 *      （⚠️ `node --test <目录>` 在 Node 24 上会被当成模块路径 ⇒ MODULE_NOT_FOUND，别用目录形式）
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtemp, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { apply, ErrorCode, fetchReport, readConfig, readToken, ROUTE_PATH, SpikeConfigError } from "../lib/index.js";

/** 造一个只含 human 行的令牌文件（0600 语义在 OECM 侧保证，这里只管内容）。 */
async function tokenFile(text = "TOKEN-human Human human\nTOKEN-agent Bot agent\n") {
  const dir = await mkdtemp(join(tmpdir(), "oecm-spike-"));
  const path = join(dir, "api-auth.tsv");
  await writeFile(path, text, { mode: 0o600 });
  return path;
}

const okConfig = async (extra = {}) => ({
  apiBase: "http://127.0.0.1:3921",
  tokenFile: await tokenFile(),
  timeoutMs: 2000,
  ...extra,
});

/** 造一个 fetch 替身。 */
function fakeFetch(outcome) {
  return async () => {
    if (outcome.throws !== undefined) throw outcome.throws;
    return {
      status: outcome.status,
      ok: outcome.status >= 200 && outcome.status < 300,
      text: async () => outcome.body ?? "",
    };
  };
}

// ===========================================================================
// ① 配置：令牌本体一律拒绝（这是本笔的硬性要求："要能报错而不是静默接受"）
// ===========================================================================

test("配置里出现 token ⇒ 启动即拒绝，且说清正确做法", () => {
  assert.throws(
    () => readConfig({ apiBase: "http://127.0.0.1:3921", token: "oecm_abc123" }),
    (e) => e instanceof SpikeConfigError && /只接受令牌文件路径/.test(e.message) && /token/.test(e.message),
  );
});

test("其它疑似凭据键同样拒绝（apiToken / authorization / secret / password）", () => {
  for (const key of ["apiToken", "authorization", "secret", "password", "credentialFile", "apiKey"]) {
    assert.throws(
      () => readConfig({ apiBase: "http://127.0.0.1:3921", tokenFile: "/tmp/api-auth.tsv", [key]: "x" }),
      SpikeConfigError,
      `键 ${key} 应当被拒`,
    );
  }
});

test("把令牌误填进 tokenFile（不是路径）⇒ 拒绝，并点明它应该是路径", () => {
  assert.throws(
    () => readConfig({ apiBase: "http://127.0.0.1:3921", tokenFile: "oecm_abc123" }),
    (e) => e instanceof SpikeConfigError && /绝对路径/.test(e.message),
  );
});

test("缺少 apiBase / tokenFile ⇒ 拒绝（不静默用默认值）", () => {
  assert.throws(() => readConfig({ tokenFile: "/tmp/x" }), /缺少 apiBase/);
  assert.throws(() => readConfig({ apiBase: "http://127.0.0.1:3921" }), /缺少 tokenFile/);
});

test("apiBase 默认只允许回环；非回环要显式 allowNonLoopback", () => {
  assert.throws(() => readConfig({ apiBase: "http://10.1.0.9:3921", tokenFile: "/tmp/x" }), /非回环/);
  const cfg = readConfig({ apiBase: "http://10.1.0.9:3921", tokenFile: "/tmp/x", allowNonLoopback: true });
  assert.equal(cfg.apiBase, "http://10.1.0.9:3921");
});

test("合法配置归一化：去掉末尾斜杠、保留路径前缀", () => {
  const cfg = readConfig({ apiBase: "http://127.0.0.1:3921/", tokenFile: "/tmp/x" });
  assert.equal(cfg.apiBase, "http://127.0.0.1:3921");
  assert.equal(cfg.timeoutMs, 5000);
});

// ===========================================================================
// ② 令牌文件：只取 human 那一行的令牌
// ===========================================================================

test("只取 human 行的令牌（agent 令牌会让审计把'人看的'记成'Agent 读的'）", async () => {
  assert.equal(await readToken(await tokenFile()), "TOKEN-human");
});

test("令牌文件里没有 human 行 ⇒ 明确报错（而不是随便拿一条）", async () => {
  const path = await tokenFile("TOKEN-agent Bot agent\n");
  await assert.rejects(() => readToken(path), /没有 human/);
});

test("令牌文件读不到 ⇒ 报错里含**文件名**，但**不含任何令牌**", async () => {
  const e = await readToken("/nonexistent/api-auth.tsv").catch((err) => err);
  assert.match(e.message, /api-auth\.tsv/);
  assert.doesNotMatch(e.message, /TOKEN/);
});

// ===========================================================================
// ③ 错误映射：四类必须可区分
// ===========================================================================

test("上游 404 ⇒ NO_REPORT（口径：还没跑过巡检）", async () => {
  const r = await fetchReport(await okConfig(), { fetch: fakeFetch({ status: 404 }) });
  assert.equal(r.status, 404);
  assert.equal(r.body.error.code, ErrorCode.NO_REPORT);
  assert.match(r.body.error.detail, /check run/);
});

test("上游 401/403 ⇒ AUTH_REJECTED（与'网络不通'分开）", async () => {
  for (const status of [401, 403]) {
    const r = await fetchReport(await okConfig(), { fetch: fakeFetch({ status }) });
    assert.equal(r.body.error.code, ErrorCode.AUTH_REJECTED);
    assert.match(r.body.error.message, /拒绝/);
  }
});

test("连不上 / 超时 ⇒ API_UNREACHABLE，且 detail 里给出原因", async () => {
  const boom = Object.assign(new Error("connect ECONNREFUSED 127.0.0.1:3921"), { name: "TypeError" });
  const r = await fetchReport(await okConfig(), { fetch: fakeFetch({ throws: boom }) });
  assert.equal(r.status, 502);
  assert.equal(r.body.error.code, ErrorCode.API_UNREACHABLE);
  assert.match(r.body.error.detail, /ECONNREFUSED/);
});

test("令牌文件读不到 ⇒ TOKEN_UNREADABLE（不是 API_UNREACHABLE）", async () => {
  const r = await fetchReport({ apiBase: "http://127.0.0.1:3921", tokenFile: "/nonexistent/api-auth.tsv", timeoutMs: 1000 }, { fetch: fakeFetch({ status: 200, body: "{}" }) });
  assert.equal(r.body.error.code, ErrorCode.TOKEN_UNREADABLE);
});

test("成功 ⇒ ok:true 且原样带回报告", async () => {
  const payload = { device: "PORT1", counts: { results: 95 }, reports: [], notRun: [] };
  const r = await fetchReport(await okConfig(), { fetch: fakeFetch({ status: 200, body: JSON.stringify(payload) }) });
  assert.equal(r.status, 200);
  assert.equal(r.body.ok, true);
  assert.deepEqual(r.body.report, payload);
  assert.match(r.body.upstream, /\/api\/inspection-report$/);
});

// ===========================================================================
// ④ ★ 令牌不进客户端：响应体里**任何位置**都不得出现令牌
// ===========================================================================

test("★ 成功路径的响应体里不含令牌（逐字 grep）", async () => {
  const cfg = await okConfig();
  const r = await fetchReport(cfg, { fetch: fakeFetch({ status: 200, body: JSON.stringify({ device: "PORT1", counts: {}, reports: [], notRun: [] }) }) });
  const serialized = JSON.stringify(r.body);
  assert.doesNotMatch(serialized, /TOKEN-human/);
  assert.doesNotMatch(serialized, /TOKEN-agent/);
  assert.doesNotMatch(serialized, /Bearer/i);
  assert.doesNotMatch(serialized, /authorization/i);
});

test("★ 失败路径（含鉴权被拒）的响应体里同样不含令牌", async () => {
  const cfg = await okConfig();
  for (const outcome of [{ status: 401 }, { status: 404 }, { throws: new Error("boom") }]) {
    const r = await fetchReport(cfg, { fetch: fakeFetch(outcome) });
    assert.doesNotMatch(JSON.stringify(r.body), /TOKEN-human|Bearer|authorization/i);
  }
});

test("★ 注册的路由：handler 把信封 JSON 写回，且**带上令牌去调上游**（令牌只走宿主这一跳）", async () => {
  const cfg = await okConfig();
  const seen = [];
  const registered = [];
  const ctx = {
    effect: (fn) => fn(),
    webServer: { register: (route) => { registered.push(route); return () => {}; } },
    logger: { info: () => {} },
  };
  apply(ctx, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });

  assert.equal(registered.length, 1);
  assert.equal(registered[0].path, ROUTE_PATH);
  assert.equal(registered[0].kind, "exact");

  // 用假 fetch 替掉全局的（handler 内部用 globalThis.fetch）
  const original = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen.push({ url, auth: init?.headers?.authorization });
    return { status: 200, ok: true, text: async () => JSON.stringify({ device: "PORT1", counts: { results: 95 }, reports: [], notRun: [] }) };
  };
  try {
    let status = null;
    let body = "";
    await registered[0].handler(
      { method: "GET" },
      { writeHead: (s) => { status = s; }, end: (p) => { body = p ?? ""; } },
    );
    assert.equal(status, 200);
    assert.match(body, /"ok":true/);
    assert.doesNotMatch(body, /TOKEN-human/);
    // ★ 令牌确实**只**出现在宿主发给 OECM 的那一次请求头里
    assert.equal(seen.length, 1);
    assert.equal(seen[0].auth, "Bearer TOKEN-human");
    assert.match(seen[0].url, /^http:\/\/127\.0\.0\.1:3921\/api\/inspection-report$/);
  } finally {
    globalThis.fetch = original;
  }
});

test("非 GET/HEAD ⇒ 405（不给任何写入口）", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });

  let status = null;
  await registered[0].handler({ method: "POST" }, { writeHead: (s) => { status = s; }, end: () => {} });
  assert.equal(status, 405);
});

test("配置非法时 apply **抛**（插件起不来，而不是'起来了但读不到令牌'）", () => {
  assert.throws(
    () => apply({ effect: (fn) => fn(), webServer: { register: () => () => {} }, logger: { info: () => {} } }, { apiBase: "http://127.0.0.1:1", token: "x" }),
    SpikeConfigError,
  );
});
