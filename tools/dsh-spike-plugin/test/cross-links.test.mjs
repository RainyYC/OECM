/*
 * OECM — P6 面板「交叉」页签 + 宿主代理（t3）：**这一页当初被删是因为没有数据源**
 *
 * ============================================================================
 * 【这张网抓什么】（本页最容易做错的三件事，都是"看起来正常"的错）
 *
 *   ① **把"取不到"画成空表**：`502 cross_links_unavailable`（超时/取数失败）一旦被渲染成
 *      "这台设备没有交叉"，用户就会把有交叉的口当成空闲口 —— 那正是后端文件头写的那条
 *      "所有交叉口被当成空闲口的起点"。⇒ 判据：失败分支**没有** `links`/`count` 字段，
 *      渲染里也没有空态那句话（反向断言）。
 *   ② **把 null 画成 LINK_DOWN / 0**：后端模型里 `absent ≠ LINK_DOWN`（ONE_WAY 时返向恒为
 *      LINK_DOWN 是设计正常态）。⇒ 判据：`null` 一律渲染成「未返回」，且缺失条数来自
 *      后端 `missingPaths`（原文只进折叠）。
 *   ③ **空表（`count:0`）与失败混为一谈**：`count:0` 是设备**明确**回答"没有交叉"，
 *      是事实、不是错误 ⇒ 中性空态，不用红色、不给"重试"当唯一出口。
 *
 * 【还钉住什么】
 *   · 宿主代理只转发 `?id=`（不把任意查询串转给上游）；只接受 GET/HEAD；
 *   · 代理的等待预算**大于后端读数上限**（否则后端的 502 永远来不到浏览器，用户只看到
 *     代理超时 `API_UNREACHABLE`）—— 这条从**后端源**里读那个常量来比，后端调大就会红；
 *   · 「交叉」页签只在令牌有 `device.read` 时出现；**不轮询**（后端要求"打开页面读一次"）；
 *   · 正文里没有内部标识符（字段名/路由串/missingPaths 原文只进「技术细节」折叠），
 *     但它们**一个都没删**（折叠里能逐字对上原始 JSON）。
 *
 * ⚠️ 抽取的是**真正随包发出去的那份实现**（`@oecm-cross-links` 标记块 / 整份源码），
 *    抽不到就大声失败，绝不静默跳过。
 * ============================================================================
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { apply, CROSS_LINKS_TIMEOUT_MS, ROUTES, UPSTREAM } from "../lib/index.js";

const here = dirname(fileURLToPath(import.meta.url));
const SRC = join(here, "..", "src", "client.js");
const source = readFileSync(SRC, "utf8");
const root = join(here, "..", "..", "..");

// ===========================================================================
// ① 纯判据：一次取数结果 → 视图状态（直接跑随包那份实现）
// ===========================================================================

const PRIMITIVES = "@deepseek-ai/dsh-client-ui-primitives";

function jsx(type, props, key) {
  return { type: type, props: props ?? {}, key: key };
}

/** 把「交叉」页签那几个纯函数从源码里抽出来跑（与浏览器里执行的是同一段源码）。 */
function loadPure() {
  const begin = "/** @oecm-cross-links:begin */";
  const end = "/** @oecm-cross-links:end */";
  const i = source.indexOf(begin);
  const j = source.indexOf(end);
  assert.ok(i >= 0 && j > i, "源码里找不到 @oecm-cross-links 标记块（标记被删/被改名？）");
  const textOfSrc =
    "function textOf(value){if(value===null||value===undefined)return \"\";if(typeof value===\"string\")return value;" +
    "if(typeof value===\"number\"||typeof value===\"boolean\")return String(value);try{return JSON.stringify(value)}catch(e){return \"\"}}";
  const block = source.slice(i + begin.length, j);
  return new Function(
    textOfSrc + block + "\nreturn { CROSS_UNKNOWN, crossCell, crossAttenCell, crossLinksView };",
  )();
}

