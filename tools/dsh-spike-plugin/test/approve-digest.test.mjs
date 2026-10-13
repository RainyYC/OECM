/*
 * OECM — P6 面板：待批行的**摘要**（t79）
 *
 * ============================================================================
 * 【这张网要防的是什么（t79 的真实故障）】
 *
 * 待批的**设备变更**行**没有显示摘要**，而批准**必须**回传它 ⇒ Lead 实机上：
 *   点「批准」⇒ 回传的摘要与这条申请不符 …error=digest_mismatch …后端记录的摘要：sha256:4608d7b0…
 *   ⇒ **界面上根本批不了**，而「你看到的那份」这条性质在 UI 上**没交付**。
 *
 * 根因（读代码确认）：**两类申请的「行形状」字段名不同**，我把它们记混了 ——
 *   · 巡检申请行（t65 InspectionApprovalRoutes.renderOne）→ digest
 *   · 设备变更申请行（DeviceChangeRequestRoutes.render）→ **paramsDigest**
 * ⇒ 设备变更那边取到 undefined：显示成空串、回传时 JSON.stringify **丢掉**了那个键。
 * ★ **不是共用状态变量**（两个块各有自己的 state）—— 是**字段名张冠李戴**。
 *
 * 【本文件的两层断言】
 *   ① **不串**：同一个页面上**同时**有两条待批（一条巡检、一条设备变更）时，
 *      每一条的批准体只能带**它自己**的摘要（含诱饵行：同时带两种字段名的设备行）；
 *   ② **同源**：界面上显示的那一串，与回传的那一串，**必须来自同一个函数**的同一个值 ——
 *      「你看到的那份」这条性质由此**结构上**成立（不是靠纪律）。
 * ⚠️ 抽取的是**真正随包发出去的那份实现**（按 @oecm-approve-digest:begin/end 从
 *    src/client.js 抽出来 eval）；抽不到就**大声失败**，绝不静默跳过。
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
  const begin = "/** @oecm-approve-digest:begin */";
  const end = "/** @oecm-approve-digest:end */";
  const i = source.indexOf(begin);
  const j = source.indexOf(end);
  assert.ok(i >= 0 && j > i, "源码里找不到 @oecm-approve-digest 标记块（标记被删/被改名？）");
  const block = source.slice(i + begin.length, j);
  // textOf 是这个块依赖的纯函数（同一文件里），一起抽出来喂给它
  const textOfSrc =
    'function textOf(value){if(value===null||value===undefined)return "";if(typeof value==="string")return value;' +
    'if(typeof value==="number"||typeof value==="boolean")return String(value);try{return JSON.stringify(value)}catch(e){return ""}}';
  return new Function(textOfSrc + block + "\nreturn { DIGEST_FIELD, approveDigestOf, buildApprovePayload };")();
}

// 后端真实形状（照 Kotlin render() 的键名）
const INSPECTION_ROW = {
  id: "req-insp-1",
  device: "MOCK1",
  state: "PENDING",
  digest: "sha256:AAAAAAAAAAAAAAAA",
};
const DEVICE_ROW = {
  id: "req-uPD_zKGFBpTF90AZekKWLw",
  kind: "device.credential.write",
  device: "MOCK2",
  state: "PENDING",
  paramsDigest: "sha256:4608d7b0b40652e0",
};

test("★ 两种行形状各取各的字段（照抄后端键名，不许统一成一个名字）", () => {
  const g = loadGuard();
  assert.equal(g.DIGEST_FIELD.inspection, "digest");
  assert.equal(g.DIGEST_FIELD.deviceChange, "paramsDigest");
  assert.equal(g.approveDigestOf("inspection", INSPECTION_ROW), "sha256:AAAAAAAAAAAAAAAA");
  assert.equal(g.approveDigestOf("deviceChange", DEVICE_ROW), "sha256:4608d7b0b40652e0");
});

test("★★ 同一页两条待批并存 ⇒ 各自回传自己那条的摘要（本笔真正的价值）", () => {
  const g = loadGuard();
  // 模拟一个页面里同时渲染的两行（一条巡检、一条设备变更）
  const page = [INSPECTION_ROW, DEVICE_ROW];
  const built = page.map((row, i) =>
    g.buildApprovePayload(i === 0 ? "inspection" : "deviceChange", row, i === 0 ? "" : "MOCK2"),
  );
  assert.deepEqual(built[0].payload, { id: "req-insp-1", digest: "sha256:AAAAAAAAAAAAAAAA" });
  assert.deepEqual(built[1].payload, {
    id: "req-uPD_zKGFBpTF90AZekKWLw",
    digest: "sha256:4608d7b0b40652e0",
    confirm: "MOCK2",
  });
  // ★ 不串：两条的摘要互不相同，且各自等于自己那一行的值
  assert.notEqual(built[0].payload.digest, built[1].payload.digest);
  assert.equal(built[0].payload.digest, INSPECTION_ROW.digest);
  assert.equal(built[1].payload.digest, DEVICE_ROW.paramsDigest);
});

