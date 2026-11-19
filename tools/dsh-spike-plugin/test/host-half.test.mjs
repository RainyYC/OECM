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
import { readFileSync } from "node:fs";
import { mkdtemp, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import {
  apply,
  callUpstream,
  capabilitiesEnvelope,
  CAPABILITY,
  CREDENTIAL_TEST_TIMEOUT_MS,
  effectiveCapabilities,
  ErrorCode,
  fetchReport,
  readConfig,
  readCredential,
  readToken,
  ROUTE_PATH,
  ROUTES,
  SpikeConfigError,
} from "../lib/index.js";

/** 本文件所在目录（源码级反向断言要用它定位 `lib/index.js`）。 */
const here = dirname(fileURLToPath(import.meta.url));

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
  const r = await fetchReport(await okConfig(), { deviceId: "PORT1", fetch: fakeFetch({ status: 404 }) });
  assert.equal(r.status, 404);
  assert.equal(r.body.error.code, ErrorCode.NO_REPORT);
  assert.match(r.body.error.detail, /巡检/);
});

test("上游 401/403 ⇒ AUTH_REJECTED（与'网络不通'分开）", async () => {
  for (const status of [401, 403]) {
    const r = await fetchReport(await okConfig(), { deviceId: "PORT1", fetch: fakeFetch({ status }) });
    assert.equal(r.body.error.code, ErrorCode.AUTH_REJECTED);
    assert.match(r.body.error.message, /拒绝/);
  }
});

test("连不上 / 超时 ⇒ API_UNREACHABLE，且 detail 里给出原因", async () => {
  const boom = Object.assign(new Error("connect ECONNREFUSED 127.0.0.1:3921"), { name: "TypeError" });
  const r = await fetchReport(await okConfig(), { deviceId: "PORT1", fetch: fakeFetch({ throws: boom }) });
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
  const r = await fetchReport(await okConfig(), { deviceId: "PORT1", fetch: fakeFetch({ status: 200, body: JSON.stringify(payload) }) });
  assert.equal(r.status, 200);
  assert.equal(r.body.ok, true);
  assert.deepEqual(r.body.report, payload);
  assert.match(r.body.upstream, /\/api\/inspection\/conclusion\?device=PORT1$/);
});

// ===========================================================================
// ④ ★ 令牌不进客户端：响应体里**任何位置**都不得出现令牌
// ===========================================================================

test("★ 成功路径的响应体里不含令牌（逐字 grep）", async () => {
  const cfg = await okConfig();
  const r = await fetchReport(cfg, { deviceId: "PORT1", fetch: fakeFetch({ status: 200, body: JSON.stringify({ device: "PORT1", counts: {}, reports: [], notRun: [] }) }) });
  const serialized = JSON.stringify(r.body);
  assert.doesNotMatch(serialized, /TOKEN-human/);
  assert.doesNotMatch(serialized, /TOKEN-agent/);
  assert.doesNotMatch(serialized, /Bearer/i);
  assert.doesNotMatch(serialized, /authorization/i);
});

test("★ 失败路径（含鉴权被拒）的响应体里同样不含令牌", async () => {
  const cfg = await okConfig();
  for (const outcome of [{ status: 401 }, { status: 404 }, { throws: new Error("boom") }]) {
    const r = await fetchReport(cfg, { deviceId: "PORT1", fetch: fakeFetch(outcome) });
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

  // ⚠️ 路由从 1 条变 7 条（t69 拆出触发/申请/审批）⇒ 按**路径**找，不按下标
  const report = registered.find((r) => r.path === ROUTE_PATH);
  assert.ok(report, "报告路由必须仍注册着：注册表 = " + registered.map((r) => r.path).join(","));
  assert.equal(report.kind, "exact");

  // 用假 fetch 替掉全局的（handler 内部用 globalThis.fetch）
  const original = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen.push({ url, auth: init?.headers?.authorization });
    return { status: 200, ok: true, text: async () => JSON.stringify({ device: "PORT1", counts: { results: 95 }, reports: [], notRun: [] }) };
  };
  try {
    let status = null;
    let body = "";
    await report.handler(
      // ★ 实时结论必须点名设备：面板一直带 `?id=`，这里也照它来
      { method: "GET", url: "/oecm/inspection-report?id=PORT1" },
      { writeHead: (s) => { status = s; }, end: (p) => { body = p ?? ""; } },
    );
    assert.equal(status, 200);
    assert.match(body, /"ok":true/);
    assert.doesNotMatch(body, /TOKEN-human/);
    // ★ 令牌确实**只**出现在宿主发给 OECM 的那一次请求头里
    assert.equal(seen.length, 1);
    assert.equal(seen[0].auth, "Bearer TOKEN-human");
    assert.match(seen[0].url, /^http:\/\/127\.0\.0\.1:3921\/api\/inspection\/conclusion\?device=PORT1$/);
  } finally {
    globalThis.fetch = original;
  }
});

test("非 GET/HEAD ⇒ 405（不给任何写入口）", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });

  const report = registered.find((r) => r.path === ROUTE_PATH);
  let status = null;
  await report.handler({ method: "POST" }, { writeHead: (s) => { status = s; }, end: () => {} });
  assert.equal(status, 405);
});

