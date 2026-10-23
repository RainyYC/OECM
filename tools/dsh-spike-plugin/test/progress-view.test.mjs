/*
 * OECM — P6 面板：巡检进度的**四种状态**（t83）
 *
 * ============================================================================
 * 【要保住的四条性质（结构上，不是"记得写"）】
 *   ① **404 `no_progress` ＝ 当前没在跑**（`kind:"none"`、`percent:null`）——
 *      **不是「进度 0%」**：一个停在 0% 的假进度条**比没有进度条更糟**；
 *   ② **失败不画条**：`FAILED`/`CANCELLED` ⇒ `percent:null`（不会出现"卡在 99%"），
 *      失败显示 `failedStep` + `message`；
 *   ③ **未知状态不画条也不编名字**：`state` 原样转述；
 *   ④ **轮询只在"在跑"时开**：`shouldPoll` 只对 `RUNNING`/`PENDING` 为真。
 * ⚠️ 抽取的是**真正随包发出去的那份实现**（按 @oecm-progress:begin/end 从 src/client.js 抽出来 eval）；
 *    抽不到就**大声失败**。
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

function loadGuard() {
  const begin = "/** @oecm-progress:begin */";
  const end = "/** @oecm-progress:end */";
  const i = source.indexOf(begin);
  const j = source.indexOf(end);
  assert.ok(i >= 0 && j > i, "源码里找不到 @oecm-progress 标记块（标记被删/被改名？）");
  const block = source.slice(i + begin.length, j);
  // ★ t16：`progressView` 现在会把后端 `sentry` 字段归一成一行展示判据（`sentryPhaseView`）——
  //    那是**另一个同层纯块**（@oecm-sentry-phase），所以这里把两块一起装进同一个作用域
  //    （不改断言；缺了它 progressView 会 ReferenceError，测试会**大声失败**而不是悄悄跳过）。
  const sb = "/** @oecm-sentry-phase:begin */";
  const se = "/** @oecm-sentry-phase:end */";
  const si = source.indexOf(sb);
  const sj = source.indexOf(se);
  assert.ok(si >= 0 && sj > si, "源码里找不到 @oecm-sentry-phase 标记块（progressView 的依赖）");
  const sentryBlock = source.slice(si + sb.length, sj);
  const textOfSrc =
    'function textOf(value){if(value===null||value===undefined)return "";if(typeof value==="string")return value;' +
    'if(typeof value==="number"||typeof value==="boolean")return String(value);try{return JSON.stringify(value)}catch(e){return ""}}';
  return new Function(textOfSrc + sentryBlock + block + "\nreturn { progressPercent, progressView, shouldPoll, PROGRESS_TERMINAL };")();
}

/** 造一个 `callJson` 的返回（success 或 404）。 */
const ok = (p) => ({ ok: true, status: 200, body: { ok: true, response: p } });
const notFound = (code, message) => ({ ok: false, status: 404, body: { ok: false, response: { error: code, message: message } } });

test("★★ 404 no_progress ⇒ 「没在跑」（kind=none、percent=null）——**不是 0%**", () => {
  const g = loadGuard();
  const v = g.progressView(notFound("no_progress", "这台设备没有在跑的巡检，也没有可说的历史（⚠️ 这不是「进度 0%」）"));
  assert.equal(v.kind, "none");
  assert.equal(v.percent, null, "★ 没在跑时 percent 必须是 null（组件据此**不画条**）");
  // 反向：如果是 0% 的 RUNNING，那是**真的在跑**（percent 是 0，但 kind 是 running）
  const running0 = g.progressView(ok({ device: "M1", state: "RUNNING", doneSteps: 0, totalSteps: 11 }));
  assert.equal(running0.kind, "running");
  assert.equal(running0.percent, 0);
  assert.notEqual(v.kind, running0.kind, "★ 404 与 0% 必须是两种不同的东西");
});

test("★★ 失败/取消 ⇒ 不画条（percent=null）且带 failedStep 与 message（不会卡在 99%）", () => {
  const g = loadGuard();
  // 故意给一个"看起来像卡在 99%"的 done/total：10/11
  const v = g.progressView(ok({
    device: "MOCK1", state: "FAILED", doneSteps: 10, totalSteps: 11,
    currentStep: null, failedStep: "acls", message: "设备在取 ACL 时超时",
  }));
  assert.equal(v.kind, "failed");
  assert.equal(v.percent, null, "★ 失败时 percent 必须是 null ⇒ 界面**不画条**（不给卡在 99%）");
  assert.equal(v.state, "FAILED", "state 照抄后端，不另造词");
  assert.equal(v.failedStep, "acls");
  assert.equal(v.message, "设备在取 ACL 时超时");
  // CANCELLED 同样不画条
  assert.equal(g.progressView(ok({ state: "CANCELLED", doneSteps: 3, totalSteps: 11 })).percent, null);
});

