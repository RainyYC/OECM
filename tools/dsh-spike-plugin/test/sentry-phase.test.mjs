/*
 * OECM — P6 面板：**「本轮哨兵」那一行**（t16）
 *
 * ============================================================================
 * 【这张网抓什么】
 *
 *   哨兵是巡检的**前置动作**：巡检先跑一次哨兵检测，再把结果写进本轮报告的 #9。
 *   可面板以前看不到"这一轮到底跑没跑" ⇒ 用户会把 `#9=PASS` 读成"刚测的"，
 *   而它可能只是**设备遗留值**（哨兵没跑，报告里的 #9 仍是设备当前状态）。
 *   ⇒ 进度区与报告头部各给一句，说清"本轮跑没跑"。
 *
 *   本网钉的是**判据与纪律**，不是某段 HTML：
 *   ① `ran` 那句只报**端口个数**（272 个口这种量级不列名字），带终态与耗时；
 *   ② `skipped/no_snapshot` 有那句"机器人话"+「去跑一次巡检」动作（点它真的调既有回调）；
 *   ③ 5 种 `skipped` reason 的句子**各不相同**（用户据此知道该干什么）；
 *   ④ 字段缺失（旧报告）⇒ **不渲染**（不编"本轮哨兵未执行"这种没有依据的话）；
 *   ⑤ 内部标识符（`sentry`/`no_snapshot`/`state`/字段名）**不进正文**，只在技术细节折叠里；
 *   ⑥ 档位：`ran`/`skipped` = neutral（**不是绿**：只有 PASS 才是绿），`failed` = danger。
 *
 * ⚠️ 跑的是**真正随包发出去的那份实现**（`src/client.js`；`lib/client.js` 由它逐字复现）。
 *    抽不到 / 装不上会**大声失败**，绝不静默跳过。
 * ============================================================================
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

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
    if (id === PRIMITIVES) return { Button: function Button(props) { return jsx("Button", props); } };
    throw new Error("测试替身没有准备这个模块（用到新依赖了？）：" + id);
  };
  const exportsObj = {};
  const factory = new Function(
    "require", "exports", "module",
    source + "\nreturn { sentryPhaseView, SENTRY_SKIP_TEXT, sentryPhaseSeconds, SentryPhaseLine, progressView };",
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

const phase = (payload) => ({ id: "oxc-d", dirs: ["out"], seenTesting: "true", terminalState: "NORMAL", timedOut: "false", polls: "5", elapsedMs: "1512", commitConfirmed: "true", portsFrom: "snapshot", statesByPort: { "PORT-1-1-2": "NORMAL" }, ...payload });

// ===========================================================================
// ① `ran`
// ===========================================================================

test("★★① `ran`：只报端口**个数**与终态（不列名字；`polls`/`elapsedMs` 只进折叠）", () => {
  const L = loadClient();
  // ★ 后端真实形状：`ports` 是**个数**（`"ports":272`），不是口名数组。
  const v = L.sentryPhaseView(phase({ state: "ran", ports: 272, terminalState: "NORMAL", polls: 5, elapsedMs: 1512 }));
  assert.equal(v.kind, "ran");
  assert.equal(v.tone, "neutral", "★ `ran` 不是绿（只有 PASS 才是绿）");
  assert.notEqual(v.tone, "ok");
  // ★ t17：正文只要「几个口 + 终态」；`polls`/`elapsedMs` 是排障细节，收进折叠。
  assert.equal(v.text, "本轮哨兵已执行：272 个口 · 终态 NORMAL");
  assert.equal(/秒|轮询/.test(v.text), false, "耗时/轮询次数不该进正文（t17：只进折叠）");
  // 不替接口断言"看没看到 TESTING"（接口只给终态与轮询次数）
  assert.equal(/检测中/.test(v.text), false, "不能声称「检测中→」（后端没给这个事实）");
  // 数组形状也认（旧契约写法），但仍然只报个数
  const arr = L.sentryPhaseView(phase({ state: "ran", ports: Array.from({ length: 272 }, function (_, i) { return "PORT-1-1-" + String(i + 1); }), terminalState: "NORMAL", elapsedMs: "1512" }));
  assert.match(arr.text, /272 个口/);
  for (let i = 0; i < 272; i += 1) assert.equal(arr.text.includes("PORT-1-1-" + String(i + 1)), false, "★ 口名不该进正文");
  // 没有 ports 字段 ⇒ 不编个数（其余照旧）
  const noPorts = L.sentryPhaseView(phase({ state: "ran", ports: undefined, terminalState: "FAILED", elapsedMs: "900" }));
  assert.equal(noPorts.text.includes("个口"), false, "后端没给 ports ⇒ 不许编出端口个数");
  assert.match(noPorts.text, /终态 FAILED/);
  assert.equal(noPorts.tone, "neutral", "★ 终态 FAILED 也不是这一行变红的理由（这一行讲的是「跑没跑」）");
});

// ===========================================================================
// ② `skipped / no_snapshot` + 动作
// ===========================================================================

test("★★② `skipped/no_snapshot`：那句提示 + 「去跑一次巡检」动作（点它真的调既有回调）", () => {
  const L = loadClient();
  const v = L.sentryPhaseView(phase({ state: "skipped", reason: "no_snapshot" }));
  assert.equal(v.kind, "skipped");
  assert.equal(v.tone, "neutral");
  assert.match(v.text, /还没有历史快照/);
  assert.match(v.text, /#9 读到的是设备当前值，不是本轮检测结果/);
  assert.equal(v.action, true, "no_snapshot 必须给「去跑一次巡检」入口");

  let runs = 0;
  const tree = materialize(L.SentryPhaseLine({ phase: v, slot: "report-sentry", onRun: function () { runs += 1; }, runLabel: "去跑一次巡检" }));
  const line = findAll(tree, "report-sentry")[0];
  assert.ok(line !== undefined, "没有渲染出那一行");
  assert.equal(line.props["data-tone"], "neutral");
  assert.ok(textOfNode(line).includes("还没有历史快照"), "文案不对：" + textOfNode(line));
  const btn = findAll(tree, "report-sentry-run")[0];
  assert.ok(btn !== undefined, "缺少「去跑一次巡检」按钮");
  assert.equal(textOfNode(btn), "去跑一次巡检");
  btn.props.onClick();
  assert.equal(runs, 1, "点了按钮没有调用既有回调");
  // 没有回调 ⇒ 不给按钮（按钮不骗人）
  const noRun = materialize(L.SentryPhaseLine({ phase: v, slot: "report-sentry", onRun: null }));
  assert.equal(findAll(noRun, "report-sentry-run").length, 0);
});

/** 组件元素 → 展开（只展开本页用到的那几个：SentryPhaseLine 自己就是普通函数）。 */
function materialize(element) {
  if (element === null || element === undefined) return null;
  // ★ 原语（字符串/数字）原样留下 —— 否则 `textOfNode` 会把正文读成空串（假失败）。
  if (typeof element !== "object") return element;
  if (typeof element === "function") return materialize(element({}));
  if (element.type === "Button") {
    return { type: "Button", props: element.props, key: element.key };
  }
  const props = Object.assign({}, element.props);
  if (props.children !== undefined) props.children = materializeChildren(props.children);
  return { type: element.type, props: props, key: element.key };
}
function materializeChildren(children) {
  if (Array.isArray(children)) return children.map(materialize);
  return materialize(children);
}

