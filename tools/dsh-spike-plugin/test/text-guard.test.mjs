/*
 * OECM — P6 面板：**「静默写错」网**的自证（t71）
 *
 * ============================================================================
 * 【这张网要防的是什么（t71 的真实故障）】
 *
 * 待批行里把 `formatLocal(...)`（当时返回 `{ text, raw }` 结构体）**直接拼进了字符串**
 * ⇒ 用户看到的是：
 *     `… 申请于 [object Object] · 到期 [object Object]`
 * 而 JS **不报错**、console **干干净净**、测试**全绿** —— 这就是"静默写错"这一族。
 * 同族的还有：忘了 await ⇒ `[object Promise]`；字段取错 ⇒ `undefined`；算错/解析失败 ⇒ `NaN`。
 *
 * 【两层网，各自负责什么】
 *   ① **运行期网**（在 `src/client.js`，每次渲染后扫 panel-root 的可见文本）：
 *      覆盖**任何位置、任何分支、将来新增的代码**；命中就出横幅 + console.error（大声）。
 *      ⚠️ 它只在浏览器里跑 ⇒ 本文件的第 ① 组用**同一份实现**（从源码里按标记抽取）
 *         来证明它认得出这四个记号、且认得出现场那行原文。
 *   ② **静态绊线**（本文件第 ② 组）：钉住**根因**不再回来 ——
 *      `formatLocal` 必须**返回字符串**（它一旦退回结构体，那个 `[object Object]` 就有了土壤）。
 *
 * ⚠️ 抽取而不是复制：这两组断言必须打的是**真正随包发出去的那份实现**。
 *    抽取失败会**大声报错**（不是静默跳过）。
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

/** 从源码里按标记抽一段出来（抽不到 ⇒ 大声失败，绝不静默跳过）。 */
function extract(marker) {
  const begin = `/** @oecm-${marker}:begin */`;
  const end = `/** @oecm-${marker}:end */`;
  const i = source.indexOf(begin);
  const j = source.indexOf(end);
  assert.ok(i >= 0 && j > i, `源码里找不到 ${marker} 的标记块（标记被删/被改名？）`);
  return source.slice(i + begin.length, j);
}

/** 把抽出来的块**当作实现**跑起来（与浏览器里执行的是同一段源码）。 */
function loadGuard() {
  const block = extract("text-guard");
  const factory = new Function(
    block +
      "\nreturn { SILENT_WRONG_TOKENS, SILENT_WRONG_EXEMPT, SILENT_WRONG_EXEMPT_PINNED_SIZE, maskToken, findSilentWrongText, checkExemptions };",
  );
  return factory();
}

// ===========================================================================
// ① 运行期网的本体：认得出现场那行原文，也放得过修好之后的文本
// ===========================================================================

test("四个记号各自都能被抓到（[object Object] / [object Promise] / undefined / NaN）", () => {
  const g = loadGuard();
  assert.deepEqual(g.SILENT_WRONG_TOKENS, ["[object Object]", "[object Promise]", "undefined", "NaN"]);
  for (const token of g.SILENT_WRONG_TOKENS) {
    const hits = g.findSilentWrongText("前置文本 " + token + " 后置文本");
    assert.equal(hits.length, 1, `${token} 必须被抓到：${JSON.stringify(hits)}`);
    assert.equal(hits[0].token, token);
    assert.ok(hits[0].sample.includes(token), "命中项要带上下文片段（排障用）");
  }
});

test("★ 把 Lead 实测的**那一行原文**喂进去 ⇒ 必须红（这就是它有牙的直接证据）", () => {
  const g = loadGuard();
  // 逐字来自 t69 的浏览器实测（场景 A，2 条申请）
  const fieldText =
    "MOCK1PENDING申请人 operator（来源 human） · 申请于 [object Object] · 到期 [object Object]" +
    "理由：演示待批摘要（批准时原样回传这一串，防盲签）：sha256:MOCK1批准拒绝";
  const hits = g.findSilentWrongText(fieldText);
  assert.equal(hits.length, 1, "同一记号的多次出现只报一次（去重）");
  assert.equal(hits[0].token, "[object Object]");
});

test("修好之后的文本 ⇒ 一处都不报（网不能把正常渲染也拦下）", () => {
  const g = loadGuard();
  const fixed =
    "MOCK1PENDING申请人 operator（来源 human） · 申请于 2026-10-13 09:51:56 · 到期 2026-10-13 09:56:56" +
    "理由：演示待批摘要（批准时原样回传这一串，防盲签）：sha256:MOCK1批准拒绝" +
    "本令牌能力（后端判定）：inspection.read · inspection.request（来源 human · operator）";
  assert.deepEqual(g.findSilentWrongText(fixed), []);
});

test("空 / null / undefined 文本不报（`String(undefined)` 本身不算命中）", () => {
  const g = loadGuard();
  assert.deepEqual(g.findSilentWrongText(null), []);
  assert.deepEqual(g.findSilentWrongText(undefined), []);
  assert.deepEqual(g.findSilentWrongText(""), []);
});