/**
 * 把整份源码装进**迷你 React**（只实现这些组件用到的东西），用渲染树断言文案与钩子。
 * ⚠️ 只给本页要用的导出；要用到的原语（Button）在这里是替身，形状不是本网关注点。
 */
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
      "\nreturn { CrossLinksView: CrossLinksView, CrossLinksTab: CrossLinksTab, crossLinksView: crossLinksView," +
      " crossCell: crossCell, crossAttenCell: crossAttenCell, CROSS_UNKNOWN: CROSS_UNKNOWN, deviceTabOf: deviceTabOf," +
      " ROUTES: ROUTES };",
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

/** 渲染树里的全部可见文本（只走 children，不走属性）。 */
function visibleText(node, out) {
  const acc = out ?? [];
  if (typeof node === "string") { acc.push(node); return acc; }
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const child of node) visibleText(child, acc); return acc; }
  if (node.props) visibleText(node.props.children, acc);
  return acc;
}
const textOfNode = (node) => visibleText(node).join("");

// —— 后端那份真实响应的形状（取自 127.0.0.1:3921 实测：设备 1）——
const REAL_LINK = {
  srcPort: "PORT-1-1-1",
  dstPort: "PORT-1-1-2",
  crossMode: "TWO_WAY",
  srcDstState: "LINK_UP",
  dstSrcState: "LINK_UP",
  srcDstAbsoluteAttenDbm: 6.0,
  srcDstRelativeAttenDbm: 6.0,
  dstSrcAbsoluteAttenDbm: 6.0,
  dstSrcRelativeAttenDbm: 6.0,
};
const okResult = (payload) => ({ ok: true, status: 200, body: { ok: true, upstreamStatus: 200, from: "http://x", response: payload } });
const oneLink = okResult({ device: "1", takenAt: "2026-10-21T09:35:46.013641940Z", count: 1, links: [REAL_LINK], missingPaths: [] });
const noLink = okResult({ device: "1", takenAt: "2026-10-21T09:35:46.013641940Z", count: 0, links: [], missingPaths: [] });
const upstreamError = (status, payload) => ({ ok: false, status: status, body: { ok: false, upstreamStatus: status, from: "http://x", response: payload } });

test("★★ 有交叉 ⇒ kind=links，count/takenAt/端口对/缺失路径全部照后端", () => {
  const L = loadPure();
  const v = L.crossLinksView(oneLink);
  assert.equal(v.kind, "links");
  assert.equal(v.count, 1);
  assert.equal(v.device, "1");
  assert.equal(v.takenAt, "2026-10-21T09:35:46.013641940Z");
  assert.equal(v.links.length, 1);
  assert.equal(v.links[0].srcPort, "PORT-1-1-1");
  assert.equal(v.links[0].dstPort, "PORT-1-1-2");
  assert.deepEqual(v.missingPaths, []);
  assert.equal(v.status, 200);
});

test("★★ `count:0` ⇒ kind=empty（设备明确回答「没有交叉」，**不是**错误）", () => {
  const L = loadPure();
  const v = L.crossLinksView(noLink);
  assert.equal(v.kind, "empty", "count:0 必须落 empty —— 它是事实，不是失败");
  assert.equal(v.count, 0);
  assert.deepEqual(v.links, []);
  assert.equal(v.takenAt, "2026-10-21T09:35:46.013641940Z");
});

test("★★★ 502「取不到」⇒ kind=error，且视图里**没有** links/count（不许退化成空表）", () => {
  const L = loadPure();
  const v = L.crossLinksView(upstreamError(502, {
    error: "cross_links_unavailable",
    message: "本次取不到该设备的交叉数据（cross.links 子树）——⚠️ 取不到不代表没有交叉。",
    device: "1", step: "cross.links", reason: "timeout", fixHint: "先查该设备的 <links/> 取值是否可用，再重跑。",
  }));
  assert.equal(v.kind, "error");
  assert.equal(v.status, 502);
  assert.equal(v.code, "cross_links_unavailable");
  assert.match(v.message, /取不到不代表没有交叉/, "后端那句「取不到不代表没有交叉」必须原样带到界面（它正是判据）");
  assert.equal(v.reason, "timeout");
  assert.equal(v.step, "cross.links");
  assert.match(v.fixHint, /links/, "后端给的 fixHint 要留着（那是唯一可执行的下一步）");
  // ★ 反向断言：失败视图**不许**带 links/count —— 否则渲染层可能把它画成空表
  assert.equal("links" in v, false, "失败视图不得给出 links（空数组会被读成「没有交叉」）");
  assert.equal("count" in v, false, "失败视图不得给出 count");
});

