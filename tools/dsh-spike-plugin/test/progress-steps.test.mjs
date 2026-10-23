/*
 * OECM — P6 面板：**进度分段与后端 totalSteps=5 对齐**（t17）
 *
 * ============================================================================
 * 【这张网抓什么】
 *
 *   后端把巡检进度改成了 **5 段**：哨兵排在**第 0 段**（`InspectionPhase.SENTRY("sentry")`，
 *   跳过也算走过一步），后面才是 components / links / topologies / alarms。
 *   面板原来的分段表只有 **4 段**，而且"已做/当前"是靠**序号**算的（`i < doneSteps`）——
 *   分母变 5 后整体**错开一格**：`doneSteps=1` 会把 components 标成"已返回"，
 *   而真正做完的是哨兵；失败时也会指错段。
 *
 *   本网钉的是：
 *   ① 5 段齐全、顺序（components → sentry → links → topologies → alarms）与后端
 *      `InspectionPhase` 的枚举**逐字一致**
 *      （从后端源码里读——后端加步/改名时这里会红）；
 *   ② `currentStep="sentry"` 有标签（"正在做哨兵检测…"）；
 *   ③ `doneSteps` = 0 / 1 / 5 时高亮不串位；`failedStep="sentry"` 能定位到哨兵段；
 *   ④ 分母来自后端的 `totalSteps`（不写死 4）；旧后端 `totalSteps=4` 时不画哨兵段（版本同步期也诚实）。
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
    if (id === PRIMITIVES) return { Button: function Button(props) { return jsx("Button", props); } };
    throw new Error("测试替身没有准备这个模块（用到新依赖了？）：" + id);
  };
  const exportsObj = {};
  const factory = new Function(
    "require", "exports", "module",
    source + "\nreturn { PROGRESS_STEP_DEFS, progressStepDefs, progressStepStates, progressStepDesc, ProgressStepsBar };",
  );
  return factory(requireStub, exportsObj, { exports: exportsObj });
}

function findAll(node, name, out) {
  const acc = out ?? [];
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const c of node) findAll(c, name, acc); return acc; }
  if (node.props && node.props["data-oecm-spike"] === name) acc.push(node);
  if (node.props && node.props.children !== undefined) findAll(node.props.children, name, acc);
  return acc;
}
const stepsOf = (tree) => findAll(tree, "progress-step").map(function (n) {
  return { wire: n.props["data-step"], state: n.props["data-step-state"] };
});

/** 一个 running/success/… 的 `progressView` 形状（只给分段要用的字段）。 */
const view = (over) => Object.assign({ kind: "running", done: 0, total: 5, currentStep: "", failedStep: "" }, over ?? {});

// ===========================================================================
// ① 5 段、哨兵第 0 位、顺序与后端枚举一致
// ===========================================================================

