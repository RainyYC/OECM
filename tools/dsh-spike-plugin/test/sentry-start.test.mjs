/*
 * OECM — P6 面板「启动哨兵」（t9）：启动一次检测 → 等终态 → 让 #9 的结论重取
 *
 * ============================================================================
 * 【这张网抓什么】
 *
 *   ① **入口只在 `device.manage`**：启动哨兵是设备写路径（真的让设备进检测）。少了这个门，
 *      一个只能看报告的令牌也会看到「启动」按钮；点了却被后端 403 拒 —— 按钮骗人。
 *   ② **`TESTING` 不是绿**：它是"检测中"的过程态，不是结论。本仓纪律只有 `PASS`/`FAIL`
 *      能着绿/红；把 `TESTING` 画成绿等于说"已经通过了"。这里量的是**档位**（info）。
 *   ③ **409 走黄条，不进红灯**：真机 `in-use` = 上一次检测还在跑。它不是失败：设备没问题、
 *      令牌没问题、这次请求也没问题 —— 只是要等一下。画成红灯会让人去查一个不存在的故障。
 *   ④ **结束时触发 #9 重取**：拿到终态后要让外层用**同一条**报告取数重取一次（nonce+1），
 *      #9 的结论才会更新；**不另起轮询**（哨兵是瞬时态，轮询一个只读状态页没有意义）。
 *   ⑤ **内部标识符不进正文**：路由串 / `terminalState` / `seenTesting` / `statesByPort` 只进
 *      「技术细节（后端原始字段）」折叠；但**一个都不许删**（折叠里能逐字对上原始 JSON）。
 *
 * 【依赖说明（诚实边界）】
 *   后端 `POST /api/devices/sentry/start` 由 t8 交付，**尚未合并** ⇒ 本笔**没有**端到端验证
 *   （浏览器里点「启动」拿到的是后端的 404/405 原话）。本网钉的是**面板侧**的判据与接线，
 *   并已在 `test/panel-contract.test.mjs` 的 `PENDING_BACKEND` 里登记这条上游路径；
 *   后端一合并那条登记就会红，提醒删掉它。
 *
 * ⚠️ 抽取的是**真正随包发出去的那份实现**（`@oecm-sentry` 标记块 / 整份源码）；抽不到就大声失败。
 * ============================================================================
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { apply, ROUTES, SENTRY_START_TIMEOUT_MS, UPSTREAM } from "../lib/index.js";

const here = dirname(fileURLToPath(import.meta.url));
const SRC = join(here, "..", "src", "client.js");
const source = readFileSync(SRC, "utf8");

const PRIMITIVES = "@deepseek-ai/dsh-client-ui-primitives";

// ===========================================================================
// ① 纯判据（直接跑随包那份实现）
// ===========================================================================

function jsx(type, props, key) {
  return { type: type, props: props ?? {}, key: key };
}

function loadPure() {
  const begin = "/** @oecm-sentry:begin */";
  const end = "/** @oecm-sentry:end */";
  const i = source.indexOf(begin);
  const j = source.indexOf(end);
  assert.ok(i >= 0 && j > i, "源码里找不到 @oecm-sentry 标记块（标记被删/被改名？）");
  const textOfSrc =
    "function textOf(value){if(value===null||value===undefined)return \"\";if(typeof value===\"string\")return value;" +
    "if(typeof value===\"number\"||typeof value===\"boolean\")return String(value);try{return JSON.stringify(value)}catch(e){return \"\"}}";
  const block = source.slice(i + begin.length, j);
  return new Function(
    textOfSrc + block +
      "\nreturn { SENTRY_STATE_TONE, sentryTone, parseSentryPorts, sentryStartBody, sentryVisible, sentryOutcome, sentryShouldRefetch, sentryView };",
  )();
}

function loadView() {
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
    if (id === PRIMITIVES) {
      return { Button: function Button(props) { return jsx("Button", props); } };
    }
    throw new Error("测试替身没有准备这个模块（用到新依赖了？）：" + id);
  };
  const exportsObj = {};
  const factory = new Function(
    "require",
    "exports",
    "module",
    source +
      "\nreturn { SentryStartBlock: SentryStartBlock, SentryOutcome: SentryOutcome, sentryView: sentryView," +
      " sentryOutcome: sentryOutcome, sentryTone: sentryTone, parseSentryPorts: parseSentryPorts, sentryVisible: sentryVisible," +
      " sentryShouldRefetch: sentryShouldRefetch };",
  );
  return factory(requireStub, exportsObj, { exports: exportsObj });
}

function findAll(node, name, out) {
  const acc = out ?? [];
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const child of node) findAll(child, name, acc); return acc; }
  if (node.props && node.props["data-oecm-spike"] === name) acc.push(node);
  if (node.props && node.props.children !== undefined) findAll(node.props.children, name, acc);
  return acc;
}

function visibleText(node, out) {
  const acc = out ?? [];
  if (typeof node === "string") { acc.push(node); return acc; }
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const child of node) visibleText(child, acc); return acc; }
  if (node.props) visibleText(node.props.children, acc);
  return acc;
}
const textOfNode = (node) => visibleText(node).join("");

