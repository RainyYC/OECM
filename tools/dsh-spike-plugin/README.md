# DSH 客户端插件 spike（OECM P6 最高风险项）

> **一句话结论：能复刻，而且不需要那个未随包发布的 tsdown preset。**
> 产物协议的全部要点只有"外层包一层 `__ModuleLoader__.load({id, factory})`"，
> 而这个信封可以**手写 6 行**。代价与风险清单见 §4/§5 —— **不是零成本**。

## ⚠️ 现状（2026-10-19 更新：本文的**界面描述**已过时，协议部分仍有效）

本文主体是 **P6 产物协议**的可行性证据（`__ModuleLoader__.load(...)` 信封、宿主半边、
代理、错误码）——这些**没有变，照读**。但凡是**描述面板界面**的段落**已经过时**：

| 项 | 文中（旧） | 现在 |
|---|---|---|
| 导航 | 一个设备页里塞四个标签（状态/巡检/交叉管理/管理） | **真正的页面**：设备清单 / 设备 / 加设备 / 报告；设备页有**三个**标签（设备 / 巡检 / 交叉，「交叉」需 `device.read`） |
| 加设备 | 表单出现在**列表页顶部**，四步向导 | **独立页面**，**三步**（① 连接 → ② 指纹 → ③ 凭据），有「上一步」 |
| 指纹 | 取指纹与人工确认分两页，可手填指纹 | **同一页**，进入**自动取一次**，只显示完整指纹；**手填路径已删除** |
| 管理操作 | 第四个标签 | 设备页头「管理操作」打开的**右侧抽屉**（不是标签） |
| 交叉管理 | 一个标签 | 独立「交叉」页签，**有真实数据源**：只读路由 `GET /api/devices/cross-links?id=`（现读设备的一次 `links` 取数，不是巡检快照）；无数据时是中性空态，取不到时是后端的 502 原话（绝不画成空表） |
| 布局 | 全部内联样式 | 追加 `OECM_LAYOUT_CSS` 布局层（含 `@media (max-width:900px)`）；颜色仍全走令牌 |
| 巡检报告 | 全局"最近一份" | 面板按设备取（`inspection-report?id=…`）；后端 `?id=` 已上线，过渡期的回落链与「临时取法」提示已删 |

不打算重写全文：协议那部分是本目录存在的理由，逐段改界面描述会把它变成"什么都讲一点"的文档。
**界面请以 `src/client.js` 为准，本文只作协议参考。**

本目录是 P6 的**可行性证据**，不是要交付的产品功能。它回答一个问题：

> P6 的架构决定（管理面 = DSH 原生界面）成立与否，卡在"**monorepo 之外能否低成本复刻
> DSH 客户端插件的产物协议**"这一步。先把它证实或证伪。

**答案：证实。** 四条验收目标逐条有证据（§1），协议反推记录见 §2/§3，
"看起来能用但会在别处炸"的地方见 §5。

---

## §1 四条目标与逐条证据

| # | 目标 | 证据 |
|---|---|---|
| 1 | **能被 DSH 装载**（启动不报错） | 启动日志只有 `dsh web: http://127.0.0.1:3099/?token=…` 一行；页面 `errors` 与 `console` 均为空；服务端渲染的 HTML 里客户端清单含 `oecm-dsh-spike/client.js`（`plugins/??…,oecm-dsh-spike/client.js,…&rev=…` 的 preload 列表） |
| 2 | **在 `main` 槽位注册面板** | `document.querySelectorAll('[data-oecm-spike="panel-root"]').length === 1`（点击侧栏后） |
| 3 | **侧栏 `sidebar.panellist` 出现入口** | `document.querySelectorAll('button[aria-label="OECM"]').length === 1`；`evidence/sidebar-entry.png` 截图里侧栏第二行就是它（带自绘 SVG 图标） |
| 4 | **点击后渲染出可辨认内容** | 合成点击后 `aria-current="page"`、面板数 `1`、标题 `"OECM spike OK"`、`now = 2026-10-10T12:25:22.579Z`（每秒刷新）、按钮 `点击计数：0` → 点击后 `点击计数：1`（**React 状态真的在工作**）；`evidence/panel-rendered.png` |

⚠️ 关于"点击"的一个**诚实说明**：我用 agent-browser 的**真实鼠标点击**
（`agent-browser click 'button[aria-label="OECM"]'`）报了 `✓ Done`，但 `aria-current`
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
   preload 列表里出现 `oecm-dsh-spike/client.js` 就是"被收录"的硬证据。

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
   （`entry "oecm-dsh-spike" not found`），新增要写成 `- insert: [...]`。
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
- **隔离**：全程 `DSH_HOME=/home/rainy/OECM/.probe-dsh`（profile 名 `spike`），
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

---

# t33 收口：渲染**真实的**巡检报告（宿主半边代理）

> 把 t31 的插件与 t32 的只读 HTTP 面接起来。**令牌不进浏览器**，面板渲染的是真报告。

## §7 链路与配置

```
浏览器（DSH 里的 React 面板）
   ↓ fetch `/oecm/inspection-report`（同源、**无令牌**）
DSH 宿主进程（本插件的 lib/index.js：读 0600 令牌文件 → 带 Bearer 调 OECM）
   ↓
OECM host 的只读 HTTP 面（127.0.0.1:3921，Bearer 鉴权）
```

profile patch 的那一行（`config` 由插件的 `apply(ctx, config)` 收到）：

```yaml
- insert:
    - id: oecm-dsh-spike
      name: oecm-dsh-spike
      config:
        apiBase: 'http://127.0.0.1:3921'          # 只允许回环（要跨机须显式 allowNonLoopback）
        tokenFile: /abs/path/api-auth.tsv          # ★ 只放**路径**，不放令牌
```

**★ 令牌不进浏览器**的三条落点：
1. 浏览器只 fetch **本插件的同源路由**（实测网络面板里唯一的请求是
   `GET http://127.0.0.1:3099/oecm/inspection-report`，**没有**对 3921 的直连、**没有** Authorization 头）；
2. 令牌只在宿主进程里存活，随每次请求从 0600 文件读（**不进**配置、不进日志、不进响应体）；
   有 23 条 `node --test` 断言盯着"成功/失败两条路径的响应体里逐字不含令牌"
   （19 条宿主半边 + 4 条 `bundle.mjs` 的**语法校验**用例，见 `test/bundle-syntax.test.mjs`）；
   ⚠️ 跑法用 `node --test tools/dsh-spike-plugin/test/*.test.mjs`
   —— `node --test <目录>` 在 Node 24 上会被当成模块路径（MODULE_NOT_FOUND），实测过；
3. 页面里 grep 不到 `Bearer` / 令牌 / `3921`（DOM 断言）。

**⚠️ 配置纪律**：`token` / `apiToken` / `authorization` / `secret` / `password` / `apiKey` 之类
的键**一律拒绝启动**（不是忽略），`tokenFile` 填成令牌本体（不是路径）同样拒绝。
实测（见 `evidence/dom-assertions-t33.txt` §3）：把 `token:` 写进 config ⇒
`1 entry did not activate` + 一条指明"只接受令牌文件路径"的错误。

## §8 ⚠️ 本插件自建路由的**前提**（不读这段会误判它的保护等级）

DSH 的 webserver **只做路由分发，不代劳鉴权**。所以：

> `/oecm/inspection-report` 的**可达性完全等于"谁能打开这个 DSH 页面"**
> —— 在"DSH 只监听回环 + operator 的浏览器会话"这个前提下可接受；
> 它**不是**"自带保护"的路由，保护等级**低于** OECM 自己那条要 Bearer 令牌的回环 API。

能读到的只有**只读报告**（本插件没有任何写路径、没有触发巡检的能力），
但任何要把它暴露到更大范围的部署，**必须先补上鉴权**。

## §9 面板怎么落三条硬性纪律

