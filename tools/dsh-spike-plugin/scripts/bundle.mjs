/*
 * NMLite — P6 spike：把作者态源码包成 DSH 认得的**单文件自注册 lazy-CJS 产物**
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
 * ============================================================================
 */
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const pkgRoot = join(here, "..");
const pkg = JSON.parse(readFileSync(join(pkgRoot, "package.json"), "utf8"));

const body = readFileSync(join(pkgRoot, "src", "client.js"), "utf8").trimEnd();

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

if (process.argv.includes("--check")) {
  const current = readFileSync(outPath, "utf8");
  if (current !== artifact) {
    console.error("✗ lib/client.js 与 src/client.js 不一致：请运行 node scripts/bundle.mjs 重新生成");
    process.exit(1);
  }
  console.log("✓ lib/client.js 可由 src/client.js 逐字复现（" + artifact.length + " 字节）");
} else {
  writeFileSync(outPath, artifact);
  console.log("✓ 已生成 lib/client.js（id=" + pkg.name + "，" + artifact.split("\n").length + " 行）");
}
