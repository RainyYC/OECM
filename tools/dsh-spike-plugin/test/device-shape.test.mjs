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
  // 两条删除路径都仍然把 describeCall 的结构传给共享确认组件；组件边界负责归一化。
  assert.equal((source.match(/setDeleteNote\(d\)/g) ?? []).length, 2, "设备详情与设备列表两条删除路径都应保留错误结果");
});

test("★ 已知字段表跟着后端走：没有 vendor/model/source，且有 createdBy/createdAt", () => {
  const m = source.match(/const DEVICE_KNOWN_FIELDS = \[([^\]]*)\]/);
  assert.ok(m !== null, "找不到 DEVICE_KNOWN_FIELDS");
  const fields = m[1].split(",").map((x) => x.trim().replace(/^"|"$/g, ""));
  assert.deepEqual(fields.sort(), ["createdAt", "createdBy", "credential", "fingerprint", "host", "id", "port", "trust"]);
});
