/*
 * OECM — P6 面板：凭据「**先测后写**」的**行为**测试（t92）
 *
 * ============================================================================
 * 【这张网要防的是什么】
 * 需求原话：「创建设备时，需要用用户提供的凭证进行连接测试，测试成功可通才能继续」。
 * 它有三条性质，**静态看写法是看不出来的**，只能真的把向导跑到第 ④ 步、按按钮、看结果：
 *   ① 没测过 / 测挂了 ⇒「完成（写入凭据）」必须是禁用的；
 *   ② 测过了 ⇒ 可以点；**但改过用户名/口令之后必须重新禁用**（否则就是"拿 A 测的通过去写 B"）；
 *   ③ 四个 422 code 要显示**四句不同的话**（把它们塌成一句"验证失败"，等于把
 *      "停手查中间人"与"改口令再试"这两个**相反**的动作指成同一个）。
 *
 * 【为什么是"跑组件"而不是"看源码"】
 * `device-shape.test.mjs` 那一组是静态绊线（改法看得见）；本文件把**随包发出去的
 * 那份 `src/client.js`** 装进一个迷你 React 里真的渲染、真的派发 onChange/onClick、
 * 真的让它走完 fetch 回执 ⇒ 断言的是**行为**，不是写法。
 * ⚠️ 诚实边界：迷你 React 不实现"disabled 的元素不派发点击"这件事 —— 所以
 *    "点不动"在这里断言的是 `disabled === true` 那个位（真浏览器里 React 依据它拦点击）。
 * ⚠️ 替身只覆盖这个组件用到的四样：react / react/jsx-runtime / 按钮原语 / fetch。
 *    用到别的模块会**大声抛错**（不是静默跳过）。
 * ============================================================================
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(here, "..", "src", "client.js"), "utf8");

const PRIMITIVES = "@deepseek-ai/dsh-client-ui-primitives";

/** JSX 元素（`jsx`/`jsxs` 的产物）：本测试只走这棵树，不需要 reconciler。 */
function jsx(type, props, key) {
  return { type: type, props: props ?? {}, key: key };
}

/**
 * 把 `src/client.js` 装进一个**迷你 React**（只实现这个组件真正用到的东西）。
 *
 * ⚠️ 作者态源码就是随包发出去的那份（`lib/client.js` 由它逐字复现）⇒ 这里跑的
 *    不是"抄一遍的实现"，而是本体。
 * ★ `useEffect` 是**真的会跑**的：向导进入第 ② 步时靠它自动取指纹，
 *   所以这一层必须把 effect 排进队列、在提交之后执行，并在它 setState 之后再渲染一轮
 *   （直到没有新的 effect）—— 否则"自动取指纹"在这张网里根本不会发生。
 */
function loadWizard() {
  let hooks = [];
  let cursor = 0;
  /** 本轮渲染新登记 / 依赖变了的 effect 槽位（按 hook 下标）。 */
  let pending = [];
  const sameDeps = function (a, b) {
    if (a === undefined || b === undefined) return false;
    if (a.length !== b.length) return false;
    for (let i = 0; i < a.length; i += 1) if (!Object.is(a[i], b[i])) return false;
    return true;
  };
  const React = {
    useState: function (init) {
      const i = cursor++;
      if (!(i in hooks)) hooks[i] = typeof init === "function" ? init() : init;
      return [hooks[i], function (next) { hooks[i] = typeof next === "function" ? next(hooks[i]) : next; }];
    },
    useRef: function (init) { const i = cursor++; if (!(i in hooks)) hooks[i] = { current: init }; return hooks[i]; },
    useEffect: function (fn, deps) {
      const i = cursor++;
      const prev = hooks[i];
      if (prev === undefined || !sameDeps(prev.deps, deps)) {
        hooks[i] = { deps: deps ?? [], fn: fn };
        pending.push(i);
      }
    },
    useCallback: function (f) { return f; },
    useMemo: function (f) { return f(); },
    // 顶层有一处 `require("react").memo(CheckItem)`（折叠项包一层）——替身直接原样返回即可
    memo: function (c) { return c; },
    forwardRef: function (c) { return c; },
  };
  const requireStub = function (id) {
    if (id === "react") return React;
    if (id === "react/jsx-runtime") return { jsx: jsx, jsxs: jsx, Fragment: "Fragment" };
    if (id === PRIMITIVES) return { Button: function Button(props) { return jsx("button", props); } };
    throw new Error("测试替身没有准备这个模块（用到新依赖了？）：" + id);
  };
  const exportsObj = {};
  const factory = new Function(
    "require",
    "exports",
    "module",
    source + "\nreturn { AddDeviceWizard: AddDeviceWizard, ROUTES: ROUTES };",
  );
  const mod = factory(requireStub, exportsObj, { exports: exportsObj });
  return {
    AddDeviceWizard: mod.AddDeviceWizard,
    ROUTES: mod.ROUTES,
    /**
     * 重渲一次（迷你 React 的整棵渲染 = 再调用一次组件函数）。
     * ⚠️ effect 在"提交"之后跑；它 setState 就再渲染一轮 —— 直到没有新 effect。
     *    这样 `render()` 返回的树是"effect 跑过之后"的那一棵（自动取指纹的忙态/结果都在里面）。
     */
    render: function (props) {
      for (let guard = 0; guard < 50; guard += 1) {
        cursor = 0;
        pending = [];
        const tree = mod.AddDeviceWizard(props ?? {});
        if (pending.length === 0) return tree;
        const run = pending;
        for (const i of run) hooks[i].fn();
      }
      throw new Error("effect 没有收敛：渲染 50 轮之后仍有新 effect（一直在 setState？）");
    },
  };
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
function find(node, name) {
  const all = findAll(node, name);
  assert.ok(all.length > 0, "渲染树里找不到 data-oecm-spike=" + name + "（属性被改名/那一格被删了？）");
  return all[0];
}
/**
 * 按 `slot` 找**子组件元素**（WizNote / HelpDot 这类：迷你 React 不渲染它们，
 * 所以它们身上还没有 `data-oecm-spike`；slot 是喂给它们的那个值）。
 */
function findBySlot(node, slot, out) {
  const acc = out ?? [];
  if (node === null || node === undefined || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const child of node) findBySlot(child, slot, acc); return acc; }
  if (node.props && node.props.slot === slot) acc.push(node);
  if (node.props && node.props.children !== undefined) findBySlot(node.props.children, slot, acc);
  return acc;
}
/** 树里所有对象属性中的字符串（用来证明口令**没有**上屏）。 */
function allStrings(node, out) {
  const acc = out ?? [];
  if (typeof node === "string") { acc.push(node); return acc; }
  if (node === null || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const child of node) allStrings(child, acc); return acc; }
  for (const value of Object.values(node.props ?? {})) allStrings(value, acc);
  return acc;
}

