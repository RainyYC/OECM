/*
 * OECM — P6 面板：设备项的**字段**（t83 ①）
 *
 * 后端设备项的形状（`DeviceAdminRoutes` 的 list 渲染，照抄键名）只有八个：
 *   {id, host, port, trust, fingerprint, credential, createdBy, createdAt}
 * ⇒ **没有** vendor / model / source。
 *
 * 本文件钉住的是"**删掉**"这件事本身：不是"显示空字符串"，而是那一栏/那个输入框**不存在**。
 * ⚠️ 这一族缺陷的形态是"后端删了字段，面板还在用" ⇒ 界面会显示 `undefined`/空栏，
 *    而 `undefined` 会被 t71 那张网抓（本文件让它在 CI 层就红）。
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

// ★ 宿主半边的两张表：本地路由（浏览器打的）与上游路径（带 Bearer 的）——
//   下面那条"三处一致"的用例要拿它们与面板源码逐字比。
import { ROUTES, UPSTREAM } from "../lib/index.js";

const here = dirname(fileURLToPath(import.meta.url));
const source = readFileSync(join(here, "..", "src", "client.js"), "utf8");

test("★ 设备行/事实块/向导/申请表单里**不再有** vendor 与 model（不是空字符串，是根本没有）", () => {
  // 渲染字符串里不许再出现这两个词（注释里允许解释"为什么去掉"）
  const literals = source.match(/"[^"]*"/g) ?? [];
  const bad = literals.filter((l) => /\bvendor\b|\bmodel\b/.test(l));
  assert.deepEqual(bad, [], "渲染文案里还有 vendor/model：" + JSON.stringify(bad));
  // 表单项与内部状态里也不许有
  assert.equal(source.includes('"wizard-vendor"'), false, "向导里还有 vendor 输入框");
  assert.equal(source.includes('"wizard-model"'), false, "向导里还有 model 输入框");
  assert.equal(/\{ id: "", host: "", port: "830", vendor/.test(source), false, "向导表单状态里还有 vendor");
  // POST /oecm/devices 的 payload 里不许再带它们
  assert.equal(/body: \{ id: form\.id, host: form\.host, port: form\.port \}/.test(source), true, "POST 的 payload 应当是 {id,host,port}");
  assert.equal(/body: \{ id: form\.id, host: form\.host, port: form\.port,[^}]*vendor/.test(source), false, "POST 的 payload 里还有 vendor/model");
});

test("★ `source` 也一并去掉：没有 device-source 那一格、事实块里也没有 source=", () => {
  assert.equal(source.includes('"device-source"'), false, "设备行里还有 source 那一格（data-oecm-spike=device-source）");
  const literals = source.match(/"[^"]*"/g) ?? [];
  const bad = literals.filter((l) => l.includes("source=") && l.includes("trust="));
  assert.deepEqual(bad, [], "事实块里还在显示 source：" + JSON.stringify(bad));
  // ★★ t85 更正：`source=config` 与 `device_from_config` **都已经被后端删掉**（t80）⇒
  //    面板文案里**一个字都不许再提**（t83 当时「保留」它的判断是错的：那个 409 不在了，
  //    而这句话正好写在用户按下删除**之前** ⇒ 界面在描述一个不存在的能力限制）。
  for (const stale of ["source=config", "device_from_config", "配置设备"]) {
    assert.equal(
      literals.some((l) => l.includes(stale)),
      false,
      "面板文案里还在提已经不存在的东西（t80 删掉了那条路径）：" + stale,
    );
  }
});

test("★ 删除确认必须把状态对象的 text 渲染成文本，不能把对象直接交给 React", () => {
  assert.equal(source.includes("children: props.note })"), false, "删除确认仍把 {tone,text} 对象直接作为 React child");
  assert.equal(source.includes("children: textOf(props.note.text) })"), true, "删除确认应只渲染 note.text");
  // ★ 本版把删除入口**收敛**到设备页的管理操作抽屉：设备清单页不再有删除按钮
  //   （清单页只做"列出设备、点进去"；删除是"对这台设备做什么"，属于设备页的动作区）。
  //   ⇒ 删除路径从两条变成一条。这条断言随之改成钉"一条 + 只有一处入口"：
  //      · 仍然要求那条路径把 describeCall 的结构传给共享确认组件（组件边界负责归一化）；
  //      · 新增反向断言：删除入口不许出现在别处（防止有人把删除又摆回清单页）。
  //   意图没有放宽：原先钉的是"两条路径都保留错误结果"，现在是"唯一一条路径保留错误结果，
  //   且不存在第二次入口"。
  assert.equal((source.match(/setDeleteNote\(d\)/g) ?? []).length, 1, "设备页的管理抽屉应当保留一条删除路径（describeCall 的结构原样传给共享确认组件）");
  assert.equal((source.match(/"data-oecm-spike": "delete-device"/g) ?? []).length, 1, "删除入口应当只有一处（设备页的管理抽屉）");
});

test("★ 已知字段表跟着后端走：没有 vendor/model/source，且有 createdBy/createdAt", () => {
  const m = source.match(/const DEVICE_KNOWN_FIELDS = \[([^\]]*)\]/);
  assert.ok(m !== null, "找不到 DEVICE_KNOWN_FIELDS");
  const fields = m[1].split(",").map((x) => x.trim().replace(/^"|"$/g, ""));
  assert.deepEqual(fields.sort(), ["createdAt", "createdBy", "credential", "fingerprint", "host", "id", "port", "trust"]);
});

// ===========================================================================
// ★★ 凭据「先测后写」（需求原话：创建设备时，要用用户提供的凭证做连接测试，
//    测试成功可通才能继续）
//
// 这一族缺陷的形状与前一个测试同源：**界面放行了一个它没有验证过的动作** ——
// 「完成」一旦不再挂测试回执，一份**从没在这台设备上验证过**的凭据就会被写进去，
// 而画面看起来完全正常（正是本仓库反复在防的"静默写错"）。
// ⚠️ 与 `panel-contract.test.mjs` 的分工：那边管端点/字段名/类型与后端声明对不对得上；
//    这里管**面板自己的这条闸门**（谁能放行、什么情况下必须收回）。
// ===========================================================================

/** 源码里某个函数的函数体（花括号配对，跳过字符串；两种写法都认：`const f = function (` 与 `function f(`）。 */
function constFnBody(name) {
  const start = source.indexOf("const " + name + " = function (");
  const decl = start >= 0 ? start : source.indexOf("function " + name + "(");
  assert.ok(decl >= 0, "面板里找不到函数 " + name);
  const open = source.indexOf("{", decl);
  let depth = 0;
  let i = open;
  for (; i < source.length; i += 1) {
    const c = source[i];
    if (c === '"') { i += 1; while (i < source.length && source[i] !== '"') { if (source[i] === "\\") i += 1; i += 1; } continue; }
    if (c === "{") depth += 1;
    else if (c === "}") { depth -= 1; if (depth === 0) { i += 1; break; } }
  }
  return source.slice(open, i);
}