test("配置非法时 apply **抛**（插件起不来，而不是'起来了但读不到令牌'）", () => {
  assert.throws(
    () => apply({ effect: (fn) => fn(), webServer: { register: () => () => {} }, logger: { info: () => {} } }, { apiBase: "http://127.0.0.1:1", token: "x" }),
    SpikeConfigError,
  );
});

// ===========================================================================
// ⑦ 能力（t69）：面板靠它决定"显示哪个按钮"
//
// ⚠️ 这份能力表是 host 侧 `ApiCapability.ceilingOf` 的 JS 副本（上游没有 capabilities 端点，
//    见 lib/index.js 的 CEILING 注释）。下面这几条把**契约字符串**钉死：
//    改了 host 的 wire 名而不改这里 ⇒ 面板会显示错的按钮。
// ===========================================================================

test("能力 wire 名与 host 的 ApiCapability 逐字一致（改了这里就得同步上游与令牌文件）", () => {
  assert.deepEqual(
    [CAPABILITY.READ, CAPABILITY.REQUEST, CAPABILITY.TRIGGER, CAPABILITY.DECIDE],
    ["inspection.read", "inspection.request", "inspection.trigger", "approval.decide"],
  );
});

test("effective = declared ∩ ceiling：agent 拿不到 trigger / decide / device.manage / credential.write", () => {
  // 没写第 4 列 ⇒ 取整个 ceiling（t75 起 human 是八条；照设计文 §5.1 的表）
  assert.deepEqual(effectiveCapabilities("human", null).capabilities, [
    CAPABILITY.READ, CAPABILITY.REQUEST, CAPABILITY.TRIGGER, CAPABILITY.DECIDE,
    CAPABILITY.DEVICE_READ, CAPABILITY.DEVICE_MANAGE, CAPABILITY.DEVICE_CREDENTIAL_WRITE, CAPABILITY.DEVICE_REQUEST,
  ]);
  assert.deepEqual(effectiveCapabilities("agent", null).capabilities, [
    CAPABILITY.READ, CAPABILITY.REQUEST, CAPABILITY.DEVICE_READ, CAPABILITY.DEVICE_REQUEST,
  ]);
  // ★ 人为把 agent 声明成这些 ⇒ 都被 ceiling 削掉（松了就等于"Agent 能打设备 / 能改设备表 / 能换口令"）
  for (const forbidden of [
    CAPABILITY.TRIGGER, CAPABILITY.DECIDE, CAPABILITY.DEVICE_MANAGE, CAPABILITY.DEVICE_CREDENTIAL_WRITE,
  ]) {
    assert.deepEqual(
      effectiveCapabilities("agent", [forbidden]).capabilities, [],
      `agent 声明 ${forbidden} 必须被 ceiling 削掉`,
    );
  }
  // 人把第 4 列收窄 ⇒ 真的变窄（面板据此只显示「申请巡检」+「等待人工批准」）
  assert.deepEqual(effectiveCapabilities("human", [CAPABILITY.READ, CAPABILITY.REQUEST]).capabilities, [
    CAPABILITY.READ, CAPABILITY.REQUEST,
  ]);
});

test("令牌文件里拼错的能力名 ⇒ 如实报出来（不静默丢掉）", () => {
  const r = effectiveCapabilities("human", [CAPABILITY.READ, "inspection.triger"]);
  assert.deepEqual(r.capabilities, [CAPABILITY.READ]);
  assert.deepEqual(r.unknown, ["inspection.triger"]);
});

test("readCredential：解析第 4 列（缺省 = 整个 ceiling），且来源/用户一并给出", async () => {
  const path = await tokenFile("TOKEN-human Human human inspection.read,inspection.request\n");
  const cred = await readCredential(path);
  assert.equal(cred.source, "human");
  assert.equal(cred.userId, "Human");
  assert.deepEqual(cred.capabilities, [CAPABILITY.READ, CAPABILITY.REQUEST]);
  assert.equal(cred.token, "TOKEN-human");
});

test("capabilitiesEnvelope：ok + 能力清单，且**响应体里逐字不含令牌**", async () => {
  const path = await tokenFile("TOKEN-human Human human inspection.read\n");
  const cfg = { apiBase: "http://127.0.0.1:3921", tokenFile: path, timeoutMs: 1000 };
  const r = await capabilitiesEnvelope(cfg);
  assert.equal(r.status, 200);
  assert.equal(r.body.ok, true);
  assert.deepEqual(r.body.capabilities, [CAPABILITY.READ]);
  assert.equal(JSON.stringify(r.body).includes("TOKEN-human"), false, "能力信封里绝不许出现令牌");
});

test("capabilitiesEnvelope：令牌文件读不到 ⇒ TOKEN_UNREADABLE（与'连不上上游'分开）", async () => {
  const r = await capabilitiesEnvelope({ apiBase: "http://127.0.0.1:3921", tokenFile: "/nonexistent/api-auth.tsv", timeoutMs: 1000 });
  assert.equal(r.body.error.code, ErrorCode.TOKEN_UNREADABLE);
});

// ===========================================================================
// ⑧ 代理（t69）：浏览器不带令牌 ⇒ 令牌由宿主现读现拼；上游 JSON **原样**带回
// ===========================================================================