/**
 * 把「组件元素」展开成真正会被渲染的那棵树（迷你 React 只做一件事：调用函数组件）。
 *
 * ⚠️ 为什么需要它：`Pill` / `WizNote` / `TechRow` 的 `data-oecm-spike` 与文案是在**它们自己**
 *    渲染时产出的，只看元素本身会找不到（`slot` 只是喂给它们的那个值）。
 *    —— 这与既有测试里"按 slot 找元素"是同一件事，只是这里直接把它们渲染出来。
 */
function materialize(node) {
  if (node === null || node === undefined) return node;
  if (Array.isArray(node)) return node.map(function (child) { return materialize(child); });
  if (typeof node === "string" || typeof node === "number") return node;
  if (typeof node !== "object") return node;
  if (typeof node.type === "function") return materialize(node.type(node.props));
  if (node.props && node.props.children !== undefined) {
    return { type: node.type, key: node.key, props: Object.assign({}, node.props, { children: materialize(node.props.children) }) };
  }
  return node;
}

/** 面板源码里某个函数的函数体（花括号配对，跳过字符串字面量）。 */
function jsFnBody(name) {
  const start = source.indexOf("function " + name + "(props) {");
  assert.ok(start >= 0, "面板里找不到函数：" + name);
  const open = source.indexOf("{", start);
  let depth = 0;
  let i = open;
  for (; i < source.length; i += 1) {
    const c = source[i];
    if (c === '"') { i += 1; while (i < source.length && source[i] !== '"') { if (source[i] === "\\") i += 1; i += 1; } continue; }
    if (c === "{") depth += 1;
    else if (c === "}") { depth -= 1; if (depth === 0) { i += 1; break; } }
  }
  return source.slice(open, i);
}

// —— 用到的返回形状 ——
// ★ 200 的**真实形状**取自后端实现（`SentryStartRoutes.renderResponse`）：
//   布尔与数字都是**带引号的字符串**（`"seenTesting":"true"`、`"elapsedMs":"1234"`），
//   还带 `portsFrom`（snapshot/explicit）与 dirs/timedOut/polls/commitConfirmed。
//   面板必须容忍它，且**一个都不许删**。
const okResult = (payload) => ({ ok: true, status: 200, body: { ok: true, upstreamStatus: 200, from: "http://x", response: payload } });
const terminal = (state, extra) => okResult(Object.assign({
  id: "1", ports: ["PORT-1-1-2"], dirs: ["out"], portsFrom: "snapshot",
  seenTesting: "true", terminalState: state, timedOut: "false", polls: "3",
  elapsedMs: "1234", commitConfirmed: "true",
  statesByPort: { "PORT-1-1-2": state },
}, extra ?? {}));

test("★★★ `TESTING` 是 info（蓝），**绝不是绿**：它是过程态、不是结论", () => {
  const L = loadPure();
  assert.equal(L.sentryTone("TESTING"), "info", "TESTING 必须落 info（蓝）");
  for (const green of ["ok", "success"]) {
    assert.notEqual(L.sentryTone("TESTING"), green, "★ TESTING 被画成了「通过」的颜色（" + green + "）");
  }
  // 终态档位（本任务的显式规格）：NORMAL 绿；FAILED/FAULT 红；OXC_EXIST/UNKNOWN 灰
  assert.equal(L.sentryTone("NORMAL"), "ok");
  assert.equal(L.sentryTone("FAILED"), "danger");
  assert.equal(L.sentryTone("FAULT"), "danger");
  assert.equal(L.sentryTone("OXC_EXIST"), "neutral", "OXC_EXIST 是收敛过渡态（§4.7）⇒ 灰，不是红");
  assert.equal(L.sentryTone("UNKNOWN"), "neutral");
  // 认不出的值：中性 + 原样显示（不猜好坏）
  assert.equal(L.sentryTone("SOMETHING_NEW"), "neutral");
  assert.equal(L.sentryTone(""), "neutral");
});

test("★ 入口只用 `device.manage` 判定（能力还没取到 ⇒ 不出现）", () => {
  const L = loadPure();
  assert.equal(L.sentryVisible(["inspection.read", "device.manage"], "device.manage"), true);
  assert.equal(L.sentryVisible(["inspection.read", "device.read"], "device.manage"), false, "只读令牌不该看到启动入口");
  assert.equal(L.sentryVisible([], "device.manage"), false);
  assert.equal(L.sentryVisible(undefined, "device.manage"), false);
  assert.equal(L.sentryVisible(["device.manage"], undefined), false, "没给出能力名时不许当成有权限");
});

test("★ 端口输入：逗号/空白分隔、去重保序；空就是空（不替用户猜要测哪些口）", () => {
  const L = loadPure();
  assert.deepEqual(L.parseSentryPorts("PORT-1-1-2"), ["PORT-1-1-2"]);
  assert.deepEqual(L.parseSentryPorts("PORT-1-1-2, PORT-1-1-3 ,,PORT-9-9-9"), ["PORT-1-1-2", "PORT-1-1-3", "PORT-9-9-9"]);
  assert.deepEqual(L.parseSentryPorts("A，B、C\nD"), ["A", "B", "C", "D"], "全角逗号/顿号/换行也算分隔");
  assert.deepEqual(L.parseSentryPorts("A,A"), ["A"], "重复的端口只留一个");
  assert.deepEqual(L.parseSentryPorts(""), []);
  assert.deepEqual(L.parseSentryPorts("   "), []);
});

