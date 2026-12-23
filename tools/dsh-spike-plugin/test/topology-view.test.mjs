/*
 * OECM — 插件「组网视图」测试：宿主代理白名单 + 前端纯判据/渲染/交互/可访问性
 *
 * 契约依据：docs/handoff/OXC组网交叉视图-设计与交接.md §6 / §7。
 * 不依赖真实设备或后端进程；所有样本都是文档里的模拟读数/示例形状。
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { mkdtemp, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { apply, ROUTES, UPSTREAM } from "../lib/index.js";

const here = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(here, "..", "src", "client.js"), "utf8");
const PRIMITIVES = "@deepseek-ai/dsh-client-ui-primitives";

// ===========================================================================
// ① 宿主代理：固定上游路径 + 固定查询/请求体，浏览器不持令牌
// ===========================================================================

async function testConfig() {
  const dir = await mkdtemp(join(tmpdir(), "oecm-topology-"));
  const path = join(dir, "api-auth.tsv");
  await writeFile(path, "TOKEN-human Human human\n", { mode: 0o600 });
  return { apiBase: "http://127.0.0.1:3921", tokenFile: path, timeoutMs: 2000 };
}

async function registeredRoutes() {
  const cfg = await testConfig();
  const registered = [];
  apply(
    {
      effect: (fn) => fn(),
      webServer: { register: (r) => { registered.push(r); return () => {}; } },
      logger: { info: () => {} },
    },
    { apiBase: cfg.apiBase, tokenFile: cfg.tokenFile },
  );
  return { cfg, registered, byPath: new Map(registered.map((r) => [r.path, r])) };
}

function callRoute(handler, req) {
  return new Promise((resolve) => {
    let status = 0;
    let body = "";
    const res = {
      writeHead: (s) => { status = s; },
      end: (b) => { body = b === undefined ? "" : String(b); resolve({ status, body }); },
    };
    handler(req, res);
  });
}

function fakeFetch(capture, reply) {
  return async (url, init) => {
    capture.push({ url, init });
    return {
      status: reply.status,
      ok: reply.status >= 200 && reply.status < 300,
      text: async () => JSON.stringify(reply.body),
    };
  };
}

test("★★ 宿主代理：GET 视图固定上游路径/无查询串、只 GET/HEAD、带 Bearer", async () => {
  const { byPath } = await registeredRoutes();
  assert.equal(ROUTES.TOPOLOGY_VIEW, "/oecm/network/topology/view");
  assert.equal(UPSTREAM.TOPOLOGY_VIEW, "/api/network/topology/view");
  const route = byPath.get(ROUTES.TOPOLOGY_VIEW);
  assert.ok(route !== undefined, "组网视图代理未注册");
  assert.equal(route.kind, "exact");

  const seen = [];
  const orig = globalThis.fetch;
  const payload = { state: "READY", revision: 7, cover: { eligible: 0 }, switchLoad: { revision: 7, switches: [{ switchId: "leaf-1", windowSec: 10 }] } };
  globalThis.fetch = fakeFetch(seen, { status: 200, body: payload });
  let out;
  try {
    out = await callRoute(route.handler, { method: "GET", url: "/oecm/network/topology/view?evil=1&id=x" });
  } finally {
    globalThis.fetch = orig;
  }
  assert.equal(seen.length, 1, "只打一次上游");
  assert.equal(seen[0].url, "http://127.0.0.1:3921/api/network/topology/view", "不得把任意查询串转给上游");
  assert.equal(seen[0].init.method, "GET");
  assert.equal(seen[0].init.headers.authorization, "Bearer TOKEN-human");
  assert.equal(out.status, 200);
  assert.equal(out.body.includes("TOKEN-human"), false, "响应体不得出现令牌");
  const parsed = JSON.parse(out.body);
  assert.equal(parsed.ok, true);
  assert.deepEqual(parsed.response, payload);
  assert.deepEqual(parsed.response.switchLoad, payload.switchLoad, "安全代理原样回传同版本负载，无需任意新路由");

  // HEAD 允许；POST 必须 405 且不打上游
  const seen2 = [];
  globalThis.fetch = fakeFetch(seen2, { status: 200, body: payload });
  try {
    const post = await callRoute(route.handler, { method: "POST", url: "/oecm/network/topology/view" });
    assert.equal(post.status, 405);
    assert.equal(seen2.length, 0, "不允许的方法绝不能打上游");
  } finally {
    globalThis.fetch = orig;
  }
});

test("★★ 宿主代理：手动刷新 POST 只转发固定路径与空对象 {}，拒绝额外字段", async () => {
  const { byPath } = await registeredRoutes();
  assert.equal(ROUTES.TOPOLOGY_REFRESH, "/oecm/network/topology/refresh");
  assert.equal(UPSTREAM.TOPOLOGY_REFRESH, "/api/network/topology/refresh");
  const route = byPath.get(ROUTES.TOPOLOGY_REFRESH);
  assert.ok(route !== undefined, "手动刷新代理未注册");

  const seen = [];
  const orig = globalThis.fetch;
  globalThis.fetch = fakeFetch(seen, {
    status: 202,
    body: { revision: 7, refreshId: "r-42", accepted: true, coalesced: false },
  });
  let out;
  try {
    out = await callRoute(route.handler, {
      method: "POST",
      url: "/oecm/network/topology/refresh?device=10.0.0.1",
      async *[Symbol.asyncIterator]() { yield Buffer.from("{}"); },
    });
  } finally {
    globalThis.fetch = orig;
  }
  assert.equal(seen.length, 1);
  assert.equal(seen[0].url, "http://127.0.0.1:3921/api/network/topology/refresh", "刷新代理必须固定上游路径与查询");
  assert.equal(seen[0].init.method, "POST");
  assert.equal(seen[0].init.body, "{}", "上游请求体必须是空对象");
  assert.equal(seen[0].init.headers.authorization, "Bearer TOKEN-human");
  assert.equal(out.status, 202);
  assert.equal(out.body.includes("TOKEN-human"), false);
  assert.deepEqual(JSON.parse(out.body).response, { revision: 7, refreshId: "r-42", accepted: true, coalesced: false });

  // 非空对象、非法 JSON、GET 方法都在宿主侧挡住，不打上游
  const seen2 = [];
  globalThis.fetch = fakeFetch(seen2, { status: 202, body: {} });
  try {
    for (const rawBody of ['{"device":"10.0.0.1"}', '{"address":"http://x"}', "{bad"]) {
      const bad = await callRoute(route.handler, {
        method: "POST",
        url: "/oecm/network/topology/refresh",
        async *[Symbol.asyncIterator]() { yield Buffer.from(rawBody); },
      });
      assert.equal(bad.status, 400, "非法刷新请求体应当被拒：" + rawBody);
      assert.equal(JSON.parse(bad.body).error.code, "BAD_REQUEST");
    }
    const wrongMethod = await callRoute(route.handler, { method: "GET", url: "/oecm/network/topology/refresh" });
    assert.equal(wrongMethod.status, 405);
    assert.equal(seen2.length, 0, "被拒请求绝不能触发上游");
  } finally {
    globalThis.fetch = orig;
  }
});

// ===========================================================================
// ② 源码加载：纯函数块 + 整份面板（迷你 React 只用于渲染树断言）
// ===========================================================================

function jsx(type, props, key) {
  return { type, props: props ?? {}, key };
}

function loadPure() {
  const begin = "/** @oecm-topology-view:begin */";
  const end = "/** @oecm-topology-view:end */";
  const i = source.indexOf(begin);
  const j = source.indexOf(end);
  assert.ok(i >= 0 && j > i, "找不到 @oecm-topology-view 标记块");
  const block = source.slice(i + begin.length, j);
  return new Function(
    "formatLocal",
    block +
      "\nreturn { topoText, topoNum, topologyNormalizeView, topologySummary, topologySelectionUpdate," +
      " topologyNextSelection, topologyFilterArcs, topologyEdgeFor, topologyGroupLayout, topologyGroupColor," +
      " topologyArcLayout, topologyArcText, topologyPortText, topologyDeviceSummaryText, topologyDeviceInfo," +
      " topologyViewEnvelope, topologyRefreshEnvelope, topologyNormalizeSwitchLoad, topologyWindowMode, topologyLoadDeviceCompare, topologyLoadHistogram, topologyLoadHistograms, topologyPortKey, topologyPeerIndex, TOPOLOGY_DEVICE_STATUS };",
  )((iso) => String(iso).slice(11, 19));
}

function loadClient() {
  const noop = function () {};
  const hookStates = [];
  let hookCursor = 0;
  const React = {
    memo: function (c) { return c; },
    useState: function (init) {
      const index = hookCursor++;
      if (!(index in hookStates)) hookStates[index] = typeof init === "function" ? init() : init;
      return [hookStates[index], function (value) {
        hookStates[index] = typeof value === "function" ? value(hookStates[index]) : value;
      }];
    },
    useCallback: function (f) { return f; },
    useEffect: function () {},
    useRef: function (init) { return { current: init }; },
  };
  const requireStub = function (id) {
    if (id === "react") return React;
    if (id === "react/jsx-runtime") return { jsx, jsxs: jsx, Fragment: "Fragment" };
    if (id === PRIMITIVES) {
      return {
        Button: function Button(props) { return jsx("Button", props); },
        relativeTime: function () { return { unit: "now" }; },
      };
    }
    throw new Error("测试替身没有准备这个模块：" + id);
  };
  const exportsObj = {};
  const factory = new Function(
    "require",
    "exports",
    "module",
    source +
      "\nreturn { TopologyBoard, TopologyDeviceCard, TopologyGroupGraph, TopologySwitchLoadBoard, TopologyPage, ROUTES," +
      " CAP, deviceTabOf, CrossLinksTab };",
  );
  const client = factory(requireStub, exportsObj, { exports: exportsObj });
  client.__resetHooks = function () { hookCursor = 0; };
  return client;
}

/** 展开函数组件（只用于纯展示组件；hooks 替身返回初值/空操作）。 */
function expand(node) {
  if (Array.isArray(node)) return node.map(expand);
  if (node === null || node === undefined || typeof node !== "object") return node;
  let n = node;
  if (typeof n.type === "function") n = expand(n.type(n.props ?? {}));
  if (Array.isArray(n)) return expand(n);
  if (n === null || n === undefined || typeof n !== "object") return n;
  if (n.props && n.props.children !== undefined) {
    return { ...n, props: { ...n.props, children: expand(n.props.children) } };
  }
  return n;
}