test("★★① `totalSteps=5` ⇒ 5 段全渲染，顺序 = components→sentry→…（与后端 InspectionPhase 逐字一致）", () => {
  const L = loadClient();
  const defs = L.progressStepDefs(5);
  assert.equal(defs.length, 5, "5 段（哨兵 + 4 步取数）");
  // ★ t19/t20：哨兵**不再**是第 0 段（口清单来自本轮 components 取数 ⇒ 先读后写）
  assert.deepEqual(defs.map((d) => d[0]), ["components", "sentry", "links", "topologies", "alarms"]);
  assert.equal(defs[1][1], "哨兵检测", "第 2 段（下标 1）的说明不是「哨兵检测」");

  // ★ 从**后端源码**里读枚举顺序（不是我们手抄的）：对不上就红（后端加步/改名/挪位置）。
  const kotlin = readFileSync(join(here, "..", "..", "..", "app", "src", "main", "kotlin", "com", "oecm", "app", "InspectionProgress.kt"), "utf8");
  const enumBlock = /enum class InspectionPhase\(val wire: String\)\s*\{([\s\S]*?)\n\s*\}/u.exec(kotlin);
  assert.ok(enumBlock !== null, "后端源码里找不到 InspectionPhase 枚举（改名了？）");
  const backendOrder = Array.from(enumBlock[1].matchAll(/[A-Z_]+\("([^"]+)"\)/gu)).map((m) => m[1]);
  assert.deepEqual(defs.map((d) => d[0]), backendOrder, "面板分段顺序与后端 InspectionPhase 不一致（会整体错位）");

  // 渲染层：5 个 step 节点，按顺序
  const tree = L.ProgressStepsBar({ view: view({ done: 5, kind: "success" }), pct: 100 });
  assert.equal(tree.props["data-total"], "5", "分母应当印后端给的 totalSteps");
  assert.deepEqual(stepsOf(tree).map((s) => s.wire), backendOrder);
});

// ===========================================================================
// ② currentStep="sentry" 有标签
// ===========================================================================

test("★★② `currentStep=\"sentry\"` ⇒ 有标签（正在做哨兵检测…）；认不出的步不编", () => {
  const L = loadClient();
  assert.equal(L.progressStepDesc("sentry"), "哨兵检测");
  assert.equal(L.progressStepDesc("topologies"), "拓扑登记");
  assert.equal(L.progressStepDesc("something_new"), "", "没登记的步不给标签（不编名字）");
  assert.equal(L.progressStepDesc(""), "");
  // 接线：正在跑那一行用 progressStepDesc(view.currentStep) 渲染「 · 正在做…」
  assert.ok(source.includes("progressStepDesc(view.currentStep)"), "正在跑那一行没有接 currentStep");
  assert.ok(source.includes('" · 正在做" + desc + "…"'), "标签文案不是「 · 正在做…」");
  assert.ok(source.includes('"data-oecm-spike": "progress-current-step"'), "缺少 progress-current-step 钩子");
});

// ===========================================================================
// ③ doneSteps 0/1/5 不串位；failedStep="sentry" 定位到哨兵段
// ===========================================================================

test("★★③ `doneSteps` 0/1/5 的高亮：哨兵是第 0 段，不会整体错开一格", () => {
  const L = loadClient();
  const render = (over) => stepsOf(L.ProgressStepsBar({ view: view(over), pct: null }));

  // done=0：components 正在进行（t19 起它才是第 0 段）
  assert.deepEqual(render({ done: 0, currentStep: "components" }), [
    { wire: "components", state: "current" },
    { wire: "sentry", state: "todo" },
    { wire: "links", state: "todo" },
    { wire: "topologies", state: "todo" },
    { wire: "alarms", state: "todo" },
  ]);
  // done=1：components 已返回、哨兵正在进行（★ 旧顺序会在这里把哨兵标成 done → 错位）
  assert.deepEqual(render({ done: 1 }), [
    { wire: "components", state: "done" },
    { wire: "sentry", state: "current" },
    { wire: "links", state: "todo" },
    { wire: "topologies", state: "todo" },
    { wire: "alarms", state: "todo" },
  ]);
  // done=5（成功）：全 done
  assert.deepEqual(render({ kind: "success", done: 5 }), [
    { wire: "components", state: "done" },
    { wire: "sentry", state: "done" },
    { wire: "links", state: "done" },
    { wire: "topologies", state: "done" },
    { wire: "alarms", state: "done" },
  ]);
  // 失败：失败在哨兵段（第 2 段），components 已返回
  assert.deepEqual(render({ kind: "failed", done: 1, failedStep: "sentry" }), [
    { wire: "components", state: "done" },
    { wire: "sentry", state: "failed" },
    { wire: "links", state: "todo" },
    { wire: "topologies", state: "todo" },
    { wire: "alarms", state: "todo" },
  ]);
  // 失败在中间段：只错那一格（后端语义：doneSteps 是"做完了几段"，失败那段在 done 的位置上）
  assert.deepEqual(render({ kind: "failed", done: 3, failedStep: "topologies" }), [
    { wire: "components", state: "done" },
    { wire: "sentry", state: "done" },
    { wire: "links", state: "done" },
    { wire: "topologies", state: "failed" },
    { wire: "alarms", state: "todo" },
  ]);
});

// ===========================================================================
// ④ 分母来自后端
// ===========================================================================

test("★★④ 分母/段数来自后端的 `totalSteps`，不写死 4：5 ⇒ 5 段；旧后端 4 ⇒ 4 段（没有哨兵段）", () => {
  const L = loadClient();
  assert.equal(L.progressStepDefs(5).length, 5);
  assert.equal(L.progressStepDefs(4).length, 4, "旧后端（totalSteps=4）不该多画一段哨兵");
  assert.deepEqual(L.progressStepDefs(4).map((d) => d[0]), ["components", "links", "topologies", "alarms"], "旧后端的 4 段没有哨兵（不是简单取前后 N 段）");
  // 没见过的分母：照全表画（不猜），仍然印后端给的数
  assert.equal(L.progressStepDefs(7).length, 5);

  const five = L.ProgressStepsBar({ view: view({ total: 5, done: 2 }), pct: 40 });
  assert.equal(five.props["data-total"], "5");
  assert.equal(five.props["data-done"], "2");
  assert.equal(five.props["data-percent"], "40");
  const four = L.ProgressStepsBar({ view: view({ total: 4, done: 2 }), pct: 50 });
  assert.equal(four.props["data-total"], "4", "分母必须印后端给的数");
  assert.equal(four.props["data-percent"], "50");
  assert.equal(stepsOf(four).length, 4, "段数跟着分母走");
  // ★ 没有步态可画时（没在跑/取数失败）不画条 —— 与既有纪律一致（404 不是 0%）
  assert.equal(L.ProgressStepsBar({ view: view({ kind: "none", done: null, total: null }), pct: null }), null);
});