test("★★ 409 / 404 也都是 error（信任没确认 / 设备不在表 —— 都不是「没有交叉」）", () => {
  const L = loadPure();
  const trust = L.crossLinksView(upstreamError(409, {
    error: "trust_not_confirmed", message: "该设备的信任锚还没确认：先探测指纹并与设备控制台核对，再确认信任（PENDING_TRUST）。",
    device: "1", required: "trust.confirm",
  }));
  assert.equal(trust.kind, "error");
  assert.equal(trust.code, "trust_not_confirmed");
  assert.equal(trust.required, "trust.confirm");
  assert.equal("links" in trust, false);

  const missing = L.crossLinksView(upstreamError(404, { error: "no_device", message: "设备不在纳管名单里（不在设备表，或 id 打错）——两者刻意不区分，避免泄露设备存在性" }));
  assert.equal(missing.kind, "error");
  assert.equal(missing.status, 404);
  assert.equal(missing.code, "no_device");
  assert.match(missing.message, /不在纳管名单/);
  assert.equal("links" in missing, false);
});

test("★ 宿主半边的错误（连不上 OECM）也走 error，且 code/detail 保留", () => {
  const L = loadPure();
  const v = L.crossLinksView({
    ok: false, status: 502,
    body: { ok: false, error: { code: "API_UNREACHABLE", message: "连不上 OECM 的 HTTP 面（http://127.0.0.1:3921/api/devices/cross-links?id=1）", detail: "TypeError: fetch failed" } },
  });
  assert.equal(v.kind, "error");
  assert.equal(v.code, "API_UNREACHABLE");
  assert.match(v.message, /连不上 OECM/);
  assert.match(v.detail, /fetch failed/);
});

test("★★★ `null` 渲染成「未返回」，**绝不是** LINK_DOWN / 0（absent ≠ DOWN）", () => {
  const L = loadPure();
  assert.equal(L.crossCell(null), L.CROSS_UNKNOWN);
  assert.equal(L.crossCell(undefined), L.CROSS_UNKNOWN);
  assert.equal(L.crossCell(""), L.CROSS_UNKNOWN);
  assert.notEqual(L.crossCell(null), "LINK_DOWN", "★ 把 absent 画成 DOWN 会让 ONE_WAY 业务全量误报");
  // 后端真的给了 LINK_DOWN 时**照抄**（那也是数据，不是面板的判断）
  assert.equal(L.crossCell("LINK_DOWN"), "LINK_DOWN");
  // 衰减：缺哪个标哪个，数值原样、单位写明
  assert.equal(L.crossAttenCell(6, 6), "绝对 6 dBm · 相对 6 dBm");
  assert.equal(L.crossAttenCell(null, null), "绝对 " + L.CROSS_UNKNOWN + " · 相对 " + L.CROSS_UNKNOWN);
  assert.equal(L.crossAttenCell(6.0, null), "绝对 6 dBm · 相对 " + L.CROSS_UNKNOWN);
});

// ===========================================================================
// ② 渲染：正文只有数据 + 操作事实；内部标识符只在「技术细节」折叠里
// ===========================================================================