// ===========================================================================
// ③ 5 种 skipped 的句子各不相同
// ===========================================================================

test("★★③ 5 种 `skipped` reason 各给一句能指导行动的话，且互不相同", () => {
  const L = loadClient();
  const reasons = ["no_snapshot", "in_use", "no_capability", "disabled", "no_sentry_ports"];
  const texts = reasons.map(function (r) { return L.sentryPhaseView(phase({ state: "skipped", reason: r })).text; });
  texts.forEach(function (t, i) { assert.ok(t !== "", reasons[i] + " 没有句子"); });
  assert.equal(new Set(texts).size, texts.length, "★ 有重复的句子（用户分不清该干什么）：" + JSON.stringify(texts));
  // 每句都要有依据（不是"本轮哨兵未执行"一句通吃），且都点出后果（#9 不是本轮结论）
  assert.match(texts[0], /历史快照/);
  assert.match(texts[1], /in-use/);
  assert.match(texts[2], /设备管理权限/);
  assert.match(texts[3], /「巡检前置哨兵」/);
  assert.match(texts[4], /带哨兵配置的口/);
  for (const t of texts) assert.match(t, /#9 读到的是设备当前值，不是本轮检测结果/, "每句都要说清后果：" + t);
  // 认不出的 reason：通用句（不编细节；原值仍在折叠里）
  const unknown = L.sentryPhaseView(phase({ state: "skipped", reason: "something_new" }));
  assert.equal(unknown.text, "本轮哨兵未执行");
  assert.equal(unknown.action, false, "认不出的 reason 不许给「去跑一次巡检」（不知道该让她干什么）");
});

// ===========================================================================
// ④ 字段缺失 ⇒ 不渲染
// ===========================================================================

test("★★④ 没有这个字段（旧报告/旧后端）⇒ **不渲染**，绝不编", () => {
  const L = loadClient();
  for (const raw of [undefined, null, {}, "ran", 3, [], { state: "weird_new_state" }]) {
    assert.equal(L.sentryPhaseView(raw), null, "形状不对/没登记的值必须返回 null：" + JSON.stringify(raw));
  }
  assert.equal(materialize(L.SentryPhaseLine({ phase: null, slot: "report-sentry" })), null, "phase=null 时组件必须返回 null");
  // progressView：没有 sentry 字段 ⇒ sentry=null（进度区据此不渲染那一行）
  const noField = L.progressView({ ok: true, status: 200, body: { ok: true, response: { state: "SUCCESS", doneSteps: 5, totalSteps: 5, finishedAt: "2026-10-23T02:00:00Z" } } });
  assert.equal(noField.sentry, null);
  // 有线：进度视图会带上后端给的 sentry（totalSteps 从 4 变 5 也照原样透传）
  const withField = L.progressView({ ok: true, status: 200, body: { ok: true, response: { state: "SUCCESS", doneSteps: 5, totalSteps: 5, finishedAt: "2026-10-23T02:00:00Z", sentry: phase({ state: "skipped", reason: "in_use" }) } } });
  assert.equal(withField.sentry.kind, "skipped");
  assert.equal(withField.sentry.reason, "in_use");
  assert.equal(withField.total, 5, "totalSteps=5 原样透传（不在面板里写死 4）");
  assert.equal(withField.percent, 100);
  // 报告那一行必须由字段驱动（不是无条件渲染）
  assert.ok(source.includes("phase: sentryPhaseView(report.sentry)"), "报告头部没有把 `report.sentry` 接到 sentryPhaseView");
  assert.ok(source.includes("phase: view.sentry"), "进度区没有把 `view.sentry` 接到 SentryPhaseLine");
});

// ===========================================================================
// ⑤ 内部标识符不进正文
// ===========================================================================

test("★★⑤ 内部标识符不进正文；原始对象只在「技术细节」折叠里（一个都不少）", () => {
  const L = loadClient();
  const cases = [
    phase({ state: "ran", ports: ["PORT-1-1-2"], terminalState: "NORMAL", elapsedMs: "1512", polls: "5" }),
    phase({ state: "skipped", reason: "no_snapshot" }),
    phase({ state: "skipped", reason: "no_capability" }),
    phase({ state: "failed", reason: "rpc_failed" }),
  ];
  // ⚠️ `failed` 的 `reason` 是**后端原话**（接口里没有别的 message）⇒ 它*该*出现在正文；
  //    其余机读码（skipped 的 reason、`state`、字段名）一个都不许进正文。
  const tokens = ["sentry", "no_snapshot", "no_capability", "state", "reason", "ports", "terminalState", "polls", "elapsedMs"];
  for (const raw of cases) {
    const tree = materialize(L.SentryPhaseLine({ phase: L.sentryPhaseView(raw), slot: "progress-sentry", withTech: true }));
    const fold = findAll(tree, "progress-sentry-tech")[0];
    assert.ok(fold !== undefined, "缺少「技术细节」折叠");
    const foldText = textOfNode(fold);
    const bodyText = textOfNode(tree).replace(foldText, "");
    for (const t of tokens) {
      assert.equal(bodyText.includes(t), false, "内部标识符进了正文：" + t + "｜正文=" + bodyText);
    }
    // skipped 的机读 reason 不许进正文（正文是那句人话）；failed 的 reason 例外（它就是后端原话）
    if (raw.state === "skipped") assert.equal(bodyText.includes(raw.reason), false, "skipped 的 reason 进了正文：" + raw.reason);
    // ran 的 polls/elapsedMs 不进正文，但在折叠里有（上面逐字一致那条已覆盖；这里显式钉一次）
    if (raw.state === "ran") {
      assert.equal(bodyText.includes("polls"), false);
      assert.equal(bodyText.includes("elapsedMs"), false);
      assert.equal(bodyText.includes("1512"), false, "耗时数值不该进正文");
    }
    // 原始对象一个字段都没删、没被改写（折叠里就是后端给的那一份，逐字一致）
    for (const k of Object.keys(raw)) assert.ok(foldText.includes(k), "折叠里丢了字段 " + k);
    assert.ok(foldText.includes(JSON.stringify(raw, null, 2)), "折叠里的原始对象被改写/截断了（应当逐字一致）");
  }
});

// ===========================================================================
// ⑥ 档位 / failed
// ===========================================================================

test("★★⑥ 只有 `failed` 才红，且只转述后端原话", () => {
  const L = loadClient();
  const f = L.sentryPhaseView(phase({ state: "failed", message: "设备回了 rpc-error（原话）" }));
  assert.equal(f.kind, "failed");
  assert.equal(f.tone, "danger");
  assert.match(f.text, /设备回了 rpc-error（原话）/);
  assert.match(f.text, /#9 读到的是设备当前值/, "失败也要说清后果");
  const tree = materialize(L.SentryPhaseLine({ phase: f, slot: "report-sentry" }));
  assert.equal(findAll(tree, "report-sentry")[0].props["data-tone"], "danger");
  // 没有 message ⇒ 用 reason；连 reason 都没有 ⇒ 明确说"后端没给原因"（不编诊断）
  assert.match(L.sentryPhaseView(phase({ state: "failed", reason: "timeout" })).text, /timeout/);
  assert.match(L.sentryPhaseView(phase({ state: "failed" })).text, /没有给出原因/);
});