function findAll(node, name, out) {
  const acc = out ?? [];
  if (node === null || node === undefined) return acc;
  if (Array.isArray(node)) { for (const c of node) findAll(c, name, acc); return acc; }
  if (typeof node !== "object") return acc;
  if (node.props && node.props["data-oecm-spike"] === name) acc.push(node);
  if (node.props && node.props.children !== undefined) findAll(node.props.children, name, acc);
  return acc;
}

function findByAttr(node, attr, value, out) {
  const acc = out ?? [];
  if (node === null || node === undefined) return acc;
  if (Array.isArray(node)) { for (const c of node) findByAttr(c, attr, value, acc); return acc; }
  if (typeof node !== "object") return acc;
  if (node.props && node.props[attr] === value) acc.push(node);
  if (node.props && node.props.children !== undefined) findByAttr(node.props.children, attr, value, acc);
  return acc;
}

function findByType(node, type, out) {
  const acc = out ?? [];
  if (node === null || node === undefined) return acc;
  if (Array.isArray(node)) { for (const c of node) findByType(c, type, acc); return acc; }
  if (typeof node !== "object") return acc;
  if (node.type === type) acc.push(node);
  if (node.props && node.props.children !== undefined) findByType(node.props.children, type, acc);
  return acc;
}

function visibleText(node, out) {
  const acc = out ?? [];
  if (typeof node === "string" || typeof node === "number") { acc.push(String(node)); return acc; }
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const c of node) visibleText(c, acc); return acc; }
  if (node.props) visibleText(node.props.children, acc);
  return acc;
}
const textOfNode = (node) => visibleText(node).join(" ");

// ===========================================================================
// ③ 样本：文档 §5.2 的模拟读数（A/B 两台 OXC + 可选 C/D）
// ===========================================================================

function port(no, groupId, switchId, kind, switchPort) {
  return { no, groupId, switchId, switchKind: kind, switchPort };
}

function baseRaw() {
  return {
    state: "READY",
    instanceId: "boot-12",
    revision: 7,
    snapshotSeq: 18,
    generatedAt: "2026-12-17T11:00:06Z",
    refreshIntervalSec: 10,
    coverage: { eligible: 2, fresh: 2, stale: 0, unavailable: 0, pending: 0 },
    groups: [{ id: "2" }, { id: "1" }, { id: "3" }],
    edges: [
      { groupA: "1", groupB: "2", count: 3, staleCount: 0 },
      { groupA: "1", groupB: "3", count: 1, staleCount: 0 },
    ],
    devices: [
      {
        oxcIp: "192.0.2.11",
        status: "FRESH",
        refreshing: false,
        takenAt: "2026-12-17T11:00:05Z",
        errorCode: null,
        ports: [
          port(5, "2", "192.0.2.21", "LEAF", "400GE1/0/17"),
          port(2, "1", "192.0.2.21", "LEAF", "400GE1/0/18"),
          port(1, "1", "192.0.2.21", "LEAF", "400GE1/0/19"),
          port(9, "3", "192.0.2.22", "SPINE", "400GE1/0/20"),
        ],
        arcs: [
          { src: 1, dst: 5, crossMode: "TWO_WAY", srcDstState: "LINK_UP", dstSrcState: "LINK_UP" },
          { src: 2, dst: 9, crossMode: "TWO_WAY", srcDstState: "LINK_UP", dstSrcState: "LINK_UP" },
        ],
        intraGroupCount: 0,
        qualityWarnings: [],
      },
      {
        oxcIp: "192.0.2.10",
        status: "FRESH",
        refreshing: false,
        takenAt: "2026-12-17T11:00:00Z",
        errorCode: null,
        ports: [
          port(5, "2", "192.0.2.23", "SPINE", "400GE1/0/17"),
          port(1, "1", "192.0.2.23", "SPINE", "400GE1/0/18"),
          port(6, "2", "192.0.2.23", "SPINE", "400GE1/0/19"),
          port(2, "1", "192.0.2.23", "SPINE", "400GE1/0/20"),
        ],
        arcs: [
          { src: 1, dst: 5, crossMode: "TWO_WAY", srcDstState: "LINK_UP", dstSrcState: "LINK_UP" },
          { src: 6, dst: 2, crossMode: "ONE_WAY", srcDstState: "LINK_UP", dstSrcState: "LINK_DOWN" },
        ],
        intraGroupCount: 0,
        qualityWarnings: [],
      },
    ],
    switchLoad: {
      state: "PARTIAL", revision: 7, snapshotSeq: 20, generatedAt: "2026-12-17T11:00:08Z", pollIntervalSec: 15,
      // Deliberately contradict the legacy server marker: front-end standard is 10s by one-switch-one-vote.
      standardWindowSec: 300, windowStandard: false, windowSec: 10,
      switches: [
        { switchId: "leaf-1", kind: "LEAF", groupId: "1", status: "FRESH", refreshing: false, takenAt: "2026-12-17T11:00:05Z", windowSec: 10,
          ports: [{ port: "400GE1/0/1", inUti: 12.5, outUti: 8, windowSec: 10 }, { port: "400GE1/0/2", inUti: null, outUti: null, windowSec: null }] },
        { switchId: "leaf-2", kind: "LEAF", groupId: "2", status: "STALE", refreshing: false, takenAt: "2026-12-17T10:59:05Z", windowSec: 10,
          ports: [{ port: "400GE1/0/3", inUti: 0, outUti: 1, windowSec: 10 }] },
        { switchId: "spine-1", kind: "SPINE", groupId: "1", status: "UNAVAILABLE", refreshing: false, takenAt: null, windowSec: 60,
          ports: [{ port: "400GE1/0/4", inUti: null, outUti: null, windowSec: null }] },
        { switchId: "spine-2", kind: "SPINE", groupId: "2", status: "PENDING", refreshing: true, takenAt: null, windowSec: 300,
          ports: [{ port: "400GE1/0/5", inUti: null, outUti: null, windowSec: 300 }] },
      ],
      links: [
        { a: { nodeId: "server-a", role: "SERVER", port: "eth0" }, b: { nodeId: "leaf-1", role: "LEAF", port: "400GE1/0/1" } },
        { a: { nodeId: "leaf-1", role: "LEAF", port: "400GE1/0/2" }, b: { nodeId: "spine-1", role: "SPINE", port: "400GE1/0/48" } },
        { a: { nodeId: "leaf-2", role: "LEAF", port: "400GE1/0/3" }, b: { nodeId: "oxc-a", role: "OXC", port: "PORT-1-1-1" } },
      ],
    },
  };
}

// ===========================================================================
// ④ 纯判据：归一化、计数口径、筛选、保持/重置、布局、信封
// ===========================================================================

test("★★ 归一化：设备按管理 IP 排序、端口按数值升序、组按 UTF-8 排序、不保留原始响应", () => {
  const P = loadPure();
  const view = P.topologyNormalizeView(baseRaw());
  assert.deepEqual(view.devices.map((d) => d.oxcIp), ["192.0.2.10", "192.0.2.11"]);
  assert.deepEqual(view.devices.map((d) => d.ports.map((p) => p.no)), [[1, 2, 5, 6], [1, 2, 5, 9]]);
  assert.deepEqual(view.groups.map((g) => g.id), ["1", "2", "3"]);
  assert.equal(view.groupColor.get("1"), view.groupColor.get("1"));
  assert.notEqual(view.groupColor.get("1"), view.groupColor.get("2"));
  assert.equal(Object.prototype.hasOwnProperty.call(view, "raw"), false, "视图模型不得携带原始响应");

  // "01" 与 "1" 不合并（字符串 Group ID）
  const raw = baseRaw();
  raw.groups = [{ id: "01" }, { id: "1" }];
  raw.edges = [];
  raw.devices = [];
  const v2 = P.topologyNormalizeView(raw);
  assert.deepEqual(v2.groups.map((g) => g.id), ["01", "1"]);
});

test("★★★ 负载快照：同 revision，未筛选交换机一机一票众数；忽略固定 300 标志，平票取最小", () => {
  const P = loadPure();
  const raw = baseRaw();
  const view = P.topologyNormalizeView(raw);
  assert.equal(view.switchLoad.revision, "7");
  assert.equal(P.topologyWindowMode(view.switchLoad.switches), 10, "10 秒的两台多数胜过 60/300 秒");
  assert.equal(view.switchLoad.pollIntervalSec, 15, "轮询周期应独立保留");
  assert.equal(view.switchLoad.switches[0].ports[1].inUti, null, "未知利用率保持 null");
  assert.equal(view.switchLoad.switches[0].ports[1].windowSec, null, "未知窗口不变成 0");
  assert.equal(P.topologyWindowMode([{ windowSec: 60 }, { windowSec: 10 }]), 10, "并列时稳定选最小窗口");
  assert.equal(P.topologyWindowMode([{ windowSec: null }, { windowSec: 0 }, { windowSec: -1 }]), null);
  const stale = { ...raw, switchLoad: { ...raw.switchLoad, revision: 8 } };
  assert.equal(P.topologyNormalizeView(stale).switchLoad, null, "不同 revision 的负载必须视为未知");
});

