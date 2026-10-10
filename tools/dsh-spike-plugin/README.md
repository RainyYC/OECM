# DSH 客户端插件 spike（NMLite P6 最高风险项）

> **一句话结论：能复刻，而且不需要那个未随包发布的 tsdown preset。**
> 产物协议的全部要点只有"外层包一层 `__ModuleLoader__.load({id, factory})`"，
> 而这个信封可以**手写 6 行**。代价与风险清单见 §4/§5 —— **不是零成本**。

本目录是 P6 的**可行性证据**，不是要交付的产品功能。它回答一个问题：

> P6 的架构决定（管理面 = DSH 原生界面）成立与否，卡在"**monorepo 之外能否低成本复刻
> DSH 客户端插件的产物协议**"这一步。先把它证实或证伪。

**答案：证实。** 四条验收目标逐条有证据（§1），协议反推记录见 §2/§3，
"看起来能用但会在别处炸"的地方见 §5。

---

## §1 四条目标与逐条证据

| # | 目标 | 证据 |
|---|---|---|
| 1 | **能被 DSH 装载**（启动不报错） | 启动日志只有 `dsh web: http://127.0.0.1:3099/?token=…` 一行；页面 `errors` 与 `console` 均为空；服务端渲染的 HTML 里客户端清单含 `nmlite-dsh-spike/client.js`（`plugins/??…,nmlite-dsh-spike/client.js,…&rev=…` 的 preload 列表） |
| 2 | **在 `main` 槽位注册面板** | `document.querySelectorAll('[data-nmlite-spike="panel-root"]').length === 1`（点击侧栏后） |
| 3 | **侧栏 `sidebar.panellist` 出现入口** | `document.querySelectorAll('button[aria-label="NMLite"]').length === 1`；`evidence/sidebar-entry.png` 截图里侧栏第二行就是它（带自绘 SVG 图标） |
| 4 | **点击后渲染出可辨认内容** | 合成点击后 `aria-current="page"`、面板数 `1`、标题 `"NMLite spike OK"`、`now = 2026-10-10T12:25:22.579Z`（每秒刷新）、按钮 `点击计数：0` → 点击后 `点击计数：1`（**React 状态真的在工作**）；`evidence/panel-rendered.png` |

⚠️ 关于"点击"的一个**诚实说明**：我用 agent-browser 的**真实鼠标点击**
（`agent-browser click 'button[aria-label="NMLite"]'`）报了 `✓ Done`，但 `aria-current`
仍是 `null`、面板没渲染；改用页面内 `.click()` 后一切正常（同样的选择器、同一个页面）。
⇒ 判定为**测试工具侧的命中问题**（首启弹窗/提示层遮挡了坐标命中），**不是插件问题**：
同一次会话里用同样的 `.click()` 点内置的「插件」入口也能正常切面板。
若 P6 需要"真实鼠标点击"级别的证据，应当用带 `scroll-into-view` + 关掉所有弹窗后的
真实点击再跑一遍——我把它列进 §5 的"未覆盖"。

复现命令（`$D` 见 §6）：
```bash
# ① 启动（隔离 DSH_HOME + 非默认端口）
DSH_HOME=$PWD/.probe-dsh node $D/lib/bin.js --profile spike --port 3099 --no-open
# ② 浏览器验证（agent-browser 需要可写的 HOME/TMPDIR，见 §6 的坑）
HOME=$PWD/.probe-dsh XDG_RUNTIME_DIR=$PWD/.probe-dsh/run TMPDIR=$PWD/.probe-dsh/tmp \
  agent-browser open "http://127.0.0.1:3099/?token=<token>"
```
（token 在启动日志里；`DSH_HOME` 与端口都非默认，验证完进程已停、目录已删。）

---

## §2 产物协议是怎么反推出来的（读了哪些东西）

全部在**已安装的产物**里读，没有仓库源码：