/**
 * 造一个按路径分派的 fetch 替身（`callJson` 只用 `res.json()`；值可以是回执，也可以是返回回执的函数）。
 * ★ 支持两种查找：完整路径（含 `?`）优先，其次去掉查询串的基础路径 —— 同一条
 *   `oecm/devices` 上的 POST（创建）与 DELETE（补偿）靠回调收到的 `call.method` 区分。
 */
function fetchStub(routes) {
  const seen = [];
  const stub = async function (path, init) {
    const call = { path: String(path), method: (init && init.method) ?? "GET", body: init && init.body };
    seen.push(call);
    const key = String(path);
    const raw = routes[key] ?? routes[key.split("?")[0]];
    if (raw === undefined) throw new Error("测试替身没有准备这条路由：" + String(path));
    const hit = typeof raw === "function" ? raw(call) : raw;
    return { ok: hit.status >= 200 && hit.status < 300, status: hit.status, json: async () => hit.body };
  };
  stub.seen = seen;
  return stub;
}

const ok = (response) => ({ status: 200, body: { ok: true, upstreamStatus: 200, from: "stub", response: response } });
const fail = (status, response) => ({ status: status, body: { ok: false, upstreamStatus: status, from: "stub", response: response } });

/**
 * 基准回执：第 ① 步**不发请求**；第 ② 步打无状态取指纹；第 ③ 步打无状态凭据测试。
 * ★ `oecm/devices` 同时承载 POST（最后一步创建）与 DELETE（补偿撤销），由回调按 method 分派。
 */
function baseRoutes() {
  return {
    "oecm/devices/trust/probe-host": ok({
      host: "10.1.2.9", port: "830", algorithm: "ssh-ed25519",
      fingerprint: "SHA256:AbCdEfGh", short: "Ab:CD",
      trusted: false, reason: "未知主机（当前策略不接受这份密钥）", knownHostsLine: "PORT9 ssh-ed25519 AAAA",
      seenAt: "2026-10-15T09:00:00Z",
    }),
    "oecm/devices": function (call) {
      if (call.method === "DELETE") return ok({ id: "PORT9", deleted: "true", credentialRemaining: "false" });
      return ok({ id: "PORT9", state: "CONFIRMED" });
    },
    "oecm/devices/credentials": ok({ id: "PORT9", key: "PORT9", username_len: "6", password_len: "12", stored: "true" }),
  };
}

const flush = () => new Promise(function (resolve) { setTimeout(resolve, 0); });

/** 取指纹那条路由被调用了几次（"进入第 ② 步自动取指纹恰好一次"就靠它计数）。 */
function probeCalls(stub) {
  return stub.seen.filter((s) => s.path === "oecm/devices/trust/probe-host").length;
}

/**
 * 把向导从第 ① 步推到第 ③ 步（每一步都点按钮、等回执、重渲）。
 * ★ 第 ② 步**没有**"取指纹"按钮了：进入这一页时 effect 自动发一次请求，
 *   所以这里只 `render()`（effect 会跑）再 `flush()` 等回执 —— 不点任何探针按钮。
 */
async function driveToStep3(h) {
  let tree = h.render();
  find(tree, "wizard-id").props.onChange({ target: { value: "PORT9" } });
  find(tree, "wizard-host").props.onChange({ target: { value: "10.1.2.9" } });
  find(tree, "wizard-port").props.onChange({ target: { value: "830" } });
  tree = h.render();
  find(tree, "wizard-next-1").props.onClick(); // 只做本地校验：同步进第 ② 步
  tree = h.render(); // 这一下 render 里的 effect 会自动取指纹（发出请求）
  assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "2", "第 ① 步没有走到第 ② 步（本地校验失败？）");
  await flush(); // 等指纹回来
  tree = h.render();
  find(tree, "wizard-ack").props.onChange({ target: { checked: true } });
  tree = h.render();
  find(tree, "wizard-next-2").props.onClick(); // 指纹只带到下一步（不发确认请求）
  tree = h.render();
  assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "3", "第 ② 步没有走到第 ③ 步");
  return tree;
}

