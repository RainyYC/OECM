/*
 * OECM — P6 面板：**分步巡检**（t30）
 *
 * ============================================================================
 * 【这张网抓什么】
 *
 *   分步巡检把一次整轮巡检拆成 6 个可单独执行/重跑的步骤（后端 t28）。面板这边最容易错的是
 *   **按钮的可用性与文案**：哪个能点、为什么不能点、点了会怎样、重跑之后谁被清空。
 *   一旦写错，用户会：在缺前置时点出 409、把"数据有变化"读成"没事"、或者在写步骤上被突袭。
 *
 *   本网钉：
 *   ① 六步顺序与前置**对后端 `RunStep` 枚举逐字校验**（不手抄两份）；
 *   ② 未运行=「运行」、失败=「重试」、完成=「重跑」、运行中=「运行中…」且其它行禁用；
 *   ③ 前置不满足 ⇒ 禁用 + `title` 说明缺哪一步；
 *   ④ 重跑提示三分支（无变化 / 有变化且清空了谁 / 没给这个字段就不提示）；
 *   ⑤ ⑥ 出结论的门槛 = ①③④⑤；② 没跑时给"#9 取的是设备当前值"这句事实；
 *   ⑥ 写步骤（②）名字带「（写设备）」；
 *   ⑦ 反向：切回「整轮巡检」时旧按钮/进度条/报告一条不少。
 *
 * ⚠️ 跑的是**真正随包发出去的那份实现**（`src/client.js`）；抽不到就大声失败。
 * ============================================================================
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { apply, ROUTES, RUN_STEP_TIMEOUT_MS } from "../lib/index.js";

const here = dirname(fileURLToPath(import.meta.url));
const SRC = join(here, "..", "src", "client.js");
const source = readFileSync(SRC, "utf8");
const PRIMITIVES = "@deepseek-ai/dsh-client-ui-primitives";

function jsx(type, props, key) { return { type: type, props: props ?? {}, key: key }; }

function loadClient() {
  const React = {
    memo: function (c) { return c; },
    useState: function (init) { return [typeof init === "function" ? init() : init, function () {}]; },
    useCallback: function (f) { return f; },
    useEffect: function () {},
    useRef: function (init) { return { current: init }; },
  };
  const requireStub = function (id) {
    if (id === "react") return React;
    if (id === "react/jsx-runtime") return { jsx: jsx, jsxs: jsx, Fragment: "Fragment" };
    if (id === PRIMITIVES) return { Button: function Button(p) { return jsx("Button", p); }, StateDot: function StateDot(p) { return jsx("StateDot", p); } };
    throw new Error("测试替身没有准备这个模块（用到新依赖了？）：" + id);
  };
  const exportsObj = {};
  const factory = new Function(
    "require", "exports", "module",
    source + "\nreturn { RUN_STEP_DEFS, RUN_STEP_PREREQ, runStepDef, runStepLabel, runDurationText, conclusionSummary, stepRunView, stepRunResult, stepRunSnapshot };",
  );
  return factory(requireStub, exportsObj, { exports: exportsObj });
}

/** 造一份会话快照（`state` 用后端的词：done / failed / pending）。 */
function runOf(states, extra) {
  return Object.assign({
    runId: "run-1",
    device: "oxc-d",
    steps: Object.keys(states || {}).map(function (w) { return { step: w, state: states[w] }; }),
    done: Object.keys(states || {}).filter(function (w) { return states[w] === "done"; }),
    failed: Object.keys(states || {}).filter(function (w) { return states[w] === "failed"; }).map(function (w) { return { step: w, code: "device_rejected", message: "设备回了 rpc-error" }; }),
    reportId: "",
  }, extra ?? {});
}
const view = (states, extra) => loadClient().stepRunView(Object.assign({ run: runOf(states), busyWire: "", durations: {}, deviceId: "oxc-d" }, extra ?? {}));
const rowOf = (v, wire) => (wire === "conclude" ? v.conclude : v.rows.filter(function (r) { return r.wire === wire; })[0]);