1. **前端运行时**：`@deepseek-ai/dsh-web-frontend/dist/assets/index-*.js`
   - 找到 `window.__ModuleLoader__` 是**引导门面**：`o.create({boot, staticModules: rM(), loadBundle})`
   - 找到种子表 `rM()`，**逐项与任务给的 9 个共享模块一致**：
     `react` / `react/jsx-runtime` / `react-dom` / `react-dom/client` /
     `@deepseek-ai/cordis` / `@deepseek-ai/dsh-client-store` /
     `@deepseek-ai/dsh-client-ui-slots` / `@deepseek-ai/dsh-client-ui-primitives` /
     `@deepseek-ai/dsh-client-ui-dockkit`
   - 找到 `prefetchImmediateTier()`：`manifest.plugins.filter(p => p.immediately)`
     ⇒ **`dsh.client.immediately` 真的被读**（不是装饰）
2. **产物样板**：`@deepseek-ai/dsh-client-ui-plugin-manager/lib/client.js`（3785 行，完整页面）
   - 头部信封（`load({id, factory})` + `var module/exports` + `Symbol.toStringTag` + `return module.exports`）
   - 尾部注册段：`ctx.slots.inject("main", function*(){ yield ctx.slots.register({name:"main", key:PANEL_ID}, Page) })`
     与 `ctx.slots.inject("sidebar.panellist", () => ctx.slots.register({name:"sidebar.panellist", id:PANEL_ID, order:0, label:()=>t("panel")}, Icon))`
3. **纯 UI 插件的最小形状**（关键的一条，写在该包注释里）：
   `@deepseek-ai/dsh-client-ui-plan/lib/index.js` ——
   > "Pure UI plugin: **the empty apply exists so the plugin appears in the host cordis.yml / Loader**;
   >  the browser half ships via `exports["./client"]`, discovered through the package.json `dsh.client` declaration."

   ⇒ 两个推论，都被实测证实：
   (a) 宿主半边可以**空实现**，但**不能没有**；
   (b) **只有先挂进宿主插件表，浏览器清单才会收录它**（我漏挂时 HTML 里就没有我的 id）。
4. **槽位契约**：`@deepseek-ai/dsh-client-ui-slots/lib/types/index.d.ts`
   - `SlotComponent<P> = (props: P) => ReactNode` ⇒ 必须 React 函数组件
   - `main` 的派发键：layout 里 `renderSlot("main", {}, { entryKey: activePanelId })`
     ⇒ 面板注册的 `key` 必须等于侧栏条目的 `id`（同一常量）
   - 侧栏点击：`onClick: () => selectPanel(id)` ⇒ 点侧栏就是切 `activePanelId`
5. **清单来源**：不是猜的——我直接抓了服务端渲染的 HTML，
   preload 列表里出现 `nmlite-dsh-spike/client.js` 就是"被收录"的硬证据。

## §3 我手写的包装与产物差在哪（逐项对照）

`scripts/bundle.mjs` 做的事 = **源码加信封**。逐项说明：

| 产物里的东西 | 我的处理 | 必须照抄吗 |
|---|---|---|
| `window.__ModuleLoader__.load({ id, factory })` | 照抄 | **必须**。`id` 必须等于**包名**（清单用它做键） |
| `factory: (require) => {…}` | 照抄 | **必须**（`require` 由运行时注入，解析种子表） |
| `var module = { exports: {} }; var exports = module.exports;` | 照抄 | **必须**（源码按 CJS 写） |
| `Object.defineProperty(exports, Symbol.toStringTag, { value: "Module" })` | 照抄 | 建议照抄（让 `exports` 看起来像 ESM 命名空间，核心可能据此判断） |
| `return module.exports` | 照抄 | **必须** |
| 把 `require("react")` 的结果提前解构到 `let react = …` | **没做**（我在函数体内按需 `require`） | 不需要。那只是一种打包器的输出风格 |
| 多个源文件打成一份 + tree-shaking | **没做**（单文件、无第三方依赖） | 本 spike 不需要 |
| `//# sourceMappingURL=client.js.map` | 没做 | 可选（调试用） |
| chunk 协议（一个插件拆多个 js） | **完全没碰** | 本 spike 不需要：只有 bundle 超过体积阈值/有动态 import 时才会拆 |
| `dsh.client.external` | 写空数组 | 本 spike 不需要（只用种子表里的模块） |