| 纪律 | 落法 | 证据 |
|---|---|---|
| **① 不另发明状态名** | 只渲染后端给的字符串：`STATUS_STYLE` 的键就是 `PASS/FAIL/OBSERVED/DATA_MISSING/SKIPPED_ROLE/SKIPPED_IDLE_CROSS`；未登记的状态落到 `?` + **原名** + "本面板未登记，不猜好坏" | DOM 断言里状态名清单恰好是后端那 6 个 |
| **② 观测值不得着绿、且一眼可分** | **三重信号**：颜色（`OBSERVED` 蓝 `rgb(29,78,216)` vs `PASS` 绿 `rgb(21,128,61)`）、字形（`●` vs `✓`）、文字（`OBSERVED` 后附"观测值 · 不是结论"）；`notRun` 另成一块**虚线灰底**区域，标题就是"⊘ 未跑 N 项：这些项**没有结论**"，绝不是绿色/已完成态 | DOM 断言逐状态抓了 `color` 与 `glyph`；截图对比 |
| **③ 不替后端判定** | 面板**只呈现**：不做健康度汇总、不按 FAIL 数给结论、不推导严重级别、不改名。页面上每个数字都是 API 字段或它的一次计数（`results=95` 与 8 项之和相等、`fail=5` 与各项 FAIL 之和相等——**没有前端重算**） | 计数与 API JSON 逐项相等；页脚写明"只呈现后端结论，不做判定" |

## §10 三条边界的实测表现

| 边界 | 面板显示 | 判据 |
|---|---|---|
| OECM 起了但**没跑过巡检** | `NO_REPORT` + "本次 OECM 启动以来还没跑过 `check run`…HTTP 面不会替你触发巡检" | 面板里**没有**空表（`[data-oecm-spike="check"]` 数量 0） |
| OECM **不可达** | `API_UNREACHABLE` + "检查 OECM 是否在跑、端口与 apiBase 是否一致" | 与鉴权问题**不同 code** |
| **令牌错** | `AUTH_REJECTED` + "令牌取自 …api-auth.tsv 的 human 那一行…" | 与网络不通**不同 code**；页面上不出现那个错令牌 |

截图：`evidence/boundary-no-report.png` / `boundary-unreachable.png` / `boundary-auth-rejected.png`。

## §11 ⚠️ 缺口（已上报 lead，**没有**自行改 Kotlin）

1. **报告与只读面无法并存（本笔最大的缺口）**：
   `ReportHub` 是**进程内内存**对象，写入点只有一处
   （`app/src/main/kotlin/com/oecm/app/CheckRun.kt:239 runtime.reportHub.put(report)`），
   而 `check run` 打印完报告就**退出**；`serve` 起不到报告。
   ⇒ 生产上**没有任何办法**让"带 HTTP 面的常驻进程"持有最近一次报告，
   运维看到的面板永远是 `NO_REPORT`（除非用本笔那个"把 stdout 停住"的验收夹具——
   那显然不是运维手段）。
   **建议的最小修法**（任一）：`check run --serve`（跑完不退出，继续供只读面）、
   或 `serve --check-once <device>`（启动后跑一次再常驻）、或让报告落盘并让 hub 从盘恢复。
   ⚠️ 这条不改，`t32` 的 HTTP 面在真实运维里**取不到数据**。
2. **报告 JSON 里没有检查项名称**：任务是"每项的 checkId / **名称** / 计数"，
   而 `renderReportJson` 只给 `checkId`。我**没有**在插件里自建名称表（那会与 §14.3 漂移，
   也违反"不替后端造事实"）：面板显示 `检查项 <id>`。建议 API 增加 `name` 字段。
3. **`notRun` 的口径文本目前写在插件里**（"什么意思 + 该谁处理"）：
   它是后端 KDoc 的**转述**，存在漂移风险。理想做法是 API 把 `meaning`/`owner` 一起给出来；
   现在的兜底是"未登记的原因如实显示原名 + 提示本面板未登记"。
4. 一个观察：**插件没挂载时面板根本不出现**（侧栏入口也来自插件），
   故代码里那条 `PLUGIN_ROUTE_UNAVAILABLE` 实际是**防御性**分支——
   用户看到的不是白屏，而是"侧栏里没有 OECM"。

---

# t39 面板 UI：修了什么、以及**别再退回**的约定

> 用户在真机浏览器里看了面板，给了五条意见。这一节记的是**改动与踩过的坑**，
> 以及**布局/排版上必须遵守的约定**（下次改面板前先读这一节）。
> 完整证据（改前/改后 DOM 断言 + 截图）在 `evidence/dom-assertions-t39.txt`。

## §12 ⚠️ 布局约定：**根撑满 + 内部滚动体自己滚**

DSH 的主槽位把面板放进一个**固定高度 + `overflow: hidden`** 的 flex 列
（实测 `.centerCol`：`height=633px`、`overflow-y: hidden`；文档本身也不滚）。
上一版把根 div 写成 `display:block; min-height:auto` ⇒ 它按内容长到 12180px、
超出部分被裁掉，而**没有任何元素是可滚的** —— 用户看到的就是"页面滚不动、下部看不到"。

**必须照 DSH 自己的页面（会话页实测 idiom）写**：

```
根     : height:100%; min-height:0; display:flex; flex-direction:column; overflow:hidden
滚动体 : flex:1 1 0%; min-height:0; overflow-y:auto        ← 内容全放这里
```
⚠️ `min-height: 0` 是关键（flex 子项默认 `auto`，不写它内容仍会把滚动体顶大）。
⚠️ 验收标准不是"加了 overflow"，而是**滚到底时最后一行 + 页脚都在视口内**（本笔实测：底边 566 / 613 ≤ 633）。

## §13 ⚠️ 渲染文本里**不许有 markdown 记号**

这个面板**没有 markdown 渲染器**：字符串里写 `**` 只会把记号原样显示给用户。
`scripts/bundle.mjs` 现在会**扫描字符串字面量**并在发现记号时**让构建失败**（两个入口都拦）：

```
$ node scripts/bundle.mjs --check
✓ 渲染文本检查：扫描 414 个字符串字面量，没有 markdown 记号
```
- 我自己的强调：用真正的 `<strong>`（不要记号）；
- **后端文本**（`detail` 等）里的记号：`withEmphasis()` 只解析 `**` 并输出 `<strong>`
  （**不碰 innerHTML**；记号本身用 `"*"+""` 拼出来，避免被上面那道检查误拦）。
  ⚠️ 这一条是**必须**的：实测一次报告里后端 detail 自带 **78 处** `**` ——
  只修自己的字符串，用户还会在别处看到同样的毛病。
- ⚠️ 别用 `MarkdownText` 原语来渲染这些**表格单元格里的一行事实**：它面向整篇文档
  （段落/代码块/KaTeX/块级间距），会带进不该有的排版。

## §14 时间戳、按钮、排版：照 DSH 抄，别自创

- **时间**：本地时区到秒（`2026-10-11 19:54:16`），**原始 ISO 放 `title`**（排障要精确值）；
  三处时间（巡检开始 / OECM 收到 / 本页取数）**各带标签**；取数时间额外给相对时间
  （原语 `relativeTime` 的分档）。⚠️ 不要直接渲染 ISO + 纳秒。
- **按钮**：用原语 `Button`（`variant="outline" size="md"` ⇒ 36px/12px 圆角，
  与侧栏"新会话"38px/12px 同族）。⚠️ **不要**用原生 `<button>` 自画。
- **状态标签**：用原语 `Tag` 的既有语义色板——`PASS=success`（绿）、`FAIL=danger`（红）、
  **`OBSERVED=info`（蓝！）**、`DATA_MISSING=warning`、`SKIPPED_*=neutral`。
  ⚠️ 纪律②（观测值不得着绿、且与 PASS 一眼可分）就是靠这条**落在色板选择上**的。
- **排版**：字号 16/14/12、字重 500/400、间距 4/8/12/16/20；
  颜色**一律**走 `--dsw-alias-*` token（`label-primary/secondary/tertiary`、`border-l2/l3`、
  `bg-base/bg-layer-1`、`state-warn-label`、`state-error-primary`），不要写死 hex。
