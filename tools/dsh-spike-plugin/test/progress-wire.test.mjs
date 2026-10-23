/*
 * OECM — P6 面板：进度区的**接线**（t87）
 *
 * ============================================================================
 * 【要钉住的故障】点「重新巡检」之后进度区不动
 *
 * 实测（Lead，浏览器）：点击**生效**（后端 job-7、1.9 秒跑完；面板 `action-note` 也显示"已受理"），
 * 但进度区仍停在**上一次**的 `state=SUCCESS · 完成于 22:36:26`，且 `data-progress-ticks` = null
 * ⇒ **根本没轮询**。
 *
 * 根因：进度重取挂在**报告**的 `nonce` 上（`React.useEffect(reload, [reload, props.nonce])`），
 * 而「重新巡检」只 bump 报告相关的东西 ⇒ 进度那次 effect 不重跑 ⇒ 视图停在旧 `SUCCESS`
 * ⇒ `shouldPoll` 为假 ⇒ `setInterval` 从不启动。
 * ★ 坏的路只有"**在本页触发**"这一条 —— 而它恰恰是用户要的那件事。
 *
 * 【本文件的判据】选 (a) + (b) 的组合（任务允许二选一，我两个都取，因为它们的成本都很低）：
 *   (a) **接线表**：`progressEventForTrigger` / `progressRefetchFor` —— 触发**成功**才重取、
 *       失败不重取、★「刷新(只读)」**不动**进度（③ 的结论也在这张表里）；
 *   (b) **闸门输入**：`progressShouldPoll` 必须对**重取后**的视图（`RUNNING`）为真、
 *       对旧的终态视图为假；且触发后的**有界宽限**满 `PROGRESS_GRACE_TICKS` 次就关。
 * ⚠️ 抽取的是**真正随包发出去的那份实现**（`@oecm-progress` 标记块）。
 * ⚠️ **故意不是**"跑一次真巡检看它动不动"——那是端到端，做不到确定性。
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
  return new Function(
    textOfSrc + sentryBlock + block +
      "\nreturn { progressView, progressEventForTrigger, progressRefetchFor, progressShouldPoll, shouldPoll, PROGRESS_GRACE_TICKS };",
  )();
}

const ok = (p) => ({ ok: true, status: 202, body: { ok: true, response: p } });
const notFound = () => ({ ok: false, status: 404, body: { ok: false, response: { error: "no_progress", message: "…" } } });

test("★★ (a) 接线表：触发**成功**才让进度重取；失败不重取；★「刷新(只读)」不动进度", () => {
  const g = loadGuard();
  // 触发成功 ⇒ 重取（这就是 t87 修的那条）
  assert.equal(g.progressEventForTrigger(true), "trigger-ok");
  assert.equal(g.progressRefetchFor("trigger-ok"), true, "★ 触发成功必须让进度重取");
  // 触发失败 ⇒ 不重取、不开轮询（不能让"没打设备"看起来像在跑）
  assert.equal(g.progressEventForTrigger(false), "trigger-failed");
  assert.equal(g.progressRefetchFor("trigger-failed"), false, "触发失败不该重取");
  // ★ ③ 的结论：刷新(只读) 只改报告 ⇒ **不**碰进度（在跑的时候也不会掐断轮询）
  assert.equal(g.progressRefetchFor("report-refresh"), false, "「刷新(只读)」不该动进度");
  // 原有的两个来源仍在
  assert.equal(g.progressRefetchFor("mount"), true);
  assert.equal(g.progressRefetchFor("device"), true);
});

test("★★ (b) 闸门输入：重取后的视图（RUNNING）⇒ 轮询开；旧终态视图 ⇒ 不开", () => {
  const g = loadGuard();
  // 修好后的样子：触发成功 ⇒ 立刻重取 ⇒ 拿到 RUNNING
  const afterTrigger = g.progressView(ok({ device: "MOCK3", state: "RUNNING", doneSteps: 0, totalSteps: 4, currentStep: "system" }));
  assert.equal(g.progressShouldPoll(afterTrigger, false), true, "★ 重取拿到 RUNNING ⇒ 必须开轮询");
  // 修好前的样子：视图停在旧的 SUCCESS（没有重取）⇒ 闸门为假 ⇒ 定时器从不启动（这就是那个 bug）
  const stale = g.progressView(ok({ device: "MOCK3", state: "SUCCESS", doneSteps: 4, totalSteps: 4, finishedAt: "2026-08-13T14:36:26Z" }));
  assert.equal(g.progressShouldPoll(stale, false), false, "旧终态视图不该开轮询（与 before 的行为一致）");
  // 终态一律不开（跑完就停）
  for (const s of ["SUCCESS", "FAILED", "CANCELLED"]) {
    assert.equal(g.progressShouldPoll(g.progressView(ok({ state: s, doneSteps: 1, totalSteps: 4 })), false), false, s + " 不该开轮询");
  }
  // 404（没在跑）也不开
  assert.equal(g.progressShouldPoll(g.progressView(notFound()), false), false);
});

test("★ 触发后的**有界**宽限：开着的时候轮询，宽限是有数的（不会永远转）", () => {
  const g = loadGuard();
  // 竞态：202 回来了，但这一读还看到旧的终态 ⇒ 宽限让它继续问
  const stale = g.progressView(ok({ state: "SUCCESS", doneSteps: 4, totalSteps: 4 }));
  assert.equal(g.progressShouldPoll(stale, true), true, "宽限期内即使读到旧终态也要继续问");
  // ★ 但宽限是**有界**的常数（组件里满这些次就关）
  assert.equal(typeof g.PROGRESS_GRACE_TICKS, "number");
  assert.ok(g.PROGRESS_GRACE_TICKS > 0 && g.PROGRESS_GRACE_TICKS <= 30, "宽限次数要小而有界：" + g.PROGRESS_GRACE_TICKS);
  // 没有宽限、且不在跑 ⇒ 不开（与 t83 的行为一致）
  assert.equal(g.progressShouldPoll(stale, false), false);
});

test("★ t83 的 `shouldPoll` 语义**没被动过**（只对 RUNNING/PENDING 为真）", () => {
  const g = loadGuard();
  assert.equal(g.shouldPoll("RUNNING"), true);
  assert.equal(g.shouldPoll("PENDING"), true);
  for (const s of ["SUCCESS", "FAILED", "CANCELLED", "", "SOMETHING_NEW"]) assert.equal(g.shouldPoll(s), false, s);
});

// ===========================================================================
// 静态接线：**这条 bug 的形态是"少了一次调用"** —— 所以必须有一条盯**调用**的断言
// ===========================================================================

test("★★ 静态接线：`doTrigger` 里必须**真的有**让进度重取的那一步（删掉它 ⇒ 本用例红）", () => {
  const i = source.indexOf("const doTrigger = React.useCallback(function () {");
  assert.ok(i >= 0, "找不到 doTrigger");
  const body = source.slice(i, source.indexOf("}, []);", i));
  assert.ok(
    body.includes("setProgressToken("),
    "★ doTrigger 里没有让进度重取的那一步 —— 这正是 t87 的 bug（点触发后进度区不动）。\n实际：\n" + body,
  );
  assert.ok(
    /progressRefetchFor\(progressEventForTrigger\(r\.ok\)\)/.test(body),
    "重取必须由**接线表**决定（触发成功才重取），而不是无条件：\n" + body,
  );
  // ⚠️ 反面对照：进度重取**不许**挂在报告的 nonce 上
  assert.equal(
    /setProgressToken\([^)]*\)[\s\S]{0,80}setNonce\(/.test(body),
    false,
    "进度重取被写进了报告 nonce 那条路（t87 的成因）",
  );
});

test("★ 静态接线：ProgressBlock 把 `refetchToken` 接进了取数 effect（否则 bump 也白搭）", () => {
  const i = source.indexOf("function ProgressBlock(props) {");
  assert.ok(i >= 0, "找不到 ProgressBlock");
  const body = source.slice(i, i + 4000);
  assert.ok(
    /React\.useEffect\(function \(\) \{ load\(\); \}, \[load, props\.refetchToken\]\);/.test(body),
    "ProgressBlock 的取数 effect 没把 props.refetchToken 放进依赖 ⇒ bump 不会触发重取：\n" +
      body.split("\n").filter((l) => l.includes("useEffect")).join("\n"),
  );
  // 报告屏必须把 token 传下去
  assert.ok(
    source.includes("refetchToken: progressToken"),
    "报告屏没有把 progressToken 传给 ProgressBlock",
  );
});

test("★ ④ 措辞：标题不再说「快照」（它会让人以为不会动），且「每 1 秒刷新」保留", () => {
  assert.equal(source.includes("后端快照，纯读"), false, "那句「后端快照」应该已被更准的说法替换");
  assert.ok(source.includes("每次现读后端，不缓存"), "应当改成「每次现读后端，不缓存」");
  assert.ok(source.includes("每 1 秒刷新"), "t81 定死的「每 1 秒刷新」必须保留");
});

// ===========================================================================
// ★★ 2026-10-16：进度到终态 ⇒ 报告必须**自动**重取
//
// 真实的故障现场（用户实测）：点「重新巡检」，进度区写着
//     `state=SUCCESS · 已完成 4/4`
// 而下面报告区那句还是
//     「还没有巡检报告」
// —— 因为**报告是跑完才在 OECM 里生成的**，而面板只在挂载/刷新时取报告。
// 用户得**手动点一次「刷新(只读)」**才看得见刚跑出来的报告。中间那段时间界面**自相矛盾**。
//
// ⚠️ 这条网盯的是**调用**（"少了一次调用"就是这条 bug 的形态）：
//    ① ProgressBlock 必须在终态**通知外面**；
//    ② 那个出口必须被父组件接上，且接的动作是**重取报告**（bump nonce）。
//    只写其中一半都等于没修（正是这条 bug 反复出现的原因）。
// ===========================================================================

test("★★ 静态接线：进度到终态必须通知外面（删掉这个出口 ⇒ 报告永远要手动刷新）", () => {
  const i = source.indexOf("function ProgressBlock(props) {");
  assert.ok(i >= 0, "找不到 ProgressBlock");
  const body = source.slice(i, source.indexOf("\nfunction ", i + 10) >= 0 ? source.indexOf("\nfunction ", i + 10) : undefined);
  assert.ok(
    body.includes("props.onSettled"),
    "★ ProgressBlock 里没有 `props.onSettled` —— 报告区不会知道巡检已经跑完，\n" +
      "  界面会自相矛盾（进度 SUCCESS / 报告却说「还没有巡检报告」）。\n实际：\n" + body.slice(0, 400),
  );
  assert.ok(
    /settledRef/.test(body),
    "★ 终态通知必须**只发一次**（用 ref 记住）—— 否则「重取 ⇒ 重渲染 ⇒ 再通知」会自激。\n实际：\n" + body.slice(0, 400),
  );
});

test("★★ 静态接线：父组件把 onSettled 接成**重取报告**（bump nonce），而不是别的动作", () => {
  const i = source.indexOf("jsx(ProgressBlock, {");
  assert.ok(i >= 0, "找不到 ProgressBlock 的调用点");
  const call = source.slice(i, source.indexOf("}),", i));
  assert.ok(
    /onSettled:/.test(call),
    "★ 调用点没有传 `onSettled` —— 出口定义了但没人接，等于没修：\n" + call,
  );
  assert.ok(
    /setNonce\(/.test(call),
    "★ `onSettled` 必须接成**重取报告**（bump nonce）；接成别的动作（比如再 bump 进度）会自激：\n" + call,
  );
  // 反面对照：不许把它接到进度自己的 token 上（那会变成"进度触发进度"的环）
  assert.ok(
    !/setProgressToken\(/.test(call),
    "★ `onSettled` 不许接到进度自己的 token 上 —— 那是自激环：\n" + call,
  );
});