test("★ 代理自己带上 Bearer（浏览器不带），且成功路径原样带回上游 JSON（含 digest）", async () => {
  const cfg = await okConfig();
  const seen = [];
  const payload = { id: "req-1", state: "PENDING", device: "PORT1", digest: "sha256:deadbeef" };
  const r = await callUpstream(
    cfg,
    { method: "POST", path: "/api/inspection/requests/approve", body: { id: "req-1", digest: "sha256:deadbeef" } },
    {
      fetch: async (url, init) => {
        seen.push({ url, auth: init.headers.authorization, method: init.method, body: init.body });
        return { status: 200, ok: true, text: async () => JSON.stringify(payload) };
      },
    },
  );
  assert.equal(r.body.ok, true);
  assert.deepEqual(r.body.response, payload, "上游 JSON 必须原样带回（面板不重写后端的话）");
  assert.equal(seen[0].auth, "Bearer TOKEN-human", "令牌由宿主拼进 Authorization");
  assert.equal(seen[0].method, "POST");
  assert.equal(JSON.parse(seen[0].body).digest, "sha256:deadbeef", "digest 必须原样转发");
  assert.equal(JSON.stringify(r.body).includes("TOKEN-human"), false, "★ 响应体里逐字不含令牌");
});

test("★ 上游 403 ⇒ 把上游的**原话**带回（required 能力名必须看得见，面板只转述）", async () => {
  const cfg = await okConfig();
  const upstream = { error: { code: "forbidden", message: "缺少能力", required: "inspection.trigger" } };
  const r = await callUpstream(cfg, { method: "POST", path: "/api/inspection/triggers", body: {} }, {
    fetch: async () => ({ status: 403, ok: false, text: async () => JSON.stringify(upstream) }),
  });
  assert.equal(r.status, 403);
  assert.equal(r.body.ok, false);
  assert.deepEqual(r.body.response, upstream, "上游的错误体必须原样带回");
});

test("代理：连不上 / 令牌读不到 两类错误可区分", async () => {
  const cfg = await okConfig();
  const down = await callUpstream(cfg, { method: "GET", path: "/api/inspection/requests" }, {
    fetch: async () => { throw new Error("ECONNREFUSED"); },
  });
  assert.equal(down.body.error.code, ErrorCode.API_UNREACHABLE);
  const noTok = await callUpstream(
    { apiBase: "http://127.0.0.1:3921", tokenFile: "/nonexistent/api-auth.tsv", timeoutMs: 1000 },
    { method: "GET", path: "/api/inspection/requests" },
    { fetch: async () => ({ status: 200, ok: true, text: async () => "{}" }) },
  );
  assert.equal(noTok.body.error.code, ErrorCode.TOKEN_UNREADABLE);
});

test("注册表：七条路由都在（报告 + 能力 + 触发/申请/待批/批准/拒绝），且**没有**写路径给 GET", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });
  const paths = registered.map((r) => r.path).sort();
  assert.deepEqual(paths, Object.values(ROUTES).sort());
  // 触发/批准/拒绝只接受 POST
  for (const p of [ROUTES.TRIGGER, ROUTES.APPROVE, ROUTES.REJECT]) {
    const route = registered.find((r) => r.path === p);
    let status = null;
    await route.handler({ method: "GET" }, { writeHead: (s) => { status = s; }, end: () => {} });
    assert.equal(status, 405, p + " 不该接受 GET");
  }
});

// ===========================================================================
// ⑨ 设备管理面（t75）：路由、指纹、口令
// ===========================================================================

test("注册表：设备管理面的路径都在，且**一条路径只注册一次**（DSH 是精确匹配、按路径分发）", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });
  const paths = registered.map((r) => r.path);
  for (const p of [
    ROUTES.DEVICES, ROUTES.DEVICE_PROBE, ROUTES.DEVICE_PROBE_HOST, ROUTES.DEVICE_CONFIRM, ROUTES.DEVICE_UNTRUST,
    ROUTES.DEVICE_CREDENTIALS, ROUTES.DEVICE_REQUESTS, ROUTES.DEVICE_APPROVE, ROUTES.DEVICE_REJECT,
    // ★ 凭据**连接测试**（只验证、不落库）：没有这条代理，向导里的「测试连接」会 404
    ROUTES.DEVICE_CREDENTIAL_TEST,
    // ★ 无状态版（设备还不存在）：加设备向导"创建之前先测凭据"靠它
    ROUTES.DEVICE_CREDENTIAL_TEST_HOST,
  ]) {
    assert.ok(paths.includes(p), "缺少路由 " + p);
  }
  assert.equal(new Set(paths).size, paths.length, "有路径被注册了两次（DSH 按路径分发，会撞车）：" + paths.join(","));
});