- ⚠️ 原语里**没有**版式容器（`Card`/`Section`）与 `Text`/`Heading`/`Typography`：
  层级只能靠"字号/字重/间距 + token"手写（已上报；不要再自创一套配色或圆角）。

---

# t41 折叠：语义与实现约定（改折叠前先读这一节）

> 用户："每个检查项应能独立折叠，否则一百多个端口全排出来难以滚动。"
> 在 `real-field`（1727 条结论）下实测：默认折叠 **1012px** vs 全部展开 **170028px**。

## §15 折叠语义（**这是本节的正式定义**，与代码里的注释同源）

1. **默认全部折叠**：一进面板先看到**一行一项**的全貌（预览环境是 12 行：8 项有结果 + 4 项未跑），
   不展开任何结论。折叠行在折叠与展开两种状态下**都**显示「编号 + 名称 + 各状态计数胶囊」，
   左侧还有一颗状态点（规则见 §16）——数字与状态名都是后端 `status` 的计数/原名。
2. **单项独立**：每行一个原生 `<details>`/`<summary>`（受控 `open`），
   点标题行（或聚焦后按 Enter/Space）切换**它自己**。未跑项也是同一层的一行。
3. **全局按钮是「覆盖式」**：文案按"是否**所有**行都已展开"决定显示 `全部折叠` / `全部展开`
   （0 行时不算展开，避免文案反着来）。
   按一次 ⇒ 把**所有**行设成同一个目标状态，因此**会覆盖**之前单项的手工选择；
   之后单项仍可自由开关 —— 也就是说"全局是批量赋值，不是模式开关"。
4. **★ 折叠状态抗「重新取一次」**：状态按 `checkId` 记在面板里，取数 effect **从不碰它** ⇒
   点 `重新取一次` 只刷新数据，**展开集合逐项保留**（实测：展开 3/11 → 重取 → 仍是 3/11，
   而"本页取数"时间已更新，证明真的重取过）。
5. **唯一的重置时机：换设备**（`report.device` 与上一次不同）。
   理由：换了设备就是换了一个报告上下文，沿用上一台的展开集合（与筛选项）没有意义；
   **同一台设备重跑巡检不重置** —— 那正是用户不想被折叠回去的场景。
6. **可访问性**：由原生元素提供 —— `<summary>` 可 Tab 聚焦、Enter/Space 切换，
   读屏有展开态（另显式挂 `aria-expanded`）；**筛选项**是 `<button>` + `aria-pressed`。
   ⚠️ 全局按钮仍有 `aria-controls="oecm-checks"`（`Button` 会透传 `...rest`）；
   `summary` 与自己的 `details` 的控制关系是结构自带的，不需要再挂一遍。
7. **纪律不变**：折叠只是呈现方式 —— 状态名、计数、结论一个字都没动；
   折叠时**不渲染**结论行（`ReportRow` 只在 expanded 时挂 body），所以省下的不只是高度。
   ★ 逐条结论用**形状 + 颜色 + 措辞**三样区分状态（勾/叉/信息圈/减号圈…），不只靠颜色。
   ★ 顶部**筛选项**（全部 / 仅未通过 / 观测 / 跳过 / 缺失）只决定哪些行显示；
   每颗筛选项上的数字 = 点下去会显示的行数，**不动任何计数、不改写任何状态**。
   ★ **状态点按后端报的计数取色**（`t42` 修正，规则见 §16；这里原来那条写错了）：
   `FAIL>0` ⇒ 红（优先），无 FAIL 且 `PASS>0` ⇒ 绿，无 FAIL 且 `PASS==0` ⇒ 中性灰。
   ⚠️ 曾经写成"没有 FAIL 就一律灰"，结果 `PASS=276` 的项与 `OBSERVED=284` 的项长得一样 ——
   那不是"不替后端下结论"，而是**把后端报出来的 PASS 抹掉了**。

## §16 状态点取色规则：**优先级阶梯**（t48 定稿；t42 那一版已被用户实测否决）

标题行标记按**后端报的实际计数**走一条**优先级阶梯** —— 判据是"后端到底报了什么"，
且**不同的事实必须给不同的信号**：

| 优先级 | 条件 | 标记 | 含义（也是 `aria-label` 的文案） |
|---|---|---|---|
| 1 | `FAIL > 0` | 🔴 `error`（红） | `存在 FAIL 结论（N 条）` |
| 2 | `DATA_MISSING > 0` | 🟠 `warning`（橙） | `有 N 个叶子没读到 —— 这一项没被完整检查` |
| 3 | `PASS > 0` | 🟢 `done`（绿） | `有 PASS 结论（N 条）` |
| 4 | `OBSERVED > 0` | 🔵 **info 图标**（蓝） | `只有观测值、没有结论（OBSERVED=n · 跳过 m 条）` |
| 5 | 其余（只有 `SKIPPED_*`） | ⚪ `idle`（灰） | `全部不适用（跳过 N 条）—— 没有结论可看` |

★ **① `DATA_MISSING` 必须排在 `PASS` 之上**：`"9 条通过 + 1 条没读到"` 与 `"10 条都通过"`
是**不同的事实**，前者**不可当全绿**。"有叶子没读到"恰恰是**有话说**，
而灰应当留给"没什么可说"（只有不适用）。

★ **② 绝不在没有 PASS 时给绿**（纪律③：UI 不替后端判定）——
守门用例是 real-field 的**检查项 11**（`OBSERVED=126 SKIPPED_ROLE=158`、无 PASS）：
它**不许变绿**。t42 的错不是"给了灰"，而是**把三种不同事实混成同一个灰**；
t48 的修法是给它们各自的色，不是把某一种提成绿。

### 这个规则被写错过两次，都是"推宽了"（留痕，免得再来第三次）
- **t41**："没有 FAIL 就一律灰" ⇒ `PASS=276` 的项与 `OBSERVED=284` 的项长得一模一样
  —— 把后端报出来的 PASS **抹掉了**。
- **t42**："有 PASS 给绿、其余灰" ⇒ 又把 `DATA_MISSING`（**没检查完整**）与
  `SKIPPED`（**按设计不适用**）混成同一个信号，"一眼扫出哪项要看"的作用被抹掉（用户实测反馈）。
- **t48**（本版）：五种情形五种信号；判据始终是"后端报了什么"，且**阶梯顺序有理由**。

### ⚠️ `StateDot` 没有 info/蓝 这一档（已回报 Lead）
`StateDot` 的词表是 `done | warning | ongoing | error | idle`，实测：
- 写 `success`（**那是 `Tag` 的 tone 词表**）⇒ CSS 里没有对应规则 ⇒ 点**静默退回继承色（灰）**，
  而 `data-state` 属性看上去还是对的 ⇒ **必须量实际 computed 颜色**（t42 教训）。
- `ongoing` **不是可区分的蓝**：它渲染成一个**旋转的转圈 SVG**，颜色解析为
  `--dsw-alias-label-tertiary` = `rgb(129,133,140)`（灰），而且语义是"进行中"——
  用来表示"观测值"是错的。
⇒ 第 4 档：**自绘一个几何与 `StateDot` 完全一致的小圆点**（Lead 裁决，见下），
  颜色用主题语义 token `--dsw-alias-state-business-primary`（实测 `rgb(65,118,230)`）——
  ⚠️ 这正是原语 `Tag[data-tone='info']` **自己用的那个 token**，
  所以"标记"与结论行上的 `OBSERVED` 标签**同源同色**（实测两者都是 `rgb(65,118,230)`），
  **没有硬写任何 hex**。

**为什么最终是自绘圆点，而不是 info 图标**（Lead 裁决，记下来免得以后又被"用原语"带偏）：
- 这一列是**竖着扫**的，混进一个 14px 图标 ⇒ **那一列就不成列了**，
  而本功能的用途正是"一眼扫出哪项要看"——**为了"用原语"破坏可扫性，是手段压过了目的**。
