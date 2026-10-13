/*
 * OECM — P6 面板：**面板提到的后端错误码，必须真的存在于后端代码里**（t85）
 *
 * ============================================================================
 * 【这一族缺陷的形状】「**面板在描述后端的行为，而后端已经变了**」
 *
 * 真实故障（t85）：删设备确认框第 6 条写着
 *   「若它是配置设备（source=config）则删不掉：后端会回 409 device_from_config」
 * 而 t80 把"配置设备"那条路径整个删了 ⇒ **那个 409 已经不存在**。
 * ★ 它写在用户**按下删除之前**要读的那句话里 ⇒ 界面在告诉用户一个**不存在的能力限制**。
 *
 * 【本网的判据】把面板**渲染文案**里出现的"错误码样式的记号"（snake_case，≥2 段）抽出来，
 * 逐个在**后端源码**里查存在性：
 *   · ★ 后端清单来自 **`git ls-files app/src/main host/src/main`** ——
 *     **不用**目录遍历（那会走进 `.worktrees/<别的分支>`，让网"本地红、CI 绿"，t56 的教训）；
 *   · ★★ 而且**先剥掉注释**：t85 那个码**只剩一行注释**在解释它为什么消失 ——
 *     光查"字面出现过吗"会**放过**它（网就没牙了）。面板只能引用**代码真的会发**的码。
 *   · 允许的例外：**逐条登记理由**（`ALLOWED_NON_CODES`，条目数**钉死**，且每条必须"确实不在代码里"
 *     —— 否则就是躺着的死条目 ⇒ 红）。
 * ============================================================================
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const SRC = join(here, "..", "src", "client.js");
const source = readFileSync(SRC, "utf8");

/** 仓库根（worktree 根也算；`git ls-files` 与 cwd 无关，给的是**这个工作树**的文件）。 */
const root = execFileSync("git", ["rev-parse", "--show-toplevel"], { cwd: here, encoding: "utf8" }).trim();

/** ★ 后端源清单：走 `git ls-files`（**不是**目录遍历 ⇒ 不会走到 .worktrees 里别的分支）。 */
function backendFiles() {
  const out = execFileSync("git", ["ls-files", "app/src/main", "host/src/main"], { cwd: root, encoding: "utf8" });
  return out.split("\n").filter((f) => f.endsWith(".kt")).map((f) => join(root, f));
}

/** 剥掉 Kotlin 的注释（行注释、块注释、KDoc），但**保留字符串字面量**（含 `"""…"""`）。 */
function stripKotlinComments(src) {
  let out = "";
  let i = 0;
  while (i < src.length) {
    const three = src.slice(i, i + 3);
    const two = src.slice(i, i + 2);
    if (three === '"""') {
      const end = src.indexOf('"""', i + 3);
      const stop = end === -1 ? src.length : end + 3;
      out += src.slice(i, stop);
      i = stop;
      continue;
    }
    if (two === "//") {
      const nl = src.indexOf("\n", i);
      i = nl === -1 ? src.length : nl;
      continue;
    }
    if (two === "/*") {
      const e = src.indexOf("*/", i + 2);
      i = e === -1 ? src.length : e + 2;
      continue;
    }
    if (src[i] === '"') {
      let j = i + 1;
      while (j < src.length) {
        if (src[j] === "\\") { j += 2; continue; }
        if (src[j] === '"') { j += 1; break; }
        j += 1;
      }
      out += src.slice(i, j);
      i = j;
      continue;
    }
    out += src[i];
    i += 1;
  }
  return out;
}

/** 后端**代码**（注释已剥）里出现过的 snake_case 记号集合。 */
function backendCodeTokens() {
  const tokens = new Set();
  for (const f of backendFiles()) {
    const code = stripKotlinComments(readFileSync(f, "utf8"));
    for (const m of code.matchAll(/[a-z][a-z0-9]*(?:_[a-z0-9]+)+/g)) tokens.add(m[0]);
  }
  return tokens;
}

