/*
 * OECM — P6 面板：**「启动哨兵」区块已被删除**（t14 的反向网）
 *
 * ============================================================================
 * 【为什么"删了"也需要一张网】
 *
 *   产品决定把面板上的「启动哨兵」整块删掉：哨兵已是**巡检的前置动作**
 *   （`oecm.sentry.startOnInspection=true`，巡检一触发就自动跑），面板再放一个手动按钮
 *   既多余、又误导成"哨兵要单独点"。后端 `POST /api/devices/sentry/start` **保留**
 *   （API 级能力，有审计、有测试）—— 只是**面板不再暴露入口**。
 *
 *   ⚠️ 没有这张网时，"这段 UI 被删了"与"它从来没存在过／被谁悄悄加回来"在测试上是一样的
 *      —— 删掉一个功能是**可回退的**，而回归往往就发生在"有人觉得那按钮挺方便"的时候。
 *      ⇒ 这条网钉的是**不存在**：源码里不许再有哨兵入口、宿主半边不许再有那条代理、
 *      路由清单里不许再有 `DEVICE_SENTRY_START`。
 *
 *   ⚠️ 它同时钉住"**没有留下半截**"：`#9` 的结论照旧随巡检报告显示，
 *      所以那个只服务于旧区块的 `onSettled → setNonce` 联动也必须一起消失
 *      （否则就是一个**永不触发**的回调，比不接更糟：读代码的人会以为它还在工作）。
 * ============================================================================
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const CLIENT_SRC = join(here, "..", "src", "client.js");
const CLIENT_BUNDLE = join(here, "..", "lib", "client.js");
const HOST_HALF = join(here, "..", "lib", "index.js");

const clientSource = readFileSync(CLIENT_SRC, "utf8");
const clientBundle = readFileSync(CLIENT_BUNDLE, "utf8");
const hostHalf = readFileSync(HOST_HALF, "utf8");

test("★★★ 面板正文**不得**出现「启动哨兵」：源码里连这个字符串都不许有", () => {
  assert.equal(clientSource.includes("启动哨兵"), false, "面板源码里还有「启动哨兵」字样 —— 区块没删干净（或又被加回来了）");
  assert.equal(clientBundle.includes("启动哨兵"), false, "发出去的产物里还有「启动哨兵」—— 忘了重建 lib/client.js？");
});

test("★★★ 面板侧**不得**再有哨兵路由串 / 组件 / 纯函数（整块删除，不是注释掉）", () => {
  for (const token of [
    "oecm/devices/sentry/start", // 同源路由（浏览器那一半唯一能打的路径）
    "sentry/start",
    "SENTRY_START",
    "SentryStartBlock",
    "SentryOutcome",
    "sentryView",
    "sentryOutcome",
    "sentryStartBody",
    "sentryVisible",
    "sentryTone",
    // ★ 只钉**已删除那个区块的标记**（`@oecm-sentry:begin`）。t16 新增的 `@oecm-sentry-phase`
    //   是"本轮哨兵跑没跑"的状态行（不是入口、不是按钮）⇒ 不在本网的删除清单里。
    "@oecm-sentry:",
  ]) {
    assert.equal(clientSource.includes(token), false, "面板源码里还留着 " + token);
  }
});

test("★★★ 宿主半边**不得**再有那条只 POST 的代理（ROUTES/UPSTREAM/预算常量/注册全都删掉）", () => {
  assert.equal(hostHalf.includes("sentry"), false, "宿主半边还留着 sentry 字样：" + hostHalf.split("\n").filter((l) => l.includes("sentry")).slice(0, 3).join(" | "));
  for (const token of ["SENTRY_START", "DEVICE_SENTRY_START", "SENTRY_START_TIMEOUT_MS"]) {
    assert.equal(hostHalf.includes(token), false, "宿主半边还留着 " + token);
  }
});

test("★★ 不留半截：巡检页签只放报告；旧的 `onSettled → setNonce` 联动也一起消失", () => {
  // 巡检页签的 children 现在**只有** reportPane（哨兵区块的挂载点连同 onSettled/onRun 一起删了）
  const start = clientSource.indexOf('const inspectionTab = mode !== "device" || tab !== "inspection"');
  assert.ok(start >= 0, "找不到「巡检」页签的构造点");
  const end = clientSource.indexOf("});", clientSource.indexOf("children:", start));
  assert.ok(end > start, "找不到「巡检」页签构造的结尾");
  const tab = clientSource.slice(start, end);
  assert.match(tab, /children:\s*\[\s*reportPane,?\s*\]/u, "「巡检」页签里除了报告还有别的东西（哨兵区块没删干净？）：" + tab);
  assert.equal(tab.includes("onSettled"), false, "「巡检」页签里还留着给哨兵用的 onSettled");
  assert.equal(tab.includes("onRun"), false, "「巡检」页签里还留着给哨兵用的 onRun");
});

test("★ 这条网的牙：把一段文本伪造成「又出现了」，同一判据必须抓到", () => {
  // 不是重复上一条：证明上面那个 `includes("启动哨兵")` 判据真的会长牙（构造一份坏源码跑同一判据）。
  const broken = clientSource + '\nconst bogus = jsx("h2", { children: "启动哨兵" });\n';
  assert.equal(broken.includes("启动哨兵"), true, "自证失败：造出来的坏源码居然没命中判据");
});
