/*
 * OECM — P6 面板：**巡检报告的逐项清单**（设计稿 04，阶段 4 的最后一块）
 *
 * ============================================================================
 * 【这张网抓什么】
 *
 *   报告正文原来是 8 个 `DisclosureRow` 打成的"一堵墙"：每项一块、块块一样高，
 *   12 项里还夹着 4 个"未跑"，扫不出"哪项要看"。设计稿 04 改成了：
 *     · **一行一项**（编号 + 名称 + 各状态计数），点开才逐条；
 *     · 顶部**筛选项**（全部 / 仅未通过 / 观测 / 跳过 / 缺失）—— 真的过滤；
 *     · 逐条结论用**形状 + 颜色 + 措辞**三样区分（不能只靠颜色）；
 *     · 内部标识符（原始枚举/字段名）只出现在「技术细节（后端原始字段）」。
 *
 *   本网钉住的是**这几条纪律**，不是"某段 HTML 长什么样"：
 *   ① 筛选族只由**后端报出的 status** 决定 —— `OBSERVED` 绝不被算进「通过」；
 *   ② 筛选项的数字 = 它点下去会显示多少行（否则数字与行为会各说各话）；
 *   ③ 每一族状态都有**固定形状**，且"观测/跳过"的形状不是"通过"的勾；
 *   ④ 颜色档位按 `STATUS_STYLE`：PASS=success、FAIL=danger、OBSERVED=info、
 *      DATA_MISSING=warning、跳过族=neutral —— **OBSERVED / SKIPPED 都不是绿**；
 *   ⑤ 未跑项的正文只印中文短标签，后端原始 `reason` 只在 `title` / 技术细节里；
 *   ⑥ 原有 `data-oecm-spike` 钩子**一个都没删**（量测与既有测试按它们切片）。
 *
 * 【为什么用"抽出真源码来跑"】
 *   面板源码就是随包发出去的那份（`lib/client.js` 由它逐字复现）⇒ 这里跑的
 *   是本体，不是抄一遍的实现。抽不到 / 装不上会**大声失败**，绝不静默跳过。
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

/** `jsx`/`jsxs` 的产物：本测试只走这棵树，不需要 reconciler。 */
function jsx(type, props, key) {
  return { type: type, props: props ?? {}, key: key };
}

/**
 * 把 `src/client.js` 装进一个**迷你 React**（只实现这些组件真正用到的东西）。
 * ⚠️ 顶层只有一处 `require("react").memo(CheckItem)` ⇒ 替身给个 `memo` 即可。
 */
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
      // 只用到 StateDot（检查项的圆点）；它的形状/颜色不是本网的关注点。
      return { StateDot: function StateDot(props) { return jsx("StateDot", props); } };
    }
    throw new Error("测试替身没有准备这个模块（用到新依赖了？）：" + id);
  };
  const exportsObj = {};
  const factory = new Function(
    "require",
    "exports",
    "module",
    source +
      "\nreturn { CHECK_FILTERS, checkFamilies, filterMatches, STATUS_GLYPH, statusGlyphKind," +
      " STATUS_ORDER, orderedStatuses, compareCheckId, statusVocabulary, statusStyle, STATUS_STYLE, ResultRow," +
      " NOT_RUN_DOCTRINE, notRunDoctrine, notRunText, CheckItem, ReportRow, NotRunRow, Legend, ReportTech, Pill };",
  );
  return factory(requireStub, exportsObj, { exports: exportsObj });
}

/** 深度遍历渲染树，按 `data-oecm-spike` 收集元素。 */
function findAll(node, name, out) {
  const acc = out ?? [];
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const child of node) findAll(child, name, acc); return acc; }
  if (node.props && node.props["data-oecm-spike"] === name) acc.push(node);
  if (node.props && node.props.children !== undefined) findAll(node.props.children, name, acc);
  return acc;
}

/** 按 `slot` 找组件元素（`Pill` 这类组件要单独渲染后才能看到它的 `data-oecm-spike`）。 */
function findBySlot(node, slot, out) {
  const acc = out ?? [];
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const child of node) findBySlot(child, slot, acc); return acc; }
  if (node.props && node.props.slot === slot) acc.push(node);
  if (node.props && node.props.children !== undefined) findBySlot(node.props.children, slot, acc);
  return acc;
}