- `StateDot` 确实没有 info 档 ⇒ **这一档的"原语"就是那个 theme token**（语义色源没变）。
- 颜色一致性是**结构保证**的（同一个 token），与标记形状无关 ⇒ 换形状不损失任何东西。
- 几何照抄 `StateDot`：外层 **10px 定位槽**（`position:relative;display:inline-block;flex:none`）
  + 内层 **`inset:20%` 的圆**（视觉 6px 实心圆，`border-radius:50%`），取色走 `currentColor`。
- ★ **实测五档形状指纹去重 = 1**（`10/10/6/6/50` = 槽 10×10、画出 6×6、圆角 50%），
  颜色去重 = 5 ⇒ "**看起来就是一列**"这件事**有断言**，不是靠感觉。

### 其它
- ⚠️ **SKIPPED 保持中性**：语义是"不适用"，用户抱怨的是"与 PASS 分不开"，不是"它该有颜色"。
- ⚠️ 点与标签**必须同一套语义色**：`STATUS_STYLE` 里 `PASS=success` / `FAIL=danger` /
  `DATA_MISSING=warning` / `OBSERVED=info` / `SKIPPED_*=neutral`，
  实测标记色与标签色逐一对上（橙 `rgb(245,158,11)`、蓝 `rgb(65,118,230)`…）。
- ★ **色彩不是唯一载体**（色盲可达性）：标记外面包了一层 `span[role="img"]`，
  带 `aria-label` + `title`，**五种情形各说各的**（上一版三种事实共用一句话，那本身就是失真）。
  另加 `data-oecm-spike="check-dot"` 与 `data-dot-state`（取值 `error|warning|done|info|idle`）两个勾子。
  （⚠️ `StateDot` 的 props 是白名单、**不透传** `title`/`aria-label`，所以只能包一层。）

### 验收怎么做的（量颜色，不看属性）
`real-field` + 一份**临时判据配置**（把检查项 6 的 4 个 ST 口写进它本来就有权声明的
`not_applicable_ports` ⇒ 该项 284 条结论**全是** `SKIPPED_ROLE`）⇒ **一屏同时出现五种颜色**。
实测（computed color）：红 `rgb(236,19,19)` / 橙 `rgb(245,158,11)` / 绿 `rgb(34,197,94)` /
蓝 `rgb(65,118,230)` / 灰 `rgb(212,212,212)`，**去重后 5 种**。
证据：`evidence/dom-assertions-t48.txt`、`evidence/ladder-five-colors.png`。

## §17 状态词汇表要跟住后端：`SKIPPED_UNUSED`（t54）

`t52` 给 `CheckStatus` **追加了序号 8 的 `SKIPPED_UNUSED`**（"**范围跳过**"：本项的【范围】
不覆盖这个对象，由配置口径判定，故本项不评估它）。面板随即**不认识**它了 ——
好在它当时落的是 `UNKNOWN_STYLE`（`outline` + "未登记的状态…不猜好坏"）⇒
**既没着绿、也没猜好坏**，所以那是**外观问题**，不是正确性问题。

补上这一行时，有三条纪律**不能破**（改措辞可以，破纪律不行）：

| 纪律 | 为什么 | 本笔怎么满足 |
|---|---|---|
| **不得着绿** | 它是"**没评估**"，不是"通过"（纪律③，见 §16） | `tone: "neutral"` —— 实测 `rgb(97,102,107)` 中性灰，而绿是 `rgb(34,197,94)` |
| **不得暗示"不适用"** | 维护侧 R15 的原话："未使用并不天然意味着 FAIL，**也不天然意味着不适用**"——"该不该被使用"是**规划问题**，本项判不了 | 文案里明写"**不是「不适用」**"，措辞与 `t52` 的 KDoc 一致 |
| **必须显示本名** | 面板不得自造别名；报告里印的就是 `status.name` | Tag 里印后端给的 `SKIPPED_UNUSED`，文案只做**转述** |

★ **与 `SKIPPED_ROLE` 的区别（必须一眼可分）**：两者同属"跳过"族，但**原因**不同 ——

| 状态 | 跳过原因 | 面板文案 |
|---|---|---|
| `SKIPPED_ROLE` | 按**角色**跳过（这个对象本项**永远不管**） | `不适用（按角色跳过：本项不评估该角色的对象）` |
| `SKIPPED_UNUSED` | 按**范围**跳过（本项只管范围内的对象，范围由**配置口径**给出） | `范围跳过（本项的范围不覆盖这个对象，故不评估它；不是「不适用」——该不该被使用是规划问题，本项判不了）` |

⚠️ **两者的色一样（都是中性灰）是【有意】的**：`t52` 的 KDoc 明确写了
"与 `SKIPPED_ROLE` 同族（中性 / **不得着绿**，也不得用失败的红叉）"。
⇒ 区分靠**名字 + 原因**，不靠色。混在一起的后果是 `t52` 那笔的意义
（按角色筛选不再捞到空口）在界面上又糊回去。

### 顺带修的一处口径漏算（同族状态在"合并计数"里必须算全）
折叠标记（§16 的阶梯）原来把"跳过"合计写成 `SKIPPED_ROLE + SKIPPED_IDLE_CROSS`，
**漏了 `SKIPPED_UNUSED`** ⇒ 只含范围跳过的项会被说成"跳过 0 条"，而且灰档的 aria
原来一律说"**全部不适用**"——那句话对范围跳过是**失真**的（纪律②）。
现在：
- 合计 = 三族之和；
- **纯 `SKIPPED_ROLE`** 的项**一字未改**（"全部不适用（跳过 N 条）……"）⇒ `t48` 的验收证据仍然逐字有效；
- 含范围跳过时改成"按角色跳过 A 条 · 范围跳过 B 条"或"本项的范围不覆盖这些对象：范围跳过 N 条 —— 没有结论可看"；
- 观测档（第 4 档）在有范围跳过时补一句"其中范围跳过 N 条"。

### 实机验证（量 computed color）
`sample` 场景的检查项 11 = `OBSERVED=6 SKIPPED_UNUSED=6`；实测该状态的 Tag 色
`rgb(97,102,107)`（非绿 ✓），与 `SKIPPED_ROLE` 的**名字与原因文案**并排可见；
`UNKNOWN_STYLE` 的"未登记的状态"文案**不再出现**。
证据 `evidence/dom-assertions-t54.txt` 与两张截图。

## §18 面板补 `PENDING_CONVERGENCE` / `DISABLED`（t58）

`t55` 报回一个 🟠：`STATUS_STYLE` 是**手写表**，漏了后端枚举里的两个状态
（它们落 `UNKNOWN_STYLE`：`outline` + "未登记的状态…不猜好坏" ⇒
**不猜好坏、也不会着绿** ⇒ 是**外观问题**，不是正确性问题）。补上后：

| 状态 | 面板文案（逐字） | tone | 出处（只转述，不自造） |
|---|---|---|---|
| `PENDING_CONVERGENCE` | `交叉作业后的收敛过渡期（OXC_EXIST），后端明说非异常（§4.7）；不是判据结论` | `info`（蓝） | `CheckStatus` KDoc「交叉作业后哨兵态处于收敛过渡期（OXC_EXIST），**非异常**（§4.7）」+ `CheckRun.explainStatus` 的同句 |
| `DISABLED` | `该检查项被配置关闭（§14 的 checks 8/9 默认关闭）；后端口径：本状态出现在结果里的情况应当没有` | `neutral`（灰） | `CheckStatus` KDoc「该检查项被配置为 disabled（如 §14 的 checks 8/9 默认关闭）」+ `CheckRun.explainStatus` 的同句 |

**三条纪律逐条**（`t48`/`t54` 立的）：

