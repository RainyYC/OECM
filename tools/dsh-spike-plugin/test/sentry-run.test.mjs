/*
 * OECM — P6 面板：**哨兵检测的第二根进度条**（t25）
 *
 * ============================================================================
 * 【这张网抓什么】
 *
 *   触发巡检现在**立即返回**（202 + jobId），进度靠页面既有的 1s 轮询；`sentry` 这一步在真机上
 *   要跑 ~5.4 分钟（272 口）。只有一根五段主进度条时，用户看到"哨兵=正在进行"就**没有别的信息**了
 *   —— 到底测了多少口、还要多久、有没有口测不了，全不知道。
 *   ⇒ 在**主进度条下方**再加一根「哨兵检测」条，数据来自**同一次**进度响应（不另起轮询）。
 *
 *   本网钉住的是**三条诚实规则**（这是这一条最容易写错的地方）：
 *   ① `etaMs` 是**估算** ⇒ 文案必须带"约"（不许写成精确剩余时间）；
 *   ② `timedOut` ⇒ 停在最后值 + 中性说明，**不是 100%、不是绿、不是红**（超时不是"检测失败"）；
 *   ③ `settled == total` ⇒ 完成态（收起），不再占位。
 *   以及：`progress` 缺失（旧后端）⇒ **不渲染**（不编）；`notTestable>0` 有说明句。
 *
 * ⚠️ 跑的是**真正随包发出去的那份实现**（`src/client.js`）；抽不到就大声失败。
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
    if (id === PRIMITIVES) return { Button: function Button(p) { return jsx("Button", p); }, StateDot: function StateDot(p) { return jsx("StateDot", p); } };
    throw new Error("测试替身没有准备这个模块（用到新依赖了？）：" + id);
  };
  const exportsObj = {};
  const factory = new Function(
    "require", "exports", "module",
    source + "\nreturn { sentryRunView, SentryRunBar, progressView };",
  );
  return factory(requireStub, exportsObj, { exports: exportsObj });
}

function materialize(element) {
  if (element === null || element === undefined) return null;
  // ★ 嵌套数组也要展开（组件的 children 里可以再套一个 map 出来的数组）
  if (Array.isArray(element)) return element.map(materialize);
  if (typeof element !== "object") return element;
  if (typeof element.type === "function") return materialize(element.type(element.props));
  const props = Object.assign({}, element.props);
  if (props.children !== undefined) props.children = materializeChildren(props.children);
  return { type: element.type, props: props, key: element.key };
}
function materializeChildren(children) {
  if (Array.isArray(children)) return children.map(materialize);
  return materialize(children);
}
function findAll(node, name, out) {
  const acc = out ?? [];
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const c of node) findAll(c, name, acc); return acc; }
  if (node.props && node.props["data-oecm-spike"] === name) acc.push(node);
  if (node.props && node.props.children !== undefined) findAll(node.props.children, name, acc);
  return acc;
}
function visibleText(node, out) {
  const acc = out ?? [];
  if (typeof node === "string") { acc.push(node); return acc; }
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const c of node) visibleText(c, acc); return acc; }
  if (node.props) visibleText(node.props.children, acc);
  return acc;
}
const textOfNode = (node) => visibleText(node).join("");

/** 进度响应里的 `sentry` 对象（只在 ran 时给 progress）。 */
const ranSentry = (progress, extra) => Object.assign({ state: "ran", ports: 272, terminalState: "NORMAL", polls: 4, elapsedMs: 1600, progress: progress }, extra ?? {});
const progressOf = (settled, total, extra) => Object.assign({ settled: settled, total: total, notTestable: 0, etaMs: 180000 }, extra ?? {});
const bar = (sentry) => materialize(loadClient().SentryRunBar({ run: loadClient().sentryRunView(sentry) }));

// ===========================================================================
// ① 出现 + settled/total
// ===========================================================================

test("★★① `ran` + `progress` ⇒ 出现第二根条，显示 `已完成 settled / total` 与真实百分比", () => {
  const L = loadClient();
  const run = L.sentryRunView(ranSentry(progressOf(120, 272)));
  assert.ok(run !== null, "ran + progress 应当有第二根条");
  assert.equal(run.kind, "running");
  assert.equal(run.percentText, "120 / 272");
  assert.equal(run.percent, 44, "120/272 ≈ 44%");
  const tree = bar(ranSentry(progressOf(120, 272)));
  const node = findAll(tree, "sentry-run")[0];
  assert.ok(node !== undefined, "没有渲染出第二根条");
  assert.equal(node.props["data-run-kind"], "running");
  assert.equal(textOfNode(findAll(tree, "sentry-run-count")[0]), "已完成 120 / 272");
  assert.ok(textOfNode(tree).includes("哨兵检测"), "标题不是「哨兵检测」");
  assert.equal(node.props["data-percent"], "44");
});

// ===========================================================================
// ② etaMs 带"约"
// ===========================================================================

