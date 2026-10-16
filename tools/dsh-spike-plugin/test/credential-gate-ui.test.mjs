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
 */
function loadWizard() {
  let hooks = [];
  let cursor = 0;
  const React = {
    useState: function (init) {
      const i = cursor++;
      if (!(i in hooks)) hooks[i] = typeof init === "function" ? init() : init;
      return [hooks[i], function (next) { hooks[i] = typeof next === "function" ? next(hooks[i]) : next; }];
    },
    useRef: function (init) { const i = cursor++; if (!(i in hooks)) hooks[i] = { current: init }; return hooks[i]; },
    useEffect: function () {},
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
    /** 重渲一次（迷你 React 的整棵渲染 = 再调用一次组件函数）。 */
    render: function (props) { cursor = 0; return mod.AddDeviceWizard(props ?? {}); },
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
/** 树里所有对象属性中的字符串（用来证明口令**没有**上屏）。 */
function allStrings(node, out) {
  const acc = out ?? [];
  if (typeof node === "string") { acc.push(node); return acc; }
  if (node === null || typeof node !== "object") return acc;
  if (Array.isArray(node)) { for (const child of node) allStrings(child, acc); return acc; }
  for (const value of Object.values(node.props ?? {})) allStrings(value, acc);
  return acc;
}

/** 造一个按路径分派的 fetch 替身（`callJson` 只用 `res.json()`；值可以是回执，也可以是返回回执的函数）。 */
function fetchStub(routes) {
  const seen = [];
  const stub = async function (path, init) {
    seen.push({ path: String(path), method: (init && init.method) ?? "GET", body: init && init.body });
    const raw = routes[String(path)];
    if (raw === undefined) throw new Error("测试替身没有准备这条路由：" + String(path));
    const hit = typeof raw === "function" ? raw() : raw;
    return { ok: hit.status >= 200 && hit.status < 300, status: hit.status, json: async () => hit.body };
  };
  stub.seen = seen;
  return stub;
}

const ok = (response) => ({ status: 200, body: { ok: true, upstreamStatus: 200, from: "stub", response: response } });
const fail = (status, response) => ({ status: status, body: { ok: false, upstreamStatus: status, from: "stub", response: response } });

/** ① 连接信息 / ② 取指纹 / ③ 人工确认 三条都成功时的上游回执。 */
function baseRoutes() {
  return {
    "oecm/devices": ok({ id: "PORT9", state: "PENDING_TRUST" }),
    "oecm/devices/trust/probe": ok({
      id: "PORT9", algorithm: "ssh-ed25519", fingerprint: "SHA256:AbCdEfGh", short: "Ab:CD",
      trusted: false, reason: "未知主机（当前策略不接受这份密钥）", knownHostsLine: "PORT9 ssh-ed25519 AAAA",
      seenAt: "2026-10-15T09:00:00Z",
    }),
    "oecm/devices/trust/confirm": ok({ id: "PORT9", trust: "CONFIRMED" }),
    "oecm/devices/credentials": ok({ id: "PORT9", key: "PORT9", username_len: "6", password_len: "12", stored: "true" }),
  };
}

const flush = () => new Promise(function (resolve) { setTimeout(resolve, 0); });

/** 把向导从第 ① 步推到第 ④ 步（每一步都点按钮、等回执、重渲）。 */
async function driveToStep4(h) {
  let tree = h.render();
  find(tree, "wizard-id").props.onChange({ target: { value: "PORT9" } });
  find(tree, "wizard-host").props.onChange({ target: { value: "10.1.2.9" } });
  find(tree, "wizard-port").props.onChange({ target: { value: "830" } });
  tree = h.render();
  find(tree, "wizard-next-1").props.onClick();
  await flush();
  tree = h.render();
  assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "2", "第 ① 步没有走到第 ② 步（设备登记失败？）");
  find(tree, "wizard-probe").props.onClick();
  await flush();
  tree = h.render();
  find(tree, "wizard-next-2").props.onClick();
  tree = h.render();
  find(tree, "wizard-ack").props.onChange({ target: { checked: true } });
  tree = h.render();
  find(tree, "wizard-confirm").props.onClick();
  await flush();
  tree = h.render();
  assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "4", "第 ③ 步没有走到第 ④ 步（信任锚确认失败？）");
  return tree;
}