/** 从 `data-oecm-spike="<name>"` 那个元素起、到 `endMark` 为止的源码片段。 */
function spikeSlice(name, endMark) {
  const i = source.indexOf('"data-oecm-spike": "' + name + '"');
  assert.ok(i >= 0, "面板里找不到 data-oecm-spike=" + name);
  const j = source.indexOf(endMark, i);
  assert.ok(j > i, "找不到 " + name + " 的结束标记：" + endMark);
  return source.slice(i, j);
}

/** 抽出「凭据闸门」的纯函数块（与浏览器里执行的**同一段源码**）。 */
function loadCredGate() {
  const begin = "/** @oecm-cred-gate:begin */";
  const end = "/** @oecm-cred-gate:end */";
  const i = source.indexOf(begin);
  const j = source.indexOf(end);
  assert.ok(i >= 0 && j > i, "源码里找不到 @oecm-cred-gate 标记块（标记被删/被改名？）");
  const block = source.slice(i + begin.length, j);
  return new Function(
    block + "\nreturn { CRED_TEST_FAIL, credFailReason, credTestPassed, canFinishCredential, canTestCredential, credTestOf };",
  )();
}

test("★★ 「完成（写入凭据）」必须挂在测试回执上：没测过 / 测挂了 / 改过了 ⇒ 一律禁用", () => {
  const block = spikeSlice("wizard-finish", 'children: "完成（写入凭据）"');
  assert.match(
    block,
    /disabled: !canFinishCredential\(cred, passedRev, credRev\)/u,
    "「完成」的 disabled 没有走那道闸门（canFinishCredential 比对的是「哪一版通过了测试」与「当前版次」）：" + block,
  );
  assert.equal(/disabled:\s*(?:false|undefined)\b/u.test(block), false, "「完成」被写成恒可点");
  // 闸门本身：必须真的比对版次，而不是一个恒真的函数
  const gate = constFnBody("canFinishCredential");
  assert.match(gate, /credTestPassed\(passedRev, credRev\)/u, "canFinishCredential 没有比对「通过的那一版」与「当前版次」：" + gate);
  const passed = constFnBody("credTestPassed");
  assert.match(passed, /passedRev === credRev/u, "credTestPassed 不是「通过的那一版就是当前这一版」：" + passed);
  // 测试按钮：请求飞行期间不可重复点；空字段时不发无意义的请求
  const t = spikeSlice("wizard-test", 'children: testing ? "正在测试…" : "测试连接"');
  assert.match(t, /onClick: stepTest/u, "「测试连接」没接上测试动作：" + t);
  assert.match(t, /disabled: !canTestCredential\(cred, testing\)/u, "「测试连接」的 disabled 没走闸门（空字段/请求飞行期间应当禁用）：" + t);
  assert.match(source, /const testing = testShown !== null && testShown\.state === "testing"/u, "step 4 里没有算出 testing（disabled 引用到未定义的名字）");
});