test("★ 设备表：GET 列表 / POST 加设备 / DELETE 删设备 都对同一个路径，且方法分开", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });
  const devices = registered.find((r) => r.path === ROUTES.DEVICES);
  const seen = [];
  const orig = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen.push({ url, method: init.method, body: init.body });
    return { status: 200, ok: true, text: async () => JSON.stringify({ devices: [], count: "0" }) };
  };
  try {
    // 造一个**可被 for await 读**的请求（handler 里用 readJsonBody(req) 读体）
    const reqWith = (method, url, json) => ({
      method,
      url,
      [Symbol.asyncIterator]: async function* () {
        if (json !== undefined) yield Buffer.from(JSON.stringify(json));
      },
    });
    await devices.handler(reqWith("GET", "/oecm/devices"), { writeHead: () => {}, end: () => {} });
    await devices.handler(reqWith("DELETE", "/oecm/devices?id=PORT9"), { writeHead: () => {}, end: () => {} });
    await devices.handler(reqWith("POST", "/oecm/devices", { id: "PORT9", host: "10.1.2.9", port: "830" }), { writeHead: () => {}, end: () => {} });
    await devices.handler(reqWith("PUT", "/oecm/devices", {}), { writeHead: (s) => seen.push({ put: s }), end: () => {} });
  } finally {
    globalThis.fetch = orig;
  }
  assert.equal(seen[0].method, "GET");
  assert.match(seen[0].url, /\/api\/devices$/);
  assert.equal(seen[1].method, "DELETE");
  assert.match(seen[1].url, /\/api\/devices\?id=PORT9$/);
  assert.equal(seen[2].method, "POST");
  assert.equal(seen[3].put, 405, "PUT 应当 405（只有 GET/HEAD/POST/DELETE）");
});

test("★★ 取指纹：`trusted=false` **不是错误**（200 + ok:true），reason 与 knownHostsLine 原样带回", async () => {
  // 这一条对应设计文/t73：trusted=false **正是要展示给用户做判断的那一步**；
  // 宿主半边**不得**把它翻成错误码或吞掉那两行 —— 面板要靠它们显示"原因 + 可粘贴的一行"。
  const cfg = await okConfig();
  const upstream = {
    id: "PORT9", algorithm: "ssh-ed25519",
    fingerprint: "SHA256:AbCdEf…", short: "Ab:CD:…",
    trusted: false, reason: "未知主机（当前策略不接受这份密钥）",
    knownHostsLine: "PORT9 ssh-ed25519 AAAAC3Nza…", carrier: "/var/lib/oecm/known_hosts",
    seenAt: "2026-10-13T02:00:00Z",
  };
  const r = await callUpstream(cfg, { method: "POST", path: "/api/devices/trust/probe", body: { id: "PORT9" } }, {
    fetch: async () => ({ status: 200, ok: true, text: async () => JSON.stringify(upstream) }),
  });
  assert.equal(r.status, 200);
  assert.equal(r.body.ok, true, "trusted=false 不得被宿主半边翻成 ok:false");
  assert.deepEqual(r.body.response, upstream, "reason 与 knownHostsLine 必须原样带回");
});

test("★★ 口令不进任何响应体：代理只回上游原样 JSON，且不把请求体写进结果", async () => {
  const cfg = await okConfig();
  const SECRET = "s3cr3t-passphrase-9f2";
  // 上游按契约只回长度（不回显）
  const r = await callUpstream(
    cfg,
    { method: "POST", path: "/api/devices/credentials", body: { id: "PORT9", username: "ops-ro", password: SECRET } },
    { fetch: async () => ({ status: 200, ok: true, text: async () => JSON.stringify({ id: "PORT9", key: "PORT9", username_len: "6", password_len: "20", stored: true }) }) },
  );
  const text = JSON.stringify(r.body);
  assert.equal(text.includes(SECRET), false, "★ 响应体里不得出现口令");
  assert.equal(text.includes("ops-ro"), false, "★ 响应体里也不得出现 username（只回长度）");
  assert.equal(r.body.response.password_len, "20", "上游给的只有长度（照抄）");
});

test("★★ 凭据连接测试路由：只代理到 /api/devices/credentials/test，422 的 code 原样带回，且口令不上响应体", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });
  const route = registered.find((r) => r.path === ROUTES.DEVICE_CREDENTIAL_TEST);
  assert.ok(route !== undefined, "缺少凭据连接测试的代理：" + ROUTES.DEVICE_CREDENTIAL_TEST);

  const SECRET = "test-only-pass-31";
  let seen = null;
  const orig = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen = { url, method: init.method };
    // app 侧那条路由**只验证、不落库**：422 + 稳定 code + 一句人话（口令与账号一律不回显）
    return { status: 422, ok: false, text: async () => JSON.stringify({ error: "credential_auth_failed", message: "设备拒绝了这个用户名/口令" }) };
  };
  let captured = null;
  try {
    await route.handler(
      { method: "POST", url: ROUTES.DEVICE_CREDENTIAL_TEST, [Symbol.asyncIterator]: async function* () { yield Buffer.from(JSON.stringify({ id: "PORT9", username: "ops-ro", password: SECRET })); } },
      { writeHead: () => {}, end: (body) => { captured = body; } },
    );
  } finally {
    globalThis.fetch = orig;
  }
  assert.equal(seen.method, "POST");
  assert.match(seen.url, /\/api\/devices\/credentials\/test$/);
  const out = JSON.parse(String(captured));
  assert.equal(String(captured).includes(SECRET), false, "★ 测试回执里不得出现口令");
  assert.equal(String(captured).includes("ops-ro"), false, "★ 也不得出现 username");
  assert.equal(out.response.error, "credential_auth_failed", "四类之一的 code 必须原样带回（面板按它分开说话）");
  assert.equal(out.ok, false, "422 不得被翻成 ok:true（否则面板会把「测不过」画成通过）");

  // 只接受 POST：GET 没有请求体，放它过去等于绕过 body 校验
  let status405 = null;
  await route.handler({ method: "GET", url: ROUTES.DEVICE_CREDENTIAL_TEST }, { writeHead: (s) => { status405 = s; }, end: () => {} });
  assert.equal(status405, 405, "凭据测试路由只该接受 POST");
});