test("★★★ 负载区：保留交换机表和窗口告警，不渲染负载图；各类对端两行显示", () => {
  const { tree, view } = renderBoard(baseRaw());
  const board = findAll(tree, "topology-switch-load")[0];
  assert.ok(board, "应在主视图后显示负载区");
  const main = findAll(tree, "topology-board")[0];
  const children = main.props.children;
  assert.ok(children.findIndex((n) => n && n.props && n.props.className === "topo-main") < children.findIndex((n) => n && n.props && n.props["data-oecm-spike"] === "topology-switch-load"));
  assert.equal(findAll(tree, "topology-load-switch").length, 4, "Leaf/Spine 全部有各自表格");
  assert.equal(board.props["data-window-standard"], "10", "标准窗口采用一机一票众数，不照搬 300 秒字段");
  assert.ok(textOfNode(board).includes("窗口标准 10 秒；存在窗口偏差"));
  assert.ok(textOfNode(board).includes("轮询周期 15 秒"));
  const tables = findAll(board, "topology-load-table");
  assert.equal(tables.length, 4, "每台交换机各自保留负载表");
  assert.deepEqual(tables[0].props.children[0].props.children.props.children.map((n) => n.props.children), ["端口", "In 负载", "Out 负载", "对端端口"]);
  const rows = findAll(board, "topology-load-row");
  assert.equal(rows.length, 5);
  const row2 = rows.find((r) => r.props["data-port"] === "400GE1/0/3");
  assert.equal(row2.props.children[1].props.children, "0%", "旧值中的确知零保留为 0，不与未知混淆");
  assert.equal(row2.props.children[2].props.children, "1%");
  assert.equal(textOfNode(row2.props.children[3]), "OCS oxc-a PORT-1-1-1", "OCS 对端显示设备和端口");
  const leafPeer = rows.find((r) => r.props["data-port"] === "400GE1/0/1");
  assert.equal(textOfNode(leafPeer.props.children[3]), "SERVER server-a eth0", "SERVER 对端显示设备和端口");
  const switchPeer = rows.find((r) => r.props["data-port"] === "400GE1/0/2");
  assert.equal(textOfNode(switchPeer.props.children[3]), "SPINE spine-1 400GE1/0/48", "交换机对端显示设备和端口");
  const peerLines = findAll(switchPeer.props.children[3], "topology-load-peer")[0].props.children;
  assert.deepEqual(peerLines.map(textOfNode), ["SPINE spine-1", "400GE1/0/48"], "对端设备与端口分两行展示");
  assert.equal(switchPeer.props.children[1].props.children, "未知", "未知负载明确显示未知");
  assert.equal(switchPeer.props.children[2].props.children, "未知", "未知负载明确显示未知");
  const unmatched = rows.find((r) => r.props["data-port"] === "400GE1/0/5");
  assert.equal(textOfNode(unmatched.props.children[3]), "未知", "没有对端映射时明确显示未知");
  assert.ok(rows.every((r) => r.props.tabIndex === undefined && r.props.onKeyDown === undefined), "tr 不冒充交互控件");
  assert.equal(findAll(board, "topology-load-port-button").length, 0, "不保留无额外用途的端口伪交互");
  assert.equal(findAll(board, "topology-load-link").length, 0);
  assert.equal(findByType(board, "svg").length, 0, "负载区不包含自己的连线 SVG");
  assert.doesNotMatch(source, /topo-load-graph|topo-load-path|topo-load-link/);
  assert.equal(findAll(tree, "topology-group-edge").length, 2, "保留 Group 连线图");
  assert.equal(findAll(tree, "topology-arc").length, 4, "保留 OXC 交叉弧线图");
  const staleSwitch = findAll(board, "topology-load-switch").find((s) => s.props["data-switch-id"] === "leaf-2");
  assert.ok(textOfNode(staleSwitch).includes("旧值"), "STALE 交换机仍标示旧值");
  const staleRow = findAll(staleSwitch, "topology-load-row")[0];
  assert.equal(staleRow.props.children[1].props.children, "0%", "STALE 状态仍展示保留的上次负载值");
  const freshSwitch = findAll(board, "topology-load-switch").find((s) => s.props["data-switch-id"] === "leaf-1");
  assert.ok(textOfNode(freshSwitch).includes("最新"), "FRESH 交换机仍标示最新");
  const standardWindow = findAll(board, "topology-load-window-standard")[0];
  assert.equal(standardWindow.props.role, "alert");
  assert.match(standardWindow.props.style.color, /danger/);
  const mismatchWindow = findAll(board, "topology-load-switch-window").find((w) => w.props["data-window-mismatch"] === "true");
  assert.ok(mismatchWindow, "窗口偏离众数的交换机单独警示");
  assert.match(mismatchWindow.props.style.color, /danger/);
  assert.equal(view.switchLoad.switches.length, 4);
});

test("★★ 负载区筛选：选中 Group 仍只展示对应交换机表格，不影响主视图连接图", () => {
  const C = loadClient();
  const P = loadPure();
  const view = P.topologyNormalizeView(baseRaw());
  const tree = expand(jsx(C.TopologySwitchLoadBoard, { switchLoad: view.switchLoad, selection: { a: "1", b: "3" } }));
  assert.deepEqual(findAll(tree, "topology-load-switch").map((s) => s.props["data-switch-id"]), ["spine-1", "leaf-1"]);
  assert.ok(findAll(tree, "topology-group-edge").length === 0, "负载筛选不生成额外 Group 图");
});

test("负载排序：Group ID 优先，同组按管理 IP", () => {
  const P = loadPure();
  const devices = [["10", "1"], ["2", "10"], ["2", "2"], ["", "3"], ["01", "5"], ["1", "4"], ["A", "6"]]
    .map(([groupId, suffix]) => ({ groupId, switchId: "192.0.2." + suffix }));
  assert.deepEqual(devices.sort(P.topologyLoadDeviceCompare).map((s) => s.switchId.split(".").pop()), ["5", "4", "2", "10", "1", "6", "3"]);
});

test("负载直方图：0.5 个百分点左闭右开，按端口计数，未知不进柱，不改写快照", () => {
  const P = loadPure();
  const ports = [0, 0.01, 0.499999, 0.5, 3, 3.4, 3.5, 3.5, 100, null, NaN, -1, Infinity].map((inUti, i) => ({ port: "p" + i, inUti }));
  const original = structuredClone(ports);
  const hist = P.topologyLoadHistogram(ports, "inUti");
  assert.deepEqual(hist.columns.map((c) => [c.lower, c.upper, c.total]), [[0, 0.5, 3], [0.5, 1, 1], [3, 3.5, 2], [3.5, 4, 2], [100, 100.5, 1]]);
  assert.equal(hist.valid, 9);
  assert.equal(hist.unknown, 4);
  assert.equal(hist.columns.reduce((sum, c) => sum + c.total, 0), hist.valid);
  assert.equal(P.topologyLoadHistogram(ports, "outUti").valid, 0);
  assert.deepEqual(ports, original);
  const many = P.topologyLoadHistograms([{ ports: Array(17).fill({ inUti: 0.3, outUti: 1 }) }]);
  assert.deepEqual(many.yTicks, [20, 15, 10, 5, 0]);
  assert.equal(many.slots, 3);
  assert.equal(P.topologyLoadHistograms([]).slots, 0);
});

function loadBoardRenderer(raw) {
  const C = loadClient();
  const view = loadPure().topologyNormalizeView(raw);
  return function render(selection = null) {
    C.__resetHooks();
    return expand(jsx(C.TopologySwitchLoadBoard, { switchLoad: view.switchLoad, selection }));
  };
}

test("统计展示：4 Spine + 4 Leaf 四行直方图，按设备及方向分别计数，共享负载和端口数坐标轴", () => {
  const raw = baseRaw();
  const switches = [];
  for (const kind of ["LEAF", "SPINE"]) {
    for (const [groupId, suffix] of [["3", "1"], ["1", "10"], ["2", "3"], ["1", "2"]]) {
      const switchId = (kind === "LEAF" ? "192.0.2." : "192.0.3.") + suffix;
      switches.push({ ...raw.switchLoad.switches[0], kind, groupId, switchId, windowSec: groupId === "2" ? 60 : 10,
        ports: [8, 2, 2.49, 0, null].map((inUti, i) => ({ port: "400GE1/0/" + (i + 1), inUti,
          outUti: [1, 6, 4, null, groupId === "3" ? 16 : 3][i] })) });
    }
  }
  raw.switchLoad.switches = switches;
  const render = loadBoardRenderer(raw);
  const buttons = (root) => findAll(root, "topology-load-mode");
  const ids = (root) => findAll(root, "topology-load-switch").map((s) => s.props["data-switch-id"]);
  const charts = (root) => findAll(root, "topology-load-stat-chart");
  const columns = (chart) => findAll(chart, "topology-load-column");
  const list = render();
  assert.deepEqual(buttons(list).map(textOfNode), ["列表展示", "统计展示"]);
  assert.deepEqual(buttons(list).map((b) => b.props["aria-pressed"]), [true, false]);
  const spine = [2, 10, 3, 1].map((n) => "192.0.3." + n);
  const leaf = [2, 10, 3, 1].map((n) => "192.0.2." + n);
  assert.deepEqual(findAll(list, "topology-load-grid").map(ids), [spine, leaf]);
  assert.match(source, /@container load-view .*?repeat\(2,minmax\(0,1fr\)\)/);
  assert.match(source, /@container load-view .*?repeat\(4,minmax\(0,1fr\)\)/);
  buttons(list)[1].props.onClick();
  const stats = render();
  assert.deepEqual(buttons(stats).map((b) => b.props["aria-pressed"]), [false, true]);
  const rows = findAll(stats, "topology-load-kind");
  assert.deepEqual(rows.map((r) => textOfNode(findByType(r, "h3")[0])), ["Spine In · 4 台", "Spine Out · 4 台", "Leaf In · 4 台", "Leaf Out · 4 台"]);
  assert.deepEqual(rows.map(ids), [spine, spine, leaf, leaf]);
  assert.ok(rows.every((r) => r.props.style["--load-cols"] === 4 && charts(r).length === 4));
  assert.deepEqual(rows.map((r) => r.props.style["--load-color"]), ["var(--o-group-1)", "var(--o-group-5)", "var(--o-group-1)", "var(--o-group-5)"]);
  assert.equal(charts(stats).length, 16);
  assert.ok(charts(stats).every((c) => c.props["data-max"] === "2" && c.props["data-load-max"] === "16.5"));
  assert.equal(findAll(stats, "topology-load-table").length, 0);
  assert.doesNotMatch(textOfNode(stats), /低1|低2|高1|高2|分界|分段/);
  const inbound = charts(rows[0])[0], outbound = charts(rows[1])[0];
  assert.deepEqual(findAll(inbound, "topology-load-tick").map(textOfNode), ["2", "1", "0"]);
  const labels = (chart) => findAll(chart, "topology-load-column-label").map(textOfNode);
  assert.equal(labels(inbound)[0], "0%");
  assert.equal(labels(inbound).at(-1), "16.5%");
  assert.deepEqual(labels(outbound), labels(inbound));
  const counts = (chart) => columns(chart).map((c) => [c.props["data-lower"], c.props["data-count"]]);
  assert.deepEqual(counts(inbound), [[0, 1], [2, 2], [8, 1]]);
  assert.deepEqual(counts(outbound), [[1, 1], [3, 1], [4, 1], [6, 1]]);
  assert.equal(parseFloat(columns(inbound)[1].props.style.left), 4 / 33 * 100, "跳过空档渲染但保留其坐标宽度");
  assert.doesNotMatch(textOfNode(stats), /400GE/);
  for (const c of columns(stats)) {
    assert.equal(c.props["data-port"], undefined);
    assert.doesNotMatch(c.props.title + c.props["aria-label"], /400GE/);
  }
  assert.deepEqual(columns(inbound).map((c) => c.props.tabIndex), [0, -1, -1]);
  let moved = false;
  columns(inbound)[0].props.onKeyDown({ key: "ArrowRight", preventDefault() {},
    currentTarget: { nextElementSibling: { focus() { moved = true; } } } });
  assert.equal(moved, true);
  assert.deepEqual(findAll(inbound, "topology-load-stat-bar").map((b) => b.props.style.height), ["50%", "100%", "50%"]);
  assert.equal(columns(inbound)[1].props.title, "In · 2% ≤ 负载 < 2.5%：2 个端口");
  assert.match(textOfNode(inbound), /有效 4\/5 · 未知 1/);
  const filtered = render({ a: "2", b: "4" });
  assert.equal(filtered.props["data-window-standard"], "10");
  assert.equal(charts(filtered).length, 4);
  assert.ok(charts(filtered).every((c) => c.props["data-load-max"] === "8.5"));
  assert.equal(findAll(filtered, "topology-load-switch-window").filter((w) => w.props["data-window-mismatch"] === "true").length, 4);
  buttons(filtered)[0].props.onClick();
  const restored = render();
  assert.equal(findAll(restored, "topology-load-table").length, 8);
  assert.equal(findAll(restored, "topology-load-row")[0].props["data-port"], "400GE1/0/1");
});