| 纪律 | `PENDING_CONVERGENCE` | `DISABLED` |
|---|---|---|
| **不得着绿** | `info`（蓝）—— 它不是判据结论（模型里只有 PASS/FAIL 是，见 `isVerdict`） | `neutral`（灰）—— 同样不是结论；它只是**配置**状态 |
| **不得暗示后端没说的判断** | 只写后端说过的"**非异常**"；不写"故障"、不写"跳过"、不写"不适用" | 不写"故障"（字面像坏掉了，但后端只说**配置关闭**）；也不写"跳过"/"不适用" |
| **必须显示本名** | Tag 里印 `PENDING_CONVERGENCE`（后端原名） | Tag 里印 `DISABLED` |

★ **两者颜色刻意不同**：它们**不是同族**（一个是设备侧的过渡态、一个是运维的配置选择）——
与 `t52` 那一对（`SKIPPED_ROLE` / `SKIPPED_UNUSED` 同族 ⇒ **同色**、靠原因文案区分）正好相反。

### ⚠️ 这两个状态**没有任何生产路径产出**（本笔核实）

全仓 grep：它们只出现在 `CheckRun.explainStatus`（**读法**）与 KDoc 里，没有产出点；
`DISABLED` 的 KDoc 自己写着"本状态出现在结果里的情况应当没有"。
⇒ 面板这一行在当前后端能力下**不会被真实报告触发**；"漏登记"此前只表现为兜底文案。
⇒ 也正因为如此，下面这条验收要用**夹具报告**（面板只是渲染器，渲染后端给的状态名）。

### N2 的三段（它自己"让你补"→"让你删待办"）

```
① 补之前          : PASSED（两条待办在账本里豁免）
② 只补了 JS        : FAILED —— 「清单里的 PENDING_CONVERGENCE 已经被面板覆盖了 ⇒ 请把它从待办清单删掉」
③ 账本归零之后     : 6 例全 PASSED / BUILD SUCCESSFUL in 48s
```

⚠️ 跑 N2 必须 `--rerun-tasks`：`tools/` 下的 JS **不是 Gradle 的输入**，
只改 JS 后 `:app:test` 会 `UP-TO-DATE` 并给出**过期**的 PASS（实测 899ms 的假绿）。

### ★ 牙齿：清单归零**不等于**网变弱（两条反向对照）

- 去掉一个已覆盖的状态名（临时 `OBSERVED` → `OBSERVED_TYPO`）⇒ 红：「新增状态必须同时补面板 STATUS_STYLE：[OBSERVED]」
- 往账本塞一条"其实已经覆盖了"的 ⇒ 红：「清单里的 OBSERVED 已经被面板覆盖了 ⇒ 请把它从待办清单删掉」

### 实机验证（量 computed color）—— **已闭合**（成员环境起不了浏览器 ⇒ 由 Lead 在另一环境复测）

⚠️ 成员会话里 Chrome 一律 `SIGTRAP`（exit 133；`--no-sandbox`/`--headless=old`/`--single-process`/
`--no-zygote`/系统 chrome 146/隔离 HOME 全试过），而 **Lead 侧同一个 `/usr/bin/google-chrome` 146 可用**
⇒ 是那个沙箱的问题，不是全机的。**实测值（Lead）与事前期望逐位一致**：

```
行：PENDING_CONVERGENCE  tone=info     色=rgb(65, 118, 230)  ｜ DISABLED tone=neutral 色=rgb(97, 102, 107)
    PASS（对照）          tone=success  色=rgb(34, 197, 94)   ⇒ 三者两两可区分；两个新状态都不是绿 ✓
legend：9 个状态全部渲染、tone→色一一对应（两个新键自动进 legend ✓）
ℹ️ 阶段 4 之后图例改成「状态点图例」（颜色之外还有形状），9 个原始状态名的对照表
   挪进「技术细节（后端原始字段）」并由 `STATUS_STYLE` 现算（`test/report-list.test.mjs` 钉住）。
兜底：document.body.innerText.includes("未登记的状态") === false  ⇒ UNKNOWN_STYLE 不再被命中 ✓
```

证据：`evidence/lead-measured-t58.txt`（原始量测）、`evidence/lead-t58-expanded.png`（1280×577 展开态一屏，
**仅留档** —— Lead 如实说明读不了图，数值证据才是证明颜色那份）；成员侧的阻塞实测与静态佐证见
`evidence/dom-assertions-t58.txt` §6。

⚠️ **顺带发现的一处失真（Lead 报的，本笔未改）**：一个"只有 `DISABLED` 结果"的检查项，
折叠标题会说「全部不适用（跳过 0 条）—— 没有结论可看」——`DISABLED` 既不是"不适用"也不是"跳过"
⇒ 与 t54 修掉的"灰档一律说全部不适用"**同一族**（纪律②）。触发它需要这样一个检查项，
而这两个状态**当前没有生产路径**（见上），故先如实记账、未并进本笔。

## §19 两个动作 + 按钮按能力显示 + 待批区块（t69）

面板以前只有一个「重新取一次」，它是**纯刷新**（`GET`、不打设备）——名字却让人以为它打了设备。
现在拆成**语义不同的两个**，并把"能不能做"交给**后端的能力**裁决：

| 按钮 | 干什么 | 什么时候出现 |
|---|---|---|
| 「**刷新(只读)**」 | `GET /oecm/inspection-report`：只重新取一次后端**最近一次**的报告。**不打设备** | **总是** |
| 「**重新巡检**」 | `POST /oecm/inspection/trigger`：**触发一次真巡检**（打设备、要审计） | 令牌有 `inspection.trigger` |
| 「**申请巡检**」 | `POST /oecm/inspection/request`：发起一条申请，**不打设备** | 有 `inspection.request` 但**没有** trigger |
| 「等待人工批准」 | **状态标签**（不是按钮）：申请不执行任何动作，等人工批准 | 同上 |

★ **按钮不骗人**（t63 §7）：面板先问一次能力，再决定显示什么；
**只有读能力 ⇒ 触发类按钮一个都不出现**（不是禁用、不是灰掉）。
⚠️ **取不到能力** ⇒ 也一个都不显示，并在页面上写明原因 —— "显示但按下才 403"会让人以为
**设备不能巡检**，而真因是**这个令牌不能**。

★ **三个时间戳一个都没合并**：点「刷新」只动「本页取数」；点「重新巡检」会动「巡检开始」
（新报告）——这正是两个动作的区别。

### 待批区块（只对能批准的人显示）

列出待批申请：**谁要的**（`requestedBy` + `requestedSource`）、**哪台设备**（`device`）、
**什么时候**（`requestedAt`）、**状态**（`state`，**另一套词汇**，照抄不翻译）、**理由**（自由文本）、
**到期**（`expiresAt`）、以及**摘要**（`digest`）。

★★ **防盲签**：批准时把**这一行的** `digest` 原样回传（`POST /approve` 的 body 带 `id` + `digest`），
界面上也原样显示（不截断、不重算）。"你批的是你看到的这一条"——摘要**从后端来**，
前端**不得自己拼**。服务端会核（错摘要 ⇒ `409 digest_mismatch`，并给出 `expectedDigest`）。

### 新路由与令牌纪律（沿用 t33）

浏览器 →（同源、**无令牌**）→ 宿主半边 →（现读令牌文件、现拼 `Bearer`）→ OECM。

```
GET  /oecm/capabilities          ← 不上游（面板问"这个令牌能做什么"）
POST /oecm/inspection/trigger    → POST /api/inspection/triggers
POST /oecm/inspection/request    → POST /api/inspection/requests
GET  /oecm/inspection/requests   → GET  /api/inspection/requests[?id=]
POST /oecm/inspection/approve    → POST /api/inspection/requests/approve
POST /oecm/inspection/reject     → POST /api/inspection/requests/reject
```

⚠️ 路径的**权威来源是代码**（`InspectionApprovalRoutes.ROUTES` 与 `InspectionTriggerRoutes`），
不是设计文：`WebServer.register` 是**精确匹配** ⇒ 没有 `{id}`，id 走 **body** 与**查询串**
（设计文 §11.1 已记这条偏差；是形状差异，不是行为差异）。