**源码侧的两个关键选择**（都是为了"零构建"）：
1. **不写 JSX**，直接调 `require("react/jsx-runtime").jsx/jsxs` ⇒ 不需要 Babel/esbuild 转译；
2. **不用 CSS Modules / `dsh-client-ui-primitives`**，样式走内联 `style` ⇒ 不需要 CSS 管线。

### ⚠️ 哪些是"猜的"（老实说）

| 项 | 状态 |
|---|---|
| 信封三行 + `return module.exports` | **照抄**（逐字来自已发布产物） |
| `dsh.client` 的 `platform`/`inject`/`immediately` 字段语义 | **半猜**：`immediately` 的消费点在运行时里读到了（`prefetchImmediateTier`）；`inject` 的作用是"先把这些客户端包加载好"（按名字推断，没读到实现）；`platform: "web"` 只是照抄 |
| `external` 的语义与格式 | **猜的**：知道有 3 个已发布包声明了 `external`，但没读它的消费代码，本 spike 也没用到 |
| `inject = ["slots"]`（cordis 服务最小集） | **半猜**：由"我用了 `ctx.slots`"推出；实测够用（控制台无错） |
| `ctx.slots.inject(name, function*(){ yield register(...) })` 的生成器写法 | **照抄**（样板就这么写）；用普通函数返回 handle 应当也可以，没试 |
| `register` 的必填字段（`key`/`id`/`order`/`label`） | **半猜**：从样板里"取最小集"，实测 `{name, key}` 与 `{name, id, order, label}` 够用 |
| 是否需要 `locale`/`store`/`inject` 这些可选字段 | **不需要**（实测：不写照样渲染；写了会多依赖一个 `locale` 服务） |

## §4 成本结论：能，但代价是 X

**能。不需要那个未发布的共享 tsdown preset** —— 它的作用只是"打包 + 加信封"，
而信封是 6 行、打包在本场景下可以完全避免（只用种子表模块 + 不用 JSX）。
`scripts/bundle.mjs` 只有 ~70 行（含注释），`npm run verify` 能证明产物可由源码**逐字复现**。

代价（X）：

1. **只能依赖种子表里的 9 个模块**。要用别的 DSH 客户端包（`@deepseek-ai/dsh-client-*`、
   api-remotes 等），必须走 `dsh.client.external` 声明，**而它的语义我只确认到"存在"**
   （3 个已发布包在用）——这是第一个需要真机试错的地方。
2. **不能用 JSX / TS / CSS Modules / 任何构建期生态**（除非自己补一个 esbuild 步骤）。
   手写 `jsx(...)` 嵌套是可读性问题；样式只能内联或运行时注入 `<style>`。
   对"薄插件 + iframe 嵌自托管 Vue3"这条备选方案而言，这个代价其实**不是问题**；
   对"要在 DSH 原生界面里做完整三屏"而言，它是**实打实的开发效率损失**。
3. **每次都要手动解释"为什么有这个空 apply"**：宿主半边空实现是**必需的**（§2.3），
   后人删掉它 = 插件静默消失（浏览器清单不收录）。已写进 `lib/index.js` 注释。
4. **本地安装路径要绕一下**：`dsh plugin add <本地目录>` 默认往**真实 pnpm store** 写，
   在只读环境里直接 `EROFS` 失败；我用 `--store-dir`/`--cache-dir` 指到临时目录才成功。
   生产部署（真装进用户 profile）需要可写的 store 或一个私有 registry —— **这条与 P6 方案无关，
   但会影响"怎么把它交付给运维"**。

## §5 看起来能用、但会在别处炸的地方（已知风险）