/** 在第 ③ 步填一份凭据（两个字段各触发一次 onChange，就像人在打字）。 */
function typeCredential(h, tree, username, password) {
  find(tree, "wizard-username").props.onChange({ target: { value: username } });
  find(tree, "wizard-password").props.onChange({ target: { value: password } });
  return h.render();
}

/** 每个用例都自己装/卸 fetch，避免互相污染。 */
async function withFetch(routes, body) {
  const orig = globalThis.fetch;
  const stub = fetchStub(routes);
  globalThis.fetch = stub;
  try {
    return await body(stub);
  } finally {
    globalThis.fetch = orig;
  }
}

test("★★ 行为：测试通过之前「完成（写入凭据）」是禁用的；通过之后才可点", async () => {
  const routes = baseRoutes();
  routes["oecm/devices/credentials/test-host"] = ok({ id: "PORT9", tested: "true", stored: "false", username_len: "6", password_len: "12" });
  await withFetch(routes, async () => {
    const h = loadWizard();
    let tree = await driveToStep3(h);
    tree = typeCredential(h, tree, "ops-ro", "pw-123456");
    assert.equal(find(tree, "wizard-finish").props.disabled, true, "还没测过，「完成」就可点 —— 一份没验证过的凭据会被写进去");
    assert.equal(find(tree, "wizard-test").props.disabled, false, "字段齐了却点不了「测试连接」");
    assert.equal(findAll(tree, "wizard-test-result").length, 0, "还没测过就显示了测试结果");

    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    const result = find(tree, "wizard-test-result");
    assert.equal(result.props["data-test-state"], "passed", "测试通过了却没标成 passed");
    assert.match(String(result.props.children), /这一份凭据已经在这台设备上认证通过；口令没有被保存/u, "成功行没有说清「通过 + 没保存」：" + result.props.children);
    assert.equal(find(tree, "wizard-finish").props.disabled, false, "测试通过了，「完成」却还是点不了");
  });
});

test("★★ 行为：通过之后改用户名或口令 ⇒ 回执作废、「完成」重新禁用（旧回执不能放行新凭据）", async () => {
  const routes = baseRoutes();
  routes["oecm/devices/credentials/test-host"] = ok({ id: "PORT9", tested: "true", stored: "false", username_len: "6", password_len: "12" });
  await withFetch(routes, async () => {
    const h = loadWizard();
    let tree = await driveToStep3(h);
    tree = typeCredential(h, tree, "ops-ro", "pw-123456");
    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(find(tree, "wizard-finish").props.disabled, false, "前置条件：通过之后应当可点");

    // ① 改口令
    find(tree, "wizard-password").props.onChange({ target: { value: "pw-换了一份" } });
    tree = h.render();
    assert.equal(find(tree, "wizard-finish").props.disabled, true, "改了口令之后旧回执仍然放行 —— 这正是「拿 A 测的通过去写 B」");
    assert.equal(findAll(tree, "wizard-test-result").length, 0, "旧回执还在显示：界面在描述一份已经不存在的凭据");

    // ② 改用户名（同理）
    find(tree, "wizard-username").props.onChange({ target: { value: "ops-rw" } });
    tree = h.render();
    assert.equal(find(tree, "wizard-finish").props.disabled, true, "改了用户名之后旧回执仍然放行");

    // ③ 重新测一次 ⇒ 又能点（证明闸门是"可恢复"的，不是把人卡死）
    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(find(tree, "wizard-finish").props.disabled, false, "重新测试通过之后应当又能点");
  });
});

test("★★ 行为：四个 422 code 各显示各的那句话，且都不放行「完成」", async () => {
  // 每一条都要有**独有**的判据（否则"四句话不同"这件事没被验到）
  // ⚠️ 判据不再依赖旧文案里的"该做什么"（那部分已按 2026-11 裁决删除）：
  //    这里只钉**四个 code 各自显示各自的那句事实**，且四句互不相同 ——
  //    "塌成一句无差别的失败"才是真故障，措辞本身不由测试管。
  const cases = [
    ["credential_no_trust_anchor", /信任锚/u, "信任锚未确认"],
    ["credential_host_key_failed", /密钥与已确认的指纹不一致/u, "主机密钥不符"],
    ["credential_auth_failed", /拒绝了这个用户名/u, "认证被拒"],
    ["credential_unreachable", /连不上这台设备/u, "连不上"],
  ];
  const sentences = new Set();
  for (const [code, needle, why] of cases) {
    const routes = baseRoutes();
    // ★ 先把设备测通（「完成」变成可点），再让它失败 —— 要验的正是"失败必须**收回**那一次通过"
    //   （每一次都从"没测过"开始的话，这个性质根本不会被验到）
    let response = ok({ id: "PORT9", tested: "true", stored: "false", username_len: "6", password_len: "12" });
    routes["oecm/devices/credentials/test-host"] = () => response;
    await withFetch(routes, async () => {
      const h = loadWizard();
      let tree = await driveToStep3(h);
      tree = typeCredential(h, tree, "ops-ro", "pw-123456");
      find(tree, "wizard-test").props.onClick();
      await flush();
      tree = h.render();
      assert.equal(find(tree, "wizard-finish").props.disabled, false, "前置条件：第一次测试通过之后应当可点");

      response = fail(422, { error: code, message: "后端自己的那句话（" + code + "）" });
      find(tree, "wizard-test").props.onClick();
      await flush();
      tree = h.render();
      const result = find(tree, "wizard-test-result");
      assert.equal(result.props["data-test-state"], "failed", code + " 失败了却没标成 failed");
      const text = String(result.props.children);
      assert.match(text, needle, code + " 没有给出它该有的那句话（" + why + "）：" + text);
      // ★ Phase 3（设计稿 03）之后这条断言钉的**还是同一件事**：排障时对得上后端给的那个 code。
      //   变的只是它出现的位置 —— 内部标识符（wire 名、原始 code、`code=`）收进
      //   「技术细节（后端原始字段）」折叠，正文里只说人话（正文那一句由上面那条 needle 钉住）。
      //   所以：折叠里**必须**有它，正文里**不许**有它（比原来那条更强，不是更松）。
      const fold = allStrings(find(tree, "wizard-tech-cred")).join(" ");
      assert.ok(
        fold.includes(code),
        code + " 在「技术细节」折叠里也找不到 —— 那就真的没处对得上后端了：" + fold,
      );
      assert.doesNotMatch(
        text,
        new RegExp(code, "u"),
        code + " 的原始 code 出现在正文里（它只该在技术细节折叠里）：" + text,
      );
      assert.equal(find(tree, "wizard-finish").props.disabled, true, code + " 失败了「完成」却仍然可点 —— 上一次的通过没有被收回");
      sentences.add(text);
    });
  }
  assert.equal(sentences.size, 4, "四个 code 显示出的话有重复 —— 那就是塌成一句无差别的「验证失败」");
});