test("★★ 有交叉：正文有真实端口对与后端词汇，字段名只在折叠里（一个都没删）", () => {
  const L = loadView();
  const tree = L.CrossLinksView({ view: L.crossLinksView(oneLink), deviceId: "1", onReload: function () {} });
  const fold = findAll(tree, "cross-tech");
  assert.equal(fold.length, 1, "缺少「技术细节」折叠（内部标识符与原始 JSON 就没地方放了）");
  const foldText = textOfNode(fold[0]);
  const bodyText = textOfNode(tree).replace(foldText, "");

  // 数据：端口对 + 后端词汇 + 衰减 + 读数时刻（本地时间）
  assert.ok(bodyText.includes("PORT-1-1-1"), "正文没有源端口：" + bodyText);
  assert.ok(bodyText.includes("PORT-1-1-2"), "正文没有目的端口");
  assert.ok(bodyText.includes("TWO_WAY"), "交叉模式照抄后端词汇（面板不起中文别名）");
  assert.ok(bodyText.includes("LINK_UP"), "两个方向的状态照抄后端词汇");
  assert.ok(bodyText.includes("绝对 6 dBm"), "衰减没有显示：" + bodyText);
  assert.match(bodyText, /读数时刻 \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}/, "正文没有读数时刻（用户要靠它判断这份数据是什么时候的）");
  assert.equal(bodyText.includes(L.CROSS_UNKNOWN), false, "这份数据一个叶都不缺，正文不该出现「未返回」");

  // 反向：内部标识符**不进正文**，但**都在折叠里**
  for (const id of ["srcPort", "dstPort", "crossMode", "srcDstAbsoluteAttenDbm", "dstSrcRelativeAttenDbm", "missingPaths"]) {
    assert.equal(bodyText.includes(id), false, "内部标识符进了正文：" + id);
    assert.ok(foldText.includes(id), "折叠里没有 " + id + "（一个都不许删）");
  }
  assert.ok(foldText.includes("PORT-1-1-1"), "折叠里的原始 JSON 应当逐字包含后端给的值");
});

test("★★ 空态：`count:0` ⇒ 「这台设备当前没有交叉连接。」（中性，不是错误）", () => {
  const L = loadView();
  const tree = L.CrossLinksView({ view: L.crossLinksView(noLink), deviceId: "1", onReload: function () {} });
  const bodyText = textOfNode(tree);
  assert.ok(bodyText.includes("这台设备当前没有交叉连接。"), "空态正文不对：" + bodyText);
  assert.equal(findAll(tree, "cross-empty").length, 1, "缺少空态钩子 cross-empty");
  assert.equal(findAll(tree, "cross-error").length, 0, "空态被画成了错误");
  assert.equal(findAll(tree, "cross-table").length, 0, "空态不该有表");
  assert.ok(textOfNode(findAll(tree, "cross-tech")[0]).includes('"count": 0'), "折叠里要能对上后端的 count（0）");
});

test("★★★ 502 失败态：显示后端原话 + fixHint，**绝不**显示空态那句话（反向断言）", () => {
  const L = loadView();
  const v = L.crossLinksView(upstreamError(502, {
    error: "cross_links_unavailable",
    message: "本次取不到该设备的交叉数据（cross.links 子树）——⚠️ 取不到不代表没有交叉。",
    device: "1", step: "cross.links", reason: "unavailable", fixHint: "先查该设备的 <links/> 取值是否可用，再重跑。",
  }));
  const tree = L.CrossLinksView({ view: v, deviceId: "1", onReload: function () {} });
  const bodyText = textOfNode(tree);
  assert.ok(bodyText.includes("本次取不到该设备的交叉数据"), "失败态没有显示后端原话");
  assert.ok(bodyText.includes("取不到不代表没有交叉"), "后端那句判据被丢掉了");
  assert.ok(bodyText.includes("先查该设备的"), "后端给的 fixHint 没有显示（用户没有下一步）");
  // ★ 反向：这一条是本网存在的理由 ——「取不到」被画成「没有交叉」就是事故
  assert.equal(bodyText.includes("这台设备当前没有交叉连接。"), false, "★ 502 被画成了空表（取不到 ≠ 没有交叉）");
  assert.equal(findAll(tree, "cross-table").length, 0, "失败态不该有表");
  assert.equal(findAll(tree, "cross-empty").length, 0, "失败态不该落空态钩子");
  const errNode = findAll(tree, "cross-error")[0];
  assert.equal(errNode.props["data-status"], "502", "失败态要带上后端的状态码（排障用）");
  const foldText = textOfNode(findAll(tree, "cross-tech")[0]);
  for (const id of ["cross_links_unavailable", "cross.links", "unavailable"]) {
    assert.ok(foldText.includes(id), "折叠里缺 " + id + "（原始字段一个都不许删）");
  }
});

