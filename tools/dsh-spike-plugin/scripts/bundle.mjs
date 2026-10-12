/*
 * OECM — P6 spike：把作者态源码包成 DSH 认得的**单文件自注册 lazy-CJS 产物**
 *
 * ============================================================================
 * 【这个脚本凭什么能替代那个未发布的共享 tsdown preset】
 *
 * 反推出来的产物协议只有**三件事**（其余都是打包器的实现细节）：
 *
 *   1. 整个文件是**一个** `window.__ModuleLoader__.load({ id, factory })` 调用；
 *   2. `id` = 包的 **npm 包名**（与 profile 里挂载的名字一致）；
 *   3. `factory(require)` 里：注入 `module`/`exports` 两个壳子，
 *      把 body 跑完，**返回 `module.exports`**。
 *
 * 也就是说：**包一层函数即可**。真正需要打包器的只有两件事，而它们都可以避免：
 *
 *   a. **多个源文件/第三方依赖** → 需要 bundle。
 *      ⚠️ 若只依赖**种子表**里的 9 个共享模块（react / react/jsx-runtime /
 *      react-dom / react-dom/client / cordis / dsh-client-store /
 *      dsh-client-ui-slots / dsh-client-ui-primitives / dsh-client-ui-dockkit），
 *      源码里的 `require("react")` 由**运行时**解析，不需要打包器参与。
 *      （另外的 DSH 包要走 package.json 的 `dsh.client.external` 声明，
 *        由运行时按需 loadBundle —— 本 spike 刻意一个都不用。）
 *   b. **JSX / TS 转译** → 需要编译器。
 *      ⚠️ 源码里**直接调 `jsx`/`jsxs`**（`react/jsx-runtime` 的导出）就不用 JSX 了；
 *      项目用 JS 写、不用 TS，就不用 tsc。
 *
 * 于是本脚本 = 读 src/client.js + 加信封 + 写 lib/client.js。
 * `--check` 模式比对产物与当前文件是否一致（用于 CI/复现验证）。
 *
 * ⚠️⚠️ `--check` 证明的**不是**"产物合法"（t61 的教训，Lead 真实踩过）：
 *    它的断言是"lib 可由 src **逐字复现**"，而**一个语法错误的 src 照样能被逐字复现**
 *    ⇒ 它挡的是"有人手工改过 lib"，**挡不住"src 本身写坏了"**。
 *    （实测：解冲突时把 `STATUS_STYLE` 写成 `DISABLED: {…},};` + 重复键，
 *      `--check` 照样通过，直到运行时才炸。）
 *    ⇒ 本脚本现在**两侧都做 JS 语法校验**（见 `syntaxCheck`）：作者态源码 + 生成/已发布的产物。
 * ============================================================================
 */
import { spawnSync } from "node:child_process";
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const pkgRoot = join(here, "..");
const pkg = JSON.parse(readFileSync(join(pkgRoot, "package.json"), "utf8"));

const source = readFileSync(join(pkgRoot, "src", "client.js"), "utf8");
const body = source.trimEnd();

/**
 * 取出源码里**真正的字符串字面量**（跳过注释），用来拦一类只有肉眼能发现的错：
 * **这个面板没有 markdown 渲染器**，字符串里写 `**` 只会把记号原样显示给用户。
 *
 * ⚠️ 为什么要有这道检查（而不是"小心一点"）：
 *    用户报的那一处（未跑标题）只是**一处**；实测同一个文件里还有 5 处
 *    （五条错误提示里各一个）。这类"渲染文本里的记号"靠 review 很容易漏，
 *    所以让 `--check` 直接失败。
 * ⚠️ 扫描器是够用即止的：模板串里的 `${…}` 会被当成字符串内容（无害，我们只找 `**`）。
 */
function renderedStrings(text) {
  const out = [];
  let i = 0;
  let mode = "code";
  let quote = "";
  let start = 0;
  const opened = () => text.slice(0, i).split("\n").length;
  while (i < text.length) {
    const c = text[i];
    const n = text[i + 1];
    if (mode === "code") {
      if (c === "/" && n === "*") { mode = "block"; i += 2; continue; }
      if (c === "/" && n === "/") { mode = "line"; i += 2; continue; }
      if (c === '"' || c === "'" || c === "`") { mode = "string"; quote = c; start = i + 1; i += 1; continue; }
      i += 1; continue;
    }
    if (mode === "line") { if (c === "\n") mode = "code"; i += 1; continue; }
    if (mode === "block") { if (c === "*" && n === "/") { mode = "code"; i += 2; continue; } i += 1; continue; }
    if (c === "\\") { i += 2; continue; }
    if (c === quote) { out.push({ line: opened(), text: text.slice(start, i) }); mode = "code"; i += 1; continue; }
    i += 1;
  }
  return out;
}