// ===========================================================================
// ① 六步顺序 / 前置 对后端枚举校验
// ===========================================================================

test("★★① 六步顺序与前置**对后端 `RunStep` 枚举逐字校验**（不手抄两份）", () => {
  const L = loadClient();
  const kotlin = readFileSync(join(here, "..", "..", "..", "app", "src", "main", "kotlin", "com", "oecm", "app", "InspectionRuns.kt"), "utf8");
  const enumBlock = /enum class RunStep\(val wire: String[^)]*\)\s*\{([\s\S]*?)\n\s*;/u.exec(kotlin);
  assert.ok(enumBlock !== null, "后端源码里找不到 RunStep 枚举（改名了？）");
  const backendOrder = Array.from(enumBlock[1].matchAll(/[A-Z_]+\("([^"]+)"/gu)).map(function (m) { return m[1]; });
  assert.deepEqual(L.RUN_STEP_DEFS.map(function (d) { return d[0]; }), backendOrder, "面板的六步顺序与后端 RunStep 不一致");
  // 前置逐条比对（后端 `prerequisites` 的 when 分支）
  const prereqBlock = /val prerequisites: List<RunStep>\s*get\(\) = when \(this\) \{([\s\S]*?)\n\s*\}/u.exec(kotlin);
  assert.ok(prereqBlock !== null, "后端源码里找不到 prerequisites");
  const backendPrereq = {};
  for (const m of prereqBlock[1].matchAll(/([A-Z_]+)(?:,\s*[A-Z_]+)*\s*->\s*listOf\(([^)]*)\)/gu)) {
    backendPrereq[m[1].toLowerCase()] = Array.from(m[2].matchAll(/[A-Z_]+/gu)).map(function (x) { return x[0].toLowerCase(); });
  }
  // emptyList() 的分支
  for (const m of prereqBlock[1].matchAll(/([A-Z_]+)(?:,\s*[A-Z_]+)*\s*->\s*emptyList\(\)/gu)) {
    backendPrereq[m[1].toLowerCase()] = [];
  }
  for (const wire of backendOrder) {
    assert.deepEqual(L.RUN_STEP_PREREQ[wire], backendPrereq[wire] ?? [], "前置与后端不一致：" + wire);
  }
});

// ===========================================================================
// ② 按钮可用性/文案
// ===========================================================================