test("★ 诱饵：设备变更行同时带 digest 时，必须仍用 paramsDigest（不许哪个有值用哪个）", () => {
  const g = loadGuard();
  const decoy = Object.assign({}, DEVICE_ROW, { digest: "sha256:WRONGSHAPE0000" });
  assert.equal(g.approveDigestOf("deviceChange", decoy), "sha256:4608d7b0b40652e0");
  assert.equal(g.buildApprovePayload("deviceChange", decoy, "MOCK2").payload.digest, "sha256:4608d7b0b40652e0");
  // 反向：巡检行就算带了 paramsDigest，也仍用 digest
  const decoy2 = Object.assign({}, INSPECTION_ROW, { paramsDigest: "sha256:WRONGSHAPE1111" });
  assert.equal(g.approveDigestOf("inspection", decoy2), "sha256:AAAAAAAAAAAAAAAA");
});

test("★★ 缺摘要 ⇒ 不发批准（fail-closed：宁可不批，也不回传一个错的）", () => {
  const g = loadGuard();
  // t78 那个 bug 正是这种输入：设备变更行 + 用错字段名 ⇒ 取到 undefined
  const noDigest = { id: "req-1", kind: "device.delete", device: "MOCK2", state: "PENDING" };
  assert.equal(g.approveDigestOf("deviceChange", noDigest), "");
  assert.deepEqual(g.buildApprovePayload("deviceChange", noDigest, ""), { error: "NO_DIGEST_ON_ROW" });
  assert.equal(g.buildApprovePayload("deviceChange", noDigest, "").payload, undefined);
  // 空串 / 纯空白也不算有摘要
  assert.deepEqual(g.buildApprovePayload("inspection", { id: "x", digest: "   " }, ""), { error: "NO_DIGEST_ON_ROW" });
  // 形状名打错 ⇒ 也当作没有（不许兜底到别的字段）
  assert.deepEqual(g.buildApprovePayload("device", DEVICE_ROW, ""), { error: "NO_DIGEST_ON_ROW" });
});

test("★ 摘要原串回传：不截断、不去空格（t65 的只截显示、不截比较）", () => {
  const g = loadGuard();
  const long = "sha256:" + "0".repeat(64);
  assert.equal(g.approveDigestOf("inspection", { id: "x", digest: long }), long);
  assert.equal(g.buildApprovePayload("inspection", { id: "x", digest: long }, "").payload.digest, long);
  assert.equal(g.buildApprovePayload("inspection", { id: "x", digest: long }, "").payload.digest.length, long.length);
});

test("★ 挑战回传的是批准人手打的那个值，不是把 row.device 自动填回去", () => {
  const g = loadGuard();
  // 手打对了 ⇒ 原样回传他打的那一串
  assert.equal(g.buildApprovePayload("deviceChange", DEVICE_ROW, "MOCK2").payload.confirm, "MOCK2");
  // 手打错了（界面按钮会 disabled，但函数本身也不许替他纠正）⇒ 回传他打的那个错值
  assert.equal(g.buildApprovePayload("deviceChange", DEVICE_ROW, "MOCK9").payload.confirm, "MOCK9");
  // 没打 ⇒ 空串（后端回 409 challenge_mismatch —— 由后端裁决，面板不替它判）
  assert.equal(g.buildApprovePayload("deviceChange", DEVICE_ROW, "").payload.confirm, "");
  // 非覆盖凭据的 kind 不带挑战
  const del = { id: "req-2", kind: "device.delete", device: "MOCK2", paramsDigest: "sha256:CCCC" };
  assert.equal(g.buildApprovePayload("deviceChange", del, "MOCK2").payload.confirm, undefined);
  // 巡检那条从不带挑战
  assert.equal(g.buildApprovePayload("inspection", INSPECTION_ROW, "MOCK1").payload.confirm, undefined);
});

// ===========================================================================
// ② 同源：界面显示的那一串与回传的那一串必须是同一个值
//
// ⚠️ 静态检查（源码层面）：两处显示都必须调用 approveDigestOf，且不许再出现
//    digest: row.digest 这种自己取字段的写法（那正是本缺陷的形态）。
// ===========================================================================
test("★★ 显示与回传同源：两处显示都走 approveDigestOf，源码里不再有裸取摘要字段", () => {
  const g = loadGuard();
  // 动态：同一条 row，显示用的值与回传用的值相等
  const pairs = [
    ["inspection", INSPECTION_ROW, ""],
    ["deviceChange", DEVICE_ROW, "MOCK2"],
  ];
  for (const [shape, row, ch] of pairs) {
    assert.equal(g.approveDigestOf(shape, row), g.buildApprovePayload(shape, row, ch).payload.digest);
  }
  // 静态：显示行必须是 approveDigestOf(...)
  const shown = source.match(/摘要（批准时原样回传这一串，防盲签）：" \+ [^,\n]+/g) ?? [];
  assert.equal(shown.length, 2, "应当正好有两处显示摘要（巡检 / 设备变更），实际：" + JSON.stringify(shown));
  for (const s of shown) {
    assert.ok(s.includes("approveDigestOf("), "显示摘要必须走 approveDigestOf（同源），实际：" + s);
  }
  // 批准体里不许再出现裸的 row.digest / r.digest
  const bare = source.match(/digest:\s*r(ow)?\.digest\b/g) ?? [];
  assert.deepEqual(bare, [], "批准体里又出现裸的 digest 直取 —— 必须走 buildApprovePayload：" + JSON.stringify(bare));
  // 也不许缓存摘要（不许出现 lastDigest 之类的变量名）
  const cached = source.match(/\b(last|prev|cached)[A-Za-z]*[Dd]igest\b/g) ?? [];
  assert.deepEqual(cached, [], "摘要不许被缓存/复用上一个值：" + JSON.stringify(cached));
});