### 能力从哪来（★ 一处契约缺口）

OECM **没有** capabilities 端点 ⇒ "我能不能触发"只有**真正发起动作**之后才由 403 回答，
而那会**真的打设备**。⇒ 面板从**同一个令牌文件**推：
`effective = declared(令牌第 4 列) ∩ ceiling(source)`（host 的 `ceilingOf` 是权威，
插件里是**第二份实现**：只用来决定"显示哪个按钮"，wire 名与交集规则都有断言钉住）。
**建议上游加一个只读的 capabilities 端点**（返回 effective 集合），面板改用它。

⚠️ 面板的令牌行**只认 `human`**（t33 的裁决：用 agent 令牌会把审计里"人看的"记成"Agent 读的"）
⇒ 真正的 **agent 令牌**下插件会起不来；"Agent 只显示申请"那种形态要用
**把 human 令牌的第 4 列收窄成 `inspection.read,inspection.request`** 来构造。

### 实机量测（待 Lead 执行；我这边只能起实例、不能起浏览器）

我起的实例：假设备 **8301**（独立进程 sample）+ OECM **3922** + 封闭 DSH **3099**
（全是本插件自己的端口）。三个能力场景的**期望值**、**可直接贴进面板页的量测脚本**、
以及切换场景/造待批/看两个动作差别的步骤，逐字写在
`evidence/dom-assertions-t69.txt`（§④ 期望表、§⑤ 脚本、§⑥ 步骤）。
⚠️ 那个文件里还有**四条"后端与面板对不上"**的记录（F1 待批列表是字符串里嵌 JSON、
F2 count 是字符串、F3 没有 capabilities 端点、F4 只认 human 令牌行）——**面板按实际形状兼容，未改契约**。

## §20 「静默写错」网（t71）：`[object Object]` / `undefined` / `NaN` / `[object Promise]`

**故障本身**（Lead 浏览器实测）：待批行把 `formatLocal(...)` 的返回值**直接拼进字符串**，
于是用户看到 `… 申请于 [object Object] · 到期 [object Object]` ——
而 JS **不报错**、console **干干净净**、测试**全绿**。这就是"静默写错"这一族。

**根因不是"少写了个 `.text`"**，而是 `formatLocal` 当时**返回结构体** `{text, raw}`。
⇒ **从结构上掐掉**：`formatLocal(iso)` 现在**只返回字符串**；原始值另开
`formatLocalRaw(iso)`（也返回字符串，给 `title`，**不进正文**）。
之后在**任何**调用点把这两个中的任一个拼进字符串，得到的都是对的。

**网**（三层，各管一段）：

| 层 | 在哪 | 管什么 |
|---|---|---|
| **运行期** | `src/client.js` 的 `findSilentWrongText` + 每次渲染后的 effect | 扫 `panel-root` 的**可见文本**；命中 ⇒ 顶部横幅（`data-oecm-spike="silent-wrong"`）+ `console.error` 详情。★ 覆盖**任何位置、任何分支、将来新增的代码** |
| **豁免** | `SILENT_WRONG_EXEMPT` | 条目数**钉死**（当前 `0`）、每条要写"哪段文案 + 理由（≥20 字）"、记号必须是那四个之一 ⇒ 多一条少一条、躺着、写不清都红 |
| **静态绊线** | `test/text-guard.test.mjs` | `formatLocal` 必须**返回字符串**（不得 `return {`）；待批行必须用 `formatLocal(` 而非 `formatLocalRaw(` |

四个记号（**权威顺序**）：`[object Object]`、`[object Promise]`、`undefined`、`NaN`。

⚠️ **横幅里的记号是打码的**（第一个字符后插零宽空格）：人看着仍是那个词（诊断不丢），
但 `textContent` 里不再是字面量 ⇒ **横幅不会把网自己弄红**（有断言钉住）。

★ **变异实测**：把 `formatLocal` 改回返回结构体 ⇒ `tools/mutate.py` 判 **captured（红）**。
⚠️ 运行期那层**只在浏览器里跑**（CI 没有 DOM）⇒ 它由"二次验收"执行；
   CI 能跑的是静态绊线那一层。

自证：`node --test test/text-guard.test.mjs`（9 例）——
**抽取的是真正随包发出去的那份实现**（按 `@oecm-text-guard:begin/end` 标记从 `src/client.js` 抽出来 eval），
其中一条**把 Lead 实测的那一行原文**喂进去 ⇒ 命中 `[object Object]`。
二跑的量测脚本与期望见 `evidence/dom-assertions-t69.txt` §⑨。

## §21 设备管理面：设备列表 / 专属视图 / 4 步向导 / 删除（t75）

契约：`docs/Agent动态管理OXC-设计.md`（§5.4 路由→能力 · §6.2 端点总表 · §9 面板流程）
⚠️ **该文件当前在 `p6-oxcmgmt` 分支上**（master 里还没有）；probe 的字段来自
`docs/HostKeyProbe-取指纹入口.md`（t73，**在 master 上**）。

### 21.1 入口换了：设备列表 → 专属视图

面板进来先是 **设备列表**（`GET /oecm/devices`），点某行进它的 **专属视图**。
· 列表每行＝设备表那一行的**只读事实**：`id` / `source` / `trust` / `host:port` / `vendor model` /
`credential`；**状态名原样显示**（`PENDING_TRUST`、`CONFIRMED`、`PRESENT`、`MISSING` 不翻译）；
未登记字段**原样列出**（不猜含义）。
· 「＋ 添加设备」只在有 `device.manage` 时出现。
· **专属视图**＝t64 那一屏（**两个按钮与三个时间戳一字未改**）+ 「已选设备（只读事实）」块
+ 「删除这台设备」（要确认）。★ 它触发的是**选中的那台设备**（不是报告里那台）。

### 21.2 4 步向导：**probe 在前、凭据在后**（Lead 的裁决，t73 使能）

```
① 连接信息 → POST /oecm/devices
② 取指纹   → POST /oecm/devices/trust/probe          （只握手、不发凭据）
③ 人工确认 → POST /oecm/devices/trust/confirm        （勾选 + 回传**界面看到的**指纹）
④ 凭据     → POST /oecm/devices/credentials/test     （[测试连接]：**只验证、不落库**）
           → POST /oecm/devices/credentials          （[完成]：type=password，提交后立即清空组件状态）
```
· ★★ **`trusted=false` 不是失败、不弹红错**：它正是"要你与设备控制台核对"的那一步 ——
  用非红措辞显示 `reason`，并给出**可粘贴进 known_hosts 的一行**。
· ⚠️ **没有"一键接受新指纹"**：文案明确要走 撤销信任 → 重新 probe → 重新确认。
· 手填指纹**允许**（P11），但显式标注**它比 probe 弱**，且仍需勾选确认。
· 任何一步失败**不回滚**前面的步骤（半途的设备可继续、可删除）。
· ★★ **④ 是"先测后写"**（用户要求"测试成功可通才能继续"）：
  「完成（写入凭据）」在**当前这一版**凭据测试通过之前**一直是禁用的**；
  用户名/口令被改动 ⇒ 上一次的"通过"**作废**（既不显示也不再放行），必须重测。
  ⚠️ 判据是**版次**（`passedRev === credRev`）而不是一个"曾经通过"的布尔位 ——
  后者会出现"拿 A 测通、把 B 写进去"。
· ★ 测试失败的**四类各说各的话**（`credential_no_trust_anchor` / `_host_key_failed` /
  `_auth_failed` / `_unreachable`）：把"口令被拒"与"可能是中间人"塌成一句，
  等于把两个**相反**的动作（改输入 vs 停手核对）指成同一个。
· ★ 宿主半边给这条**会去打设备**的路由单独放了超时（`CREDENTIAL_TEST_TIMEOUT_MS`，20s）：
  本插件默认的 5s 是**读类**路由的预算，用它卡这条会让"设备慢"显示成代理超时 ——
  即把一个能修的问题说成环境问题。
