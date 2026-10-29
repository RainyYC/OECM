/*
 * OECM — P6 面板 ↔ 后端的**契约网**（t89）：端点路径 / 字段名 / 类型
 *
 * ============================================================================
 * 【这条网抓什么】（本会话真发生过的两次，形状一样：面板"以为"的与后端声明不一致）
 *   · t79：面板对**设备变更**待批行读 `row.digest`，后端给的字段是 `paramsDigest`
 *     ⇒ 显示空串 + 回传丢键 ⇒ **界面上根本批不了**；
 *   · t75 F1/F2：后端把 `requests` 当**字符串里嵌 JSON**、`count` 是**字符串**
 *     ⇒ 面板按数组/数字用就崩。
 * 【这条网**不**抓什么】（也都真发生过，别把它当成"浏览器那条路有保障了"）
 *   · 渲染（`[object Object]`，t71）· 时序接线（进度重取挂错计数，t87）· 语义（把"没在跑"画成 0%，t83）。
 *   ⇒ 它**缩小** P14，**不消除** P14。
 *
 * 【与 t85 那条网的边界】`error-code-exists.test.mjs` 管的是**错误码/记号是否真实存在**；
 *   本网管**端点路径、请求/响应字段名、字段类型**，两边**不重复**。
 *
 * 【扫后端源】一律 `git ls-files app/src/main`（**不**目录遍历 ⇒ 不走进 .worktrees/<别的分支>，t56 的教训），
 *   并且**先剥注释**（只在注释里出现的字段名不算声明）。
 * 【白名单】每条都写理由；**面板侧与后端侧都要对得上**（任一侧改了 ⇒ 红）。
 * ============================================================================
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { ROUTES, UPSTREAM } from "../lib/index.js";

const here = dirname(fileURLToPath(import.meta.url));
const root = execFileSync("git", ["rev-parse", "--show-toplevel"], { cwd: here, encoding: "utf8" }).trim();
const CLIENT = readFileSync(join(here, "..", "src", "client.js"), "utf8");

// ── 后端源：git ls-files + 剥注释 ────────────────────────────────────────────
function kotlinFiles() {
  return execFileSync("git", ["ls-files", "app/src/main"], { cwd: root, encoding: "utf8" })
    .split("\n").filter((f) => f.endsWith(".kt"));
}
function stripKotlinComments(src) {
  let out = ""; let i = 0;
  while (i < src.length) {
    const three = src.slice(i, i + 3); const two = src.slice(i, i + 2);
    if (three === '"""') { const e = src.indexOf('"""', i + 3); const s = e === -1 ? src.length : e + 3; out += src.slice(i, s); i = s; continue; }
    if (two === "//") { const nl = src.indexOf("\n", i); i = nl === -1 ? src.length : nl; continue; }
    if (two === "/*") { const e = src.indexOf("*/", i + 2); i = e === -1 ? src.length : e + 2; continue; }
    if (src[i] === '"') { let j = i + 1; while (j < src.length) { if (src[j] === "\\") { j += 2; continue; } if (src[j] === '"') { j += 1; break; } j += 1; } out += src.slice(i, j); i = j; continue; }
    out += src[i]; i += 1;
  }
  return out;
}
const CODE = new Map(kotlinFiles().map((f) => [f, stripKotlinComments(readFileSync(join(root, f), "utf8"))]));
const codeOf = (rel) => { const c = CODE.get(rel); assert.ok(c !== undefined, "找不到后端源文件（路径写错了？）：" + rel); return c; };

/**
 * Kotlin 里某个 `fun <name>(` 的**函数体文本**。
 *
 * ⚠️ 这个代码库里两种形态都有：**块体**（`fun list(...) { … }`）与**表达式体**
 *    （`fun render(...): String = jsonObject(…)`）—— 只认花括号会把表达式体取错（我前两版都栽在这）。
 * ⇒ 取"签名 → 下一个类成员缩进处的 `}`（`\n    }`）"这一段：两种形态都对，
 *    最坏是轻微多含（反向检查里已被信封键/白名单处理）。
 */