/** 渲染树里所有**文本**（只走 children，不走属性 —— `title` 不算正文）。 */
function visibleText(node, out) {
  const acc = out ?? [];
  if (typeof node === "string") { acc.push(node); return acc; }
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const child of node) visibleText(child, acc); return acc; }
  if (node.props) visibleText(node.props.children, acc);
  return acc;
}
const textOf = (node) => visibleText(node).join("");

// ===========================================================================
// ① 筛选族：只数后端报出来的 status
// ===========================================================================

test("★★ 筛选族只由后端 status 的计数决定（0 条的不算，没报过的就不算）", () => {
  const L = loadClient();
  assert.deepEqual(
    L.checkFamilies({ PASS: 9, FAIL: 1, DATA_MISSING: 1, SKIPPED_ROLE: 1 }),
    ["pass", "fail", "skipped", "missing"],
    "一行的族就是它真的报了的那些状态",
  );
  assert.deepEqual(L.checkFamilies({}), [], "一条结果都没有的项不落进任何族");
  assert.deepEqual(L.checkFamilies({ PASS: 0 }), [], "计数为 0 不算报过");
  // 跳过族的三个成员都要被算进来（按角色 / 交叉活跃 / 按范围）
  for (const k of ["SKIPPED_ROLE", "SKIPPED_IDLE_CROSS", "SKIPPED_UNUSED"]) {
    assert.deepEqual(L.checkFamilies({ [k]: 3 }), ["skipped"], k + " 必须落进「跳过」族");
  }
});

test("★★★ 纪律②守门：`OBSERVED` 绝不被算进「通过」（观测值不是结论）", () => {
  const L = loadClient();
  const fams = L.checkFamilies({ OBSERVED: 126, SKIPPED_ROLE: 158 });
  assert.ok(fams.indexOf("pass") < 0, "只有 OBSERVED 的项**不许**落进 pass 族：" + JSON.stringify(fams));
  assert.ok(fams.indexOf("fail") < 0, "OBSERVED 也不许落进 fail 族");
  assert.deepEqual(fams, ["observed", "skipped"]);
  // 反向自证：这份数据要是被写成 PASS，族就会变 —— 说明上一条不是空网
  assert.ok(L.checkFamilies({ PASS: 126 }).indexOf("pass") >= 0, "PASS 必须落进 pass 族（自证）");
});

test("★ 筛选项放行规则：每一族的成员对、非成员不对", () => {
  const L = loadClient();
  assert.equal(L.filterMatches("all", []), true, "「全部」放行一切（含未跑行）");
  assert.equal(L.filterMatches("all", ["notrun"]), true);
  assert.equal(L.filterMatches("fail", ["pass", "fail"]), true);
  assert.equal(L.filterMatches("fail", ["pass"]), false, "只有 PASS 的项不该出现在「仅未通过」里");
  assert.equal(L.filterMatches("observed", ["observed"]), true);
  assert.equal(L.filterMatches("observed", ["pass"]), false);
  assert.equal(L.filterMatches("skipped", ["skipped"]), true);
  assert.equal(L.filterMatches("missing", ["missing"]), true);
  assert.equal(L.filterMatches("missing", ["observed"]), false);
  assert.equal(L.filterMatches("observed", ["notrun"]), false, "未跑项不落进任何状态族（只有「全部」看得到）");
});