/**
 * ★★ JS **语法**校验（t61）：不引入新依赖，用同一个 node 自己的 `--check`。
 *
 * ⚠️ 为什么必须有它：`--check` 的另一条断言（"lib 可由 src 逐字复现"）对**语法错误的 src
 *    照样成立** —— 它证明"产物没被手工改过"，**不证明"产物能跑"**。两件事，别混。
 * ⚠️ 为什么用 `spawnSync` 而不是 `new Function(code)`：
 *    后者的报错是 V8 的一行消息，**没有行号与片段**（"让下一个人自己找"）；
 *    `node --check -` 把**行号 + 原行 + 插入符**都打出来（实测：`[stdin]:1` / `^`）。
 *    ⚠️ `--check -` 从 stdin 读，**不落临时文件** ⇒ 不会在 lib/ 里留垃圾。
 * ⚠️ 两侧都要验：作者态 `src/client.js` 与生成/已发布的产物（它们的损坏方式不同）。
 */
function syntaxCheck(label, code) {
  const r = spawnSync(process.execPath, ["--check", "-"], { input: code, encoding: "utf8" });
  if (r.error) throw r.error;
  if (r.status !== 0) {
    const excerpt = (r.stderr || r.stdout || "").trim().replace(/^Node\.js.*$/gmu, "").trimEnd();
    console.error(`✗ ${label} 有 JS 语法错误 —— 这一条与"--check 的逐字复现"是**两件事**：`);
    console.error(`    "逐字复现"只证明产物没被手工改过；**语法错误照样能被逐字复现**（t61 的教训）。`);
    console.error("    位置：");
    console.error(excerpt.split("\n").map((l) => "      " + l).join("\n"));
    process.exit(1);
  }
  return label;
}

/** 渲染文本里不许出现的记号（会**原样**显示给用户，因为面板没有 markdown 渲染器）。 */
const FORBIDDEN_IN_STRINGS = [/\*\*/u];

function lintRenderedStrings() {
  const bad = [];
  for (const s of renderedStrings(source)) {
    for (const pattern of FORBIDDEN_IN_STRINGS) {
      if (pattern.test(s.text)) bad.push({ line: s.line, text: s.text.slice(0, 80) });
    }
  }
  if (bad.length > 0) {
    console.error("✗ 渲染文本里出现 markdown 记号 `**`（本面板没有渲染器，会原样显示给用户）：");
    for (const b of bad) console.error(`    src/client.js:${b.line}  ${b.text}`);
    console.error("  改法：把强调换成真正的 <strong> 元素，或去掉记号（见 src/client.js 的文件头 ②）。");
    process.exit(1);
  }
  return renderedStrings(source).length;
}

/** 与已发布产物逐字对齐的信封（见 @deepseek-ai/dsh-client-ui-plugin-manager/lib/client.js 头部）。 */
const artifact = `window.__ModuleLoader__.load({
\tid: ${JSON.stringify(pkg.name)},
\tfactory: (require) => {
\t\tvar module = { exports: {} };
\t\tvar exports = module.exports;
\t\tObject.defineProperty(exports, Symbol.toStringTag, { value: "Module" });
${body
  .split("\n")
  .map((line) => (line.length > 0 ? "\t\t" + line : line))
  .join("\n")}
\t\treturn module.exports;
\t}
});
`;

const outPath = join(pkgRoot, "lib", "client.js");

// ★ 语法校验（两侧）：作者态源码 + 产物（`--check` 时验**已发布的那份**，生成时验**将要写入的那份**）
const checkMode = process.argv.includes("--check");
const current = checkMode ? readFileSync(outPath, "utf8") : artifact;
syntaxCheck("src/client.js", source);
syntaxCheck(checkMode ? "lib/client.js（已发布）" : "lib/client.js（将要写入的内容）", current);

const linted = lintRenderedStrings();

if (checkMode) {
  if (current !== artifact) {
    console.error("✗ lib/client.js 与 src/client.js 不一致：请运行 node scripts/bundle.mjs 重新生成");
    process.exit(1);
  }
  console.log("✓ lib/client.js 可由 src/client.js 逐字复现（" + artifact.length + " 字节）");
  console.log("✓ JS 语法：src/client.js 与 lib/client.js 两侧都通过 node --check");
  console.log("✓ 渲染文本检查：扫描 " + linted + " 个字符串字面量，没有 markdown 记号");
} else {
  writeFileSync(outPath, artifact);
  console.log("✓ 已生成 lib/client.js（id=" + pkg.name + "，" + artifact.split("\n").length + " 行）");
  console.log("✓ JS 语法：src/client.js 与 lib/client.js 两侧都通过 node --check");
  console.log("✓ 渲染文本检查：扫描 " + linted + " 个字符串字面量，没有 markdown 记号");
}