test("★★ 行为：代理/网络故障（连不上、超时）说的必须是「测试没能发出去」，不许被读成四类凭据判定", async () => {
  // 宿主半边自己的错误形状是 `{ok:false, error:{code,message,detail}}`（没有 response）——
  // 与上游 422 的 `{ok:false, response:{error,message}}` 是**两种形状**。
  // ⚠️ 混起来的后果很具体：代理超时被显示成"口令错了"，用户就会去改口令（而不是查网络）。
  const routes = baseRoutes();
  routes["oecm/devices/credentials/test-host"] = {
    status: 502,
    body: { ok: false, error: { code: "API_UNREACHABLE", message: "连不上 OECM 的 HTTP 面", detail: "TimeoutError: The operation was aborted due to timeout" } },
  };
  await withFetch(routes, async () => {
    const h = loadWizard();
    let tree = await driveToStep3(h);
    tree = typeCredential(h, tree, "ops-ro", "pw-123456");
    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    const result = find(tree, "wizard-test-result");
    const text = String(result.props.children);
    assert.match(text, /测试没能发出去/u, "代理故障没有说清「测试没能发出去」：" + text);
    // ★ Phase 3（设计稿 03）：宿主的那个错误码同样收进「技术细节（后端原始字段）」折叠 ——
    //   正文里说的是人话（上面那一条），code 与 detail 留在折叠里等排障的人来对。
    //   本断言仍然钉着同一件事（**对得上**宿主给的那个码），只是把它从正文挪到了折叠。
    const fold = allStrings(find(tree, "wizard-tech-cred")).join(" ");
    assert.ok(fold.includes("API_UNREACHABLE"), "没有把宿主的错误码原样带进「技术细节」（排障要能对上）：" + fold);
    assert.doesNotMatch(text, /API_UNREACHABLE/u, "宿主的错误码出现在正文里（它只该在技术细节折叠里）：" + text);
    for (const needle of [/信任锚/u, /中间人/u, /认证失败/u, /根本没有被验证过/u]) {
      assert.doesNotMatch(text, needle, "代理故障被说成了某一条 422 判定（用户会照那句话去做错事）：" + text);
    }
    assert.equal(result.props["data-test-state"], "failed", "代理故障没有标成 failed");
    assert.equal(find(tree, "wizard-finish").props.disabled, true, "代理故障之后「完成」仍然可点");
  });
});

test("★★ 行为：通过之后点「完成」才真的写入；请求体是刚测过的那一份；提交后口令不再出现在渲染树里", async () => {
  const SECRET = "pw-9f2-do-not-render";
  const routes = baseRoutes();
  routes["oecm/devices/credentials/test-host"] = ok({ id: "PORT9", tested: "true", stored: "false", username_len: "6", password_len: String(SECRET.length) });
  await withFetch(routes, async (stub) => {
    const h = loadWizard();
    let tree = await driveToStep3(h);
    tree = typeCredential(h, tree, "ops-ro", SECRET);
    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(find(tree, "wizard-finish").props.disabled, false, "前置条件：通过之后应当可点");

    find(tree, "wizard-finish").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "4", "写入成功之后没有进第 ④ 步（完成屏）");

    // ★ 先创建、后写凭据 —— 顺序是硬要求（创建失败就不该有凭据写入）。
    const createCall = stub.seen.find((s) => s.path === "oecm/devices" && s.method === "POST");
    const writeCall = stub.seen.find((s) => s.path === "oecm/devices/credentials");
    assert.ok(createCall !== undefined, "「完成」没有先创建设备（POST oecm/devices）");
    assert.ok(stub.seen.indexOf(createCall) < stub.seen.indexOf(writeCall), "凭据写入发生在创建设备之前");
    // ★ 创建请求体：连接信息 + hostKey（= 第 ② 步展示的完整指纹；后端据此直接建为 CONFIRMED）
    assert.deepEqual(
      JSON.parse(createCall.body),
      { id: "PORT9", host: "10.1.2.9", port: "830", hostKey: "SHA256:AbCdEfGh" },
      "创建请求体不对（hostKey 必须就是第 ② 步核对过的那一个指纹）",
    );
    // ★ 无状态测试请求体：host/port + 同一份 hostKey + 凭据（扁平对象；非扁平体后端一律 400）
    const testCall = stub.seen.find((s) => s.path === "oecm/devices/credentials/test-host");
    assert.deepEqual(
      JSON.parse(testCall.body),
      { host: "10.1.2.9", port: "830", hostKey: "SHA256:AbCdEfGh", username: "ops-ro", password: SECRET },
      "无状态测试请求体不对",
    );
    assert.deepEqual(JSON.parse(writeCall.body), { id: "PORT9", username: "ops-ro", password: SECRET }, "写入请求体不是刚测过的那一份");
    // ★ 提交后：口令不许再出现在任何渲染文本里（组件状态已清空，且它从不渲染）
    const texts = allStrings(tree);
    assert.equal(texts.some((t) => t.includes(SECRET)), false, "提交之后口令仍然出现在渲染树里：" + JSON.stringify(texts.filter((t) => t.includes(SECRET))));
  });
});