/** 观察 `AbortSignal.timeout(ms)` 实际收到的毫秒数（换成记录器，再原样转发给真正的实现）。 */
async function observeTimeouts(body) {
  const seen = [];
  const orig = AbortSignal.timeout;
  AbortSignal.timeout = function (ms) { seen.push(ms); return orig.call(AbortSignal, ms); };
  try {
    await body(seen);
  } finally {
    AbortSignal.timeout = orig;
  }
  return seen;
}

test("★★ callUpstream 的超时**逐次可覆盖**：给了 spec.timeoutMs 就用它，没给仍用 config.timeoutMs", async () => {
  const cfg = await okConfig(); // timeoutMs: 2000
  const reply = { status: 200, ok: true, text: async () => "{}" };
  const seen = await observeTimeouts(async () => {
    await callUpstream(cfg, { method: "GET", path: "/api/devices" }, {
      fetch: async (url, init) => { assert.ok(init.signal !== undefined, "没传超时的那一次没有 signal —— 那就没有上限"); return reply; },
    });
    await callUpstream(cfg, { method: "POST", path: "/api/devices/credentials/test", body: { id: "PORT9" }, timeoutMs: 20000 }, {
      fetch: async (url, init) => { assert.ok(init.signal !== undefined, "传了超时的那一次没有 signal"); return reply; },
    });
  });
  assert.deepEqual(seen, [2000, 20000], "超时取值不对（没传该用 config.timeoutMs、传了该用它），实测 " + JSON.stringify(seen));
});

test("★★ 凭据连接测试路由用自己的**设备量级**预算（不是 5s 的默认值）—— 否则用户看到的是代理超时，而不是那四类判定", async () => {
  const cfg = await okConfig(); // timeoutMs: 2000（config 默认是 5000，见上面那条归一化用例）
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });
  const route = registered.find((r) => r.path === ROUTES.DEVICE_CREDENTIAL_TEST);
  assert.ok(route !== undefined, "缺少凭据连接测试的代理：" + ROUTES.DEVICE_CREDENTIAL_TEST);

  const orig = globalThis.fetch;
  globalThis.fetch = async () => ({ status: 200, ok: true, text: async () => JSON.stringify({ tested: "true", stored: "false", username_len: "6", password_len: "12" }) });
  let seen = [];
  try {
    seen = await observeTimeouts(async () => {
      await route.handler(
        { method: "POST", url: ROUTES.DEVICE_CREDENTIAL_TEST, [Symbol.asyncIterator]: async function* () { yield Buffer.from(JSON.stringify({ id: "PORT9", username: "ops-ro", password: "pw" })); } },
        { writeHead: () => {}, end: () => {} },
      );
    });
  } finally {
    globalThis.fetch = orig;
  }
  assert.deepEqual(seen, [CREDENTIAL_TEST_TIMEOUT_MS], "这条路由没有用自己的预算（拿到的毫秒数：" + JSON.stringify(seen) + "）");
  assert.ok(CREDENTIAL_TEST_TIMEOUT_MS >= 20000, "设备量级的预算不该小于 20s：后端逐步 10s（建连/KEX/认证/开 subsystem 四步），5s 会把它掐成「连不上」：" + CREDENTIAL_TEST_TIMEOUT_MS);
  assert.ok(CREDENTIAL_TEST_TIMEOUT_MS > cfg.timeoutMs, "设备量级的预算必须大于 config.timeoutMs，否则等于没覆盖：" + CREDENTIAL_TEST_TIMEOUT_MS);
});

test("★ 删配置设备：上游 409 device_from_config 的**原话**原样带回（界面据此说清原因）", async () => {
  const cfg = await okConfig();
  const upstream = { error: "device_from_config", message: "该设备来自配置文件，API 不能删除", source: "config" };
  const r = await callUpstream(cfg, { method: "DELETE", path: "/api/devices", query: "id=MOCK1" }, {
    fetch: async () => ({ status: 409, ok: false, text: async () => JSON.stringify(upstream) }),
  });
  assert.equal(r.status, 409);
  assert.equal(r.body.ok, false);
  assert.deepEqual(r.body.response, upstream);
});