test("★★② `etaMs` 只能当**估算**：文案必须带「约」，不许写成精确剩余时间", () => {
  const L = loadClient();
  const run = L.sentryRunView(ranSentry(progressOf(120, 272, { etaMs: 180000 })));
  assert.equal(run.etaText, "约还需 3 分钟");
  assert.match(run.etaText, /^约/, "估算必须带「约」");
  const tree = bar(ranSentry(progressOf(120, 272, { etaMs: 180000 })));
  assert.equal(textOfNode(findAll(tree, "sentry-run-eta")[0]), "约还需 3 分钟");
  // 小数值向上取整：40s ⇒ 约还需 1 分钟（不出现"约还需 0 分钟"）
  assert.equal(L.sentryRunView(ranSentry(progressOf(1, 272, { etaMs: 40000 }))).etaText, "约还需 1 分钟");
  // 没给 etaMs ⇒ 不编剩余时间
  assert.equal(L.sentryRunView(ranSentry(progressOf(1, 272, { etaMs: undefined }))).etaText, "");
});

// ===========================================================================
// ③ timedOut
// ===========================================================================

test("★★★③ `stalled`（卡死、放弃等待）⇒ 停在最后值；不是 100%、不是绿、不是红；文案是「放弃等待」", () => {
  const L = loadClient();
  const run = L.sentryRunView(ranSentry(progressOf(120, 272, { stalled: true, etaMs: 0 })));
  assert.equal(run.kind, "stalled");
  assert.equal(run.stalled, true);
  assert.equal(run.percent, 44, "停在最后的值（120/272）");
  assert.equal(run.collapsed, false, "放弃等待不许收起（那不是完成）");
  assert.equal(run.etaText, "", "放弃等待后不再给预计剩余");
  assert.ok(run.notes.indexOf("本轮已放弃等待：设备侧的检测可能仍在进行，以下不是终态") >= 0, "缺少 stalled 说明：" + JSON.stringify(run.notes));
  const tree = bar(ranSentry(progressOf(120, 272, { stalled: true })));
  const node = findAll(tree, "sentry-run")[0];
  assert.equal(node.props["data-run-kind"], "stalled");
  assert.equal(node.props["data-tone"], "neutral", "★ 卡死必须是中性档（不是绿、不是红）");
  assert.notEqual(node.props["data-tone"], "ok");
  assert.notEqual(node.props["data-tone"], "danger");
  assert.notEqual(node.props["data-percent"], "100", "★ 卡死不许显示成 100%");
  assert.ok(textOfNode(tree).includes("本轮已放弃等待：设备侧的检测可能仍在进行，以下不是终态"), "正文里没有那句中性说明");
  // 条还在（保留最后观测值），不是被移除
  assert.equal(findAll(tree, "sentry-run-count").length, 1, "卡死时仍要保留进度条与最后观测值");
  // 边界：settled==total 且 stalled ⇒ 仍不许画成"完成/100%"（封顶 99 + kind 仍是 stalled）
  const edge = L.sentryRunView(ranSentry(progressOf(272, 272, { stalled: true })));
  assert.equal(edge.kind, "stalled");
  assert.equal(edge.collapsed, false);
  assert.ok(edge.percent <= 99, "卡死即便数值已满也不许显示 100%：" + String(edge.percent));
  // 正文不出现字段名（只进折叠）
  for (const rawField of ["stalled", "timedOut"]) {
    assert.equal(textOfNode(tree).includes(rawField), false, "字段名进了正文：" + rawField);
  }
});

test("★★③-兼容 旧响应只有 `timedOut` ⇒ 仍认；文案保留旧的「已超出本轮等待」；两者同时出现时以 stalled 为准", () => {
  const L = loadClient();
  // 旧后端：没有 stalled 键，只有 timedOut
  const legacy = L.sentryRunView(ranSentry(progressOf(120, 272, { timedOut: true })));
  assert.equal(legacy.kind, "timedOut", "旧字段 timedOut 仍要认（兼容）");
  assert.ok(legacy.notes.indexOf("已超出本轮等待，剩余口仍在设备上检测") >= 0, "旧字段的文案不该被换掉：" + JSON.stringify(legacy.notes));
  assert.notEqual(legacy.notes[0], "本轮已放弃等待：设备侧的检测可能仍在进行，以下不是终态", "旧字段不套新文案");
  assert.equal(legacy.percent, 44);
  // 两者同时出现 ⇒ stalled 优先（语义更准）
  const both = L.sentryRunView(ranSentry(progressOf(120, 272, { stalled: true, timedOut: true })));
  assert.equal(both.kind, "stalled", "stalled 与 timedOut 同时出现时以 stalled 为准");
  assert.ok(both.notes.indexOf("本轮已放弃等待：设备侧的检测可能仍在进行，以下不是终态") >= 0);
  // stalled=false 但 timedOut=true（后端明确说没卡死）⇒ 以 stalled=false 为准 ⇒ 不是 stalled
  const explicitFalse = L.sentryRunView(ranSentry(progressOf(120, 272, { stalled: false, timedOut: true })));
  assert.equal(explicitFalse.kind, "running", "stalled 明确为 false 时不许再拿 timedOut 当卡死");
});

// ===========================================================================
// ④ settled == total ⇒ 收起
// ===========================================================================