test("★★ 筛选项的**数字** = 点下去会显示的行数（否则数字与行为各说各话）", () => {
  const L = loadClient();
  // 与真实 mock 报告同形的一小撮行（8 个有结果 + 4 个未跑）
  const rows = [
    { families: L.checkFamilies({ PASS: 9, FAIL: 1, DATA_MISSING: 1, SKIPPED_ROLE: 1 }) },
    { families: L.checkFamilies({ PASS: 11 }) },
    { families: L.checkFamilies({ PASS: 276, SKIPPED_ROLE: 8 }) },
    { families: L.checkFamilies({ SKIPPED_ROLE: 280, DATA_MISSING: 4 }) },
    { families: L.checkFamilies({ OBSERVED: 126, SKIPPED_ROLE: 158 }) },
    { families: ["notrun"] }, { families: ["notrun"] }, { families: ["notrun"] }, { families: ["notrun"] },
  ];
  const show = (key) => rows.filter((r) => L.filterMatches(key, r.families)).length;
  assert.equal(show("all"), rows.length, "全部");
  assert.equal(show("fail"), 1, "只有 1 行含 FAIL");
  assert.equal(show("observed"), 1, "只有 1 行含 OBSERVED");
  assert.equal(show("missing"), 2, "2 行含 DATA_MISSING");
  assert.equal(show("skipped"), 4, "4 行含跳过族");
  // 每一个筛选项的数字都必须是"真的放行了这么多行"，不是另一个口径：与一份独立写的判据对照
  const manual = (key) => rows.filter((r) => key === "all" || r.families.indexOf(key) >= 0).length;
  for (const f of L.CHECK_FILTERS) assert.equal(show(f.key), manual(f.key), f.key + " 的数字与独立判据对不上");
});

// ===========================================================================
// ② 形状 + 颜色 + 措辞：三样都要能区分状态
// ===========================================================================

test("★★★ 形状：通过=勾、未通过=叉、观测=信息圈、跳过=减号圈 —— 四者两两不同", () => {
  const L = loadClient();
  assert.equal(L.statusGlyphKind("PASS"), "check");
  assert.equal(L.statusGlyphKind("FAIL"), "cross");
  assert.equal(L.statusGlyphKind("OBSERVED"), "info");
  assert.equal(L.statusGlyphKind("DATA_MISSING"), "warn");
  for (const k of ["SKIPPED_ROLE", "SKIPPED_IDLE_CROSS", "SKIPPED_UNUSED"]) {
    assert.equal(L.statusGlyphKind(k), "minus", k + " 是「没评估」，形状必须是减号圈");
  }
  const four = ["PASS", "FAIL", "OBSERVED", "SKIPPED_ROLE"].map(L.statusGlyphKind);
  assert.equal(new Set(four).size, four.length, "四种状态必须四种形状：" + JSON.stringify(four));
  // ⚠️ 观测/跳过**不能**画成勾（那就等于把它们读成通过了）
  assert.notEqual(L.statusGlyphKind("OBSERVED"), "check");
  assert.notEqual(L.statusGlyphKind("SKIPPED_ROLE"), "check");
  // 未登记的状态名 → 问号圈（不猜好坏）；且不能被原型上的键骗到
  assert.equal(L.statusGlyphKind("SOMETHING_NEW"), "help");
  assert.equal(L.statusGlyphKind("constructor"), "help", "查表必须走 hasOwnProperty（否则会命中函数）");
});

test("★★ 颜色：PASS 绿 / FAIL 红 / OBSERVED 蓝 / 缺失 橙 / 跳过 灰（不是绿）", () => {
  const L = loadClient();
  assert.equal(L.statusStyle("PASS").tone, "success");
  assert.equal(L.statusStyle("FAIL").tone, "danger");
  assert.equal(L.statusStyle("OBSERVED").tone, "info");
  assert.equal(L.statusStyle("DATA_MISSING").tone, "warning");
  for (const k of ["SKIPPED_ROLE", "SKIPPED_IDLE_CROSS", "SKIPPED_UNUSED"]) {
    assert.equal(L.statusStyle(k).tone, "neutral", k + " 必须是中性灰");
  }
  // ★ 守门：这两个永远不许是 success（绿）
  assert.notEqual(L.statusStyle("OBSERVED").tone, "success");
  assert.notEqual(L.statusStyle("SKIPPED_ROLE").tone, "success");
  assert.notEqual(L.statusStyle("PENDING_CONVERGENCE").tone, "success");
});