// ===========================================================================
// ★★ 三步流程（产品要求：上一步 / 第②步只显示完整指纹 / 合并取指纹与确认 + 自动取一次）
//
// 这一组钉的是**交互行为**，不是写法：
//   · 第 ① 步没有上一步；第 ② ③ 步有；
//   · 上一步回来时连接输入还在；再往前不会重新登记、也不会重新取指纹；
//   · 进入第 ② 步自动取指纹**恰好一次**（用 fetch 替身计数，不靠"看起来像"）；
//   · 第 ② 步正文里只有完整指纹 + 核对勾选（短形态 / 算法 / known_hosts / 复制按钮都不在）；
//   · 改过连接输入 ⇒ 旧指纹作废（旧指纹绝不能被拿去确认新输入）；
//   · 没勾核对 ⇒「下一步」禁用。
// ===========================================================================

/** 某条路由被调用了几次。 */
function callsTo(stub, path) {
  return stub.seen.filter((s) => s.path === path).length;
}

test("★★★ 行为：第①步没有上一步，第②③步有；上一步不丢输入，再往前不重复登记/不重复取指纹；第②步只有完整指纹", async () => {
  const routes = baseRoutes();
  await withFetch(routes, async (stub) => {
    const h = loadWizard();
    let tree = h.render();
    // ① 第一步没有上一步
    assert.equal(findAll(tree, "wiz-back").length, 0, "第 ① 步不该有上一步（它前面是页面级的「← 设备清单」）");

    find(tree, "wizard-id").props.onChange({ target: { value: "PORT9" } });
    find(tree, "wizard-host").props.onChange({ target: { value: "10.1.2.9" } });
    find(tree, "wizard-port").props.onChange({ target: { value: "830" } });
    tree = h.render();
    find(tree, "wizard-next-1").props.onClick();
    await flush();
    tree = h.render(); // 进入第 ② 步：这一下 render 里的 effect 自动取指纹
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "2", "第 ① 步没有走到第 ② 步（设备登记失败？）");
    assert.equal(findAll(tree, "wiz-probe-busy").length, 1, "刚进第 ② 步时没有就地忙态（取指纹在飞）");
    await flush();
    tree = h.render();
    assert.equal(probeCalls(stub), 1, "进入第 ② 步应当只自动取一次指纹");

    // ★ 重渲染不能再发一次（这是 effect 的 ref 闸门）
    h.render();
    h.render();
    assert.equal(probeCalls(stub), 1, "重渲染又发了一次取指纹 —— 自动取指纹必须恰好一次");

    // ★ 这一页只有完整指纹：短形态 / 算法 / known_hosts / 复制按钮 / 解释性 prose 都不在
    assert.equal(
      String(find(tree, "wizard-full-fingerprint").props.children),
      "SHA256:AbCdEfGh",
      "展示的不是后端给的那一整串指纹",
    );
    for (const gone of [
      "wizard-short-fingerprint",
      "wizard-known-hosts-line",
      "wizard-copy-known-hosts",
      "wizard-probe-facts",
      "wizard-trusted",
      "wizard-probe-verdict",
      "wizard-no-override",
      "wizard-confirm-fingerprint",
      "wizard-manual-mode",
      "wizard-manual-fingerprint",
      "wizard-probe",
    ]) {
      assert.equal(findAll(tree, gone).length, 0, "第 ② 步还留着已经删掉的东西：" + gone);
    }
    const bodyText = allStrings(find(tree, "wizard-body")).join(" ");
    for (const value of ["ssh-ed25519", "Ab:CD", "AAA", "known_hosts", "复制"]) {
      assert.equal(bodyText.includes(value), false, "第 ② 步正文里还有不该出现的东西：" + value + "；正文 = " + bodyText);
    }

    // ★ 防盲签：没勾核对 ⇒ 下一步禁用；勾了才可点（勾选就在指纹下方）
    assert.equal(find(tree, "wizard-next-2").props.disabled, true, "没勾「与设备控制台核对过」，「下一步」却能点");
    const ackText = allStrings(find(tree, "wizard-checks")).join(" ");
    assert.match(ackText, /设备控制台/u, "核对勾选的标签没有点明「与设备控制台核对」：" + ackText);
    find(tree, "wizard-ack").props.onChange({ target: { checked: true } });
    tree = h.render();
    assert.equal(find(tree, "wizard-next-2").props.disabled, false, "勾了核对，「下一步」还是禁用");

    // ★ 上一步：回第 ① 步，输入一个都不丢
    find(tree, "wiz-back").props.onClick();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "1", "第 ② 步的上一步没有回到第 ① 步");
    assert.equal(find(tree, "wizard-id").props.value, "PORT9", "上一步回来后设备 id 丢了");
    assert.equal(find(tree, "wizard-host").props.value, "10.1.2.9", "上一步回来后主机丢了");
    assert.equal(find(tree, "wizard-port").props.value, "830", "上一步回来后端口丢了");

    // ★ 再往前：输入没变 ⇒ 不再取一次指纹；**设备表一个写都没有**（创建在最后一步）
    find(tree, "wizard-next-1").props.onClick();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "2", "第 ① 步没有回到第 ② 步");
    assert.equal(callsTo(stub, "oecm/devices"), 0, "还没按「完成」就已经写了设备表（半途放弃会留下残骸）");
    assert.equal(probeCalls(stub), 1, "输入没变却又自动取了一次指纹");
    assert.equal(
      String(find(tree, "wizard-full-fingerprint").props.children),
      "SHA256:AbCdEfGh",
      "回到第 ② 步时已经取到的指纹不见了",
    );
    assert.equal(find(tree, "wizard-next-2").props.disabled, false, "回来之后勾选丢了（已经核对过的那一次被清空）");

    // ★ 第 ③ 步：有上一步；这一步**没有**任何设备写/确认请求（指纹随最后一步的 hostKey 提交）
    find(tree, "wizard-next-2").props.onClick();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "3", "第 ② 步没有走到第 ③ 步");
    assert.equal(findAll(tree, "wiz-back").length, 1, "第 ③ 步没有上一步");
    assert.equal(callsTo(stub, "oecm/devices"), 0, "第 ②/③ 步写了设备表");
    assert.equal(callsTo(stub, "oecm/devices/trust/confirm"), 0, "还在发单独的 trust/confirm（设备还不存在，那一步应随创建一起提交）");

    // ★ 第 ③ 步上一步：回第 ② 步，指纹仍在（不重新取）
    find(tree, "wiz-back").props.onClick();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "2", "第 ③ 步的上一步没有回到第 ② 步");
    assert.equal(
      String(find(tree, "wizard-full-fingerprint").props.children),
      "SHA256:AbCdEfGh",
      "从第 ③ 步回第 ② 步，指纹不见了",
    );
    assert.equal(probeCalls(stub), 1, "从第 ③ 步回第 ② 步又自动取了一次指纹");
  });
});