· ★ 设计文 §9.2/§4.1 已同步改成"锚在前、凭据在后"（含 ④ 的测试这一步）。

### 21.3 两条纪律（都用断言/文案钉住）

1. **令牌与口令都不进浏览器**：浏览器只打本插件的同源路由；Bearer 由宿主半边现读令牌文件现拼；
   口令只在 `POST /oecm/devices/credentials`（或设备变更申请）里作为**请求体**经过宿主进程，
   **不回显、不进日志、不写进任何响应体**（宿主的单测断言响应体里既不出现口令也不出现 username）。
2. ★ **审批人看不到口令**（待批块里逐字写着）：他批准的是「让这个发起者为该设备换凭据」，
   **不是**「批准这个具体口令」；覆盖凭据的那一类还要**手打设备 id**（挑战）才能批准。

⚠️ 待执行量测（设备列表长什么样、向导 4 步各步的 DOM 事实、`trusted=false` 不弹红错的证据、
删除确认的六条连带影响）逐字写在 `evidence/dom-assertions-t75.txt` §③。

## §22 设备变更审批链（t78）：申请 / 批准 / 执行 + `approverNote` + 撤销信任

契约＝**代码**（`app/src/main/kotlin/com/oecm/app/DeviceChangeRequestRoutes.kt` 的 `ROUTES` 与
`DeviceChangeRequests.kt` 的行为），逐条抄进 `evidence/dom-assertions-t78.txt` §①。

### 22.1 视角按能力走（不猜人/Agent）

| 能力 | 面板上能看到什么 |
|---|---|
| `device.request` | ★「发起设备变更申请」（kind 下拉 = **后端四个 wire 值** + 设备 id + 按 kind 的字段 + 理由）· 提交后**「等待人工批准」是状态**（不是按钮）·「查这条申请」（`GET …?id=` 单条=本人或批准人）· 批准后**且是本人** ⇒「执行（领票）」 |
| `approval.decide` | 待批列表（巡检 + 设备变更两类）· **每条的 `approverNote`（逐字）** · 覆盖凭据的**挑战输入框** · 批准/拒绝 |
| `device.manage` | 「＋ 添加设备」· **「撤销信任」** · 「删除这台设备」 |
| `device.credential.write` | 向导第 ④ 步（**直接写凭据**那条路） |

★★ **执行的能力是 `device.request`、不是 `device.manage`**（代码如此），且**只有申请人本人**能过
（`requestedBy != caller.userId` ⇒ 404）⇒ 面板按这两条放行，非本人时**明确说明**"你执行不了"。

### 22.2 `approverNote` 必须逐字显示（硬要求）

待批的**每一条**里都有后端给的这个字段（`render()` 的 `"approverNote"`），原文：

> 审批人看不到口令：你批准的是「让 Agent 为该设备换凭据」，不是批准某个具体口令。口令在执行时才由申请人提交，且经挑战（confirm）确认换的是这台设备。

DOM 位置：`data-oecm-spike="device-request-approver-note"`（每条行内）。
★ **不改写、不缩短**，且**不显示成红错**（它不是错误，是一条必须读到的边界说明）。
⚠️ t75 里我自己写的那句同义文案**已删**（改为直接显示后端这句）——两句话并存会让措辞分叉。

### 22.3 覆盖凭据的两处**挑战**（都要手打设备 id）

1. **批准时**：`confirm=<设备 id>`（待批行里的 `credential-challenge`，**是 input 不是下拉**；
   不打对 ⇒ 批准按钮 `disabled`）；
2. **执行时**：同一类申请**再要一次** `confirm`（执行表单里的 `change-request-exec-confirm`）+
   `username` + `password` —— ★ 口令**只在执行时**提交（申请里出现凭据字段会被后端 400）。

★ 409 一律**原样显示**后端的 `message` + `error=` 码 + `expected`/`planned` 详情：
**不自动重试、不替他纠正**（"我打的是 A、后端要的是 B"要由人自己看清）。

### 22.4 撤销信任（补 t75 留下的洞）

设备专属视图的只读事实块里：「撤销信任」（只有 `device.manage`）⇒ 确认块说清三件事：
回到 `PENDING_TRUST`（此后触发会被 409 `trust_not_confirmed`）· **设备与凭据都不会被删除** ·
要重新信任必须走**三个显式动作**：撤销 → 重新取指纹 → 重新确认（**没有一键接受新指纹**）。
⇒ `DELETE /oecm/devices/trust?id=`（宿主半边 t75 就已代理），结果原样显示 + 刷新事实。

⚠️ 待执行量测（含"409 时界面显示什么"与"口令框提交后被清空"）见
`evidence/dom-assertions-t78.txt` §③ —— Lead 跑。

## §23 待批行的摘要：**显示的那一串 = 回传的那一串**（t79）

**故障**（Lead 实机）：待批的**设备变更**行**没有显示摘要**，而批准**必须**回传它 ⇒
回传成 `undefined` ⇒ 后端 `409 digest_mismatch` ⇒ **界面上根本批不了**。

**根因**：两类申请的**行形状字段名不同**，我把它们记混了（**不是共用状态变量**）：

| 申请类型 | 摘要字段 | 出处 |
|---|---|---|
| 巡检申请（t65） | `digest` | `InspectionApprovalRoutes.renderOne` |
| 设备变更申请 | **`paramsDigest`** | `DeviceChangeRequestRoutes.render` |

⇒ 一个字段名错，两个症状：行内空空的（无法核对）＋ body 里没有 `digest`（后端判不符）。

**修法（结构上的）**：`@oecm-approve-digest` 一段里收成**一个**取值路径 ——
`DIGEST_FIELD = { inspection: "digest", deviceChange: "paramsDigest" }` ·
`approveDigestOf(shape, row)`（原串，不截断/不缓存/不前端计算）·
`buildApprovePayload(shape, row, challenge)`（**缺摘要 ⇒ `NO_DIGEST_ON_ROW`，不发批准**）。
★ **显示与回传都用 `approveDigestOf`** ⇒「你看到的那串」＝「回传的那串」**结构上**成立。
★ 顺带修掉同族第二处：挑战回传**批准人手打的值**，不再把 `row.device` 自动填回去。

**那一行的文案（与 t65 同形）**：`摘要（批准时原样回传这一串，防盲签）：sha256:…`

**用例**（`test/approve-digest.test.mjs`，7 例，抽取的是随包发出的实现）：
★ **同一页两条待批并存 ⇒ 各自回传自己那条的摘要**；诱饵（同时带两种字段名的设备行）仍走 `paramsDigest`；
缺摘要/空白/形状名打错 ⇒ 一律不发；摘要原串；挑战是手打值；★ 静态断言：显示必须走 `approveDigestOf`、
批准体不许再出现裸的 `row.digest`、摘要不许缓存。变异性验证见提交信息（**捕获**）。

⚠️ 实机量测（确认行内有 `sha256:…`、填挑战后能批成、行消失）见 `evidence/dom-assertions-t79.txt` §④；
后端侧我已用 curl 自证（含巡检那条仍能批成、且**没碰 Lead 的 fixture**）见 §⑤。

## §24 设备项字段收缩 + 巡检进度区（t83）

### 24.1 设备项：**没有** vendor / model / source

后端设备项（`DeviceAdminRoutes` 的 list 渲染）只有八个键：
`{id, host, port, trust, fingerprint, credential, createdBy, createdAt}`。
⇒ 面板把这三样**删掉**（不是显示空字符串）：
设备行去掉 `source` 那一格（连 `data-oecm-spike="device-source"` 都不再有）、右侧只剩 `host:port`；
专属视图的事实块改成 `id=… · trust=… · credential=…` 与 `连接：host:port`；
加设备向导从 5 个输入框降到 3 个（id/host/port），`POST /oecm/devices` 的 body 是 `{id,host,port}`；
设备变更申请里 `device.add` 的 payload 白名单同步收缩。
★ 回归网：`test/device-shape.test.mjs`（渲染字符串里不许有 vendor/model、不许有 `device-source`、
POST body 不许带它们），并**保留**删除确认里那句 `source=config`（那是 409 `device_from_config` 的语境）。