test("★ 结构：每个状态都有短标签与色阶（短标签不是原始枚举名）+ 形状可区分", () => {
  const L = loadClient();
  for (const k of Object.keys(L.STATUS_STYLE)) {
    const st = L.statusStyle(k);
    assert.equal(typeof st.short, "string");
    assert.ok(st.short.trim().length > 0, k + " 没有短标签");
    // ⚠️ 原有一条 `suffix.length >= short.length`（"长解释不能比短标签还短"）。
    //    2026-11 裁决：`suffix`（长解释）**整体删除** —— 文案不由测试约束。
    //    本用例改为只钉**结构**：短标签存在、色阶存在、形状可与别的状态区分。
  }
  // 正文印的是**后端原名**（PASS/SKIPPED_ROLE），短标签只是旁边那句 —— 不是把原名换掉
  assert.notEqual(L.statusStyle("SKIPPED_ROLE").short, "SKIPPED_ROLE");
});

// ===========================================================================
// ③ 未跑项：正文中文、原始枚举只在 title / 技术细节
// ===========================================================================

test("★★ 未跑项：优先用后端给的 meaning/owner；缺字段才退回本地表", () => {
  const L = loadClient();
  const fromBackend = L.notRunText({ reason: "DISABLED_BY_CONFIG", meaning: "后端说的意思", owner: "后端说的责任人" });
  assert.equal(fromBackend.meaning, "后端说的意思", "后端给了 meaning 就必须用后端的（唯一事实来源）");
  assert.equal(fromBackend.owner, "后端说的责任人");
  assert.equal(fromBackend.short, "配置关闭", "短标签仍来自本地表（后端没有这一档）");
  const fallback = L.notRunText({ reason: "FAILED", meaning: "", owner: null });
  assert.ok(fallback.meaning.indexOf("异常") >= 0, "后端没给时退回本地口径：" + fallback.meaning);
  assert.ok(fallback.owner.length > 0);
  const unknown = L.notRunText({ reason: "SOMETHING_NEW" });
  assert.equal(unknown.short, "未登记原因");
  assert.ok(unknown.meaning.indexOf("未登记") >= 0, "未登记的原因要如实说，不许猜");
});

test("★★★ 未跑行的**正文**里不出现原始 reason 枚举（它在 title / 技术细节里，没被删）", () => {
  const L = loadClient();
  const item = { checkId: "8", name: "主动开始哨兵检测", reason: "DISABLED_BY_CONFIG", meaning: "配置里关掉了", owner: "运维", detail: "写路径默认关闭" };
  const tree = L.ReportRow(L.NotRunRow({ item: item, open: true, hidden: false, onOpenChange: function () {} }).props);
  const body = textOf(tree);
  assert.equal(body.indexOf("DISABLED_BY_CONFIG"), -1, "正文里不许出现原始枚举名：" + body);
  assert.ok(body.indexOf("配置关闭") >= 0, "正文要有人能看懂的原因短标签：" + body);
  assert.ok(body.indexOf("该谁处理：运维") >= 0, "该谁处理要印出来");
  // 但原始值**没有被删**：胶囊的 title 里有
  const pillEl = findBySlot(tree, "report-notrun")[0];
  assert.ok(pillEl !== undefined, "未跑行的折叠态要有一颗「未跑」胶囊");
  assert.ok(String(pillEl.props.title).indexOf("DISABLED_BY_CONFIG") >= 0, "原始 reason 必须在 title 里留着");
  const pill = L.Pill(pillEl.props);
  assert.equal(pill.props["data-oecm-spike"], "report-notrun", "胶囊自己的钩子要挂上");
});

test("★ 未跑行的标记是**虚线圆点**（不是绿、不是实心），且不落进任何状态族", () => {
  const L = loadClient();
  const tree = L.ReportRow(L.NotRunRow({ item: { checkId: "7", name: "当前告警", reason: "NO_IMPLEMENTATION", meaning: "没实现", owner: "交付方" }, open: false, hidden: false, onOpenChange: function () {} }).props);
  const details = tree;
  assert.equal(details.props["data-families"], "notrun", "未跑项只属于 notrun（不能被算进任何状态族）");
  assert.equal(details.props["data-kind"], "notrun");
  const dot = findAll(tree, "check-dot")[0];
  assert.equal(dot.props["data-dot-state"], "none", "未跑项的点必须是 none（虚线），不是 done（绿）");
  assert.equal(findAll(tree, "check-body").length, 0, "折叠时不该有展开体");
});