test("★ 缺叶：正文标「未返回」+ 缺几个，`missingPaths` 原文只进折叠", () => {
  const L = loadView();
  const partial = {
    device: "1", takenAt: "2026-10-21T09:35:46.013641940Z", count: 1,
    links: [{
      srcPort: "PORT-9-9-1", dstPort: "PORT-9-9-2",
      crossMode: null, srcDstState: "LINK_UP", dstSrcState: null,
      srcDstAbsoluteAttenDbm: null, srcDstRelativeAttenDbm: null,
      dstSrcAbsoluteAttenDbm: 6.0, dstSrcRelativeAttenDbm: 6.0,
    }],
    missingPaths: ["PORT-9-9-1|links/link/cross-mode", "PORT-9-9-1|links/link/dst-src-state"],
  };
  const tree = L.CrossLinksView({ view: L.crossLinksView(okResult(partial)), deviceId: "1", onReload: function () {} });
  const foldText = textOfNode(findAll(tree, "cross-tech")[0]);
  const bodyText = textOfNode(tree).replace(foldText, "");
  assert.ok(bodyText.includes(L.CROSS_UNKNOWN), "缺叶没有标「未返回」");
  assert.ok(bodyText.includes("本次读数有 2 个字段没有返回"), "正文没有说清缺了几个字段：" + bodyText);
  assert.equal(bodyText.includes("LINK_DOWN"), false, "★ 缺叶被画成了 LINK_DOWN");
  for (const p of partial.missingPaths) {
    assert.equal(bodyText.includes(p), false, "missingPaths 原文进了正文：" + p);
    assert.ok(foldText.includes(p), "missingPaths 原文必须在折叠里：" + p);
  }
});

test("★ 等待态：写明「现读设备」，且不给「重新读取」按钮（一次会话不允许叠发）", () => {
  const L = loadView();
  const tree = L.CrossLinksView({ view: { kind: "loading" }, deviceId: "1", onReload: function () {} });
  const bodyText = textOfNode(tree);
  assert.ok(bodyText.includes("正在向设备读取交叉连接"), "没有等待态文案");
  assert.ok(bodyText.includes("现读设备"), "等待态要说明这是现读（不是上次巡检的快照）");
  assert.equal(findAll(tree, "cross-table").length, 0, "等待态不该有表");
  assert.equal(findAll(tree, "cross-reload").length, 0, "等待态不该给「重新读取」（会叠着发第二次会话）");
  // 有数据/失败时都要给这条出口
  for (const view of [L.crossLinksView(oneLink), L.crossLinksView(noLink), L.crossLinksView(upstreamError(502, { error: "x", message: "y" }))]) {
    assert.equal(findAll(L.CrossLinksView({ view: view, onReload: function () {} }), "cross-reload").length, 1, "缺少「重新读取」");
  }
});

test("★★ 页签取值：只认三个，其余一律落 device（路由器与页面共用同一个判据）", () => {
  const L = loadView();
  assert.equal(L.deviceTabOf("device"), "device");
  assert.equal(L.deviceTabOf("inspection"), "inspection");
  assert.equal(L.deviceTabOf("cross"), "cross");
  for (const bad of ["", "管理", undefined, null, "crosses"]) {
    assert.equal(L.deviceTabOf(bad), "device", "未知页签必须落回 device：" + String(bad));
  }
});

// ===========================================================================
// ③ 接线：只有 device.read 才给入口；打开读一次；**不轮询**；只转发 ?id=
// ===========================================================================

test("★★ 面板：「交叉」页签由 `device.read` 门控，且取数 URL 只带 `?id=`", () => {
  const L = loadView();
  assert.equal(L.ROUTES.CROSS_LINKS, "oecm/devices/cross-links", "面板的本地路由名不对");
  assert.ok(source.includes('ROUTES.CROSS_LINKS + "?id=" + encodeURIComponent(String(deviceId))'), "取数 URL 不是 `?id=<设备>`");
  assert.ok(source.includes("callJson(crossLinksUrl(props.deviceId))"), "取数没有走 crossLinksUrl（宿主代理）");
  // 页签门控：canReadDevice 由 device.read 决定，且 cross 面板的挂载条件里用到它
  assert.ok(source.includes('const canReadDevice = caps.capabilities.indexOf(CAP.DEVICE_READ) >= 0;'), "页签没有按 device.read 门控");
  assert.match(source, /tab !== "cross" \|\| !canReadDevice/, "切换条件里没有能力门控（没有 device.read 的令牌会看到一个点进去就 403 的页签）");
});