### 24.2 巡检进度区（只在专属视图）

`GET /api/inspection/progress?device=<id>`（能力 `inspection.read`；**纯读、立刻返回**，
轮询间隔由前端定）。面板 1 秒一问，**四种状态各有各的样子**：

| 情形 | 界面 |
|---|---|
| **404 `no_progress`** | 「当前没有在跑的巡检（后端 404 no_progress：它自己写着「这不是「进度 0%」」）」——★ **连条都不构造**（一个停在 0% 的假进度条比没有进度条更糟） |
| 在跑（`RUNNING`/`PENDING`） | `state=… · 已完成 d/t · 当前步 …` + 进度条 + ★「**每 1 秒刷新**（轮询；界面上的数字最坏晚 1 秒）」 |
| 成功（`SUCCESS`） | `state=SUCCESS · 已完成 t/t · 完成于 …` + 100% 的条 |
| 失败/取消（`FAILED`/`CANCELLED`） | ★ **没有条**；`state=FAILED · 未完成 d/t · 失败在 <failedStep>` + `message` —— **不会画成"卡在 99%"** |
| 未知状态 | 原样转述 `state`、**不画条、不编名字** |

★★ **三条性质是结构性的**（由 `test/progress-view.test.mjs` 钉住）：
① `percent` 只在"在跑/成功"时是数字 ⇒ 其余情形组件**不构造**那条 bar；
② 早返回一律 `percent: null`，且组件**只认数字**（`typeof … === "number" && isFinite`）
⇒ DOM 里永远不会出现 `undefined`/`NaN` 的宽度（这一条是我自己的用例抓出来的 bug）；
③ `shouldPoll` 只对 `RUNNING`/`PENDING` 为真 ⇒ effect 依赖 `view.kind`，进终态就清掉定时器
（`data-progress-ticks` 就是实际轮询次数，可用来量"停没停"）。

⚠️ 措辞纪律：页面文案写「每 1 秒刷新」，**不许出现「实时」**（用例按渲染字符串扫）。
⚠️ 待执行量测（四态各自的 DOM 事实、"不存在 vs 空字符串"的判据）见 `evidence/dom-assertions-t83.txt` §④。

## §25 stale 文案 + 「面板提到的错误码必须真实存在」的网（t85）

### 25.1 删设备确认框：**删掉**那条"配置设备删不掉"

原文（第 6 条）：`· 若它是配置设备（source=config）则删不掉：后端会回 409 device_from_config（这里会原样显示原因）`

t80 把"两个真相来源"那一族整个删了（权威：`AppConfig.kt` 的注释——
配置里的 `devices.<id>.*` 已删除、遗留键 ⇒ 启动失败 ⇒ `source` / `device_from_config` / 「删了重启又回来」**一起消失**），
而 `DeviceAdminRoutes.delete` 现在**只有** `no_device` 一条失败路径。
⇒ 那句话写在用户**按下删除之前**要读的确认框里 ⇒ **在告诉用户一个不存在的能力限制**。
⇒ **整条删掉**（不是改写）：没有诚实的替代说法；剩下唯一的失败是"点击与提交之间 id 没了"的竞态，
不是"删除这台设备的连带影响"（为了凑数加一条只会换个方式误导），而面板对任何失败本来就会**原样显示后端的话**。
★ 同族第二处一并改准：按钮 tooltip 原写「删设备（要确认；配置设备后端会拒绝）」。
★ 确认框现在 **5 条**，全部是真的。

### 25.2 新网：`test/error-code-exists.test.mjs`

**判据**：把面板**渲染文案**里的 snake_case 记号抽出来，逐个在**后端源码**里查存在性。
· 后端清单走 **`git ls-files app/src/main host/src/main`**（不用目录遍历 ⇒ 不会走进 `.worktrees/<别的分支>`，t56 的教训）；
· ★★ **先剥注释**（行/块/KDoc，保留字符串字面量）——`device_from_config` 现在**只剩一行注释**
  在解释它为什么消失，不剥注释就会**放过它**（网就没牙了）；
· 例外表 `ALLOWED_NON_CODES`（**条目数钉死 = 0**）：每条要写理由、且**必须真的不在代码里**（死条目 ⇒ 红）；
· 两条自检：**剥注释是否有效**（只剩注释的码查不到 + 真在发的码查得到）、**清单范围**（文件必须在本次 root 之下）。

### 25.3 同族扫描的结论（12 项，逐条在后端代码里核过）

两处 stale（25.1 的两句，同一句话的两个出口）已改；其余十处确认仍与后端一致 ——
其中 ★ **最容易漂移的是「撤销 → 重探 → 重确认」那条口径**：后端**三处**（`DeviceTrust.kt:10`、
`DeviceChangeRequestRoutes.kt:256`、`DeviceAdminRoutes.kt:434`）仍这么说 ⇒ 面板不改。
★ 面板真正"描述后端行为"的写法只有两类：**契约字段名**（`paramsDigest`/`approverNote`…，有单测钉住）
与**能力名**（网钉住）；其余都是**转述后端原话**——转述不会 stale。
（完整表见 `evidence/dom-assertions-t85.txt` §③；改文案后的复核脚本在 §⑤。）

## §26 触发后进度必须重取：**进度有自己的 token**（t87）

**故障**（浏览器实测）：点「重新巡检」⇒ 后端确实跑了（`job-7`，1.9 秒）、`action-note` 也显示「已受理」，
但进度区仍停在**上一次**的 `SUCCESS`、`data-progress-ticks` 为 `null`（**根本没轮询**）。
根因：进度重取挂在**报告**的 `nonce` 上（`React.useEffect(load, [load])`，`load` 只依赖 `deviceId`），
而触发只 bump 报告相关的东西 ⇒ 进度那次 effect 不重跑 ⇒ 视图停在旧终态 ⇒ `shouldPoll` 为假 ⇒ 定时器从不启动。
★ 坏的**只有"在本页触发"这一条**路 —— 而它恰恰是用户要的那件事。

**修法**：进度**自己的**重取计数 `progressToken`（与报告 `nonce` 分开）：
只有 `doTrigger` 的**成功**分支会 bump（失败不 bump ⇒ 不会看起来像在跑）；
`ProgressBlock` 把 `props.refetchToken` 接进取数 effect 的依赖。
★ **为什么分开**：报告与进度是两件事 —— `nonce` 变（刷新报告、批准之后）**不该**动进度；
"本页触发成功"**必须**动进度。分开的计数器把接线写死，比"记得在每处也 bump 一下"可靠。

★ **有界宽限** `PROGRESS_GRACE_TICKS = 10`：202 回来时那一轮的进度记录可能还没落到读侧（竞态）
⇒ 触发成功后开宽限，**看到终态或满 10 次就关**（仍不会留一个永远转的定时器）。
★ `shouldPoll` 的语义**没动**。

★ **「刷新(只读)」在跑时不会掐断轮询**：它 bump 的是报告 `nonce`，进度的 effect 不重跑、定时器不动
（这条结论钉在接线表里：`progressRefetchFor("report-refresh") === false`）。

★ 措辞（只改这一处）：`这台设备的巡检进度（后端快照，纯读）` → `这台设备的巡检进度（每次现读后端，不缓存）`
—— "快照"会让人以为它不会动；「每 1 秒刷新」是 t81 定死的口径，**保留**。

★ 网：`test/progress-wire.test.mjs`（7 例）—— 接线表 (a) + 闸门输入 (b) + 两条**静态接线**
（`doTrigger` 里必须真的有 `setProgressToken(`、`ProgressBlock` 必须把 `refetchToken` 放进 effect 依赖）
+ 措辞钉子。**本 bug 的形态就是"少了一次调用"，所以必须盯调用**（删掉那一步 ⇒ 用例红，变异实测见提交信息）。