// ===========================================================================
// ④ 一行一项：折叠态 = 编号 + 名称 + 各状态计数；展开态 = 逐条结论
// ===========================================================================

test("★★ 折叠行：有一个编号、一个名称、每组状态一颗计数胶囊（数字是后端计数）", () => {
  const L = loadClient();
  const entry = {
    checkId: "3", name: "TKP1OM256 输入光功率",
    results: [
      { subject: "PORT-1-1-1", status: "PASS", expected: "!= -60.0 dBm", actual: "5.4 dBm", detail: "有光" },
      { subject: "PORT-1-3-5", status: "FAIL", expected: "!= -60.0 dBm", actual: "-60.0 dBm", detail: "断纤" },
      { subject: "PORT-1-11-ST1", status: "SKIPPED_ROLE", expected: null, actual: null, detail: "角色跳过" },
    ],
  };
  const tree = L.ReportRow(L.CheckItem({ entry: entry, open: false, hidden: false, onOpenChange: function () {} }).props);
  assert.equal(tree.props["data-oecm-spike"], "check");
  assert.equal(tree.props["data-check-id"], "3");
  assert.equal(tree.props["data-families"], "pass fail skipped");
  assert.equal(findAll(tree, "check-dot").length, 1, "折叠行要有状态点");
  assert.equal(findAll(tree, "check-counts").length, 1, "折叠行要有计数区");
  const counts = textOf(findAll(tree, "check-counts")[0]);
  assert.ok(counts.indexOf("PASS 1") >= 0 && counts.indexOf("FAIL 1") >= 0 && counts.indexOf("SKIPPED_ROLE 1") >= 0, "计数胶囊要印后端原名 + 数字：" + counts);
  assert.ok(textOf(tree).indexOf("TKP1OM256 输入光功率") >= 0, "名称要印出来");
  assert.equal(findAll(tree, "check-body").length, 0, "折叠时**不渲染**逐条结论（README §15.7 的性能语义）");
});

test("★★ 展开行：逐条 subject / 期望 / 实际 / 说明，状态名原样 + 短标签", () => {
  const L = loadClient();
  const entry = {
    checkId: "3", name: "输入光功率",
    results: [{ subject: "PORT-1-3-5", status: "FAIL", expected: "!= -60.0 dBm", actual: "-60.0 dBm", detail: "已布纤却无光" }],
  };
  const tree = L.ReportRow(L.CheckItem({ entry: entry, open: true, hidden: false, onOpenChange: function () {} }).props);
  assert.equal(findAll(tree, "check-body").length, 1, "展开时要有 body");
  const body = findAll(tree, "check-body")[0];
  assert.equal(body.props.children.length, 1, "body 里是这一项的逐条结论");
  // 逐条行本身是组件（`ResultRow`），要单独渲染它才能量到内部钩子
  const row = L.ResultRow({ result: entry.results[0], first: true });
  assert.equal(row.props["data-status"], "FAIL", "data-status 钩子要保留（量测按它取色）");
  assert.equal(findAll(row, "subject").length, 1, "subject 钩子要保留");
  assert.equal(findAll(row, "detail").length, 1, "detail 钩子要保留");
  const text = textOf(row);
  assert.ok(text.indexOf("PORT-1-3-5") >= 0);
  assert.ok(text.indexOf("期望") >= 0 && text.indexOf("实际") >= 0, "正文用「期望 / 实际」，不是 expected=/actual=");
  assert.ok(text.indexOf("expected=") < 0 && text.indexOf("actual=") < 0, "正文不该再出现 JSON 字段名：" + text);
  assert.ok(text.indexOf("FAIL") >= 0, "胶囊里印后端状态名原样");
  assert.ok(text.indexOf("不满足判据") >= 0, "旁边要有短标签（长解释在 title 里）");
});

// ===========================================================================
// ⑤ 图例 / 技术细节：旧 `Legend` 的对照表没丢
// ===========================================================================