test("★★★ 行为：取到指纹后改连接输入 ⇒ 旧指纹作废；新输入会重新自动取一次（旧指纹绝不能被确认）", async () => {
  let probeNo = 0;
  const routes = baseRoutes();
  routes["oecm/devices/trust/probe-host"] = () => {
    probeNo += 1;
    return ok({
      id: "PORT9",
      algorithm: "ssh-ed25519",
      fingerprint: probeNo === 1 ? "SHA256:FIRST" : "SHA256:SECOND",
      short: "SH" + String(probeNo),
      trusted: false,
      knownHostsLine: "KH-" + String(probeNo),
    });
  };
  await withFetch(routes, async (stub) => {
    const h = loadWizard();
    let tree = h.render();
    find(tree, "wizard-id").props.onChange({ target: { value: "PORT9" } });
    find(tree, "wizard-host").props.onChange({ target: { value: "10.1.2.9" } });
    find(tree, "wizard-port").props.onChange({ target: { value: "830" } });
    tree = h.render();
    find(tree, "wizard-next-1").props.onClick();
    await flush();
    tree = h.render();
    await flush();
    tree = h.render();
    assert.equal(String(find(tree, "wizard-full-fingerprint").props.children), "SHA256:FIRST", "前置条件：第一次指纹不对");

    // 回第 ① 步，**改主机** ⇒ 旧指纹必须作废
    find(tree, "wiz-back").props.onClick();
    tree = h.render();
    find(tree, "wizard-host").props.onChange({ target: { value: "10.9.9.9" } });
    tree = h.render();
    find(tree, "wizard-next-1").props.onClick();
    await flush();
    tree = h.render(); // 新输入：自动取指纹在飞
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "2", "改了主机之后没有回到第 ② 步");
    assert.equal(findAll(tree, "wizard-full-fingerprint").length, 0, "旧指纹还挂在新输入上（此刻第二份指纹还没回来）");
    assert.equal(find(tree, "wizard-next-2").props.disabled, true, "没有指纹时「下一步」却能点");
    await flush();
    tree = h.render();
    assert.equal(probeCalls(stub), 2, "改了输入之后应当为新输入重新自动取一次指纹");
    assert.equal(String(find(tree, "wizard-full-fingerprint").props.children), "SHA256:SECOND", "新输入显示的不是新取到的指纹");
    assert.equal(find(tree, "wizard-next-2").props.disabled, true, "换了输入之后，旧的「核对过」仍然在放行");

    // 确认回传的必须是**新**指纹（旧指纹不可能被确认）
    find(tree, "wizard-ack").props.onChange({ target: { checked: true } });
    tree = h.render();
    find(tree, "wizard-next-2").props.onClick();
    tree = h.render();
    // ★ 最后创建时提交的 `hostKey` 必须是**新**指纹（旧指纹不可能被带到创建请求里）。
    //   这里把第 ③ 步真的走完：先测通凭据，再按「完成」，然后检查创建请求体。
    routes["oecm/devices/credentials/test-host"] = ok({ id: "", tested: "true", stored: "false", username_len: "6", password_len: "12" });
    tree = typeCredential(h, tree, "ops-ro", "pw-123456");
    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(find(tree, "wizard-finish").props.disabled, false, "前置条件：测试通过之后应当可点");
    find(tree, "wizard-finish").props.onClick();
    await flush();
    tree = h.render();
    const createCall = stub.seen.find((s) => s.path === "oecm/devices" && s.method === "POST");
    assert.deepEqual(
      JSON.parse(createCall.body),
      { id: "PORT9", host: "10.9.9.9", port: "830", hostKey: "SHA256:SECOND" },
      "创建时提交的 hostKey 不是新取到的指纹（旧指纹被用来确认新输入）",
    );
  });
});

