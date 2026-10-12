/*
 * OECM — P6 插件：`bundle.mjs` 的**语法校验**必须真的会红（t61）
 *
 * ⚠️ 为什么单独立一条用例：`--check` 的另一半断言（"lib 可由 src 逐字复现"）**挡不住**
 *    语法错误 —— 一个写坏的 `src` 照样能被逐字复现到 `lib`。
 *    Lead 解 `t58 × t60` 冲突时把 `STATUS_STYLE` 写成 `DISABLED: {…},};`（+ 重复键），
 *    `--check` **照样 ✓**，直到运行时才炸 ⇒ 那半条安全网被当成了"产物能跑"的证明。
 *
 * 跑法：node --test tools/dsh-spike-plugin/test/*.test.mjs
 *      （⚠️ `node --test <目录>` 在 Node 24 上会被当成模块路径 ⇒ MODULE_NOT_FOUND，别用目录形式）
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { cp, mkdtemp, readFile, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const pkgRoot = join(dirname(fileURLToPath(import.meta.url)), "..");

/** 造一份可写的插件副本（`scripts/` 一起带走 ⇒ `pkgRoot` 仍指向副本自身）。 */
async function fixture() {
  const dir = await mkdtemp(join(tmpdir(), "oecm-bundle-"));
  for (const entry of ["package.json", "scripts", "src", "lib"]) {
    await cp(join(pkgRoot, entry), join(dir, entry), { recursive: true });
  }
  return dir;
}

function run(dir, ...args) {
  const r = spawnSync(process.execPath, [join(dir, "scripts", "bundle.mjs"), ...args], {
    cwd: dir,
    encoding: "utf8",
  });
  assert.equal(r.error, undefined, String(r.error));
  return { status: r.status, out: (r.stdout ?? "") + (r.stderr ?? "") };
}

const BREAKAGE = "\n  DISABLED: { tone: \"neutral\", suffix: \"重复键 + 行尾 };  —— 就是 Lead 打坏的那种\" },};\n";

test("★ 源码有语法错误 ⇒ --check 必须红，并且报出位置（不是「工具拒绝了」）", async () => {
  const dir = await fixture();
  const src = join(dir, "src", "client.js");
  await writeFile(src, (await readFile(src, "utf8")) + BREAKAGE);

  const r = run(dir, "--check");
  assert.notEqual(r.status, 0, "语法错误的源码必须让 --check 失败：" + r.out);
  assert.match(r.out, /语法错误/, "要在**我们自己的**文案里说清这是什么：" + r.out);
  assert.match(r.out, /SyntaxError/, "要带上 V8 的判据（证明是真的语法检查，不是格式偏好）：" + r.out);
  assert.match(r.out, /\[stdin\]:\d+/, "要指出行号（否则等于让下一个人自己找）：" + r.out);
  assert.match(r.out, /\^/, "要给出插入符定位的源码片段：" + r.out);
});

test("★ 生成路径也拦：不许把一个语法错误的 src 写成 lib（否则产物带病出厂）", async () => {
  const dir = await fixture();
  const src = join(dir, "src", "client.js");
  const before = await readFile(join(dir, "lib", "client.js"), "utf8");
  await writeFile(src, (await readFile(src, "utf8")) + BREAKAGE);

  const r = run(dir); // 不带 --check = 生成
  assert.notEqual(r.status, 0, "生成也该拦（两侧都验）：" + r.out);
  assert.equal(
    await readFile(join(dir, "lib", "client.js"), "utf8"),
    before,
    "拦下之后**不许**改动已有的产物（失败的生成不该留下半成品）",
  );
});

test("★ 产物侧单独坏掉也要拦（源码合法 ⇒ 只能靠「两侧都验」里的第二侧）", async () => {
  const dir = await fixture();
  const lib = join(dir, "lib", "client.js");
  const text = await readFile(lib, "utf8");
  await writeFile(lib, text.replace("const STATUS_STYLE = {", "const STATUS_STYLE = {\n  X: { tone: \"neutral\" },};\n"));

  const r = run(dir, "--check");
  assert.notEqual(r.status, 0, "产物有语法错误必须红：" + r.out);
  assert.match(r.out, /lib\/client\.js/, "要指明是**产物**那一侧（两侧的坏法不同）：" + r.out);
  assert.match(r.out, /SyntaxError/, r.out);
});

test("对照：干净的副本上 --check 仍然是绿的（别把好树也判红）", async () => {
  const r = run(await fixture(), "--check");
  assert.equal(r.status, 0, r.out);
  assert.match(r.out, /逐字复现/, r.out);
  assert.match(r.out, /JS 语法/, "输出里要点明「语法也验过」这件事：" + r.out);
});