test("★★ 返回分类：200 ⇒ ok（终态/来源原样）；409 按 error 码分三种（都不是检测失败）；其它 ⇒ error", () => {
  const L = loadPure();
  const ok = L.sentryOutcome(terminal("NORMAL"));
  assert.equal(ok.kind, "ok");
  assert.equal(ok.state, "NORMAL");
  assert.equal(ok.seenTesting, true, "★ 后端的 \"true\"（字符串）必须被认成 true");
  assert.equal(ok.elapsedMs, "1234", "elapsedMs 原样保留（后端给的是字符串，面板不改写）");
  assert.equal(ok.portsFrom, "snapshot", "★ 口清单来源：快照推导");
  assert.deepEqual(ok.ports, ["PORT-1-1-2"]);
  assert.deepEqual(ok.statesByPort, { "PORT-1-1-2": "NORMAL" });

  // 另一种形状（真布尔/真数字）也要认 —— 面板不假设 JSON 类型（t75 F2 的教训）
  const native = L.sentryOutcome(okResult({ id: "1", ports: ["P"], seenTesting: true, terminalState: "NORMAL", elapsedMs: 5, portsFrom: "explicit", statesByPort: { P: "NORMAL" } }));
  assert.equal(native.seenTesting, true);
  assert.equal(native.elapsedMs, "5");
  assert.equal(native.portsFrom, "explicit");

  const inUse = L.sentryOutcome({
    ok: false, status: 409,
    body: { ok: false, upstreamStatus: 409, response: { error: "sentry_in_use", message: "上一次检测还在进行", device: "1" } },
  });
  assert.equal(inUse.kind, "inUse", "sentry_in_use 必须落 inUse（黄条），不是 error（红灯）");
  assert.equal(inUse.status, 409);
  assert.equal("state" in inUse, false, "★ 409 不许带终态 —— 否则界面会画出一个不存在的结论");
  assert.equal("message" in inUse, false, "in-use 的文案由面板给（契约原句），不把后端的 in-use 细节当错误显示");

  // ★ 没有快照可推导端口：也是 409，但**不是**"上一次检测还在进行"
  const noSnap = L.sentryOutcome({
    ok: false, status: 409,
    body: { ok: false, upstreamStatus: 409, response: { error: "sentry_no_port_snapshot", message: "这台设备还没有巡检快照 ⇒ 不知道哪些口有哨兵能力。", device: "1", required: "先跑一次巡检，或显式给出 ports" } },
  });
  assert.equal(noSnap.kind, "noSnapshot");
  assert.equal(noSnap.code, "sentry_no_port_snapshot");
  assert.equal("state" in noSnap, false);
  assert.notEqual(noSnap.kind, "inUse", "★ no-snapshot 不是 in-use（两种 409 的动作完全不同）");

  // 其它 409（例如快照里没有任何带哨兵配置的口）：不猜，转述后端原话（黄条）
  const other = L.sentryOutcome({
    ok: false, status: 409,
    body: { ok: false, upstreamStatus: 409, response: { error: "sentry_no_sentry_ports", message: "快照里这台设备没有任何带哨兵配置的口" } },
  });
  assert.equal(other.kind, "warn");
  assert.equal(other.code, "sentry_no_sentry_ports");
  assert.match(other.message, /没有任何带哨兵配置的口/);
  assert.equal("state" in other, false);

  const err = L.sentryOutcome({
    ok: false, status: 502,
    body: { ok: false, upstreamStatus: 502, response: { error: "sentry_unavailable", message: "设备没有响应（原话）" } },
  });
  assert.equal(err.kind, "error");
  assert.equal(err.status, 502);
  assert.equal(err.message, "设备没有响应（原话）", "其它失败只转述后端原话");
  assert.equal(err.code, "sentry_unavailable");
  assert.equal("state" in err, false, "★ 失败不许带终态");

  const host = L.sentryOutcome({
    ok: false, status: 502,
    body: { ok: false, error: { code: "API_UNREACHABLE", message: "连不上 OECM", detail: "TypeError: fetch failed" } },
  });
  assert.equal(host.kind, "error");
  assert.equal(host.code, "API_UNREACHABLE");
  assert.match(host.message, /连不上 OECM/);
});

test("★★ 只有拿到终态才重取报告（409/错误都没发生过一次检测）", () => {
  const L = loadPure();
  assert.equal(L.sentryShouldRefetch(L.sentryOutcome(terminal("NORMAL"))), true);
  assert.equal(L.sentryShouldRefetch(L.sentryOutcome(terminal("FAILED"))), true, "失败的一次检测也是「跑完了」⇒ #9 的结论要更新");
  assert.equal(L.sentryShouldRefetch({ kind: "inUse", status: 409 }), false, "409 没有发生检测 ⇒ 不该重取");
  assert.equal(L.sentryShouldRefetch({ kind: "error", status: 502, message: "x" }), false);
  assert.equal(L.sentryShouldRefetch(null), false);
});