test("★★★ 「交叉」页签**不轮询**：取数只发生在挂载与「重新读取」", () => {
  const start = source.indexOf("function CrossLinksTab(props) {");
  assert.ok(start >= 0, "找不到 CrossLinksTab");
  const end = source.indexOf("\nfunction CrossLinksView(props) {", start);
  assert.ok(end > start, "找不到 CrossLinksTab 的结尾");
  const body = source.slice(start, end);
  for (const bad of ["setInterval", "setTimeout", "requestAnimationFrame"]) {
    assert.equal(body.includes(bad), false, "CrossLinksTab 里出现了 " + bad + " —— 这条路由每打一次就是一次设备会话，后端明说不要轮询");
  }
  assert.ok(body.includes("React.useEffect"), "没有挂载时读一次");
  assert.ok(body.includes("setNonce"), "没有「重新读取」的重取入口");
});

// ===========================================================================
// ④ 宿主代理：只转发 ?id=、只 GET/HEAD、预算比后端上限大、失败原样带回
// ===========================================================================

/** 造一份只用于 apply 的配置（令牌文件是临时文件，内容无所谓）。 */
async function okConfig() {
  const { mkdtemp, writeFile } = await import("node:fs/promises");
  const { tmpdir } = await import("node:os");
  const dir = await mkdtemp(join(tmpdir(), "oecm-cross-"));
  const path = join(dir, "api-auth.tsv");
  await writeFile(path, "TOKEN-human Human human\n", { mode: 0o600 });
  return { apiBase: "http://127.0.0.1:3921", tokenFile: path, timeoutMs: 2000 };
}

/** 注册一遍，拿到按路径索引的路由表。 */
async function registeredRoutes() {
  const cfg = await okConfig();
  const registered = [];
  apply(
    { effect: (fn) => fn(), webServer: { register: (r) => { registered.push(r); return () => {}; } }, logger: { info: () => {} } },
    { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile },
  );
  return { cfg: cfg, byPath: new Map(registered.map((r) => [r.path, r])), registered: registered };
}

test("★★ 宿主代理：交叉连接路由已注册（GET/HEAD），路径与上游表逐字一致", async () => {
  const { byPath } = await registeredRoutes();
  assert.equal(ROUTES.CROSS_LINKS, "/oecm/devices/cross-links", "本地路由名不对");
  assert.equal(UPSTREAM.DEVICE_CROSS_LINKS, "/api/devices/cross-links", "上游路径不对");
  const route = byPath.get(ROUTES.CROSS_LINKS);
  assert.ok(route !== undefined, "宿主半边没有注册交叉连接代理（浏览器会 404）");
  assert.equal(route.kind, "exact");
  // 只接受 GET/HEAD：POST 必须 405（这条路由不是写入口）
  let status = null;
  await route.handler({ method: "POST" }, { writeHead: (s) => { status = s; }, end: () => {} });
  assert.equal(status, 405, "交叉连接代理只该接受 GET/HEAD");
});

test("★★★ 只转发 `?id=`：多余的查询参数不会被带到上游", async () => {
  const { byPath } = await registeredRoutes();
  const route = byPath.get(ROUTES.CROSS_LINKS);
  const seen = [];
  const orig = globalThis.fetch;
  globalThis.fetch = async (url, init) => {
    seen.push({ url, auth: init?.headers?.authorization });
    return { status: 200, ok: true, text: async () => JSON.stringify({ device: "1", count: 0, links: [], missingPaths: [] }) };
  };
  let captured = null;
  try {
    await route.handler({ method: "GET", url: "/oecm/devices/cross-links?id=1&evil=2" }, { writeHead: () => {}, end: (b) => { captured = b; } });
  } finally {
    globalThis.fetch = orig;
  }
  assert.equal(seen.length, 1, "应当只打一次上游");
  assert.equal(seen[0].url, "http://127.0.0.1:3921/api/devices/cross-links?id=1", "上游 URL 只该带 id（不把任意查询串转给上游）：" + seen[0].url);
  assert.equal(seen[0].auth, "Bearer TOKEN-human", "令牌由宿主半边拼进 Authorization");
  assert.equal(String(captured).includes("TOKEN-human"), false, "★ 响应体里不得出现令牌");
  assert.ok(String(captured).includes('"count":0'), "上游 JSON 原样带回");
});