function fnBlock(code, name) {
  // ⚠️ t3 起这里也认**带接收者**的扩展函数（`private fun StringBuilder.appendLink(...)`）：
  //    交叉连接那一路的 JSON 是在 `appendLink` 里手写出去的。这条放宽**没有削弱**本网：
  //    它仍然要求"确有这个函数"，仍然把它**自己的函数体**切出来（切不干净的话，
  //    下面的字段存在性只会多含、不会少含；少含的那种情况依旧红）。
  const m = new RegExp("fun (?:[A-Za-z0-9_]+\\.)?" + name + "\\s*\\(").exec(code);
  assert.ok(m !== null, "找不到函数：" + name);
  const end = code.indexOf("\n    }", m.index);
  return code.slice(m.index, end === -1 ? Math.min(code.length, m.index + 2500) : end);
}

/** `"<name>" to …` 形式写出去的键名（Kotlin 的 Pair 语法）。 */
function pairKeys(block) {
  const out = new Set();
  for (const m of block.matchAll(/"([A-Za-z_][A-Za-z0-9_]*)"\s+to\s/g)) out.add(m[1]);
  return out;
}
/** `append("\"<name>\":")` 形式写出去的键名（手写 JSON 的那几处）。 */
function appendKeys(block) {
  const out = new Set();
  // Kotlin 里写作 append("\"device\":") ⇒ 正则要配 `"\"<name>\":`（我第一版转义多了，抽不到任何键）
  for (const m of block.matchAll(/append\("\\"([A-Za-z_][A-Za-z0-9_]*)\\":/g)) out.add(m[1]);
  return out;
}

// ── 面板侧：从源码里抽事实 ──────────────────────────────────────────────────
/** 面板源码里某个函数的函数体（花括号配对，跳过字符串）。 */
function jsFn(source, name) {
  const start = source.indexOf("function " + name + "(props) {");
  assert.ok(start >= 0, "面板里找不到函数：" + name);
  const open = source.indexOf("{", start);
  let depth = 0; let i = open;
  for (; i < source.length; i += 1) {
    const c = source[i];
    if (c === '"') { i += 1; while (i < source.length && source[i] !== '"') { if (source[i] === "\\") i += 1; i += 1; } continue; }
    if (c === "{") depth += 1;
    else if (c === "}") { depth -= 1; if (depth === 0) { i += 1; break; } }
  }
  return source.slice(open, i);
}
/** 从 `@oecm-approve-digest` 块里取真实的 `DIGEST_FIELD`。 */
function digestField() {
  const begin = "/** @oecm-approve-digest:begin */"; const end = "/** @oecm-approve-digest:end */";
  const i = CLIENT.indexOf(begin); const j = CLIENT.indexOf(end);
  assert.ok(i >= 0 && j > i, "找不到 @oecm-approve-digest 块");
  return new Function(CLIENT.slice(i + begin.length, j).replace(/^const DIGEST_FIELD/m, "var DIGEST_FIELD") + "\nreturn DIGEST_FIELD;")();
}

// ===========================================================================
// ① 路径层
// ===========================================================================

/** 后端声明的所有 `/api/...` 路径（含 PATH_* 常量与直接字面量）。 */
function declaredBackendPaths() {
  const out = new Set();
  for (const code of CODE.values()) for (const m of code.matchAll(/"(\/api\/[A-Za-z0-9/_-]+)"/g)) out.add(m[1]);
  return out;
}

/**
 * ⚠️ **尚未合并的后端依赖**（逐条登记；它会**自己失效**）。
 *
 * 面板与宿主半边的这条代理先落地，而交付它的后端任务（t8）**还没合并** ⇒ `UPSTREAM` 里这条
 * 在 `app/src/main` 里暂时找不到声明。**不静默放过**（否则这张网就变成了摆设）：
 *   · 条目数钉死（新增/删除都要显式改）；
 *   · 每条要写清理由（≥20 字，能被核对）；
 *   · 键必须真的是 `UPSTREAM` 的键；
 *   · ★ 一旦后端**声明了**它 ⇒ **红**（提醒把这条登记删掉）。
 * 形状与 `test/error-code-exists.test.mjs` 的 `ALLOWED_NON_CODES` 同一条纪律。
 */
// ⚠️ 现在**为空**：`POST /api/devices/sentry/start`（t8）已经合并进后端源（`SentryStartRoutes.kt`），
//    按本条的纪律把登记删掉了 —— 路径层网现在直接对着后端声明校验它。
//    机制留着：将来若又有"面板先落地、后端并行在做"的上游路径，在这里逐条登记（并改钉死的条目数）。
const PENDING_BACKEND = {};

test("★★ 路径层：面板打的每个上游路径，都必须是后端**声明过**的（后端改名 ⇒ 红）", () => {
  const declared = declaredBackendPaths();
  assert.ok(declared.size >= 8, "后端路径抽得太少，抽取规则可能坏了：" + declared.size);
  const pending = Object.entries(PENDING_BACKEND);
  assert.equal(pending.length, 0, "待合并清单条目数变了（新增/删除都要显式改）");
  const missing = Object.entries(UPSTREAM)
    .filter(([, p]) => !declared.has(p))
    .filter(([k]) => !Object.prototype.hasOwnProperty.call(PENDING_BACKEND, k))
    .map(([k, p]) => k + "=" + p);
  assert.deepEqual(missing, [], "面板的上游路径在后端声明里找不到（后端改名或抽取规则变了）：" + JSON.stringify(missing));
  // ★ 待合并条目自己也要有牙：必须真的还没被后端声明、必须是 UPSTREAM 的键、理由要写清。
  for (const [key, why] of pending) {
    assert.ok(Object.prototype.hasOwnProperty.call(UPSTREAM, key), "待合并条目不是 UPSTREAM 的键：" + key);
    assert.equal(
      declared.has(UPSTREAM[key]),
      false,
      "后端已经声明了 " + UPSTREAM[key] + " ⇒ 请从 PENDING_BACKEND 里删掉 " + key + "（" + why + "）",
    );
    assert.ok(typeof why === "string" && why.length >= 20, "待合并条目要写清理由（≥20 字）：" + key);
  }
});

test("★ 路径层：本地路由是 `oecm/` 命名空间、唯一，且**面板里不许出现 `/api/...`**（令牌只走宿主半边）", () => {
  const locals = Object.values(ROUTES);
  for (const p of locals) assert.ok(p.startsWith("/oecm/") || p.startsWith("oecm/"), "本地路由必须挂在 oecm/ 下：" + p);
  assert.equal(new Set(locals).size, locals.length, "本地路由有重复：" + locals.join(","));
  assert.equal(new Set(Object.values(UPSTREAM)).size, Object.values(UPSTREAM).length, "上游路径有重复");
  // ⚠️ 只看**引号字符串**：注释里写 `/api/...`（解释契约）不算泄漏；面板拼 URL 用的是引号字符串。
  const leaked = CLIENT.match(/["']\/api\/[A-Za-z0-9/_-]+/g) ?? [];
  assert.deepEqual(leaked, [], "面板（浏览器那一半）里出现了 /api/... 路径 —— 那会绕过宿主半边的令牌代理：" + JSON.stringify(leaked));
  // ★ t14：哨兵入口已从面板删除（哨兵是巡检的前置动作，后端路由保留但面板不再暴露）。
  //    这两条钉的是"删掉的入口不许复活"——路由清单里一出现就红。
  assert.equal(Object.prototype.hasOwnProperty.call(ROUTES, "SENTRY_START"), false, "面板的本地路由清单里又出现了 SENTRY_START（哨兵入口已删除）");
  assert.equal(Object.prototype.hasOwnProperty.call(UPSTREAM, "DEVICE_SENTRY_START"), false, "上游路径表里又出现了 DEVICE_SENTRY_START（哨兵入口已删除）");
});

test("★ 查询参数：面板用的 `id` / `device` 必须是后端声明的 QUERY_* 取值", () => {
  const declared = new Set();
  for (const code of CODE.values()) for (const m of code.matchAll(/const val QUERY_[A-Za-z0-9_]*\s*:\s*String\s*=\s*"([^"]+)"/g)) declared.add(m[1]);
  assert.ok(declared.has("id"), "后端没有声明 id 查询参数");
  assert.ok(declared.has("device"), "后端没有声明 device 查询参数");
  // 面板侧：这两个参数确实在面板源码里被拼进 URL
  assert.ok(CLIENT.includes('"?id="'), "面板没用 ?id=");
  assert.ok(CLIENT.includes('"?device="'), "面板没用 ?device=");
});

// ===========================================================================
// ② 字段层：**读**（行字段，按端点比对渲染函数）
// ===========================================================================

/**
 * 面板读的**行字段**：`{端点: {file, render, fields:[…理由见 name]}}`。
 * ★ 双向校验：每个字段既要**在面板源码里被用到**（否则白名单躺着 ⇒ 红），
 *   也要**在该端点的渲染函数里被写出去**（否则就是"面板以为有"⇒ 红）。
 */
const ROW_FIELDS = {
  "GET /api/devices": {
    file: "app/src/main/kotlin/com/oecm/app/DeviceAdminRoutes.kt", render: "list",
    fields: ["id", "host", "port", "trust", "fingerprint", "credential", "createdBy", "createdAt"],
  },
  "GET /api/device-requests": {
    file: "app/src/main/kotlin/com/oecm/app/DeviceChangeRequestRoutes.kt", render: "render",
    fields: ["id", "kind", "device", "state", "requestedBy", "requestedSource", "requestedAt", "expiresAt", "paramsDigest", "reason", "approverNote"],
  },
  "GET /api/inspection/requests": {
    file: "app/src/main/kotlin/com/oecm/app/InspectionApprovalRoutes.kt", render: "renderOne",
    fields: ["id", "state", "device", "requestedBy", "requestedSource", "requestedAt", "reason", "digest", "expiresAt"],
  },
  "GET /api/inspection/progress": {
    file: "app/src/main/kotlin/com/oecm/app/InspectionProgressRoutes.kt", render: "json", append: true,
    // ★ t17：`sentry` 是"前置哨兵"这一步的结局（ran/skipped/failed）—— 进度与报告共用同一形状。
    fields: ["device", "state", "doneSteps", "totalSteps", "currentStep", "startedAt", "finishedAt", "failedStep", "message", "sentry"],
  },
  // ★ t3：「交叉」页签读的每一条交叉（`links[i]`）—— 字段名 = `CrossLink` 模型字段名。
  //   ⚠️ 那个 JSON 是在**扩展函数** `StringBuilder.appendLink` 里手写出去的（用 append，不是 Pair）。
  "GET /api/devices/cross-links": {
    file: "app/src/main/kotlin/com/oecm/app/DeviceCrossLinksRoutes.kt", render: "appendLink", append: true,
    fields: [
      "srcPort", "dstPort", "crossMode", "srcDstState", "dstSrcState",
      "srcDstAbsoluteAttenDbm", "srcDstRelativeAttenDbm", "dstSrcAbsoluteAttenDbm", "dstSrcRelativeAttenDbm",
    ],
  },
};

/**
 * ⚠️ **本条款的覆盖边界（写清，免得被当成比实际更强的保证）**：
 *   · 面板侧的"用到了"是**弱存在性**检查（`src/client.js` 里出现过该名字即可）——
 *     字段名也可能出现在**文案**里（实测：我把 `deviceChange: "paramsDigest"` 打成 `paramsDigst` 时，
 *     这条检查**放过了**它，因为文案里还有一处 `paramsDigest`）；真正抓住那次的是下面的
 *     **`DIGEST_FIELD` 作用域检查**。
 *   · **作用域**检查目前只有两处：`DIGEST_FIELD` 的值、以及 `DeviceRequestsBlock` 的 `r.<x>`/`row.<x>`
 *     （t79 那个 bug 的形态）。其它面板块（DeviceRow / facts / PendingApprovals / ProgressBlock）
 *     只有弱存在性检查。
 */
test("★★ 面板用到的每个**本地路由**都必须在 ROUTES 表里定义（拼错/漏登记 ⇒ 打出去的是 /undefined）", () => {
  // 抓面板里所有 `ROUTES.NAME` 的用法，与 ROUTES 表的键对一遍。
  // ⚠️ 为什么要有这条：t30 加了分步巡检的两个路由，宿主半边登记了、面板**漏登 ROUTES 表**
  //    ⇒ 浏览器实际请求 `/undefined`（返回 HTML）⇒ 界面只说"宿主路由没有返回 JSON"，
  //    从现象上完全看不出是"漏了一个登记"。这条网让它一眼可读。
  const tableStart = CLIENT.indexOf("const ROUTES = {");
  assert.ok(tableStart >= 0, "找不到面板的 ROUTES 表");
  const tableEnd = CLIENT.indexOf("};", tableStart);
  const table = CLIENT.slice(tableStart, tableEnd);
  const defined = new Set(Array.from(table.matchAll(/^\s*([A-Z][A-Z0-9_]*)\s*:/gmu)).map((m) => m[1]));
  const used = new Set(Array.from(CLIENT.matchAll(/ROUTES\.([A-Z][A-Z0-9_]*)/gu)).map((m) => m[1]));
  const missing = Array.from(used).filter((k) => !defined.has(k));
  assert.deepEqual(missing, [], "面板用了 ROUTES 表里没定义的路由：" + missing.join(", "));
  // ⚠️ **不做**反向检查（"表里每条都要有人用"）：REPORT 是通过 `ROUTE` 常量用的、
  //    DEVICE_PROBE / DEVICE_CONFIRM / DEVICE_CREDENTIAL_TEST 有间接用法 —— 反向检查只会
  //    逼着人去登记/删除无关条目，反而让这条网变成摆设。这里只钉"用了但没定义"（真会打 /undefined）。
});

test("★★ 字段层（读）：每个行字段既要在**面板源码**里用到，也要在该端点的**渲染函数**里写出去", () => {
  // ⚠️ 刻意**不**做「渲染函数多写的键也必须登记」这种反向检查：后端合法地会给出面板不用的字段
  //    （实测：设备变更行还有 reason_len / payload / note）—— 那种反向检查只会逼白名单去登记
  //    与面板无关的键，反而让它变成摆设。★「面板不许读错字段」由 DeviceRequestsBlock 的区域检查负责。
  for (const [endpoint, spec] of Object.entries(ROW_FIELDS)) {
    const block = fnBlock(codeOf(spec.file), spec.render);
    const declared = spec.append ? appendKeys(block) : pairKeys(block);
    for (const f of spec.fields) {
      assert.ok(declared.has(f), `后端 ${endpoint} 的 ${spec.render}() 里没有写出字段 ${f}（字段名变了？）`);
      assert.ok(CLIENT.includes(f), `面板源码里没有用到 ${f} —— 白名单躺着没用（或面板写错了字段名）`);
    }
    // 刻意不做那种反向检查（理由见下），只确认白名单本身是干净的。
    assert.ok(spec.fields.length > 0, `${endpoint} 的白名单是空的（那这一条就没有意义了）`);
    assert.equal(new Set(spec.fields).size, spec.fields.length, `${endpoint} 的白名单里有重复项`);
  }
});

test("★★ 字段层（读·t79 的形态）：设备变更块的 `r.<x>` / `row.<x>` 必须都是**该端点行**的字段", () => {
  const allowed = new Set(ROW_FIELDS["GET /api/device-requests"].fields);
  const body = jsFn(CLIENT, "DeviceRequestsBlock");
  const reads = new Set();
  // ⚠️ 例外（写清理由）：同一函数里 `callJson(...).then(function (r) { … })` 用的是**它自己的**
  //    返回对象 `{ok,status,body,error}`，不是后端给的行 —— 这四个名字属于调用信封。
  const CALLLJSON_ENVELOPE = ["ok", "status", "body", "error"];
  for (const m of body.matchAll(/\b(?:r|row)\.([A-Za-z_][A-Za-z0-9_]*)/g)) {
    if (!CALLLJSON_ENVELOPE.includes(m[1])) reads.add(m[1]);
  }
  assert.ok(reads.size > 0, "没从 DeviceRequestsBlock 里抽到任何行字段读取 —— 抽取规则坏了（网会变摆设）");
  const bad = [...reads].filter((n) => !allowed.has(n));
  assert.deepEqual(bad, [], "设备变更块读了不属于这条链路行字段的名字（t79 的形态就是 `row.digest`）：" + JSON.stringify(bad));
});

test("★★ 字段层（读·摘要映射）：`DIGEST_FIELD` 的取值必须是各自端点**行字段**里的那一个", () => {
  const d = digestField();
  assert.equal(d.inspection, "digest");
  assert.equal(d.deviceChange, "paramsDigest");
  for (const [shape, endpoint] of [["inspection", "GET /api/inspection/requests"], ["deviceChange", "GET /api/device-requests"]]) {
    assert.ok(
      ROW_FIELDS[endpoint].fields.includes(d[shape]),
      `DIGEST_FIELD.${shape} = ${d[shape]} 不在 ${endpoint} 的行字段里 —— 这正是 t79 那个 bug 的形状`,
    );
  }
});

// ===========================================================================
// ③ 字段层：**写**（请求体字段，按端点比对 handler 里 `fields["…"]`）
// ===========================================================================

/** 面板写出去的请求体字段（`{端点: {file, fields}}`）。 */
const BODY_FIELDS = {
  // ★ `hostKey` 是**创建时随设备一起提交的信任锚**（= 第②步 probe-host 的 fingerprint）：
  //   设备创建即 CONFIRMED，不再需要单独一次 trust/confirm 写入。
  "POST /api/devices": { file: "app/src/main/kotlin/com/oecm/app/DeviceAdminRoutes.kt", fields: ["id", "host", "port", "hostKey"] },
  "POST /api/devices/credentials": { file: "app/src/main/kotlin/com/oecm/app/DeviceAdminRoutes.kt", fields: ["id", "username", "password"] },
  // ★ 无状态取指纹（设备还不存在）：报文只有 host/port，不碰设备表。
  "POST /api/devices/trust/probe-host": { file: "app/src/main/kotlin/com/oecm/app/DeviceAdminRoutes.kt", fields: ["host", "port"] },
  // ★ 无状态凭据测试（设备还不存在）：host/port + hostKey + 凭据；同样不落库。
  //   `hostKey` 必须一起发：没有设备记录里的锚，后端会以 422 no_trust_anchor 拒绝。
  "POST /api/devices/credentials/test-host": { file: "app/src/main/kotlin/com/oecm/app/DeviceAdminRoutes.kt", fields: ["host", "port", "hostKey", "username", "password"] },
  // ⚠️ 另两条按设备 id 的旧路由（trust/probe、credentials/test、trust/confirm）仍由宿主代理，
  //    但**面板向导已不再调用**：设备最后一步才创建，按 id 的那几条会把流程卡死。
  "POST /api/devices/trust/probe": { file: "app/src/main/kotlin/com/oecm/app/DeviceAdminRoutes.kt", fields: ["id"] },
  "POST /api/inspection/triggers": { file: "app/src/main/kotlin/com/oecm/app/InspectionTriggerRoutes.kt", fields: ["device", "reason"] },
  "POST /api/device-requests": { file: "app/src/main/kotlin/com/oecm/app/DeviceChangeRequestRoutes.kt", fields: ["kind", "device", "reason", "host", "port", "fingerprint"] },
  "POST /api/device-requests/approve": { file: "app/src/main/kotlin/com/oecm/app/DeviceChangeRequestRoutes.kt", fields: ["id", "digest", "confirm"] },
  "POST /api/device-requests/execute": { file: "app/src/main/kotlin/com/oecm/app/DeviceChangeRequestRoutes.kt", fields: ["id", "confirm", "username", "password", "fingerprint"] },
  "POST /api/inspection/requests/approve": { file: "app/src/main/kotlin/com/oecm/app/InspectionApprovalRoutes.kt", fields: ["id", "digest"] },
};

test("★★ 字段层（写）：每个请求体字段既要在**面板源码**里被发出去，也要在对应 handler 里被读", () => {
  for (const [endpoint, spec] of Object.entries(BODY_FIELDS)) {
    // ⚠️ 后端侧用**整个 app 源**（不按端点文件）：例如 `POST /api/device-requests/execute` 读
    //    `username/password` 的地方在 `DeviceChangeRequests.precheckBeforeClaim` 而不是 routes 文件。
    //    ⇒ 本层验的是"字段名**存在**"，**不是**按端点作用域（作用域那一层在行字段那边，t79 的 bug 属于那一层）。
    const code = [...CODE.values()].join("\n");
    const read = new Set();
    for (const m of code.matchAll(/(?:fields|body)\["([A-Za-z_][A-Za-z0-9_]*)"\]/g)) read.add(m[1]);
    // ⚠️ 例外（写清理由）：`POST /api/device-requests` 的 payload 字段先过 `ALLOWED_PAYLOAD`
    //    白名单再 `filterKeys` ⇒ 不会出现 `fields["host"]` 这种读法；把白名单里的字面量也算作"被读"。
    const allowed = code.match(/ALLOWED_PAYLOAD[\s\S]{0,600}?\n\s*\n/);
    if (allowed !== null) for (const m of allowed[0].matchAll(/"([A-Za-z_][A-Za-z0-9_]*)"/g)) read.add(m[1]);
    for (const f of spec.fields) {
      assert.ok(read.has(f), `后端 ${endpoint} 的 handler 里没有读字段 ${f}`);
      assert.ok(CLIENT.includes(f) || CLIENT.includes('"' + f + '"'), `面板源码里没有发出字段 ${f}`);
    }
  }
});

// ===========================================================================
// ④ 类型层（t75 F1/F2 那一类）：后端声明是数组/字符串/数字
// ===========================================================================

/**
 * ★ 判据（读 `jsonRaw` 的定义得到）：`jsonRaw` 把值**原样**嵌进去（`"k":$v`），
 *   而 `jsonObject`/`jsonBody` 会把值当**字符串**引起来。
 *   ⇒ `joinToString(",", "[", "]")` + `jsonRaw` = **数组**；同一个表达式走 `jsonObject` = **字符串**；
 *     `xxx.toString()` + `jsonRaw` = **数字**；走 `jsonObject` = **字符串**。
 * ⚠️ 诚实边界：本层只比"**后端声明的形状**"与"**面板是否用了容忍式处理**"，
 *    不证明面板在每个分支都处理对（那是渲染/语义层，本网不覆盖）。
 */
const TYPE_FACTS = [
  { path: "/api/devices", field: "devices", kind: "array", file: "app/src/main/kotlin/com/oecm/app/DeviceAdminRoutes.kt" },
  { path: "/api/device-requests", field: "requests", kind: "array", file: "app/src/main/kotlin/com/oecm/app/DeviceChangeRequestRoutes.kt" },
  { path: "/api/inspection/requests", field: "requests", kind: "string", file: "app/src/main/kotlin/com/oecm/app/InspectionApprovalRoutes.kt" },
  { path: "/api/device-requests", field: "count", kind: "number", file: "app/src/main/kotlin/com/oecm/app/DeviceChangeRequestRoutes.kt" },
  { path: "/api/inspection/requests", field: "count", kind: "string", file: "app/src/main/kotlin/com/oecm/app/InspectionApprovalRoutes.kt" },
];

/** 某个键在文件里是 `jsonRaw` 还是 `jsonObject` 里写出去的。 */
function encoderOf(code, field) {
  const i = code.indexOf('"' + field + '" to ');
  assert.ok(i >= 0, `文件里找不到 "${field}" to`);
  const before = code.slice(Math.max(0, i - 400), i);
  const raw = before.lastIndexOf("jsonRaw(");
  const obj = before.lastIndexOf("jsonObject(");
  if (raw === -1 && obj === -1) return "unknown";
  return raw > obj ? "jsonRaw" : "jsonObject";
}

test("★★ 类型层：后端声明的形状与白名单一致（数组/字符串/数字），且面板用容忍式处理", () => {
  for (const f of TYPE_FACTS) {
    const code = codeOf(f.file);
    const enc = encoderOf(code, f.field);
    if (f.kind === "array") {
      assert.equal(enc, "jsonRaw", `${f.path} 的 ${f.field} 应当是 jsonRaw（原样嵌入 ⇒ 真数组），实际编码器=${enc}`);
    } else if (f.kind === "string") {
      assert.equal(enc, "jsonObject", `${f.path} 的 ${f.field} 应当是 jsonObject（值被引起来 ⇒ 字符串），实际编码器=${enc}`);
    } else if (f.kind === "number") {
      assert.equal(enc, "jsonRaw", `${f.path} 的 ${f.field} 应当是 jsonRaw（toString 原样嵌入 ⇒ 数字），实际编码器=${enc}`);
    }
    // ★ 面板侧：数组/字符串两种形状都认（t75 F1 的教训）
    if (f.field === "requests" || f.field === "devices") {
      assert.ok(CLIENT.includes("parseRequestList("), `面板对 ${f.path} 的 ${f.field} 没有用 parseRequestList 容忍两种形状`);
    }
    // ★ 面板侧：`count` 只当文本用，不做算术（t75 F2 的教训）
    if (f.field === "count") {
      assert.ok(/count=/.test(CLIENT), "面板没有把 count 当文本显示");
      assert.equal(/\bcount\b[^;\n]{0,30}(?:\+|-|\*|\/)\s*[0-9]/.test(CLIENT), false, "面板对 count 做了算术 —— 它可能是字符串（F2）");
    }
  }
});

test("★ 类型层（进度）：数字字段是**裸数字**（不是带引号的字符串），面板不做 JSON 解析", () => {
  const block = fnBlock(codeOf(ROW_FIELDS["GET /api/inspection/progress"].file), "json");
  // `append("\"doneSteps\":").append(p.doneSteps)` ⇒ 裸数字
  assert.ok(/append\([^)]*doneSteps[^)]*\)\.append\(p\.doneSteps\)/.test(block.replace(/\s+/g, "")), "doneSteps 不是裸数字写法");
  // ★ 面板侧：进度里的数字走 `Number(...)` 读（后端是裸数字 ⇒ 不需要 JSON.parse 那一步）
  const progressBlock = jsFn(CLIENT, "ProgressBlock");
  assert.ok(/Number\(up\.doneSteps\)|Number\(/.test(CLIENT), "面板没有把进度数字当数字读");
});

test("★ 类型层：白名单条目数钉死（新增/删除都要显式改）—— 防它慢慢变成摆设", () => {
  assert.equal(Object.keys(ROW_FIELDS).length, 5);
  assert.equal(Object.keys(BODY_FIELDS).length, 10);
  assert.equal(TYPE_FACTS.length, 5);
  const rows = Object.values(ROW_FIELDS).reduce((n, s) => n + s.fields.length, 0);
  const bodies = Object.values(BODY_FIELDS).reduce((n, s) => n + s.fields.length, 0);
  // ★ t3 起 = 8 + 11 + 9 + 9 + 9（第 5 组是交叉连接：端口对 2 + 模式 1 + 两个方向状态 2 + 四个衰减 4）
  // ★ t17：进度那组从 9 变 10（新增 `sentry`：前置哨兵这一步的结局）
  assert.equal(rows, 8 + 11 + 9 + 10 + 9, "行字段白名单条目数变了（"+rows+"）");
  // ⚠️ 10 条：设备创建（含 hostKey）/ 写凭据 / 无状态取指纹 / 无状态凭据测试 /
  //          按 id 取指纹（宿主仍代理）/ 触发 / 设备变更 3 条 / 巡检审批。
  assert.equal(bodies, 4 + 3 + 2 + 5 + 1 + 2 + 6 + 3 + 5 + 2, "请求体白名单条目数变了（"+bodies+"）");
});