test("★★ 展示判据：常态不填端口也能启动；running⇒TESTING；ok⇒终态+来源+个数；409⇒黄条且无终态", () => {
  const L = loadPure();
  const idle = L.sentryView({ run: null, portsText: "", dir: "out" });
  assert.equal(idle.phase, "idle");
  assert.equal(idle.stateLabel, "", "还没启动过就不该有状态徽标");
  assert.equal(idle.canStart, true, "★ 常态（没填端口）就该能点启动 —— 口清单由服务端推导");
  assert.equal(idle.dir, "out", "方向默认 out");
  assert.equal(idle.ports.length, 0);
  assert.equal(idle.note, null, "常态不该有提示条");

  const running = L.sentryView({ run: { phase: "running" }, portsText: "PORT-1-1-2", dir: "out" });
  assert.equal(running.phase, "running");
  assert.equal(running.stateLabel, "TESTING");
  assert.equal(running.stateTone, "info", "★ 进行中是蓝（不是绿、不是红）");
  assert.equal(running.canStart, false, "进行中不许再点启动（会叠着发第二次检测）");
  assert.equal(running.note, null, "进行中不该有提示条");

  const ok = L.sentryView({ run: { phase: "done", outcome: L.sentryOutcome(terminal("NORMAL")) }, portsText: "", dir: "out" });
  assert.equal(ok.phase, "ok");
  assert.equal(ok.stateLabel, "NORMAL");
  assert.equal(ok.stateTone, "ok");
  assert.equal(ok.resultLine, "端口 1 个 · 方向 out · 耗时 1234 ms", "结果行只报**个数**（不列口名）");
  assert.equal(ok.sourceLabel, "端口来源：最近一次巡检快照", "★ portsFrom=snapshot 要显示来源");
  assert.deepEqual(ok.byState, [{ state: "NORMAL", count: 1, tone: "ok" }], "逐口状态按值聚合（只报个数）");

  const inUse = L.sentryView({ run: { phase: "done", outcome: L.sentryOutcome({ ok: false, status: 409, body: { ok: false, response: { error: "sentry_in_use" } } }) }, portsText: "PORT-1-1-2", dir: "out" });
  assert.equal(inUse.phase, "inUse");
  assert.equal(inUse.note.kind, "inUse");
  assert.equal(inUse.note.tone, "warn", "★ 409 走黄条（warn），不是 danger");
  assert.equal(inUse.note.text, "上一次检测还在进行，请稍后重试。", "409 的文案是契约原句");
  assert.equal(inUse.stateLabel, "", "★ 409 不该有终态徽标");
  assert.equal(inUse.resultLine, "");

  const err = L.sentryView({ run: { phase: "done", outcome: L.sentryOutcome({ ok: false, status: 500, body: { ok: false, response: { error: "boom", message: "后端原话" } } }) }, portsText: "PORT-1-1-2", dir: "out" });
  assert.equal(err.note.kind, "error");
  assert.equal(err.note.tone, "danger");
  assert.equal(err.note.text, "后端原话");

  const bad = L.sentryView({ run: null, portsText: " ,, ", dir: "out" });
  assert.equal(bad.note.kind, "ports", "高级里填了一串分隔符 ⇒ 提示「端口名无效」");
  assert.equal(bad.canStart, false, "手填的端口名无效时不许启动（别把「手填的意图」悄悄变成「走快照推导」）");

  // ★ 没有快照：黄条 + 要求里的原句（面板不另编诊断）
  const noSnap = L.sentryView({
    run: { phase: "done", outcome: L.sentryOutcome({ ok: false, status: 409, body: { ok: false, response: { error: "sentry_no_port_snapshot" } } }) },
    portsText: "", dir: "out",
  });
  assert.equal(noSnap.note.kind, "noSnapshot");
  assert.equal(noSnap.note.tone, "warn", "★ 没有快照走黄条（warn），不是红灯");
  assert.equal(noSnap.note.text, "这台设备还没有巡检快照 —— 先跑一次巡检，或展开「高级」手动指定端口");
  assert.equal(noSnap.stateLabel, "", "没有快照 → 没有终态徽标");
  assert.equal(noSnap.sourceLabel, "");
});

// ===========================================================================
// ② 渲染（迷你 React 跑随包那份实现）
// ===========================================================================

test("★★ 渲染：`TESTING` 的胶囊档位是 info，**不是** ok/success（DOM 级反向断言）", () => {
  const L = loadView();
  const view = L.sentryView({ run: { phase: "running" }, portsText: "PORT-1-1-2", dir: "out" });
  const tree = materialize(L.SentryOutcome({ view: view, deviceId: "1" }));
  const pill = findAll(tree, "sentry-state")[0];
  assert.ok(pill !== undefined, "进行中缺少状态胶囊");
  assert.equal(textOfNode(pill), "TESTING", "进行中的文案必须是后端词汇 TESTING");
  assert.equal(pill.props["data-tone"], "info", "★ TESTING 必须是 info（蓝）");
  for (const green of ["ok", "success"]) assert.notEqual(pill.props["data-tone"], green, "★ TESTING 被着色成 " + green);
  // 进行中**不该**有启动按钮（会叠着发第二次检测）
  assert.equal(findAll(tree, "sentry-start-btn").length, 0, "进行中还给了启动按钮");
});