/** 面板**渲染文案**里的 snake_case 记号（跳过 CSS 变量与路径那种字面量）。 */
function panelTokens() {
  const tokens = new Set();
  for (const lit of source.match(/"([^"\\\n]*)"/g) ?? []) {
    const text = lit.slice(1, -1);
    if (text.startsWith("var(--") || text.startsWith("/") || text.includes("@deepseek")) continue;
    for (const m of text.matchAll(/\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\b/g)) tokens.add(m[0]);
  }
  return tokens;
}

/**
 * 允许的例外：**逐条登记理由**（条目数钉死；每条都必须是"确实不在代码里"的记号 ——
 * 躺着不用的死条目会让这张表慢慢变成垃圾场，所以它自己也是红的）。
 */
const ALLOWED_NON_CODES = [];
/** 豁免条目数**钉死**：加/删都必须改这个常量（reviewer 一定会看到）。 */
const ALLOWED_NON_CODES_PINNED_SIZE = 0;

test("★★ 面板渲染文案里提到的每个 snake_case 记号，都必须在后端**代码**里真实存在", () => {
  const backend = backendCodeTokens();
  const allowed = new Set(ALLOWED_NON_CODES.map((e) => e.token));
  const panel = [...panelTokens()].filter((t) => !allowed.has(t)).sort();
  assert.ok(panel.length > 0, "一个记号都没抽到 —— 抽取规则坏了（网会变成永远绿的摆设）");
  const missing = panel.filter((t) => !backend.has(t));
  assert.deepEqual(
    missing,
    [],
    "面板文案提到了后端代码里**不存在**的记号（后端已经变了，而文案还在描述它）：" + JSON.stringify(missing) +
      "\n（要真的加一个例外，请写进 ALLOWED_NON_CODES 并说明理由，同时改 ALLOWED_NON_CODES_PINNED_SIZE）",
  );
});

test("★ 例外表自己也要有牙：条目数钉死、每条要有理由、且**每条必须真的不在代码里**", () => {
  const backend = backendCodeTokens();
  assert.equal(ALLOWED_NON_CODES.length, ALLOWED_NON_CODES_PINNED_SIZE, "例外条目数与钉死值不一致");
  for (const e of ALLOWED_NON_CODES) {
    assert.ok(typeof e.why === "string" && e.why.length >= 20, "例外的理由太短（要能核对）：" + JSON.stringify(e));
    assert.equal(
      backend.has(e.token),
      false,
      "这条例外是**死条目**（后端代码里其实有这个记号）⇒ 该把它从例外表里删掉：" + e.token,
    );
  }
});

test("★★ 剥注释这件事本身要有效：那个只剩注释的码，必须在**代码**里查不到", () => {
  // 这一条是这张网的"牙"的自检：`device_from_config` 在 AppConfig.kt 里**只剩一行注释**
  // （解释它为什么消失）。若"剥注释"失效，这条会红。
  const backend = backendCodeTokens();
  assert.equal(backend.has("device_from_config"), false, "剥注释失效了：只剩注释的码被当成了存在");
  // 反向对照：真的还在发的码必须查得到（否则网会因为"剥得太狠"而误报）
  for (const alive of ["digest_mismatch", "challenge_mismatch", "trust_not_confirmed", "no_progress"]) {
    assert.equal(backend.has(alive), true, "这个码后端代码里明明有，却没查到（剥注释剥过头了）：" + alive);
  }
});

test("★ 后端清单来自 git ls-files（不含 .worktrees 里别的分支）", () => {
  const files = backendFiles();
  assert.ok(files.length > 50, "后端文件数太少，像是清单取错了：" + files.length);
  // 本测试自己就跑在 .worktrees/<name> 里，所以判据是「每个文件都在本次 root 之下」，
  // 而不是「路径里不许出现 .worktrees」——后者会永远红。
  const outside = files.filter((f) => !f.startsWith(root + "/"));
  assert.deepEqual(outside, [], "清单里有不属于本次工作树的文件（t56 的教训）：" + JSON.stringify(outside.slice(0, 3)));
  const nested = files.map((f) => f.slice(root.length + 1)).filter((rel) => rel.includes("/.worktrees/"));
  assert.deepEqual(nested, [], "清单里出现了嵌套的 .worktrees 路径：" + JSON.stringify(nested.slice(0, 3)));
});