test("★★ 闸门的行为（跑真源码，不是看写法）：只有当前这一版通过才放行「完成」", () => {
  const g = loadCredGate();
  const cred = { username: "ops-ro", password: "pw-9f2" };
  // ① 还没测过（passedRev 的初值 -1）
  assert.equal(g.canFinishCredential(cred, -1, 0), false, "没测过就能点「完成」—— 一份没验证过的凭据会被写进去");
  // ② 字段不全
  assert.equal(g.canFinishCredential({ username: "", password: "" }, 0, 0), false, "空凭据也能点「完成」");
  assert.equal(g.canFinishCredential({ username: "ops-ro", password: "" }, 0, 0), false, "口令为空也能点「完成」");
  // ③ 这一版**已经**通过 ⇒ 放行
  assert.equal(g.canFinishCredential(cred, 0, 0), true, "通过了却点不了「完成」");
  // ④ 通过之后又改了口令（版次 +1）⇒ 旧回执作废
  assert.equal(g.canFinishCredential(cred, 0, 1), false, "改过之后旧回执仍然放行 —— 这正是「拿 A 测的通过去写 B」");
  // ⑤ 测试失败（回执被置 -1）⇒ 连之前那次通过也不算数
  assert.equal(g.canFinishCredential(cred, -1, 1), false, "测试失败之后仍然能点「完成」");
  // ⑥ 测试按钮的闸门
  assert.equal(g.canTestCredential(cred, false), true, "字段齐全、没有请求在飞时应当能测");
  assert.equal(g.canTestCredential(cred, true), false, "请求在飞时还能重复点「测试连接」");
  assert.equal(g.canTestCredential({ username: "ops-ro", password: "" }, false), false, "口令为空还去测（后端会回 400）");
  // ⑦ 旧版次的回执**不显示**（否则界面会拿旧结果描述新凭据）
  const stale = { rev: 0, state: "passed", text: "上一版通过" };
  assert.equal(g.credTestOf(stale, 0), stale, "当前版次的回执应当显示");
  assert.equal(g.credTestOf(stale, 1), null, "用户改过之后，旧回执还在显示 —— 界面在描述一份已经不存在的凭据");
  assert.equal(g.credTestOf(null, 0), null, "还没测过时不显示任何回执");
});