test("★★★ 409 ⇒ 黄条（warn），**不是红灯**；更没有终态徽标", () => {
  const L = loadView();
  const view = L.sentryView({
    run: { phase: "done", outcome: L.sentryOutcome({ ok: false, status: 409, body: { ok: false, response: { error: "sentry_in_use", message: "in-use" } } }) },
    portsText: "PORT-1-1-2", dir: "out",
  });
  const tree = materialize(L.SentryOutcome({ view: view, deviceId: "1" }));
  const banner = findAll(tree, "sentry-in-use")[0];
  assert.ok(banner !== undefined, "409 没有黄条");
  assert.equal(banner.props["data-tone"], "warn", "★ 409 的提示档位必须是 warn");
  assert.notEqual(banner.props["data-tone"], "danger", "★ 409 被画成了红灯（会让人去查一个不存在的故障）");
  assert.ok(textOfNode(banner).includes("上一次检测还在进行，请稍后重试"), "409 的句子不对：" + textOfNode(banner));
  assert.equal(findAll(tree, "sentry-error").length, 0, "409 不该同时出现错误块");
  assert.equal(findAll(tree, "sentry-state").length, 0, "409 不该有终态徽标");
});

test("★★④ 409 no_snapshot ⇒ 黄条 + 「去跑一次巡检」直达动作（复用既有 trigger 回调）", () => {
  const L = loadView();
  const view = L.sentryView({
    run: { phase: "done", outcome: L.sentryOutcome({ ok: false, status: 409, body: { ok: false, response: { error: "sentry_no_port_snapshot", message: "这台设备还没有巡检快照，不知道哪些口有哨兵能力" } } }) },
    portsText: "", dir: "out",
  });
  let runs = 0;
  const tree = materialize(L.SentryOutcome({ view: view, deviceId: "1", onRun: function () { runs += 1; }, runLabel: "去跑一次巡检" }));
  const banner = findAll(tree, "sentry-no-snapshot")[0];
  assert.ok(banner !== undefined, "没有快照时缺少黄条");
  assert.equal(banner.props["data-tone"], "warn", "★ 没有快照是 warn（黄条），不是 danger");
  assert.ok(textOfNode(banner).includes("这台设备还没有巡检快照 —— 先跑一次巡检，或展开「高级」手动指定端口"), "文案不对：" + textOfNode(banner));
  assert.equal(findAll(tree, "sentry-in-use").length, 0, "★ no-snapshot 不该走「上一次检测还在进行」那条");
  assert.equal(findAll(tree, "sentry-state").length, 0, "没有快照不该有终态徽标");
  const action = findAll(tree, "sentry-run-inspection")[0];
  assert.ok(action !== undefined, "缺少「去跑一次巡检」的直达动作");
  assert.equal(textOfNode(action), "去跑一次巡检", "动作文案不对");
  action.props.onClick();
  assert.equal(runs, 1, "点了直达动作却没有调用既有 trigger 回调");
  // 没有可用回调时**不给**按钮（按钮不骗人）
  const noRun = materialize(L.SentryOutcome({ view: view, deviceId: "1", onRun: null, runLabel: "去跑一次巡检" }));
  assert.equal(findAll(noRun, "sentry-run-inspection").length, 0, "没有 trigger 回调时不该给按钮");
});

test("★★ 其它失败 ⇒ 只显示后端原话（danger），不是黄条", () => {
  const L = loadView();
  const view = L.sentryView({
    run: { phase: "done", outcome: L.sentryOutcome({ ok: false, status: 502, body: { ok: false, response: { error: "sentry_unavailable", message: "设备没有响应（原话）" } } }) },
    portsText: "PORT-1-1-2", dir: "out",
  });
  const tree = materialize(L.SentryOutcome({ view: view, deviceId: "1" }));
  const err = findAll(tree, "sentry-error")[0];
  assert.ok(err !== undefined, "失败态没有错误块");
  assert.equal(err.props["data-tone"], "danger");
  assert.ok(textOfNode(err).includes("设备没有响应（原话）"), "错误块没有显示后端原话");
  assert.equal(findAll(tree, "sentry-in-use").length, 0);
});

test("★★★ 正文里没有内部标识符；它们都在「技术细节」折叠里（一个都没删）", () => {
  const L = loadView();
  const view = L.sentryView({ run: { phase: "done", outcome: L.sentryOutcome(terminal("NORMAL")) }, portsText: "PORT-1-1-2", dir: "out" });
  const tree = materialize(L.SentryOutcome({ view: view, deviceId: "1" }));
  const fold = findAll(tree, "sentry-tech")[0];
  assert.ok(fold !== undefined, "缺少「技术细节」折叠");
  const foldText = textOfNode(fold);
  const bodyText = textOfNode(tree).replace(foldText, "");
  // 折叠里必须能对上的（原始字段名 + 路由串）；它们一个都**不许**进正文
  for (const id of ["portsFrom", "terminalState", "seenTesting", "statesByPort", "elapsedMs", "commitConfirmed", "timedOut", "polls", "oecm/devices/sentry/start"]) {
    assert.equal(bodyText.includes(id), false, "内部标识符进了正文：" + id);
    assert.ok(foldText.includes(id), "折叠里没有 " + id + "（一个都不许删）");
  }
  // 这两类名字本块从不显示（既不在正文、也不在折叠）—— 但"不许进正文"这条仍然要钉
  for (const id of ["sentry-state", "sentry_no_port_snapshot", "app-tag"]) {
    assert.equal(bodyText.includes(id), false, "内部标识符进了正文：" + id);
  }
  assert.ok(bodyText.includes("NORMAL"), "正文要有终态本身（后端词汇）");
  assert.ok(bodyText.includes("端口 1 个"), "正文只报端口**个数**（口名在折叠里）：" + bodyText);
});