test("★★④ `settled == total` ⇒ 完成态并收起（只留一行「已完成」，不再占一根条）", () => {
  const L = loadClient();
  const run = L.sentryRunView(ranSentry(progressOf(272, 272)));
  assert.equal(run.kind, "done");
  assert.equal(run.collapsed, true);
  assert.equal(run.percent, 100);
  const tree = bar(ranSentry(progressOf(272, 272)));
  const node = findAll(tree, "sentry-run")[0];
  assert.ok(node !== undefined, "完成态应当留一行");
  assert.equal(node.props["data-run-kind"], "done");
  assert.ok(textOfNode(tree).includes("哨兵检测已完成 272 / 272"), "完成态文案不对：" + textOfNode(tree));
  // 收起 = 不再画"已完成 x / y + 条"那套（计数钩子只属于进行中的形态）
  assert.equal(findAll(tree, "sentry-run-count").length, 0, "完成态还留着进行中的计数行");
});

// ===========================================================================
// ⑤ 缺失/旧后端 ⇒ 不渲染
// ===========================================================================

test("★★⑤ `progress` 缺失 / 不是 ran / 数不出来 ⇒ **不渲染**第二根条（不编）", () => {
  const L = loadClient();
  assert.equal(L.sentryRunView(null), null);
  assert.equal(L.sentryRunView({ state: "skipped", reason: "in_use", progress: progressOf(1, 2) }), null, "没真的在测 ⇒ 没有第二根条");
  assert.equal(L.sentryRunView({ state: "filled" }), null);
  assert.equal(L.sentryRunView(ranSentry(undefined)), null, "旧后端没有 progress ⇒ 不渲染");
  assert.equal(L.sentryRunView(ranSentry(null)), null);
  assert.equal(L.sentryRunView(ranSentry("x")), null);
  assert.equal(L.sentryRunView(ranSentry({ total: 0, settled: 0 })), null, "分母 0 ⇒ 不画（不算 NaN）");
  assert.equal(L.sentryRunView(ranSentry({ total: "abc", settled: 1 })), null);
  assert.equal(materialize(L.SentryRunBar({ run: null })), null);
  // progressView 也要透传这一层（旧后端 ⇒ sentryRun=null；新后端 ⇒ 有）
  const noField = L.progressView({ ok: true, status: 200, body: { ok: true, response: { state: "RUNNING", doneSteps: 1, totalSteps: 5 } } });
  assert.equal(noField.sentryRun, null);
  const withField = L.progressView({ ok: true, status: 200, body: { ok: true, response: { state: "RUNNING", doneSteps: 1, totalSteps: 5, sentry: ranSentry(progressOf(120, 272)) } } });
  assert.equal(withField.sentryRun.kind, "running");
  assert.equal(withField.sentryRun.percentText, "120 / 272");
});

// ===========================================================================
// ⑥ notTestable > 0
// ===========================================================================

test("★★⑥ `notTestable > 0` ⇒ 一句短注（另有 K 个口本轮不可测）", () => {
  const L = loadClient();
  const run = L.sentryRunView(ranSentry(progressOf(120, 272, { notTestable: 12 })));
  assert.ok(run.notes.indexOf("另有 12 个口本轮不可测（织构占用/读不到）") >= 0, "缺少不可测说明：" + JSON.stringify(run.notes));
  const tree = bar(ranSentry(progressOf(120, 272, { notTestable: 12 })));
  assert.ok(textOfNode(tree).includes("另有 12 个口本轮不可测（织构占用/读不到）"));
  // 0 ⇒ 不出现这句
  assert.equal(L.sentryRunView(ranSentry(progressOf(120, 272, { notTestable: 0 }))).notes.length, 0);
  // 超时 + 不可测 可以同时出现（两句都在）
  const both = L.sentryRunView(ranSentry(progressOf(120, 272, { timedOut: true, notTestable: 3 })));
  assert.equal(both.notes.length, 2, "超时与不可测应当各一句：" + JSON.stringify(both.notes));
});

// ===========================================================================
// ⑦ 不另起轮询 + 原始字段只在折叠
// ===========================================================================

test("★⑦ 不另起轮询（复用页面 1s 进度轮询）；原始字段名不进正文", () => {
  const L = loadClient();
  const block = source.slice(source.indexOf("/** @oecm-sentry-phase:begin */"), source.indexOf("/** @oecm-sentry-phase:end */"));
  assert.equal(/setInterval|setTimeout/u.test(block), false, "第二根条自己起了定时器（应当复用进度轮询）");
  const tree = bar(ranSentry(progressOf(120, 272, { etaMs: 180000, notTestable: 12 })));
  const bodyText = textOfNode(tree);
  for (const raw of ["settled", "notTestable", "etaMs", "timedOut", "stalled", "progress"]) {
    assert.equal(bodyText.includes(raw), false, "内部字段名进了正文：" + raw);
  }
  // 原始对象（后端那一份）挂在 view 上，供「技术细节」折叠逐字显示
  const run = L.sentryRunView(ranSentry(progressOf(120, 272)));
  assert.deepEqual(run.raw, progressOf(120, 272));
});