test("★★ 改用户名/口令即作废回执：两个输入框都走 editCred，而 editCred 会 +1 版次", () => {
  for (const key of ["username", "password"]) {
    assert.match(
      source,
      new RegExp('onChange: function \\(e\\) \\{ editCred\\("' + key + '", e\\.target\\.value\\); \\}', "u"),
      "输入框 " + key + " 没有走 editCred —— 改过之后上一次「通过」仍然有效，旧回执就成了新凭据的通行证",
    );
  }
  const body = constFnBody("editCred");
  assert.match(body, /setCredRev\(/u, "editCred 没有递增版次 ⇒ 旧回执不会作废：" + body);
  assert.match(body, /setCred\(/u, "editCred 没有真的改凭据：" + body);
});

test("★★ 回执的归属：通过时记下「它测的是哪一版」，失败一律置 -1，旧版次的回执不显示", () => {
  const test_ = constFnBody("stepTest");
  assert.match(test_, /ROUTES\.DEVICE_CREDENTIAL_TEST/u, "「测试连接」没有打测试那条路由（那是唯一不落库的判定）");
  assert.match(test_, /setPassedRev\(rev\)/u, "测试通过时没有记下它是**哪一版**通过的");
  assert.match(test_, /setPassedRev\(-1\)/u, "测试失败时没有把之前那次「通过」一并作废");
  assert.ok(
    (source.match(/setPassedRev\(-1\)/gu) ?? []).length >= 2,
    "作废只写了一处：测试失败与写入失败两条路都必须收回回执",
  );
  assert.match(source, /const testShown = credTestOf\(credTest, credRev\)/u, "回执没有按版次归属显示（旧回执会显示成当前这份凭据的结果）");
  const of = constFnBody("credTestOf");
  assert.match(of, /credTest\.rev === credRev/u, "credTestOf 没有比对版次：" + of);
});

test("★★ 四个 422 code 各有各的中文解释（不许塌成一句无差别的「验证失败」）", () => {
  const g = loadCredGate();
  const codes = ["credential_no_trust_anchor", "credential_host_key_failed", "credential_auth_failed", "credential_unreachable"];
  const texts = [];
  for (const code of codes) {
    const hit = new RegExp("^  " + code + ': "([^"]+)",$', "mu").exec(
      source.slice(source.indexOf("const CRED_TEST_FAIL = {"), source.indexOf("\n};", source.indexOf("const CRED_TEST_FAIL = {"))),
    );
    assert.ok(hit !== null, "CRED_TEST_FAIL 里没有 " + code + "（后端 422 的四个 code 之一，拼写必须逐字一致）");
    assert.ok(hit[1].length >= 25, code + " 的解释太短，像是敷衍的一句「失败」：" + hit[1]);
    texts.push(hit[1]);
  }
  assert.equal(new Set(texts).size, 4, "四条解释里有重复 —— 那等于塌成一句（停在中间人面前重试与改口令是两个相反的动作）");
  // ★ 行为：每个 code 都真的查得到那句解释，且**互不相同**
  for (const code of codes) {
    assert.equal(typeof g.credFailReason(code), "string", code + " 查不到解释（界面上只会剩一句无差别的失败）");
  }
  assert.equal(new Set(codes.map((c) => g.credFailReason(c))).size, 4, "四个 code 查出来的是同一句话 —— 那就是塌成一句");
  // ★ 认不出来的 code 不许编原因（也不许被 Object 原型上的名字骗到：那会显示一个函数）
  for (const weird of ["", "unknown_code", "constructor", "toString", "__proto__"]) {
    assert.equal(g.credFailReason(weird), null, "认不出的 code（" + weird + "）必须返回 null，交给调用方显示后端原话");
  }
  // ★ code 取自**响应体的 error 字段**（上游的错误形状），不是拿 HTTP 状态码去猜
  assert.match(source, /typeof up\.error === "string" \? up\.error : ""/u, "没有从响应体的 error 字段取 code");
});

test("★★ 测试路由三处一致：面板 ROUTES / 宿主 UPSTREAM / 请求体形状", () => {
  assert.equal(ROUTES.DEVICE_CREDENTIAL_TEST, "/oecm/devices/credentials/test", "宿主半边没登记这条本地路由（浏览器会 404）");
  assert.equal(UPSTREAM.DEVICE_CREDENTIAL_TEST, "/api/devices/credentials/test", "宿主半边没有这条上游路径");
  assert.ok(
    source.includes('DEVICE_CREDENTIAL_TEST: "oecm/devices/credentials/test"'),
    "面板 ROUTES 表里没有这条本地路径（两边必须逐字一致）",
  );
  assert.equal(
    /callJson\(ROUTES\.DEVICE_CREDENTIAL_TEST, \{ method: "POST", body: \{ id: form\.id, username: cred\.username, password: cred\.password \} \}\)/u.test(source),
    true,
    "「测试连接」必须 POST 扁平的 {id, username, password} 到测试路由（非扁平体后端一律 400）",
  );
});

test("★ 测试回执的展示与口令纪律：成功行说清「认证通过 + 口令没有被保存」，口令不进存储也不上屏", () => {
  assert.ok(source.includes('"data-oecm-spike": "wizard-test-result"'), "没有测试结果那一格（用户看不到测没测过）");
  assert.match(source, /"data-test-state": testShown\.state/u, "回执没有带状态（failed/passed 分不出来）");
  assert.ok(
    source.includes("这一份凭据已经在这台设备上认证通过；口令没有被保存"),
    "成功行没有把两件事说清楚：在这台设备上认证通过、且口令没有被保存",
  );
  // 口令：类型是 password、提交后从组件状态里清空、不进任何浏览器存储、任何地方都不渲染
  assert.ok(source.includes('autoComplete: "new-password"'), "口令输入框丢了 autoComplete=new-password");
  assert.ok(source.includes('setCred({ username: "", password: "" })'), "提交后没有清空组件状态里的口令");
  assert.equal(/(?:localStorage|sessionStorage)\s*\.|document\.cookie\s*=/u.test(source), false, "面板里出现了浏览器存储 API（口令纪律：只 useState）");
  assert.equal(/textOf\(cred\.password\)|children:[^\n]*cred\.password/u.test(source), false, "口令被渲染进了 children（它只该出现在 value 绑定与请求体里）");
});