test("★★ 行为：取指纹失败只显示后端那句话 +「重新取指纹」；手填退路不存在", async () => {
  const routes = baseRoutes();
  const BACKEND = "连不上 127.10.0.11:8300（这是后端自己的原话）";
  let attempts = 0;
  routes["oecm/devices/trust/probe-host"] = () => {
    attempts += 1;
    if (attempts === 1) return fail(502, { error: "probe_unreachable", message: BACKEND });
    return ok({ host: "10.1.2.9", port: "830", algorithm: "ssh-ed25519", fingerprint: "SHA256:Retried", trusted: false });
  };
  await withFetch(routes, async (stub) => {
    const h = loadWizard();
    let tree = h.render();
    find(tree, "wizard-id").props.onChange({ target: { value: "PORT9" } });
    find(tree, "wizard-host").props.onChange({ target: { value: "10.1.2.9" } });
    find(tree, "wizard-port").props.onChange({ target: { value: "830" } });
    tree = h.render();
    find(tree, "wizard-next-1").props.onClick();
    await flush();
    tree = h.render();
    await flush();
    tree = h.render();
    assert.equal(probeCalls(stub), 1, "进入第 ② 步应当自动取一次指纹");

    // ★ 失败：正文就是后端那句话（逐字，不另编诊断）
    //   ⚠️ `wiz-probe-error` 是 WizNote 的 slot（它要由 WizNote 自己渲染成 data 钩子）；
    //      迷你 React 不渲染子组件，所以这里按 slot 找到那个元素、只断言它的 children。
    const errorNode = findBySlot(tree, "wiz-probe-error")[0];
    assert.ok(errorNode, "失败时没有把后端那句话放进 wiz-probe-error");
    assert.equal(String(errorNode.props.children), BACKEND, "失败正文不是后端原话（被前端改写/翻译了）：" + String(errorNode.props.children));
    assert.equal(findAll(tree, "wizard-full-fingerprint").length, 0, "失败时还显示着一份指纹");
    assert.equal(find(tree, "wizard-next-2").props.disabled, true, "失败时「下一步」却能点");
    assert.equal(findAll(tree, "wiz-probe-retry").length, 1, "失败时没有「重新取指纹」");
    // 原始 code 只在折叠里，正文里没有
    const fold = allStrings(find(tree, "wizard-tech-probe")).join(" ");
    assert.ok(fold.includes("probe_unreachable"), "原始错误码没有进「技术细节」折叠（排障对不上）：" + fold);
    assert.doesNotMatch(allStrings(find(tree, "wizard-body")).join(" "), /probe_unreachable/u, "原始错误码出现在正文里（它只该在折叠里）");
    // 手填退路：一个钩子都不在
    for (const gone of ["wizard-manual-mode", "wizard-manual-fingerprint", "wizard-manual-weaker", "wizard-confirm", "wizard-confirm-fingerprint"]) {
      assert.equal(findAll(tree, gone).length, 0, "手填指纹退路已经删除，源码里不该再有：" + gone);
    }

    // ★ 重新取指纹：再发一次，成功后显示新指纹
    find(tree, "wiz-probe-retry").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(probeCalls(stub), 2, "「重新取指纹」没有真的再取一次");
    assert.equal(String(find(tree, "wizard-full-fingerprint").props.children), "SHA256:Retried", "重试成功后没有显示新指纹");
    assert.equal(findAll(tree, "wiz-probe-failed").length, 0, "重试成功后失败提示还挂着");
  });
});

// ===========================================================================

// ===========================================================================
// ★★ 「最后一步才建设备」的行为网（产品缺陷：半途放弃会留下 PENDING_TRUST 残骸）
//
// 这一组钉的是**写设备表的时机与补偿**：
//   · 第 ① 步本地校验失败 ⇒ 一个请求都不发，更不写设备表；
//   · 按「完成」才创建；409 停下、不重试、不写凭据；
//   · 凭据写失败 ⇒ DELETE 撤销刚创建的那台（不留半台设备），后端原话上屏；
//   · 创建回来的状态是 PENDING_TRUST（后端没接受 hostKey）⇒ 不写凭据，直接撤销。
// ===========================================================================

test("★★ 第①步只做本地校验：字段不合法 ⇒ 停在第①步，一个请求都不发（更不写设备表）", async () => {
  const routes = baseRoutes();
  await withFetch(routes, async (stub) => {
    const h = loadWizard();
    let tree = h.render();
    find(tree, "wizard-id").props.onChange({ target: { value: "bad id" } }); // 空格不合法
    find(tree, "wizard-host").props.onChange({ target: { value: "10.1.2.9" } });
    tree = h.render();
    find(tree, "wizard-next-1").props.onClick();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "1", "本地校验失败却进了下一步");
    const err = find(tree, "wizard-field-error-id");
    assert.match(allStrings(err).join(" "), /设备 id/u, "没有把 id 的形状错误说清");
    assert.equal(stub.seen.length, 0, "本地校验失败却发了请求：" + JSON.stringify(stub.seen));
    assert.equal(callsTo(stub, "oecm/devices"), 0, "第①步写了设备表（半途放弃会留下残骸）");
  });
});