test("★★★ 代理的等待预算**大于**后端读数上限（否则后端的 502 永远到不了浏览器）", async () => {
  // 后端那个常量从**后端源**里读（不是这里再抄一个数）：后端调大 ⇒ 这条红。
  const kotlin = readFileSync(join(root, "app/src/main/kotlin/com/oecm/app/DeviceCrossLinksRoutes.kt"), "utf8");
  const m = /DEFAULT_READ_TIMEOUT_MS: Long = ([\d_]+\d)/.exec(kotlin);
  assert.ok(m !== null, "后端源里找不到 DEFAULT_READ_TIMEOUT_MS（常量被改名了？这条网要跟着改）");
  const backendMs = Number(m[1].replaceAll("_", ""));
  assert.ok(CROSS_LINKS_TIMEOUT_MS > backendMs, "代理预算 " + CROSS_LINKS_TIMEOUT_MS + "ms 不大于后端上限 " + backendMs + "ms");
  assert.ok(CROSS_LINKS_TIMEOUT_MS >= 35000, "预算不该被改小：" + CROSS_LINKS_TIMEOUT_MS);

  // 真发一次请求，量一下 AbortSignal.timeout 收到的毫秒数（路由自己的预算必须生效）
  const { byPath } = await registeredRoutes();
  const route = byPath.get(ROUTES.CROSS_LINKS);
  const seen = [];
  const origTimeout = AbortSignal.timeout;
  const origFetch = globalThis.fetch;
  AbortSignal.timeout = function (ms) { seen.push(ms); return origTimeout.call(AbortSignal, ms); };
  globalThis.fetch = async () => ({ status: 200, ok: true, text: async () => JSON.stringify({ device: "1", count: 0, links: [], missingPaths: [] }) });
  try {
    await route.handler({ method: "GET", url: "/oecm/devices/cross-links?id=1" }, { writeHead: () => {}, end: () => {} });
  } finally {
    AbortSignal.timeout = origTimeout;
    globalThis.fetch = origFetch;
  }
  assert.deepEqual(seen, [CROSS_LINKS_TIMEOUT_MS], "交叉连接路由没有用自己的等待预算（拿到的毫秒数：" + JSON.stringify(seen) + "）");
});

test("★★ 上游 502 / 409 / 404 的 body **原样**带回（面板据此分开说话）", async () => {
  const { byPath } = await registeredRoutes();
  const route = byPath.get(ROUTES.CROSS_LINKS);
  for (const spec of [
    { status: 502, body: { error: "cross_links_unavailable", message: "本次取不到该设备的交叉数据（cross.links 子树）——⚠️ 取不到不代表没有交叉。", device: "1", step: "cross.links", reason: "unavailable" } },
    { status: 409, body: { error: "trust_not_confirmed", message: "该设备的信任锚还没确认", device: "1", required: "trust.confirm" } },
    { status: 404, body: { error: "no_device", message: "设备不在纳管名单里" } },
  ]) {
    const orig = globalThis.fetch;
    globalThis.fetch = async () => ({ status: spec.status, ok: false, text: async () => JSON.stringify(spec.body) });
    let captured = null;
    try {
      await route.handler({ method: "GET", url: "/oecm/devices/cross-links?id=1" }, { writeHead: () => {}, end: (b) => { captured = b; } });
    } finally {
      globalThis.fetch = orig;
    }
    const out = JSON.parse(String(captured));
    assert.equal(out.ok, false, "非 2xx 不得被翻成 ok:true（否则面板会把「取不到」画成有数据）");
    assert.equal(out.upstreamStatus, spec.status);
    assert.deepEqual(out.response, spec.body, "上游 body 必须原样带回（面板只转述后端说过的话）");
  }
});