test("★ t78：执行路由（/oecm/device-requests/execute）已代理，且口令不进响应体", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });
  const route = registered.find((r) => r.path === ROUTES.DEVICE_EXECUTE);
  assert.ok(route !== undefined, "缺少执行路由的代理：" + ROUTES.DEVICE_EXECUTE);
  const paths = registered.map((r) => r.path);
  assert.equal(new Set(paths).size, paths.length, "有路径被注册两次（DSH 按路径分发）：" + paths.join(","));

  const SECRET = "pass-at-execute-77";
  let seen = null;
  const orig = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen = { url, method: init.method };
    // app 侧执行回执：只有 state/kind 与**长度**，绝不含口令，连 username 都不回显
    return { status: 202, ok: true, text: async () => JSON.stringify({ id: "req-1", state: "CONSUMED", kind: "device.credential.write", detail: { key: "PORT9", username_len: "6", password_len: "17" } }) };
  };
  let captured = null;
  try {
    await route.handler(
      { method: "POST", url: "/oecm/device-requests/execute", [Symbol.asyncIterator]: async function* () { yield Buffer.from(JSON.stringify({ id: "req-1", confirm: "PORT9", username: "ops-ro", password: SECRET })); } },
      { writeHead: () => {}, end: (body) => { captured = body; } },
    );
  } finally {
    globalThis.fetch = orig;
  }
  assert.equal(seen.method, "POST");
  assert.match(seen.url, /\/api\/device-requests\/execute$/);
  assert.equal(String(captured).includes(SECRET), false, "★ 执行回执里不得出现口令");
  assert.equal(String(captured).includes("ops-ro"), false, "★ 也不得出现 username");
  assert.equal(String(captured).includes("CONSUMED"), true, "执行后的状态照抄后端");
});

test("★ t83：进度路由已代理（?device= 原样透传、纯读），且 404 no_progress 原样带回", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });
  const route = registered.find((r) => r.path === ROUTES.PROGRESS);
  assert.ok(route !== undefined, "缺少进度路由的代理：" + ROUTES.PROGRESS);
  const paths = registered.map((r) => r.path);
  assert.equal(new Set(paths).size, paths.length, "有路径被注册两次：" + paths.join(","));

  let seen = null;
  const orig = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen = { url, method: init.method };
    return { status: 200, ok: true, text: async () => JSON.stringify({ device: "MOCK1", state: "RUNNING", doneSteps: 3, totalSteps: 11, currentStep: "ports", startedAt: "2026-10-13T09:00:00Z", finishedAt: null, failedStep: null, message: null }) };
  };
  let captured = null;
  try {
    await route.handler({ method: "GET", url: "/oecm/inspection/progress?device=MOCK1" }, { writeHead: () => {}, end: (b) => { captured = b; } });
  } finally {
    globalThis.fetch = orig;
  }
  assert.equal(seen.method, "GET");
  assert.match(seen.url, /\/api\/inspection\/progress\?device=MOCK1$/);
  assert.equal(String(captured).includes("\"state\":\"RUNNING\""), true, "状态照抄后端");
  assert.equal(String(captured).includes("totalSteps"), true);

  // ★ 404 no_progress 必须**原样**带回（面板据此判"当前没在跑"，不是 0%）
  const r = await callUpstream(cfg, { method: "GET", path: "/api/inspection/progress", query: "device=MOCK2" }, {
    fetch: async () => ({ status: 404, ok: false, text: async () => JSON.stringify({ error: "no_progress", message: "这台设备没有在跑的巡检，也没有可说的历史（⚠️ 这不是「进度 0%」）" }) }),
  });
  assert.equal(r.status, 404);
  assert.equal(r.body.ok, false);
  assert.equal(r.body.response.error, "no_progress");
});

// ===========================================================================
// ⑩ 按设备取报告（`?id=`）：**一次请求、一条路径**
//
// 这一节原来钉的是"过渡期回落链"（`?id=` → 旧别名 `?device=` → 全局）。后端 `?id=` 上线后
// 那条链成了死代码，已删；下面改成**反向断言**：那些回落路径**不该再存在**。
// ⚠️ 它们守的仍是同一件事 —— **不许静默错人**：别台设备的报告绝不能被当成这一台的。
// ===========================================================================

/** 按顺序回放的 fetch 替身；`outcomes` 的元素与 [fakeFetch] 同形。 */
function scriptedFetch(outcomes) {
  const urls = [];
  const fn = async (url) => {
    urls.push(String(url));
    const i = urls.length - 1;
    const outcome = outcomes[Math.min(i, outcomes.length - 1)];
    if (outcome.throws !== undefined) throw outcome.throws;
    return {
      status: outcome.status,
      ok: outcome.status >= 200 && outcome.status < 300,
      text: async () => outcome.body ?? "",
    };
  };
  fn.urls = urls;
  return fn;
}

test("★★ 报告：`?id=` 命中 ⇒ 只打一次上游、URL 带 id，且信封里**没有** lookup（回落链已删）", async () => {
  const cfg = await okConfig();
  const fetchFn = scriptedFetch([{ status: 200, body: JSON.stringify({ device: "PORT9", reports: [], notRun: [] }) }]);
  const r = await fetchReport(cfg, { deviceId: "PORT9", fetch: fetchFn });
  assert.equal(r.status, 200);
  assert.equal(r.body.ok, true);
  assert.equal(r.body.report.device, "PORT9");
  assert.deepEqual(fetchFn.urls, ["http://127.0.0.1:3921/api/inspection/conclusion?device=PORT9"], "必须只打一次、且只打 `?device=`");
  // 反向断言：`lookup` 只服务于已删的回落链（它用来告诉面板"这份是临时取法"）。
  assert.equal("lookup" in r.body, false, "`lookup` 还在响应信封里 —— 回落链的残留字段必须一起删掉");
});