test("★★① 常态**没有**端口输入：启动按钮可用；端口输入只在「高级：指定端口」折叠里（默认收起）", () => {
  const L = loadView();
  const tree = materialize(L.SentryStartBlock({ deviceId: "1", onSettled: function () {} }));
  const adv = findAll(tree, "sentry-advanced");
  assert.equal(adv.length, 1, "缺少「高级：指定端口」折叠");
  assert.equal(adv[0].type, "details", "高级区应当是一个 <details>");
  assert.notEqual(adv[0].props.open, true, "高级区默认应当收起");
  assert.ok(textOfNode(adv[0]).includes("高级：指定端口"), "高级折叠的标题不对：" + textOfNode(adv[0]).slice(0, 80));
  assert.ok(textOfNode(adv[0]).includes("仅在排查时使用；常规触发会使用设备最近一次巡检的口清单。"), "高级折叠里那句说明不对");
  // ★ 端口输入**只在**高级折叠里（常态正文里没有它）
  assert.equal(findAll(tree, "sentry-ports").length, 1, "端口输入不该出现在高级折叠之外（或压根没有）");
  assert.equal(findAll(adv[0], "sentry-ports").length, 1, "端口输入没有放在高级折叠里");
  assert.equal(findAll(tree, "sentry-dir-out")[0].props.checked, true, "方向默认 out");
  assert.equal(findAll(tree, "sentry-dir-in")[0].props.checked, false);
  const btn = findAll(tree, "sentry-start-btn")[0];
  assert.ok(btn !== undefined, "缺少启动按钮");
  assert.equal(btn.props.disabled, false, "★ 常态（没填端口）启动按钮就该可点 —— 口清单由服务端推导");
  assert.equal(btn.props.children, "启动");
  // 技术细节里始终有"本次请求"（还没启动过也要能对上路由与请求体；**不带** ports）
  const foldText = textOfNode(findAll(tree, "sentry-tech")[0]);
  assert.ok(foldText.includes("POST oecm/devices/sentry/start"), "折叠里没有路由");
  assert.match(foldText, /"id":"1","dirs":\["out"\]/u, "折叠里的请求体应当是 {id, dirs}（不带 ports）：" + foldText);
});

test("★★② 点启动时**不带** `ports`（口清单由服务端从最近一次巡检快照推导）", () => {
  const L = loadPure();
  const plain = L.sentryStartBody("oxc-d", [], "out");
  assert.deepEqual(plain, { id: "oxc-d", dirs: ["out"] });
  assert.equal("ports" in plain, false, "★ 常态请求体里不许出现 ports（空数组也不行 —— 那是「显式给了 0 个口」）");
  const explicit = L.sentryStartBody("oxc-d", ["PORT-1-1-2"], "out");
  assert.deepEqual(explicit, { id: "oxc-d", ports: ["PORT-1-1-2"], dirs: ["out"] }, "高级里真的填了口才带上 ports");
  // 组件必须走这个纯函数（不许再手拼 body）
  assert.ok(jsFnBody("SentryStartBlock").includes("sentryStartBody(props.deviceId, view.ports, view.dir)"), "启动时没有走 sentryStartBody");
});

test("★★③ `portsFrom` ⇒ 一句来源短标签（snapshot / explicit）；没给就不猜", () => {
  const L = loadView();
  const render = (from) => {
    const outcome = L.sentryOutcome(okResult(Object.assign({
      id: "1", ports: ["PORT-1-1-2"], dirs: ["out"], portsFrom: from,
      seenTesting: "true", terminalState: "NORMAL", timedOut: "false", polls: "3",
      elapsedMs: "1234", commitConfirmed: "true", statesByPort: { "PORT-1-1-2": "NORMAL" },
    })));
    const view = L.sentryView({ run: { phase: "done", outcome: outcome }, portsText: "", dir: "out" });
    return materialize(L.SentryOutcome({ view: view, deviceId: "1" }));
  };
  const snap = render("snapshot");
  assert.equal(textOfNode(findAll(snap, "sentry-ports-from")[0]), "端口来源：最近一次巡检快照");
  const expl = render("explicit");
  assert.equal(textOfNode(findAll(expl, "sentry-ports-from")[0]), "端口来源：手动指定");
  const none = render(undefined);
  assert.equal(findAll(none, "sentry-ports-from").length, 0, "后端没给 portsFrom ⇒ 不猜来源（不显示这句话）");
});