test("★★② 按钮文案：未运行=运行、完成=重跑、失败=重试、运行中=运行中…（且单飞）", () => {
  const L = loadClient();
  // 没有任何数据：① 可点；② 被①挡住；③④⑤ 可点（**没有 ⑥**：结论是当前数据的纯函数）
  const idle = L.stepRunView({ run: runOf({}), busyWire: "", durations: {}, deviceId: "oxc-d" });
  assert.equal(idle.started, true);
  assert.equal(rowOf(idle, "components").actionLabel, "运行");
  assert.equal(rowOf(idle, "components").enabled, true);
  assert.equal(rowOf(idle, "sentry").enabled, false, "② 缺 ① ⇒ 不许点");
  assert.match(rowOf(idle, "sentry").disabledTitle, /需要先完成 ① 组件 \/ 光口 \/ 功率/u);
  assert.equal(rowOf(idle, "links").enabled, true);
  assert.equal(rowOf(idle, "alarms").enabled, true);
  assert.equal(idle.rows.length, 5, "只有五步取数：出结论不再是一步");
  assert.equal(idle.sentryNotRun, true, "② 没跑 ⇒ 结论区要说明 #9 取的是设备当前值");

  // ① 已完成：② 放行、⑥ 还差 ③④⑤
  const after1 = view({ components: "done" }, { durations: { components: 1200 } });
  assert.equal(rowOf(after1, "components").stateText, "完成 · 1.2 秒");
  assert.equal(rowOf(after1, "components").actionLabel, "重跑");
  assert.equal(rowOf(after1, "sentry").enabled, true);

  // ①③④⑤ 完成但 ② 没跑 ⇒ 仍提示"#9 取的是设备当前值"
  const ready = view({ components: "done", links: "done", topologies: "done", alarms: "done" });
  // ⚠️ `allFetched` 只统计**五步**（含哨兵）；这里 ② 没跑 ⇒ false 是对的
  assert.equal(ready.allFetched, false, "哨兵没跑 ⇒ 五步未全");
  assert.equal(ready.sentryNotRun, true);
  // ② 也跑完 ⇒ 不给那句提示
  const withSentry = view({ components: "done", sentry: "done", links: "done", topologies: "done", alarms: "done" });
  assert.equal(withSentry.sentryNotRun, false);

  // 失败：文案「✗ 失败」+ 后端原话；按钮「重试」
  const failed = view({ components: "failed" });
  assert.equal(rowOf(failed, "components").stateText, "✗ 失败");
  assert.equal(rowOf(failed, "components").actionLabel, "重试");
  assert.equal(rowOf(failed, "components").message, "设备回了 rpc-error");
  // 运行中：只有那一行「运行中…」，其它行全部禁用（单飞）
  const running = view({ components: "done" }, { busyWire: "sentry" });
  assert.equal(rowOf(running, "sentry").stateText, "运行中…");
  assert.equal(rowOf(running, "sentry").actionLabel, "运行中…");
  assert.equal(rowOf(running, "sentry").enabled, false);
  assert.equal(rowOf(running, "links").enabled, false, "一步在跑时其它行不许点（后端同一会话只跑一步）");
  assert.match(rowOf(running, "links").disabledTitle, /正在执行 ② 哨兵检测（写设备）…/u);
  // 写步骤：名字带「（写设备）」
  assert.equal(rowOf(running, "sentry").label, "② 哨兵检测（写设备）");
  assert.equal(rowOf(running, "sentry").write, true);
});

// ===========================================================================
// ③ 重跑提示三分支
// ===========================================================================

test("★★④ 响应解析：成功/失败都看 `state`；409/404 只转述后端原话（码进折叠）", () => {
  const L = loadClient();
  const ok = L.stepRunResult({ status: 200, body: { ok: true, response: { runId: "r1", step: "components", state: "ok", durationMs: 1200, summary: { ports: "272" }, done: ["components"], next: "sentry", rerun: { changed: false, cleared: [], kept: ["components"] }, reportId: null } } });
  assert.equal(ok.ok, true);
  assert.equal(ok.state, "ok");
  assert.equal(ok.durationMs, 1200);
  assert.deepEqual(ok.done, ["components"]);
  assert.equal(ok.rerun.changed, false);
  const failed = L.stepRunResult({ status: 200, body: { ok: true, response: { runId: "r1", step: "sentry", state: "failed", code: "device_rejected", message: "设备回了 rpc-error", done: [], next: "sentry", rerun: { changed: false, cleared: [], kept: [] } } } });
  assert.equal(failed.ok, true);
  assert.equal(failed.state, "failed");
  assert.equal(failed.message, "设备回了 rpc-error");
  const prereq = L.stepRunResult({ status: 409, body: { ok: false, upstreamStatus: 409, response: { error: "step_prerequisite_missing", message: "这一步的前置还没完成：components", missing: ["components"] } } });
  assert.equal(prereq.ok, false);
  assert.equal(prereq.code, "step_prerequisite_missing");
  assert.equal(prereq.message, "这一步的前置还没完成：components");
  assert.deepEqual(prereq.missing, ["components"]);
  const notFound = L.stepRunResult({ status: 404, body: { ok: false, upstreamStatus: 404, response: { error: "run_not_found", message: "没有这个分步会话" } } });
  assert.equal(notFound.code, "run_not_found");
  const host = L.stepRunResult({ status: 502, body: { ok: false, error: { code: "API_UNREACHABLE", message: "连不上 OECM" } } });
  assert.equal(host.code, "API_UNREACHABLE");
  // GET 状态（C 批次后没有会话）：runId 就是设备 id；steps 是对象数组
  const snap = L.stepRunSnapshot({ status: 200, body: { ok: true, response: {
    device: "oxc-d",
    steps: [{ step: "components", state: "done" }, { step: "sentry", state: "pending" }],
    done: ["components"], canConclude: false, concludedAt: null, conclusionStale: false,
  } } });
  assert.equal(snap.ok, true);
  assert.equal(snap.run.runId, "oxc-d", "没有 runId 了：设备 id 就是身份");
  assert.deepEqual(snap.run.steps.map(function (x) { return x.step; }), ["components", "sentry"]);
});