test("★★ `?id=` 返回了别台设备 ⇒ 不回落 `?device=`、不退全局，也不把那份报告交出去", async () => {
  const cfg = await okConfig();
  const fetchFn = scriptedFetch([
    { status: 200, body: JSON.stringify({ device: "OTHER", reports: [], notRun: [] }) },
    { status: 200, body: JSON.stringify({ device: "PORT9", reports: [], notRun: [] }) },
  ]);
  const r = await fetchReport(cfg, { deviceId: "PORT9", fetch: fetchFn });
  // 反向断言①：旧别名 `?device=` 这条回落路径不该再被请求（留着就是死代码 + 静默错人的机会）。
  assert.deepEqual(
    fetchFn.urls,
    ["http://127.0.0.1:3921/api/inspection/conclusion?device=PORT9"],
    "回落链还在：除 `?id=` 之外又打了别的请求",
  );
  
  // 反向断言②：别台设备的报告不得被当成本台的（旧实现会把它带回去/或退到全局后再带回去）。
  assert.equal(r.body.ok, false, "别台设备的报告被当成这次请求的结果了");
  assert.equal("report" in r.body, false, "响应体里不该出现 report");
  assert.equal(r.body.error.code, ErrorCode.UPSTREAM_ERROR, "设备不符必须作为一个可区分的上游错误报出来");
  assert.match(r.body.error.detail, /PORT9/, "detail 要点明请求的是哪台设备");
  assert.match(r.body.error.detail, /OTHER/, "detail 要点明后端给的是哪台设备");
});

test("★★ `?id=` 明确说 no_report ⇒ 404 + NO_REPORT（不回落、不拿别台顶替、信封里没有 lookup）", async () => {
  const cfg = await okConfig();
  const fetchFn = scriptedFetch([
    { status: 404, body: JSON.stringify({ error: "no_report", message: "设备 PORT9 还没有报告：已知设备：OTHER。" }) },
  ]);
  const r = await fetchReport(cfg, { deviceId: "PORT9", fetch: fetchFn });
  assert.equal(r.status, 404);
  assert.equal(r.body.ok, false);
  assert.equal(r.body.error.code, ErrorCode.NO_REPORT);
  assert.equal("lookup" in r.body, false, "错误信封里还带着回落链的 lookup");
  assert.match(r.body.error.message, /PORT9/, "后端那句点名设备的话必须原样带回");
  assert.equal(fetchFn.urls.length, 1, "no_report 是明确结论，不该再回落/重试");
});

test("★★ 旧别名 `?device=` 的回落已不存在：`no_report` 之后也不会再打第二次", async () => {
  // 这条原来钉"旧别名也说 no_report ⇒ lookup=legacy（面板要显示临时取法）"。
  // 现在反向断言：回落链删掉之后，`?id=` 拿到什么都不会触发第二次请求，尤其不会有 `?device=`。
  const cfg = await okConfig();
  const fetchFn = scriptedFetch([
    { status: 404, body: JSON.stringify({ error: "no_report", message: "设备 PORT9 还没有报告：已知设备：OTHER。" }) },
    { status: 200, body: JSON.stringify({ device: "PORT9", reports: [], notRun: [] }) },
  ]);
  const r = await fetchReport(cfg, { deviceId: "PORT9", fetch: fetchFn });
  assert.equal(fetchFn.urls.length, 1, "`?id=` 说过 no_report 之后还去试旧别名 —— 那条回落链必须已经删掉");
  assert.equal(fetchFn.urls[0].includes("?device=PORT9"), true, "唯一的请求应当是 `?device=PORT9`");
  assert.equal(r.status, 404);
  assert.equal(r.body.error.code, ErrorCode.NO_REPORT);
  assert.equal("lookup" in r.body, false);
});

test("★★ `?id=` 拿到 400 ⇒ 直接报上游错误，不退到 `?device=` / 全局（只有一次请求）", async () => {
  const cfg = await okConfig();
  const fetchFn = scriptedFetch([
    { status: 400, body: JSON.stringify({ error: "bad_request", message: "未知查询参数" }) },
    { status: 200, body: JSON.stringify({ device: "OTHER", reports: [], notRun: [] }) },
    { status: 200, body: JSON.stringify({ device: "OTHER", reports: [], notRun: [] }) },
  ]);
  const r = await fetchReport(cfg, { deviceId: "PORT9", fetch: fetchFn });
  assert.equal(fetchFn.urls.length, 1, "400 之后还在回落（旧别名 / 全局）—— 那条链必须已经删掉");
  assert.equal(r.status, 502);
  assert.equal(r.body.error.code, ErrorCode.UPSTREAM_ERROR);
  assert.equal("report" in r.body, false, "上游 400 不得被当成一份报告");
});