test("★★★⑤ 272 个口名**不进正文**（只报个数）；它们在「技术细节」的原始 JSON 里一个不少", () => {
  const L = loadView();
  const ports = Array.from({ length: 272 }, function (_, i) { return "PORT-1-1-" + String(i + 1); });
  const statesByPort = {};
  ports.forEach(function (p) { statesByPort[p] = "NORMAL"; });
  const outcome = L.sentryOutcome(okResult({
    id: "oxc-d", ports: ports, dirs: ["out"], portsFrom: "snapshot",
    seenTesting: "true", terminalState: "NORMAL", timedOut: "false", polls: "5",
    elapsedMs: "1512", commitConfirmed: "true", statesByPort: statesByPort,
  }));
  const view = L.sentryView({ run: { phase: "done", outcome: outcome }, portsText: "", dir: "out" });
  const tree = materialize(L.SentryOutcome({ view: view, deviceId: "oxc-d" }));
  const foldText = textOfNode(findAll(tree, "sentry-tech")[0]);
  const bodyText = textOfNode(tree).replace(foldText, "");
  assert.ok(bodyText.includes("端口 272 个"), "正文要报端口个数（272）：" + bodyText.slice(0, 200));
  assert.equal(findAll(tree, "sentry-states-by-value").length, 1, "缺少逐口状态聚合行");
  assert.ok(textOfNode(findAll(tree, "sentry-states-by-value")[0]).includes("272 个"), "逐口状态要按值聚合报个数");
  for (const name of ports) {
    assert.equal(bodyText.includes(name), false, "★ 272 个口名不该出现在正文：" + name);
    assert.ok(foldText.includes(name), "原始 JSON 里应当保留口名：" + name);
  }
});

// ===========================================================================
// ③ 接线：只在 device.manage 出现；结束时让报告重取（nonce+1）；不轮询
// ===========================================================================

test("★★① 「启动哨兵」只在 device.manage 时出现（判据 + 挂载两处都钉）", () => {
  assert.ok(
    source.includes("const canSentry = sentryVisible(caps.capabilities, CAP.DEVICE_MANAGE);"),
    "入口的判据没有走 sentryVisible(+CAP.DEVICE_MANAGE)",
  );
  const start = source.indexOf("const inspectionTab = mode !== \"device\" || tab !== \"inspection\"");
  assert.ok(start >= 0, "找不到「巡检」页签的构造点");
  const end = source.indexOf("const progressWrap", start);
  assert.ok(end > start, "找不到「巡检」页签构造的结尾");
  const tab = source.slice(start, end);
  assert.ok(tab.includes("canSentry"), "「巡检」页签里没有按 device.manage 门控");
  assert.match(tab, /canSentry\s*\n?\s*\?\s*jsx\(SentryStartBlock/u, "哨兵区块没有挂在 canSentry 条件下");
});

test("★★★④ 拿到终态 ⇒ 用同一条报告取数重取（nonce+1），不另起轮询", () => {
  const body = jsFnBody("SentryStartBlock");
  assert.ok(body.includes("sentryShouldRefetch(outcome)"), "重取前没有走 sentryShouldRefetch 判据");
  assert.ok(body.includes("props.onSettled()"), "没有触发外层重取");
  // 外层：哨兵挂载点把 onSettled 接到报告的 nonce 上（与进度区同一条出口）
  const mountStart = source.indexOf("jsx(SentryStartBlock, {");
  assert.ok(mountStart >= 0, "找不到哨兵区块的挂载点");
  // 挂载点就在「巡检」页签里、几百字符以内；取一段足够覆盖它的窗口来断言接线。
  const mount = source.slice(mountStart, mountStart + 400);
  assert.match(mount, /onSettled: function \(\) \{ setNonce\(function \(n\) \{ return n \+ 1; \}\); \}/u, "挂载点没有把 onSettled 接到 setNonce：\n" + mount);
  // 报告取数的那条 effect 依赖 nonce ⇒ 重取的是**报告**（#9 的结论就在里面）
  assert.match(source, /\}, \[nonce, deviceId\]\);/u, "报告的取数 effect 没有依赖 nonce");
  assert.ok(source.includes("[nonce, deviceId]"), "报告取数没有跟着 nonce 重取");
  // 不轮询：本块里不许出现定时器
  for (const bad of ["setInterval", "setTimeout", "requestAnimationFrame"]) {
    assert.equal(body.includes(bad), false, "SentryStartBlock 里出现了 " + bad + "（哨兵是瞬时态，不该轮询）");
  }
});

test("★ 面板与宿主半边的路由/请求体一致（三处都对得上）", () => {
  assert.equal(ROUTES.SENTRY_START, "/oecm/devices/sentry/start", "宿主半边的本地路由名不对");
  assert.equal(UPSTREAM.DEVICE_SENTRY_START, "/api/devices/sentry/start", "宿主半边的上游路径不对");
  assert.ok(source.includes('SENTRY_START: "oecm/devices/sentry/start"'), "面板的本地路由名与宿主半边不一致");
  // ★ 请求体走纯函数：常态 {id, dirs}（不带 ports），高级里填了口才带上 ports
  assert.ok(
    source.includes("body: sentryStartBody(props.deviceId, view.ports, view.dir)"),
    "启动请求体没有走 sentryStartBody（`ports` 可选这件事必须只有一处判据）",
  );
  assert.ok(source.includes("function sentryStartBody(deviceId, ports, dir)"), "找不到 sentryStartBody");
});

// ===========================================================================
// ④ 宿主代理：POST 原样转发、设备量级预算、失败原样带回
// ===========================================================================

async function okConfig() {
  const { mkdtemp, writeFile } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const dir = await mkdtemp(join(tmpdir(), "oecm-sentry-"));
  const path = join(dir, "api-auth.tsv");
  await writeFile(path, "TOKEN-human Human human\n", { mode: 0o600 });
  return { apiBase: "http://127.0.0.1:3921", tokenFile: path, timeoutMs: 2000 };
}