test("★ 在跑/成功才画条：percent 与 doneSteps/totalSteps 一致", () => {
  const g = loadGuard();
  assert.equal(g.progressView(ok({ state: "RUNNING", doneSteps: 3, totalSteps: 11 })).percent, 27);
  assert.equal(g.progressView(ok({ state: "PENDING", doneSteps: 0, totalSteps: 11 })).percent, 0);
  const done = g.progressView(ok({ state: "SUCCESS", doneSteps: 11, totalSteps: 11, finishedAt: "2026-10-13T09:00:00Z" }));
  assert.equal(done.kind, "success");
  assert.equal(done.percent, 100);
  assert.equal(done.finishedAt, "2026-10-13T09:00:00Z");
});

test("★ 未知状态：原样转述、不画条、不编名字", () => {
  const g = loadGuard();
  const v = g.progressView(ok({ state: "SOMETHING_NEW", doneSteps: 2, totalSteps: 11 }));
  assert.equal(v.kind, "other");
  assert.equal(v.state, "SOMETHING_NEW");
  assert.equal(v.percent, null);
});

test("★ totalSteps=0 / 缺字段 ⇒ percent=null（不许算出 NaN/Infinity —— t71 的网盯着这个）", () => {
  const g = loadGuard();
  for (const p of [
    { state: "RUNNING", doneSteps: 3, totalSteps: 0 },
    { state: "RUNNING", doneSteps: 3 },
    { state: "RUNNING", doneSteps: "x", totalSteps: "y" },
    { state: "RUNNING", doneSteps: -1, totalSteps: 11 },
  ]) {
    const v = g.progressView(ok(p));
    assert.equal(v.percent, null, "这种输入不该画出条：" + JSON.stringify(p));
    assert.notEqual(String(v.percent), "NaN");
  }
  assert.equal(g.progressPercent(3, 0), null);
  assert.equal(g.progressPercent(NaN, 11), null);
  // 越界也夹住（后端给 12/11 时不画出格）
  assert.equal(g.progressPercent(12, 11), 100);
});

test("★ 轮询闸门：只有 RUNNING/PENDING 才开；终态一律关（跑完就停）", () => {
  const g = loadGuard();
  assert.equal(g.shouldPoll("RUNNING"), true);
  assert.equal(g.shouldPoll("PENDING"), true);
  for (const s of ["SUCCESS", "FAILED", "CANCELLED", "SOMETHING_NEW", ""]) {
    assert.equal(g.shouldPoll(s), false, "这个状态不该开轮询：" + s);
  }
  // 终态清单与 shouldPoll 的自洽性
  for (const s of g.PROGRESS_TERMINAL) assert.equal(g.shouldPoll(s), false);
});

test("★ 403（缺能力）与宿主层错误都不被当成没在跑", () => {
  const g = loadGuard();
  const forbidden = g.progressView({ ok: false, status: 403, body: { ok: false, response: { error: "missing_capability", message: "该令牌没有 inspection.read 能力（读进度是读面）", required: "inspection.read" } } });
  assert.equal(forbidden.kind, "error");
  assert.equal(forbidden.code, "missing_capability");
  assert.equal(forbidden.required, "inspection.read");
  assert.equal(forbidden.percent, null);
  const hostErr = g.progressView({ ok: false, status: 0, body: { ok: false, error: { code: "TOKEN_UNREADABLE", message: "读不到令牌文件" } } });
  assert.equal(hostErr.kind, "error");
  assert.equal(hostErr.code, "TOKEN_UNREADABLE");
});

test("★ 措辞纪律：界面文案写「每 1 秒刷新」，**不许**出现「实时」", () => {
  // 静态：源码的**渲染字符串**里不许出现「实时」
  const literals = source.match(/"[^"]*"/g) ?? [];
  const bad = literals.filter((l) => l.includes("实时") && !l.includes("/") && !l.includes("*"));
  assert.deepEqual(bad, [], "文案里出现了「实时」——轮询 1 秒最坏晚 1 秒，写实时就是不诚实：" + JSON.stringify(bad));
  assert.ok(source.includes("每 1 秒刷新"), "应当在正在跑那一段写出「每 1 秒刷新」");
});