test("★★★ 完成时创建 409 device_exists ⇒ 停在第③步、不重试、不写凭据，并给回第①步改 id 的出口", async () => {
  const routes = baseRoutes();
  routes["oecm/devices/credentials/test-host"] = ok({ tested: "true", stored: "false", username_len: "6", password_len: "12" });
  routes["oecm/devices"] = (call) => call.method === "POST"
    ? fail(409, { error: "device_exists", message: "该设备 id 已被占用（创建者 operator，时间 2026-10-19T02:00:54Z）" })
    : ok({ id: "PORT9", deleted: "true" });
  await withFetch(routes, async (stub) => {
    const h = loadWizard();
    let tree = await driveToStep3(h);
    tree = typeCredential(h, tree, "ops-ro", "pw-123456");
    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(find(tree, "wizard-finish").props.disabled, false, "前置条件：测试通过之后应当可点");

    find(tree, "wizard-finish").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "3", "409 之后离开了第③步（失败被带走了）");
    const note = allStrings(find(tree, "wizard-note")).join(" ");
    assert.match(note, /该设备 id 已被占用/u, "没有把后端 409 的原话显示出来：" + note);
    assert.equal(callsTo(stub, "oecm/devices/credentials"), 0, "创建失败（409）却仍然写了凭据");
    assert.equal(stub.seen.some((s) => s.method === "DELETE"), false, "创建失败却发了删除（没有创建，不该删）");
    const back = find(tree, "wiz-back-to-conn");
    back.props.onClick();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "1", "没有回到第①步改 id");
  });
});

test("★★★ 凭据写入失败 ⇒ DELETE 撤销刚创建的设备，后端原话上屏，停在第三步且「完成」重新禁用", async () => {
  const routes = baseRoutes();
  routes["oecm/devices/credentials/test-host"] = ok({ tested: "true", stored: "false", username_len: "6", password_len: "12" });
  routes["oecm/devices/credentials"] = fail(422, { error: "credential_auth_failed", message: "设备拒绝了这个用户名/口令（对端身份已核对通过）" });
  await withFetch(routes, async (stub) => {
    const h = loadWizard();
    let tree = await driveToStep3(h);
    tree = typeCredential(h, tree, "ops-ro", "pw-123456");
    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(find(tree, "wizard-finish").props.disabled, false, "前置条件：测试通过之后应当可点");

    find(tree, "wizard-finish").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "3", "凭据写入失败之后离开了第③步");
    const createCall = stub.seen.find((s) => s.path === "oecm/devices" && s.method === "POST");
    const deleteCall = stub.seen.find((s) => s.path === "oecm/devices?id=PORT9" && s.method === "DELETE");
    assert.ok(createCall !== undefined, "没有创建设备（前置条件不成立）");
    assert.ok(deleteCall !== undefined, "凭据写入失败后没有 DELETE 撤销刚创建的设备（会留下半台设备）");
    assert.ok(stub.seen.indexOf(deleteCall) > stub.seen.indexOf(createCall), "DELETE 发生在创建之前");
    const note = allStrings(find(tree, "wizard-note")).join(" ");
    assert.match(note, /设备拒绝了这个用户名\/口令/u, "没有把后端写入失败的原话显示出来：" + note);
    assert.match(note, /已撤销/u, "没有说清「刚创建的设备已撤销」：" + note);
    assert.equal(find(tree, "wizard-finish").props.disabled, true, "写入失败后「完成」仍然可点（旧测试回执没有收回）");
    const texts = allStrings(tree);
    assert.equal(texts.some((t) => t.includes("pw-123456")), false, "写入失败后口令仍然出现在渲染树里");
  });
});

test("★★★ 创建回来的状态是 PENDING_TRUST（后端没接受 hostKey）⇒ 不写凭据、直接撤销，并说清原因", async () => {
  const routes = baseRoutes();
  routes["oecm/devices/credentials/test-host"] = ok({ tested: "true", stored: "false", username_len: "6", password_len: "12" });
  routes["oecm/devices"] = (call) => call.method === "POST"
    ? ok({ id: "PORT9", state: "PENDING_TRUST" })
    : ok({ id: "PORT9", deleted: "true" });
  await withFetch(routes, async (stub) => {
    const h = loadWizard();
    let tree = await driveToStep3(h);
    tree = typeCredential(h, tree, "ops-ro", "pw-123456");
    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    find(tree, "wizard-finish").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "3", "PENDING_TRUST 之后离开了第③步");
    assert.equal(callsTo(stub, "oecm/devices/credentials"), 0, "设备还是待确认状态却写了凭据");
    const deleteCall = stub.seen.find((s) => s.path === "oecm/devices?id=PORT9" && s.method === "DELETE");
    assert.ok(deleteCall !== undefined, "PENDING_TRUST 的设备没有被撤销（留在了设备表里）");
    const note = allStrings(find(tree, "wizard-note")).join(" ");
    assert.match(note, /已确认信任/u, "没有说清设备没有被建为已确认状态：" + note);
    assert.match(note, /已撤销/u, "没有说清创建已被撤销：" + note);
  });
});
