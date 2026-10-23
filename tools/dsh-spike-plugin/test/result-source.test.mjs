/*
 * OECM — P6 面板：**报告的判据来源**（t20：`post_trigger` / `snapshot`）
 *
 * ============================================================================
 * 【这张网抓什么】
 *
 *   巡检里含**写操作**：先读 components，再触发哨兵写（t19 的顺序）。所以报告里同一个口的
 *   `#9` 结果可能来自两种地方：
 *     · `post_trigger` —— 本轮触发哨兵后**轮询到的终态**（刚测的）；
 *     · `snapshot`     —— 取数那一步读到的**快照原值**（本轮哨兵没跑成时 = 设备遗留值）。
 *   不把来源标在行上，用户会把"设备昨天留下的 PASS"当成"刚测的 PASS" ——
 *   这是本页最容易误读的地方（`source` 字段就是为它加的）。
 *
 *   本网钉：
 *   ② `post_trigger` ⇒「本轮检测结果」，且**不是绿**（只有 PASS/FAIL 才是结论色）；
 *   ③ `snapshot` ⇒「快照原值（本轮未跑哨兵）」，与 ② 的文案不同、档位是**警示**；
 *   ④ `null`/缺字段 ⇒ **不渲染标记**（不编）；一行里来源不一致 ⇒「来源不一致」；
 *   ⑤ 原始字段名 `source` 的值只在「技术细节（后端原始字段）」折叠里（正文只有中文）。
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
    if (id === PRIMITIVES) {
      return {
        Button: function Button(props) { return jsx("Button", props); },
        StateDot: function StateDot(props) { return jsx("StateDot", props); },
      };
    }
    throw new Error("测试替身没有准备这个模块（用到新依赖了？）：" + id);
  };
  const exportsObj = {};
  const factory = new Function(
    "require", "exports", "module",
    source + "\nreturn { RESULT_SOURCE_MARK, resultSourceKind, resultSourceMark, CheckItem, ReportTech };",
  );
  return factory(requireStub, exportsObj, { exports: exportsObj });
}

/** 组件元素 → 展开（Pill/StateDot 这类组件要真的调用一次才能看到 data-tone）。 */
function materialize(element) {
  if (element === null || element === undefined) return null;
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

/** 一个 #9 的检查项（272 条结果，来源由参数定）。 */
function check9(sourceValue, count) {
  const n = count ?? 3;
  const results = [];
  for (let i = 0; i < n; i += 1) {
    results.push({ subject: "PORT-1-1-" + String(i + 1), status: "PASS", expected: "NORMAL", actual: "NORMAL", detail: "", source: sourceValue });
  }
  return { checkId: "9", name: "哨兵检测状态", results: results };
}
const row = (entry) => materialize(loadClient().CheckItem({ entry: entry, open: false, hidden: false, onOpenChange: function () {} }));

// ===========================================================================
// ② post_trigger
// ===========================================================================

test("★★② `post_trigger` ⇒「本轮检测结果」，且**不是绿**（只有 PASS/FAIL 才是结论色）", () => {
  const L = loadClient();
  const mark = L.resultSourceMark(check9("post_trigger").results);
  assert.ok(mark !== null, "post_trigger 没有标记");
  assert.equal(mark.kind, "post_trigger");
  assert.equal(mark.text, "本轮检测结果");
  assert.notEqual(mark.tone, "ok", "★ 来源标记被画成了绿（它不是结论）");
  assert.notEqual(mark.tone, "success");
  assert.equal(mark.tone, "neutral", "来源是**事实**，用中性档");

  const tree = row(check9("post_trigger", 272));
  const pill = findAll(tree, "check-source-post_trigger")[0];
  assert.ok(pill !== undefined, "行上没有渲染出来源标记");
  assert.equal(pill.props["data-tone"], "neutral", "★ 渲染出来不是中性档");
  assert.equal(textOfNode(pill), "本轮检测结果");
});

// ===========================================================================
// ③ snapshot
// ===========================================================================

test("★★③ `snapshot` ⇒「快照原值（本轮未跑哨兵）」，档位**警示**、与 post_trigger 文案不同", () => {
  const L = loadClient();
  const mark = L.resultSourceMark(check9("snapshot").results);
  assert.ok(mark !== null, "snapshot 没有标记");
  assert.equal(mark.kind, "snapshot");
  assert.equal(mark.text, "快照原值（本轮未跑哨兵）");
  assert.equal(mark.tone, "warning", "snapshot 是**警示**（这行不是本轮实测）");
  assert.notEqual(mark.text, L.resultSourceMark(check9("post_trigger").results).text, "两种来源文案必须不同");

  const tree = row(check9("snapshot"));
  const pill = findAll(tree, "check-source-snapshot")[0];
  assert.ok(pill !== undefined, "行上没有渲染出 snapshot 标记");
  assert.equal(pill.props["data-tone"], "warning");
  assert.equal(textOfNode(pill), "快照原值（本轮未跑哨兵）");
  // 不要与「没评估」的灰混淆：它是警示档，不是 neutral
  assert.notEqual(pill.props["data-tone"], "neutral");
});

// ===========================================================================
// ④ null / 缺字段 / 认不出 ⇒ 不渲染；mixed ⇒ 来源不一致
// ===========================================================================

test("★★④ 没有 `source`（旧报告 / 该项不区分）⇒ **不渲染标记**；认不出的值也不编", () => {
  const L = loadClient();
  assert.equal(L.resultSourceMark([]), null);
  assert.equal(L.resultSourceMark(undefined), null);
  assert.equal(L.resultSourceMark([{ status: "PASS" }]), null, "缺字段 ⇒ 不显示");
  assert.equal(L.resultSourceMark([{ status: "PASS", source: null }]), null);
  assert.equal(L.resultSourceMark([{ status: "PASS", source: "" }]), null);
  assert.equal(L.resultSourceMark([{ status: "PASS", source: "future_kind" }]), null, "认不出的来源：不编中文");
  // 渲染：没有标记时，行上不该出现 check-source-<any>
  const tree = row({ checkId: "1", name: "告警", results: [{ status: "PASS" }] });
  assert.equal(findAll(tree, "check-source-post_trigger").length, 0);
  assert.equal(findAll(tree, "check-source-snapshot").length, 0);
  // 同一行来源不一致 ⇒ 不挑一个冒充整行
  const mixed = L.resultSourceMark([{ source: "post_trigger" }, { source: "snapshot" }]);
  assert.equal(mixed.kind, "mixed");
  assert.equal(mixed.text, "来源不一致");
  assert.equal(mixed.tone, "warning");
});

// ===========================================================================
// ⑤ 原始字段只在折叠里
// ===========================================================================

test("★★⑤ 原始字段名 `source` 的值只进「技术细节」折叠（正文只有中文标记）", () => {
  const L = loadClient();
  const entry = check9("post_trigger", 2);
  const tree = row(entry);
  const bodyText = textOfNode(tree);
  for (const raw of ["post_trigger", "snapshot", "source"]) {
    assert.equal(bodyText.includes(raw), false, "内部标识符进了正文：" + raw);
  }
  // 报告的技术细节折叠里保留原始值（逐字：checkId=来源）
  const report = { device: "oxc-d", startedAt: "2026-10-23T02:00:00Z", receivedAt: "2026-10-23T02:00:01Z", reports: [entry], notRun: [] };
  const tech = materialize(L.ReportTech({
    report: report,
    counts: { checksWithResults: 1, results: 2, fail: 0, notRun: 0 },
    notRun: [],
    entries: [entry],
  }));
  const rowTech = findAll(tech, "report-tech-source")[0];
  assert.ok(rowTech !== undefined, "技术细节里没有「判据来源（原始）」行");
  assert.ok(textOfNode(rowTech).includes("9=post_trigger"), "折叠里没有原始值：" + textOfNode(rowTech));
});