test("负载直方图：0% 计入首档，全未知与空设备不伪造负载", () => {
  for (const reading of [0, null, 0.01]) {
    const raw = baseRaw();
    raw.switchLoad.switches = [{ ...raw.switchLoad.switches[0], ports: [
      { port: "400GE1/0/1", inUti: reading, outUti: null }, { port: "400GE2/0/1", inUti: null, outUti: null },
    ] }, { ...raw.switchLoad.switches[1], ports: [] }];
    const render = loadBoardRenderer(raw);
    findAll(render(), "topology-load-mode")[1].props.onClick();
    const stats = render();
    const [inbound, outbound] = findAll(stats, "topology-load-kind").map((section) => findAll(section, "topology-load-stat-chart")[0]);
    assert.deepEqual(findAll(inbound, "topology-load-tick").map(textOfNode), reading === null ? [] : ["1", "0"]);
    assert.equal(findAll(outbound, "topology-load-stat-bar").length, 0);
    assert.equal(findAll(outbound, "topology-load-column").length, 0);
    assert.match(textOfNode(outbound), /暂无有效负载读数/);
    assert.doesNotMatch(textOfNode(inbound), /400GE/);
    assert.deepEqual(findAll(inbound, "topology-load-column-label").map(textOfNode), reading === null ? [] : ["0%", "0.5%"]);
    assert.match(textOfNode(stats), /拓扑中没有交换机端口/);
    assert.deepEqual(findAll(inbound, "topology-load-stat-bar").map((b) => b.props.style.height), reading === null ? [] : ["100%"]);
  }
});