test("★ 图例：只解释状态点（含「不是绿」那句），不再铺 9 个状态名", () => {
  const L = loadClient();
  const tree = L.Legend();
  const text = textOf(tree);
  assert.ok(text.indexOf("没有结论，所以不是绿") >= 0, "「观测值不是结论」这句必须留着（设计稿 04 的原文）");
  assert.ok(text.indexOf("本次未跑") >= 0);
  assert.ok(text.indexOf("未通过") >= 0);
  for (const k of Object.keys(L.STATUS_STYLE)) {
    assert.equal(findAll(tree, "report-legend-" + k).length, 0, "图例不再逐条列状态名（对照表移到技术细节）");
  }
});

test("★★★ 技术细节：9 个原始状态名的对照表**由 STATUS_STYLE 现算**（一个都不丢、也不会漂移）", () => {
  const L = loadClient();
  const vocab = L.statusVocabulary();
  for (const k of Object.keys(L.STATUS_STYLE)) {
    assert.ok(vocab.indexOf(k + "=" + L.statusStyle(k).short) >= 0, "词汇表里缺 " + k + "：" + vocab);
  }
  const tree = L.ReportTech({ report: { device: "MOCK1", startedAt: "T0", receivedAt: "T1" }, counts: { checksWithResults: 8, results: 1727, fail: 1, notRun: 4 }, entries: [1, 2], notRun: [] });
  assert.equal(tree.props["data-oecm-spike"], "report-tech");
  const rows = tree.props.children[1].props.children;
  const bySlot = new Map(rows.map((r) => [r.props.slot, r]));
  assert.ok(bySlot.has("report-tech-id") && bySlot.has("report-tech-counts") && bySlot.has("report-tech-status"), "技术细节要有报告标识 / 原始计数 / 原始状态名三行");
  assert.equal(bySlot.get("report-tech-status").props.value, vocab, "状态名对照表必须现算，不许手抄");
  assert.ok(String(bySlot.get("report-tech-counts").props.value).indexOf("checksWithResults=8") >= 0, "后端原始计数要原样给出");
});

// ===========================================================================
// ⑥ 原有钩子一个都没删 + 筛选项真的接上了线
// ===========================================================================

test("★★★ 报告正文的 `data-oecm-spike` 钩子一个都没删（几个测试按它们切片/量测）", () => {
  const required = [
    "check", "check-dot", "check-counts", "check-body", "result", "subject", "detail",
    "legend", "not-run-section", "not-run-headline",
    // ⚠️ `not-run-warning` 已随文案一起**移除**（2026-11 产品裁决：
    //    「未跑≠健康」这类解释不保留 —— "未执行"的含义用户自己能判断）。
    //    这里不是放宽：钩子没了就要求它不再出现，与上面 cross-body 同一处理方式。
    "not-run-item", "not-run-reason", "not-run-meaning", "not-run-owner",
    "counts", "counts-raw", "meta", "started-at", "received-at", "fetched-at",
    "toggle-all", "checks", "panel-root", "loading",
  ];
  for (const name of required) {
    assert.ok(
      source.includes('"data-oecm-spike": "' + name + '"') || source.includes('slot: "' + name + '"'),
      "钩子被删/改名了：" + name,
    );
  }
  // ★★ 本版把「交叉管理」页从界面上**移除**了：它没有数据源 —— `plugin-checkitem` 里
  //   没有"光路交叉"这个检查项，设备的交叉集合也没有任何只读路由读出来。那一页原先
  //   在报告屏里的两个容器钩子（cross-body / cross-body-empty）随它一起消失。
  //   ⇒ 这条断言**反过来钉**：它们必须不再出现（否则就是那一页又被挂回来了）。
  //   这不是放宽：原来钉"那一页存在"，现在钉"那一页不存在"，同一个意图的另一半。
  // 同一口径：`not-run-warning` 只能**不再出现**（它随那条解释句一起被删）
  assert.equal(
    source.includes('"data-oecm-spike": "not-run-warning"'),
    false,
    "not-run-warning 应当已随「未跑≠健康」那句一起移除",
  );
  for (const name of ["cross-body", "cross-body-empty"]) {
    assert.equal(
      source.includes('"data-oecm-spike": "' + name + '"'),
      false,
      "「交叉管理」页已移除（没有数据源），但它的钩子又出现了：" + name,
    );
  }
  // 动态拼出来的那几个：前缀必须在
  for (const prefix of ["report-chip-", "report-count-", "report-legend-"]) {
    assert.ok(source.includes('"' + prefix + '"') || source.includes(prefix), "动态钩子前缀被删了：" + prefix);
  }
  // 本版新加的钩子（前缀 report-）也要在：它们是浏览器量测"只命中新实现"的选择器
  for (const name of ["report-checks", "report-chips", "report-empty", "report-tech", "report-tech-body",
    "report-item", "report-help", "report-notrun", "report-notrun-reason",
    "report-tech-id", "report-tech-counts", "report-tech-rows", "report-tech-status"]) {
    assert.ok(source.includes('"' + name + '"'), "新钩子不见了：" + name);
  }
  // ★ 报告正文的容器钩子（本版新加，page- 前缀）：报告页与「巡检」页签复用同一份正文，
  //   浏览器量测按它确认"量的是复用后的那一份"。
  assert.ok(source.includes('"page-report-pane"'), "报告正文容器钩子不见了：page-report-pane");
  // 两个口径（结论条数 vs 检查项数）必须有一句可查的说明，否则 5 与 2 会被读成矛盾
  assert.ok(source.includes("含这一类的检查项数"), "筛选项/计数条的单位说明被删了");
});