test("豁免表：登记之后那一个记号放行，其余照抓（形态照 t61 的白名单）", () => {
  const g = loadGuard();
  const exempt = [{ token: "undefined", where: "某处帮助文案", why: "帮助文案里必须原样出现这个词，已逐条登记" }];
  const hits = g.findSilentWrongText("undefined 与 [object Object] 都在", exempt);
  assert.deepEqual(hits.map((h) => h.token), ["[object Object]"], "只有被豁免的那个放行");
});

test("豁免表自身要有牙：条目数钉死 + 每条要写「哪段文案」与够长的理由", () => {
  const g = loadGuard();
  assert.equal(g.SILENT_WRONG_EXEMPT_PINNED_SIZE, 0, "当前面板没有需要豁免的文案 ⇒ 钉死为 0");
  assert.equal(g.SILENT_WRONG_EXEMPT.length, g.SILENT_WRONG_EXEMPT_PINNED_SIZE, "实际条目数必须等于钉死值");
  assert.deepEqual(g.checkExemptions(g.SILENT_WRONG_EXEMPT), [], "现有豁免表必须自洽");
  // 多一条 / 少一条 / 理由太短 / 记号不在清单里 ⇒ 都要报出来
  assert.notDeepEqual(g.checkExemptions([{ token: "NaN", where: "x", why: "理由足够长足够长足够长足够长" }]), []);
  assert.notDeepEqual(g.checkExemptions([{ token: "Foo", where: "x", why: "理由足够长足够长足够长足够长" }]), []);
  assert.notDeepEqual(g.checkExemptions([{ token: "NaN", where: "", why: "理由足够长足够长足够长足够长" }]), []);
  assert.notDeepEqual(g.checkExemptions([{ token: "NaN", where: "x", why: "太短" }]), []);
});

test("★ 横幅里的记号必须**打码**（否则横幅自己把记号写进 DOM ⇒ 下一次扫描自我触发）", () => {
  const g = loadGuard();
  for (const token of g.SILENT_WRONG_TOKENS) {
    const masked = g.maskToken(token);
    assert.notEqual(masked, token);
    assert.deepEqual(g.findSilentWrongText(masked), [], `打码后的 ${masked} 不该再命中`);
  }
  // 人看着仍是 `[object Object]`（诊断信息不丢），但字面量已被零宽空格打断
  assert.equal(g.maskToken("[object Object]").replace(/\u200B/g, ""), "[object Object]");
  assert.notEqual(g.maskToken("[object Object]"), "[object Object]");
});

// ===========================================================================
// ② 静态绊线：根因不许回来（`formatLocal` 必须返回字符串）
//
// ⚠️ 这一条是**能被变异打红**的那一条：
//    把 `formatLocal` 改回 `return { text: …, raw }` ⇒ 本用例立刻红。
//    （运行期网在 CI 里没有 DOM 可扫，所以根因必须另有一条静态绊线守着。）
// ===========================================================================

test("★ 静态绊线：`formatLocal` 必须**返回字符串**（它是 t71 那个 [object Object] 的根因）", () => {
  const i = source.indexOf("function formatLocal(iso)");
  assert.ok(i >= 0, "找不到 formatLocal（被改名/删掉了？）");
  const body = source.slice(i, source.indexOf("\n}", i) + 2);
  assert.ok(
    !/return\s*\{/.test(body),
    "formatLocal 又返回结构体了 —— 结构体一旦被拼进字符串就是 [object Object]（t71 的根因）。" +
      "要原始值请用 formatLocalRaw（返回字符串）。\n实际实现：\n" + body,
  );
  assert.ok(/return\s+/.test(body), "formatLocal 总得有 return");
  // 原始值的那个口子必须是**独立函数**且也返回字符串
  const j = source.indexOf("function formatLocalRaw(");
  assert.ok(j >= 0, "找不到 formatLocalRaw —— title 要用的原始值没有出口了");
  const rawBody = source.slice(j, source.indexOf("\n}", j) + 2);
  assert.match(rawBody, /return\s+String\(/, "formatLocalRaw 必须返回字符串（它就是给 title 的）");
});

test("★ 待批行的时间必须用 formatLocal（给人看的本地时间），不是 formatLocalRaw（那是 title 的原始 UTC）", () => {
  const i = source.indexOf('"申请人 " + String(r.requestedBy)');
  assert.ok(i >= 0, "找不到待批行（被改写/挪走了？）");
  const line = source.slice(source.lastIndexOf("\n", i) + 1, source.indexOf("\n", i));
  assert.ok(line.includes("formatLocal("), "待批行应当用 formatLocal(...) 渲染时间：\n" + line);
  assert.ok(
    !line.includes("formatLocalRaw("),
    "待批行用了 formatLocalRaw —— 那是给 title 的**原始 UTC**（纳秒那串），正文里要给人看的本地时间：\n" + line,
  );
});