test("★★★ Group 颜色：前四组稳定区分、节点/端口/图例共用同一映射且适配主题", () => {
  const P = loadPure();
  const raw = baseRaw();
  raw.groups = [{ id: "4" }, { id: "2" }, { id: "1" }, { id: "3" }];
  raw.devices[0].ports.push(port(12, "4", "192.0.2.25", "LEAF", "400GE1/0/21"));
  const view = P.topologyNormalizeView(raw);
  const colors = view.groups.slice(0, 4).map((g) => view.groupColor.get(g.id));
  assert.equal(new Set(colors).size, 4, "前四个 Group 必须使用四个不同的 palette 色");
  assert.deepEqual(colors, [
    "var(--o-group-1)", "var(--o-group-2)", "var(--o-group-3)", "var(--o-group-4)",
  ], "按稳定 Group ID 排序映射，不依赖输入顺序或随机数");
  for (const id of [1, 2, 3, 4, 5, 6]) {
    assert.ok(source.includes("--o-group-" + id + ":light-dark("), "Group " + id + " 的色值应适配明/暗主题");
  }
  assert.match(source, /--o-group-1:light-dark\(#2563eb,#60a5fa\)/);
  assert.match(source, /--o-group-2:light-dark\(#c2410c,#fdba74\)/);
  assert.doesNotMatch(source, /const TOPOLOGY_PALETTE = \[\s*"var\(--o-brand\)"\s*,\s*"var\(--o-info\)"/);

  const { tree } = renderBoard(view);
  const nodes = findAll(tree, "topology-group-node");
  const nodeColors = new Map(nodes.map((node) => {
    const rect = findByType(node, "rect")[0];
    return [node.props["data-group-id"], rect.props.stroke];
  }));
  const portColors = new Map(findAll(tree, "topology-port").map((node) => {
    const stem = findByType(node, "line").find((line) => line.props.stroke !== "transparent");
    return [node.props["data-group-id"], stem.props.stroke];
  }));
  const legendColors = new Map(findAll(tree, "topology-group-legend")[0].props.children.map((item) => [
    textOfNode(item).replace("组 ", ""), findByAttr(item, "className", "topo-legend-swatch")[0].props.style.background,
  ]));
  for (const groupId of ["1", "2", "3", "4"]) {
    const expected = view.groupColor.get(groupId);
    assert.equal(nodeColors.get(groupId), expected, "左侧节点颜色与映射一致，Group " + groupId);
    assert.equal(portColors.get(groupId), expected, "右侧端口颜色与映射一致，Group " + groupId);
    assert.equal(legendColors.get(groupId), expected, "图例颜色与映射一致，Group " + groupId);
  }
});

test("★★ 全量口径：READY 总数/时间范围/组内单列；组内交叉未读出不冒充 0", () => {
  const P = loadPure();
  const raw = baseRaw();
  raw.devices[0].intraGroupCount = 2;
  raw.devices[1].intraGroupCount = 1;
  const view = P.topologyNormalizeView(raw);
  const s = P.topologySummary(view);
  assert.equal(s.kind, "ready");
  assert.equal(s.headline, "本组网范围内当前组间交叉共 4 条");
  assert.deepEqual(s.notes, []);
  assert.equal(s.intraCount, 3);
  assert.equal(s.coverageText, "覆盖 2/2 台");
  assert.ok(s.timeRangeText.includes("11:00:00") && s.timeRangeText.includes("11:00:05"), "时间范围必须同时覆盖最早与最晚：" + s.timeRangeText);
  assert.ok(s.timeRangeRaw.includes("2026-12-17T11:00:00Z") && s.timeRangeRaw.includes("2026-12-17T11:00:05Z"));
  assert.equal(s.completeFresh, true);

  raw.devices[0].status = "UNAVAILABLE";
  raw.coverage = { eligible: 2, fresh: 1, stale: 0, unavailable: 1, pending: 0 };
  const s2 = P.topologySummary(P.topologyNormalizeView(raw));
  assert.equal(s2.intraCount, null, "有设备不可用时组内合计未知，不得只给部分和");
  assert.ok(s2.notes.some((x) => x.includes("仅已获取设备，覆盖 1/2")));
});

test("★★ 状态口径：未知不是 0；空表 0 只在完整新鲜时出现；部分未知有专门措辞", () => {
  const P = loadPure();
  const summaryOf = (patch) => {
    const raw = { ...baseRaw(), ...patch };
    return P.topologySummary(P.topologyNormalizeView(raw));
  };
  const notImported = P.topologySummary(P.topologyNormalizeView({ state: "NOT_IMPORTED", revision: 0 }));
  assert.equal(notImported.kind, "notImported");
  assert.equal(notImported.headline, "尚未导入组网拓扑");

  const loading = summaryOf({
    state: "LOADING",
    coverage: { eligible: 1, fresh: 0, stale: 0, unavailable: 0, pending: 1 },
    edges: [],
    devices: [{ oxcIp: "192.0.2.10", status: "PENDING", ports: [], arcs: [], intraGroupCount: null }],
  });
  assert.equal(loading.kind, "loading");
  assert.match(loading.headline, /首次读取中/);
  assert.equal(loading.headline.includes("0 条"), false);

  const unavailable = summaryOf({
    state: "UNAVAILABLE",
    coverage: { eligible: 1, fresh: 0, stale: 0, unavailable: 1, pending: 0 },
    edges: [],
    devices: [{ oxcIp: "192.0.2.10", status: "UNAVAILABLE", ports: [], arcs: [], intraGroupCount: null }],
  });
  assert.equal(unavailable.kind, "unavailable");
  assert.equal(unavailable.headline, "暂无可用读数");
  assert.equal(unavailable.headline.includes("0 条"), false);

  const readyEmpty = summaryOf({
    state: "READY",
    coverage: { eligible: 1, fresh: 1, stale: 0, unavailable: 0, pending: 0 },
    edges: [],
    devices: [{ oxcIp: "192.0.2.10", status: "FRESH", ports: [], arcs: [], intraGroupCount: 0 }],
  });
  assert.equal(readyEmpty.headline, "本组网范围内当前组间交叉共 0 条");

  const partialEmpty = summaryOf({
    state: "PARTIAL",
    coverage: { eligible: 2, fresh: 1, stale: 0, unavailable: 1, pending: 0 },
    edges: [],
    devices: [
      { oxcIp: "192.0.2.10", status: "FRESH", ports: [], arcs: [], intraGroupCount: 0 },
      { oxcIp: "192.0.2.11", status: "UNAVAILABLE", ports: [], arcs: [], intraGroupCount: null },
    ],
  });
  assert.equal(partialEmpty.headline, "已获取部分未见组间交叉，其余未知");
  assert.ok(partialEmpty.notes.includes("仅已获取设备，覆盖 1/2"));
});

test("★★ 旧值与缺失同时存在：同时标「含旧值」与「覆盖 X/Y」，旧值贡献取 staleCount", () => {
  const P = loadPure();
  const raw = baseRaw();
  raw.state = "PARTIAL";
  raw.coverage = { eligible: 3, fresh: 1, stale: 1, unavailable: 1, pending: 0 };
  raw.edges = [
    { groupA: "1", groupB: "2", count: 3, staleCount: 1 },
    { groupA: "1", groupB: "3", count: 1, staleCount: 0 },
  ];
  raw.devices.push({
    oxcIp: "192.0.2.12",
    status: "UNAVAILABLE",
    refreshing: false,
    takenAt: "2026-12-17T10:59:00Z",
    errorCode: "timeout",
    ports: [port(30, "1", "192.0.2.24", "LEAF", "400GE1/0/30")],
    arcs: [],
    intraGroupCount: null,
    qualityWarnings: [],
  });
  raw.devices[0].status = "STALE";
  const s = P.topologySummary(P.topologyNormalizeView(raw));
  assert.equal(s.kind, "partial");
  assert.equal(s.headline, "本组网范围内组间交叉共 4 条");
  assert.ok(s.notes.some((n) => n.startsWith("含旧值") && n.includes("1 条")), JSON.stringify(s.notes));
  assert.ok(s.notes.includes("仅已获取设备，覆盖 2/3"), JSON.stringify(s.notes));
  assert.equal(s.completeFresh, false);
});

test("★★ 选中组对：只按端口归属过滤，同一份数据左右可逐条核对、方向不改写", () => {
  const P = loadPure();
  const raw = baseRaw();
  raw.devices.push({
    oxcIp: "192.0.2.12",
    status: "FRESH",
    refreshing: false,
    takenAt: "2026-12-17T11:00:03Z",
    errorCode: null,
    ports: [port(30, "3", "192.0.2.24", "LEAF", "400GE1/0/30")],
    arcs: [],
    intraGroupCount: 0,
    qualityWarnings: [],
  });
  raw.coverage = { eligible: 3, fresh: 3, stale: 0, unavailable: 0, pending: 0 };
  const view = P.topologyNormalizeView(raw);
  const sel = { a: "2", b: "1" }; // 故意交换组顺序
  const edge = P.topologyEdgeFor(view.edges, sel);
  assert.ok(edge !== null);
  assert.equal(edge.count, 3, "显示条数必须取后端 edges 的 count");
  const per = view.devices.map((d) => P.topologyFilterArcs(d, sel));
  assert.deepEqual(per.map((a) => a.length), [2, 1, 0]);
  const sum = per.reduce((n, a) => n + a.length, 0);
  assert.equal(sum, edge.count, "选中组对计数 = 各设备过滤后弧线数之和");

  // 方向保留：A 的 6 → 2 是 ONE_WAY，不因排序或组对归一化而交换
  const aDevice = view.devices.find((d) => d.oxcIp === "192.0.2.10");
  const aSel = P.topologyFilterArcs(aDevice, sel);
  const oneWay = aSel.find((x) => x.crossMode === "ONE_WAY");
  assert.equal(oneWay.src, 6);
  assert.equal(oneWay.dst, 2);
  assert.equal(P.topologyDeviceSummaryText(aDevice, true, aSel.length), "本组对 2 条");
  const bDevice = view.devices.find((d) => d.oxcIp === "192.0.2.11");
  assert.equal(P.topologyDeviceSummaryText(bDevice, true, 1), "本组对 1 条");
  const cDevice = view.devices.find((d) => d.oxcIp === "192.0.2.12");
  assert.equal(P.topologyDeviceSummaryText(cDevice, true, 0), "本组对 0 条");
});

test("★★ 未知值：不可用/等待设备提示未知而非 0；模式/状态 null 显示未知", () => {
  const P = loadPure();
  const dev = { oxcIp: "192.0.2.10", status: "UNAVAILABLE", errorCode: "timeout", arcs: [], ports: [] };
  assert.equal(P.topologyDeviceSummaryText(dev, true, 0), "本组对未知（不可用）");
  assert.equal(P.topologyDeviceSummaryText({ ...dev, status: "PENDING" }, true, 0), "本组对未知（等待首次读取）");
  assert.equal(P.topologyDeviceSummaryText({ ...dev, status: "NOT_APPLICABLE" }, true, 0), "不涉及本视图");
  assert.equal(P.topologyDeviceSummaryText({ ...dev, status: "STALE", arcs: [{}] }, true, 0), "本组对 0 条（含上次读数）");
  const info = P.topologyDeviceInfo(dev);
  assert.equal(info.reason, "读取超时");

  const port1 = port(1, "1", "192.0.2.21", "LEAF", "400GE1/0/17");
  const port5 = port(5, "2", "192.0.2.21", "LEAF", "400GE1/0/18");
  const devices = { oxcIp: "192.0.2.10", takenAt: "2026-12-17T11:00:00Z" };
  const arcText = P.topologyArcText(devices, port1, port5, { crossMode: null, srcDstState: null, dstSrcState: "LINK_DOWN" });
  assert.match(arcText, /模式 未知/);
  assert.match(arcText, /源→宿 未知/);
  assert.match(arcText, /宿→源 LINK_DOWN/);
  assert.match(arcText, /读数 11:00:00/);
  const pt = P.topologyPortText(devices, port1);
  assert.ok(pt.includes("192.0.2.10"));
  assert.ok(pt.includes("PORT-1-1-1"));
  assert.ok(pt.includes("组 1"));
  assert.ok(pt.includes("LEAF"));
  assert.ok(pt.includes("192.0.2.21"));
  assert.ok(pt.includes("400GE1/0/17"));
});

test("★★ 选择保持/重置：版本切换重置；完整时消失才清除；覆盖不足保留并提示", () => {
  const P = loadPure();
  const view = P.topologyNormalizeView(baseRaw());
  const sel = { a: "1", b: "2" };
  const same = P.topologySelectionUpdate("7", sel, view);
  assert.deepEqual(same.selection, sel);
  assert.equal(same.notice, null);

  const switched = P.topologySelectionUpdate("7", sel, { ...view, revision: "8" });
  assert.equal(switched.selection, null);
  assert.equal(switched.changedRevision, true);
  assert.match(switched.notice.text, /组网已切换版本/);

  const rawNoEdge = baseRaw();
  rawNoEdge.edges = rawNoEdge.edges.filter((e) => !(e.groupA === "1" && e.groupB === "2"));
  const completeNoEdge = P.topologyNormalizeView(rawNoEdge);
  const cleared = P.topologySelectionUpdate("7", sel, completeNoEdge);
  assert.equal(cleared.selection, null);
  assert.match(cleared.notice.text, /该组对已无交叉/);
  assert.ok(cleared.notice.text.includes("清除筛选"));

  const rawPartial = baseRaw();
  rawPartial.state = "PARTIAL";
  rawPartial.coverage = { eligible: 3, fresh: 2, stale: 0, unavailable: 1, pending: 0 };
  rawPartial.edges = rawPartial.edges.filter((e) => !(e.groupA === "1" && e.groupB === "2"));
  const partialNoEdge = P.topologyNormalizeView(rawPartial);
  const kept = P.topologySelectionUpdate("7", sel, partialNoEdge);
  assert.deepEqual(kept.selection, sel, "覆盖不足时不得清除筛选");
  assert.match(kept.notice.text, /覆盖不足/);
  assert.equal(kept.notice.text.includes("清除筛选"), false, "不得清除或宣告已消失");

  // 再点同一条边取消，点另一条边切换
  const edge12 = { groupA: "1", groupB: "2" };
  const edge13 = { groupA: "1", groupB: "3" };
  assert.deepEqual(P.topologyNextSelection(null, edge12), { a: "1", b: "2" });
  assert.equal(P.topologyNextSelection({ a: "2", b: "1" }, edge12), null, "点同边（无序）应取消");
  assert.deepEqual(P.topologyNextSelection({ a: "1", b: "2" }, edge13), { a: "1", b: "3" });
});

test("★★ 布局：4 组上/左/右/下；端口不重排；重叠弧错层；按跨度/缩放变化", () => {
  const P = loadPure();
  const raw = baseRaw();
  raw.groups = [{ id: "4" }, { id: "2" }, { id: "1" }, { id: "3" }];
  const view = P.topologyNormalizeView(raw);
  const layout = P.topologyGroupLayout(view);
  assert.deepEqual(layout.map((p) => p.id), ["1", "2", "3", "4"], "组按稳定顺序排布");
  assert.deepEqual(layout.map((p) => [p.x, p.y]), [[260, 56], [82, 182], [438, 182], [260, 308]]);
  const ring = P.topologyGroupLayout({ ...view, groups: [{ id: "1" }, { id: "2" }, { id: "3" }] });
  assert.equal(ring.length, 3);
  assert.deepEqual(ring.map((p) => p.id), ["1", "2", "3"]);
  assert.deepEqual(P.topologyGroupLayout({ ...view, groups: [{ id: "1" }, { id: "2" }, { id: "3" }] }), ring, "环形布局稳定可复现");

  const ports = [1, 2, 5, 6, 9].map((no) => port(no, no < 5 ? "1" : "2", "sw", "LEAF", "p"));
  const arcs = [
    { src: 1, dst: 5, crossMode: "TWO_WAY", srcDstState: "LINK_UP", dstSrcState: "LINK_UP" },
    { src: 2, dst: 6, crossMode: "TWO_WAY", srcDstState: "LINK_UP", dstSrcState: "LINK_UP" },
    { src: 9, dst: 99, crossMode: "TWO_WAY", srcDstState: "LINK_UP", dstSrcState: "LINK_UP" }, // 未映射端点
  ];
  const l1 = P.topologyArcLayout(ports, arcs, 1);
  assert.equal(l1.arcs.length, 2, "缺映射端点的弧线不进入布局");
  assert.notEqual(l1.arcs[0].lane, l1.arcs[1].lane, "区间重叠的弧线必须错层");
  assert.notEqual(l1.arcs[0].path, l1.arcs[1].path);
  assert.deepEqual([...l1.portPos.keys()], ["1", "2", "5", "6", "9"]);
  const cx = ports.map((p) => l1.portPos.get(String(p.no)).x);
  assert.deepEqual(cx, [...cx].sort((a, b) => a - b), "端口 x 随数值升序递增");
  const l2 = P.topologyArcLayout(ports, arcs, 1.5);
  assert.ok(l2.width > l1.width, "放大应增加端口间距/画布宽度");
  const widePorts = [1, 2, 3, 4].map((no) => port(no, no < 3 ? "1" : "2", "s", "LEAF", "p"));
  const longArc = P.topologyArcLayout(widePorts, [{ src: 1, dst: 4 }], 1);
  const shortArc = P.topologyArcLayout(widePorts, [{ src: 1, dst: 2 }], 1);
  assert.ok(longArc.arcs[0].height > shortArc.arcs[0].height, "跨度更大的弧线弧高更高");
});

test("★★ 中心十字计数标签错开且不压节点", () => {
  const raw = baseRaw();
  raw.groups = [{ id: "1" }, { id: "2" }, { id: "3" }, { id: "4" }];
  raw.edges = [
    { groupA: "1", groupB: "4", count: 200, staleCount: 20 },
    { groupA: "2", groupB: "3", count: 705, staleCount: 17 },
    { groupA: "1", groupB: "2", count: 3, staleCount: 0 },
    { groupA: "1", groupB: "3", count: 5, staleCount: 0 },
    { groupA: "2", groupB: "4", count: 4, staleCount: 0 },
    { groupA: "3", groupB: "4", count: 6, staleCount: 0 },
  ];
  const { tree } = renderBoard(raw);
  const edgeNodes = findAll(tree, "topology-group-edge");
  const allBoxes = edgeNodes.map((edge) => {
    const rect = findByType(edge, "rect")[0].props;
    return { x: rect.x, y: rect.y, w: rect.width, h: rect.height };
  });
  const center = edgeNodes.filter((edge) =>
    (edge.props["data-group-a"] === "1" && edge.props["data-group-b"] === "4") ||
    (edge.props["data-group-a"] === "2" && edge.props["data-group-b"] === "3"));
  assert.equal(center.length, 2);
  const boxes = center.map((edge) => {
    const rect = findByType(edge, "rect")[0].props;
    return { x: rect.x, y: rect.y, w: rect.width, h: rect.height };
  });
  const [vertical, horizontal] = boxes;
  assert.equal(vertical.x + vertical.w / 2, 260);
  assert.equal(horizontal.y + horizontal.h / 2, 182);
  assert.ok(vertical.y + vertical.h < 182 && horizontal.x + horizontal.w < 260, "十字交点须留空");
  assert.ok(vertical.x + vertical.w < horizontal.x || horizontal.x + horizontal.w < vertical.x ||
    vertical.y + vertical.h < horizontal.y || horizontal.y + horizontal.h < vertical.y,
  "中心相交的竖/横边计数 pill 不得重叠");
  const nodeBoxes = findAll(tree, "topology-group-node").map((node) => findByType(node, "rect")[0].props);
  for (const box of allBoxes) for (const node of nodeBoxes) {
    const intersects = box.x < node.x + node.width && box.x + box.w > node.x &&
      box.y < node.y + node.height && box.y + box.h > node.y;
    assert.equal(intersects, false, "组对标签不得压住 Group 节点");
  }
  for (let i = 0; i < allBoxes.length; i++) for (let j = i + 1; j < allBoxes.length; j++) {
    const a = allBoxes[i];
    const b = allBoxes[j];
    const intersects = a.x < b.x + b.w && a.x + a.w > b.x && a.y < b.y + b.h && a.y + a.h > b.y;
    assert.equal(intersects, false, "任意两条组对标签不得互撞");
  }
  assert.deepEqual(PureGroupCoords(), [[260, 56], [82, 182], [438, 182], [260, 308]], "避让不改变稳定节点坐标");

  function PureGroupCoords() {
    return loadPure().topologyGroupLayout(loadPure().topologyNormalizeView(raw)).map((p) => [p.x, p.y]);
  }
});

test("★★ 组对边鼠标聚焦无黑框，键盘聚焦保留品牌色焦点提示", () => {
  const { tree } = renderBoard(baseRaw(), { selection: { a: "1", b: "2" } });
  const edge = findAll(tree, "topology-group-edge")[0];
  assert.equal(edge.props["aria-pressed"], "true");
  assert.equal(edge.props.role, "button");
  assert.equal(edge.props.tabIndex, 0, "边继续可键盘聚焦");
  assert.match(source, /\.topo-edge:focus\s*\{\s*outline:none\s*\}/,
    "鼠标聚焦时明确覆盖浏览器默认黑色 outline");
  const ring = findByAttr(edge, "className", "topo-edge-focus")[0];
  assert.equal(ring.props.stroke, "none");
  assert.equal(ring.props.pointerEvents, "none");
  assert.match(source, /\.topo-edge:focus-visible\s*>\s*\.topo-edge-focus\s*\{stroke:var\(--o-brand\)/,
    "键盘 focus-visible 使用品牌色胶囊外圈");
});

test("★★ 高密度弧线分层确定、嵌套与部分重叠可辨且画布高度有上限", () => {
  const P = loadPure();
  const ports = Array.from({ length: 20 }, (_, i) => port(i + 1, i < 10 ? "1" : "2", "sw", "LEAF", "p"));
  const arcs = [
    { src: 1, dst: 20 }, { src: 2, dst: 19 }, { src: 3, dst: 18 }, { src: 4, dst: 17 },
    { src: 5, dst: 16 }, { src: 1, dst: 8 }, { src: 2, dst: 9 }, { src: 3, dst: 10 },
    { src: 8, dst: 15 }, { src: 7, dst: 14 }, { src: 6, dst: 13 }, { src: 4, dst: 12 },
  ];
  const forward = P.topologyArcLayout(ports, arcs, 1);
  const backward = P.topologyArcLayout(ports, arcs.slice().reverse(), 1);
  const byEdge = (layout) => new Map(layout.arcs.map((a) => [String(a.arc.src) + ":" + String(a.arc.dst), [a.lane, a.height]]));
  assert.deepEqual(byEdge(forward), byEdge(backward), "层级不应随后端弧线数组顺序改变");
  const heights = arcs.slice(0, 5).map((arc) => byEdge(forward).get(String(arc.src) + ":" + String(arc.dst))[1]);
  assert.ok(heights.slice(1).every((h, i) => heights[i] - h >= 12), "嵌套外弧应高出内弧至少 12px");
  const overlapHeights = arcs.slice(5, 8).map((arc) => byEdge(forward).get(String(arc.src) + ":" + String(arc.dst))[1]);
  assert.equal(new Set(overlapHeights).size, 3, "长短接近的部分重叠弧线也应错层");
  const dense = P.topologyArcLayout(Array.from({ length: 80 }, (_, i) => ({ no: i + 1 })),
    Array.from({ length: 40 }, (_, i) => ({ src: i + 1, dst: 80 - i })), 1);
  assert.equal(new Set(dense.arcs.map((a) => a.height)).size, 40, "不可把超出上限的弧全叠在上限");
  assert.ok(dense.height <= 326);
  assert.ok(forward.arcs.every((arc) => arc.height <= 252), "弧高受约束");
  assert.ok(forward.height <= 326, "密集弧线不得无限拉高面板");
  assert.equal(forward.baselineY, 28 + Math.max(...forward.arcs.map((arc) => arc.height)), "端口基线由最大弧高统一确定");
  assert.deepEqual([...forward.portPos.keys()], ports.map((p) => String(p.no)), "布局不重排端口位置");
});

test("★ 信封解析：成功/后端错误/宿主错误/坏形状都能区分", () => {
  const P = loadPure();
  const ok = P.topologyViewEnvelope({ ok: true, status: 200, body: { ok: true, response: baseRaw() } });
  assert.equal(ok.kind, "ok");
  assert.equal(ok.view.revision, "7");

  const notImported = P.topologyViewEnvelope({ ok: true, status: 200, body: { ok: true, response: { state: "NOT_IMPORTED", revision: 0 } } });
  assert.equal(notImported.kind, "ok");
  assert.equal(notImported.view.state, "NOT_IMPORTED");

  const upstreamErr = P.topologyViewEnvelope({
    ok: false,
    status: 409,
    body: { ok: false, upstreamStatus: 409, response: { code: "topology_not_imported", message: "无拓扑" } },
  });
  assert.equal(upstreamErr.kind, "error");
  assert.equal(upstreamErr.code, "topology_not_imported");
  assert.equal(upstreamErr.message, "无拓扑");

  const hostErr = P.topologyViewEnvelope({ ok: false, status: 503, body: { ok: false, error: { code: "TOKEN_UNREADABLE", message: "取不到令牌" } } });
  assert.equal(hostErr.kind, "error");
  assert.equal(hostErr.code, "TOKEN_UNREADABLE");

  const badShape = P.topologyViewEnvelope({ ok: true, status: 200, body: { ok: true, response: [] } });
  assert.equal(badShape.kind, "error");

  const refresh = P.topologyRefreshEnvelope({
    ok: true,
    status: 202,
    body: { ok: true, response: { revision: 7, refreshId: "r-42", accepted: true, coalesced: true } },
  });
  assert.deepEqual(refresh, { kind: "ok", revision: "7", refreshId: "r-42", accepted: true, coalesced: true });
  const refreshErr = P.topologyRefreshEnvelope({
    ok: false,
    status: 409,
    body: { ok: false, response: { error: "topology_not_imported", message: "还没有组网" } },
  });
  assert.equal(refreshErr.kind, "error");
  assert.equal(refreshErr.code, "topology_not_imported");
});

// ===========================================================================
// ⑤ 渲染与交互：左右一致、筛选、状态、可访问性、不泄露完整拓扑
// ===========================================================================

function renderBoard(rawOrView, opts = {}) {
  const P = loadPure();
  const C = loadClient();
  const view = rawOrView.state && rawOrView.devices && !rawOrView.groups && !rawOrView.edges
    ? P.topologyNormalizeView(rawOrView)
    : (rawOrView.groups && rawOrView.groupColor ? rawOrView : P.topologyNormalizeView(rawOrView));
  const summary = P.topologySummary(view);
  const handlers = { select: [], clear: 0, refresh: 0, zoomIn: 0, zoomOut: 0 };
  const tree = expand(jsx(C.TopologyBoard, {
    view,
    summary,
    selection: opts.selection ?? null,
    zoom: opts.zoom ?? 1,
    notice: opts.notice ?? null,
    waiting: opts.waiting ?? false,
    manualBusy: opts.manualBusy ?? false,
    manualNote: opts.manualNote ?? null,
    onSelect: (edge) => handlers.select.push(edge),
    onClear: () => { handlers.clear += 1; },
    onRefresh: () => { handlers.refresh += 1; },
    onZoomIn: () => { handlers.zoomIn += 1; },
    onZoomOut: () => { handlers.zoomOut += 1; },
  }));
  return { C, P, view, summary, tree, handlers };
}

test("★★★ 默认全览：顶部版本/覆盖率/时间范围、组对计数、设备卡与弧线明细一致", () => {
  const { tree } = renderBoard(baseRaw());
  const text = textOfNode(tree);
  for (const expected of [
    "组网版本 7",
    "覆盖 2/2 台",
    "最近读数时间范围",
    "手动更新",
    "本组网范围内当前组间交叉共 4 条",
    "全部交叉",
    "组内交叉 0 条",
    "组 1",
    "组 2",
    "组 3",
    "192.0.2.10",
    "192.0.2.11",
    "范围内交叉 2 条",
    "OCS",
  ]) {
    assert.ok(text.includes(expected), "缺少可见文案：" + expected + "\n实际文本：" + text.slice(0, 800));
  }
  assert.equal(text.includes("OXC"), false, "用户可见组网视图文案不得残留 OXC：" + text);

  const groupEdges = findAll(tree, "topology-group-edge");
  assert.equal(groupEdges.length, 2, "只画非零组对（示例两条非零边；0 条不画）");
  const edgeLabels = groupEdges.map((n) => textOfNode(n));
  assert.ok(edgeLabels[0].includes("3"), "G1-G2 计数取后端 3：" + edgeLabels[0]);
  assert.ok(edgeLabels[1].includes("1"), "G1-G3 计数取后端 1：" + edgeLabels[1]);
  for (const g of groupEdges) {
    assert.equal(g.props.tabIndex, 0, "组对边必须可键盘聚焦");
    assert.equal(g.props.role, "button");
    assert.match(g.props["aria-label"], /交叉 \d+ 条/);
  }
  const groupNodes = findAll(tree, "topology-group-node");
  assert.equal(groupNodes.length, 3);

  const devices = findAll(tree, "topology-device");
  assert.equal(devices.length, 2);
  assert.equal(devices[0].props["data-oxc-ip"], "192.0.2.10", "设备按 IP 稳定排列");
  assert.equal(devices[1].props["data-oxc-ip"], "192.0.2.11");
  assert.equal(devices[0].props["data-status"], "FRESH");

  const ports = findAll(tree, "topology-port");
  assert.equal(ports.length, 8);
  const aPorts = findAll(devices[0], "topology-port").map((p) => p.props["data-port-no"]);
  assert.deepEqual(aPorts, ["1", "2", "5", "6"], "端口按数值升序且不重排");
  for (const p of ports) {
    assert.equal(p.props.tabIndex, 0, "端口可聚焦");
    const label = p.props["aria-label"];
    assert.match(label, /PORT-1-1-/);
    assert.match(label, /组 \d/);
    assert.match(label, /LEAF|SPINE/);
    assert.match(label, /OCS 192\.0\.2\./);
  }
  const arcs = findAll(tree, "topology-arc");
  assert.equal(arcs.length, 4);
  const aArc = findAll(devices[0], "topology-arc");
  const oneWay = aArc.find((a) => a.props["data-cross-mode"] === "ONE_WAY");
  assert.ok(oneWay !== undefined, "ONE_WAY 弧线保留模式");
  assert.equal(oneWay.props["data-src"], "6");
  assert.equal(oneWay.props["data-dst"], "2");
  const paths = findByType(oneWay, "path");
  assert.ok(paths.some((p) => typeof p.props.markerEnd === "string" && p.props.markerEnd.startsWith("url(#")), "单向弧线必须有箭头 marker");
  const twoWay = aArc.find((a) => a.props["data-cross-mode"] === "TWO_WAY");
  for (const a of findByType(twoWay, "path")) assert.equal(a.props.markerEnd, undefined, "非单向不画方向箭头");
  for (const a of arcs) assert.equal(a.props.tabIndex, 0, "弧线可聚焦");

  const detailRows = findAll(tree, "topology-arc-row");
  assert.equal(detailRows.length, 4, "可访问明细逐条列全部弧线");
  assert.ok(textOfNode(detailRows[0]).includes("TWO_WAY"));
  assert.equal(findAll(tree, "topology-arc-table").length, 2);
  assert.equal(findAll(tree, "topology-lane-scroll")[0].props.tabIndex, 0, "端口画布可键盘横向滚动");
});

test("★★★ 选中组对：左右同意图、只画命中弧线、命中端口突出其余淡化、0 条与未知分开", () => {
  const raw = baseRaw();
  raw.devices.push(
    {
      oxcIp: "192.0.2.12",
      status: "FRESH",
      refreshing: false,
      takenAt: "2026-12-17T11:00:03Z",
      errorCode: null,
      ports: [port(30, "3", "192.0.2.24", "LEAF", "400GE1/0/30")],
      arcs: [],
      intraGroupCount: 0,
      qualityWarnings: [],
    },
    {
      oxcIp: "192.0.2.13",
      status: "UNAVAILABLE",
      refreshing: false,
      takenAt: "2026-12-17T10:59:00Z",
      errorCode: "timeout",
      ports: [port(40, "1", "192.0.2.24", "LEAF", "400GE1/0/40")],
      arcs: [{ src: 40, dst: 1, crossMode: "TWO_WAY", srcDstState: "LINK_UP", dstSrcState: "LINK_UP" }],
      intraGroupCount: null,
      qualityWarnings: [],
    },
  );
  raw.coverage = { eligible: 4, fresh: 3, stale: 0, unavailable: 1, pending: 0 };
  raw.state = "PARTIAL";
  const { tree, handlers } = renderBoard(raw, { selection: { a: "2", b: "1" } });
  const text = textOfNode(tree);
  assert.ok(text.includes("组 2–组 1 · 3 条"), "筛选提示显示后端 count：" + text.slice(0, 500));
  assert.ok(text.includes("清除筛选"));
  assert.ok(text.includes("本组对 0 条"), "无命中的可用设备提示 0 条");
  assert.ok(text.includes("本组对未知（不可用）"), "不可用设备提示未知，不是 0 条");
  assert.ok(text.includes("读取超时"), "不可用原因可见");
  assert.ok(text.includes("最后成功"));

  const arcs = findAll(tree, "topology-arc");
  assert.equal(arcs.length, 3, "只画所选组对的 3 条弧线（不可用设备的旧弧线不展示）");
  const devices = findAll(tree, "topology-device");
  const aCard = devices.find((d) => d.props["data-oxc-ip"] === "192.0.2.10");
  const bCard = devices.find((d) => d.props["data-oxc-ip"] === "192.0.2.11");
  const cCard = devices.find((d) => d.props["data-oxc-ip"] === "192.0.2.12");
  const dCard = devices.find((d) => d.props["data-oxc-ip"] === "192.0.2.13");
  assert.equal(findAll(aCard, "topology-arc").length, 2);
  assert.equal(findAll(bCard, "topology-arc").length, 1);
  assert.equal(findAll(cCard, "topology-arc").length, 0);
  assert.equal(findAll(dCard, "topology-arc").length, 0, "不可用设备的旧弧线不得展示");
  assert.ok(textOfNode(cCard).includes("本组对 0 条"));
  const dText = textOfNode(dCard);
  assert.ok(dText.includes("暂无可用读数，无弧线明细"));
  assert.equal(dText.includes("本组对 0 条"), false, "不可用设备不得被说成 0 条");

  // 命中端口不淡化、其余端口淡化（位置不动）
  const aPorts = findAll(aCard, "topology-port");
  assert.deepEqual(aPorts.map((p) => p.props["data-port-no"]), ["1", "2", "5", "6"], "筛选不重排端口");
  for (const p of aPorts) assert.equal(p.props.style.opacity, 1, "选中组对两条弧线的端点都应突出");
  const bPorts = findAll(bCard, "topology-port");
  const before = findAll(renderBoard(raw).tree, "topology-device").find((d) => d.props["data-oxc-ip"] === "192.0.2.11");
  assert.equal(findAll(bCard, "topology-device-svg")[0].props.height, findAll(before, "topology-device-svg")[0].props.height);
  const firstPath = (card) => findByType(findAll(card, "topology-arc")[0], "path")[0].props.d;
  assert.equal(firstPath(bCard), firstPath(before), "筛选不改变保留弧线的路径与端口基线");
  const bPort1 = bPorts.find((p) => p.props["data-port-no"] === "1");
  const bPort9 = bPorts.find((p) => p.props["data-port-no"] === "9");
  assert.equal(bPort1.props.style.opacity, 1, "命中端点突出");
  assert.equal(bPort9.props.style.opacity, 0.4, "未命中端口淡化但仍在原位");

  // 左图边高亮且节点/数字保持；明细与筛选一致
  const gEdges = findAll(tree, "topology-group-edge");
  const selectedEdges = gEdges.filter((e) => e.props["data-selected"] === "true");
  assert.equal(selectedEdges.length, 1);
  assert.equal(selectedEdges[0].props["data-group-a"], "1");
  assert.equal(selectedEdges[0].props["data-group-b"], "2");
  assert.equal(findAll(tree, "topology-group-node").length, 3, "节点坐标保持");
  const rows = findAll(tree, "topology-arc-row");
  assert.equal(rows.length, 3, "明细与筛选一致（3 条）");
  assert.ok(textOfNode(rows[0]).includes("组 1") && textOfNode(rows[0]).includes("组 2"));
  // 不可用设备没有明细表但仍有说明
  assert.equal(findAll(dCard, "topology-arc-table").length, 0);

  // 交互回调：点边、回车/空格选边；清除按钮
  const firstEdge = gEdges[0];
  let stopped = false;
  firstEdge.props.onClick({ stopPropagation() { stopped = true; } });
  assert.equal(handlers.select.length, 1);
  assert.equal(stopped, true);
  firstEdge.props.onKeyDown({ key: "Enter", preventDefault() {}, stopPropagation() {} });
  firstEdge.props.onKeyDown({ key: " ", preventDefault() {}, stopPropagation() {} });
  assert.equal(handlers.select.length, 3);
  const clearBtn = findAll(tree, "topology-clear-filter")[0];
  assert.ok(clearBtn !== undefined);
  clearBtn.props.onClick();
  assert.equal(handlers.clear, 1);
});

test("★★ 旧值/降级：STALE 弧线虚线并标含上次读数；PENDING/未导入不伪造 0；NOT_APPLICABLE 简述", () => {
  const raw = baseRaw();
  raw.state = "PARTIAL";
  raw.coverage = { eligible: 2, fresh: 1, stale: 1, unavailable: 0, pending: 0 };
  raw.devices[0].status = "STALE";
  raw.devices[0].intraGroupCount = 1;
  raw.edges = [{ groupA: "1", groupB: "2", count: 3, staleCount: 1 }];
  raw.devices.push({
    oxcIp: "192.0.2.14",
    status: "NOT_APPLICABLE",
    refreshing: false,
    takenAt: null,
    errorCode: null,
    ports: [],
    arcs: [],
    intraGroupCount: 0,
    qualityWarnings: [],
  });
  // NOT_APPLICABLE 不纳入覆盖率分母；这里 2 台有数据（一旧一新）
  const { tree } = renderBoard(raw);
  const text = textOfNode(tree);
  assert.ok(text.includes("含旧值"), "顶部明确标含旧值");
  assert.ok(text.includes("覆盖 2/2"), "覆盖率显示已获取/有映射设备");
  const staleCard = findAll(tree, "topology-device").find((d) => d.props["data-oxc-ip"] === "192.0.2.11");
  assert.ok(textOfNode(staleCard).includes("含上次读数"));
  assert.ok(textOfNode(staleCard).includes("旧值"));
  for (const arc of findAll(staleCard, "topology-arc")) {
    const visible = findByType(arc, "path").find((p) => p.props.pointerEvents === "none");
    assert.equal(visible.props.strokeDasharray, "5 4", "旧值弧线用虚线");
  }
  const naCard = findAll(tree, "topology-device").find((d) => d.props["data-oxc-ip"] === "192.0.2.14");
  const naText = textOfNode(naCard);
  assert.ok(naText.includes("不涉及本视图"));
  assert.ok(naText.includes("没有有效映射"));
  assert.equal(findAll(naCard, "topology-lane-scroll").length, 0);
  assert.equal(findAll(naCard, "topology-arc").length, 0);
});

test("★ 未导入/等待/全不可用：空态文案各不相同，未知不显示 0 条", () => {
  const notImported = renderBoard({ state: "NOT_IMPORTED", revision: 0 });
  const t1 = textOfNode(notImported.tree);
  assert.ok(t1.includes("尚未导入组网拓扑"));
  assert.ok(t1.includes("等待上游推送完整组网面数据") || t1.includes("等待上游推送完整组网参数面数据"));
  assert.equal(t1.includes("共 0 条"), false);
  assert.equal(findAll(notImported.tree, "topology-groups-svg").length, 0);

  const loadingRaw = {
    ...baseRaw(),
    state: "LOADING",
    coverage: { eligible: 1, fresh: 0, stale: 0, unavailable: 0, pending: 1 },
    edges: [],
    devices: [{
      oxcIp: "192.0.2.10",
      status: "PENDING",
      refreshing: true,
      takenAt: null,
      errorCode: null,
      ports: [port(1, "1", "192.0.2.21", "LEAF", "400GE1/0/17")],
      arcs: [],
      intraGroupCount: null,
      qualityWarnings: [],
    }],
  };
  const loading = renderBoard(loadingRaw);
  const t2 = textOfNode(loading.tree);
  assert.ok(t2.includes("首次读取中，暂未有可用读数"));
  assert.ok(t2.includes("等待首次读取"));
  assert.ok(t2.includes("交叉数未知（等待首次读取）"));
  assert.ok(t2.includes("刷新中"));
  assert.equal(findAll(loading.tree, "topology-arc").length, 0, "PENDING 不绘制弧线");
  assert.equal(t2.includes("0 条"), false);

  const unavailableRaw = {
    ...loadingRaw,
    state: "UNAVAILABLE",
    coverage: { eligible: 1, fresh: 0, stale: 0, unavailable: 1, pending: 0 },
    devices: [{ ...loadingRaw.devices[0], status: "UNAVAILABLE", refreshing: false, errorCode: "not_managed", takenAt: null }],
  };
  const unavailable = renderBoard(unavailableRaw, { selection: { a: "1", b: "2" } });
  const t3 = textOfNode(unavailable.tree);
  assert.ok(t3.includes("暂无可用读数"));
  assert.ok(t3.includes("设备未纳管"));
  assert.ok(t3.includes("本组对未知（不可用）"));
  assert.equal(t3.includes("0 条"), false, "全不可用时任何地方都不得说 0 条");
});

test("★ 手动刷新/缩放 UI 与安全：按钮存在、禁用态、无原始拓扑 JSON/日志", () => {
  const { tree, handlers } = renderBoard(baseRaw(), { waiting: true, manualNote: { tone: "info", text: "已受理手动更新，正在等待设备读数…" } });
  const text = textOfNode(tree);
  assert.ok(text.includes("刷新中"));
  assert.ok(text.includes("已受理手动更新"));
  const refreshBtn = findAll(tree, "topology-refresh")[0];
  assert.equal(refreshBtn.props.disabled, true, "等待手动刷新期间按钮禁用");
  const label = textOfNode(refreshBtn);
  assert.ok(label.includes("刷新中…"));

  // 普通态按钮可点并触发回调；缩放按钮回调
  const normal = renderBoard(baseRaw());
  const normalRefresh = findAll(normal.tree, "topology-refresh")[0];
  assert.equal(normalRefresh.props.disabled, false);
  normalRefresh.props.onClick();
  assert.equal(normal.handlers.refresh, 1);
  findAll(normal.tree, "topology-zoom-in")[0].props.onClick();
  findAll(normal.tree, "topology-zoom-out")[0].props.onClick();
  assert.equal(normal.handlers.zoomIn, 1);
  assert.equal(normal.handlers.zoomOut, 1);

  // 不输出完整拓扑/敏感字段：定义块与渲染树里没有原始 JSON / 原始字段名 / 控制台函数
  const begin = source.indexOf("/** @oecm-topology-view:begin */");
  const end = source.indexOf("const TOPOLOGY_ZOOM_MIN");
  const topoBlock = source.slice(begin, end);
  assert.equal(/console\./.test(topoBlock), false, "组网视图代码不得向控制台输出拓扑/调试");
  assert.equal(/JSON\.stringify/.test(topoBlock), false, "不得把原始拓扑序列化进 DOM/日志");
  assert.equal(topoBlock.includes("dangerouslySetInnerHTML"), false);
  const visible = textOfNode(normal.tree);
  for (const rawField of ["instanceId", "snapshotSeq", "oxcIp", "srcDstState", "qualityWarnings", "\"state\""]) {
    assert.equal(visible.includes(rawField), false, "可见文本不得包含原始拓扑字段名：" + rawField);
  }
  assert.equal(visible.includes("boot-12"), false);
});

test("★★ 入口/路由/轮询源码契约：设备清单有独立组网视图入口；10s 缓存、可见即读、手动 1s 等待与 35s 恢复", () => {
  const C = loadClient();
  assert.equal(C.ROUTES.TOPOLOGY_VIEW, "oecm/network/topology/view");
  assert.equal(C.ROUTES.TOPOLOGY_REFRESH, "oecm/network/topology/refresh");
  // 独立入口仍与单设备交叉页签并存
  assert.ok(source.includes('"data-oecm-spike": "open-topology"'), "设备清单缺少组网视图入口");
  assert.ok(source.includes("onOpenTopology"), "路由器未接组网视图入口");
  assert.ok(source.includes('view.name === "topology"'), "缺少独立 topology 视图路由");
  assert.ok(source.includes("function CrossLinksTab("), "单设备交叉查询入口必须保留");
  assert.ok(source.includes('["cross", "交叉"]'), "单设备交叉页签必须保留");

  // TopologyPage 实现：只读 GET + 手动 POST {}；10s 常规、1s 等待、35s 恢复；可见即读；无 setInterval
  const start = source.indexOf("function TopologyPage(props) {");
  const end = source.indexOf("function apply(ctx) {", start);
  const page = source.slice(start, end > start ? end : start + 40000);
  assert.ok(page.includes("ROUTES.TOPOLOGY_VIEW"), "页面未打视图路由");
  assert.ok(page.includes("ROUTES.TOPOLOGY_REFRESH"), "页面未打手动刷新路由");
  assert.ok(page.includes('method: "POST", body: {}'), "手动刷新必须 POST 空对象");
  assert.ok(page.includes("visibilitychange"), "页面可见时必须立即读缓存");
  assert.ok(page.includes("35000"), "手动等待 35 秒后应恢复常规周期");
  assert.ok(page.includes("1000"), "手动等待期间应每 1 秒读缓存");
  assert.ok(page.includes("refreshIntervalSec") && page.includes(": 10"), "常规周期缺省 10 秒");
  assert.equal(page.includes("setInterval"), false, "不得叠多个 setInterval 轮询造成重复请求");
  assert.ok(page.includes('e.key === "Escape"'), "Esc 清除筛选");
  assert.deepEqual(source.match(/["']\/api\/[A-Za-z0-9/_-]+/g) ?? [], [], "浏览器半边不得出现上游 /api/ 路径字面量（令牌只在宿主）");
});

test("★ 设备卡可聚焦端口/弧线在聚焦时展示端口/弧线详情（交互 props 存在）", () => {
  const { tree } = renderBoard(baseRaw());
  const port = findAll(tree, "topology-port")[0];
  assert.equal(typeof port.props.onFocus, "function");
  assert.equal(typeof port.props.onBlur, "function");
  assert.equal(typeof port.props.onMouseEnter, "function");
  const label = port.props["aria-label"];
  assert.ok(label.includes("PORT-1-1-"));
  assert.ok(Array.isArray(port.props.children), "端口节点应包含图形与标签子元素");
  const arc = findAll(tree, "topology-arc")[0];
  assert.equal(typeof arc.props.onFocus, "function");
  assert.equal(typeof arc.props.onMouseEnter, "function");
  assert.match(arc.props["aria-label"], /模式 (TWO_WAY|ONE_WAY|未知)/);
  assert.match(arc.props["aria-label"], /读数 /);
});