test("★★⑤ 宿主半边：/oecm/inspection/steps（GET/POST/DELETE）在，device+step 原样透传，单步 120s", async () => {
  const { mkdtemp, writeFile } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const dir = await mkdtemp(join(tmpdir(), "oecm-steps-"));
  const tokenPath = join(dir, "api-auth.tsv");
  await writeFile(tokenPath, "TOKEN-human Human human\n", { mode: 0o600 });
  const registered = [];
  apply({ effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } }, { apiBase: "http://127.0.0.1:3921", tokenFile: tokenPath });

  const steps = registered.find(function (r) { return r.path === ROUTES.INSPECTION_STEPS; });
  assert.ok(steps !== undefined, "缺少分步巡检路由");
  // 方法闸在 handler 里（405 + 允许列表）：用 PUT 打一次确认
  const put = await (async function () {
    let out = null;
    await steps.handler({ method: "PUT", url: "/oecm/inspection/steps", headers: {}, on: () => {} }, { writeHead: () => {}, end: (v) => { out = v; } });
    return out;
  })();
  assert.ok(put !== null && put.indexOf("METHOD_NOT_ALLOWED") >= 0, "分步路由没有方法闸：" + put);
  assert.ok(put.indexOf("POST") >= 0 && put.indexOf("GET") >= 0 && put.indexOf("DELETE") >= 0, "405 里没列出允许的方法：" + put);
  assert.equal(RUN_STEP_TIMEOUT_MS, 120000, "普通单步预算 120s（真机 components 十几秒）");
  // ★ 哨兵步实测 60s ⇒ 单独一档 300s（captain 实测：用 120s 会等到代理超时而后端还在跑）
  const { RUN_SENTRY_STEP_TIMEOUT_MS } = await import("../lib/index.js");
  assert.equal(RUN_SENTRY_STEP_TIMEOUT_MS, 300000, "哨兵步预算必须 300s");
  const indexSrc = readFileSync(join(here, "..", "lib", "index.js"), "utf8");
  assert.ok(/timeoutMs: isSentry \? RUN_SENTRY_STEP_TIMEOUT_MS : RUN_STEP_TIMEOUT_MS/u.test(indexSrc), "单步代理没有按 step 选预算（sentry 300s / 其它 120s）");

  // 用替身 fetch 抓 URL：三条方法都透传 device（POST 再带 step）
  const calls = [];
  const realFetch = globalThis.fetch;
  globalThis.fetch = async function (url, init) { calls.push({ url: String(url), init: init }); return { status: 200, ok: true, text: async () => "{}" }; };
  try {
    const send = async (route, method, url) => {
      let sent = null;
      await route.handler({ method: method, url: url, headers: {}, on: () => {} }, { writeHead: () => {}, end: (s) => { sent = s; } });
      return sent;
    };
    await send(steps, "GET", "/oecm/inspection/steps?device=oxc-d");
    await send(steps, "DELETE", "/oecm/inspection/steps?device=oxc-d");
    await send(steps, "POST", "/oecm/inspection/steps?device=oxc-d&step=sentry");
    const urls = calls.map(function (c) { return c.url; });
    assert.ok(urls[0].indexOf("/api/inspection/steps?device=oxc-d") >= 0, "GET 没透传 device：" + urls[0]);
    assert.ok(urls[1].indexOf("/api/inspection/steps?device=oxc-d") >= 0, "DELETE 没透传 device：" + urls[1]);
    assert.ok(urls[2].indexOf("/api/inspection/steps?device=oxc-d&step=sentry") >= 0, "单步没透传 device+step：" + urls[2]);
  } finally {
    globalThis.fetch = realFetch;
  }
});