/** 在第 ④ 步填一份凭据（两个字段各触发一次 onChange，就像人在打字）。 */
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
  routes["oecm/devices/credentials/test"] = ok({ id: "PORT9", tested: "true", stored: "false", username_len: "6", password_len: "12" });
  await withFetch(routes, async () => {
    const h = loadWizard();
    let tree = await driveToStep4(h);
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
  routes["oecm/devices/credentials/test"] = ok({ id: "PORT9", tested: "true", stored: "false", username_len: "6", password_len: "12" });
  await withFetch(routes, async () => {
    const h = loadWizard();
    let tree = await driveToStep4(h);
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
  const cases = [
    ["credential_no_trust_anchor", /信任锚/u, "先去核对指纹"],
    ["credential_host_key_failed", /中间人/u, "停手、带外核对"],
    ["credential_auth_failed", /认证失败/u, "改口令再试"],
    ["credential_unreachable", /根本没有被验证过/u, "查连通性"],
  ];
  const sentences = new Set();
  for (const [code, needle, why] of cases) {
    const routes = baseRoutes();
    // ★ 先把设备测通（「完成」变成可点），再让它失败 —— 要验的正是"失败必须**收回**那一次通过"
    //   （每一次都从"没测过"开始的话，这个性质根本不会被验到）
    let response = ok({ id: "PORT9", tested: "true", stored: "false", username_len: "6", password_len: "12" });
    routes["oecm/devices/credentials/test"] = () => response;
    await withFetch(routes, async () => {
      const h = loadWizard();
      let tree = await driveToStep4(h);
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
  routes["oecm/devices/credentials/test"] = {
    status: 502,
    body: { ok: false, error: { code: "API_UNREACHABLE", message: "连不上 OECM 的 HTTP 面", detail: "TimeoutError: The operation was aborted due to timeout" } },
  };
  await withFetch(routes, async () => {
    const h = loadWizard();
    let tree = await driveToStep4(h);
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
  routes["oecm/devices/credentials/test"] = ok({ id: "PORT9", tested: "true", stored: "false", username_len: "6", password_len: String(SECRET.length) });
  await withFetch(routes, async (stub) => {
    const h = loadWizard();
    let tree = await driveToStep4(h);
    tree = typeCredential(h, tree, "ops-ro", SECRET);
    find(tree, "wizard-test").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(find(tree, "wizard-finish").props.disabled, false, "前置条件：通过之后应当可点");

    find(tree, "wizard-finish").props.onClick();
    await flush();
    tree = h.render();
    assert.equal(String(find(tree, "wizard").props["data-wizard-step"]), "5", "写入成功之后没有进第 ⑤ 步（完成屏）");

    // ★ 两条路由的请求体都是**扁平三字段**（非扁平体后端一律 400）
    const testCall = stub.seen.find((s) => s.path === "oecm/devices/credentials/test");
    const writeCall = stub.seen.find((s) => s.path === "oecm/devices/credentials");
    assert.deepEqual(JSON.parse(testCall.body), { id: "PORT9", username: "ops-ro", password: SECRET }, "测试请求体不对");
    assert.deepEqual(JSON.parse(writeCall.body), { id: "PORT9", username: "ops-ro", password: SECRET }, "写入请求体不是刚测过的那一份");
    // ★ 提交后：口令不许再出现在任何渲染文本里（组件状态已清空，且它从不渲染）
    const texts = allStrings(tree);
    assert.equal(texts.some((t) => t.includes(SECRET)), false, "提交之后口令仍然出现在渲染树里：" + JSON.stringify(texts.filter((t) => t.includes(SECRET))));
  });
});