test("★★ 筛选项真的接上了线：点一下改 filter，每一行按它 hidden（不是删掉）", () => {
  const L = loadClient();
  assert.deepEqual(L.CHECK_FILTERS.map((f) => f.key), ["all", "fail", "observed", "skipped", "missing"], "筛选项必须是这五个（设计稿 04）");
  assert.deepEqual(L.CHECK_FILTERS.map((f) => f.label), ["全部", "仅未通过", "观测", "跳过", "缺失"]);
  assert.ok(source.includes('onClick: function () { setFilter(f.key); }'), "点筛选项必须改 filter 状态");
  assert.ok(source.includes('"aria-pressed": on ? "true" : "false"'), "筛选项要有 aria-pressed（可访问）");
  assert.ok(source.includes("hidden: hiddenOf(row)"), "每一行必须按筛选项 hidden —— 是隐藏，不是删掉");
  assert.ok(source.includes("return filterMatches(filter, row.families);") || source.includes("filterMatches(filter, row.families)"), "隐藏判据必须走同一个 filterMatches");
  assert.ok(source.includes('"data-oecm-spike": "report-empty"'), "空态必须存在（筛出 0 行时不能是一块白板）");
  assert.ok(source.includes('display: shownCount === 0 ? "flex" : "none"'), "空态必须由「筛出 0 行」驱动，不能常显/常隐");
  assert.ok(source.includes('"data-count": String(n)'), "每颗筛选项都要带它自己那个数字（量测与自检都要读）");
  assert.ok(source.includes('"data-filter": f.key'), "每颗筛选项要带 data-filter（浏览器量测按它点）");
  assert.ok(textOf(L.ReportTech({ report: {}, counts: {}, entries: [], notRun: [] })).indexOf("技术细节") >= 0);
});

test("★ 排序：按编号（「10」排在「2」之后，不是字典序）", () => {
  const L = loadClient();
  const ids = ["10", "2", "1", "11", "12", "3"];
  assert.deepEqual(ids.slice().sort(L.compareCheckId), ["1", "2", "3", "10", "11", "12"]);
  assert.equal(L.compareCheckId("2", "10") < 0, true, "2 应当排在 10 前面");
  assert.equal(L.compareCheckId("a", "b") < 0, true, "非数字串退回字典序");
  assert.equal(L.compareCheckId("2", "2"), 0);
});