1. **不挂宿主半边就什么都不发生**（且不报错）：插件目录里放好包、`dsh.client` 也声明了，
   但 profile 里没有它的行 ⇒ 浏览器清单里永远没有它，**控制台也不会有错误**（最难查的形态）。
   这次的踩坑记录：我第一次只做了 `dsh plugin add`（当时输出的是
   "declares no dsh.bundle — installed as a plain dependency, not a profile layer"），
   HTML 里就没有我的 id；补了 `cordis.patch.yml` 的 `- insert:` 之后才出现。
2. **改 `cordis.patch.yml` 不能直接"加一行插件"**：那份文件是**按 id 打补丁**的
   （`entry "nmlite-dsh-spike" not found`），新增要写成 `- insert: [...]`。
3. **单独取 `plugins/<pkg>/client.js` 是 404**：客户端 bundle 是**合并**请求
   （`plugins/??a/client.js,b/client.js&rev=…`），不是每包一个 URL。
   任何"按包名去 fetch 产物"的部署假设都是错的。
4. **`immediately` 不是免费的**：它为 `true` 时进"启动即预取"档 —— 大插件会拖慢首屏。
   本 spike 只有 3.5KB，故选 `true` 以求"最不容易失败"；真插件应当评估。
5. **没有版本兼容契约**：我照抄的是 0.2.0-rc.2 的产物形制。它**没有发布**任何
   "客户端插件产物协议"的规范（这正是本任务的前提），故 DSH 升级后信封里任何一项变了，
   我们**不会有编译期报错**，只有运行期静默失效。⇒ **建议 P6 把这个 spike 当回归探针**：
   每次 DSH 升级跑一次 §1 的四条断言。
6. **未覆盖**（明确声明）：真实鼠标点击（见 §1 的说明）、多文件/有第三方依赖的 bundle、
   `external`、chunk 拆分、HMR、打包后的 CSP/完整性校验路径。

## §6 环境、安全与清理

- **用的是哪一个 dsh（绝对路径，0.2.0-rc.2）**：
  `/home/rainy/.local/share/pnpm/global/5/.pnpm/@deepseek-ai+dsh@0.2.0-rc.2_1fba91b8fed091b0055a23ea531d7f52/node_modules/@deepseek-ai/dsh/lib/bin.js`
  （`node <该路径> --version` → `0.2.0-rc.2`）
  ⚠️ **PATH 上的 `dsh` 是 0.1.2-rc.1**（`/home/rainy/.nvm/.../lib/node_modules/@deepseek-ai/dsh/lib/bin.js`），
  它没有 `--from-default-profile`，**本 spike 一次都没用它**。
- **隔离**：全程 `DSH_HOME=/home/rainy/NMLite/.probe-dsh`（profile 名 `spike`），
  端口 `3099`（非默认），`--no-open`，`--store-dir`/`--cache-dir` 都指向 `.probe-dsh`。
- **"没碰过真 DSH"的证据**（会话窗口内）：
  - DSH 安装目录：`find <dsh 安装目录> <dsh-web-app 目录> <nvm 全局 @deepseek-ai> -mmin -180` → **空**
  - 真实 pnpm store：`find ~/.local/share/pnpm/store -mmin -180` → **空**
  - 真实 `~/.dsh`：`profiles/`（`2026-09-23` 与 `17:19`）与 `settings.yaml.imported` **未变**；
    窗口内被写的只有 `sessions/`、`storages/cost-meter`（**本 harness 会话自己的记录**）
    与 `attachments/`（图片缓存）——**不是**我启动的那个 DSH 实例所为（它只写 `.probe-dsh`）。
- **收尾**：GUI 进程已停（端口释放），`.probe-dsh/` 已删除。本目录保留两张截图作为证据。

### 一个环境坑（值得记）

`agent-browser` 默认要在 `$HOME` 下建 socket 目录，在**只读 `$HOME`** 的环境里直接
`Failed to create socket directory: Read-only file system`。解法是把 `HOME`/`XDG_RUNTIME_DIR`/`TMPDIR`
都指向工作区内的目录（本 spike 用 `.probe-dsh/`）——**不要**为此提权，改环境变量即可。