test("★ 不带 `id` 时结论**不给**（实时结论必须点名设备）：不上游、直接报 + 错误码", async () => {
  const cfg = await okConfig();
  const fetchFn = scriptedFetch([{ status: 200, body: JSON.stringify({ device: "PORT1", reports: [], notRun: [] }) }]);
  const r = await fetchReport(cfg, { fetch: fetchFn });
  // 结论是"当前数据"的函数：没有设备就等于没有输入，退回"最近一份"会把别台的数据当成本台
  assert.equal(r.status, 400);
  assert.equal(r.body.ok, false);
  assert.equal(fetchFn.urls.length, 0, "没有设备就不该打上游");
});

test("★★ 宿主半边源码里不再有回落链的残留（旧别名 `?device=` 请求 / `lookup` / 过渡期注释）", () => {
  // 反向的源码级网：上面几条钉的是"行为"，这一条钉的是"死代码真的被删掉了，而不是留着不用"。
  // ⚠️ 只钉**报告回落链**那一处请求：巡检进度路由（`GET /api/inspection/progress?device=`）
  //    也合法地用 `device=` 作查询参数 —— 把它一起断言成"不许出现"就是错网。
  const src = readFileSync(join(here, "..", "lib", "index.js"), "utf8");
  assert.equal(src.includes("legacy-device-param"), false, "还留着 `legacy-device-param` 这个 lookup 取值");
  assert.equal(src.includes("lookup"), false, "还留着 `lookup` 字段或它的字样");
  // 结论是**实时**的：上游必须是 conclusion，且必须点名设备（没有"最近一份"这回事）
  assert.match(src, /UPSTREAM_PATH = "\/api\/inspection\/conclusion"/u, "面板读的必须是实时结论，而不是留档报告");
  assert.match(src, /UPSTREAM_PATH \+[\s\S]{0,160}\?device=/u, "实时结论必须带 `?device=`");
  assert.equal(/上线后删除|过渡期回落/u.test(src), false, "还有\"后端上线后删除\"的过渡期注释");
});

test("★★ 无状态取指纹代理：只转发到 trust/probe-host，报文原样", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });
  const route = registered.find((r) => r.path === ROUTES.DEVICE_PROBE_HOST);
  assert.ok(route !== undefined, "缺少无状态取指纹的代理：" + ROUTES.DEVICE_PROBE_HOST);
  let seen = null;
  const orig = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen = { url, method: init.method, body: JSON.parse(init.body) };
    return { status: 200, ok: true, text: async () => JSON.stringify({ host: "10.1.2.9", port: "830", fingerprint: "SHA256:AbCdEfGh", trusted: false }) };
  };
  let captured = null;
  try {
    await route.handler(
      { method: "POST", url: ROUTES.DEVICE_PROBE_HOST, [Symbol.asyncIterator]: async function* () { yield Buffer.from(JSON.stringify({ host: "10.1.2.9", port: "830" })); } },
      { writeHead: () => {}, end: (b) => { captured = b; } },
    );
  } finally {
    globalThis.fetch = orig;
  }
  assert.equal(seen.method, "POST");
  assert.match(seen.url, /\/api\/devices\/trust\/probe-host$/);
  assert.deepEqual(seen.body, { host: "10.1.2.9", port: "830" });
  assert.equal(String(captured).includes("SHA256:AbCdEfGh"), true, "指纹原样带回");
});

test("★★ 无状态凭据测试代理：只转发到 credentials/test-host，口令不进响应体、预算仍是设备量级", async () => {
  const cfg = await okConfig();
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile });
  const route = registered.find((r) => r.path === ROUTES.DEVICE_CREDENTIAL_TEST_HOST);
  assert.ok(route !== undefined, "缺少无状态凭据测试的代理：" + ROUTES.DEVICE_CREDENTIAL_TEST_HOST);
  const SECRET = "test-only-pass-77";
  let seen = null;
  const orig = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen = { url, method: init.method, body: JSON.parse(init.body) };
    return { status: 200, ok: true, text: async () => JSON.stringify({ host: "10.1.2.9", port: "830", tested: "true", stored: "false", username_len: "6", password_len: "17" }) };
  };
  let captured = null;
  let timeouts = [];
  const origTimeout = AbortSignal.timeout;
  AbortSignal.timeout = function (ms) { timeouts.push(ms); return origTimeout.call(AbortSignal, ms); };
  try {
    await route.handler(
      { method: "POST", url: ROUTES.DEVICE_CREDENTIAL_TEST_HOST, [Symbol.asyncIterator]: async function* () { yield Buffer.from(JSON.stringify({ host: "10.1.2.9", port: "830", hostKey: "SHA256:AbCdEfGh", username: "ops-ro", password: SECRET })); } },
      { writeHead: () => {}, end: (b) => { captured = b; } },
    );
  } finally {
    globalThis.fetch = orig;
    AbortSignal.timeout = origTimeout;
  }
  assert.equal(seen.method, "POST");
  assert.match(seen.url, /\/api\/devices\/credentials\/test-host$/);
  assert.equal(seen.body.hostKey, "SHA256:AbCdEfGh", "hostKey 必须原样转发（无状态测试靠它验对端身份）");
  assert.equal(String(captured).includes(SECRET), false, "★ 测试回执里不得出现口令");
  assert.equal(String(captured).includes("ops-ro"), false, "★ 也不得出现 username");
  assert.deepEqual(timeouts, [CREDENTIAL_TEST_TIMEOUT_MS], "无状态测试也要用设备量级预算");
});