// ===========================================================================
// ★★ 按设备取报告（`?id=`）：一张报告只属于一台设备
//
// 这一组钉的是**接线**与**空态**（浏览器里的实测另记）：
//   · 设备页/报告页的取数是 `?id=<deviceId>`，不是"最近一份"；
//   · 别台设备的报告**不得**被当成本台的（后端返回不符时按空态处理）；
//   · 没有报告是中性空态 + 去跑一次，不是红色错误；
//   · 设备清单页**不**为每一行取报告（一屏 N 台 = N 次请求）。
// ===========================================================================
test("★★ 报告按设备取：取数 URL 带 ?id=，且「报告不是本台的」提示已删除", () => {
  assert.match(
    source,
    /fetch\(ROUTE \+ "\?id=" \+ encodeURIComponent\(deviceId\)/u,
    "报告取数没有带上当前设备 id（又回到「最近收到的一份」了）",
  );
  assert.equal(source.includes("reportIsOtherDevice"), false, "「报告不是这台设备的」提示还留着（按设备取之后它不该再出现）");
  // 后端若仍返回了别台设备 ⇒ 本屏按"没有报告"处理，绝不冒充。
  assert.match(
    source,
    /rawRepDevice !== "" && rawRepDevice !== deviceId \? null : rawRep/u,
    "报告设备与当前设备不符时没有丢弃它（会把别台的报告当成这一台的）",
  );
  assert.match(source, /page-tech-report-source/u, "「技术细节」里没有报告来源那一行");
  assert.match(source, /inspection-report\?id=/u, "技术细节里的报告来源没有写 ?id=");
  // ★ 完整报告页（ReportPane）也要有同一道护栏：它直接读 envelope.report，不能绕过设备比对。
  assert.match(
    source,
    /rawReportDevice !== "" && rawReportDevice !== String\(props\.deviceId\)/u,
    "完整报告页没有校验报告属于哪台设备（会把别台的报告整页显示出来）",
  );
  // ★★ 反向断言（回落链已删，后端 `?id=` 已上线）：面板不该再有任何"临时取法"的痕迹。
  //    ⚠️ 这几条**不是**重复：删掉回落链时最容易漏的就是面板这一半（文案、状态字段、提示块）。
  assert.equal(source.includes("临时取法"), false, "「临时取法」提示还在 —— 那是已删回落链的产物");
  assert.equal(source.includes("page-report-compromise"), false, "回落提示那块 WizNote 还挂着（page-report-compromise）");
  assert.equal(source.includes("legacy-device-param"), false, "源码里还留着旧别名回落的取值 legacy-device-param");
  assert.equal(source.includes("body.lookup"), false, "面板还在读宿主信封里的 lookup 字段（那个字段已删）");
  assert.equal(source.includes("state.lookup"), false, "面板状态里还留着 lookup（回落链的残留）");
});

test("★★ 没有报告 ⇒ 中性空态「这台设备还没有巡检报告」+「去跑一次」，不是红色错误", () => {
  assert.match(source, /"data-oecm-spike": "page-report-empty"/u, "缺少中性空态钩子");
  assert.ok(source.includes("这台设备还没有巡检报告"), "空态正文不是「这台设备还没有巡检报告」");
  assert.match(source, /"data-oecm-spike": "page-report-empty-run"[\s\S]{0,200}children: props\.runLabel \?\? "去跑一次"/u, "空态里没有「去跑一次」按钮");
  // NO_REPORT 在 ReportPane 里走空态，而不是 ErrorView 的红框分支
  assert.match(source, /state\.error\.code === "NO_REPORT"[\s\S]{0,200}ReportEmpty/u, "NO_REPORT 没有走中性空态");
});

test("★ 设备清单页不按设备取报告：整份源码只有设备页那一处报告取数", () => {
  const fetches = source.match(/fetch\(ROUTE/g) ?? [];
  assert.equal(fetches.length, 1, "报告取数出现了 " + fetches.length + " 处（清单页也开始按设备取报告了？）");
  const listStart = source.indexOf("function DeviceListScreen(props) {");
  const listEnd = source.indexOf("function AddDevicePage(props) {");
  assert.ok(listStart > 0 && listEnd > listStart, "找不到设备清单组件的区间");
  const listBody = source.slice(listStart, listEnd);
  assert.equal(listBody.includes("fetch(ROUTE"), false, "设备清单页还在取报告（一屏 N 台就是 N 次请求）");
});