async function registeredRoutes() {
  const cfg = await okConfig();
  const registered = [];
  apply(
    { effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } },
    { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile },
  );
  return { cfg: cfg, byPath: new Map(registered.map((r) => [r.path, r])) };
}

/** 造一个可被 handler 读体的请求（handler 用 readJsonBody 读流）。 */
function reqWith(method, url, json) {
  return {
    method: method,
    url: url,
    [Symbol.asyncIterator]: async function* () {
      if (json !== undefined) yield Buffer.from(JSON.stringify(json));
    },
  };
}

test("★★ 代理：`POST /oecm/devices/sentry/start` 已注册（只接受 POST），body 原样转发", async () => {
  const { byPath } = await registeredRoutes();
  const route = byPath.get(ROUTES.SENTRY_START);
  assert.ok(route !== undefined, "宿主半边没有注册启动哨兵的代理（浏览器会 404）");
  assert.equal(route.kind, "exact");
  let status = null;
  await route.handler({ method: "GET" }, { writeHead: (s) => { status = s; }, end: () => {} });
  assert.equal(status, 405, "启动哨兵是写路径：GET 必须 405");

  const seen = [];
  const orig = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen.push({ url: String(url), method: init?.method, auth: init?.headers?.authorization, body: init?.body });
    return { status: 200, ok: true, text: async () => JSON.stringify({ id: "1", ports: ["PORT-1-1-2"], seenTesting: true, terminalState: "NORMAL", elapsedMs: 900, statesByPort: { "PORT-1-1-2": "NORMAL" } }) };
  };
  let captured = null;
  try {
    await route.handler(
      reqWith("POST", ROUTES.SENTRY_START, { id: "1", ports: ["PORT-1-1-2"], dirs: ["out"] }),
      { writeHead: () => {}, end: (b) => { captured = b; } },
    );
  } finally {
    globalThis.fetch = orig;
  }
  assert.equal(seen.length, 1);
  assert.equal(seen[0].method, "POST");
  assert.equal(seen[0].url, "http://127.0.0.1:3921/api/devices/sentry/start");
  assert.equal(seen[0].auth, "Bearer TOKEN-human", "令牌由宿主半边拼进 Authorization");
  assert.deepEqual(JSON.parse(seen[0].body), { id: "1", ports: ["PORT-1-1-2"], dirs: ["out"] }, "请求体必须原样转发");
  assert.equal(String(captured).includes("TOKEN-human"), false, "★ 响应体里不得出现令牌");
  const out = JSON.parse(String(captured));
  assert.equal(out.ok, true);
  assert.equal(out.response.terminalState, "NORMAL", "上游 JSON 原样带回");
});

test("★★ 代理用**设备量级**预算（≥20s，且真的生效）", async () => {
  assert.ok(SENTRY_START_TIMEOUT_MS >= 20000, "启动哨兵的预算不该小于 20s：" + SENTRY_START_TIMEOUT_MS);
  const { byPath } = await registeredRoutes();
  const route = byPath.get(ROUTES.SENTRY_START);
  const seen = [];
  const origTimeout = AbortSignal.timeout;
  const origFetch = globalThis.fetch;
  AbortSignal.timeout = function (ms) { seen.push(ms); return origTimeout.call(AbortSignal, ms); };
  globalThis.fetch = async () => ({ status: 200, ok: true, text: async () => JSON.stringify({ terminalState: "NORMAL" }) });
  try {
    await route.handler(reqWith("POST", ROUTES.SENTRY_START, { id: "1", ports: ["P"], dirs: ["out"] }), { writeHead: () => {}, end: () => {} });
  } finally {
    AbortSignal.timeout = origTimeout;
    globalThis.fetch = origFetch;
  }
  assert.deepEqual(seen, [SENTRY_START_TIMEOUT_MS], "这条路由没有用自己的预算（拿到的毫秒数：" + JSON.stringify(seen) + "）");
});

test("★★ 409 / 502 的 body 原样带回（面板据此分黄条/红灯）", async () => {
  const { byPath } = await registeredRoutes();
  const route = byPath.get(ROUTES.SENTRY_START);
  for (const spec of [
    { status: 409, body: { error: "sentry_in_use", message: "上一次检测还在进行", device: "1" } },
    { status: 502, body: { error: "sentry_unavailable", message: "设备没有响应（原话）", device: "1", step: "sentry.start", reason: "timeout", fixHint: "稍后重试" } },
  ]) {
    const orig = globalThis.fetch;
    globalThis.fetch = async () => ({ status: spec.status, ok: false, text: async () => JSON.stringify(spec.body) });
    let captured = null;
    try {
      await route.handler(reqWith("POST", ROUTES.SENTRY_START, { id: "1", ports: ["P"], dirs: ["out"] }), { writeHead: () => {}, end: (b) => { captured = b; } });
    } finally {
      globalThis.fetch = orig;
    }
    const out = JSON.parse(String(captured));
    assert.equal(out.ok, false, "非 2xx 不得被翻成 ok:true");
    assert.equal(out.upstreamStatus, spec.status);
    assert.deepEqual(out.response, spec.body, "上游 body 必须原样带回（面板只转述后端说过的话）");
  }
});