// ===========================================================================
// ⑥ 反向：切回整轮时旧东西一条不少
// ===========================================================================

test("★★⑥ 反向断言：报告区永远在页签里；进度条与「重新巡检」只在整轮模式下出现", () => {
  // 报告区不被任何模式挤掉
  const tabStart = source.indexOf('const inspectionTab = mode !== "device" || tab !== "inspection"');
  const tabEnd = source.indexOf("const progressWrap", tabStart);
  const tab = source.slice(tabStart, tabEnd);
  assert.ok(tab.includes("reportPane,"), "巡检页签里没有报告区");
  assert.ok(tab.includes("runModeSwitch"), "巡检页签里没有模式切换（runModeSwitch）");
  assert.ok(source.includes('"data-oecm-spike": "run-mode-full"') && source.includes('"data-oecm-spike": "run-mode-steps"'), "缺少模式切换的两个选项");
  // 进度条只在整轮模式
  assert.match(source, /const progressWrap = mode !== "device" \|\| runMode !== "full" \? null : jsx\("div", \{/u, "进度条没有按模式让位");
  // 「重新巡检」只在整轮模式（分步模式下让位给分步面板）
  assert.match(source, /canTrigger && runMode === "full"/u, "「重新巡检」没有按模式让位");
  // 切回整轮的二次确认存在
  assert.ok(source.includes('"data-oecm-spike": "run-mode-switch-back-confirm"'), "缺少「有未完成分步巡检」的二次确认");
  assert.ok(source.includes("有未完成的分步巡检，切换会放弃它"), "二次确认文案不对");
});

// ===========================================================================
// ★ 结论行：形状必须稳定（少一个字段 = 渲染期抛 = 整页白屏）
// ===========================================================================

test("★★ 结论行在**每个**状态下的形状一致（loading/ok/error/空），且 missing 恒为数组", () => {
  const L = loadClient();
  const cases = [
    null,
    undefined,
    { phase: "loading" },
    { phase: "error", error: { code: "NO_REPORT", message: "x" } },
    { phase: "ok", envelope: { report: { device: "oxc-a", reports: [], notRun: [], missing: ["links"] } } },
    { phase: "ok", envelope: { report: { device: "oxc-a", reports: [], notRun: [] } } },
  ];
  for (const c of cases) {
    const out = L.conclusionSummary(c);
    if (out === null) continue;
    assert.equal(typeof out.text, "string", "text 必须是字符串：" + JSON.stringify(c));
    assert.equal(typeof out.basedText, "string", "basedText 必须是字符串：" + JSON.stringify(c));
    assert.equal(typeof out.fail, "number", "fail 必须是数字：" + JSON.stringify(c));
    // ⚠️ 这条就是白屏的直接原因：渲染处读 `missing.length`，而 loading 分支曾漏掉这个字段
    assert.equal(Array.isArray(out.missing), true, "missing 必须是数组（否则 .length 抛、整页白屏）：" + JSON.stringify(c));
  }
});

test("★ 结论行：缺的数据类别带出来（人话名，与分步步骤一致）", () => {
  const L = loadClient();
  const out = L.conclusionSummary({
    phase: "ok",
    envelope: { report: { device: "oxc-a", reports: [], notRun: [], missing: ["links", "alarms"] } },
  });
  assert.deepEqual(out.missing, ["③ 交叉链路", "⑤ 当前告警"]);
});
