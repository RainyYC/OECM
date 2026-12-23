window.__ModuleLoader__.load({
	id: "oecm-dsh-spike",
	factory: (require) => {
		var module = { exports: {} };
		var exports = module.exports;
		Object.defineProperty(exports, Symbol.toStringTag, { value: "Module" });
		/*
		 * OECM — P6 插件（**浏览器半边**）：渲染 OECM 的巡检报告
		 *
		 * ============================================================================
		 * 【这一版修的是"用户真的在浏览器里看到的问题"（t39）】
		 *
		 *   ① **页面滚不动**（功能性缺陷）——根因不是"没加 overflow"，而是**高度语义**：
		 *      DSH 的主槽位把面板放进一个**固定高度**的 flex 列
		 *      （实测 `.centerCol` height=633px、`overflow-y: hidden`），
		 *      而上一版的根 div 是 `display:block` + `min-height:auto`
		 *      ⇒ 它按**内容**长到 12180px，超出容器的部分被 `.centerCol` 裁掉；
		 *      文档本身也不滚（实测 docScrollHeight 633 == innerHeight 633）——
		 *      所以页面不是"滚不动"，而是**根本没有可滚的容器**。
		 *      **DSH 自己的页面怎么做的**（实测会话页）：根撑满容器（height=633px、flex column），
		 *      真正的滚动体是 `flex: 1 1 0%; min-height: 0; overflow-y: auto`。
		 *      ⇒ 本文件照抄这条 idiom：**根撑满 + 内部滚动体自己滚**。
		 *      ⚠️ `min-height: 0` 是关键：flex 子项默认 `min-height:auto`，
		 *         不写它，内容仍会把滚动体顶大，等于没滚。
		 *
		 *   ② **`**` 被原样显示**：本面板没有 markdown 渲染器 ⇒ 渲染出来的字符串里**不许有 `**`**，
		 *      强调一律用真正的 `<strong>` 元素。这类记号**不止用户看到的那一处**
		 *      （实测：未跑标题 1 处 + 五条错误提示里各 1 处），故 `scripts/bundle.mjs --check`
		 *      现在会**扫描字符串字面量**，再犯就直接失败。
		 *
		 *   ③ **时间戳**：原来是 `2026-10-11T11:11:26.341666155Z`（ISO + 纳秒）。
		 *      现在按**浏览器本地时区**渲染到秒，**原始值放 `title`**（排障要精确值）；
		 *      三处时间（巡检开始 / OECM 收到 / 本页取数）各带标签，不再并排三个 ISO 串。
		 *
		 *   ④ **按钮用 DSH 原语**：`@deepseek-ai/dsh-client-ui-primitives`（种子模块，可直接 require）
		 *      的 `Button`（variant=outline、size=md ⇒ 36px 高 / 12px 圆角，
		 *      与侧栏"新会话"实测的 38px / 12px 同一族观感）。
		 *
		 *   ⑤ **排版照 DSH 抄**：字号 16/14/12、字重 500/400、间距 4/8/12/16/20、
		 *      颜色一律走 `--dsw-alias-*` token（浅色/深色主题都对得上）；
		 *      状态标签用原语 `Tag` 的既有语义色板，**不再自造一套配色**。
		 *
		 * ============================================================================
		 * 【t33 立下的三条纪律一条都没松】
		 *   ① 只渲染后端给的**闭合词汇表**里的名字（状态名逐字照抄；未登记的名字显示原名 + 一句说明）
		 *   ② `OBSERVED` **不得着绿**：用 `Tag tone="info"`（蓝），而 `PASS` 用 `success`（绿）
		 *      ⇒ 一眼可分；`notRun` 独立成中性色块，绝不是绿色/已完成态
		 *   ③ **不替后端判定**：不汇总健康度、不按 FAIL 数下结论、不改名、不重算
		 *      （页面上每个数字都是后端 JSON 的字段或它的一次计数）
		 *
		 * ⚠️ 令牌不在这个文件里：浏览器只 fetch **本插件的同源路由**，
		 *    令牌留在 DSH 宿主进程（见 lib/index.js 的文件头）。
		 */
		const PANEL_ID = "oecm-spike";

		/** 本插件宿主半边注册的路由（同源；**里面没有令牌**）。 */
		const ROUTE = "oecm/inspection-report";

		/**
		 * 本笔新增的同源路由（宿主半边再带上 Bearer 去打 OECM；浏览器**永远不带令牌**）。
		 *
		 * ⚠️ 浏览器这一侧只有这些**本地**路径；OECM 的真实路径（`/api/inspection/...`）由
		 *    `lib/index.js` 的 `UPSTREAM` 表负责，两边的对应关系不在前端重写一遍。
		 */
		const ROUTES = {
		  REPORT: ROUTE,
		  CAPABILITIES: "oecm/capabilities",
		  TRIGGER: "oecm/inspection/trigger",
		  REQUEST: "oecm/inspection/request",
		  REQUESTS: "oecm/inspection/requests",
		  APPROVE: "oecm/inspection/approve",
		  REJECT: "oecm/inspection/reject",
		  // ★ t75 设备管理面（本地路径与上游同形；宿主半边再加 Bearer）
		  DEVICES: "oecm/devices",
		  DEVICE_PROBE: "oecm/devices/trust/probe",
		  /** ★ 无状态取指纹（设备还不存在）：向导第 ② 步用这个，不碰设备表。 */
		  DEVICE_PROBE_HOST: "oecm/devices/trust/probe-host",
		  DEVICE_CONFIRM: "oecm/devices/trust/confirm",
		  DEVICE_UNTRUST: "oecm/devices/trust",
		  DEVICE_CREDENTIALS: "oecm/devices/credentials",
		  /** ★ 只测连接、**不落库**（上游 `POST /api/devices/credentials/test`；向导靠它决定能不能继续）。 */
		  DEVICE_CREDENTIAL_TEST: "oecm/devices/credentials/test",
		  /** ★ 无状态测连接（设备还不存在）：向导第 ③ 步用这个，报文是 host/port。 */
		  DEVICE_CREDENTIAL_TEST_HOST: "oecm/devices/credentials/test-host",
		  DEVICE_REQUESTS: "oecm/device-requests",
		  /** ★ t78 的「领票执行」：面板要打这条（宿主半边早就登记了；面板这张表曾漏了它 ⇒ 之前打的是 /undefined）。 */
		  DEVICE_EXECUTE: "oecm/device-requests/execute",
		  /**
		   * ★ 分步巡检（C 批次后**没有会话**）：GET 看当前数据 / POST 跑一步 / DELETE 清数据。
		   * 设备 id + step 是全部输入 —— 没有 runId。
		   */
		  INSPECTION_STEPS: "oecm/inspection/steps",
		  DEVICE_APPROVE: "oecm/device-requests/approve",
		  DEVICE_REJECT: "oecm/device-requests/reject",
		  /** ★ t83：某台设备的巡检进度（纯读；轮询间隔前端定）。 */
		  PROGRESS: "oecm/inspection/progress",
		  /**
		   * ★ 交叉连接（「交叉」页签的数据源；`?id=`）。
		   * ⚠️ 这条**会去打设备**（现读，一次会话 + 一个 links 取数）⇒ 慢、可能取不到；
		   *    面板只在打开页签 / 点「重新读取」时打它，**不轮询**。
		   */
		  CROSS_LINKS: "oecm/devices/cross-links",
		  /**
		   * ★ OXC 组网交叉视图（只读缓存；`GET`，无查询参数）。
		   * 后端按版本周期读设备并发布同一快照；面板只读缓存，不直连设备。
		   */
		  TOPOLOGY_VIEW: "oecm/network/topology/view",
		  /** ★ 手动触发一次只读刷新（`POST`，请求体固定 `{}`）。 */
		  TOPOLOGY_REFRESH: "oecm/network/topology/refresh",
		};

		/** 能力 wire 名（后端 `ApiCapability`）—— 面板只看这四个字符串，**不猜"我是人还是 Agent"**。 */
		const CAP = {
		  READ: "inspection.read",
		  REQUEST: "inspection.request",
		  TRIGGER: "inspection.trigger",
		  DECIDE: "approval.decide",
		  // ★ t75：设备管理面四条（wire 名逐字照抄设计文 §5.1）
		  DEVICE_READ: "device.read",
		  DEVICE_MANAGE: "device.manage",
		  DEVICE_CREDENTIAL_WRITE: "device.credential.write",
		  DEVICE_REQUEST: "device.request",
		};

		// ============================================================================
		// ★★ 视觉令牌层（Phase 1：设备列表屏）
		//
		// ① **跟随宿主主题，绝不写死 hex**。宿主在面板的祖先节点上给了主题解析过的
		//    `--dsw-alias-*`（浅色实测：`bg-base=#fff`、`bg-overlay=#e9ecf2`、`label-primary=#0f1115`、
		//    `border-l2=#0000001a`、`state-success-primary=#22c55e` …）。
		//    面板把它们**改名**成自己的 `--o-*`，只在 `.oecm-panel` 这一层声明一次
		//    （那个 `<style>` 由 `OecmPanel` 渲染，整个面板只注入一次），
		//    每个屏的根都带 `class="oecm-panel"` ⇒ 宿主切浅色/深色，面板**一个字都不用改**；
		//    面板自己也**不该有**主题开关（设计稿 01 底部那个开关是给评审看的，不是给面板的）。
		//    ⚠️ 组件外观一律走内联样式对象（`T.*`）⇒ "换一套视觉"只改这一个常量 + 这一个对象。
		//
		// ② ⚠️ **状态色为什么必须 color-mix**：宿主的 `state-*-primary` 是给**填充/图标**用的，
		//    直接当文字色过不了对比度 —— 实测 `#22c55e` 在白底上只有 2.28:1，
		//    而 WCAG AA 对小字（< 18.66px）的底线是 **4.5:1**。
		//    把宿主的 status 色朝 `label-primary` 混一档 ⇒ 浅色主题里变深、深色主题里变浅
		//    （`label-primary` 自己就是"与底色相对"的那一端）
		//    ——**主题自适应 + 构造上就对比度安全**，而不是"挑了一组好看的深色"。
		//
		// ③ **百分比是量出来的，不是拍的**（Chrome 147，浅色主题；在胶囊**自己**的底色上量
		//    `getComputedStyle` 的 `color` 与 `background-color`，按 WCAG 相对亮度公式算）：
		//      ok      62% → 4.39:1 ✗   ⇒ 58% → 4.81:1 ✓
		//      warn    74% → 4.00:1 ✗   ⇒ 65% → 4.81:1 ✓
		//      info    86% → 4.54:1 ✓（保持原比例：它过关，但余量很小，故把数写在这儿）
		//      danger  78% → 5.53:1 ✓     neutral（label-secondary 本身）→ 5.10:1 ✓
		//    ⚠️ 方向别弄反：往**上**调百分比＝多混一点 status 色＝文字更亮＝对比度更**低**
		//      （`#22c55e` 就是这么掉到 2.28:1 的）⇒ 修对比度只能往**下**调。
		//    ⚠️ 胶囊底色是**不透明**的（它自己就是 status 色混 `bg-base`）⇒ 这个比值与"它背后
		//      是什么颜色"无关，将来做行悬停换底色也不会把它拖下去。
		//
		// ④ ⚠️ **`--o-bg` 是本层唯一偏离规格的一处**（规格给的是 `var(--dsw-alias-bg-overlay)` 原样）。
		//    理由是被实测顶回来的：`bg-overlay` 在宿主那里是**浮层/悬停**用的灰，不是"画布"灰 ——
		//    宿主自己的 theme 包里写得清清楚楚（`body` 与 `body[data-ds-dark-theme]` 两块）：
		//      浅色 `bg-overlay = neutral-bluish-150 = #e9ecf2`（当画布灰正好）
		//      深色 `bg-overlay = neutral-bluish-700 = #61666b`（**中灰**！比深色卡片还亮）
		//    原样用的后果（深色实测）：面板底色 #61666b 比卡片 #151517 还亮，
		//    而**页面级**小字（页头那句副标题，`--o-ink-3 = #adb2b8`）落在它上面只有 **2.7:1**
		//    （AA 小字要 4.5:1）—— 卡片里的字没事，页头那句直接掉出线。
		//
		//    ⑤ ★★ **层级方向才是关键（第二处偏离规格，同样是实测顶回来的）**：
		//       宿主自己的**主内容框**（`pI_x6G_frame`）实测就是 `bg-base` ——
		//         浅色 `#ffffff`、深色 `#151517`（两套主题都量过）。
		//       而宿主的 `bg-layer-1/2/3` 在深色下**逐层变亮**（#232324 → #2c2c2e → #353638），
		//       浅色下则全是 `#ffffff`（宿主浅色界面靠**描边**分层，不靠填色）。
		//       ⇒ 面板必须**画布 = `bg-base`、卡片 = `bg-layer-1`**：
		//         · 深色：画布 #151517、卡片 #232324 ⇒ 卡片**抬起来**（与浅色同向）；
		//         · 浅色：画布与卡片都是 #ffffff ⇒ 靠描边分层，与宿主自己的浅色界面同法。
		//       ⚠️ 上一版把画布做成 `mix(overlay 45%, base)`（深色 #373c3d）会**把方向弄反**：
		//         深色下画布比卡片亮 ⇒ 同一个组件在浅色里"浮起"、在深色里"凹陷"。
		//       ⇒ 用 CSS `light-dark()` 分主题取画布：它按 `color-scheme` 求值，
		//         而 `color-scheme` 正是**宿主**设在 `<html>` 上的（实测跟随宿主切换，不是猜的）。
		//       ⇒ 浅色仍是设计稿 01 的灰画布（#f5f6f9，白卡片浮在上面），
		//         深色改成宿主自己的画布色 —— 两套主题的层级方向**一致**。
		//    ⚠️ 要退回规格原样只需把 `--o-bg` 那一行改回 `var(--dsw-alias-bg-overlay)`（一处，一个 token）。
		//
		//    ⑥ **`--o-ink-3` 在浅色下也偏离了宿主值**（深色不动）：
		//       宿主的 `label-tertiary = #81858c` 落在画布上实测 **3.62:1**，低于 AA 小字的 4.5:1 ——
		//       页头副标题、统计卡标签、设备名副行、表头全都是这一档，**它们全是小字**。
		//       这是宿主自己的三级文字色（DSH 自己的界面也这么用），照抄就是照抄它的不足；
		//       在**我们的面板里**把可读性补上：朝 `label-primary` 混 20% ⇒ 实测 **4.76:1** ✓，
		//       而且仍比 `--o-ink-2`（label-secondary）浅，三档的层次顺序没有被打乱。
		//       深色下本来就是 9.84:1，**不动**。
		//       ⚠️ 这是一处**有意的偏离**，不是抄漏：要回到宿主的原值就把这一行改回
		//          `var(--dsw-alias-label-tertiary)`（一处，一个 token）。
		//
		//    ⑦ ★ 向导层（设计稿 03）新要的三样，全部**派生**、不新造色值：
		//       ① 状态**描边**档（`--o-*-line`，设计稿里 ok-line / danger-line 那一族）：
		//          宿主的 status 色是给**填充**用的，直接拿来描边太重（实心绿框会盖过内容）；
		//          朝面混 35% ⇒ 主题自适应的一圈浅色。⚠️ 描边是**图形**，不承担文字对比度 ——
		//          文字仍然只能用它上面那一对 ink/bg。
		//       ② `--o-ctl-inset`：输入框的内阴影。它是**光**不是**色**（设计稿里 .field .ctl
		//          的那一条），故和 `--o-sh-1` 一样留在令牌层；深色下它看不出来，也不需要。
		// ============================================================================
		/**
		 * 「技术细节（后端原始字段）」是否可见。
		 *
		 * ★ 2026-11 产品裁决：**默认不显示** —— 用户不需要感知内部标识符（路由、wire 名、异常类名）。
		 *   排障时在页面 URL 上加 `?raw=1` 即可打开，代码与数据都还在（删掉就只能靠 CLI 了）。
		 */
		const OECM_SHOW_RAW = (function () {
		  try {
		    return new URLSearchParams(window.location.search).get("raw") === "1" ? "1" : "0";
		  } catch (e) {
		    return "0";
		  }
		})();
		const OECM_TOKEN_CSS = `
		/* 2026-11 裁决：「技术细节（后端原始字段）」默认不给用户看 ——
		   用户不需要感知内部标识符。排障时 URL 加 ?raw=1 才会出现。
		   ⚠️ 不删代码：删掉之后排障只能靠 CLI，而留着零成本。 */
		.oecm-panel .oecm-tech{display:none}
		.oecm-panel[data-oecm-raw="1"] .oecm-tech{display:block}
		.oecm-panel{
		  --o-bg:light-dark(color-mix(in srgb,var(--dsw-alias-bg-overlay) 45%,var(--dsw-alias-bg-base)),var(--dsw-alias-bg-base));
		  --o-surface:var(--dsw-alias-bg-layer-1);
		  --o-surface-2:light-dark(color-mix(in srgb,var(--dsw-alias-bg-layer-1) 92%,var(--dsw-alias-label-primary)),var(--dsw-alias-bg-layer-2));
		  --o-line:var(--dsw-alias-border-l2);
		  --o-line-2:var(--dsw-alias-border-l4);
		  --o-ink:var(--dsw-alias-label-primary);
		  --o-ink-2:var(--dsw-alias-label-secondary);
		  --o-ink-3:light-dark(color-mix(in srgb,var(--dsw-alias-label-tertiary) 80%,var(--dsw-alias-label-primary)),var(--dsw-alias-label-tertiary));
		  --o-brand:var(--dsw-alias-state-business-primary);
		  --o-brand-bg:color-mix(in srgb,var(--dsw-alias-state-business-primary) 12%,var(--o-surface));
		  --o-ok:var(--dsw-alias-state-success-primary);
		  --o-ok-ink:color-mix(in srgb,var(--dsw-alias-state-success-primary) 58%,var(--dsw-alias-label-primary));
		  --o-ok-bg:color-mix(in srgb,var(--dsw-alias-state-success-primary) 14%,var(--o-surface));
		  --o-warn:var(--dsw-alias-state-warn-primary);
		  --o-warn-ink:color-mix(in srgb,var(--dsw-alias-state-warn-label) 65%,var(--dsw-alias-label-primary));
		  --o-warn-bg:color-mix(in srgb,var(--dsw-alias-state-warn-primary) 16%,var(--o-surface));
		  --o-danger:var(--dsw-alias-state-error-primary);
		  --o-danger-ink:color-mix(in srgb,var(--dsw-alias-state-error-primary) 78%,var(--dsw-alias-label-primary));
		  --o-danger-bg:color-mix(in srgb,var(--dsw-alias-state-error-primary) 10%,var(--o-surface));
		  --o-info:var(--dsw-alias-state-business-primary);
		  --o-info-ink:color-mix(in srgb,var(--dsw-alias-state-business-primary) 86%,var(--dsw-alias-label-primary));
		  --o-info-bg:color-mix(in srgb,var(--dsw-alias-state-business-primary) 12%,var(--o-surface));
		  --o-neutral:var(--dsw-alias-state-idle-primary);
		  --o-neutral-ink:var(--dsw-alias-label-secondary);
		  --o-neutral-bg:color-mix(in srgb,var(--dsw-alias-label-tertiary) 12%,var(--o-surface));
		  /* Group 颜色是拓扑对象编码，不复用可能相同的 brand/info 状态 token。
		     light-dark() 保留主题适配；图形色在浅/深底上都保持足够明度与色相区分。 */
		  --o-group-1:light-dark(#2563eb,#60a5fa);
		  --o-group-2:light-dark(#c2410c,#fdba74);
		  --o-group-3:light-dark(#15803d,#4ade80);
		  --o-group-4:light-dark(#7e22ce,#c084fc);
		  --o-group-5:light-dark(#b91c1c,#f87171);
		  --o-group-6:light-dark(#0f766e,#2dd4bf);
		  --o-r-card:10px; --o-r-ctl:7px; --o-r-pill:999px;
		  --o-sh-1:0 1px 2px rgba(15,19,25,.05),0 1px 3px rgba(15,19,25,.04);
		  --o-ok-line:color-mix(in srgb,var(--dsw-alias-state-success-primary) 35%,var(--o-surface));
		  --o-warn-line:color-mix(in srgb,var(--dsw-alias-state-warn-primary) 35%,var(--o-surface));
		  --o-danger-line:color-mix(in srgb,var(--dsw-alias-state-error-primary) 35%,var(--o-surface));
		  --o-info-line:color-mix(in srgb,var(--dsw-alias-state-business-primary) 35%,var(--o-surface));
		  --o-neutral-line:var(--o-line);
		  /* ★ 抽屉的遮罩：两套主题都要压暗背景（浅色用深墨，深色用深画布）。
		     用 light-dark() 分主题取，仍然只由令牌派生 —— 布局层里没有一个颜色字面量。 */
		  --o-scrim:light-dark(color-mix(in srgb,var(--dsw-alias-label-primary) 32%,transparent),color-mix(in srgb,var(--dsw-alias-bg-base) 72%,transparent));
		  --o-ctl-inset:inset 0 1px 2px rgba(15,19,25,.04);
		  --o-mono:ui-monospace,SFMono-Regular,"SF Mono",Menlo,Consolas,monospace;
		  --o-s1:4px; --o-s2:8px; --o-s3:12px; --o-s4:16px; --o-s5:24px; --o-s6:32px;
		}
		`;

		/**
		 * ★★ 布局层（这一版新增）：**页面骨架 + 一个断点**。
		 *
		 * 【为什么必须有这一层】
		 *   上一版所有外观都是内联 style。内联样式能表达颜色/间距/字号，**表达不了媒体查询** ——
		 *   于是"窄屏时两列塌成一列"这类布局要求根本写不出来（当时靠 `auto-fit` 在计数卡上
		 *   打了补丁，但页面级的排布仍然固定）。这就是那一层的天花板。
		 *   ⇒ 加一个真正的 CSS 层：**结构**（页面、页头、滚动体、两列网格、抽屉）在这里，
		 *     **颜色**仍然只从令牌层取（`var(--o-*)`）—— 这一层里**没有一个颜色字面量**，
		 *     所以浅色/深色主题切换时它一个字都不用改。
		 *
		 * 【滚动 idiom（t39）没有变】
		 *   `.oecm-page` = 撑满槽位 + `overflow:hidden`；
		 *   `.oecm-page-body` = 唯一的内部滚动体（`flex:1 1 0%; min-height:0; overflow-y:auto`）。
		 *   `min-height:0` 是关键：flex 子项默认 `min-height:auto`，不写它内容会把滚动体顶大。
		 *   抽屉打开时给滚动体加 `--locked`（`overflow:hidden`）⇒ 同一时刻仍然**只有一个**
		 *   滚动体（抽屉自己的 body），不会出现两条滚动条同时动。
		 *
		 * 【断点】
		 *   `.oecm-grid-2` 在 ≥900px 是两列、窄于 900px 塌成一列；页头在窄屏换行、抽屉占满宽。
		 *   断点按**面板/内容区宽度**生效（媒体查询测的是视口，而面板本身就在视口内；
		 *   浏览器实测的前后宽度记在本次交付的证据里）。
		 */
		const OECM_LAYOUT_CSS = `
		.oecm-page{
		  position:relative;
		  height:100%;
		  min-height:0;
		  display:flex;
		  flex-direction:column;
		  overflow:hidden;
		  background:var(--o-bg);
		  color:var(--o-ink);
		  font-family:var(--dsw-font-family,system-ui,sans-serif);
		  font-size:14px;
		  line-height:1.5;
		  box-sizing:border-box;
		}
		.oecm-page *{box-sizing:border-box}
		.oecm-page-head{
		  flex:0 0 auto;
		  display:flex;
		  align-items:center;
		  gap:var(--o-s3);
		  padding:14px 20px 12px;
		  border-bottom:1px solid var(--o-line);
		  background:var(--o-surface);
		}
		.oecm-head-main{
		  display:flex;
		  align-items:baseline;
		  gap:var(--o-s3);
		  min-width:0;
		  flex:1 1 auto;
		  flex-wrap:wrap;
		}
		.oecm-page-title{
		  margin:0;
		  font-size:22px;
		  font-weight:660;
		  letter-spacing:-.015em;
		  line-height:1.25;
		  white-space:nowrap;
		}
		.oecm-page-sub{
		  color:var(--o-ink-3);
		  font-size:12.5px;
		  line-height:1.6;
		}
		.oecm-page-actions{
		  display:flex;
		  align-items:center;
		  gap:var(--o-s2);
		  flex-wrap:wrap;
		  margin-left:auto;
		}
		.oecm-page-body{
		  flex:1 1 0%;
		  min-height:0;
		  overflow-y:auto;
		  padding:16px 20px 28px;
		}
		.oecm-page-body--locked{overflow:hidden}
		.oecm-stack{display:flex;flex-direction:column;gap:var(--o-s4);min-width:0}
		.oecm-grid-2{
		  display:grid;
		  grid-template-columns:repeat(2,minmax(0,1fr));
		  gap:var(--o-s4);
		  align-items:start;
		}
		.oecm-actions{display:flex;align-items:center;gap:var(--o-s2);flex-wrap:wrap}
		.oecm-card{
		  background:var(--o-surface);
		  border:1px solid var(--o-line);
		  border-radius:var(--o-r-card);
		  box-shadow:var(--o-sh-1);
		  padding:14px 16px;
		  min-width:0;
		}
		.oecm-section-head{
		  display:flex;
		  align-items:center;
		  gap:var(--o-s3);
		  flex-wrap:wrap;
		  margin-bottom:var(--o-s3);
		}
		.oecm-section-title{
		  margin:0;
		  font-size:14px;
		  font-weight:620;
		  letter-spacing:-.005em;
		}
		.oecm-muted{color:var(--o-ink-3);font-size:12.5px;line-height:1.65}
		.oecm-pill-row{display:flex;flex-wrap:wrap;gap:6px}
		.oecm-note-warn{
		  margin-bottom:var(--o-s3);
		  padding:8px 10px;
		  border-radius:var(--o-r-ctl);
		  border:1px solid var(--o-warn-line);
		  background:var(--o-warn-bg);
		  color:var(--o-warn-ink);
		  font-size:12px;
		  line-height:1.6;
		}
		.oecm-fail-first{display:flex;flex-direction:column;gap:var(--o-s2);min-width:0}
		.oecm-fail-head{display:flex;align-items:center;gap:var(--o-s2);flex-wrap:wrap}
		.oecm-fail-list{display:flex;flex-direction:column;gap:6px}
		.oecm-fail-item{
		  display:flex;
		  align-items:center;
		  gap:var(--o-s2);
		  padding:7px 9px;
		  border-radius:var(--o-r-ctl);
		  border:1px solid var(--o-danger-line);
		  background:var(--o-danger-bg);
		  min-width:0;
		}
		.oecm-check-id{
		  font-family:var(--o-mono);
		  font-size:11.5px;
		  color:var(--o-ink-3);
		  white-space:nowrap;
		}
		.oecm-fail-name{flex:1 1 auto;min-width:0;font-size:12.5px;line-height:1.5;overflow-wrap:anywhere}
		.oecm-tabbar{
		  display:flex;
		  gap:2px;
		  border-bottom:1px solid var(--o-line);
		}
		.oecm-tab{
		  appearance:none;
		  background:transparent;
		  font:inherit;
		  cursor:pointer;
		  padding:8px 14px;
		  margin-bottom:-1px;
		  border-width:0 0 2px 0;
		  border-style:solid;
		  border-color:transparent;
		  color:var(--o-ink-3);
		  font-weight:500;
		  font-size:13px;
		}
		.oecm-tab[data-active="true"]{
		  border-bottom-color:var(--o-brand);
		  color:var(--o-ink);
		  font-weight:600;
		}
		.oecm-details{
		  border:1px solid var(--o-line);
		  border-radius:var(--o-r-card);
		  background:var(--o-surface);
		  min-width:0;
		}
		.oecm-details-summary{
		  cursor:pointer;
		  user-select:none;
		  list-style:none;
		  padding:9px 14px;
		  font-size:12px;
		  color:var(--o-ink-3);
		}
		.oecm-scrim{
		  position:absolute;
		  inset:0;
		  z-index:20;
		  display:flex;
		  justify-content:flex-end;
		  background:var(--o-scrim);
		}
		.oecm-sheet{
		  width:min(560px,100%);
		  height:100%;
		  display:flex;
		  flex-direction:column;
		  min-height:0;
		  background:var(--o-surface);
		  border-left:1px solid var(--o-line);
		}
		.oecm-sheet-head{
		  flex:0 0 auto;
		  display:flex;
		  align-items:center;
		  gap:var(--o-s3);
		  padding:14px 16px;
		  border-bottom:1px solid var(--o-line);
		}
		.oecm-sheet-title{margin:0;font-size:15px;font-weight:620}
		.oecm-sheet-body{
		  flex:1 1 0%;
		  min-height:0;
		  overflow-y:auto;
		  padding:16px;
		  display:flex;
		  flex-direction:column;
		  gap:var(--o-s4);
		}
		@media (max-width:900px){
		  .oecm-grid-2{grid-template-columns:minmax(0,1fr)}
		  .oecm-page-head{flex-wrap:wrap;align-items:flex-start}
		  .oecm-page-actions{margin-left:0;width:100%}
		  .oecm-page-title{font-size:19px}
		  .oecm-page-body{padding:12px 12px 24px}
		  .oecm-sheet{width:100%;border-left:0}
		}
		.topo-summary{display:grid;gap:var(--o-s3)}
		.topo-summary-head{display:flex;align-items:center;gap:var(--o-s2);flex-wrap:wrap}
		.topo-summary-meta{display:flex;align-items:center;gap:6px 12px;flex-wrap:wrap;font-size:12px;color:var(--o-ink-3)}
		.topo-headline{font-size:15px;font-weight:620;line-height:1.5;color:var(--o-ink)}
		.topo-notes{display:flex;flex-wrap:wrap;gap:6px}
		.topo-main{display:grid;grid-template-columns:minmax(0,2fr) minmax(0,3fr);gap:var(--o-s4);align-items:start;min-width:0}
		.topo-left,.topo-right{min-width:0;display:flex;flex-direction:column;gap:var(--o-s3)}
		.topo-groups-svg{display:block;width:100%;height:auto;max-width:560px;margin:0 auto;user-select:none}
		/* 焦点框只圈住计数，不描出整条斜线的外接矩形。 */
		.topo-groups-svg .topo-edge:focus{outline:none}
		.topo-edge:focus-visible > .topo-edge-focus{stroke:var(--o-brand);stroke-width:2.5}
		.topo-port:focus-visible,.topo-arc:focus-visible,.topo-focusable:focus-visible{outline:2px solid var(--o-brand);outline-offset:2px}
		.topo-filter-bar{display:flex;align-items:center;gap:var(--o-s2);flex-wrap:wrap;font-size:12.5px;color:var(--o-ink-2);padding:8px 10px;border:1px solid var(--o-line);border-radius:var(--o-r-ctl);background:var(--o-surface-2)}
		.topo-legend{display:flex;flex-wrap:wrap;gap:6px 10px;align-items:center}
		.topo-legend-item{display:inline-flex;align-items:center;gap:5px;font-size:11.5px;color:var(--o-ink-2)}
		.topo-legend-swatch{width:9px;height:9px;border-radius:50%;flex:none}
		.topo-device-head{display:flex;align-items:center;gap:var(--o-s2);flex-wrap:wrap}
		.topo-device-ip{font-family:var(--o-mono);font-size:13px;font-weight:620}
		.topo-device-meta{display:flex;align-items:center;gap:6px 10px;flex-wrap:wrap;font-size:12px;color:var(--o-ink-3);line-height:1.55}
		.topo-lane-scroll{overflow-x:auto;overflow-y:hidden;border:1px solid var(--o-line);border-radius:var(--o-r-ctl);background:var(--o-surface);padding:4px 0;max-width:100%}
		.topo-lane-scroll:focus-visible{outline:2px solid var(--o-brand);outline-offset:2px}
		.topo-lane-svg{display:block}
		.topo-info{min-height:18px;font-size:12px;color:var(--o-ink-2);line-height:1.55;overflow-wrap:anywhere}
		.topo-table{width:100%;border-collapse:collapse;font-size:12px}
		.topo-table th,.topo-table td{text-align:left;padding:5px 8px;border-bottom:1px solid var(--o-line);vertical-align:top;overflow-wrap:anywhere}
		.topo-table th{color:var(--o-ink-3);font-weight:560;font-size:11.5px}
		.topo-table td{font-variant-numeric:tabular-nums}
		.topo-load-groups{container:load-view / inline-size;display:grid;gap:var(--o-s4);min-width:0}
		.topo-load-grid{display:grid;grid-template-columns:minmax(0,1fr);gap:var(--o-s3);min-width:0;align-items:start}
		@container load-view (min-width:720px){.topo-load-grid{grid-template-columns:repeat(2,minmax(0,1fr))}}
		@container load-view (min-width:1500px){.topo-load-grid{grid-template-columns:repeat(4,minmax(0,1fr))}}
		.topo-load-group{display:flex;flex-direction:column;gap:var(--o-s2);min-width:0}
		.topo-load-group-title{font-size:14px;font-weight:650;letter-spacing:-.01em;color:var(--o-ink);margin:0}
		.topo-load-view-toggle{display:inline-flex;gap:4px;align-items:center}
		.topo-load-view-toggle button{border:1px solid var(--o-line);border-radius:var(--o-r-pill);padding:5px 10px;background:var(--o-surface);color:var(--o-ink-2);font:inherit;font-size:12px;cursor:pointer}
		.topo-load-view-toggle button[aria-pressed="true"]{background:var(--o-brand-bg);border-color:var(--o-brand);color:var(--o-ink);font-weight:650}
		.topo-load-view-toggle button:focus-visible{outline:2px solid var(--o-brand);outline-offset:2px}
		.topo-load-groups[data-view-mode="statistics"]{grid-template-columns:minmax(0,1fr);overflow-x:auto;padding-bottom:var(--o-s1)}
		.topo-load-group[data-direction]{min-width:calc(var(--load-cols) * 264px - var(--o-s3))}
		.topo-load-group[data-direction] .topo-load-grid{grid-template-columns:repeat(var(--load-cols),minmax(0,1fr));align-items:stretch}
		.topo-load-group[data-direction] .oecm-card{padding:var(--o-s3)}
		.topo-load-group[data-direction] .topo-load-group-title{display:flex;align-items:center;gap:var(--o-s2)}
		.topo-load-group[data-direction] .topo-load-group-title::before{content:"";width:10px;height:10px;border-radius:3px;background:var(--load-color)}
		.topo-load-chart-meta{font-size:11px;color:var(--o-ink-2)}
		.topo-load-stat-chart{display:flex;flex-direction:column;gap:10px;margin-top:auto;font-variant-numeric:tabular-nums}
		.topo-load-plot{display:flex;gap:6px;font-size:11px;color:var(--o-ink-2);--plot-height:118px;--plot-top:18px}
		.topo-load-scale{display:flex;flex-direction:column;justify-content:space-between;align-items:flex-end;height:var(--plot-height);margin-top:var(--plot-top);line-height:0}
		.topo-load-bars{flex:1;min-width:0;padding:var(--plot-top) 1px 25px;overflow-x:auto}
		.topo-load-columns{position:relative;list-style:none;margin:0;padding:0;height:var(--plot-height);border-bottom:1px solid var(--o-line-2);background:linear-gradient(var(--o-line) 1px,transparent 1px) 0 0/100% var(--tick-gap)}
		.topo-load-column{position:absolute;bottom:0;height:100%;display:flex;align-items:flex-end;justify-content:center;outline-offset:-1px}
		.topo-load-column:hover,.topo-load-column:focus-visible{background:var(--o-surface-2);z-index:1}
		.topo-load-column:focus-visible{outline:1px solid var(--load-color)}
		.topo-load-column-fill{width:84%;min-width:1px;max-width:60px;background:var(--load-color);border-radius:2px 2px 0 0;position:relative}
		.topo-load-column-total{position:absolute;bottom:100%;left:50%;transform:translateX(-50%);color:var(--o-ink);line-height:16px;white-space:nowrap}
		.topo-load-columns[data-dense="true"] .topo-load-column:not(:hover,:focus-visible) .topo-load-column-total{display:none}
		.topo-load-columns[data-dense="true"] .topo-load-column:first-child .topo-load-column-total{left:0;transform:none}
		.topo-load-columns[data-dense="true"] .topo-load-column:last-child:not(:first-child) .topo-load-column-total{right:0;left:auto;transform:none}
		.topo-load-x-axis{position:relative;height:0}
		.topo-load-x-axis span{position:absolute;top:5px;white-space:nowrap;transform:translateX(-50%)}
		.topo-load-x-axis span:first-child{transform:none}
		.topo-load-x-axis span:last-child{transform:translateX(-100%)}
		.topo-load-empty-chart{display:grid;place-items:center;min-height:160px;font-size:12px;color:var(--o-ink-2)}
		.topo-load-grid .topo-table :is(th,td){vertical-align:middle;white-space:nowrap}
		.topo-load-grid .topo-table :is(th,td):is(:nth-child(2),:nth-child(3)){text-align:right}
		.topo-load-grid th[scope="row"]{font-family:var(--o-mono);color:var(--o-ink)}
		.topo-load-peer-port{font-family:var(--o-mono);color:var(--o-ink-2)}
		@media (max-width:900px){
		  .topo-main{grid-template-columns:minmax(0,1fr)}
		}
		`;

		/**
		 * 内联样式用的令牌句柄（值一律是 `var(--o-*)`，**不是** hex）。
		 *
		 * ⚠️ 要拼进字符串就拼令牌：`"1px solid " + T.line` —— 组件里**不许**再出现颜色字面量，
		 *    否则主题一换就会有一处对不上（而这正是这套东西存在的理由）。
		 * ⚠️ `--o-ok` / `--o-warn` / `--o-danger` / `--o-info` / `--o-brand` 这些**纯 status 色**
		 *    是留给**填充与图形**的（图标、圆点、插画），**不许**当文字色用（见上面 ② 的实测）。
		 */
		const T = {
		  // 面 / 线 / 字
		  bg: "var(--o-bg)",
		  surface: "var(--o-surface)",
		  surface2: "var(--o-surface-2)",
		  line: "var(--o-line)",
		  line2: "var(--o-line-2)",
		  ink: "var(--o-ink)",
		  ink2: "var(--o-ink-2)",
		  ink3: "var(--o-ink-3)",
		  brand: "var(--o-brand)",
		  brandBg: "var(--o-brand-bg)",
		  // 状态五档：**文字色与底色成对使用**（拆开用就会掉对比度）
		  okInk: "var(--o-ok-ink)", okBg: "var(--o-ok-bg)",
		  warnInk: "var(--o-warn-ink)", warnBg: "var(--o-warn-bg)",
		  dangerInk: "var(--o-danger-ink)", dangerBg: "var(--o-danger-bg)",
		  infoInk: "var(--o-info-ink)", infoBg: "var(--o-info-bg)",
		  neutralInk: "var(--o-neutral-ink)", neutralBg: "var(--o-neutral-bg)",
		  // ⚠️ 纯 status 色：**只给填充与图形**（图标、圆点、3px 色条、左边框），**不许**当文字色用
		  //    （它们在白底上实测只有 2.28:1，见上面 ② 的实测）。文字一律用上面那两对 ink/bg。
		  //    ⚠️ 这五个键**漏了很久**：`T.danger` 在删除确认框、危险区、进度步骤里都被引用过，
		  //       取到的是 `undefined` ⇒ 拼出来的 `"1px solid undefined"` 是非法值、整条声明被丢掉
		  //       （那几处的描边与"失败步"的颜色一直没生效）。补上它们是**修**，不是新造色。
		  ok: "var(--o-ok)", warn: "var(--o-warn)", danger: "var(--o-danger)",
		  info: "var(--o-info)", neutral: "var(--o-neutral)",
		  // ★ 向导（设计稿 03）新要的三样：状态**描边**档 / 填充上的文字 / 输入框内阴影
		  okLine: "var(--o-ok-line)", warnLine: "var(--o-warn-line)", dangerLine: "var(--o-danger-line)",
		  infoLine: "var(--o-info-line)", neutralLine: "var(--o-neutral-line)",
		  ctlInset: "var(--o-ctl-inset)",
		  // 圆角 / 阴影 / 字体 / 间距
		  rCard: "var(--o-r-card)", rCtl: "var(--o-r-ctl)", rPill: "var(--o-r-pill)",
		  sh1: "var(--o-sh-1)",
		  mono: "var(--o-mono)",
		  s1: "var(--o-s1)", s2: "var(--o-s2)", s3: "var(--o-s3)",
		  s4: "var(--o-s4)", s5: "var(--o-s5)", s6: "var(--o-s6)",
		};

		/** 状态胶囊的五对色（键 = 语义档，**不是**状态名；状态名到档的映射在各自的闭合表里）。 */
		/**
		 * 状态胶囊的五档：**文字色 + 浅底 + 描边**，三件套成对使用（拆开就会掉对比度）。
		 *
		 * ★ 为什么必须有一条 `line`（描边）：用户实测报了「`SKIPPED_ROLE` 没有正确的标签外圆框」。
		 *   量出来的原因：`neutral` 档的浅底是 `color-mix(label-tertiary 12%, surface)`
		 *   ≈ `rgb(245,246,247)`，而画布是 `rgb(245,246,249)` —— **两者几乎同色**，
		 *   于是这一档在画布上"没有框"在视觉上等于消失（有色的几档靠 10% 的淡色调撑着才看得见）。
		 *   ⇒ 描边由各自的 **ink** 派生（30% 透明度）：深浅两套主题、画布与卡片上**都有形**，
		 *     而且不引入新的色值（仍然是同一个语义色）。
		 */
		const PILL_BASE = {
		  ok: { ink: T.okInk, bg: T.okBg, line: "color-mix(in srgb, " + T.okInk + " 30%, transparent)" },
		  warn: { ink: T.warnInk, bg: T.warnBg, line: "color-mix(in srgb, " + T.warnInk + " 30%, transparent)" },
		  danger: { ink: T.dangerInk, bg: T.dangerBg, line: "color-mix(in srgb, " + T.dangerInk + " 30%, transparent)" },
		  info: { ink: T.infoInk, bg: T.infoBg, line: "color-mix(in srgb, " + T.infoInk + " 30%, transparent)" },
		  neutral: { ink: T.neutralInk, bg: T.neutralBg, line: "color-mix(in srgb, " + T.neutralInk + " 30%, transparent)" },
		};

		/**
		 * ★★ 两套**档名**必须都能解析（这是一次真实的回归，我搞坏过）。
		 *
		 * 面板里有两种档名：
		 *   · 我们自己用的短名：`ok` / `warn` / `danger` / `info` / `neutral`
		 *   · `STATUS_STYLE`（给状态用的）沿用 **DSH 原语的档名**：`success` / `warning` / `danger` / `info` / `neutral`
		 *
		 * ⚠️ 回归现场：我把图例与逐项的状态标签从 DSH 的 `Tag` 换成自己的 `Pill` 时，
		 *    **没检查这层映射** —— `success` / `warning` 不是 `PILL_PAIR` 的键，
		 *    于是 `Pill` 静默退到 `PILL_PAIR.neutral`：**`PASS` 与 `DATA_MISSING` 双双变灰**
		 *    （用户一眼看出来："通过怎么变成灰色的了"）。
		 *    ⚠️ 更值得记的是：**我上一轮的实测数据里就有它**（PASS 的描边与底色都是灰的），
		 *    我只看了 `border-width: 1px` 就宣布修好了 —— **量了却没读**。
		 *
		 * ⇒ 这里把两套名字都登记上（同一份值），并配一条网：
		 *    `test/pill-tone.test.mjs` 断言 `STATUS_STYLE` 用到的每一个 tone **都能在 `PILL_PAIR`
		 *    里解析**（否则就会静默退到 neutral）。缺一个就红。
		 */
		const PILL_PAIR = Object.assign({}, PILL_BASE, {
		  success: PILL_BASE.ok,
		  warning: PILL_BASE.warn,
		});

		/**
		 * 状态胶囊：**一个点 + 一句文字**。
		 *
		 * ⚠️ 色只能从 [PILL_PAIR] 里取（那是上面量过对比度的五对）；认不出的档一律落 `neutral`
		 *    （查表走 `hasOwnProperty` —— `PILL_PAIR["constructor"]` 会命中原型上的函数，
		 *    那会把一个函数当色对用，而且不报错）。
		 * ⚠️ 中文标签是给人看的，**后端原值由调用方放进 `title`** —— 一个都不能丢。
		 *
		 * ★ 可选 `glyph`：把前面那颗"点"换成**有形状**的标记（勾 / 叉 / 信息圈 / 减号圈…，
		 *   见 `STATUS_GLYPH`）。**只给逐条结论那一行用**：那一行要求"形状 + 颜色 + 措辞"
		 *   三样一起区分状态，不能只靠颜色（设计稿 04；色盲可达性）。
		 *   计数胶囊与图例仍用默认的点（同一屏里不要把同一状态画成两种图形语法）。
		 */
		function Pill(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const tone = typeof props.tone === "string" ? props.tone : "";
		  const pair = Object.prototype.hasOwnProperty.call(PILL_PAIR, tone) ? PILL_PAIR[tone] : PILL_PAIR.neutral;
		  return jsxs("span", {
		    "data-oecm-spike": props.slot ?? "pill",
		    "data-tone": props.tone ?? "neutral",
		    title: props.title,
		    style: {
		      display: "inline-flex", alignItems: "center", gap: "5px",
		      height: "21px", padding: "0 8px", borderRadius: T.rPill,
		      border: "1px solid " + pair.line, whiteSpace: "nowrap",
		      fontSize: "11.5px", fontWeight: 560, letterSpacing: ".01em",
		      color: pair.ink, background: pair.bg,
		    },
		    children: [
		      // 点用 currentColor（与文字同色）⇒ 换档只改一处
		      props.glyph
		        ? jsx(StatusGlyph, { key: "d", kind: props.glyph })
		        : jsx("span", { key: "d", "aria-hidden": "true", style: { width: "6px", height: "6px", borderRadius: "50%", background: "currentColor", flex: "none" } }),
		      jsx("span", { key: "t", children: props.children }),
		    ],
		  });
		}

		/**
		 * 发一个同源 JSON 请求，并归一化成 `{ ok, status, body }`。
		 *
		 * ⚠️ 三种失败必须在界面上**分得开**（沿用宿主半边的四个 code）：
		 *    连不上本插件的路由 / 宿主连不上 OECM / OECM 明确拒绝（403 等，带上它自己说的话）。
		 */
		async function callJson(path, options) {
		  const init = { headers: { accept: "application/json" }, ...(options ?? {}) };
		  if (init.body !== undefined && init.body !== null && typeof init.body !== "string") {
		    init.headers["content-type"] = "application/json";
		    init.body = JSON.stringify(init.body);
		  }
		  let res;
		  try {
		    res = await fetch(path, init);
		  } catch (e) {
		    return { ok: false, status: 0, body: { error: { code: "PLUGIN_ROUTE_UNAVAILABLE", message: "连本插件的宿主路由失败（插件可能没挂载）", detail: String(e.message ?? e) } } };
		  }
		  let body = null;
		  try {
		    body = await res.json();
		  } catch (e) {
		    body = null;
		  }
		  if (body === null) {
		    return { ok: false, status: res.status, body: { error: { code: "UPSTREAM_ERROR", message: "宿主路由没有返回 JSON", detail: "HTTP " + String(res.status) } } };
		  }
		  return { ok: body.ok === true, status: res.status, body };
		}

		/**
		 * 把一次调用结果显示成**一句可读的话**：**只用后端给的原话**，前端不另编。
		 *
		 * ⚠️ 上游的 JSON 是原样带回来的（宿主半边不重写）⇒ 这里能拿到 OECM 自己的
		 *    `code` / `message` / `detail` / `required`，照抄即可。
		 */
		/**
		 * 把后端那条**长失败消息**压成一句人话。
		 *
		 * 后端（`NetconfSnapshotLoader`）的消息里塞了三样用户不需要的东西：
		 *   ① 异常链（`NetconfConnectException：…：SshException：…`）；
		 *   ② 内部标识（`openconfig platform 的 <components/>`、`RPC 标签 get-components-full`、`步骤 components`）；
		 *   ③ 一段"为什么拒绝产出"的机制说明（三句）。
		 *
		 * 2026-11 裁决：用户不需要感知这些。正文只留"取不到什么 + 一句原因"，
		 * 原话仍在技术细节里（URL 加 ?raw=1 可见）。
		 */
		function humanStepError(msg) {
		  var m = String(msg === null || msg === undefined ? "" : msg);
		  // ② 去掉含内部标识的括号（`<components/>`、`步骤 xxx`、`RPC 标签 xxx`）
		  m = m.replace(/（[^）]*(?:<[^>]*>|步骤\s|RPC 标签)[^）]*）/g, "");
		  // ① 去掉异常链：`—— ` 之后全是排障细节；再从链里挑出最后一句人能读的原因
		  var chain = "";
		  var cut = m.indexOf("——");
		  if (cut >= 0) {
		    chain = m.slice(cut + 2);
		    m = m.slice(0, cut);
		  }
		  // ③ 去掉"为什么拒绝产出"那段机制说明（以"缺少任何一份数据"开头）
		  var why = m.indexOf("缺少任何一份数据");
		  if (why >= 0) m = m.slice(0, why);
		  m = m.trim().replace(/[。，,]$/, "");
		  // 卡片头已经写着"本次分步 · oxc-d" ⇒ 消息里的"设备 oxc-d 本次"是重复
		  m = m.replace(/^设备\s+\S+\s*本次取不到/, "取不到");
		  // 从异常链里找一个短原因（只认这几种，认不出就不猜）
		  var short = "";
		  var known = ["连接被拒绝", "连接超时", "认证失败", "主机密钥不符", "名称解析失败"];
		  for (var i = 0; i < known.length; i++) {
		    if (chain.indexOf(known[i]) >= 0) { short = known[i]; break; }
		  }
		  return short === "" ? m : m + "：" + short;
		}

		function describeCall(result) {
		  // ⚠️ 宿主半边自己的错误（连不上上游 / 令牌读不到…）：**对象**形状 {code,message,detail}
		  if (result.body.error !== undefined) {
		    const e = result.body.error;
		    return { tone: "danger", text: String(e.message ?? "调用失败") + (e.detail ? "：" + String(e.detail) : "") + "（" + String(e.code) + "）" };
		  }
		  const up = result.body.response ?? {};
		  if (result.ok) {
		    // 触发 202 / 申请 202 / 批准 200 —— 字段名照抄后端
		    const bits = [];
		    if (up.state !== undefined) bits.push("state=" + String(up.state));
		    if (up.requestId !== undefined) bits.push("requestId=" + String(up.requestId));
		    if (up.id !== undefined) bits.push("id=" + String(up.id));
		    if (up.device !== undefined) bits.push("device=" + String(up.device));
		    if (up.startedAt !== undefined) bits.push("startedAt=" + String(up.startedAt));
		    if (up.expiresAt !== undefined) bits.push("expiresAt=" + String(up.expiresAt));
		    if (up.approvedUntil !== undefined) bits.push("approvedUntil=" + String(up.approvedUntil));
		    return { tone: "success", text: "已受理：" + (bits.length > 0 ? bits.join(" · ") : JSON.stringify(up).slice(0, 200)) };
		  }
		  // ⚠️ 上游（OECM）的错误形状是**顶层字段**：{error: "digest_mismatch", message: "…", …}
		  //    —— 不是 {error:{code,message}}。两种都认，但**只转述后端说过的话**。
		  const code = typeof up.error === "string" ? up.error : (up.error && up.error.code ? String(up.error.code) : "");
		  const parts = [String(up.message ?? (up.error && up.error.message) ?? "后端拒绝了这次调用")];
		  if (code !== "") parts.push("error=" + code);
		  if (up.required !== undefined) parts.push("缺少能力：" + String(up.required));
		  if (up.expectedDigest !== undefined) parts.push("后端记录的摘要：" + String(up.expectedDigest));
		  // ★ t78：挑战/指纹不符时后端会回 `expected`（它期望的那个值）——**原样显示**，
		  //   让人自己看清"我打的是 A、后端要的是 B"（面板不替他纠正、不自动重试）。
		  if (up.expected !== undefined) parts.push("后端期望：" + String(up.expected));
		  if (up.planned !== undefined) parts.push("申请里写定的：" + String(up.planned));
		  if (up.state !== undefined) parts.push("该申请现在的状态：" + String(up.state));
		  if (up.detail !== undefined) parts.push(String(up.detail));
		  return { tone: "danger", text: parts.join("；") };
		}

		/**
		 * 待批列表的 `requests` 字段：后端目前是**字符串里嵌 JSON**（不是真数组）。
		 *
		 * ⚠️ 这是**后端与面板对不上的一处**（已上报 Lead、未自行改契约）：
		 *    `InspectionApprovalRoutes.read` 把每条 `renderOne(...)` 的 JSON 文本用
		 *    `joinToString(",", "[", "]")` 拼成**一个字符串**再塞进 JSON。
		 * ⇒ 面板按**实际形状**解析，并**同时兼容**将来改成真数组的情形（两种都认，不猜字段）。
		 */
		function parseRequestList(raw) {
		  if (Array.isArray(raw)) return raw;
		  if (typeof raw === "string" && raw.trim() !== "") {
		    try {
		      const parsed = JSON.parse(raw);
		      return Array.isArray(parsed) ? parsed : [];
		    } catch (e) {
		      return [];
		    }
		  }
		  return [];
		}

		// ============================================================================
		// ★★ 「静默写错」网（t71）——渲染文本里**不许**出现这四个记号
		//
		// 它们全都是**同一族**：JS **不报错**，只是把一句鬼话静静写给用户，日志干干净净。
		//   · `[object Object]`  —— 把对象/结构体拼进字符串（**本笔修的就是它**：待批行把
		//                            `formatLocal(...)` 的返回值直接拼了进去）
		//   · `[object Promise]` —— 忘了 await
		//   · `undefined`        —— 字段取错/少传
		//   · `NaN`              —— 算术或时间解析失败
		//
		// ★ 为什么是"对整棵渲染树"的断言，而不是"防住某一个调用点"：
		//   面板**每次渲染完**都拿 panel-root 的可见文本查一遍 ⇒ 任何位置、任何条件分支、
		//   将来新增的代码与新增的字段**都被覆盖**；而"某一行写法正确"只能防住那一行。
		// ★ 为什么必须**大声**：本类缺陷的全部危害就是"静默"。故：顶部横幅 + `console.error`。
		//   ⚠️ 横幅里出现的记号要**打码**（见 maskToken）——否则横幅自己会把记号写进 DOM，
		//      下一次扫描又命中它（自我触发）。
		// ★ 豁免：确实要显示这四个词的文案必须**逐条登记**（`SILENT_WRONG_EXEMPT`）：
		//   条目数**钉死**、每条必须写明理由、**躺着会红**（照 t61 白名单的形态：多一条少一条都红）。
		// ============================================================================
		/** @oecm-text-guard:begin */
		/** 四个记号的**权威清单**（顺序即报告顺序）。 */
		const SILENT_WRONG_TOKENS = ["[object Object]", "[object Promise]", "undefined", "NaN"];

		/**
		 * 允许出现的例外：`{ token, where, why }`。
		 * ⚠️ 目前**为空**（面板自己的文案里四个词一个都不该出现）；空表也是**钉死**的：见 PINNED_SIZE。
		 */
		const SILENT_WRONG_EXEMPT = [];

		/** 豁免条目数**钉死**：加/删条目都必须改这个常量（reviewer 一定会看到）。 */
		const SILENT_WRONG_EXEMPT_PINNED_SIZE = 0;

		/**
		 * 把记号**打码**后放进人看的文本（避免横幅自我触发；原样只进 console）。
		 *
		 * ⚠️ 手法是在**第一个字符后插一个零宽空格**：人看着还是 `[object Object]` / `undefined`
		 *   （诊断信息一点没丢），但 `textContent` 里**不再是**那个字面量 ⇒ 横幅不会把网自己弄红。
		 * ⚠️ 不改成别的词（如"对象"）：那会让人查不到到底是哪个记号 —— 这是给排障用的。
		 */
		function maskToken(token) {
		  const s = String(token === null || token === undefined ? "" : token);
		  return s.length <= 1 ? s : s.slice(0, 1) + "\u200B" + s.slice(1);
		}

		/**
		 * 在**文本**里找"静默写错"的记号（这就是那条断言的本体）。
		 *
		 * @param text 任意可见文本（运行时传 `panel-root.textContent`）
		 * @param exempt 豁免表（默认 [SILENT_WRONG_EXEMPT]；测试会传别的）
		 * @returns `[{ token, at, sample }]`，按 SILENT_WRONG_TOKENS 的顺序、每个记号只报第一次出现
		 */
		function findSilentWrongText(text, exempt) {
		  const list = Array.isArray(exempt) ? exempt : SILENT_WRONG_EXEMPT;
		  const s = String(text === null || text === undefined ? "" : text);
		  const out = [];
		  for (const token of SILENT_WRONG_TOKENS) {
		    if (list.some((e) => e && e.token === token)) continue;
		    const at = s.indexOf(token);
		    if (at >= 0) {
		      out.push({ token, at, sample: s.slice(Math.max(0, at - 30), Math.min(s.length, at + token.length + 30)) });
		    }
		  }
		  return out;
		}

		/** 豁免表自身要过一遍（条目数钉死 + 每条要有位置与理由 + 记号必须是清单里的四个）。 */
		function checkExemptions(list) {
		  const problems = [];
		  if (list.length !== SILENT_WRONG_EXEMPT_PINNED_SIZE) {
		    problems.push("豁免条目数=" + String(list.length) + "，钉死的是 " + String(SILENT_WRONG_EXEMPT_PINNED_SIZE) + "（加/删都要改常量并写理由）");
		  }
		  list.forEach((e, i) => {
		    if (!e || SILENT_WRONG_TOKENS.indexOf(e.token) < 0) problems.push("第 " + String(i + 1) + " 条的 token 不在四个记号里：" + JSON.stringify(e && e.token));
		    if (!e || typeof e.where !== "string" || e.where.trim() === "") problems.push("第 " + String(i + 1) + " 条没写「哪段文案」（where）");
		    if (!e || typeof e.why !== "string" || e.why.trim().length < 20) problems.push("第 " + String(i + 1) + " 条的理由太短（要能核对，至少 20 字）");
		  });
		  return problems;
		}
		/** @oecm-text-guard:end */

		/** DSH 原语（种子模块；`require` 由宿主运行时解析）。 */
		const PRIMITIVES = "@deepseek-ai/dsh-client-ui-primitives";

		/**
		 * 后端**闭合词汇表**的渲染表：键就是后端给的字符串，一个字都不改。
		 *
		 * ⚠️ 纪律①：UI **不得另发明一套状态名**。左边的键只能是后端会发的那几个。
		 * ⚠️ 纪律②：`OBSERVED` 用 `info`（蓝）——**不是** `success`（绿），也不该是 `danger`（红）：
		 *    它只是事实记录，既不代表通过也不代表故障。`PASS` 用 `success` ⇒ 两者一眼可分。
		 * ⚠️ 若后端新增了状态而这里没有条目，会落到"未登记"分支：**显示后端原名 + 一句"未登记"**，
		 *    绝不猜它是好是坏。
		 */
		const STATUS_STYLE = {
		  PASS: { tone: "success", short: "通过" },
		  FAIL: { tone: "danger", short: "不满足判据" },
		  // 2026-11 裁决：短标签只留**状态名**。"不是结论"这类解释由 tone（info 档，不绿）承担 ——
		  // 用户看到"观测值"就知道它不是通过/失败，不需要旁边再写一句辩解。
		  OBSERVED: { tone: "info", short: "观测值" },
		  DATA_MISSING: { tone: "warning", short: "没读到" },
		  SKIPPED_ROLE: { tone: "neutral", short: "角色跳过" },
		  SKIPPED_IDLE_CROSS: { tone: "neutral", short: "交叉活跃时跳过" },
		  // ⚠️ t52 新增的状态（`CheckStatus` 序号 8，只追加）。三条纪律，改措辞时不许破：
		  //   ① 不得着绿：它是"没评估"，不是"通过"（纪律③）；
		  //   ② 不得暗示"不适用"：维护侧 R15 的原话是"未使用并不天然意味着 FAIL，
		  //      也不天然意味着不适用"——"该不该被使用"是规划问题，本项判不了；
		  //   ③ 必须显示本名：面板不自造别名（Tag 里印的就是后端给的 `status.name`）。
		  //   ⚠️ 与 `SKIPPED_ROLE` 必须一眼可分：两者同属"跳过"族，但**原因不同** ——
		  //      一个是"按角色跳过"（这个对象本项永远不管），一个是"按范围跳过"（本项只管
		  //      范围内的对象，范围由配置口径给出）。混在一起的后果是 t52 那笔的意义
		  //      （按角色筛选不再捞到空口）在界面上又糊回去。
		  SKIPPED_UNUSED: { tone: "neutral", short: "范围跳过" },
		  // ⚠️ t58 补的两个状态：后端枚举里**早就有**，面板此前漏登记 ⇒ 落 `UNKNOWN_STYLE`
		  //    （不猜好坏、也不会着绿，所以此前是**外观问题**，不是正确性问题）。
		  //    文案是**后端 `CheckStatus` 的 KDoc + app 的报告口径（`CheckRun.explainStatus`）的转述**，
		  //    不自造语义。三条纪律逐条守住：
		  //    ① 不得着绿：两者都不是判据结论（模型里只有 PASS / FAIL 是结论，见 `isVerdict`）；
		  //    ② 不得暗示后端没说的判断：不写「故障」、不写「不适用」、不写「跳过」——
		  //       `PENDING_CONVERGENCE` 后端**明写**「非异常」，`DISABLED` 后端只说是**配置**关闭；
		  //    ③ 必须显示本名：Tag 里印的就是后端给的 `status.name`，面板不起别名。
		  // ⚠️ 两者**不是同族**（一个是设备侧的过渡态，一个是运维的配置选择）⇒ 颜色**刻意不同**：
		  //    过渡态用 `info`（蓝，与 `OBSERVED` 同属「事实 · 不是结论」那一档），
		  //    配置关闭用 `neutral`（灰，与跳过族同属「没有结论可看」那一档）。
		  // ★ 灰档（阶梯第 5 档）的成员不只"跳过"族（t60）：
		  //   `DISABLED` 的后端语义是"该检查项被配置关闭"，
		  //   `PENDING_CONVERGENCE` 是"交叉作业后的收敛过渡期（非异常）"——
		  //   两者**都不是"不适用"**，给它们各自的说法，别再让它们落到"未登记"。
		  // ★★ 合并裁决（Lead，t58 × t60 冲突）：
		  //   `PENDING_CONVERGENCE` 保 t58 的 `info`，`DISABLED` 保 t60 的文案。
		  //   理由：t60 分支基于 t58 之前的 master ⇒ 它的"灰档"归属是【分支落后】造成的，
		  //   不是独立结论；而后端**明说** `PENDING_CONVERGENCE` 非异常（§4.7）
		  //   ⇒ 它是"**事实 · 不是结论**"那一档（同 `OBSERVED`），与"没什么可看的灰"是**不同的事实**。
		  PENDING_CONVERGENCE: { tone: "info", short: "收敛过渡期" },
		  DISABLED: { tone: "neutral", short: "配置关闭" },
		};

		const UNKNOWN_STYLE = { tone: "outline", short: "未登记的状态名" };

		function statusStyle(status) {
		  const known = STATUS_STYLE[status];
		  if (known !== undefined) return known;
		  return { tone: UNKNOWN_STYLE.tone, short: UNKNOWN_STYLE.short };
		}

		// ============================================================================
		// ★★ 逐条结论的**形状**（设计稿 04：色盲可达性）
		//
		// 只靠颜色区分状态是不合格的（红绿难分的用户看不出「未通过」与「通过」）。
		// 所以每一族状态还有一颗固定的**图形**，与胶囊文字一起出现：
		//   通过 = 勾 · 未通过 = 叉 · 观测值 = 信息圈 · 缺失 = 警告三角 ·
		//   跳过 = 减号圈 · 收敛过渡 = 时钟 · 配置关闭 = 斜杠圈 · 未登记 = 问号圈
		//
		// ⚠️ 图形只按**状态名**取，绝不按"后果/严重级别"取：
		//    `OBSERVED` 绝不能画成勾（那就等于把它读成通过了，纪律②）；
		//    `SKIPPED_*` 也不能画成勾或叉（它们是"没评估"，不是结论）。
		// ⚠️ 查表必须走 `hasOwnProperty`：`STATUS_GLYPH["constructor"]` 会命中原型上的函数，
		//    那会把一个函数当成图形名传下去、而且不报错（与 `PILL_PAIR` 同一个坑）。
		// ⚠️ 未登记的状态名 → `help`（问号圈），**不猜好坏**。
		// ============================================================================
		const STATUS_GLYPH = {
		  PASS: "check",
		  FAIL: "cross",
		  OBSERVED: "info",
		  DATA_MISSING: "warn",
		  SKIPPED_ROLE: "minus",
		  SKIPPED_IDLE_CROSS: "minus",
		  SKIPPED_UNUSED: "minus",
		  PENDING_CONVERGENCE: "clock",
		  DISABLED: "slash",
		};

		function statusGlyphKind(status) {
		  return Object.prototype.hasOwnProperty.call(STATUS_GLYPH, status) ? STATUS_GLYPH[status] : "help";
		}

		/**
		 * 一颗**有形状、无颜色字面量**的状态标记（`currentColor` 取外层胶囊的 ink）。
		 *
		 * ⚠️ 只画在 16×16 的 viewBox 里、按 `size` 缩放：这样它在 11px 的胶囊里也认得出，
		 *    而且与 `Pill` 的高度（21px）不打架。
		 */
		function StatusGlyph(props) {
		  const jsx = require("react/jsx-runtime").jsx;
		  const kind = typeof props.kind === "string" ? props.kind : "help";
		  const size = typeof props.size === "number" ? props.size : 11;
		  const base = {
		    width: size, height: size, viewBox: "0 0 16 16", fill: "none",
		    "aria-hidden": "true", focusable: "false",
		    style: { flex: "none", display: "block" },
		  };
		  const stroke = { stroke: "currentColor", strokeWidth: 1.7, strokeLinecap: "round", strokeLinejoin: "round" };
		  const circle = function (key) {
		    return jsx("circle", { key: key, cx: 8, cy: 8, r: 5.6, stroke: "currentColor", strokeWidth: 1.5 });
		  };
		  const dot = function (key, cy) {
		    return jsx("circle", { key: key, cx: 8, cy: cy, r: 0.85, fill: "currentColor" });
		  };
		  if (kind === "check") {
		    return jsx("svg", Object.assign({}, base, { children: jsx("path", Object.assign({ d: "M3.4 8.4l3 3 6.2-7" }, stroke)) }));
		  }
		  if (kind === "cross") {
		    return jsx("svg", Object.assign({}, base, { children: jsx("path", Object.assign({ d: "M4.6 4.6l6.8 6.8M11.4 4.6l-6.8 6.8" }, stroke)) }));
		  }
		  if (kind === "info") {
		    return jsx("svg", Object.assign({}, base, { children: [circle("c"), jsx("path", Object.assign({ key: "s", d: "M8 7.3v3.9" }, stroke)), dot("d", 5.1)] }));
		  }
		  if (kind === "warn") {
		    return jsx("svg", Object.assign({}, base, { children: [
		      jsx("path", Object.assign({ key: "t", d: "M8 2.4l5.5 10.1H2.5z" }, stroke)),
		      jsx("path", Object.assign({ key: "s", d: "M8 6.6v3.1" }, stroke)),
		      dot("d", 11.9),
		    ] }));
		  }
		  if (kind === "minus") {
		    return jsx("svg", Object.assign({}, base, { children: [circle("c"), jsx("path", Object.assign({ key: "s", d: "M5.4 8h5.2" }, stroke))] }));
		  }
		  if (kind === "clock") {
		    return jsx("svg", Object.assign({}, base, { children: [circle("c"), jsx("path", Object.assign({ key: "s", d: "M8 4.9V8l2.1 1.4" }, stroke))] }));
		  }
		  if (kind === "slash") {
		    return jsx("svg", Object.assign({}, base, { children: [circle("c"), jsx("path", Object.assign({ key: "s", d: "M4.7 4.7l6.6 6.6" }, stroke))] }));
		  }
		  // help（未登记的状态名）
		  return jsx("svg", Object.assign({}, base, { children: [
		    circle("c"),
		    jsx("path", Object.assign({ key: "s", d: "M6.2 6.3a1.9 1.9 0 1 1 2.5 1.8c-.5.2-.7.5-.7 1v.3" }, stroke)),
		    dot("d", 11.7),
		  ] }));
		}

		/**
		 * 状态**档名 → 图形色**（纯 status 色：只给圆点/左边框这类图形，**不当文字色**）。
		 *
		 * ⚠️ 两套档名都要能解析（`success`/`warning` 是原语 `Tag` 的档名，`ok`/`warn` 是我们自己的）：
		 *    解析不出来就退回 `neutral` —— 与 `Pill` 的兜底同一条规矩。
		 */
		const TONE_GRAPHIC = {
		  ok: T.ok, success: T.ok,
		  warn: T.warn, warning: T.warn,
		  danger: T.danger,
		  info: T.info,
		  neutral: T.neutral,
		};

		function toneGraphic(tone) {
		  return Object.prototype.hasOwnProperty.call(TONE_GRAPHIC, tone) ? TONE_GRAPHIC[tone] : T.neutral;
		}

		/**
		 * `notRun` 四类原因的**处置口径**：什么意思 + 该谁去处理。
		 *
		 * ⚠️ 键必须与后端 `InspectionReport.NotRunReason` 的 wire 名逐字一致；
		 *    未登记的原因**照样显示原名**并提示"本面板未登记其口径"，绝不猜。
		 * ⚠️ 这份表只是**兜底**：引擎已经把 `meaning` / `owner` 做成了数据（`NotRunReason` 的字段，
		 *    声明为"唯一事实来源"）—— 报告 JSON 里就带着它们，**优先用后端那份**（见 `notRunText`）。
		 *    本表用于后端没给这两个字段的情形（老报告/字段缺失），所以它必须与后端同义，
		 *    不能自己加判断（"这是缺陷"这类话只在后端这么说时才说）。
		 * ⚠️ `short` 是**正文里**的短标签（一行一个未跑行要用）：后端 reason 是内部枚举，
		 *    正文不显示原始枚举名（那条原始值在 `title` 与「技术细节」里）。
		 */
		const NOT_RUN_DOCTRINE = {
		  DISABLED_BY_CONFIG: { short: "配置关闭", meaning: "运维自己的选择：配置里该检查项 enabled=false（§2 的 #8/#9 写路径默认如此）。", owner: "运维（要跑就改配置）" },
		  NO_IMPLEMENTATION: { short: "没有实现", meaning: "没有插件提供这一项：待补齐实现。在补上之前本项没有任何结论，不能当成通过。", owner: "开发（补插件）" },
		  FAILED: { short: "执行失败", meaning: "执行中抛异常（只影响这一项，被隔离）。", owner: "开发（按 detail 里的异常类型与消息定位）" },
		  SKIPPED_BY_ITEM: { short: "本设备不适用", meaning: "检查项自己判定「本设备不适用」。这是有信息量的结论，不是失败。", owner: "若与预期不符 → 查该检查项的取数范围（运维+开发）" },
		};

		function notRunDoctrine(reason) {
		  const known = NOT_RUN_DOCTRINE[reason];
		  if (known !== undefined) return known;
		  return { short: "未登记原因", meaning: "未登记的原因（后端新增？）—— 原样显示，不猜它的含义。", owner: "先查后端模型的定义" };
		}

		/**
		 * 未跑项的**展示文本**：**优先用后端给的那一份**。
		 *
		 * 引擎的 `NotRunReason` 把"含义 + 该谁处理"做成了数据（注释里写明是**唯一事实来源**），
		 * 报告 JSON 因此带着 `meaning` / `owner`。面板再转述一份就会漂移
		 * （`NOT_RUN_DOCTRINE` 正是那种转述）⇒ 有后端字段就用后端的，
		 * 没有才退回本地表。**两边都不猜**：只显示，不追加判断。
		 */
		function notRunText(item) {
		  const doc = notRunDoctrine(item.reason);
		  const pick = function (v, fallback) { return typeof v === "string" && v.trim() !== "" ? v : fallback; };
		  return { short: doc.short, meaning: pick(item.meaning, doc.meaning), owner: pick(item.owner, doc.owner) };
		}

		// ============================================================================
		// ★★ 报告正文的「逐项清单」：筛选族与排序（设计稿 04）
		//
		// 设计稿 04 把 12 个检查项从"一堵墙"改成"一行一项、点开看逐条"：
		//   ① 折叠态：编号 + 名称 + **各状态的计数**（每个数字都是后端 `status` 的一次计数）；
		//   ② 展开态：逐条 subject / 期望 / 实际 / 说明；
		//   ③ 顶部筛选项：全部 / 仅未通过 / 观测 / 跳过 / 缺失 —— **只决定哪些行显示**，
		//      不动任何计数、不动任何状态（关掉 JS 时默认全部显示）。
		//
		// ⚠️ 筛选族是**呈现分堆**，不是给状态改名：每个族的成员都逐字是后端状态名，
		//    胶囊上印的仍是后端原名。族的**数字**是该族放行多少**行**（与点下去看到的行数一致），
		//    它不对任何一行下结论。
		// ⚠️ 「观测」**不属于「通过」**：它单独一族、单独着色（info/蓝）——
		//    这是纪律②的守门点（`OBSERVED` 不得被读成通过）。
		// ============================================================================
		const CHECK_FILTERS = [
		  { key: "all", label: "全部", keys: [], title: "全部检查项（含本次未跑的项）" },
		  { key: "fail", label: "仅未通过", keys: ["FAIL"], title: "只显示含 FAIL 的检查项" },
		  { key: "observed", label: "观测", keys: ["OBSERVED"], title: "只显示含 OBSERVED 的检查项（观测值不是结论）" },
		  { key: "skipped", label: "跳过", keys: ["SKIPPED_ROLE", "SKIPPED_IDLE_CROSS", "SKIPPED_UNUSED"], title: "只显示含跳过类状态（SKIPPED_ROLE / SKIPPED_IDLE_CROSS / SKIPPED_UNUSED）的检查项" },
		  { key: "missing", label: "缺失", keys: ["DATA_MISSING"], title: "只显示含 DATA_MISSING 的检查项（该读到的叶子没读到）" },
		];

		/**
		 * 一个检查项**落进哪些筛选族**（只数后端报出来的 `status`，不推导任何东西）。
		 *
		 * ⚠️ `pass` 不是筛选项（顶部没有"仅通过"），但它仍是这一行的一个**事实**，
		 *    所以照样写进 `data-families`（排障/量测要看得出"这一项确实报了 PASS"）。
		 */
		function checkFamilies(counts) {
		  const out = [];
		  if ((counts.PASS ?? 0) > 0) out.push("pass");
		  for (const f of CHECK_FILTERS) {
		    if (f.key === "all") continue;
		    if (f.keys.some(function (k) { return (counts[k] ?? 0) > 0; })) out.push(f.key);
		  }
		  return out;
		}

		/** 筛选项是否放行这一行（`all` 放行一切）。 */
		function filterMatches(filter, families) {
		  if (filter === "all") return true;
		  return families.indexOf(filter) >= 0;
		}

		/**
		 * 折叠行里计数胶囊的**排列顺序**（只有呈现顺序，不改任何数值）。
		 * 与设计稿 04 的列顺序一致：结论两档在前，然后过程各档。
		 * **未登记的状态名排在最后、按字母序** —— 一个都不吞。
		 */
		const STATUS_ORDER = [
		  "PASS", "FAIL", "OBSERVED", "DATA_MISSING",
		  "SKIPPED_ROLE", "SKIPPED_IDLE_CROSS", "SKIPPED_UNUSED",
		  "PENDING_CONVERGENCE", "DISABLED",
		];

		/** 这一行要印哪些状态（只印**后端真的报了**的；0 条的不占位置）。 */
		function orderedStatuses(counts) {
		  const known = STATUS_ORDER.filter(function (k) { return (counts[k] ?? 0) > 0; });
		  const extra = Object.keys(counts)
		    .filter(function (k) { return STATUS_ORDER.indexOf(k) < 0; })
		    .sort();
		  return known.concat(extra);
		}

		/**
		 * 检查项按**编号**排序（设计稿："按编号"）。编号是字符串（"1"…"12"）——
		 * 纯字典序会把 "10" 排到 "2" 前面，故数字串按数值比，其余按字典序。
		 * ⚠️ 这只是**呈现顺序**：不动任何一项的内容与计数。
		 */
		function compareCheckId(a, b) {
		  const na = Number(a);
		  const nb = Number(b);
		  const aNum = String(a).trim() !== "" && !Number.isNaN(na);
		  const bNum = String(b).trim() !== "" && !Number.isNaN(nb);
		  if (aNum && bNum) return na - nb;
		  if (aNum) return -1;
		  if (bNum) return 1;
		  return String(a).localeCompare(String(b));
		}

		/**
		 * 面板的**状态词汇表**（原始状态名 → 本页短标签）：给「技术细节」那一行用。
		 *
		 * ⚠️ 这张表由 `STATUS_STYLE` **现算**：后端新增状态、面板补登记之后它自动跟上，
		 *    不需要再手抄一遍（手抄的那份会漂移 —— 这正是要防的）。
		 */
		function statusVocabulary() {
		  return Object.keys(STATUS_STYLE).map(function (k) { return k + "=" + statusStyle(k).short; }).join(" · ");
		}


		/**
		 * ISO 时间 → **给人看的本地时间**（到秒）；**返回字符串**。
		 *
		 * ⚠️ 这里曾经返回 `{ text, raw }` 结构体（为了把原始值留给 `title`）——那正是 t71 那个
		 *    `[object Object]` 的**根因**：结构体一旦被拼进字符串，JS **不报错**、只是静静写成
		 *    `[object Object]`，而用户看到的就是那句鬼话。现在**结构上不可能**：
		 *    这个函数只返回字符串，原始值要另问 [formatLocalRaw]。
		 * ⚠️ 后端给的是 UTC；这里按**浏览器本地时区**渲染 —— "常规格式"就是这个意思。
		 */
		function formatLocal(iso) {
		  const raw = String(iso ?? "");
		  const date = new Date(raw);
		  if (Number.isNaN(date.getTime())) return raw;
		  const pad = (n) => String(n).padStart(2, "0");
		  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ` +
		    `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
		}

		/** 时间的**原始值**（排障要那一串精确到纳秒的 UTC）——给 `title` 用，**不进正文**。 */
		function formatLocalRaw(iso) {
		  return String(iso ?? "");
		}

		/** 一个带标签的时间项：标签 + 本地时间（`title` = 原始值）。 */
		function TimeItem(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  return jsxs("span", {
		    "data-oecm-spike": props.slot,
		    style: { display: "inline-flex", alignItems: "baseline", gap: "6px" },
		    children: [
		      jsx("span", { key: "l", style: { color: T.ink3 }, children: props.label }),
		      jsx("span", { key: "v", title: formatLocalRaw(props.iso), style: { color: T.ink2 }, children: formatLocal(props.iso) }),
		      props.hint ? jsx("span", { key: "h", style: { color: T.ink3 }, children: "（" + props.hint + "）" }) : null,
		    ],
		  });
		}

		/** 相对时间（"3 分钟前"）：分档函数用 DSH 原语，避免各处口径不一致。 */
		function relativeHint(iso) {
		  const ms = new Date(String(iso ?? "")).getTime();
		  if (Number.isNaN(ms)) return "";
		  let bucket;
		  try {
		    bucket = require(PRIMITIVES).relativeTime(ms, Date.now());
		  } catch (e) {
		    return "";
		  }
		  const words = { now: "刚刚", minutes: " 分钟前", hours: " 小时前", days: " 天前", months: " 个月前", years: " 年前" };
		  const unit = words[bucket.unit];
		  if (unit === undefined) return "";
		  return bucket.unit === "now" ? unit : String(bucket.n) + unit;
		}

		/**
		 * 强调记号（刻意**拼出来**而不是写字面量）：
		 * `scripts/bundle.mjs` 会扫描字符串字面量、禁止渲染文本里出现 markdown 记号，
		 * 而这个函数是唯一"合法使用记号"的地方（它把记号**吃掉**，不显示给用户）。
		 */
		const EMPHASIS_MARK = "*" + "*";

		/**
		 * 把**后端给的文本**里的 `强调` 记号渲染成真正的 `<strong>` 元素。
		 *
		 * ⚠️ 为什么不能只改我自己的字符串：用户报的那一处是我写死的，但**报告里的 detail
		 *    是引擎生成的、也带 `**`**（实测同一次报告里有几十处）——
		 *    不处理它们，用户看到的还是"记号原样输出"。
		 * ⚠️ 为什么不用 `MarkdownText` 原语：它面向"助手回复"的整篇文档（段落/代码块/KaTeX，
		 *    会带来块级间距）；而这里渲染的是**表格单元格里的一行事实**。
		 *    本函数只认一种记号（`**`），其余一律按字面量处理 ——
		 *    所以**不会**把后端的尖括号之类当成 HTML（全程用 React 元素拼，不碰 innerHTML）。
		 */
		function withEmphasis(value) {
		  const text = String(value ?? "");
		  if (text.indexOf(EMPHASIS_MARK) < 0) return text;
		  const jsx = require("react/jsx-runtime").jsx;
		  const parts = text.split(EMPHASIS_MARK);
		  return parts.map((seg, i) => (i % 2 === 1 ? jsx("strong", { key: String(i) }, seg) : seg));
		}

		/** 侧栏入口图标（自绘 SVG，不依赖任何图标包）。 */
		function OecmIcon(props) {
		  const jsx = require("react/jsx-runtime").jsx;
		  const size = props && typeof props.size === "number" ? props.size : 18;
		  return jsx("svg", {
		    "data-oecm-spike": "icon",
		    width: size,
		    height: size,
		    viewBox: "0 0 24 24",
		    fill: "none",
		    stroke: "currentColor",
		    strokeWidth: 2,
		    "stroke-linecap": "round",
		    children: [
		      jsx("path", { key: "a", d: "M4 20V8l8-5 8 5v12" }),
		      jsx("path", { key: "b", d: "M9 20v-6h6v6" }),
		    ],
		  });
		}

		/**
		 * 一条结论（展开态的一行）：**状态 / 对象 / 期望 / 实际 / 说明**（设计稿 04 的 `ent`）。
		 *
		 * ⚠️ 只呈现后端给的字段，不判断"这算不算问题"。
		 * ★ 状态**三样同时区分**（设计稿 04 的要求，不能只靠颜色）：
		 *   ① 形状：胶囊前那颗 11px 的图形（勾 / 叉 / 信息圈 / 减号圈…，见 `STATUS_GLYPH`）；
		 *   ② 颜色：胶囊与左侧那道 2px 竖条（色从 `STATUS_STYLE.tone` 来，**不新造配色**）；
		 *   ③ 措辞：胶囊里印**后端状态名原样**，旁边一句 `STATUS_STYLE.short`
		 *      （长解释只在 `title` —— 那是改版后定下的分工，语义一个字没丢）。
		 * ⚠️ 左边那道竖条是**图形**，故用纯 status 色（`T.ok` / `T.danger`…）；
		 *    文字色一律走 ink 对（纯 status 色当文字会掉到 AA 以下，见文件头 ②）。
		 * ⚠️ `expected=` / `actual=` 那种 JSON 字段名式的写法不进正文：正文用「期望 / 实际」，
		 *    值仍是后端原值（一个都没删）。两个都能为空 —— 空的就不画那一格，不补"未知"。
		 */
		function ResultRow(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const r = props.result;
		  const style = statusStyle(r.status);
		  const hasExpected = r.expected !== null && r.expected !== undefined;
		  const hasActual = r.actual !== null && r.actual !== undefined;
		  const kv = function (key, label, value) {
		    return jsxs("span", { key: key, style: { minWidth: 0 }, children: [
		      jsx("b", { key: "k", style: { color: T.ink3, fontWeight: 520, marginRight: "4px" }, children: label }),
		      jsx("span", { key: "v", style: { fontFamily: T.mono, overflowWrap: "anywhere" }, children: withEmphasis(value) }),
		    ] });
		  };
		  return jsxs("div", {
		    "data-oecm-spike": "result",
		    "data-status": r.status,
		    style: {
		      display: "grid",
		      gridTemplateColumns: "minmax(126px, 158px) minmax(104px, 168px) minmax(0, 1fr)",
		      gap: "4px 16px",
		      alignItems: "start",
		      padding: "10px 8px 10px 12px",
		      // 第一条不画上边线：它的上面就是展开区的分隔线（画两条会在 8px 内出现两道线）
		      borderTop: props.first ? "0" : "1px solid " + T.line,
		      borderLeft: "2px solid " + toneGraphic(style.tone),
		    },
		    children: [
		      jsxs("span", {
		        key: "s",
		        style: { display: "flex", flexDirection: "column", alignItems: "flex-start", gap: "4px", minWidth: 0 },
		        children: [
		          // ⚠️ 用我们自己的 `Pill`（不是 DSH 原语 `Tag`）：`Tag` 的 neutral 档**无描边**，
		          //    在画布上看不见框（用户实测报的就是这个）。`Pill` 有 ink 派生的描边，两套主题都有形。
		          jsx(Pill, { key: "t", tone: style.tone, glyph: statusGlyphKind(r.status), children: r.status }),
		          jsx("span", {
		            key: "d",
		            style: { fontSize: "10.5px", color: T.ink3, lineHeight: 1.35, overflowWrap: "anywhere" },
		            children: style.short,
		          }),
		        ],
		      }),
		      jsx("code", {
		        key: "sub",
		        "data-oecm-spike": "subject",
		        style: { fontFamily: T.mono, fontSize: "12.5px", color: T.ink, overflowWrap: "anywhere", lineHeight: 1.45 },
		        children: r.subject,
		      }),
		      jsxs("span", {
		        key: "fx",
		        style: { display: "flex", gap: "16px", flexWrap: "wrap", fontSize: "12.5px", minWidth: 0, color: T.ink, lineHeight: 1.6 },
		        children: [
		          hasExpected ? kv("e", "期望", r.expected) : null,
		          hasActual ? kv("a", "实际", r.actual) : null,
		        ],
		      }),
		      r.detail !== null && r.detail !== undefined
		        ? jsx("p", {
		          key: "why",
		          "data-oecm-spike": "detail",
		          style: { gridColumn: "2 / -1", margin: 0, fontSize: "12.5px", color: T.ink2, overflowWrap: "anywhere", lineHeight: 1.6 },
		          children: withEmphasis(r.detail),
		        })
		        : null,
		    ],
		  });
		}

		/**
		 * 清单里的**一行**（原生 `<details>`）：折叠态一行、展开态是它自己的 body。
		 *
		 * 检查项与「未跑项」共用这一层 —— 两行的几何完全一致（编号列、名称列、右侧计数列
		 * 竖着对得齐），这正是"12 项不是一堵墙"的前提。
		 *
		 * ⚠️ `open` 是**受控**的：面板按 checkId 记展开集合（刷新后保留、换设备才重置）。
		 *    `onToggle` 只在"用户真的改了"时回报（见 `CheckItem` 上方的说明）。
		 * ⚠️ `hidden` 只用于筛选项：**不删除**任何一行（筛掉的行仍在 DOM 里，`data-families`
		 *    也还在）—— 计数与状态从来不由筛选项改写。
		 */
		function ReportRow(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  // 悬停底色：原生 `<summary>` 的 :hover 没有内联写法（与设备页那个 details 同法）。
		  const [hover, setHover] = React.useState(false);
		  return jsxs("details", {
		    "data-oecm-spike": "check",
		    "data-check-id": props.checkId,
		    "data-kind": props.kind,
		    // 筛选项只认这个属性：族来自后端 status 的计数（不重算、不改名）
		    "data-families": props.families,
		    "data-expanded": props.expanded ? "true" : "false",
		    open: props.expanded,
		    hidden: props.hidden === true,
		    onToggle: function (e) {
		      // ⚠️ 只在**与受控值不一致**时回报：`open` 是受控的，回报后 setState 会让 React
		      //    再写一次属性 ⇒ toggle 事件还会来一次，不判等就无限来回。
		      const now = e.currentTarget.open === true;
		      if (now !== props.expanded) props.onOpenChange(props.checkId, now);
		    },
		    style: { borderBottom: "1px solid " + T.line },
		    children: [
		      jsxs("summary", {
		        key: "s",
		        // 新钩子（只有本版有）：量测/测试用它，避免按文本命中的是旧实现
		        "data-oecm-spike": "report-item",
		        "aria-expanded": props.expanded ? "true" : "false",
		        onMouseEnter: function () { setHover(true); },
		        onMouseLeave: function () { setHover(false); },
		        style: {
		          // `display:flex` 与 `listStyle:none` 一起用才把浏览器默认那个三角去掉
		          // （`::-webkit-details-marker` 是伪元素，内联样式够不着）
		          display: "flex", alignItems: "center", gap: "10px",
		          padding: "9px 14px", minHeight: "44px", boxSizing: "border-box",
		          listStyle: "none", cursor: "pointer",
		          background: hover ? T.surface2 : "transparent",
		          transition: "background .1s",
		        },
		        children: [
		          props.icon,
		          jsx("span", {
		            key: "no",
		            style: { fontFamily: T.mono, fontVariantNumeric: "tabular-nums", fontSize: "12.5px", color: T.ink3, minWidth: "20px", textAlign: "right", flex: "none" },
		            children: props.checkId,
		          }),
		          jsx("span", {
		            key: "nm",
		            style: { flex: "1 1 auto", minWidth: 0, fontWeight: 600, fontSize: "13.5px", letterSpacing: "-.005em", color: T.ink, overflowWrap: "anywhere" },
		            children: props.name,
		          }),
		          // ★ 判据来源（本轮实测 / 快照原值）：紧挨名称，先看到"这条是不是刚测的"
		          props.sourceMark ?? null,
		          jsx("span", {
		            key: "cnt",
		            "data-oecm-spike": "check-counts",
		            style: { display: "flex", alignItems: "center", justifyContent: "flex-end", gap: "6px", flexWrap: "wrap", flex: "0 0 auto", maxWidth: "60%" },
		            children: props.countPills,
		          }),
		          jsx("span", {
		            key: "cv",
		            "aria-hidden": "true",
		            style: { flex: "none", color: T.ink3, fontSize: "10px", transform: props.expanded ? "rotate(90deg)" : "none", transition: "transform .15s" },
		            children: "▶",
		          }),
		        ],
		      }),
		      // ⚠️ 折叠时**不渲染**结论行（原生 `<details>` 本身也会把内容留在 DOM 里，
		      //    若不判 open，1727 条结论在折叠态也会全部进 DOM —— README §15.7 的性能语义
		      //    "省下的不只是高度" 就丢了）。
		      props.expanded
		        ? jsx("div", {
		          key: "b",
		          "data-oecm-spike": "check-body",
		          style: { padding: "4px 14px 14px 14px", background: T.surface2, borderTop: "1px solid " + T.line },
		          children: props.children,
		        })
		        : null,
		    ],
		  });
		}

		/**
		 * 一个检查项的**可折叠行**（设计稿 04：一行一项）：默认折叠，折叠态一行说清
		 * 「编号 + 名称 + 各状态计数」，展开后才渲染逐条结论。
		 *
		 * ⚠️ 折叠原语是**原生 `<details>` / `<summary>`**（本文件「技术细节」那一块早就用它，
		 *    设计稿 04 也是这个写法）：键盘可聚焦、Enter/Space 切换、读屏有展开态 ——
		 *    不需要再自绘一个 button 视觉，也不会出现"点得动但键盘按不动"的两套行为。
		 *    ⚠️ 展开状态**仍由面板受控**（按 checkId 记在 `expanded` 里）——
		 *      「全部展开/折叠」按钮与「刷新后保留」那两条语义才成立。
		 *    ⚠️ 不传 `aria-controls`：`summary` 与它自己的 `details` 的控制关系是结构自带的；
		 *      全局那个按钮仍有 `aria-controls`（`Button` 会把 `...rest` 透传下去）。
		 *
		 * ⚠️ 纪律不变：折叠只是**呈现方式**。状态名、计数、结论一个字都没动；
		 *    折叠行里的每个数字仍是后端 JSON 的字段或它的一次计数。
		 *
		 * @param props.entry 后端给的 `{checkId, name, results[]}`
		 * @param props.open 是否展开（**受控**：状态由面板持有，才能在"刷新"后保留）
		 * @param props.onOpenChange `(checkId, open)` 回调（面板侧按 checkId 记）
		 */
		function CheckItem(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const primitives = require(PRIMITIVES);
		  const entry = props.entry;
		  const results = entry.results ?? [];

		  const counts = {};
		  for (const r of results) counts[r.status] = (counts[r.status] ?? 0) + 1;

		  /**
		   * 标题行的状态标记：**按后端报的计数走一条优先级阶梯**（判据是"后端到底报了什么"）。
		   *
		   * 这条规则被写错过两次，两次都是"**推宽了**"，记在这里免得再来第三次：
		   *   · t41：写成"没有 FAIL 就一律中性灰" ⇒ `PASS=276` 的项与 `OBSERVED=284` 的项
		   *     **长得一模一样** —— 那不是"不替后端下结论"，而是**把后端报出来的 PASS 抹掉了**。
		   *   · t42：改成"有 PASS 给绿、其余灰" ⇒ 又把 `DATA_MISSING`（**没检查完整**）
		   *     与 `SKIPPED`（**按设计不适用**）**混成同一个视觉信号**，
		   *     "一眼扫出哪项要看"的作用被抹掉（用户实测反馈）。
		   * ⇒ 判据始终是"**后端报了什么**"，且**不同的事实要给不同的信号**。于是有阶梯：
		   *
		   *   1. `FAIL > 0`         ⇒ `error`（红）—— **最高优先级**（既 PASS 又 FAIL 的项是红的）
		   *   2. `DATA_MISSING > 0` ⇒ `warning`（橙）—— ★ **在 PASS 之上**：
		   *      "9 条通过 + 1 条没读到"与"10 条都通过"是**不同的事实**，前者**不可当全绿**
		   *      （`DATA_MISSING` 的后端语义就是"取数缺叶（本次没读到，**不等于没有问题**）"）
		   *   3. `PASS > 0`         ⇒ `done`（绿）—— 确实报了通过结论（且无 FAIL、无缺叶）
		   *   4. `OBSERVED > 0`     ⇒ 信息色（蓝）—— 只有观测值、**没有结论**
		   *      （`OBSERVED` 的后端语义："观测值 · **不是结论**（既不代表通过，也不代表故障）"）
		   *   5. 其余 ⇒ `idle`（灰）—— **这一档里有 5 个语义不同的成员**（t60 逐个点名，别再写死一句话）：
		   *      `SKIPPED_ROLE`（按角色跳过；后端原话含"不适用"）、`SKIPPED_IDLE_CROSS`（交叉活跃时跳过判据）、
		   *      `SKIPPED_UNUSED`（范围跳过：**不是**"不适用"）、`DISABLED`（该检查项**被配置关闭**：
		   *      **既不是"不适用"也不是"跳过"**，F4 实测）、`PENDING_CONVERGENCE`（收敛过渡期：非异常）。
		   *      ⇒ 文案按**实际出现的状态**组句（见 `dotLabel`）；后端报了、本面板没登记的名字**原样显示**。
		   *
		   * ⚠️ **绝不在没有 PASS 时给绿**（纪律③：UI 不替后端判定）——
		   *    守门用例是 real-field 的**检查项 11**（`OBSERVED=284`、无 PASS）：它**不许变绿**。
		   *    ⚠️ 但"不给绿"≠"一律灰"：给 `DATA_MISSING`/`OBSERVED` 各自**可区分**的颜色，
		   *    恰恰是**如实呈现**后端已经写下的语义；给它们同一个灰才是失真。
		   *
		   * ⚠️⚠️ 原语 `StateDot` 的词表是 `done | warning | ongoing | error | idle`，**没有 info/蓝**：
		   *    · `success` 是 **`Tag` 的 tone 词表**，不是 StateDot 的 —— 写它 CSS 里没有对应规则，
		   *      点会**静默退回继承色（灰）**，而 `data-state` 属性看上去还是对的（t42 踩过，必须**量颜色**）。
		   *    · `ongoing` 实测**不是**可区分的蓝：它渲染成一个**旋转的转圈 SVG**，颜色是
		   *      `--dsw-alias-label-tertiary`（灰）—— 而且语义是"进行中"，用来表示"观测值"是错的。
		   *    ⇒ 情形 4 改用**原语的 info 图标** `IconInfoOutlineRegular`，颜色用**主题语义 token**
		   *      `--dsw-alias-state-business-primary` —— ⚠️ 这正是原语 `Tag[data-tone='info']`
		   *      自己用的那个 token（见 `Tag.module.css`），所以"点"与结论行上 `OBSERVED` 标签**同源**；
		   *      **没有硬写任何 hex**。（已回报：`StateDot` 缺 info 这一档。）
		   */
		  const failCount = counts.FAIL ?? 0;
		  const missingCount = counts.DATA_MISSING ?? 0;
		  const passCount = counts.PASS ?? 0;
		  const observedCount = counts.OBSERVED ?? 0;
		  // ⚠️ "跳过"族有三个取值（按角色 / 交叉活跃 / **按范围**）：合计要全算，
		  //    否则只含 `SKIPPED_UNUSED` 的项会被说成"跳过 0 条"（同时也把两族混为一谈）。
		  const skippedRoleCount = (counts.SKIPPED_ROLE ?? 0) + (counts.SKIPPED_IDLE_CROSS ?? 0);
		  // ★ t61（Lead 裁决）：那一句"全部不适用（跳过 N 条）"把 `SKIPPED_IDLE_CROSS` 也包了进去，
		  //   而后端 KDoc 对它只说"**跳过『无光』判据**"、**没说是"不适用"** ⇒ 与 t54/t58/t60 同族的**失真**。
		  //   ⇒ **按族拆开**（裁决原话：「"会改写 t54 的验收证据"不是保留失真的理由」）。
		  //   ⚠️ 只拆这一句：`skippedRoleCount` 与**其余几句**（含 `SKIPPED_UNUSED` 的两句、`OBSERVED+UNUSED` 那句）
		  //      逐字不动 —— 那几句的 t54 验收证据仍然逐字有效。
		  const roleOnlyCount = counts.SKIPPED_ROLE ?? 0;
		  const idleCrossCount = counts.SKIPPED_IDLE_CROSS ?? 0;
		  const skippedUnusedCount = counts.SKIPPED_UNUSED ?? 0;
		  const skippedCount = skippedRoleCount + skippedUnusedCount;
		  // ★★ 灰档（阶梯第 5 档"其余"）的成员**逐个点名**（t60 治的根因：文案不能"按档位写死"）：
		  //    · SKIPPED_ROLE        按角色跳过（后端原话就含"不适用"）⇒ 唯一能说"不适用"的成员
		  //    · SKIPPED_IDLE_CROSS  交叉活跃时跳过"无光"判据（t48/t54 的句子保留原样）
		  //    · SKIPPED_UNUSED      范围跳过（R15：**不是**"不适用"）
		  //    · DISABLED            该检查项**被配置关闭**（F4：说"全部不适用"是失真）
		  //    · PENDING_CONVERGENCE 交叉作业后的收敛过渡期（非异常）
		  //    ⇒ 句子按**实际出现的状态**组：灰档将来再加成员也会被点名；
		  //      连"后端报了、本面板没登记"的名字也**原样显示**（绝不吞掉、绝不替它下结论）。
		  const disabledCount = counts.DISABLED ?? 0;
		  const pendingConvergenceCount = counts.PENDING_CONVERGENCE ?? 0;
		  const grayNamed = ["SKIPPED_ROLE", "SKIPPED_IDLE_CROSS", "SKIPPED_UNUSED", "DISABLED", "PENDING_CONVERGENCE"];
		  const grayUnnamed = Object.keys(counts)
		    .filter((k) => grayNamed.indexOf(k) < 0 && ["FAIL", "DATA_MISSING", "PASS", "OBSERVED"].indexOf(k) < 0)
		    .sort();
		  // 灰档里"跳过族"之外成员的句子片段（t48/t54 验过的那两句保持原样，这里只**追加**）
		  const grayExtraParts = [];
		  if (disabledCount > 0) {
		    grayExtraParts.push("配置关闭 " + String(disabledCount) + " 条（DISABLED —— 不是「不适用」，也不是「跳过」）");
		  }
		  if (pendingConvergenceCount > 0) {
		    grayExtraParts.push("收敛过渡期 " + String(pendingConvergenceCount) + " 条（PENDING_CONVERGENCE —— 非异常）");
		  }
		  grayUnnamed.forEach((k) => {
		    grayExtraParts.push(k + " " + String(counts[k]) + " 条（后端报出的状态名，未登记）");
		  });
		  const grayExtra = grayExtraParts.length > 0 ? " · " + grayExtraParts.join(" · ") : "";
		  // ★ 灰档里"只有跳过族"时的句子：**按族**说，不把两族概括成一句"全部不适用"
		  const graySkipParts = [];
		  if (roleOnlyCount > 0) {
		    graySkipParts.push("按角色跳过 " + String(roleOnlyCount) + " 条（后端：该角色的对象不适用本判据）");
		  }
		  if (idleCrossCount > 0) {
		    graySkipParts.push("交叉活跃跳过 " + String(idleCrossCount) + " 条（后端：跳过『无光』判据 —— 不是「不适用」）");
		  }
		  const graySkipSentence = graySkipParts.join(" · ") + " —— 没有结论可看";

		  // 阶梯（顺序就是优先级，别随手调）：FAIL > DATA_MISSING > PASS > OBSERVED > 其余
		  const marker =
		    failCount > 0
		      ? { kind: "state", state: "error" }
		      : missingCount > 0
		        ? { kind: "state", state: "warning" }
		        : passCount > 0
		          ? { kind: "state", state: "done" }
		          : observedCount > 0
		            ? { kind: "info" }
		            : { kind: "state", state: "idle" };
		  // 给 DOM 断言用的名字（info 不是 StateDot 的 state，所以单独一个取值）
		  const dotState = marker.kind === "info" ? "info" : marker.state;

		  /**
		   * ⚠️ 色彩不该是**唯一**的信息载体（色盲可达性）：给标记一句文字说明，
		   *    同时放 `role="img"` + `aria-label`（读屏）与 `title`（悬停）。
		   *    说明文字**只说后端报了什么**，不追加前端判断。
		   *    ⚠️ 五种情形**必须各说各的** —— 上一版把"有叶子没读到/只有观测/全是不适用"
		   *    三种**不同的事实**共用一句话，那本身就是失真。
		   *    ⚠️ `StateDot` 的 props 是白名单、**不透传** `title`/`aria-label`，所以包一层。
		   */
		  const dotLabel =
		    dotState === "error"
		      ? "存在 FAIL 结论（" + String(failCount) + " 条）"
		      : dotState === "warning"
		        ? "有 " + String(missingCount) + " 个叶子没读到 —— 这一项没被完整检查"
		        : dotState === "done"
		          ? "有 PASS 结论（" + String(passCount) + " 条）"
		          : dotState === "info"
		            ? "只有观测值、没有结论（OBSERVED=" + String(observedCount) +
		              " · 跳过 " + String(skippedCount) + " 条" +
		              // 有范围跳过时**点明数量**：否则运维会把"跳过"一律读成"不适用"
		              (skippedUnusedCount > 0 ? "，其中范围跳过 " + String(skippedUnusedCount) + " 条" : "") +
		              grayExtra + "）"
		            // ⚠️ 只有"按角色跳过"时才能说"不适用"；一旦含范围跳过，那句话就**失真**
		            //    （纪律②：未使用不天然意味着不适用）。
		            //    ⚠️ 纯 `SKIPPED_ROLE` 的那句**一字不改** —— t48 的验收证据就是它。
		            // ★ t60：灰档里还可能有 `DISABLED` / `PENDING_CONVERGENCE` / 未登记的名字 ——
		            //   它们的语义**都不是"不适用"**，所以**逐个点名**（`grayExtra`），不并入那一句。
		            //   ⚠️ 上面那两句（t48/t54 验过的）**只在灰档只有跳过族时逐字生效**，本笔只追加。
		            : skippedUnusedCount > 0
		              ? skippedRoleCount > 0
		                ? "只有跳过、没有结论（按角色跳过 " + String(skippedRoleCount) +
		                  " 条 · 范围跳过 " + String(skippedUnusedCount) + " 条" + grayExtra + "）"
		                : "本项的范围不覆盖这些对象：范围跳过 " + String(skippedUnusedCount) + " 条" + grayExtra +
		                  " —— 没有结论可看"
		              : grayExtraParts.length > 0
		                ? "没有结论可看：" + grayExtraParts.join(" · ") +
		                  (skippedRoleCount > 0 ? " · 按角色跳过 " + String(skippedRoleCount) + " 条" : "") +
		                  " —— 跳过与配置关闭都不是「通过」"
		                // ★ t61：这里原来是"全部不适用（跳过 N 条）—— 没有结论可看"（把 role 与 idle-cross 概括成一句）
		                : graySkipSentence;

		  /**
		   * info 档的标记：**自绘一个与 `StateDot` 几何完全一致的小圆点**。
		   *
		   * ⚠️ 为什么不用图标（`IconInfoOutlineRegular`）：这一列是**竖着扫**的，
		   *    混进一个 14px 图标"那一列就不成列了"——而本功能的用途正是"一眼扫出哪项要看"
		   *    （Lead 裁决：**形状统一**，不要为了"用原语"破坏可扫性）。
		   *    原语确实没有 info 档，所以这一档的"原语"就是**那个 theme token**（语义色源不变）。
		   * ⚠️ 几何照抄 `StateDot`：外层 10px 的定位槽（`position:relative;display:inline-block;flex:none`）
		   *    + 内层 `inset:20%` 的圆（= 视觉上 6px 的实心圆，`border-radius:50%`），
		   *    用 `currentColor` 取色 —— 所以颜色仍来自外层那个 `--dsw-alias-state-business-primary`，
		   *    **没有硬写任何 hex**。
		   */
		  const infoDot = jsx("span", {
		    key: "d",
		    "aria-hidden": "true",
		    style: { position: "relative", display: "inline-block", width: "10px", height: "10px", flex: "none" },
		    children: jsx("span", {
		      style: { position: "absolute", inset: "20%", borderRadius: "50%", background: "currentColor" },
		    }),
		  });

		  // ⚠️ 子节点必须写在 `props.children` 里：`jsx(type, props, key)` 的**第三个参数是 key**，
		  //    不是 children。t42 第一版就是把它当 children 传了 ⇒ 外层 span 渲染出来了、
		  //    属性与 aria 都在，**但点本身根本没画出来**（而且 DOM 断言只看属性时会"通过"）。
		  const markerChild =
		    marker.kind === "info"
		      ? infoDot
		      : jsx(primitives.StateDot, { key: "d", state: marker.state, "aria-hidden": "true" });

		  const icon = jsxs("span", {
		    key: "dot",
		    "data-oecm-spike": "check-dot",
		    "data-dot-state": dotState,
		    role: "img",
		    "aria-label": dotLabel,
		    title: dotLabel,
		    style:
		      marker.kind === "info"
		        // 主题的**语义 token**（与原语 Tag 的 info tone 同一个），不是自造 hex
		        ? { display: "inline-flex", alignItems: "center", color: T.infoInk }
		        : { display: "inline-flex", alignItems: "center" },
		    children: markerChild,
		  });

		  // ── 折叠态的一行：编号 + 名称 + 各状态的**计数胶囊** ────────────────────────
		  //    ⚠️ 胶囊上印**后端状态名原样**（`PASS` / `SKIPPED_ROLE`），不造中文别名；
		  //       2026-11：`suffix`（长解释）已整体删除，状态含义由 short + tone + glyph 承担。
		  //    ⚠️ 每个数字都是后端 `status` 的一次计数（0 条的状态不占位置）。
		  const countPills = orderedStatuses(counts).map(function (k) {
		    const st = statusStyle(k);
		    return jsx(Pill, {
		      key: k,
		      slot: "report-count-" + k,
		      tone: st.tone,
		      title: String(counts[k]) + " 条 · " + st.short,
		      children: k + " " + String(counts[k]),
		    });
		  });

		  const name = entry.name ?? "";
		  const nameText = name === "" ? "检查项 " + entry.checkId : name;
		  // ★ 判据来源（后端 `source`）：本轮实测 / 快照原值 —— 不标出来会被读成"刚测的"。
		  const sourceMark = resultSourceMark(entry.results);

		  return jsx(ReportRow, {
		    checkId: entry.checkId,
		    kind: "results",
		    families: checkFamilies(counts).join(" "),
		    expanded: props.open,
		    hidden: props.hidden,
		    onOpenChange: props.onOpenChange,
		    icon: icon,
		    name: nameText,
		    sourceMark: sourceMark === null
		      ? null
		      : jsx(Pill, {
		        key: "src",
		        slot: "check-source-" + sourceMark.kind,
		        tone: sourceMark.tone,
		        title: sourceMark.title,
		        children: sourceMark.text,
		      }),
		    countPills: countPills,
		    // ⚠️ 折叠时连元素都不建（`ReportRow` 那边也不会挂 body）—— 与旧实现"折叠时不渲染
		    //    结论行"同一条性能语义（README §15.7）。
		    children: props.open ? results.map((r, i) => jsx(ResultRow, { key: String(i), result: r, first: i === 0 })) : null,
		  });
		}

		/** `memo` 包一层：折叠项多、每条结论重，避免每次重渲染都重建整棵子树。 */
		const CheckItemMemo = require("react").memo(CheckItem);

		/** @oecm-result-source:begin */
		/**
		 * 判据来源（后端 `CheckResult.source`，闭集 `post_trigger` / `snapshot`；`null` = 该项不区分）。
		 *
		 * 【为什么必须有这行标记】巡检里含**写操作**（先读 components，再触发哨兵写）。
		 *   同一个口在报告里可能出现两种值：
		 *     · `post_trigger` —— 本轮触发哨兵后**轮询到的终态**（刚测的）；
		 *     · `snapshot`     —— 取数那一步读到的**快照原值**（本轮哨兵没跑成时，这就是**设备遗留值**）。
		 *   不标出来，用户会把"设备昨天留下的 PASS"当成"刚测的 PASS" —— 这是本页最容易误读的地方。
		 *
		 * ⚠️ 档位：`post_trigger` = neutral（**不是绿**：只有 PASS/FAIL 才是结论色）；
		 *    `snapshot` = warning（它是**警示**：这行不是本轮实测，别当结论看）。
		 * ⚠️ 认不出的来源值：**不显示标记**（不编中文），原值仍在「技术细节」折叠里；
		 *    一行里的结果来源**不一致**时也不挑一个冒充整行 —— 标成「来源不一致」。
		 */
		const RESULT_SOURCE_MARK = {
		  post_trigger: { text: "本轮检测结果", tone: "neutral", title: "这条结论来自本轮触发哨兵后的实测值" },
		  // tooltip 与胶囊正文重复（"快照原值（本轮未跑哨兵）"已说明来源），删 tooltip。
		  snapshot: { text: "快照原值（本轮未跑哨兵）", tone: "warning" },
		  mixed: { text: "来源不一致", tone: "warning", title: "同一行的结果来自不同来源（本轮实测 / 快照原值），逐条来源见下方技术细节" },
		};

		/**
		 * 一组结果 → 来源种类：`null`（都没有）/ `post_trigger` / `snapshot` / 其它原值 / `mixed`。
		 * ⚠️ 只做**分类**，不改写后端给的值。
		 */
		function resultSourceKind(results) {
		  const list = Array.isArray(results) ? results : [];
		  const seen = Object.create(null);
		  let any = false;
		  list.forEach(function (r) {
		    const v = textOf((r ?? {}).source);
		    if (v !== "") { seen[v] = true; any = true; }
		  });
		  if (!any) return null;
		  const kinds = Object.keys(seen);
		  return kinds.length === 1 ? kinds[0] : "mixed";
		}

		/** 一组结果 → 行内标记（`null` = 不显示；认不出的来源也返回 null）。 */
		function resultSourceMark(results) {
		  const kind = resultSourceKind(results);
		  if (kind === null) return null;
		  const mark = RESULT_SOURCE_MARK[kind];
		  return mark === undefined ? null : { kind: kind, text: mark.text, tone: mark.tone, title: mark.title };
		}
		/** @oecm-result-source:end */

		/**
		 * 一个**未跑**的检查项（设计稿 04：未跑项也是清单里的一行，不另起一块）。
		 *
		 * 折叠态只写「未跑 · 原因短标签」；展开态给后端给的含义、该谁处理与明细。
		 * ⚠️ 未跑**不是**通过、也不是未通过：一律中性灰 + **虚线**圆点（`data-dot-state="none"`），
		 *    不允许着绿（纪律②；`.dot.none` 在设计稿里就是虚线圈）。
		 * ⚠️ 正文只印**中文短标签**；后端原始 `reason` 枚举进 `title` 与「技术细节」——
		 *    内部标识符不进正文，但也**没有被删掉**。
		 * ⚠️ `meaning` / `owner` **优先用后端给的那一份**（引擎把它们做成了数据，
		 *    是"唯一事实来源"）；本地表只在字段缺失时兜底（见 `notRunText`）。
		 */
		function NotRunRow(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const item = props.item;
		  const text = notRunText(item);
		  const reasonRaw = String(item.reason ?? "");
		  const checkId = item.checkId;
		  const name = item.name ?? "";
		  return jsx(ReportRow, {
		    checkId: checkId,
		    kind: "notrun",
		    families: "notrun",
		    expanded: props.open,
		    hidden: props.hidden,
		    onOpenChange: props.onOpenChange,
		    icon: jsx("span", {
		      "data-oecm-spike": "check-dot",
		      "data-dot-state": "none",
		      role: "img",
		      "aria-label": "本次未跑（没有结论）",
		      title: "本次未跑（没有结论）",
		      style: { display: "inline-flex", alignItems: "center", flex: "none" },
		      children: jsx("span", {
		        "aria-hidden": "true",
		        style: { width: "10px", height: "10px", borderRadius: "50%", border: "1px dashed " + T.ink3, display: "block", boxSizing: "border-box" },
		      }),
		    }),
		    name: name === "" ? "检查项 " + checkId : name,
		    countPills: jsx(Pill, {
		      slot: "report-notrun",
		      tone: "neutral",
		      title: "后端原值：reason=" + reasonRaw,
		      children: "未跑 · " + text.short,
		    }),
		    children: jsxs("div", {
		      "data-oecm-spike": "not-run-item",
		      "data-reason": reasonRaw,
		      style: { display: "grid", gap: "8px", paddingLeft: "12px", borderLeft: "2px solid " + T.line2 },
		      children: [
		        jsx("div", { key: "h", "data-oecm-spike": "report-notrun-reason", style: { fontWeight: 600, fontSize: "13px", color: T.ink2 }, children: "未跑 · " + text.short }),
		        jsx("p", { key: "m", "data-oecm-spike": "not-run-meaning", style: { margin: 0, fontSize: "12.5px", color: T.ink2, lineHeight: 1.6 }, children: withEmphasis(text.meaning) }),
		        jsx("p", { key: "o", "data-oecm-spike": "not-run-owner", style: { margin: 0, fontSize: "12.5px", color: T.ink3 }, children: "该谁处理：" + text.owner }),
		        item.detail !== null && item.detail !== undefined
		          ? jsx("p", { key: "d", style: { margin: 0, fontSize: "12px", color: T.ink3, lineHeight: 1.6 }, children: withEmphasis(item.detail) })
		          : null,
		      ],
		    }),
		  });
		}

		/**
		 * 未跑项的**汇总条**：只放"有多少项、它们没有结论、未跑不等于设备健康"这一句。
		 * ⚠️ 强调用真正的 `<strong>` 元素 —— 本面板没有 markdown 渲染器，
		 *    字符串里写 `**` 只会把记号原样显示给用户（t39 修的就是这个）。
		 * ⚠️ 逐项内容在清单里那几行的展开态（`NotRunRow`）：这一条不与它们重复第二遍。
		 */
		function NotRunSection(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const notRun = props.notRun ?? [];
		  if (notRun.length === 0) return null;
		  const n = String(notRun.length);
		  return jsxs("div", {
		    "data-oecm-spike": "not-run-section",
		    style: {
		      display: "flex", alignItems: "center", gap: "8px 14px", flexWrap: "wrap",
		      border: "1px dashed " + T.line2,
		      borderRadius: "8px",
		      background: T.surface,
		      padding: "9px 12px",
		      marginBottom: "12px",
		      fontSize: "12px",
		    },
		    children: [
		      jsxs("span", { key: "t", "data-oecm-spike": "not-run-headline", style: { fontWeight: 600, color: T.ink2 }, children: [
		        "未跑 " + n + " 项：这些项",
		        jsx("strong", { key: "s", children: "没有结论" }),
		      ] }),
		      // 2026-11 产品裁决：**「未跑≠健康」这类解释不保留** —— "未执行"的含义用户自己能判断；
		      // "展开看原因"更是控件自明的事。这条汇总条只保留事实（多少项、没有结论），
		      // 由上面的 strong("没有结论") 承担，故这里不再渲染任何说明。
		      null,
		    ],
		  });
		}

		/**
		 * 状态点的**图例**（设计稿 04 的图例就是这几档）：颜色之外还有**形状**（虚线＝未跑），
		 * 所以不是"只靠颜色"。
		 *
		 * ⚠️ 这里只解释**状态点**，不再把 9 个原始状态名铺一遍：那张"原名 → 短标签"的对照
		 *    移到了「技术细节（后端原始字段）」（见 `ReportTech`）—— 正文不承担词汇表，
		 *    但**一个字都没删**。
		 */
		function Legend() {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const items = [
		    { key: "fail", tone: T.danger, label: "有未通过结论" },
		    { key: "warn", tone: T.warn, label: "有缺失（该读到的没读到），且无未通过" },
		    { key: "ok", tone: T.ok, label: "有通过结论（无未通过、无缺失）" },
		    { key: "info", tone: T.info, label: "只有观测值 —— 没有结论，所以不是绿" },
		    { key: "idle", tone: T.neutral, label: "只有跳过或配置关闭 —— 没有结论" },
		    { key: "none", dashed: true, label: "本次未跑" },
		  ];
		  return jsx("div", {
		    "data-oecm-spike": "legend",
		    style: { display: "flex", flexWrap: "wrap", alignItems: "center", gap: "6px 16px", marginBottom: "14px", fontSize: "11.5px", color: T.ink3 },
		    children: items.map(function (it) {
		      return jsxs("span", {
		        key: it.key,
		        "data-oecm-spike": "report-legend-" + it.key,
		        style: { display: "inline-flex", alignItems: "center", gap: "6px", whiteSpace: "nowrap" },
		        children: [
		          jsx("span", {
		            key: "i",
		            "aria-hidden": "true",
		            style: {
		              width: "10px", height: "10px", borderRadius: "50%", flex: "none", boxSizing: "border-box",
		              background: it.dashed ? "transparent" : it.tone,
		              border: it.dashed ? "1px dashed " + T.ink3 : "none",
		            },
		          }),
		          jsx("span", { key: "t", children: it.label }),
		        ],
		      });
		    }),
		  });
		}

		/**
		 * 报告正文的「技术细节（后端原始字段）」折叠块。
		 *
		 * ⚠️ 正文里不出现内部标识符（原始枚举、JSON 字段名、wire 名）—— 它们全在这里，
		 *    一个都没删：排障时点一下就能与后端原值对上（与设备页同一条纪律）。
		 * ⚠️ 这里还放**原始状态名 → 本页短标签**的对照（旧版 `Legend` 的那份对照没丢）：
		 *    正文里的胶囊印的是后端原名，这张表让人对得上"这个名字在本页是什么意思"。
		 *    对照表由 `STATUS_STYLE` **现算** ⇒ 后端新增状态、面板补登记后自动跟上。
		 */
		function ReportTech(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const report = props.report ?? {};
		  const counts = props.counts ?? {};
		  const notRun = props.notRun ?? [];
		  const entries = props.entries ?? [];
		  const raw = function (v) { return String(v ?? ""); };
		  const rows = [
		    jsx(TechRow, {
		      key: "id",
		      slot: "report-tech-id",
		      label: "报告标识",
		      value: "device=" + raw(report.device) + " · startedAt=" + raw(report.startedAt) + " · receivedAt=" + raw(report.receivedAt),
		    }),
		    jsx(TechRow, {
		      key: "counts",
		      slot: "report-tech-counts",
		      label: "计数（原始）",
		      value: "checksWithResults=" + raw(counts.checksWithResults) + " · results=" + raw(counts.results) +
		        " · fail=" + raw(counts.fail) + " · notRun=" + raw(counts.notRun),
		    }),
		    jsx(TechRow, {
		      key: "rows",
		      slot: "report-tech-rows",
		      label: "逐项行",
		      value: String(entries.length + notRun.length) + " 行（有结果 " + String(entries.length) + " · 未跑 " + String(notRun.length) + "）",
		    }),
		    jsx(TechRow, { key: "voc", slot: "report-tech-status", label: "原始状态名", value: statusVocabulary() }),
		  ];
		  // ★ t20：判据来源的**原始字段**（`results[i].source`）—— 正文只给中文标记，原值在这里。
		  const sourced = entries.map(function (e) {
		    const kinds = Array.from(new Set((e.results ?? []).map(function (r) { return textOf((r ?? {}).source); }).filter(function (v) { return v !== ""; })));
		    return kinds.length === 0 ? null : textOf(e.checkId) + "=" + kinds.join("|");
		  }).filter(function (x) { return x !== null; });
		  if (sourced.length > 0) {
		    rows.push(jsx(TechRow, { key: "src", slot: "report-tech-source", label: "判据来源（原始）", value: sourced.join(" · ") }));
		  }
		  // ★ t16：哨兵阶段原始对象（后端 `sentry`；没有就不加这一行，不编）。
		  if (report.sentry !== null && report.sentry !== undefined) {
		    rows.push(jsx(TechRow, { key: "sentry", slot: "report-tech-sentry", label: "哨兵阶段（原始）", value: JSON.stringify(report.sentry) }));
		  }
		  notRun.forEach(function (n, i) {
		    rows.push(jsx(TechRow, {
		      key: "nr" + String(i),
		      slot: "report-tech-notrun-" + String(i),
		      label: "未跑项 " + String(n.checkId),
		      value: jsxs("span", { children: [
		        jsx("span", { key: "r", "data-oecm-spike": "not-run-reason", children: raw(n.reason) }),
		        jsx("span", { key: "t", children: " —— " + notRunText(n).short }),
		      ] }),
		    }));
		  });
		  return jsxs("details", {
		    "data-oecm-spike": "report-tech",
		    className: "oecm-tech",
		    style: { borderTop: "1px solid " + T.line },
		    children: [
		      jsxs("summary", {
		        key: "s",
		        style: { cursor: "pointer", userSelect: "none", display: "flex", alignItems: "center", gap: "7px", listStyle: "none", padding: "11px 14px", fontSize: "12px", color: T.ink3 },
		        children: [
		          jsx("span", { key: "c", "aria-hidden": "true", style: { display: "inline-block", fontSize: "10px" }, children: "▶" }),
		          jsx("span", { key: "t", children: "技术细节（后端原始字段）" }),
		        ],
		      }),
		      jsx("div", {
		        key: "b",
		        "data-oecm-spike": "report-tech-body",
		        style: { padding: "0 14px 14px", display: "grid", gap: "7px" },
		        children: rows,
		      }),
		    ],
		  });
		}

		/** 错误态：把宿主半边给的**结构化错误码**如实呈现（含"不是网络问题"的区分）。 */
		/**
		 * ★★ 哪些 code **其实不是错误**（用户看到的第一眼不该是红的）。
		 *
		 * ⚠️ `NO_REPORT`：OECM 起过一次、但还没跑过巡检 —— 这是**全新安装的正常状态**。
		 *    改版前它被画成红框 + 错误码，还教人去敲 CLI（`check run` / `serve --check`）。
		 *    两个后果：① 运维被训练成"忽略红色"，真出故障时颜色已经用掉了；
		 *              ② 界面把自己的活推给用户 —— 这台设备的「重新巡检」就在右上角。
		 *    ⚠️ 后端/host 半边的契约**一个字没动**（`NO_REPORT` 这个 code 照旧，
		 *       上游那句 `check run` 的 detail 照旧原样显示在下面）—— 改的只是**呈现**。
		 */
		const NON_ERROR_CODES = ["NO_REPORT"];

		/**
		 * **这台设备还没有报告**时的中性空态（不是错误）。
		 *
		 * ★ 为什么它必须是"这台设备"的：报告按设备取（`?id=`）之后，"没有报告"就是一个
		 *   **明确结论** —— 不能拿最近收到的另一台设备的报告来填这一格（那正是改版前的形态）。
		 * ★ 中性 = 不报警：从没跑过巡检是**正常状态**，处置是"去跑一次"，不是"排障"。
		 * ⚠️ 后端原话（它点明了是哪台设备、已知设备有哪些）与错误码都收进折叠：
		 *    正文只留"这台设备还没有巡检报告"这一句 + 那个动作。
		 */
		function ReportEmpty(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  const e = props.error ?? {};
		  const run = typeof props.onRun === "function" ? props.onRun : null;
		  return jsxs("div", {
		    "data-oecm-spike": "page-report-empty",
		    style: {
		      display: "flex", flexDirection: "column", alignItems: "center", textAlign: "center",
		      gap: T.s3, padding: T.s5, background: T.surface,
		      border: "1px solid " + T.line, borderRadius: T.rCard,
		    },
		    children: [
		      jsx("div", { key: "t", style: { fontSize: "14.5px", fontWeight: 600, color: T.ink }, children: "这台设备还没有巡检报告" }),
		      // 2026-11 裁决：空态只留**标题 + 动作**。正文那三句（"跑一次之后会出现在这里"等）
		      // 都在解释紧邻的按钮，属于可自行推断 → 删。
		      run === null ? null : jsx(Button, {
		        key: "b",
		        "data-oecm-spike": "page-report-empty-run",
		        variant: "primary",
		        size: "md",
		        onClick: run,
		        children: props.runLabel ?? "去跑一次",
		      }),
		      jsxs("details", {
		        key: "tech",
		        "data-oecm-spike": "page-report-empty-tech",
		        className: "oecm-details oecm-tech",
		        style: { marginTop: T.s2, width: "100%", maxWidth: "560px", textAlign: "left" },
		        children: [
		          jsx("summary", { key: "s", className: "oecm-details-summary", children: "技术细节（后端原始字段）" }),
		          jsxs("div", {
		            key: "b",
		            style: { padding: "0 14px 12px", display: "grid", gap: "7px" },
		            children: [
		              jsx(TechRow, { key: "m", slot: "page-report-empty-message", label: "后端原话", value: textOf(e.message) }),
		              jsx(TechRow, { key: "d", slot: "page-report-empty-detail", label: "补充", value: textOf(e.detail) }),
		              jsx(TechRow, { key: "c", slot: "page-report-empty-code", label: "错误码", value: textOf(e.code) }),
		            ],
		          }),
		        ],
		      }),
		    ],
		  });
		}

		function ErrorView(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const e = props.error;
		  const neutral = NON_ERROR_CODES.indexOf(e.code) >= 0;
		  const hint = {
		    API_UNREACHABLE: "这一类是连不上：OECM 没起、端口不对、或 apiBase 写错。",
		    AUTH_REJECTED: "这一类是鉴权：令牌无效或过期（与网络不通是两回事，别去查网络）。",
		    // ★ 界面里能做的事放第一句；CLI 那条留在下面（它是上游 detail 的原话，排障要看）
		    NO_REPORT: "这台设备还没有巡检报告 —— 点右上角「重新巡检」跑一次（只有申请权限时用「申请巡检」，由人批准后执行）。",
		    TOKEN_UNREADABLE: "这一类是令牌文件读不到：确认 OECM 起过一次、路径正确、权限可读。",
		    UPSTREAM_ERROR: "这一类是上游返回了非预期响应：看 detail 里的原文。",
		  }[e.code];
		  return jsxs("div", {
		    "data-oecm-spike": "error",
		    "data-error-code": e.code,
		    "data-tone": neutral ? "neutral" : "error",
		    style: {
		      border: "1px solid " + (neutral ? T.line : T.danger),
		      borderRadius: "var(--dsw-radius-md, 8px)",
		      background: T.surface,
		      padding: "12px 16px",
		      maxWidth: "760px",
		    },
		    children: [
		      jsx("div", { key: "m", "data-oecm-spike": "error-message", style: { fontWeight: 500, color: neutral ? T.ink : T.dangerInk }, children: e.message }),
		      hint !== undefined ? jsx("div", { key: "h", style: { color: T.ink2 }, children: hint }) : null,
		      e.detail !== undefined && e.detail !== null ? jsx("div", { key: "d", "data-oecm-spike": "error-detail", style: { fontSize: "12px", color: T.ink3, marginTop: "6px" }, children: withEmphasis(e.detail) }) : null,
		    ],
		  });
		}

		/**
		// ============================================================================
		// ★★ 待批行的摘要：**显示的那一串 = 回传的那一串**（t79）
		//
		// 【为什么要专门写这一段】t78 的待批**设备变更**行**没有显示摘要**，而批准**必须**回传它 ——
		// 根因是我把两类申请的**行形状**记混了（**不是共用状态变量**）：
		//   · 巡检申请行（t65，`InspectionApprovalRoutes.renderOne`）的字段是 `digest`；
		//   · 设备变更申请行（`DeviceChangeRequestRoutes.render`）的字段是 **`paramsDigest`**。
		// ⇒ 显示成了空串（`textOf(undefined)`），回传成了 `undefined`（`JSON.stringify` 会**丢掉**
		//   undefined 的键）⇒ 后端收到"没有摘要" ⇒ `409 digest_mismatch` ⇒ **界面上根本批不了**。
		//
		// ★ 结构上的修法（不是靠纪律）：**摘要只从一个函数取**（`approveDigestOf`），
		//   显示与回传**都用它** ⇒ "你看到的那一串"与"回传的那一串"**不可能**是两个值。
		// ★ 缺摘要时**不发批准**（fail-closed）：宁可不批，也不回传一个错的 ——
		//   错的那次会消耗掉一次人工动作，还留下一条 failed 审计。
		// ============================================================================
		/** @oecm-approve-digest:begin */
		/**
		 * 两类申请的**行形状**及其摘要字段名 —— **照抄后端 render 的键名，不许"统一"**。
		 *
		 * ⚠️ 想"统一成一个名字"的念头正是本缺陷的来源：这两条链是两份独立的实现，
		 *    面板**没有**权力改它们的字段名（改了就只能自己算或缓存，那更糟）。
		 */
		const DIGEST_FIELD = {
		  /** t65：`InspectionApprovalRoutes.renderOne` → `digest`。 */
		  inspection: "digest",
		  /** `DeviceChangeRequestRoutes.render` → `paramsDigest`。 */
		  deviceChange: "paramsDigest",
		};

		/**
		 * 取**这一行**的摘要（原串，**不截断、不缓存、不由前端计算**）。
		 *
		 * @param shape `DIGEST_FIELD` 的键之一
		 * @param row 后端给的那一整行（原样，未经加工）
		 * @returns 摘要原串；缺字段/空 ⇒ **空串**（调用方据此拒绝发送）
		 */
		function approveDigestOf(shape, row) {
		  const field = DIGEST_FIELD[shape];
		  if (!field || row === null || row === undefined) return "";
		  return textOf(row[field]).trim();
		}

		/**
		 * 造批准体 —— **显示与回传的唯一来源**。
		 *
		 * @param shape `DIGEST_FIELD` 的键之一
		 * @param row 后端给的那一行
		 * @param challenge 批准人**手打**的挑战值（只有设备变更的"覆盖凭据"那一类用得上）
		 * @returns `{ payload }` 或 `{ error: "NO_DIGEST_ON_ROW" }`（**缺摘要时不造 body**）
		 */
		function buildApprovePayload(shape, row, challenge) {
		  const digest = approveDigestOf(shape, row);
		  if (digest === "") return { error: "NO_DIGEST_ON_ROW" };
		  const payload = { id: textOf(row.id), digest: digest };
		  // ⚠️ 覆盖凭据那一类要回**批准人手打的**挑战值（不是把 row.device 自动填回去 ——
		  //    那样"强迫他打出来"这条设计意图就白费了）
		  if (shape === "deviceChange" && textOf(row.kind) === "device.credential.write") {
		    payload.confirm = textOf(challenge).trim();
		  }
		  return { payload: payload };
		}
		/** @oecm-approve-digest:end */

		/**
		 * 待批区块：**只对能批准的人显示**（`approval.decide`）。
		 *
		 * ★★ 防盲签（t63 的裁决）：批准时必须把**这一行的** `digest` 原样回传 ——
		 *    "你批的是你看到的这一条"。摘要**从后端来**（列表里的 `digest` 字段），
		 *    前端**不得自己拼**、不得截断、不得重算：三者任一都会让"回传的摘要"与
		 *    "用户看到的摘要"不再是同一个东西，而那正是防盲签要防的。
		 * ⚠️ 状态名（`state`）是**另一套词汇**（`PENDING/APPROVED/CONSUMED/REJECTED/EXPIRED`），
		 *    与报告里的 `CheckStatus` 无关 ⇒ 同样**只转述**，不翻译、不归类。
		 */
		function PendingApprovals(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;

		  const [list, setList] = React.useState({ phase: "loading" });
		  const [note, setNote] = React.useState(null);

		  const reload = React.useCallback(function () {
		    setList({ phase: "loading" });
		    callJson(ROUTES.REQUESTS).then(function (r) {
		      if (r.body.error !== undefined) {
		        setList({ phase: "error", text: String(r.body.error.message) + "（" + String(r.body.error.code) + "）" });
		        return;
		      }
		      const up = r.body.response ?? {};
		      // ⚠️ `requests` 目前是"字符串里嵌 JSON"，`count` 也是**字符串**（后端就长这样，照抄不换算）
		      setList({ phase: "ok", rows: parseRequestList(up.requests), count: up.count });
		    });
		  }, []);

		  React.useEffect(function () {
		    reload();
		  }, [reload, props.nonce]);

		  /** 批准 / 拒绝：body 里的字段名与上游逐一对应（`id` / `digest` / `note`）。 */
		  const decide = React.useCallback(function (row, approve) {
		    // ★ t79：**只**从 approveDigestOf 取摘要（与下面显示的那一串同源）
		    let payload = { id: row.id };
		    if (approve) {
		      const built = buildApprovePayload("inspection", row, "");
		      if (built.error) {
		        setNote({ tone: "danger", text: "这一行没有摘要（后端没给 digest）⇒ 不发批准：回传一个错的只会浪费一次人工动作。" });
		        return;
		      }
		      payload = built.payload;
		    }
		    setNote({ tone: "muted", text: (approve ? "正在批准 " : "正在拒绝 ") + String(row.id) + " …" });
		    callJson(approve ? ROUTES.APPROVE : ROUTES.REJECT, { method: "POST", body: payload }).then(function (r) {
		      const d = describeCall(r);
		      setNote({ tone: d.tone, text: d.text });
		      reload();
		      if (props.onDecided) props.onDecided();
		    });
		  }, [reload, props]);

		  let body;
		  if (list.phase === "loading") {
		    body = jsx("div", { "data-oecm-spike": "pending-loading", style: { color: T.ink3 }, children: "正在取待批申请…" });
		  } else if (list.phase === "error") {
		    body = jsx("div", { "data-oecm-spike": "pending-error", style: { color: T.dangerInk }, children: "取待批申请失败：" + list.text });
		  } else if (list.rows.length === 0) {
		    body = jsx("div", { "data-oecm-spike": "pending-empty", style: { color: T.ink3 }, children: "没有待批申请。" });
		  } else {
		    body = jsxs("div", { "data-oecm-spike": "pending-list", children: list.rows.map(function (r) {
		      return jsxs("div", {
		        key: r.id,
		        "data-oecm-spike": "pending-row",
		        "data-request-id": r.id,
		        style: { borderTop: "1px solid " + T.line, padding: "8px 0", display: "grid", gridTemplateColumns: "1fr auto", gap: "12px", alignItems: "start" },
		        children: [
		          jsxs("span", { key: "f", style: { minWidth: 0 }, children: [
		            jsxs("div", { key: "1", style: { display: "flex", gap: "8px", flexWrap: "wrap", alignItems: "center" }, children: [
		              jsx("code", { key: "d", style: { fontFamily: "var(--dsw-font-family-mono, monospace)" }, children: String(r.device) }),
		              // ⚠️ 状态名照抄后端（另一套词汇，不翻译）
		              jsx("span", { key: "s", "data-oecm-spike": "pending-state", children: String(r.state) }),
		            ] }),
		            jsx("div", { key: "2", style: { fontSize: "12px", color: T.ink2 }, children:
		              "申请人 " + String(r.requestedBy) + "（来源 " + String(r.requestedSource) + "） · 申请于 " + formatLocal(r.requestedAt) + " · 到期 " + formatLocal(r.expiresAt) }),
		            r.reason ? jsx("div", { key: "3", style: { fontSize: "12px" }, children: "理由：" + withEmphasis(String(r.reason)) }) : null,
		            // ★★ 摘要**原样显示**；批准时回传的就是这一串（同一个字段，不截断、不重算）
		            jsx("div", { key: "4", style: { fontSize: "12px", color: T.ink3, wordBreak: "break-all" }, children:
		              // ★ t79：显示与回传**同源**（都走 approveDigestOf）
		              "摘要（批准时原样回传这一串，防盲签）：" + approveDigestOf("inspection", r) }),
		          ] }),
		          jsxs("span", { key: "a", style: { display: "inline-flex", gap: "8px", flexWrap: "wrap" }, children: [
		            jsx(Button, { key: "y", "data-oecm-spike": "approve", variant: "outline", size: "sm", onClick: function () { decide(r, true); }, children: "批准" }),
		            jsx(Button, { key: "n", "data-oecm-spike": "reject", variant: "outline", size: "sm", onClick: function () { decide(r, false); }, children: "拒绝" }),
		          ] }),
		        ],
		      });
		    }) });
		  }

		  return jsxs("section", {
		    "data-oecm-spike": "pending",
		    style: { marginBottom: "20px", padding: "12px", border: "1px solid " + T.line, borderRadius: "8px" },
		    children: [
		      jsxs("h2", { key: "h", style: { fontSize: "14px", fontWeight: 620, margin: "0 0 4px" }, children: [
		        "待批的巡检申请",
		        jsx(HelpDot, { slot: "help-pending-approvals", text: "只有能批准的人看得到；批准要回传这一行的摘要（防盲签），状态名与摘要都来自后端。" }),
		      ] }),

		      // ★ 后端给的 count **只在它与列出来的条数对不上时**才显示。
		      //   改版前它是无条件的 `后端给的计数：count=0` —— 那是把 JSON 字段名端给运维，
		      //   而用户明明已经看见下面的列表了（0 条也已经有空态那句话）。
		      //   ⚠️ 但对不上的时候它**是诊断**（后端说 N 条、界面只列出 M 条 ⇒ 解析漏了行），
		      //      那种情况必须看得见，故这时它照样出现，而且写明"对不上"。
		      //   ⚠️ 面板仍然**不换算、不对齐**（count 是字符串，面板不把它重算成数字）。
		      list.phase === "ok" && list.count !== undefined && String(list.count) !== String(list.rows.length)
		        ? jsx("div", { key: "c", "data-oecm-spike": "pending-count", style: { fontSize: "12px", color: T.warnInk, marginBottom: "8px" }, children:
		          "注意：后端说 " + String(list.count) + " 条，界面只列出 " + String(list.rows.length) + " 条（count=" + String(list.count) + "）" })
		        : null,
		      body,
		      note ? jsx("div", { key: "s", "data-oecm-spike": "pending-note", style: { fontSize: "12px", marginTop: "8px", color: note.tone === "danger" ? T.dangerInk : T.ink2 }, children: note.text }) : null,
		    ],
		  });
		}

		/**
		 * **设备专属视图**（t75：它现在是"某一台设备的页"，不再是面板主页）。
		 *
		 * ★ t64 的两个按钮与三个时间戳在这里**一字不改**（只是它属于某一台设备）：
		 *   「刷新(只读)」只动「本页取数」；「重新巡检」会动「巡检开始」。
		 * ★ 报告**按设备取**（`?id=`）：这一屏的摘要与完整报告都只属于当前设备；
		 *   某台设备没有报告时显示中性空态，不拿别台设备的报告顶替（见 [ReportEmpty]）。
		 *
		 * ⚠️ 纪律③：本组件**只呈现**后端给的结论，**不做任何"这算不算问题"的判断**——
		 *    不做健康度汇总、不根据 FAIL 数给结论、不推导严重级别。
		 *    页面上出现的每个数字都是后端 JSON 里的字段或它的一次计数。
		 * ⚠️ 布局：**根撑满容器 + 内部滚动体自己滚**（照 DSH 会话页的 idiom，见文件头 ①）：
		 *    根 `height:100%; min-height:0; display:flex; flex-direction:column`
		 *    滚动体 `flex:1 1 0%; min-height:0; overflow-y:auto`。
		 */
		// ============================================================================
		// ★★ 设备页（view.name = "device"）与报告页（view.name = "report"）
		//
		// 【这一版改的是信息架构，不是配色】
		//
		// 旧形状：一台设备**一页四个页签** —— 状态 / 巡检 / 交叉管理 / 管理。
		// 它把**状态**当成了**页**：设备"是什么"、巡检"跑过什么"、"要对它做什么"
		// 是三件不同层级的东西，并排成四个页签之后，每个进来找"这台设备要不要我处理"
		// 的人都得先扫过三个与他无关的页签；而 12 项的报告挤在页签里的 600px 高度中。
		//
		// 新形状：
		//   · 设备页只有两个页签：**设备**（是什么 + 巡检结论摘要，未通过排在最前）
		//     与**巡检**（计数条 + 筛选项 + 逐项清单）；
		//   · **管理**不再是页签 —— 它是"要对这台设备做什么"的动作区，
		//     从页头的「管理操作」打开右侧抽屉（不占正文、不与两个页签平级）；
		//   · **报告**有了自己的一页（完整报告），从设备页的「查看完整报告」进入，
		//     12 项不再被页头与页签压在一个矮视口里。
		//
		// 唯一真源：`OecmPanel` 的 `view = { name, deviceId?, tab? }`。
		//   ⚠️ 本组件按 `props.mode` 渲染 device / report 两种版式；两个视图用的是
		//      **同一个组件实例**（React 按类型复用）⇒ 从"摘要"点进"完整报告"再回来，
		//      报告数据、展开集合、筛选项都还在（不会重新取数、不会把用户展开的项收回去）。
		// ============================================================================

		// ============================================================================
		// ★★ 「交叉管理」为什么从界面上移除（不是藏起来，是不再渲染）
		//
		//  它**没有数据源**：
		//    · `plugin-checkitem` 的检查项里没有"光路交叉"这一项；
		//    · 设备的交叉集合（那一组 `links`）也没有任何**只读**路由把它读出来 —
		//      假设备那边有对应场景，但契约里没有对应的读接口。
		//  上一版那一页只能把结果里 `subject` 以 `PORT-` 开头的行按口重排 —— 那是
		//  "巡检结果按口看"，不是"交叉管理"。把它挂在「交叉管理」这个名下，等于
		//  承诺了一个界面做不到的事（用户会以为能在这里增删交叉）。
		//
		//  ⚠️ 移除 = 不渲染 + 不为它编内容。它的两个容器钩子（cross-body / cross-body-empty）
		//     随之消失；`test/report-list.test.mjs` 里那两条从"必须存在"改成了
		//     "必须不存在"（见那里的注释）。
		//  ★ 什么会让它回来：先有一条**只读**路由把设备的交叉连接读出来
		//     （例如 `GET /api/devices/{id}/links`），并在 `plugin-checkitem` 里落一个
		//     对应的检查项。在那之前，这一页不出现。
		// ============================================================================

		/**
		 * 巡检报告正文：阶段 4 那一套**原样复用**。
		 *
		 * 里面用到的 `CheckItem` / `NotRunRow` / `NotRunSection` / `Legend` / `ReportTech` / `Pill`
		 * 全部是阶段 4 的实现，一个字没改；这一层只是把"取数结果 + 展开集合 + 筛选项"
		 * 接到它们身上，好让「巡检」页签与完整报告页各用一次（不必抄两遍）。
		 *
		 * ⚠️ `filter` / `expanded` 由设备页持有并传进来：**两个入口共享同一份视图状态**。
		 *    在页签里筛到「仅未通过」，点进完整报告还是那一屏 —— 那是同一份数据的两个出口，
		 *    不是一个新页面从头再来。
		 */
		function ReportPane(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  const state = props.state;
		  // ⚠️ 这两个名字是**接线点**（测试按它们切片）：筛选项点了改 `filter`，
		  //    行按 `hidden` 处理 —— 隐藏，不是删除（筛掉的行仍在 DOM 里）。
		  const setFilter = props.onFilter;
		  const expanded = props.expanded;
		  const setOneOpen = props.onToggle;
		  const setExpanded = props.onSetExpanded;
		  const filter = props.filter;

		  if (state.phase === "loading") {
		    return jsx("div", { "data-oecm-spike": "loading", style: { color: T.ink2 }, children: "正在取报告…" });
		  }
		  if (state.phase === "error") {
		    // ★ "这台设备还没有报告"是**明确结论**，不是取数失败 ⇒ 中性空态 + 去跑一次，
		    //   不把它画成红色错误，也不拿别台设备最近那份报告来顶替。
		    if (state.error !== undefined && state.error !== null && state.error.code === "NO_REPORT") {
		      return jsx(ReportEmpty, {
		        error: state.error,
		        onRun: props.onRunInspection,
		        runLabel: props.runLabel,
		      });
		    }
		    return jsx(ErrorView, { error: state.error });
		  }

		  const rawReport = state.envelope.report ?? {};
		  const rawReportDevice = textOf(rawReport.device);
		  /**
		   * ★★ 绝不显示别台设备的报告（与宿主半边那道判据同向的**兜底**）：
		   * 报告若不是这一台的，宁可显示空态，也不冒充。宿主半边已经会把"设备不符"报成错误；
		   * 这里再挡一道，是为了面板与宿主版本不同步时也不会静默错人。
		   */
		  if (rawReportDevice !== "" && rawReportDevice !== String(props.deviceId)) {
		    return jsx(ReportEmpty, {
		      error: { code: "NO_REPORT", message: "这台设备还没有巡检报告" },
		      onRun: props.onRunInspection,
		      runLabel: props.runLabel,
		    });
		  }
		  const report = rawReport;
		  const counts = report.counts ?? {};
		  const entries = report.reports ?? [];
		  const notRun = report.notRun ?? [];

		  // ★★ 设计稿 04：**一行一项**的清单（有结果的项 + 未跑的项都在里面）。
		  //    ⚠️ 这里只做**呈现上的合并与排序**：每行仍是后端给的那一项，
		  //       `checkId` / `name` / `results` / `reason` / `meaning` / `owner` 一个字段都没改写。
		  //    ⚠️ 排序 = "按编号"（设计稿的原话）：编号是字符串，`compareCheckId` 按数值比；
		  //       未跑项与有结果的项**一起排**（设计稿的 item 8 就是未跑项夹在中间）。
		  const resultRows = entries.map(function (e) {
		    const c = {};
		    for (const r of (e.results ?? [])) c[r.status] = (c[r.status] ?? 0) + 1;
		    return { kind: "results", id: String(e.checkId), entry: e, families: checkFamilies(c) };
		  });
		  const notRunRows = notRun.map(function (n) {
		    // 未跑项只落进 `notrun` 这一族：它没有结果，**不能**被算进任何状态族。
		    return { kind: "notrun", id: String(n.checkId), item: n, families: ["notrun"] };
		  });
		  const rows = resultRows.concat(notRunRows).sort(function (a, b) {
		    return compareCheckId(a.id, b.id);
		  });
		  const visibleRows = rows.filter(function (row) { return filterMatches(filter, row.families); });
		  const shownCount = visibleRows.length;
		  const hiddenOf = function (row) { return !filterMatches(filter, row.families); };
		  // "全部展开"只在这些行**都**展开时才成立（0 行时不算展开 —— 否则按钮文案会反）
		  const allExpanded = rows.length > 0 && rows.every(function (row) { return expanded.has(row.id); });

		  /** 顶部筛选项：**只决定哪些行显示**；数字 = 该族会显示多少**行**（与点下去看到的行数一致）。 */
		  const chips = CHECK_FILTERS.map(function (f) {
		    const n = rows.filter(function (row) { return filterMatches(f.key, row.families); }).length;
		    const on = filter === f.key;
		    return jsxs("button", {
		      key: f.key,
		      type: "button",
		      // 新钩子（只有本版有）：浏览器量测按它点，不会命中旧实现
		      "data-oecm-spike": "report-chip-" + f.key,
		      "data-filter": f.key,
		      "data-count": String(n),
		      "aria-pressed": on ? "true" : "false",
		      title: f.title,
		      onClick: function () { setFilter(f.key); },
		      style: {
		        appearance: "none", font: "inherit", cursor: "pointer",
		        display: "inline-flex", alignItems: "center", gap: "6px",
		        height: "27px", padding: "0 10px", borderRadius: T.rPill,
		        border: "1px solid " + (on ? T.brand : T.line2),
		        background: on ? T.brandBg : T.surface,
		        color: on ? T.ink : T.ink2,
		        fontSize: "12px", fontWeight: on ? 600 : 500,
		      },
		      children: [
		        jsx("span", { key: "l", children: f.label }),
		        jsx("span", { key: "n", style: { fontFamily: T.mono, fontVariantNumeric: "tabular-nums", fontSize: "11.5px", opacity: on ? 1 : 0.8 }, children: String(n) }),
		      ],
		    });
		  });

		  // ★★ 计数条（设计稿 04 的核心）：把「**结论**」与「**过程**」分开摆。
		  //    模型里只有 PASS / FAIL 是**判据结论**，其余（观测 / 缺失 / 三类跳过 / 过渡 / 关闭）
		  //    都**不参与判定** —— 分野本身就是这一块要传达的信息，不靠一句说明文字补。
		  //    ⚠️ 数一数**不是**下结论：每个数字都是后端报出来的 `status` 的一次计数，
		  //       判据仍然只属于每一项自己（纪律③）。
		  const family = {};
		  for (const e of entries) {
		    for (const r of (e.results ?? [])) family[r.status] = (family[r.status] ?? 0) + 1;
		  }
		  const famOf = function (k) { return family[k] ?? 0; };
		  const countedResults = Object.keys(family).reduce(function (a, k) { return a + family[k]; }, 0);
		  const VERDICT_STATUSES = ["PASS", "FAIL"];
		  const PROCESS_STATUSES = Object.keys(STATUS_STYLE).filter(function (k) { return VERDICT_STATUSES.indexOf(k) < 0; });
		  /**
		   * 一个状态族的胶囊。
		   *
		   * ⚠️ 印的是**后端的状态名原样**（`PASS` / `SKIPPED_UNUSED`…），不造中文别名 ——
		   *    与下面那个 Legend 同一条纪律（"状态名一律照抄后端给的词汇表"），
		   *    也与逐项渲染用的 `STATUS_STYLE` **同一份**色调（不另起一套）。
		   * ⚠️ 别写字面量以外的字段：`STATUS_STYLE` 里**只有** `tone` 与 `short`，
		   *    写 `label` 会静默渲染出 `undefined`（正是 t71 那族"静默写错"）。
		   */
		  const famPill = function (k) {
		    if (famOf(k) === 0) return null;
		    const st = STATUS_STYLE[k] ?? {};
		    return jsx(Pill, {
		      key: k,
		      slot: "count-" + k,
		      tone: st.tone ?? "neutral",
		      title: String(famOf(k)) + " 条 · " + String(st.short ?? "（未登记的状态名）"),
		      children: String(k) + " " + String(famOf(k)),
		    });
		  };
		  const famGroup = function (key, title, hint, keys) {
		    const pills = keys.map(famPill).filter(function (x) { return x !== null; });
		    return jsxs("div", { key: key, style: { minWidth: "260px" }, children: [
		      jsx("div", { style: { fontSize: "11.5px", color: T.ink3, marginBottom: "6px" }, children: title }),
		      jsxs("div", { style: { display: "flex", flexWrap: "wrap", gap: "6px" }, children:
		        pills.length > 0 ? pills : [jsx("span", { key: "0", style: { fontSize: "12px", color: T.ink3 }, children: "（无）" })] }),
		      jsx("div", { style: { fontSize: "11.5px", color: T.ink3, marginTop: "5px" }, children: hint }),
		    ] });
		  };
		  // ⚠️ 后端给的计数**只在与我们数出来的对不上时**才显示：平时它是字段名噪声
		  //    （用户已经看见下面的计数条了），对不上时它**是诊断**（解析漏了条目）。
		  const basedOnRaw = report.basedOn !== undefined && report.basedOn !== null && typeof report.basedOn === "object" ? report.basedOn : {};
		  const basedTimes = Object.keys(basedOnRaw).map(function (k) { return textOf(basedOnRaw[k]); }).filter(function (x) { return x !== ""; }).sort();
		  const basedText = basedTimes.length === 0
		    ? ""
		    : (function () {
		      const first = runClockText(basedTimes[0]);
		      const last = runClockText(basedTimes[basedTimes.length - 1]);
		      return first === last ? first : first + " – " + last;
		    })();

		  const rawCounts = "checksWithResults=" + String(counts.checksWithResults) + " · results=" + String(counts.results) + " · fail=" + String(counts.fail) + " · notRun=" + String(counts.notRun);
		  const countsMismatch = String(counts.results) !== String(countedResults) || String(counts.fail) !== String(famOf("FAIL"));

		  return jsxs("div", { "data-oecm-spike": "page-report-pane", className: "oecm-stack", children: [
		    jsxs("div", {
		      key: "m",
		      "data-oecm-spike": "meta",
		      style: { display: "flex", flexWrap: "wrap", gap: "4px 16px", fontSize: "12px" },
		      children: [
		        jsx("span", { key: "d", style: { color: T.ink3 }, children: "设备 " + String(report.device) }),
		        // ★ 结论是**当前数据的视图**：真正该显示的是"依据哪一段数据算出来的"，
		        //   而不是"这一页什么时候取的"（后者每次刷新都变，等于没说）。
		        //   ⚠️ 没有 basedOn（整轮报告留档）⇒ 退回原来的三个时刻，不编一个。
		        basedText === ""
		          ? jsx(TimeItem, { key: "s", slot: "started-at", label: "巡检开始", iso: report.startedAt })
		          : jsx("span", { key: "b", "data-oecm-spike": "meta-based", style: { color: T.ink3 }, children: "依据数据 " + basedText }),
		        basedText === ""
		          ? jsx(TimeItem, { key: "r", slot: "received-at", label: "OECM 收到", iso: report.receivedAt })
		          : null,
		        jsx(TimeItem, { key: "f", slot: "fetched-at", label: "本页取数", iso: state.envelope.fetchedAt, hint: relativeHint(state.envelope.fetchedAt) }),
		      ],
		    }),
		    // ★ 还没采到的数据：灰色条列出类别（这是"采了什么、还差什么"的答案，不是错误）
		    (Array.isArray(report.missing) && report.missing.length > 0)
		      ? jsxs("div", {
		        key: "miss",
		        "data-oecm-spike": "report-missing",
		        style: { display: "flex", flexWrap: "wrap", alignItems: "center", gap: "6px", fontSize: "12px", color: T.ink3 },
		        children: [
		          jsx("span", { key: "l", children: "还没采到" }),
		          jsx("span", {
		            key: "v",
		            style: {
		              padding: "1px 8px",
		              borderRadius: "999px",
		              border: "1px dashed " + T.line,
		              color: T.ink3,
		              background: "transparent",
		            },
		            children: report.missing.map(function (k) { return dataKindLabel(k); }).join("、"),
		          }),
		          jsx("span", { key: "h", children: "这几类的检查项会显示为缺失" }),
		        ],
		      })
		      : null,
		    // ★ t16：这一轮的哨兵跑没跑 —— 看到 #9=PASS 时据此分清"刚检测的"还是"设备遗留值"。
		    //   旧报告没有该字段 ⇒ `sentryPhaseView` 返回 null ⇒ 整行不渲染（不编）。
		    jsx(SentryPhaseLine, {
		      key: "sent",
		      phase: sentryPhaseView(report.sentry),
		      slot: "report-sentry",
		    }),
		    jsxs("div", {
		      key: "c",
		      "data-oecm-spike": "counts",
		      "data-counted-results": String(countedResults),
		      style: { display: "flex", flexWrap: "wrap", gap: "20px", padding: "12px 14px", border: "1px solid " + T.line, borderRadius: "8px", background: T.surface },
		      children: [
		        famGroup("v", "结论 · 参与判定", "只有通过 / 未通过算判据结论", VERDICT_STATUSES),
		        famGroup("p", "过程 · 不参与判定", "观测是记下的事实、跳过是没评估、缺失是没读到 —— 都不是结论", PROCESS_STATUSES),
		        countsMismatch
		          ? jsx("div", { key: "raw", "data-oecm-spike": "counts-raw", style: { flexBasis: "100%", fontSize: "11.5px", color: T.warnInk, fontFamily: T.mono, wordBreak: "break-all" }, children:
		            "注意：后端给的计数与界面数出来的对不上（后端 " + String(counts.results) + " 条 / 界面 " + String(countedResults) + " 条）—— " + rawCounts })
		          : null,
		      ],
		    }),
		    jsx(Legend, { key: "l" }),
		    jsx(NotRunSection, { key: "n", notRun: notRun }),
		    // ★★ 逐项清单（设计稿 04）：**一个卡片 = 表头（标题 + 全部展开 + 筛选项）+ 一行一项 + 空态 + 技术细节**。
		    //    ⚠️ 这里没有一句"本面板如何实现"的文本：机制说明归 HelpDot / 注释，
		    //       正文只放数据与操作性文案。
		    jsxs("section", {
		      key: "r",
		      "data-oecm-spike": "report-checks",
		      style: { border: "1px solid " + T.line, borderRadius: "8px", background: T.surface },
		      children: [
		        jsxs("div", {
		          key: "h",
		          style: { display: "flex", alignItems: "center", gap: "10px 12px", flexWrap: "wrap", padding: "12px 14px", borderBottom: "1px solid " + T.line },
		          children: [
		            jsx("h2", { key: "t", style: { fontSize: "14px", fontWeight: 620, letterSpacing: "-.005em", margin: 0 }, children: String(rows.length) + " 个检查项" }),
		            // ⚠️ 两处数字**单位不同**：上面计数条数的是「结论条数」，筛选项数的是「检查项数」。
		            //    这句话是**口径**（数据含义），不是面板实现说明 —— 故按既有裁决放进小问号的 title，
		            //    不占正文（用户明确否掉过常驻的机制说明段落）。
		            jsx(HelpDot, {
		              key: "hd",
		              slot: "report-help",
		              text: "筛选项上的数字是「含这一类的检查项数」（点下去会显示这么多行）；上方计数条上的数字是「结论条数」。",
		            }),
		            // 指导句删除（2026-11）：行有编号、行可展开，"点一行展开"由控件自明。
		            null,
		            jsx("div", { key: "sp", style: { flex: 1 } }),
		            jsx(Button, {
		              key: "all",
		              "data-oecm-spike": "toggle-all",
		              variant: "outline",
		              size: "sm",
		              // ⚠️ `Button` 会把 `...rest` 透传下去 ⇒ 这才是 `aria-controls` 能挂上的地方
		              "aria-controls": "oecm-checks",
		              "aria-expanded": allExpanded ? "true" : "false",
		              onClick: function () {
		                // 语义：**覆盖式** —— 按一次把**所有行**设成同一个目标状态，
		                // 因此它会覆盖单项的手工选择；之后单项仍可自由开关（见 README §15）。
		                setExpanded(allExpanded ? new Set() : new Set(rows.map(function (row) { return row.id; })));
		              },
		              children: allExpanded ? "全部折叠" : "全部展开",
		            }),
		            jsx("div", {
		              key: "chips",
		              "data-oecm-spike": "report-chips",
		              role: "group",
		              "aria-label": "筛选检查项",
		              style: { display: "flex", alignItems: "center", gap: "8px", flexWrap: "wrap" },
		              children: chips,
		            }),
		          ],
		        }),
		        jsx("div", {
		          key: "list",
		          id: "oecm-checks",
		          "data-oecm-spike": "checks",
		          children: rows.map(function (row) {
		            if (row.kind === "notrun") {
		              return jsx(NotRunRow, {
		                key: "nr-" + row.id,
		                item: row.item,
		                open: expanded.has(row.id),
		                hidden: hiddenOf(row),
		                onOpenChange: setOneOpen,
		              });
		            }
		            return jsx(CheckItemMemo, {
		              key: "ck-" + row.id,
		              checkId: row.entry.checkId,
		              entry: row.entry,
		              open: expanded.has(row.id),
		              hidden: hiddenOf(row),
		              onOpenChange: setOneOpen,
		            });
		          }),
		        }),
		        jsx("div", {
		          key: "empty",
		          "data-oecm-spike": "report-empty",
		          style: {
		            display: shownCount === 0 ? "flex" : "none",
		            alignItems: "center", justifyContent: "center", gap: "8px",
		            padding: "24px", fontSize: "12.5px", color: T.ink3,
		          },
		          children: "本次没有这一类的检查项 —— 空不等于异常，它只说明这一类这次没出现。",
		        }),
		        jsx(ReportTech, { key: "tech", report: report, counts: counts, entries: entries, notRun: notRun }),
		      ],
		    }),
		    // ⚠️ 这里原先有一句「本面板只呈现后端结论，不做判定：…未在前端重算或改名。」
		    //    用户看过实际界面后的判断：**这类"报告性文本"不满意** —— 它是在向使用者解释
		    //    面板自己的实现纪律（照抄词汇表、用哪个原语、不重算），而使用者要的是数据。
		    //    ⇒ 删掉。纪律仍由**行为与测试**保证（StatusConsumerNetTest 的 tone 纪律等），
		    //      不需要在界面上自我声明一遍。
		  ] });
		}

		/**
		 * 设备页的页签取值：只认 `device` / `inspection` / `cross`，其余（含 undefined）落 `device`。
		 *
		 * ⚠️ 单一真源在这里：路由器的 `back` / `goTab` 与 `DeviceScreen` 都用它 ⇒
		 *    "从报告页返回时回到哪个页签"与"页签栏高亮哪个"不会各认一套。
		 */
		function deviceTabOf(tab) {
		  return tab === "inspection" ? "inspection" : tab === "cross" ? "cross" : "device";
		}

		/**
		 * 设备页 / 报告页。
		 *
		 * ⚠️ 两个视图共用本组件（`props.mode`）⇒ 设备页里取到的报告、展开集合、筛选项
		 *    在"设备 → 完整报告 → 返回设备"之间**不重建**。
		 */
		// ============================================================================
		// ★★ 分步巡检（t30）：6 步可单独运行、服务端累积、出结论
		//
		// 【为什么要有它】整轮巡检一次跑完 5 个阶段（真机 4~6 分钟），中间任何一步的失败都只能
		//   整轮重来。分步运行把每一阶段做成**独立可重跑**的动作：先跑 components（读），再决定
		//   要不要跑哨兵（写），最后出结论。重跑的语义由后端 t28 定：**数据有变化就清空下游**。
		//
		// 【纪律】
		//   · 正文只有两样：这一步现在是什么状态、用户接下来能做什么决定。
		//   · 内部标识符（wire 名、runId、错误码、`rerun` 的键名）只在「技术细节（后端原始字段）」折叠里。
		//   · 颜色只表达结论：完成不是绿（绿只留给 PASS/FAIL 判定），失败才是红，其余中性。
		//   · 不解释面板自身实现（不写"点击后会调用…"这类话）。
		// ============================================================================
		/** @oecm-step-run:begin */
		/** 六步的定义（顺序 = 后端的 `RunStep` 枚举顺序；`write` 只用于"这一步会写设备"的提示）。 */
		const RUN_STEP_DEFS = [
		  ["components", "①", "组件 / 光口 / 功率", false],
		  ["sentry", "②", "哨兵检测", true],
		  ["links", "③", "交叉链路", false],
		  ["topologies", "④", "拓扑登记", false],
		  ["alarms", "⑤", "当前告警", false],
		];

		/** 前置（与后端 `RunStep.prerequisites` 逐字一致；测试对后端源码校验）。 */
		const RUN_STEP_PREREQ = {
		  components: [],
		  sentry: ["components"],
		  links: [],
		  topologies: [],
		  alarms: [],
		};

		/** wire 名 → 定义；认不出返回 null（不编）。 */
		function runStepDef(wire) {
		  const w = typeof wire === "string" ? wire : "";
		  for (const d of RUN_STEP_DEFS) {
		    if (d[0] === w) return { wire: d[0], no: d[1], name: d[2], write: d[3] };
		  }
		  return null;
		}

		/** 行名：写步骤带「（写设备）」——这是用户点按钮前必须知道的事实。 */
		function runStepLabel(wire) {
		  const d = runStepDef(wire);
		  if (d === null) return "";
		  return d.no + " " + d.name + (d.write ? "（写设备）" : "");
		}

		/** 后端/前端都会给的布尔：两种形状都认。 */
		function runFlag(value) {
		  return value === true || String(value) === "true";
		}

		/** 毫秒 → 「1.2 秒」（不足 10 秒给一位小数；再长给整秒）。 */
		/** ISO 时刻 → 「HH:MM」（今天）/「MM-DD HH:MM」（不是今天）；解析不了就空串。 */
		function runClockText(iso) {
		  const t = textOf(iso);
		  if (t === "") return "";
		  const d = new Date(t);
		  if (Number.isNaN(d.getTime())) return "";
		  const pad = function (n) { return n < 10 ? "0" + n : String(n); };
		  const now = new Date();
		  const hm = pad(d.getHours()) + ":" + pad(d.getMinutes());
		  const sameDay = d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate();
		  return sameDay ? hm : (pad(d.getMonth() + 1) + "-" + pad(d.getDate()) + " " + hm);
		}

		function runDurationText(ms) {
		  const n = Number(ms);
		  if (!Number.isFinite(n) || n < 0) return "";
		  if (n < 10000) return (n / 1000).toFixed(1) + " 秒";
		  return String(Math.round(n / 1000)) + " 秒";
		}

		/**
		 * 一次分步会话 → 每一行要显示的东西（纯函数：渲染与测试共用同一份判据）。
		 *
		 * @param input `{ run, busyWire, durations, deviceId }`
		 *   · `run`: `null`（还没有会话）| `{runId, device, steps, done, failed, reportId}`
		 *     （`steps` 可以是 `[{step,state}]` 也可以是 wire 名字符串数组）
		 *   · `busyWire`: 正在执行的那一步（空串 = 没有在跑）
		 *   · `durations`: `{wire: ms}`
		 * @returns `{ started, allFetched, header, rows, canDiscard, sentryNotRun }`
		 *   · `rows`: 五步取数（**没有"出结论"这一步**：结论是当前数据的纯函数，见报告区）
		 *   · 每行 `{wire, no, name, write, label, state, stateText, actionLabel, enabled, disabledTitle, message}`
		 *   · `state`: `pending`｜`running`｜`done`｜`failed`
		 */
		/**
		 * 报告状态 → 一行结论事实（`null` = 还没有可说的）。
		 *
		 * ⚠️ 结论**不自己算**：直接读结论视图（`state.envelope.report`）。面板只做计数与措辞，
		 *    判定本身永远来自后端，避免"面板算的 PASS 与后端不一致"。
		 */
		/** 数据类别 → 面板上的名字（与分步巡检的步骤名同一套说法）。 */
		const DATA_KIND_LABEL = {
		  components: "① 组件 / 光口 / 功率",
		  links: "③ 交叉链路",
		  topologies: "④ 拓扑登记",
		  alarms: "⑤ 当前告警",
		  sentry: "② 哨兵检测",
		};

		function dataKindLabel(kind) {
		  const k = textOf(kind);
		  return Object.prototype.hasOwnProperty.call(DATA_KIND_LABEL, k) ? DATA_KIND_LABEL[k] : k;
		}

		function conclusionSummary(state) {
		  if (state === null || state === undefined || typeof state !== "object") return null;
		  // ⚠️ 形状必须与下面的分支**一致**（都带 `missing`）：少一个字段，渲染处 `.length` 就会抛，
		  //    而 React 渲染期抛异常 = 整页白屏（用户看到的"点完 ① 就白屏"）。
		  if (state.phase === "loading") return { text: "取数中…", fail: 0, basedText: "", missing: [] };
		  // ⚠️ 报告状态机的"就绪"叫 `ok`（不是 `ready`）——写错就是这一行永远不出现
		  if (state.phase !== "ok") return null;
		  const report = state.envelope !== undefined && state.envelope !== null ? state.envelope.report : null;
		  if (report === null || report === undefined || typeof report !== "object") return null;
		  let pass = 0;
		  let fail = 0;
		  for (const block of (Array.isArray(report.reports) ? report.reports : [])) {
		    for (const r of (Array.isArray(block.results) ? block.results : [])) {
		      if (r.status === "PASS") pass += 1;
		      else if (r.status === "FAIL") fail += 1;
		    }
		  }
		  const basedOn = report.basedOn !== undefined && report.basedOn !== null && typeof report.basedOn === "object" ? report.basedOn : {};
		  const times = Object.keys(basedOn).map(function (k) { return textOf(basedOn[k]); }).filter(function (x) { return x !== ""; }).sort();
		  const oldest = times.length === 0 ? "" : runClockText(times[0]);
		  const missing = Array.isArray(report.missing) ? report.missing.map(function (k) { return dataKindLabel(k); }) : [];
		  return {
		    text: fail === 0 ? "通过" + (pass === 0 ? "" : " · PASS " + pass) : "未通过 · FAIL " + fail + (pass === 0 ? "" : " / PASS " + pass),
		    fail: fail,
		    basedText: oldest === "" ? "" : "· 依据 " + oldest + " 的数据",
		    missing: missing,
		  };
		}

		function stepRunView(input) {
		  const src = input !== null && input !== undefined ? input : {};
		  const run = src.run !== null && src.run !== undefined && typeof src.run === "object" ? src.run : null;
		  const busyWire = typeof src.busyWire === "string" ? src.busyWire : "";
		  const durations = src.durations !== null && src.durations !== undefined && typeof src.durations === "object" ? src.durations : {};

		  // ---- 会话状态 → wire → state（后端 GET 给 steps[{step,state}]；建会话时给的是 done:[]） ----
		  const states = Object.create(null);
		  const failedByWire = Object.create(null);
		  /** wire → 取数时刻（ISO 串）：用户据此判断"这份数据是不是已经过时" */
		  const fetchedByWire = Object.create(null);
		  let reportId = "";
		  if (run !== null) {
		    reportId = textOf(run.reportId);
		    const rawSteps = Array.isArray(run.steps) ? run.steps : [];
		    rawSteps.forEach(function (it) {
		      if (typeof it === "string") {
		        states[it] = "pending";
		      } else if (it !== null && typeof it === "object") {
		        const w = textOf(it.step);
		        const st = textOf(it.state);
		        if (w !== "") {
		          states[w] = st === "done" || st === "failed" ? st : "pending";
		          const fa = textOf(it.fetchedAt);
		          if (fa !== "") fetchedByWire[w] = fa;
		        }
		      }
		    });
		    (Array.isArray(run.done) ? run.done : []).forEach(function (w) {
		      const wire = textOf(w);
		      if (wire !== "" && states[wire] === undefined) states[wire] = "done";
		    });
		    (Array.isArray(run.failed) ? run.failed : []).forEach(function (it) {
		      if (it === null || it === undefined || typeof it !== "object") return;
		      const w = textOf(it.step);
		      if (w === "") return;
		      states[w] = "failed";
		      failedByWire[w] = { code: textOf(it.code), message: textOf(it.message) };
		    });
		  }

		  const stateOf = function (wire) {
		    if (busyWire !== "" && busyWire === wire) return "running";
		    const st = states[wire];
		    return st === "done" || st === "failed" ? st : "pending";
		  };
		  const doneOf = function (wire) { return stateOf(wire) === "done"; };

		  /** 前置没满足的那些步（空数组 = 可以跑）。 */
		  const missingOf = function (wire) {
		    const pre = Object.prototype.hasOwnProperty.call(RUN_STEP_PREREQ, wire) ? RUN_STEP_PREREQ[wire] : [];
		    return pre.filter(function (w) { return !doneOf(w); });
		  };
		  const missingTitle = function (missing) {
		    const names = missing.map(function (w) {
		      const d = runStepDef(w);
		      return d === null ? w : d.no + " " + d.name;
		    });
		    return "需要先完成 " + names.join("、");
		  };

		  const buildRow = function (wire) {
		    const d = runStepDef(wire);
		    if (d === null) return null;
		    const st = stateOf(wire);
		    const missing = missingOf(wire);
		    const fetchedText = runClockText(fetchedByWire[wire]);
		    const stateText =
		      st === "running" ? "运行中…"
		        : st === "done" ? "完成" + (fetchedText === "" ? "" : " · 取于 " + fetchedText) +
		          (durations[wire] === undefined ? "" : " · " + runDurationText(durations[wire]))
		          : st === "failed" ? "✗ 失败"
		            : wire === "conclude" && missing.length > 0 ? "待 " + missing.map(function (w) { const x = runStepDef(w); return x === null ? w : x.no; }).join("") + " 完成"
		              : "未运行";
		    const actionLabel =
		      st === "running" ? "运行中…"
		        : st === "done" ? "重跑"
		          : st === "failed" ? "重试"
		            : "运行";
		    // 单飞：一步在跑的时候，其它按钮都不可点（后端同一会话只跑一步）
		    let enabled = run !== null && busyWire === "" && !(missing.length > 0 && st === "pending");
		    if (st === "running") enabled = false;
		    if (busyWire !== "" && st !== "running") enabled = false;
		    let disabledTitle = "";
		    if (busyWire !== "") disabledTitle = "正在执行 " + runStepLabel(busyWire) + "…";
		    else if (missing.length > 0) disabledTitle = missingTitle(missing);
		    const failure = failedByWire[wire] || null;
		    return {
		      wire: d.wire,
		      no: d.no,
		      name: d.name,
		      write: d.write,
		      label: d.no + " " + d.name + (d.write ? "（写设备）" : ""),
		      state: st,
		      stateText: stateText,
		      actionLabel: actionLabel,
		      enabled: enabled,
		      disabledTitle: disabledTitle,
		      message: failure === null ? "" : failure.message,
		      code: failure === null ? "" : failure.code,
		    };
		  };

		  const rows = RUN_STEP_DEFS.map(function (d) { return buildRow(d[0]); });
		  const sentryDone = doneOf("sentry");
		  const started = run !== null;
		  return {
		    started: started,
		    // 五步全取过 = 这一屏的事实齐了（结论另算：它是这些数据的纯函数，见报告区）
		    allFetched: started && RUN_STEP_DEFS.every(function (d) { return doneOf(d[0]); }),
		    header: "本次分步" + (started && textOf(run.device) !== "" ? " · " + textOf(run.device) : (src.deviceId !== undefined ? " · " + String(src.deviceId) : "")),
		    rows: rows.filter(function (r) { return r !== null; }),
		    canDiscard: started,
		    // ★ ② 没跑时仍然可以看结论，但要说清后果（#9 取的是设备当前值）
		    sentryNotRun: !sentryDone,
		  };
		}

		/**
		 * 一次「执行一步」的返回 → 展示分类（纯函数）。
		 *
		 * 宿主半边会把上游响应包一层：`{ok, upstreamStatus, response}`；
		 * 上游成功/失败都是 **200**（失败用 `state:"failed"` 表达，见 t28 文件头），
		 * 所以这里先看 `state`，再看 HTTP 码。
		 */
		function stepRunResult(result) {
		  const status = result !== null && result !== undefined && typeof result.status === "number" ? result.status : 0;
		  const body = result !== null && result !== undefined && result.body !== null && result.body !== undefined && typeof result.body === "object" ? result.body : {};
		  const up = body.response !== null && body.response !== undefined && typeof body.response === "object" ? body.response : null;
		  // 宿主半边自己的错误（令牌读不到 / 连不上上游）
		  if (body.error !== null && body.error !== undefined && typeof body.error === "object") {
		    return { ok: false, status: status, code: textOf(body.error.code), message: textOf(body.error.message), missing: [], raw: body };
		  }
		  if (up === null) {
		    return { ok: false, status: status, code: "BAD_RESPONSE", message: "后端没有给出这一步的结果", missing: [], raw: body };
		  }
		  const state = textOf(up.state);
		  const rerun = up.rerun !== null && up.rerun !== undefined && typeof up.rerun === "object" ? up.rerun : null;
		  if (state === "ok" || state === "failed") {
		    return {
		      ok: true,
		      status: status,
		      state: state,
		      step: textOf(up.step),
		      durationMs: Number(up.durationMs),
		      code: textOf(up.code),
		      message: textOf(up.message),
		      done: Array.isArray(up.done) ? up.done.map(function (x) { return textOf(x); }) : [],
		      rerun: rerun,
		      reportId: textOf(up.reportId),
		      raw: up,
		    };
		  }
		  // 409 / 404 / 403 等：**后端原话**照抄（不编诊断）；码只进折叠
		  return {
		    ok: false,
		    status: status,
		    code: textOf(up.error),
		    message: textOf(up.message),
		    missing: Array.isArray(up.missing) ? up.missing.map(function (x) { return textOf(x); }) : [],
		    raw: up,
		  };
		}

		/**
		 * 宿主半边的包装 → 上游原始对象（或一条错误）。
		 * `{ok,status,body:{response:{…}}}`；错误在 `body.error{code,message}` 或上游 `response.error`。
		 */
		function runEnvelope(result) {
		  const status = result !== null && result !== undefined && typeof result.status === "number" ? result.status : 0;
		  const body = result !== null && result !== undefined && result.body !== null && result.body !== undefined && typeof result.body === "object" ? result.body : {};
		  if (body.error !== null && body.error !== undefined && typeof body.error === "object") {
		    return { ok: false, status: status, code: textOf(body.error.code), message: textOf(body.error.message), up: null };
		  }
		  const up = body.response !== null && body.response !== undefined && typeof body.response === "object" ? body.response : null;
		  if (up === null) return { ok: false, status: status, code: "BAD_RESPONSE", message: "后端没有给出结果", up: null };
		  if (typeof up.error === "string" && up.error !== "") {
		    return { ok: false, status: status, code: up.error, message: textOf(up.message), up: up };
		  }
		  return { ok: true, status: status, code: "", message: "", up: up };
		}

		/**
		 * GET/建会话的返回 → 会话快照（`{runId, device, steps, done, failed, reportId}`）；错误原样带出。
		 * ⚠️ 建会话（202）与看状态（200）形状略有不同（`steps` 一个是 wire 数组、一个是对象数组），
		 *    这里都收成"可渲染"的那一种，`stepRunView` 两种都认。
		 */
		function stepRunSnapshot(result) {
		  const env = runEnvelope(result);
		  if (!env.ok) return { ok: false, code: env.code, message: env.message, raw: env.up };
		  const up = env.up;
		  return {
		    ok: true,
		    run: {
		      runId: textOf(up.device),
		      device: textOf(up.device),
		      steps: Array.isArray(up.steps) ? up.steps : [],
		      done: Array.isArray(up.done) ? up.done.map(function (x) { return textOf(x); }) : [],
		      failed: Array.isArray(up.failed) ? up.failed : [],
		      reportId: up.reportId === null || up.reportId === undefined ? "" : textOf(up.reportId),
		    },
		    raw: up,
		  };
		}

		/** @oecm-step-run:end */

		/**
		 * **分步巡检面板**（t30）。
		 *
		 * ⚠️ 每一步都是**同步请求**（后端等这一步做完才回），`components` 真机十几秒 ⇒ 按钮上要能
		 *    看出"正在执行哪一步"，且执行期间其它按钮不可点（后端同一会话只跑一步）。
		 * ⚠️ 每次执行完都 **GET 一次会话快照**（不轮询）：服务端才是权威（重跑清空下游、失败信息都在那）。
		 * ⚠️ 颜色只表达结论：完成用中性（绿只给 PASS/FAIL 判定），失败才是红。
		 */
		function StepRunPanel(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;

		  const [run, setRun] = React.useState(null);
		  const [busy, setBusy] = React.useState("");
		  const [durations, setDurations] = React.useState({});
		  /** `{kind:"step", wire}` | `{kind:"discard"}` —— 需要二次确认的动作 */
		  const [confirm, setConfirm] = React.useState(null);
		  /** 后端原话（或宿主错误）—— 只在"这次动作没成"时出现 */
		  const [error, setError] = React.useState(null);
		  /** 「重跑」/「出结论」的原始返回（技术细节折叠用） */
		  const [lastRaw, setLastRaw] = React.useState(null);

		  const view = stepRunView({
		    run: run,
		    busyWire: busy,
		    durations: durations,
		    deviceId: String(props.deviceId),
		  });

		  // ★ 结论**不是一步**：它是父级那份报告的实时读取结果（每次取数完会自动刷新）。
		  //   这里只把它压缩成一行事实：判定 + 通过/未通过条数 + 依据时刻。
		  const conclusion = conclusionSummary(props.conclusionState);
		  // 形状兜底：缺字段时渲染不炸（白屏的代价远大于少画一条灰字）
		  const missingKinds = conclusion !== null && Array.isArray(conclusion.missing) ? conclusion.missing : [];

		  const refresh = function () {
		    const device = String(props.deviceId);
		    if (device === "") return;
		    callJson(ROUTES.INSPECTION_STEPS + "?device=" + encodeURIComponent(device)).then(function (r) {
		      const out = stepRunSnapshot(r);
		      if (out.ok) {
		        setRun(out.run);
		        setLastRaw(out.raw);
		      } else if (out.code === "unknown_device") {
		        setRun(null);
		        setError({ code: out.code, message: out.message });
		      } else {
		        setError({ code: out.code, message: out.message });
		      }
		    });
		  };

		  // ★ 没有"建会话"这一步：状态就是**设备当前数据**。这里只做一次读。
		  const start = function () {
		    if (busy !== "") return;
		    setConfirm(null);
		    setDurations({});
		    refresh();
		  };

		  // 面板一打开（或换了设备）就读一次：用户看到的是"这台设备现在有什么"。 */
		  React.useEffect(function () {
		    refresh();
		  }, [String(props.deviceId)]);

		  const exec = function (wire, wasDone) {
		    if (busy !== "") return;
		    setConfirm(null);
		    setBusy(wire);
		    callJson(
		      ROUTES.INSPECTION_STEPS + "?device=" + encodeURIComponent(String(props.deviceId)) +
		        "&step=" + encodeURIComponent(wire),
		      { method: "POST" },
		    ).then(function (r) {
		      const out = stepRunResult(r);
		      setLastRaw(out.raw);
		      if (!out.ok) {
		        setError({ code: out.code, message: out.message });
		        if (out.code === "unknown_device") setRun(null);
		        return;
		      }
		      if (Number.isFinite(out.durationMs)) {
		        setDurations(function (d) { const n = Object.assign({}, d); n[wire] = out.durationMs; return n; });
		      }
		      // ★ 只有**重跑**才给"数据有无变化"的提示（首次运行的 rerun 是空效果，写出来会误导）
		      setError(null);
		      // ★ 任何一步取数完成后，结论都可能变（它是当前数据的纯函数）⇒ 报告区跟着刷新
		      if (typeof props.onReportRefresh === "function") props.onReportRefresh();
		      refresh();
		    }).catch(function (e) {
		      setError({ code: "PLUGIN_ROUTE_UNAVAILABLE", message: String(e && e.message ? e.message : e) });
		    }).finally(function () { setBusy(""); });
		  };

		  const discard = function () {
		    setConfirm(null);
		    setBusy("discard");
		    callJson(ROUTES.INSPECTION_STEPS + "?device=" + encodeURIComponent(String(props.deviceId)), { method: "DELETE" }).then(function (r) {
		      const out = stepRunSnapshot(r);
		      if (out.ok) {
		        setRun(null);
		            setDurations({});
		            setError(null);
		        setLastRaw(out.raw);
		      } else {
		        // 会话已经不在（重启/过期）也算"没了"：如实显示后端原话
		        setError({ code: out.code, message: out.message });
		        if (out.code === "unknown_device") setRun(null);
		      }
		    }).finally(function () { setBusy(""); });
		  };

		  // 把"有没有未结束会话 / 怎么放弃"交给外层（切回整轮巡检时要二次确认）
		  if (props.api !== null && props.api !== undefined) {
		    props.api.current = { open: run !== null, discard: discard };
		  }

		  const rowNode = function (row, key) {
		    if (row === null) return null;
		    const confirmHere = confirm !== null && confirm.kind === "step" && confirm.wire === row.wire;
		    const confirmText = row.state === "done"
		      ? "重新取这一步的数据；若数据有变化，依赖它的后续步骤会被清空"
		      : "会给设备下发一次哨兵检测（写操作）";
		    return jsxs("div", {
		      key: key,
		      "data-oecm-spike": "step-run-row",
		      "data-step": row.wire,
		      "data-state": row.state,
		      style: { borderTop: "1px solid " + T.line, padding: "9px 0", display: "grid", gap: "4px" },
		      children: [
		        jsxs("div", {
		          key: "r",
		          style: { display: "flex", alignItems: "center", gap: "10px" },
		          children: [
		            jsx("span", { key: "l", style: { flex: "1 1 auto", minWidth: 0, fontSize: "13px", color: T.ink }, children: row.label }),
		            jsx("span", {
		              key: "s",
		              "data-oecm-spike": "step-run-state",
		              style: { flex: "0 0 auto", fontSize: "12px", color: row.state === "failed" ? T.dangerInk : T.ink2 },
		              children: row.stateText,
		            }),
		            jsx(Button, {
		              key: "b",
		              "data-oecm-spike": "step-run-" + row.wire,
		              variant: row.state === "done" || row.write ? "outline" : "outline",
		              size: "sm",
		              disabled: row.enabled !== true,
		              title: row.disabledTitle === "" ? undefined : row.disabledTitle,
		              onClick: function () {
		                if (row.enabled !== true) return;
		                // 写步骤 & 重跑都要二次确认；其余直接跑
		                const needConfirm = row.write || row.state === "done";
		                if (!needConfirm) { exec(row.wire, row.state === "done"); return; }
		                setConfirm({ kind: "step", wire: row.wire });
		              },
		              children: row.actionLabel,
		            }),
		          ],
		        }),
		        confirmHere
		          ? jsxs("div", {
		            key: "c",
		            "data-oecm-spike": "step-run-confirm",
		            style: { padding: "8px 10px", border: "1px solid " + T.line, borderRadius: "8px", fontSize: "12px", color: T.ink2, display: "grid", gap: "6px" },
		            children: [
		              jsx("div", { key: "t", children: confirmText }),
		              jsxs("span", { key: "b", style: { display: "inline-flex", gap: "8px" }, children: [
		                jsx(Button, { key: "x", "data-oecm-spike": "step-run-confirm-cancel", variant: "outline", size: "sm", onClick: function () { setConfirm(null); }, children: "取消" }),
		                jsx(Button, { key: "y", "data-oecm-spike": "step-run-confirm-ok", variant: "outline", size: "sm", onClick: function () { exec(row.wire, row.state === "done"); }, children: "确认" }),
		              ] }),
		            ],
		          })
		          : null,
		        row.message === ""
		          ? null
		          // 正文只给人话：异常链 / 内部标识 / "为什么拒绝产出"都不进正文（技术细节里另有原始字段）
		          : jsx("div", { key: "m", "data-oecm-spike": "step-run-message", style: { fontSize: "12px", color: T.dangerInk }, children: humanStepError(row.message) }),
		      ],
		    });
		  };

		  return jsxs("section", {
		    "data-oecm-spike": "step-run",
		    "data-step-run-state": view.complete ? "complete" : view.started ? "active" : "idle",
		    className: "oecm-card",
		    children: [
		      jsxs("div", {
		        key: "h",
		        className: "oecm-section-head",
		        children: [
		          jsx("h2", { key: "t", "data-oecm-spike": "step-run-header", className: "oecm-section-title", children: view.header }),
		          jsx(HelpDot, { key: "hd", slot: "help-step-run", text: "分步运行：每一步都可独立跑，直接作用在这台设备的当前数据上；出结论需要 ①③④⑤ 都取过。" }),
		          view.canDiscard
		            ? jsx(Button, {
		              key: "d",
		              "data-oecm-spike": "step-run-discard",
		              variant: "outline",
		              size: "sm",
		              title: "清空这台设备的当前数据（历史记录保留）",
		              onClick: function () { setConfirm({ kind: "discard" }); },
		              children: "清空当前数据",
		            })
		            : null,
		        ],
		      }),
		      jsxs("div", { key: "b", style: { padding: "4px 16px 14px", display: "grid", gap: "6px" }, children: [
		        // ★ 结论**不是一步**：读的是父级那份实时结论（每次取数完自动刷新）
		        conclusion === null
		          ? null
		          : jsxs("div", {
		            key: "c",
		            "data-oecm-spike": "step-run-conclusion",
		            style: { display: "flex", alignItems: "center", gap: "8px", padding: "2px 0 6px", fontSize: "12px", color: T.ink2 },
		            children: [
		              jsx("span", { key: "l", style: { color: T.ink3 }, children: "结论" }),
		              jsx("span", {
		                key: "v",
		                "data-oecm-spike": "step-run-conclusion-text",
		                style: { color: conclusion.fail === 0 ? T.okInk : T.dangerInk, fontWeight: 600 },
		                children: conclusion.text,
		              }),
		              jsx("span", { key: "b", style: { color: T.ink3 }, children: conclusion.basedText }),
		              jsx("span", {
		                key: "m",
		                "data-oecm-spike": "step-run-conclusion-missing",
		                style: { color: T.ink3 },
		                children: missingKinds.length === 0 ? "" : "· 缺 " + missingKinds.join("、"),
		              }),
		              typeof props.onOpenReport === "function"
		                ? jsx(Button, { key: "o", "data-oecm-spike": "step-run-conclusion-open", variant: "outline", size: "sm", onClick: props.onOpenReport, children: "查看完整报告" })
		                : null,
		            ],
		          }),
		        view.started
		          ? null
		          : jsxs("div", { key: "empty", style: { display: "flex", alignItems: "center", gap: "10px", padding: "8px 0", fontSize: "12px", color: T.ink2 }, children: [
		            jsx("span", { key: "t", children: "还没有读到这台设备的数据" }),
		            jsx(Button, {
		              key: "s",
		              "data-oecm-spike": "step-run-start",
		              variant: "outline",
		              size: "sm",
		              disabled: busy !== "",
		              onClick: start,
		              children: "重新读取",
		            }),
		          ] }),
		        view.started ? view.rows.map(function (row) { return rowNode(row, row.wire); }) : null,

		        confirm !== null && confirm.kind === "discard"
		          ? jsxs("div", {
		            key: "disc",
		            "data-oecm-spike": "step-run-discard-confirm",
		            style: { marginTop: "6px", padding: "8px 10px", border: "1px solid " + T.line, borderRadius: "8px", fontSize: "12px", color: T.ink2, display: "grid", gap: "6px" },
		            children: [
		              // 2026-11 裁决：不用"未出结论的步骤数据会被丢弃"这种解释句，
		              // 改用**术语区分**——"临时结果"会被丢弃，"结论"不会。术语本身承担了说明。
		              jsx("div", { key: "t", children: "清空这台设备的当前数据？已取到的数据会被清掉（历史记录与结论不受影响）" }),
		              jsxs("span", { key: "b", style: { display: "inline-flex", gap: "8px" }, children: [
		                jsx(Button, { key: "x", "data-oecm-spike": "step-run-discard-cancel", variant: "outline", size: "sm", onClick: function () { setConfirm(null); }, children: "取消" }),
		                jsx(Button, { key: "y", "data-oecm-spike": "step-run-discard-ok", variant: "outline", size: "sm", onClick: discard, children: "确认放弃" }),
		              ] }),
		            ],
		          })
		          : null,
		        error === null
		          ? null
		          // 正文只给人话（异常链 / 内部标识 / 机制说明都不进正文）
		          : jsx(WizNote, { key: "e", slot: "step-run-error", tone: "danger", children: humanStepError(error.message) }),
		        jsx("details", {
		          key: "tech",
		          "data-oecm-spike": "step-run-tech",
		          className: "oecm-tech",
		          style: { borderTop: "1px solid " + T.line, marginTop: "4px" },
		          children: [
		            jsx("summary", { key: "s", style: { cursor: "pointer", userSelect: "none", padding: "7px 0", fontSize: "12px", color: T.ink3 }, children: "技术细节（后端原始字段）" }),
		            jsxs("div", { key: "b", style: { display: "grid", gap: "6px", padding: "0 0 8px" }, children: [
		              jsx(TechRow, { key: "route", slot: "step-run-tech-route", label: "路由", value: "GET/POST/DELETE oecm/inspection/steps?device=&step=" }),
		              jsx(TechRow, { key: "run", slot: "step-run-tech-run", label: "当前数据", value: run === null ? "（没读到）" : JSON.stringify(run) }),
		              jsx(TechRow, { key: "last", slot: "step-run-tech-last", label: "最近一次响应", value: lastRaw === null ? "（还没有）" : JSON.stringify(lastRaw) }),
		              error === null ? null : jsx(TechRow, { key: "err", slot: "step-run-tech-code", label: "错误码", value: error.code }),
		            ] }),
		          ],
		        }),
		      ] }),
		    ],
		  });
		}

		function DeviceScreen(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  // ★ 能力由**路由器**问一次（所有屏幕共用），这里只用不算
		  const caps = props.caps;
		  const deviceId = String(props.deviceId);
		  const mode = props.mode === "report" ? "report" : "device";
		  const tab = deviceTabOf(props.tab);
		  const canManage = caps.capabilities.indexOf(CAP.DEVICE_MANAGE) >= 0;
		  const canTrigger = caps.capabilities.includes(CAP.TRIGGER);
		  const canRequest = caps.capabilities.includes(CAP.REQUEST);
		  const canDecide = caps.capabilities.includes(CAP.DECIDE);
		  const canDeviceRequest = caps.capabilities.indexOf(CAP.DEVICE_REQUEST) >= 0;
		  /**
		   * 「交叉」页签要不要出现：它打的那条路由要 `device.read`。
		   * ⚠️ 与「管理操作」同一条纪律（`canManage`）：**能力不够就不给入口**，别让用户点进去
		   *    才被后端的 403 拒绝。能力还没取到时按"没有"处理（与本屏其它按钮一致）。
		   */
		  const canReadDevice = caps.capabilities.indexOf(CAP.DEVICE_READ) >= 0;
		  /** 管理动作区里是否**至少有一件事**可做（没有就不给按钮 —— 按钮不骗人）。 */
		  const canManageArea = canManage || canDecide || canDeviceRequest;

		  const [state, setState] = React.useState({ phase: "loading" });
		  const [nonce, setNonce] = React.useState(0);

		  /**
		   * ★ t30：巡检的两种模式 —— `full`（整轮，默认，行为与今天完全一致）｜`steps`（分步）。
		   * ⚠️ 换设备就回到整轮：分步会话是**服务端内存**里的（重启即丢），换一台还留着上一个面板状态
		   *    会让人以为那一步已经跑过了。
		   */
		  const [runMode, setRunMode] = React.useState("full");
		  /** 分步面板暴露给外层的两个能力（切回整轮时要二次确认并真的放弃会话）。 */
		  const stepApi = React.useRef({ open: false, discard: null });
		  /** `true` = 正在问"切回整轮会放弃未完成的分步巡检" */
		  const [switchBackConfirm, setSwitchBackConfirm] = React.useState(false);
		  React.useEffect(function () {
		    setRunMode("full");
		    setSwitchBackConfirm(false);
		    stepApi.current = { open: false, discard: null };
		  }, [String(props.deviceId)]);

		  /**
		   * 这台设备的**只读事实**（身份/信任/凭据）——从设备表里按 id 找那一行。
		   * ⚠️ 只显示后端给的字段；找不到就如实说"设备表里没有这一行"（不猜）。
		   */
		  const [facts, setFacts] = React.useState({ phase: "loading" });
		  /**
		   * 管理动作区（右侧抽屉）：**不是页签**。
		   *
		   * ⚠️ 旧形状里它是四页签中的第四个 —— 于是"看这台设备是什么"的人，
		   *    永远先看见一个与自己无关的"管理"；而"要对它做什么"的人，
		   *    又得先穿过"状态/巡检/交叉管理"三页。两者不是同级的东西。
		   * ⇒ 改成从页头「管理操作」按需打开的抽屉：**可到达、不常驻**，
		   *    打开时页面主体锁滚（同一时刻只有抽屉这一个滚动体）。
		   */
		  const [manageOpen, setManageOpen] = React.useState(false);
		  const [confirmDelete, setConfirmDelete] = React.useState(false);
		  const [deleteNote, setDeleteNote] = React.useState(null);
		  /** ★ t78：撤销信任（宿主半边早就代理了，界面此前没有入口 —— 而向导文案正好指向它） */
		  const [confirmUntrust, setConfirmUntrust] = React.useState(false);
		  const [untrustNote, setUntrustNote] = React.useState(null);

		  const loadFacts = React.useCallback(function () {
		    setFacts({ phase: "loading" });
		    callJson(ROUTES.DEVICES).then(function (r) {
		      if (r.body.error !== undefined) {
		        setFacts({ phase: "error", text: String(r.body.error.message) + "（" + String(r.body.error.code) + "）" });
		        return;
		      }
		      const listRows = parseRequestList((r.body.response ?? {}).devices);
		      const hit = listRows.filter(function (d) { return textOf(d.id) === deviceId; })[0] ?? null;
		      setFacts({ phase: "ok", row: hit });
		    });
		  }, [deviceId]);
		  React.useEffect(function () { loadFacts(); }, [loadFacts]);

		  /** 撤销信任：`DELETE /api/devices/trust?id=` ⇒ 回 `PENDING_TRUST`（不删设备、不删凭据）。 */
		  const doUntrust = function () {
		    setUntrustNote({ tone: "muted", text: "正在撤销信任…" });
		    callJson(ROUTES.DEVICE_UNTRUST + "?id=" + encodeURIComponent(deviceId), { method: "DELETE" }).then(function (r) {
		      const d = describeCall(r);
		      setUntrustNote(d);
		      if (r.ok) { setConfirmUntrust(false); loadFacts(); }
		    });
		  };

		  const doDeleteDevice = function () {
		    setDeleteNote({ tone: "muted", text: "正在删除 " + deviceId + " …" });
		    callJson(ROUTES.DEVICES + "?id=" + encodeURIComponent(deviceId), { method: "DELETE" }).then(function (r) {
		      const d = describeCall(r);
		      setDeleteNote(d);
		      if (r.ok) { setConfirmDelete(false); if (props.onBack) props.onBack(); }
		    });
		  };

		  /** 最近一次动作的结果（触发 / 申请）：**只放后端说过的话**。 */
		  const [action, setAction] = React.useState(null);
		  /** 申请理由（可选，后端上限 200 字；这里只做输入，不做校验 —— 校验是后端的）。 */
		  const [reason, setReason] = React.useState("");
		  /** 待批列表的刷新计数（触发/申请/批准之后都刷一次：那条申请可能就是刚产生的）。 */
		  const [pendingNonce, setPendingNonce] = React.useState(0);
		  /**
		   * ★★ t87：**进度**自己的重取计数 —— 与报告的 `nonce` 分开。
		   *
		   * 报告与进度是两件事：`nonce` 变（刷新报告、批准之后）**不该**动进度；
		   * 而"本页触发成功"**必须**让进度重取。用一个计数器把这条接线写死：
		   * 只有 `doTrigger` 的成功分支会 bump 它。
		   */
		  const [progressToken, setProgressToken] = React.useState(0);

		  /**
		   * ★★ 「静默写错」网在**运行期**的挂点（t71）：每次渲染完之后，把整棵面板的可见文本
		   * 扫一遍。命中 ⇒ 顶部横幅（大声）+ console.error（详情）。
		   *
		   * ⚠️ 用"签名"比对来 setState：没有这一层，命中时会每次渲染都 setState ⇒ 无限循环。
		   * ⚠️ 这一条**只在浏览器里跑**（CI 没有 DOM）⇒ 它是"运行期的网"，
		   *    对应的**静态绊线**在 `test/text-guard.test.mjs`（防 `formatLocal` 退回结构体那个根因）。
		   */
		  const panelRootRef = React.useRef(null);
		  const [silentWrong, setSilentWrong] = React.useState(null);
		  React.useEffect(function () {
		    const root = panelRootRef.current;
		    if (!root) return;
		    const hits = findSilentWrongText(root.textContent);
		    const sig = hits.map(function (h) { return h.token + "@" + String(h.at); }).join("|");
		    if (hits.length > 0) {
		      // 详情进控制台（原样）；DOM 里只放**打码**后的记号，避免横幅自我触发
		      console.error("[oecm-spike] 渲染文本里出现静默写错的记号：", hits);
		    }
		    setSilentWrong(function (prev) {
		      if (hits.length === 0) return prev === null ? prev : null;
		      if (prev !== null && prev.sig === sig) return prev;
		      return { sig: sig, hits: hits };
		    });
		  });

		  const deviceRef = React.useRef(null);

		  /** 「重新巡检」：POST 触发（**会打设备**），成功后顺手刷新一次报告。 */
		  const doTrigger = React.useCallback(function () {
		    // ★ 专属视图里触发的是**选中的那台**（报告按设备取，但触发目标仍只看选中的 id）
		    const device = props.deviceId || deviceRef.current;
		    if (!device) {
		      setAction({ tone: "danger", text: "还不知道设备 id（报告还没取到，先刷新）" });
		      return;
		    }
		    setAction({ tone: "muted", text: "正在触发巡检（会打设备）…" });
		    callJson(ROUTES.TRIGGER, { method: "POST", body: { device: String(device) } }).then(function (r) {
		      setAction(describeCall(r));
		      setPendingNonce(function (n) { return n + 1; });
		      if (r.ok) setNonce(function (n) { return n + 1; });
		      // ★★ t87：触发**成功** ⇒ 同一次交互里让进度重取（失败则不动，免得看起来像在跑）。
		      //    ⚠️ 这里**不能**靠 `nonce`：那是**报告**的计数，与进度不是一件事（t87 的成因）。
		      if (progressRefetchFor(progressEventForTrigger(r.ok))) {
		        setProgressToken(function (n) { return n + 1; });
		      }
		    });
		  }, []);

		  /** 「申请巡检」：POST 申请（不打设备），等待人工批准。 */
		  const doRequest = React.useCallback(function () {
		    // ★ 报告还没取到时（例如这台设备还没有报告）也要知道目标：选中的 id 就是目标。
		    const device = props.deviceId || deviceRef.current;
		    if (!device) {
		      setAction({ tone: "danger", text: "还不知道设备 id（先回到设备清单重新进入这一页）" });
		      return;
		    }
		    const trimmed = reason.trim();
		    setAction({ tone: "muted", text: "正在发起巡检申请…" });
		    const payload = { device: String(device) };
		    if (trimmed !== "") payload.reason = trimmed;
		    callJson(ROUTES.REQUEST, { method: "POST", body: payload }).then(function (r) {
		      setAction(describeCall(r));
		      setPendingNonce(function (n) { return n + 1; });
		      if (r.ok) setReason("");
		    });
		  }, [reason]);

		  /**
		   * 折叠状态：**按 checkId 记**，由面板持有（`<details open>` 是受控的）。
		   *
		   * ★ 为什么要放在这里、而不是放在取数 effect 里：
		   *   "刷新"只改 `nonce` ⇒ 取数 effect 重跑并 `setState(...)`，
		   *   但它**从不碰** `expanded` ⇒ 用户刚展开的项**原样保留**。
		   *   ⚠️ 唯一的重置时机是**设备变了**（`report.device` 与上一次不同）：
		   *      换了设备就是换了一个上下文，沿用上一台的展开集合没有意义
		   *      （同一台设备重跑巡检 —— device 不变 —— **不重置**，这正是用户要的）。
		   *   ⚠️ 「未跑项」也在同一个集合里（它们也是清单里的一行，`checkId` 不会重）。
		   */
		  const [expanded, setExpanded] = React.useState(function () { return new Set(); });
		  /**
		   * 筛选项（设计稿 04）：**只决定哪些行显示**，不动任何计数、不动任何状态。
		   * 与展开集合同一套纪律：刷新保留，换设备重置。
		   */
		  const [filter, setFilter] = React.useState("all");
		  const setOneOpen = React.useCallback(function (checkId, open) {
		    setExpanded(function (prev) {
		      const next = new Set(prev);
		      if (open) next.add(checkId);
		      else next.delete(checkId);
		      return next;
		    });
		  }, []);

		  React.useEffect(() => {
		    let alive = true;
		    setState({ phase: "loading" });
		    // ★★ 按设备取报告：契约是 `?id=<deviceId>`。以前这里取的是"最近收到的一份"，
		    //    于是设备页会把别台设备的报告当成这一台的（改版前要靠一句"不是本台"的提示兜底）。
		    fetch(ROUTE + "?id=" + encodeURIComponent(deviceId), { headers: { accept: "application/json" } })
		      .then(async (res) => {
		        let body = null;
		        try {
		          body = await res.json();
		        } catch (e) {
		          body = null;
		        }
		        if (!alive) return;
		        if (body === null) {
		          setState({ phase: "error", error: { code: "UPSTREAM_ERROR", message: "本插件的宿主路由没有返回 JSON", detail: "HTTP " + String(res.status) } });
		        } else if (body.ok === true) {
		          // ⚠️ 只在**换了设备**时清空折叠状态与筛选项（见 expanded 的注释）；同设备重跑不清。
		          const device = body.report ? String(body.report.device) : null;
		          if (deviceRef.current !== null && device !== deviceRef.current) {
		            setExpanded(new Set());
		            setFilter("all");
		          }
		          deviceRef.current = device;
		          setState({ phase: "ok", envelope: body });
		        } else {
		          setState({ phase: "error", error: body.error ?? { code: "UPSTREAM_ERROR", message: "未知错误形状", detail: JSON.stringify(body).slice(0, 200) } });
		        }
		      })
		      .catch((e) => {
		        if (!alive) return;
		        // ⚠️ 这是"连本插件的宿主路由都失败"（插件没挂上/宿主没起来），
		        //    与"宿主连不上 OECM"是**两层**，故给不同的 code。
		        setState({ phase: "error", error: { code: "PLUGIN_ROUTE_UNAVAILABLE", message: "连本插件的宿主路由失败（插件可能没挂载）", detail: String(e.message ?? e) } });
		      });
		    return () => {
		      alive = false;
		    };
		  }, [nonce, deviceId]);

		  // 抽屉打开时按 Esc 关闭（与点击遮罩关闭同一条出口）
		  React.useEffect(function () {
		    if (!manageOpen) return undefined;
		    const onKey = function (e) {
		      if (e.key === "Escape") setManageOpen(false);
		    };
		    window.addEventListener("keydown", onKey);
		    return function () { window.removeEventListener("keydown", onKey); };
		  }, [manageOpen]);

		  // ── 报告数据（摘要与完整报告用的是**同一次取数**）──────────────────────
		  const rawRep = state.phase === "ok" ? (state.envelope.report ?? {}) : null;
		  const rawRepDevice = rawRep === null ? "" : textOf(rawRep.device);
		  /**
		   * ★★ 报告**只能是这台设备的**。
		   *
		   * 改版前取的是"最近收到的一份" ⇒ 别台设备的报告会出现在这台设备的页面上，
		   * 只能靠一句"不是本台"的警告兜底。现在查询带上了设备 id（宿主半边也会把"设备不符"
		   * 报成错误）—— 这里再挡一道：**宁可显示"还没有报告"，也不冒充**。
		   */
		  const rep = rawRep !== null && rawRepDevice !== "" && rawRepDevice !== deviceId ? null : rawRep;
		  const repDevice = rep === null ? "" : textOf(rep.device);
		  const repReceived = rep === null ? "" : textOf(rep.receivedAt);
		  const noReport = state.phase === "error" && state.error !== undefined && state.error !== null && state.error.code === "NO_REPORT";
		  /**
		   * 按**后端报出来的 status** 逐个数（不是重算判据）：这些数字只用于摘要里的
		   * "哪一项有 FAIL / 其余状态各多少条"，判定仍然只属于报告里每一条结果自己。
		   */
		  const statusCount = {};
		  if (rep !== null) {
		    for (const e of (rep.reports ?? [])) {
		      for (const r of (e.results ?? [])) statusCount[r.status] = (statusCount[r.status] ?? 0) + 1;
		    }
		  }
		  const failCount = statusCount.FAIL ?? 0;
		  const failItems = rep === null
		    ? []
		    : (rep.reports ?? []).map(function (e) {
		      const rs = (e.results ?? []).filter(function (r) { return r.status === "FAIL"; });
		      return { entry: e, count: rs.length };
		    }).filter(function (x) { return x.count > 0; });
		  const otherStatuses = orderedStatuses(statusCount).filter(function (k) { return k !== "FAIL"; });
		  const notRunCount = rep === null ? 0 : (rep.notRun ?? []).length;
		  /** 摘要里"没有报告"那一句：空态、加载中、与真正的取数失败要分得开。 */
		  const noReportSummary = state.phase === "loading"
		    ? "正在取这台设备的巡检报告…"
		    : noReport
		      // 与上方卡片标题重复（真渲染时同一屏出现两次），删。
		      ? ""
		      : "取不到这台设备的巡检报告 —— 完整报告页里会显示后端的原话。";

		  // ── 「设备」页签：结论摘要（未通过在最前）＋ 关键事实 ────────────────────
		  // ★ 没有报告时**不摆 "FAIL 0"**：那个 0 不是"本次没有未通过"，而是"没有可判的东西"。
		  //   空态就说空态；有报告时 FAIL 块照旧在**结构上**排第一（即使 0 条）。
		  const verdictFail = rep === null
		    ? jsx("div", { "data-oecm-spike": "page-verdict-fail", className: "oecm-muted", children: noReportSummary })
		    : jsxs("div", {
		      key: "fail",
		      "data-oecm-spike": "page-verdict-fail",
		      className: "oecm-fail-first",
		      children: [
		        jsxs("div", { key: "h", className: "oecm-fail-head", children: [
		          // ★ 标题说的是**事实**，不是"通过/未通过"的判决：
		          //   0 条 FAIL 时写"没有未通过"（并在有未跑项时点出来），
		          //   因为"通过"是一个需要数据齐全才敢下的结论（见 notRunCount）。
		          jsx("span", {
		            key: "t",
		            style: { fontSize: "13px", fontWeight: 620 },
		            children: failCount > 0
		              ? "未通过"
		              : (notRunCount > 0 ? "没有未通过（有 " + String(notRunCount) + " 项未跑）" : "没有未通过"),
		          }),
		          jsx(Pill, {
		            key: "c",
		            slot: "page-verdict-count",
		            tone: failCount > 0 ? "danger" : "ok",
		            title: failCount > 0
		              ? "本次报告里 status=FAIL 的结果条数（后端的状态名原样，未重算）"
		              : "本次报告里 status=FAIL 的结果条数为 0；括号里是通过的条数",
		            children: failCount > 0
		              ? "FAIL " + String(failCount)
		              : "FAIL 0 · PASS " + String(statusCount.PASS ?? 0),
		          }),
		        ] }),
		        failItems.length === 0
		          ? jsx("div", { key: "0", className: "oecm-muted", children: "这份报告里没有 FAIL 结果。" })
		          : jsx("div", { key: "l", className: "oecm-fail-list", children:
		            failItems.map(function (x) {
		              return jsxs("div", {
		                key: "f-" + String(x.entry.checkId),
		                "data-oecm-spike": "page-verdict-fail-item",
		                "data-check-id": String(x.entry.checkId),
		                className: "oecm-fail-item",
		                children: [
		                  jsx("span", { key: "id", className: "oecm-check-id", children: "#" + String(x.entry.checkId) }),
		                  jsx("span", { key: "n", className: "oecm-fail-name", children: textOf(x.entry.name) }),
		                  jsx(Pill, {
		                    key: "p",
		                    tone: "danger",
		                    title: (STATUS_STYLE.FAIL ?? {}).short ?? "不满足判据",
		                    children: "FAIL " + String(x.count),
		                  }),
		                ],
		              });
		            }) }),
		      ],
		    });

		  // ⚠️ 没有报告时**不渲染这一块**：标题下空着（真渲染截图里就是一个空盒子，看起来像坏了）。
		  //    "没有内容"应当由「没有这一块」表达，而不是由一句话解释。
		  const verdictRest = rep === null ? null : jsxs("section", {
		    key: "rest",
		    "data-oecm-spike": "page-verdict-rest",
		    className: "oecm-card",
		    children: [
		      jsxs("div", { key: "h", className: "oecm-section-head", children: [
		        jsx("h2", { key: "t", className: "oecm-section-title", children: "其余结果" }),
		      ] }),
		      rep === null
		        ? jsx("div", { key: "0", className: "oecm-muted", children: noReportSummary })
		        : otherStatuses.length === 0
		        ? jsx("div", { key: "0", className: "oecm-muted", children: "这份报告里没有未通过以外的结果。" })
		        : jsx("div", { key: "p", className: "oecm-pill-row", children:
		          otherStatuses.map(function (k) {
		            const st = statusStyle(k);
		            return jsx(Pill, {
		              key: k,
		              tone: st.tone,
		              title: String(statusCount[k]) + " 条 · " + st.short,
		              children: String(k) + " " + String(statusCount[k]),
		            });
		          }) }),
		      rep === null
		        ? null
		        : jsx("div", { key: "n", className: "oecm-muted", style: { marginTop: "8px" }, children:
		          "本次未跑 " + String(notRunCount) + " 项（原因与责任人见「巡检」页签的未跑区）。" }),
		    ],
		  });

		  const factsHead = jsxs("div", { key: "h", className: "oecm-section-head", children: [
		    jsx("h2", { key: "t", className: "oecm-section-title", children: "关键事实" }),
		  ] });

		  const factsBody = jsxs("section", {
		    key: "facts",
		    "data-oecm-spike": "device-facts",
		    "data-device-id": deviceId,
		    "data-facts-phase": facts.phase,
		    className: "oecm-card",
		    children: [
		      factsHead,
		      facts.phase === "ok" && facts.row === null
		        ? jsx("div", { key: "n", "data-oecm-spike": "device-facts-missing", className: "oecm-muted", children: "设备表里没有这一行（它可能刚被删除）。" })
		        : null,
		      facts.phase === "ok" && facts.row !== null
		        ? jsxs("div", { key: "r", style: FACT_GRID, children: [
		          // ★ 与设备列表屏同一条纪律：**正文用中文标签，原始枚举值收进折叠**
		          //   （`trust=CONFIRMED` 那种原值在下面那个 details 里，随时能对上）
		          jsx("div", { key: "k1", style: FACT_KEY, children: "对端身份" }),
		          jsx("div", { key: "v1", children: jsx(Pill, {
		            slot: "device-trust",
		            tone: textOf(facts.row.trust) === "CONFIRMED" ? "ok" : "warn",
		            children: textOf(facts.row.trust) === "CONFIRMED" ? "已确认信任" : "待确认信任",
		          }) }),
		          jsx("div", { key: "k2", style: FACT_KEY, children: "凭据" }),
		          jsx("div", { key: "v2", children: jsx(Pill, {
		            slot: "device-credential",
		            tone: textOf(facts.row.credential) === "PRESENT" ? "ok" : "neutral",
		            children: textOf(facts.row.credential) === "PRESENT" ? "已配置" : "缺失",
		          }) }),
		          jsx("div", { key: "k3", style: FACT_KEY, children: "地址" }),
		          jsx("div", { key: "v3", style: { fontFamily: T.mono, fontVariantNumeric: "tabular-nums" }, children: textOf(facts.row.host) + (textOf(facts.row.port) === "" ? "" : ":" + textOf(facts.row.port)) }),
		          textOf(facts.row.fingerprint) === "" ? null : jsx("div", { key: "k4", style: FACT_KEY, children: "指纹" }),
		          textOf(facts.row.fingerprint) === "" ? null : jsx("div", { key: "v4", style: { fontFamily: T.mono, wordBreak: "break-all", fontSize: "11.5px" }, children: textOf(facts.row.fingerprint) + (textOf(facts.row.confirmedAt) === "" ? "" : "（确认于 " + textOf(facts.row.confirmedAt) + "）") }),
		          // ⚠️ 拿不到就如实说"未知"（§9.1 的纪律：不替后端推断型号）
		          // ⚠️ 前一句是**条件性**的（只在没确认信任锚时成立）—— 常驻显示等于
		          //    对着一台已确认的设备讲一件不适用的事，纯噪声。
		          // ⚠️ 下面这句「界面上永远看不到口令，后端也不回显。」已删（用户："这不是在说废话吗"）——
		          //    界面上根本没有口令输入框，等于把用户看得见的事实又复述一遍。
		          //    「未确认信任锚」那半句是**条件性**的、真的会发生，保留。
		          jsx("div", { key: "note", style: { gridColumn: "1 / -1", color: T.ink3, fontSize: "11.5px", marginTop: "2px" }, children:
		            textOf(facts.row.trust) === "CONFIRMED"
		              ? ""
		              : "未确认信任锚：触发巡检会被后端拒绝（409，后端会说明原因）。" }),
		        ] })
		        : null,
		      facts.phase === "error"
		        ? jsx("div", { key: "e", "data-oecm-spike": "device-facts-error", style: { color: T.dangerInk }, children: "取设备表失败：" + String(facts.text) })
		        : null,
		    ],
		  });

		  // ★ 技术细节折叠：**内部标识符只在点开之后出现**（与设备列表屏同一条纪律）。
		  //   改版前这条能力串摆在正文第一行、`trust=CONFIRMED` 那行也散在正文里 ——
		  //   它们是排障才看的东西，而首屏最贵的位置该留给"这台设备怎么了"。
		  //   ⚠️ 一个都没删：点开就是**后端原值**，随时能对上。
		  // ⚠️ 变量名刻意不叫 `techFold`：那个名字是**设备清单**那张"内部标识符只许在折叠里"的
		  //    网用来夹区间的终点锚点（`const techFold = jsxs(...)`）。同名会让锚点指到本屏。
		  const deviceTechFold = jsxs("details", {
		    key: "tech",
		    "data-oecm-spike": "tech-details",
		    className: "oecm-details oecm-tech",
		    children: [
		      jsx("summary", {
		        key: "s",
		        className: "oecm-details-summary",
		        children: "技术细节（后端原始字段）",
		      }),
		      jsxs("div", {
		        key: "b",
		        style: { padding: "0 14px 12px", display: "grid", gap: "7px" },
		        children: [
		          // ⚠️ 能力信息**如实显示**（含"取不到"这一种）：按钮为什么多/少，用户能自己看见原因 ——
		          //    ★ 但它是**排障**才看的东西（一串 wire 名），故收进折叠：正文里不占位置。
		          jsx("div", {
		            key: "cap",
		            "data-oecm-spike": "capabilities",
		            "data-cap-count": String(caps.capabilities.length),
		            style: { fontSize: "11.5px", color: T.ink3, fontFamily: T.mono, wordBreak: "break-all" },
		            children: caps.phase === "ok"
		              ? "本令牌能力（后端判定）：" + caps.capabilities.join(" · ") + "（来源 " + String(caps.source) + " · " + String(caps.userId) + "）"
		              : caps.phase === "loading"
		                ? "正在读取本令牌的能力…"
		                : "取不到本令牌的能力（" + String(caps.text) + "）⇒ 触发类按钮一律不显示",
		          }),
		          // 设备表那一行的**原始值**：正文里是中文标签，这里是可以对账的原值
		          facts.phase === "ok" && facts.row !== null
		            ? jsx("div", { key: "raw", style: { fontSize: "11.5px", color: T.ink3, fontFamily: T.mono, wordBreak: "break-all" }, children:
		              "id=" + textOf(facts.row.id) + " · trust=" + textOf(facts.row.trust) + " · credential=" + textOf(facts.row.credential) })
		            : null,
		          // ★ 报告来源：**按设备取**（`?id=`）—— 排障时能与宿主半边的日志对上。
		          jsx("div", {
		            key: "rs",
		            "data-oecm-spike": "page-tech-report-source",
		            style: { fontSize: "11.5px", color: T.ink3, fontFamily: T.mono, wordBreak: "break-all" },
		            children: "GET oecm/inspection-report?id=" + deviceId + "（宿主半边带 Bearer 打后端）",
		          }),
		        ],
		      }),
		    ],
		  });

		  const silentWrongBanner = silentWrong
		    ? jsx("div", {
		        key: "sw",
		        "data-oecm-spike": "silent-wrong",
		        "data-silent-wrong-count": String(silentWrong.hits.length),
		        style: {
		          marginBottom: "12px",
		          padding: "8px 10px",
		          borderRadius: "6px",
		          border: "1px solid " + T.danger,
		          color: T.dangerInk,
		          fontSize: "12px",
		        },
		        children:
		          "⚠️ 面板渲染文本里出现了静默写错的记号（" + String(silentWrong.hits.length) + " 处）：" +
		          silentWrong.hits.map(function (h) { return maskToken(h.token); }).join("、") +
		          " —— 详情见浏览器控制台（console.error）。",
		      })
		    : null;

		  const actionNote = action
		    ? jsx("div", {
		        key: "act",
		        "data-oecm-spike": "action-note",
		        "data-action-tone": action.tone,
		        style: { fontSize: "12px", marginBottom: "12px", color: action.tone === "danger" ? T.dangerInk : T.ink2 },
		        children: action.text,
		      })
		    : null;

		  // 申请理由（只在 Agent 形态显示；**可选**，校验由后端做）
		  const reasonInput = !canTrigger && canRequest
		    ? jsx("div", { key: "why", style: { marginBottom: "12px" }, children:
		      jsx("input", {
		        "data-oecm-spike": "request-reason",
		        type: "text",
		        value: reason,
		        placeholder: "申请理由（可选，后端上限 200 字）",
		        onChange: function (e) { setReason(e.target.value); },
		        style: { width: "100%", boxSizing: "border-box", padding: "6px 8px", fontSize: "12px", borderRadius: "6px", border: "1px solid " + T.line, background: T.surface, color: T.ink },
		      }) })
		    : null;

		  const reportPane = jsx(ReportPane, {
		    key: "report",
		    state: state,
		    deviceId: deviceId,
		    filter: filter,
		    onFilter: setFilter,
		    expanded: expanded,
		    onToggle: setOneOpen,
		    onSetExpanded: setExpanded,
		    // 空态里的「去跑一次」：只有真的能触发时才给按钮（否则按钮会骗人）。
		    onRunInspection: canTrigger ? doTrigger : (canRequest ? doRequest : null),
		    runLabel: canTrigger ? "去跑一次" : "申请巡检",
		  });

		  const tabsBar = jsxs("div", {
		    key: "tabs",
		    "data-oecm-spike": "tabs",
		    role: "tablist",
		    className: "oecm-tabbar",
		    children: [["device", "设备"], ["inspection", "巡检"]]
		      // ★「交叉」只在令牌有 `device.read` 时出现（它打的路由要那条能力；见 canReadDevice）。
		      .concat(canReadDevice ? [["cross", "交叉"]] : [])
		      .map(function (pair) {
		        const on = tab === pair[0];
		        return jsx("button", {
		          key: pair[0],
		          type: "button",
		          role: "tab",
		          "aria-selected": on ? "true" : "false",
		          // 「巡检」页签沿用旧钩子（那个元素还在）；「设备」「交叉」是本版新钩子 ⇒ 用 page- 前缀
		          // （量测/测试按它切片时不会命中旧实现里的四个页签）。
		          "data-oecm-spike": pair[0] === "inspection" ? "tab-inspection" : pair[0] === "cross" ? "page-tab-cross" : "page-tab-device",
		          "data-active": on ? "true" : "false",
		          className: "oecm-tab",
		          onClick: function () { props.onTab(pair[0]); },
		          children: pair[1],
		        });
		      }),
		  });

		  // ── 设备页的「设备」页签：结论摘要（FAIL 在最前）→ 其余结果 + 关键事实 → 技术细节 ──
		  const deviceTab = mode !== "device" || tab !== "device" ? null : jsxs("div", {
		    key: "devtab",
		    "data-oecm-spike": "page-device",
		    className: "oecm-stack",
		    children: [
		      jsxs("section", {
		        key: "verdict",
		        "data-oecm-spike": "page-verdict",
		        "data-verdict-phase": state.phase,
		        "data-fail-count": String(failCount),
		        className: "oecm-card",
		        children: [
		          jsxs("div", { key: "h", className: "oecm-section-head", children: [
		            jsx("h2", { key: "t", className: "oecm-section-title", children: "巡检结论" }),
		            jsx("span", { key: "s", className: "oecm-page-sub", children:
		              rep === null
		                ? (state.phase === "loading" ? "正在取这台设备的巡检报告…" : "这台设备还没有巡检报告")
		                : "设备 " + repDevice + (repReceived === "" ? "" : " · OECM 收到 " + formatLocal(repReceived)) }),
		            jsx("div", { key: "sp", style: { flex: 1 } }),
		            jsx(Button, {
		              key: "r",
		              "data-oecm-spike": "nav-report",
		              variant: "outline",
		              size: "sm",
		              title: "打开完整报告页：计数条、筛选项与逐项判据",
		              onClick: props.onOpenReport,
		              children: "查看完整报告",
		            }),
		          ] }),
		          // ★ 还没采到的数据：灰条列出类别 —— "采了什么、还差什么"要一眼看得出来，
		          //   而不是等用户自己数分步巡检里哪几步没跑。
		          (Array.isArray(rep !== null && rep.missing) && rep.missing.length > 0)
		            ? jsxs("div", {
		              key: "miss",
		              "data-oecm-spike": "verdict-missing",
		              style: { display: "flex", flexWrap: "wrap", alignItems: "center", gap: "6px", padding: "0 16px 10px", fontSize: "12px", color: T.ink3 },
		              children: [
		                jsx("span", { key: "l", children: "还没采到" }),
		                jsxs("span", {
		                  key: "v",
		                  style: { padding: "1px 8px", borderRadius: "999px", border: "1px dashed " + T.line, color: T.ink3 },
		                  children: [rep.missing.map(function (k) { return dataKindLabel(k); }).join("、")],
		                }),
		              ],
		            })
		            : null,
		          // FAIL 块在**结构上**排第一（不靠颜色）：即使 0 条，它也占据第一块，
		          // 让"这台设备要不要我现在处理"在第一屏就有答案。
		          verdictFail,
		        ],
		      }),
		      jsxs("div", { key: "g", className: "oecm-grid-2", "data-oecm-spike": "page-grid-2", children: [
		        verdictRest,
		        factsBody,
		      ] }),
		      deviceTechFold,
		    ],
		  });

		  /** 模式切换（分段控件：两个选项同宽）。 */
		  const runModeSwitch = jsxs("div", {
		    key: "runmode",
		    "data-oecm-spike": "run-mode",
		    "data-run-mode": runMode,
		    role: "radiogroup",
		    "aria-label": "巡检方式",
		    style: { display: "grid", gridTemplateColumns: "1fr 1fr", gap: "6px" },
		    children: [
		      jsx(Button, {
		        key: "full",
		        "data-oecm-spike": "run-mode-full",
		        variant: runMode === "full" ? "primary" : "outline",
		        size: "sm",
		        onClick: function () {
		          if (runMode === "full") return;
		          // ★ 有未结束的分步会话 ⇒ 二次确认（切换会放弃它）
		          if (stepApi.current !== null && stepApi.current.open === true) { setSwitchBackConfirm(true); return; }
		          setRunMode("full");
		        },
		        children: "整轮巡检",
		      }),
		      jsx(Button, {
		        key: "steps",
		        "data-oecm-spike": "run-mode-steps",
		        variant: runMode === "steps" ? "primary" : "outline",
		        size: "sm",
		        onClick: function () {
		          setSwitchBackConfirm(false);
		          setRunMode("steps");
		        },
		        children: "分步巡检",
		      }),
		    ],
		  });

		  const switchBackBox = switchBackConfirm
		    ? jsxs("div", {
		      key: "sw",
		      "data-oecm-spike": "run-mode-switch-back-confirm",
		      style: { padding: "8px 10px", border: "1px solid " + T.line, borderRadius: "8px", fontSize: "12px", color: T.ink2, display: "grid", gap: "6px" },
		      children: [
		        jsx("div", { key: "t", children: "有未完成的分步巡检，切换会放弃它" }),
		        jsxs("span", { key: "b", style: { display: "inline-flex", gap: "8px" }, children: [
		          jsx(Button, { key: "x", "data-oecm-spike": "run-mode-switch-back-cancel", variant: "outline", size: "sm", onClick: function () { setSwitchBackConfirm(false); }, children: "取消" }),
		          jsx(Button, {
		            key: "y",
		            "data-oecm-spike": "run-mode-switch-back-ok",
		            variant: "outline",
		            size: "sm",
		            onClick: function () {
		              if (stepApi.current !== null && typeof stepApi.current.discard === "function") stepApi.current.discard();
		              setSwitchBackConfirm(false);
		              setRunMode("full");
		            },
		            children: "确认切换",
		          }),
		        ] }),
		      ],
		    })
		    : null;

		  const inspectionTab = mode !== "device" || tab !== "inspection" ? null : jsxs("div", {
		    key: "inspectiontab",
		    "data-oecm-spike": "page-inspection",
		    className: "oecm-stack",
		    children: [
		      runModeSwitch,
		      switchBackBox,
		      runMode === "steps"
		        ? jsx(StepRunPanel, {
		          key: "steprun",
		          deviceId: props.deviceId,
		          api: stepApi,
		          // 结论是当前数据的实时读取结果：父级这份 state 变了，结论行就跟着变
		          conclusionState: state,
		          onOpenReport: typeof props.onOpenReport === "function" ? props.onOpenReport : null,
		          onReportRefresh: function () { setNonce(function (n) { return n + 1; }); },
		        })
		        : null,
		      reportPane,
		    ],
		  });

		  /**
		   * 进度区**只在「巡检」页签里显示**，但**不随页签卸载**：
		   * 轮询要继续跑，跑完那个 `onSettled` 才会把报告重取一次
		   * （否则从「设备」页签点「重新巡检」，报告永远不会自己出来）。
		   * ⚠️ 与旧版同一条接线（`refetchToken: progressToken`）—— 只换了它挂在哪一层。
		   */
		  // ★ t30：分步模式下整轮的进度条让位（两种进度同屏会让人分不清"哪个在跑"）。
		  const progressWrap = mode !== "device" || runMode !== "full" ? null : jsx("div", {
		    key: "pw",
		    "data-oecm-spike": "progress-wrap",
		    style: { display: tab === "inspection" ? "block" : "none" },
		    children: jsx(ProgressBlock, {
		      key: "pg",
		      deviceId: props.deviceId,
		      refetchToken: progressToken,
		      // 跑完 ⇒ 报告这时才在 OECM 里生成 ⇒ 让本屏重取一次（见 ProgressBlock 里的说明）
		      onSettled: function () { setNonce(function (n) { return n + 1; }); },
		    }),
		  });

		  /**
		   * 「交叉」页签。
		   *
		   * ⚠️ **只在打开这个页签时挂载**（切走就卸载）：后端那条路由是"打开页面读一次设备"的
		   *    语义，一次一条 NETCONF 会话 ⇒ 不做常驻轮询，也不在后台偷偷读。
		   */
		  const crossTab = mode !== "device" || tab !== "cross" || !canReadDevice ? null : jsx("div", {
		    key: "crosstab",
		    "data-oecm-spike": "page-cross-wrap",
		    className: "oecm-stack",
		    children: jsx(CrossLinksTab, { key: "xl", deviceId: deviceId }),
		  });

		  // ── 报告页：完整报告自己占一页（不再被页头 + 页签压在一个矮视口里）────────
		  //    ⚠️ 页头只写"设备 X"；报告自己的元信息（巡检开始 / OECM 收到 / 本页取数）与
		  //       「N 个检查项」都在阶段 4 的正文里，这里不另起一行数字 —— 两处'检查项数'口径
		  //       不同（一份报告里"有结果的项"与"含未跑的项"不是一个数），并排会被读成矛盾。
		  const reportPage = mode !== "report" ? null : jsx("div", {
		    key: "reportpage",
		    "data-oecm-spike": "page-report",
		    className: "oecm-stack",
		    children: [reportPane],
		  });

		  const isReport = mode === "report";

		  const head = isReport
		    ? jsxs("header", {
		        key: "head",
		        "data-oecm-spike": "header",
		        className: "oecm-page-head",
		        children: [
		          jsx(Button, {
		            key: "b",
		            "data-oecm-spike": "nav-back-device",
		            variant: "outline",
		            size: "md",
		            onClick: props.onBack,
		            children: "← 返回设备",
		          }),
		          jsxs("div", { key: "m", className: "oecm-head-main", children: [
		            jsx("h1", { key: "t", "data-oecm-spike": "title", className: "oecm-page-title", children: "巡检报告" }),
		            jsx("span", { key: "s", className: "oecm-page-sub", children: "设备 " + deviceId }),
		          ] }),
		          jsx("div", { key: "a", className: "oecm-page-actions oecm-actions", children:
		            jsx(Button, {
		              key: "f",
		              "data-oecm-spike": "refresh",
		              variant: "outline",
		              size: "md",
		              title: "重新取一次这台设备的巡检报告（只读，不打设备）",
		              onClick: function () { setNonce(function (n) { return n + 1; }); },
		              children: "刷新(只读)",
		            }) }),
		        ],
		      })
		    : jsxs("header", {
		        key: "head",
		        "data-oecm-spike": "header",
		        className: "oecm-page-head",
		        children: [
		          jsx(Button, {
		            key: "b",
		            "data-oecm-spike": "back",
		            variant: "outline",
		            size: "md",
		            onClick: props.onBack,
		            children: "← 设备清单",
		          }),
		          jsxs("div", { key: "m", className: "oecm-head-main", children: [
		            jsx("h1", { key: "t", "data-oecm-spike": "title", className: "oecm-page-title", children: deviceId }),
		            jsx("span", { key: "s", className: "oecm-page-sub", children: "光交叉设备" }),
		          ] }),
		          jsxs("div", { key: "a", className: "oecm-page-actions oecm-actions", children: [
		            // ① 「刷新」：**只重新取一次**这台设备的巡检报告（GET，不打设备）。
		            //    旧名字叫「重新取一次」—— 它会让人以为"这个按钮打了设备"，故改名（t69）。
		            jsx(Button, {
		              key: "f",
		              "data-oecm-spike": "refresh",
		              variant: "outline",
		              size: "md",
		              title: "重新取一次这台设备的巡检报告（只读，不打设备）",
		              onClick: function () { setNonce(function (n) { return n + 1; }); },
		              children: "刷新(只读)",
		            }),
		            // ② 「重新巡检」：**只有**令牌带 inspection.trigger 时才出现（按钮不骗人）。
		            //    ★ t30：分步模式下它让位给分步面板（两种触发方式同屏，谁在跑就分不清了）。
		            canTrigger && runMode === "full"
		              ? jsx(Button, {
		                  key: "t",
		                  "data-oecm-spike": "trigger",
		                  variant: "outline",
		                  size: "md",
		                  title: "触发一次真巡检（会打设备；后端按 inspection.trigger 判定）",
		                  onClick: doTrigger,
		                  children: "重新巡检",
		                })
		              : null,
		            // ③ 「申请巡检」：只有申请能力（没有触发能力）时出现 —— Agent 形态。
		            !canTrigger && canRequest && runMode === "full"
		              ? jsx(Button, {
		                  key: "q",
		                  "data-oecm-spike": "request",
		                  variant: "outline",
		                  size: "md",
		                  title: "发起一条巡检申请，由人工批准后才执行（不打设备）",
		                  onClick: doRequest,
		                  children: "申请巡检",
		                })
		              : null,
		            // ④ 「等待人工批准」是**状态**，不是按钮（t63：Agent 只能申请，批准必须由人做）。
		            !canTrigger && canRequest
		              ? jsx("span", {
		                  key: "w",
		                  "data-oecm-spike": "waiting-approval",
		                  style: { fontSize: "12px", color: T.ink3 },
		                  children: "等待人工批准（申请不执行任何动作）",
		                })
		              : null,
		            // ⑤ 「管理操作」：动作区入口（**不是页签**）。没有可做的事就不显示。
		            canManageArea
		              ? jsx(Button, {
		                  key: "m",
		                  "data-oecm-spike": "nav-manage",
		                  variant: "outline",
		                  size: "md",
		                  title: "打开管理操作：待批申请、变更申请与危险操作",
		                  onClick: function () { setManageOpen(true); },
		                  children: "管理操作",
		                })
		              : null,
		          ] }),
		        ],
		      });

		  const pageBodyClass = "oecm-page-body" + (manageOpen ? " oecm-page-body--locked" : "");

		  // ── 管理抽屉（右侧 sheet）：待批 / 变更 / 危险区 ─────────────────────────
		  const manageSheet = !manageOpen ? null : jsxs("div", {
		    key: "sheet",
		    className: "oecm-scrim",
		    "data-oecm-spike": "sheet-scrim",
		    onClick: function (e) { if (e.target === e.currentTarget) setManageOpen(false); },
		    children: jsxs("aside", {
		      className: "oecm-sheet",
		      "data-oecm-spike": "sheet-manage",
		      role: "dialog",
		      "aria-modal": "true",
		      "aria-label": "管理操作",
		      onClick: function (e) { e.stopPropagation(); },
		      children: [
		        jsxs("header", { key: "h", className: "oecm-sheet-head", children: [
		          jsx(Button, {
		            key: "b",
		            "data-oecm-spike": "sheet-back",
		            variant: "outline",
		            size: "sm",
		            onClick: function () { setManageOpen(false); },
		            children: "← 返回设备",
		          }),
		          jsx("h2", { key: "t", className: "oecm-sheet-title", children: "管理操作" }),
		        ] }),
		        jsxs("div", { key: "b", className: "oecm-sheet-body", "data-oecm-spike": "sheet-body", children: [
		          // 待批区块：**只对能批准的人显示**（approval.decide）
		          canDecide
		            ? jsx(PendingApprovals, { key: "p", nonce: pendingNonce, onDecided: function () { setNonce(function (n) { return n + 1; }); } })
		            : null,
		          // ★ t75：第二类待批（设备变更申请）——同一个工作台，条目按 kind 区分
		          canDecide
		            ? jsx(DeviceRequestsBlock, { key: "dr", nonce: pendingNonce })
		            : null,
		          // ★ t78：发起/轮询/执行（**按能力**：有 device.request 才有这一块）
		          canDeviceRequest
		            ? jsx(DeviceChangeRequestBlock, { key: "cr", caps: caps, deviceId: props.deviceId })
		            : null,
		          // ★★ 危险区（设计稿 02）：与上面的常规操作**三重分离** ——
		          //    · 距离：32px 间距 + 一条 --o-danger 分隔线，它不在"顺手就能点到"的位置；
		          //    · 颜色：标题用 dangerInk、卡用 danger 描边；
		          //    · 措辞：先写后果、再给按钮，按钮**下面**还有一行小字写明连带影响。
		          //    改版前「删除这台设备」就摆在页头、紧挨着「刷新(只读)」——
		          //    一个**不可逆**动作与一个**只读**动作同权重相邻，是最容易点错的那种排法。
		          canManage
		            ? jsxs("section", {
		              key: "danger",
		              "data-oecm-spike": "danger-zone",
		              style: { marginTop: "32px", paddingTop: "16px", borderTop: "1px solid " + T.danger },
		              children: [
		                jsxs("h2", { key: "h", style: { fontSize: "14px", fontWeight: 620, margin: "0 0 14px", color: T.dangerInk }, children: [
		                  "危险操作",
		                  jsx(HelpDot, { slot: "help-danger", text: "这两个动作会改变纳管状态；删除不可撤销（设备与凭据一起删，审计记录保留）。" }),
		                ] }),
		                // ★ t78：撤销信任的**入口**（只有 device.manage 才有）
		                jsxs("div", { key: "u", style: { marginTop: "8px" }, children: [
		                  jsx(Button, {
		                    key: "b",
		                    "data-oecm-spike": "untrust-device",
		                    variant: "outline",
		                    size: "sm",
		                    title: "撤销信任锚：设备回到 PENDING_TRUST（不删设备、不删凭据）",
		                    onClick: function () { setConfirmUntrust(true); setUntrustNote(null); },
		                    children: "撤销信任",
		                  }),
		                  confirmUntrust
		                    ? jsxs("div", {
		                      key: "c",
		                      "data-oecm-spike": "untrust-confirm",
		                      style: { marginTop: "8px", padding: "10px", border: "1px solid " + T.line, borderRadius: "8px", lineHeight: 1.7 },
		                      children: [
		                        jsx("div", { key: "1", children: "撤销 " + deviceId + " 的信任锚？" }),
		                        jsx("div", { key: "2", children: "· 该设备回到 PENDING_TRUST：此后对它的触发会被后端拒绝（409 trust_not_confirmed）" }),
		                        jsx("div", { key: "3", children: "· 设备与凭据都不会被删除（撤销的是「我信这份密钥」，不是设备本身）" }),
		                        jsx("div", { key: "4", children: "· 要重新信任必须走三个显式动作：撤销 → 重新取指纹 → 重新确认（没有一键接受新指纹）" }),
		                        jsxs("span", { key: "5", style: { display: "inline-flex", gap: "8px", marginTop: "6px" }, children: [
		                          jsx(Button, { key: "x", "data-oecm-spike": "untrust-cancel", variant: "outline", size: "sm", onClick: function () { setConfirmUntrust(false); setUntrustNote(null); }, children: "取消" }),
		                          jsx(Button, { key: "y", "data-oecm-spike": "untrust-confirm-ok", variant: "outline", size: "sm", onClick: doUntrust, children: "确认撤销信任" }),
		                        ] }),
		                        untrustNote
		                          ? jsx("div", { key: "n", "data-oecm-spike": "untrust-note", style: { marginTop: "6px", color: untrustNote.tone === "danger" ? T.dangerInk : T.ink2 }, children: untrustNote.text })
		                          : null,
		                      ],
		                    })
		                    : null,
		                ] }),
		                jsx(Button, {
		                  key: "d",
		                  "data-oecm-spike": "delete-device",
		                  variant: "outline",
		                  size: "md",
		                  title: "删设备（要确认；确认框里会逐条列出连带影响）",
		                  onClick: function () { setConfirmDelete(true); setDeleteNote(null); },
		                  children: "删除这台设备",
		                }),
		                confirmDelete
		                  ? jsx(DeleteDeviceConfirm, {
		                    key: "del",
		                    deviceId: deviceId,
		                    note: deleteNote,
		                    onCancel: function () { setConfirmDelete(false); setDeleteNote(null); },
		                    onConfirm: doDeleteDevice,
		                  })
		                  : null,
		              ],
		            })
		            : null,
		        ] }),
		      ],
		    }),
		  });

		  return jsxs("div", {
		    "data-oecm-spike": "panel-root",
		    // ⚠️ 令牌层的挂载点：`--o-*` 只声明在 `.oecm-panel` 上（由 OecmPanel 的那个 <style> 注入）
		    //    ⇒ 每一屏的根都必须带这个 class，否则这一屏里的 `var(--o-*)` 全是空值。
		    className: "oecm-page oecm-panel",
		    "data-oecm-raw": OECM_SHOW_RAW,
		    // 视图名在这里落成属性：浏览器量测/排障一眼能看出现在在哪一屏（单一真源是 OecmPanel 的 view）
		    "data-view": mode,
		    "data-device-id": deviceId,
		    // ⚠️ 「静默写错」网扫的**就是这棵树**的可见文本（见上面那个 effect）
		    ref: panelRootRef,
		    children: [
		      head,
		      jsxs("div", { key: "body", className: pageBodyClass, "data-oecm-spike": "scroll", children: [
		        silentWrongBanner,
		        actionNote,
		        reasonInput,
		        isReport
		          ? reportPage
		          : jsxs("div", { key: "dev", "data-oecm-spike": "page-device-body", className: "oecm-stack", children: [
		            tabsBar,
		            progressWrap,
		            deviceTab,
		            inspectionTab,
		            crossTab,
		          ] }),
		      ] }),
		      manageSheet,
		    ],
		  });
		}

		// ============================================================================
		// ★★ t75：设备管理面（设备列表 → 专属视图 → 添加向导 / 删除）
		//
		// 契约：`docs/Agent动态管理OXC-设计.md`（**该文件当前在 `p6-oxcmgmt` 分支上**）
		//   §5.4 路由→能力 · §6.2 端点总表 · §9.1 列表/专属视图 · §9.2 四步向导 · §9.3 删除 · §9.4 待批
		//
		// ⚠️ UI 纪律（照 §9.5，逐条）：
		//   ① **不自造状态名**：`PENDING_TRUST` / `CONFIRMED` / `PRESENT` / `MISSING` 一律**原样显示**；
		//   ② **不替后端判定**：能不能加/删/换凭据只看**能力**；能不能扫由后端在动作那一刻判定（403/409 原话照抄）；
		//   ③ `detail` 是纯文本；
		//   ④ 凭据表单：`type=password`、`autocomplete=new-password`、**提交后立即清空组件状态**、
		//      不进任何浏览器存储（本组件只 `useState`，不碰 localStorage/sessionStorage/cookie）；
		//   ⑤ 三个时间戳与「刷新 vs 重新巡检」的分工**不受本屏影响**。
		// ============================================================================

		/**
		 * 安全地把后端字段变成**可渲染文本**。
		 *
		 * ⚠️ 这不是"美化"：`String(undefined)` 会渲染出 `undefined`、对象会渲染出 `[object Object]`，
		 *    两者都被 t71 的「静默写错」网盯着（这正是它存在的意义）⇒ 这里统一收口。
		 */
		function textOf(value) {
		  if (value === null || value === undefined) return "";
		  if (typeof value === "string") return value;
		  if (typeof value === "number" || typeof value === "boolean") return String(value);
		  try {
		    return JSON.stringify(value);
		  } catch (e) {
		    return "";
		  }
		}

		// ============================================================================
		// 设备列表屏的视觉原子（设计稿 01）
		//
		// ⚠️ 卡片/表头/单元格这套常量放在**模块作用域**：它们全是令牌拼出来的，
		//    写一次、两类屏（主表与将来的详情屏）共用；写成内联对象的话，
		//    "同一个面在两个地方差一个 px" 这种漂移一定会发生。
		// ============================================================================

		/** 卡片（设计稿 01 的 `.card`）：面 + 1px 线 + 10px 圆角 + 一层极浅阴影。 */
		const CARD = {
		  background: T.surface,
		  border: "1px solid " + T.line,
		  borderRadius: T.rCard,
		  boxShadow: T.sh1,
		};

		/** 表头格：11px、字距略开、全大写风格的中文标签，底色比面深一档。 */
		/**
		 * 表头。
		 *
		 * ⚠️ 文字色用 `ink2` 而**不是** `ink3`：表头底下那层 `surface2`（浅色 #ebebec）本身有灰，
		 *    三级文字色落在它上面只剩约 **4.3:1**（AA 小字要 4.5:1）；二级色落在同一层上是 **4.86:1** ✓。
		 *    表头本来就是"标签"这一档，用二级色在语义上也更贴 —— 不是为了凑数字换的。
		 */
		const TH = {
		  position: "sticky", top: 0, zIndex: 1,
		  background: T.surface2, color: T.ink2,
		  fontSize: "11px", fontWeight: 600, letterSpacing: ".06em",
		  textAlign: "left", padding: "9px 16px",
		  borderBottom: "1px solid " + T.line, whiteSpace: "nowrap",
		};

		/** 单元格：竖向居中，行间一条 1px 分隔线（最后一行的线由调用方去掉）。 */
		const TD = {
		  padding: "11px 16px",
		  borderBottom: "1px solid " + T.line,
		  verticalAlign: "middle",
		};

		/** 最后一行的单元格（设计稿 01 的 `tbody tr:last-child td{border-bottom:0}`；内联样式写不了伪类）。 */
		const TD_LAST = Object.assign({}, TD, { borderBottom: "0" });

		/** 设备行里**逐字显示**的字段（其余字段原样列进「技术细节」，不猜含义）。 */
		const DEVICE_KNOWN_FIELDS = ["id", "trust", "credential", "host", "port", "fingerprint", "createdBy", "createdAt"];

		/** 后端给了、但设备行不认识的字段 —— **原样**列出来（不猜含义、也不悄悄丢掉）。 */
		function deviceExtraFields(d) {
		  const row = d ?? {};
		  return Object.keys(row)
		    .filter(function (k) { return DEVICE_KNOWN_FIELDS.indexOf(k) < 0; })
		    .map(function (k) { return k + "=" + textOf(row[k]); })
		    .join(" · ");
		}

		/**
		 * 设备状态的**闭合表**（键 = 后端给的字符串，一个字都不改）。
		 *
		 * ⚠️ 为什么主表用中文标签、原值收进「技术细节」：设备列表是运维看的第一屏（设计稿 01），
		 *    而 `CONFIRMED` / `PENDING_TRUST` / `PRESENT` / `MISSING` 是**内部标识符**。
		 *    但**认不出的**值一律**原样显示**、着中性色，绝不猜它是好是坏
		 *    （与 `STATUS_STYLE` 同一条纪律：闭合词汇表 + 未登记就照实说）。
		 * ⚠️ 这不是"翻译后丢掉原值"：中文标签只出现在这一处，`title`、`data-device-*`
		 *    与「技术细节」里**始终带着后端原值**，随时能对上。
		 * ⚠️ 档位也不是随手给的：`PENDING_TRUST`（对端身份还没核对）用警告色、**绝不着绿**；
		 *    `MISSING`（凭据缺失）用中性灰、**绝不用红**（"没有"不是"坏了"）。
		 */
		const DEVICE_STATE_LABEL = {
		  trust: {
		    CONFIRMED: { text: "已确认信任", tone: "ok" },
		    PENDING_TRUST: { text: "待确认", tone: "warn" },
		  },
		  credential: {
		    PRESENT: { text: "已配置", tone: "ok" },
		    MISSING: { text: "缺失", tone: "neutral" },
		  },
		};

		/**
		 * 一个设备状态值 → `{ text, tone, raw }`。
		 *
		 * ⚠️ 用 `hasOwnProperty` 查表：`table["constructor"]` 这种名字会命中原型上的东西
		 *    （那会把一个**函数**渲染到界面上，而且不报错）—— 未登记就是未登记。
		 */
		function deviceState(kind, value) {
		  const raw = textOf(value);
		  const table = DEVICE_STATE_LABEL[kind];
		  const known = Object.prototype.hasOwnProperty.call(table, raw) ? table[raw] : null;
		  if (known !== null) return { text: known.text, tone: known.tone, raw: raw };
		  // 未登记（后端新增/改了枚举名）：**照实显示原名**，中性色 —— 不猜好坏、也绝不着绿
		  return { text: raw === "" ? "（后端没给这个字段）" : raw, tone: "neutral", raw: raw };
		}

		/** 一行设备（`<tr>`）。⚠️ 整行可点 ⇒ 进专属视图（§9.1）。 */
		function DeviceRow(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const d = props.device ?? {};
		  const trust = deviceState("trust", d.trust);
		  const credential = deviceState("credential", d.credential);
		  const [hover, setHover] = React.useState(false);
		  const open = function () { props.onOpen(textOf(d.id)); };
		  // 副行：**谁加的、什么时候**（两个都是后端字段，不猜别的含义）；都空就不渲染这一行
		  const sub = [textOf(d.createdBy), formatLocal(d.createdAt)]
		    .filter(function (s) { return s !== ""; })
		    .join(" · ");
		  const addr = textOf(d.host) + (textOf(d.port) === "" ? "" : ":" + textOf(d.port));
		  // ⚠️ 这里**不再有** vendor / model（后端设备项已经没有这两个字段；
		  //    "删掉字段"绝不能做成"显示空字符串" —— 那一栏干脆不出现）
		  // ⚠️ 「最近巡检」那一列在本版**从清单里拿掉**：设备清单是"所有设备"的视角，
		  //    而按设备取报告是**每台各一次**请求 —— 清单页不为每一行都去取一份报告
		  //    （那会让一屏设备发 N 次请求，且报告只在内存里、没有批量接口）。
		  //    它属于设备页（「设备」页签的结论摘要与「巡检」页签），每台设备各自取。
		  // 最后一行的下线（内联样式够不着 `:last-child`，只能由调用方告诉这一行"你是最后一行"）
		  const cell = props.lastRow === true ? TD_LAST : TD;

		  return jsxs("tr", {
		    "data-oecm-spike": "device-row",
		    "data-device-id": textOf(d.id),
		    "data-device-trust": trust.raw,
		    "data-device-credential": credential.raw,
		    role: "button",
		    tabIndex: 0,
		    title: "点这一行进它的设备页",
		    onClick: open,
		    // role=button 就得能用键盘按（Enter / 空格），否则它只是"看起来像按钮"
		    onKeyDown: function (e) {
		      if (e.key === "Enter" || e.key === " ") {
		        e.preventDefault();
		        open();
		      }
		    },
		    onMouseEnter: function () { setHover(true); },
		    onMouseLeave: function () { setHover(false); },
		    style: {
		      cursor: "pointer",
		      // 悬停只换底色（设计稿 01 的 `tr.clickable:hover`）：
		      // ⚠️ 刻意**不**把设备名改成 brand 蓝 —— `--o-brand` 在白底实测 4.23:1，
		      //    当 13px 正文用会掉到 AA 线下（要改色得先有一个够深的品牌文字色）。
		      background: hover ? T.surface2 : "transparent",
		      transition: "background .1s",
		    },
		    children: [
		      jsxs("td", { key: "n", style: cell, children: [
		        jsx("div", { key: "id", style: { fontWeight: 600, fontSize: "13px", letterSpacing: "-.005em", color: T.ink }, children: textOf(d.id) }),
		        sub === "" ? null : jsx("div", { key: "s", style: { fontSize: "11.5px", color: T.ink3, marginTop: "2px" }, children: sub }),
		      ] }),
		      jsx("td", { key: "a", style: Object.assign({}, cell, { fontSize: "12.5px", color: T.ink2, fontFamily: T.mono, fontVariantNumeric: "tabular-nums" }), children: addr === "" ? "—" : addr }),
		      jsx("td", { key: "t", style: cell, children:
		        jsx(Pill, { slot: "device-trust", tone: trust.tone, title: "后端原值：trust=" + trust.raw, children: trust.text }) }),
		      jsx("td", { key: "c", style: cell, children:
		        jsx(Pill, { slot: "device-credential", tone: credential.tone, title: "后端原值：credential=" + credential.raw, children: credential.text }) }),
		      jsx("td", { key: "x", "aria-hidden": "true", style: Object.assign({}, cell, { color: T.ink3, textAlign: "right", width: "28px" }), children: "›" }),
		    ],
		  });
		}

		/**
		 * 标题旁的小问号：hover 出**一句**说明。
		 *
		 * ⚠️ 为什么不是一个可展开的「口径」块（我先做成了那个，用户否掉了）：
		 *    用户看过实际界面后的判断 —— "与其用可展开的口径，不如用一个问号放在面板标题后面，
		 *    hover 时用 tooltip 进行简短的介绍"。理由很实在：机制说明**不是**日常要读的东西，
		 *    常驻占正文（管理页四个块四段 prose）会把数据淹掉；
		 *    折叠起来虽然省了正文，但那一行"点开看机制"本身仍然占位、仍然要多点一次。
		 * ⚠️ `title` 只放**一句**：原生 tooltip 不做换行排版，长段落根本读不了
		 *    （把整段机制说明塞进 title 等于既没显示好、又丢了可读性）。
		 *    更长的说明留在**代码注释**里 —— 它本来就该在那儿，正文不必承担这个职责。
		 */
		function HelpDot(props) {
		  const jsx = require("react/jsx-runtime").jsx;
		  return jsx("span", {
		    "data-oecm-spike": props.slot ?? "help-dot",
		    title: props.text,
		    "aria-label": props.text,
		    style: {
		      display: "inline-flex", alignItems: "center", justifyContent: "center",
		      width: "14px", height: "14px", marginLeft: "6px", borderRadius: "50%",
		      border: "1px solid " + T.line2, color: T.ink3, background: T.surface,
		      fontSize: "10px", fontWeight: 700, lineHeight: 1, cursor: "help", verticalAlign: "middle",
		    },
		    children: "?",
		  });
		}

		/**
		 * 设备事实的「字段 → 值」两列网格（设计稿 02 的关键事实）。
		 *
		 * ⚠️ 为什么不再用一句话把所有字段串起来（改版前就是那样）：串起来之后
		 *    `id=… · trust=CONFIRMED · credential=PRESENT` 是一堵墙 ——
		 *    看不出哪个是字段名，也没法一眼找到"凭据到底有没有"。
		 */
		const FACT_GRID = { display: "grid", gridTemplateColumns: "88px 1fr", gap: "6px 12px", alignItems: "center", marginTop: "8px" };
		const FACT_KEY = { color: T.ink3 };

		/**
		 * 「技术细节（后端原始字段）」里的一行：左边中文标签、右边**等宽**原值。
		 *
		 * ⚠️ 这一块是**排障**看的：内部标识符（wire 名、原始枚举值、指纹、路由）只在这里出现，
		 *    主表里一个都不留 —— 但**一个都没删**，只是收进了一次点击之后。
		 */
		function TechRow(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  return jsxs("div", {
		    "data-oecm-spike": props.slot,
		    style: { display: "grid", gridTemplateColumns: "150px 1fr", gap: T.s3, fontSize: "12px", alignItems: "baseline" },
		    children: [
		      jsx("span", { key: "k", style: { color: T.ink3 }, children: props.label }),
		      jsx("span", { key: "v", style: { fontFamily: T.mono, fontSize: "11.5px", color: T.ink2, wordBreak: "break-all", fontVariantNumeric: "tabular-nums" }, children: props.value }),
		    ],
		  });
		}

		/** 删除确认（§9.3）：**逐条列出连带影响**，不是一句"确定吗"。 */
		function DeleteDeviceConfirm(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  const id = props.deviceId;
		  return jsxs("section", {
		    "data-oecm-spike": "delete-confirm",
		    "data-device-id": id,
		    style: { marginTop: "12px", padding: "12px", border: "1px solid " + T.danger, borderRadius: "8px" },
		    children: [
		      jsx("h3", { key: "h", style: { fontSize: "14px", fontWeight: 500, margin: "0 0 6px" }, children: "删除设备 " + id + "？" }),
		      // 2026-11 产品裁决：**影响清单整条删除** —— 删除按钮与对象名（上面那行 h3）已经说明了
		      // "删什么"。这里不再逐条解释"移出纳管/凭据一并删除/返回 404/不中断/审计保留"。
		      // ⚠️ 这一处删掉的是**唯一**告知"凭据会一并删除"的位置（产品已确认接受）。
		      props.note
		        ? jsx("div", { key: "n", "data-oecm-spike": "delete-note", style: { fontSize: "12px", marginTop: "8px", color: T.ink2 }, children: textOf(props.note.text) })
		        : null,
		      jsxs("span", { key: "a", style: { display: "inline-flex", gap: "8px", marginTop: "10px" }, children: [
		        jsx(Button, { key: "c", "data-oecm-spike": "delete-cancel", variant: "outline", size: "sm", onClick: props.onCancel, children: "取消" }),
		        jsx(Button, { key: "d", "data-oecm-spike": "delete-confirm-ok", variant: "outline", size: "sm", onClick: props.onConfirm, children: "确认删除" }),
		      ] }),
		    ],
		  });
		}

		/** @oecm-cred-gate:begin */
		/**
		 * ★★ 凭据**连接测试**的失败分类（`POST /api/devices/credentials/test` 的四个 **422 code**）。
		 *
		 * ⚠️ 四个 code **逐字照抄后端**（`ValidationResult.Kind`，见 app 侧 `CredentialValidation`）。
		 * ★★ 四句话**必须分开**：把它们塌成一句"验证失败"会把**相反**的动作混成同一个提示 ——
		 *    · `credential_host_key_failed`：要人**停手**、带外核对（对端可能是中间人）；
		 *    · `credential_auth_failed`：对端身份已确认，要人**改口令**再试；
		 *    · `credential_no_trust_anchor`：要人**先回去做第 ② 步**（OECM 拒绝把口令发给
		 *      一个身份还没确认过的对端）；
		 *    · `credential_unreachable`：**根本没验过**（网络 / 端口 / NETCONF 服务）——
		 *      不能据此认为这份凭据可用。
		 * ⚠️ 文案里不许出现 markdown 记号（本面板没有渲染器；`bundle.mjs --check` 会拦 `**`）。
		 */
		// 2026-11 产品裁决：这里**只写事实**（哪个环节不成立），不再写"该做什么"。
		// 操作指导由控件与「口令发出去了吗」那条事实承担（`kind.meta`），不在这里重复。
		const CRED_TEST_FAIL = {
		  credential_no_trust_anchor: "这台设备还没有确认过信任锚（指纹）。",
		  credential_host_key_failed: "对端的密钥与已确认的指纹不一致。",
		  credential_auth_failed: "对端身份已确认，但它拒绝了这个用户名/口令。",
		  credential_unreachable: "连不上这台设备（网络 / 端口 / NETCONF 服务）。",
		};

		/** 认得出这四个 code 之一 ⇒ 给出那一条中文解释；认不出 ⇒ null（调用方显示后端原话，不替它编原因）。 */
		function credFailReason(code) {
		  return typeof CRED_TEST_FAIL[code] === "string" ? CRED_TEST_FAIL[code] : null;
		}

		/**
		 * ★★ 四类失败各自的**语气、标题、"口令发出去了吗"与"现在该做什么"**（设计稿 03 的第 ④ 步）。
		 *
		 * ⚠️ 与 `CRED_TEST_FAIL` 是**两张表**，分工不同，都留着：
		 *    `CRED_TEST_FAIL[code]` 说的是"**发生了什么**"（既定文案，逐字照抄，用户看得懂的那一段）；
		 *    本表说的是"这一类的**语气**与**下一步**" —— 界面靠它把四类画成四张不同的脸。
		 * ⚠️ 语气（tone）不是装饰：四类的正确反应**互相矛盾** ——
		 *    · `credential_host_key_failed`：**停手**、带外核对（danger：这是唯一"别在这里重试"的一类）；
		 *    · `credential_auth_failed`：**改输入**、再测一次（warn：不是危险，是待修正）；
		 *    · `credential_no_trust_anchor`：**顺序不对**（info：回去补第 ② 步即可）；
		 *    · `credential_unreachable`：**根本没验过**（neutral：这份凭据是对是错仍未知）。
		 *    把四类画成同一个颜色，就是用视觉说"这四件事是同一件" —— 而那正是本步要防的。
		 * ⚠️ 文案里不许出现 markdown 记号（本面板没有渲染器；`bundle.mjs --check` 会拦 `**`）。
		 */
		const CRED_TEST_KIND = {
		  credential_host_key_failed: {
		    tone: "danger",
		    icon: "hex",
		    title: "对端的密钥与已确认的指纹不一致",
		    meta: "口令发出去了吗：没有。身份不符就停在握手那一步，不会把口令递过去。",
		    todo: "停手 · 改用带外方式核对（不要在这里重试）",
		  },
		  credential_auth_failed: {
		    tone: "warn",
		    icon: "key",
		    title: "对端拒绝了这个用户名或口令",
		    meta: "口令发出去了吗：发出去了 —— 对端身份已经核对过，所以问题就在账号或口令上。",
		    todo: "核对账号与权限 · 改完重测",
		  },
		  credential_no_trust_anchor: {
		    tone: "info",
		    icon: "shield-alert",
		    title: "这台设备还没有确认过信任锚（指纹）",
		    meta: "口令发出去了吗：没有，连 TCP 都没有连 —— 顺序不对就到此为止。",
		    todo: "回到第 ② 步：先确认指纹，再回来测试",
		  },
		  credential_unreachable: {
		    tone: "neutral",
		    icon: "plug",
		    title: "连不上这台设备",
		    meta: "口令发出去了吗：没有 —— 所以「这份凭据是对是错」现在还是未知。",
		    todo: "先查网络、端口与 NETCONF 服务，再回来测",
		  },
		};

		/** 认得出这四个 code 之一 ⇒ 给出那一类的语气与下一步；认不出 ⇒ null（调用方按中性处理，不猜）。 */
		function credFailKind(code) {
		  return typeof CRED_TEST_KIND[code] === "object" ? CRED_TEST_KIND[code] : null;
		}

		/**
		 * ★★ 这份凭据测试通过了吗 —— 「测试通过」记的是**版次**，不是"曾经通过"这个布尔值。
		 *
		 * ⚠️ 为什么是版次：`passedRev === credRev` 把"通过的那一份"与"现在填的这一份"绑成同一个东西。
		 *    改过用户名/口令 ⇒ `credRev` +1 ⇒ 立刻不相等 ⇒ 旧回执**自动**失效（不需要谁记得去清一个布尔位）。
		 *    （若写成 `passed: true` 那种布尔位，就得在**每一处**改动的地方记得置回 false —— 漏一处，
		 *      界面上就会出现"拿 A 测的通过，去写 B"。）
		 */
		function credTestPassed(passedRev, credRev) {
		  return passedRev === credRev;
		}

		/** 「完成（写入凭据）」能不能点：两个字段都非空，**且**当前这一版凭据测试通过。 */
		function canFinishCredential(cred, passedRev, credRev) {
		  return cred.username !== "" && cred.password !== "" && credTestPassed(passedRev, credRev);
		}

		/** 「测试连接」能不能点：两个字段都非空，且没有一次测试正在飞（请求期间不许重复点）。 */
		function canTestCredential(cred, testing) {
		  return cred.username !== "" && cred.password !== "" && testing !== true;
		}

		/**
		 * 取出**属于当前这一版凭据**的回执：版本对不上的（用户改过）一律当作没有 ——
		 * 既不能拿它放行「完成」，也不该把它显示成"现在这份凭据的结果"。
		 */
		function credTestOf(credTest, credRev) {
		  return credTest !== null && credTest.rev === credRev ? credTest : null;
		}
		/** @oecm-cred-gate:end */

		// ============================================================================
		// 向导的视觉原子（设计稿 03）
		//
		// ⚠️ 为什么又要一层原子：加设备向导是**三屏**（第 ③ 步还有三态与四类失败），
		//    控件 / 提示条 / 失败块各要出现好几次。同样的东西写四遍必然会漂
		//    （"同一个面在两处差 1px"就是这个文件一直在防的那类漂移）⇒ 这里只定义一次，
		//    颜色一律拼 `T.*`，形状按调用方给的档位选。
		// ============================================================================

		/** 三步的名字 + 一句话说明（步骤条与卡片头共用；顺序 = 真实顺序，不另排）。 */
		const WIZARD_STEPS = [
		  ["连接信息", "设备 id · 主机 · 端口"],
		  ["指纹", "自动取 · 与设备控制台核对"],
		  ["凭据", "先测后写"],
		];

		/**
		 * 步骤条：一格一步（设计稿 03 的 `.steps`）。
		 *
		 * ⚠️ `auto-fit + minmax` 而不是写死列数：内联样式写不了媒体查询，而面板的可用宽度是
		 *    "视口 − DSH 侧栏"（1440 的窗口约 1145px、1100 的窗口约 805px）⇒ 窄下去必须自己降列，
		 *    不能横向溢出（与设备总览那四张卡同一手法）。
		 * ⚠️ 取 170px 是**量出来的**（Chrome 147，面板宽度实测）：
		 *      视口 1440 → 面板 1160 → 向导 1107
		 *      视口 1120 → 面板  840 → 向导  787
		 *      视口 1050 → 面板  770 → 向导  717（侧栏还开着时的最窄档；再窄 DSH 自己把侧栏折叠）
		 *    3 列要 170×3 + 8×2 = 526 ≤ 717 ⇒ **整个真实区间都是 3 列**，不会排成 2+1。
		 */
		const WIZ_STEPS = {
		  listStyle: "none", margin: "0 0 " + T.s4, padding: 0,
		  display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(170px, 1fr))", gap: T.s2,
		};

		/** 一步的盒子。色调由状态决定（当前步 / 已完成 / 未来步），在这里只放中性件。 */
		const WIZ_STEP_BOX = {
		  display: "flex", alignItems: "center", gap: T.s3, padding: T.s3,
		  background: T.surface, border: "1px solid " + T.line, borderRadius: T.rCard, boxShadow: T.sh1,
		};

		/** 步号圆牌（22px）。 */
		const WIZ_STEP_CHIP = {
		  flex: "none", width: "22px", height: "22px", borderRadius: T.rPill,
		  display: "flex", alignItems: "center", justifyContent: "center",
		  // ⚠️ 字色用 **ink2 而不是 ink3**：这格的底是 `surface2`（浅色下带灰），
		  //    `ink3` 落在它上面实测只有 **4.34:1**（与表头那条同一个坑，见 TH 的说明）；
		  //    `ink2` 落在同一层上是 4.86:1 ✓。
		  background: T.surface2, border: "1px solid " + T.line2, color: T.ink2,
		  fontSize: "11.5px", fontWeight: 600, fontVariantNumeric: "tabular-nums",
		};

		/**
		 * 两栏（设计稿 03 的 `.cols-2`）。
		 *
		 * ⚠️ 判据：内容宽 ≥ 936px（460×2 + 16 间距）才并排 —— 与设计稿"内容断点 1080 才两栏"
		 *    同向（内联样式只能写一个阈值，取的是同一个量级），窄了自动落成一列。
		 */
		const WIZ_COLS = {
		  display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(460px, 1fr))", gap: T.s4,
		};

		/** 卡片头（设计稿 01 的 `.card-h`）：标题 + 一句提示 + 右侧状态胶囊。 */
		const WIZ_CARD_H = {
		  display: "flex", alignItems: "center", flexWrap: "wrap", gap: T.s3,
		  padding: "14px " + T.s5, borderBottom: "1px solid " + T.line,
		};

		/** 卡片体（设计稿 01 的 `.card-b`）。 */
		const WIZ_CARD_B = { padding: T.s5 };

		/** 分栏里的小面板（设计稿 03 的 `.pane`）：比卡片深一档的底 + 自己的标题。 */
		const WIZ_PANE = {
		  padding: T.s4, background: T.surface2, border: "1px solid " + T.line, borderRadius: T.rCard, minWidth: 0,
		};

		/** 动作行：一条上分隔线 + 主次按钮 + 一句"这个按钮会做什么"。 */
		const WIZ_ACTIONS = {
		  display: "flex", alignItems: "center", flexWrap: "wrap", gap: T.s3,
		  marginTop: T.s5, paddingTop: T.s4, borderTop: "1px solid " + T.line,
		};

		/** 动作行右边那句话（设计稿 03 的 `.actions .ah`）。 */
		const WIZ_AH = { flex: "1 1 240px", minWidth: 0, fontSize: "11.5px", color: T.ink3, lineHeight: 1.6 };

		/** 「必填」小牌（设计稿 03 的 `.req`；色对取自胶囊那五对里的 danger 一对）。 */
		const WIZ_REQ = {
		  display: "inline-flex", alignItems: "center", height: "16px", padding: "0 " + T.s2,
		  borderRadius: T.rPill, border: "1px solid transparent",
		  background: T.dangerBg, color: T.dangerInk, fontSize: "10.5px", fontWeight: 600,
		};

		/**
		 * 完整指纹（第 ② 步的**焦点**）：等宽、可选中、换行而不是截断。
		 *
		 * ⚠️ 字号取 18px / 行高 1.7：这一页只有这一个要读、要核对的东西 —— 把版面给它。
		 * ⚠️ `userSelect: "text"`：人可以直接选中复制去与设备控制台对照。
		 * ⚠️ `wordBreak: "break-all"` + `overflowWrap: "anywhere"`：长串必须折行 ——
		 *    截断会让"看到的"与"回传的"不是同一个东西（防盲签的前提是看到的就是那个字符串）。
		 */
		const WIZ_FP_FOCUS = {
		  fontFamily: T.mono, fontVariantNumeric: "tabular-nums",
		  fontSize: "18px", lineHeight: 1.7, letterSpacing: ".01em",
		  color: T.ink, userSelect: "text", wordBreak: "break-all", overflowWrap: "anywhere",
		  padding: T.s5, background: T.surface2, border: "1px solid " + T.line, borderRadius: T.rCard,
		};

		/** 取指纹的忙态：就地一行、中性色（它不是错误，也不是进度条）。 */
		const WIZ_PROBE_BUSY = {
		  padding: T.s5, background: T.surface2, border: "1px solid " + T.line, borderRadius: T.rCard,
		  fontSize: "12.5px", color: T.ink2,
		};

		/** 键值两列（设计稿 03 的 `.kv`）。 */
		const WIZ_KV = {
		  display: "grid", gridTemplateColumns: "auto 1fr", gap: T.s2 + " " + T.s4,
		  margin: T.s4 + " 0 0", fontSize: "12px",
		};

		/** 勾选框那一行（设计稿 03 的 `.check`）：真 checkbox + 一句标题 + 一句说明。 */
		const WIZ_CHECK = {
		  display: "flex", alignItems: "flex-start", gap: T.s3,
		  padding: T.s3 + " " + T.s4, background: T.surface,
		  border: "1px solid " + T.line, borderRadius: T.rCtl, cursor: "pointer",
		};

		/** 勾选框那一组的容器（行距由容器管，行自己不带 margin —— 少一处会漂的地方）。 */
		const WIZ_CHECK_GROUP = { display: "grid", gap: T.s3, marginTop: T.s3 };

		/** 视觉隐藏但读屏读得到（步骤条里"已完成"要有个说法，不能只有一个勾）。 */
		const WIZ_SR = {
		  position: "absolute", width: "1px", height: "1px", padding: 0, margin: "-1px",
		  overflow: "hidden", clip: "rect(0 0 0 0)", whiteSpace: "nowrap", border: 0,
		};

		/**
		 * 向导里用到的几个小图标（内联 SVG）。
		 *
		 * ⚠️ 为什么不用 emoji / 图标字体：形状与颜色必须由**令牌**说了算（emoji 跟着系统字体变样，
		 *    也拿不到 `currentColor`）；而这几处图标都**承担语义**（勾 = 已完成；四类失败各一种形状）。
		 * ⚠️ 一律 `currentColor` + `aria-hidden`：颜色由外层（令牌）决定，语义由旁边的文字承担。
		 */
		const WIZ_ICON_SHAPES = {
		  check: [["path", { d: "M3.4 8.4l3.1 3.1 6.1-6.6", strokeWidth: "2", strokeLinecap: "round", strokeLinejoin: "round" }]],
		  warn: [
		    ["path", { d: "M8 2.6l5.7 9.9H2.3z", strokeLinejoin: "round" }],
		    ["path", { d: "M8 6.6v3.1", strokeLinecap: "round" }],
		    ["circle", { cx: 8, cy: 11.3, r: 0.9, fill: "currentColor", stroke: "none" }],
		  ],
		  info: [
		    ["circle", { cx: 8, cy: 8, r: 6 }],
		    ["path", { d: "M8 7.2v4", strokeLinecap: "round" }],
		    ["circle", { cx: 8, cy: 5.2, r: 0.9, fill: "currentColor", stroke: "none" }],
		  ],
		  arrow: [["path", { d: "M3.2 8h9M8.6 4.4L12.2 8l-3.6 3.6", strokeWidth: "1.7", strokeLinecap: "round", strokeLinejoin: "round" }]],
		  refresh: [["path", { d: "M13.2 8a5.2 5.2 0 1 1-1.5-3.7M13.2 2.6v3.1h-3.1", strokeLinecap: "round", strokeLinejoin: "round" }]],
		  lock: [
		    ["rect", { x: 3.6, y: 7.2, width: 8.8, height: 6, rx: 1.6 }],
		    ["path", { d: "M5.9 7.2V5.7a2.1 2.1 0 0 1 4.2 0v1.5", strokeLinecap: "round" }],
		  ],
		  shield: [["path", { d: "M8 2.4l4.6 1.7v3.6c0 2.7-1.9 4.6-4.6 5.6-2.7-1-4.6-2.9-4.6-5.6V4.1z", strokeLinejoin: "round" }]],
		  "shield-check": [
		    ["path", { d: "M8 2.4l4.6 1.7v3.6c0 2.7-1.9 4.6-4.6 5.6-2.7-1-4.6-2.9-4.6-5.6V4.1z", strokeLinejoin: "round" }],
		    ["path", { d: "M6 7.9l1.6 1.6 2.7-3", strokeLinecap: "round", strokeLinejoin: "round" }],
		  ],
		  "shield-alert": [
		    ["path", { d: "M8 2.4l4.6 1.7v3.6c0 2.7-1.9 4.6-4.6 5.6-2.7-1-4.6-2.9-4.6-5.6V4.1z", strokeLinejoin: "round" }],
		    ["path", { d: "M8 6.4v2.8", strokeLinecap: "round" }],
		    ["circle", { cx: 8, cy: 11.2, r: 0.9, fill: "currentColor", stroke: "none" }],
		  ],
		  hex: [
		    ["path", { d: "M5.6 2.4h4.8l3.2 3.2v4.8l-3.2 3.2H5.6L2.4 10.4V5.6z", strokeLinejoin: "round" }],
		    ["path", { d: "M5.9 8h4.2", strokeWidth: "2", strokeLinecap: "round" }],
		  ],
		  key: [
		    ["circle", { cx: 5.6, cy: 8, r: 2.6 }],
		    ["path", { d: "M8.2 8h5.4M11.4 8v2.4M13.6 8v1.8", strokeLinecap: "round" }],
		  ],
		  plug: [
		    ["path", { d: "M5.6 2.4v3.2M10.4 2.4v3.2", strokeLinecap: "round" }],
		    ["path", { d: "M3.8 5.6h8.4v1.9a4.2 4.2 0 0 1-8.4 0z", strokeLinejoin: "round" }],
		    ["path", { d: "M8 11.7v1.9", strokeLinecap: "round" }],
		  ],
		};

		/** 一个 14px（可调）的内联图标；形状查不到就给一个空盘子（绝不抛错、也不静默画出别的形状）。 */
		function wizIcon(name, size) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const shapes = Object.prototype.hasOwnProperty.call(WIZ_ICON_SHAPES, name) ? WIZ_ICON_SHAPES[name] : [];
		  return jsxs("svg", {
		    width: size ?? 14, height: size ?? 14, viewBox: "0 0 16 16", fill: "none", "aria-hidden": "true",
		    style: { flex: "none" },
		    children: shapes.map(function (s, i) {
		      return jsx(s[0], Object.assign({ key: String(i), stroke: "currentColor", strokeWidth: "1.6" }, s[1]));
		    }),
		  });
		}

		/**
		 * 提示条的五个档（设计稿 03 的 `.note`）：描边 / 底 / 图标色 / 图标形状。
		 *
		 * ⚠️ 档位是**语义**不是装饰：`trusted=false` 必须落在 info（它不是失败）；
		 *    四类凭据失败必须各落一档（danger / warn / info / neutral），四档的形状也不一样。
		 * ⚠️ `icon` 与 `bar` 都用**文字档**的 ink 色，而不是纯 status 色（`--o-warn` 那一族）——
		 *    这是实测顶回来的：宿主的 status 色是给**填充**用的，`--o-warn` = #F59E0B 落在
		 *    `--o-warn-bg` 上只有 **1.9:1** ⇒ 那个 14px 的图标几乎看不见（3px 色条同理）。
		 *    换成 ink 档（同色系、朝 label-primary 混过一档）后是 4.5~5.5:1，四类的**色相仍然分得开**。
		 */
		const WIZ_NOTE_TONE = {
		  neutral: { line: T.neutralLine, bg: T.surface2, icon: T.ink2, bar: T.ink2, shape: "info" },
		  info: { line: T.infoLine, bg: T.infoBg, icon: T.infoInk, bar: T.infoInk, shape: "info" },
		  warn: { line: T.warnLine, bg: T.warnBg, icon: T.warnInk, bar: T.warnInk, shape: "warn" },
		  danger: { line: T.dangerLine, bg: T.dangerBg, icon: T.dangerInk, bar: T.dangerInk, shape: "warn" },
		  ok: { line: T.okLine, bg: T.okBg, icon: T.okInk, bar: T.okInk, shape: "check" },
		};

		/** 查一档提示色（认不出的档一律落中性 —— 与 Pill 同一条纪律：闭合表 + 未登记就照实说）。 */
		function wizTone(tone) {
		  return Object.prototype.hasOwnProperty.call(WIZ_NOTE_TONE, tone) ? WIZ_NOTE_TONE[tone] : WIZ_NOTE_TONE.neutral;
		}

		/**
		 * 提示条：**一句人话 + 一个图标**。
		 *
		 * ⚠️ 正文里的强调要用真正的 `<strong>`（本面板没有 markdown 渲染器）——
		 *    调用方直接把它放进 `children`。
		 */
		function WizNote(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const pair = wizTone(props.tone);
		  return jsxs("div", {
		    "data-oecm-spike": props.slot,
		    "data-tone": props.tone ?? "neutral",
		    style: {
		      display: "flex", gap: T.s3, padding: T.s3 + " " + T.s4, fontSize: "12.5px", lineHeight: 1.65,
		      color: T.ink2, background: pair.bg, border: "1px solid " + pair.line, borderRadius: T.rCtl,
		    },
		    children: [
		      jsx("span", { key: "i", "aria-hidden": "true", style: { flex: "none", marginTop: "2px", color: pair.icon }, children: wizIcon(pair.shape, 14) }),
		      jsx("span", { key: "t", style: { minWidth: 0 }, children: props.children }),
		    ],
		  });
		}

		/**
		 * 键值两列（设计稿 03 的 `.kv`）：左边"人话标签"、右边值。
		 *
		 * ⚠️ 值一律**原样**（后端给什么写什么）；后端没给这一项时由调用方写明"（后端没回这个字段）"
		 *    —— 不留空、也不猜（空字符串会让界面看起来"有这一项，只是没值"，那是假的）。
		 */
		function WizKv(props) {
		  const jsx = require("react/jsx-runtime").jsx;
		  const cells = [];
		  (props.rows ?? []).forEach(function (row, i) {
		    cells.push(jsx("dt", { key: "k" + String(i), style: { color: T.ink2 }, children: row[0] }));
		    cells.push(jsx("dd", {
		      key: "v" + String(i),
		      title: row[3],
		      style: {
		        margin: 0, color: T.ink2, wordBreak: "break-all",
		        fontFamily: row[2] === true ? T.mono : "inherit",
		        fontVariantNumeric: row[2] === true ? "tabular-nums" : "normal",
		      },
		      children: row[1],
		    }));
		  });
		  return jsx("dl", { "data-oecm-spike": props.slot, style: WIZ_KV, children: cells });
		}

		/**
		 * 控件的三种外观（正常 / 焦点 / 错误）—— 六处输入框共用这一处计算。
		 *
		 * ⚠️ 焦点环用**状态**而不是 CSS `:focus`：本文件的组件外观一律走内联样式对象
		 *    （见文件头：换一套视觉只改令牌层 + 那几个常量），内联样式够不着伪类。
		 * ⚠️ 错误态**同时**改描边与底色：光靠一行红字，人不知道说的是哪一个框。
		 */
		function wizCtlStyle(bad, focused) {
		  const line = bad ? T.danger : focused ? T.brand : T.line2;
		  return {
		    display: "block", width: "100%", boxSizing: "border-box", height: "32px", padding: "0 " + T.s3,
		    fontFamily: "inherit", fontSize: "12.5px", lineHeight: "30px",
		    color: T.ink, background: bad ? T.dangerBg : T.surface,
		    border: "1px solid " + line, borderRadius: T.rCtl, outline: "none",
		    boxShadow: focused ? "0 0 0 3px " + (bad ? T.dangerBg : T.brandBg) : T.ctlInset,
		    transition: "border-color .12s, box-shadow .12s",
		  };
		}

		/** 等宽控件（id / 主机 / 端口 / 指纹 / 用户名）：数字与标识符列对齐靠它。 */
		function wizCtlMono(style) {
		  return Object.assign({}, style, { fontFamily: T.mono, fontVariantNumeric: "tabular-nums" });
		}

		/**
		 * 标签那一行（设计稿 03 的 `.field .lb`）：名字 + 「必填」小牌 +（可选）机制说明的问号。
		 *
		 * ⚠️ 机制说明进 `HelpDot`（标题旁的问号），**操作信息留在正文** ——
		 *    这条线是上一笔刻意划的：会不会动、看的是不是旧数，属于每个人每次都要读的东西。
		 */
		function wizLabelRow(label, opts, bad) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const o = opts ?? {};
		  return jsxs("span", {
		    key: "l",
		    style: {
		      display: "flex", alignItems: "center", gap: T.s2, marginBottom: T.s2,
		      fontSize: "12px", fontWeight: 560, color: bad ? T.dangerInk : T.ink2,
		    },
		    children: [
		      jsx("span", { key: "t", children: label }),
		      o.required === true ? jsx("span", { key: "r", style: WIZ_REQ, children: "必填" }) : null,
		      o.help === undefined ? null : jsx(HelpDot, { key: "h", slot: "wizard-help-" + o.key, text: o.help }),
		    ],
		  });
		}

		/**
		 * 控件下面那一行：**错误优先**（危险色 + 图标 + 后端原话），否则是正常的说明。
		 *
		 * ⚠️ 错误文案必须是**后端那句话**（`fieldErrors` 里的值），不是前端另编一句"格式不对"：
		 *    id 的形状规则在后端（`DeviceTable.ID_PATTERN`），前端重写一份就是第二个真相。
		 */
		function wizHintRow(key, hint, error) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  if (error !== undefined && error !== "") {
		    return jsxs("span", {
		      key: "e",
		      "data-oecm-spike": "wizard-field-error-" + key,
		      style: { display: "flex", alignItems: "flex-start", gap: T.s2, marginTop: T.s2, fontSize: "11.5px", color: T.dangerInk, lineHeight: 1.6 },
		      children: [
		        jsx("span", { key: "i", "aria-hidden": "true", style: { flex: "none", marginTop: "2px" }, children: wizIcon("warn", 12) }),
		        jsx("span", { key: "t", children: error }),
		      ],
		    });
		  }
		  if (hint === undefined || hint === null || hint === "") return null;
		  // ⚠️ 说明文字用 **ink2**：向导的说明既有落在卡片（surface）上的、也有落在分栏小面板
		  //   （surface2）上的，而 ink3 在小面板那层只有 4.34:1。两处都用 ink2（≥4.86:1）——
		  //   一个颜色在两种底上都安全，胜过"看情况换一个色"。
		  return jsx("span", { key: "h", style: { display: "block", marginTop: T.s2, fontSize: "11.5px", color: T.ink2, lineHeight: 1.6 }, children: hint });
		}

		/**
		 * 后端那句话点了哪个字段名，就把红框画到哪一个上。
		 *
		 * ⚠️ 只在**后端自己那句话**里认字段名（`id` / `host` / `port`，与后端的写法逐字一致）：
		 *    它说"缺少 id 或 host"⇒ 两个框都红；说"port 必须在 1..65535"⇒ 只有端口红；
		 *    说"字段含控制字符"（没点名字）⇒ 一个框都不红，整句留在步骤说明里。
		 *    **绝不**在前端另写一份形状规则去判"这个 id 合不合法"——那是后端的活（见文件头的纪律③）。
		 */
		function wizardFieldErrors(message) {
		  const text = String(message ?? "");
		  const out = {};
		  ["id", "host", "port"].forEach(function (name) {
		    if (new RegExp("\\b" + name + "\\b").test(text)) out[name] = text;
		  });
		  return out;
		}

		/**
		 * 向导里那条**步骤级回执**：正文只说人话，原话另存一份给「技术细节」折叠。
		 *
		 * ⚠️ 为什么不直接把 `describeCall` 的结果上屏：它会把 `error=<code>` / `state=<原值>`
		 *    拼进同一句，而这一屏的正文**不许**出现内部标识符（Phase 2 定下的层级）——
		 *    正文留后端那句 message，`code` 与原始字段名留在折叠里，排障时照样对得上。
		 * ⚠️ tone 只有三档（muted / ok / danger）：它是**回执行**，不是提示条（提示条是 WizNote）。
		 */
		function wizNote(result, okText) {
		  if (result.body.error !== undefined) {
		    const e = result.body.error;
		    return { tone: "danger", text: String(e.message ?? "调用失败"), raw: describeCall(result).text };
		  }
		  if (!result.ok) {
		    const up = result.body.response ?? {};
		    return { tone: "danger", text: String(up.message ?? "后端拒绝了这次调用"), raw: describeCall(result).text };
		  }
		  return { tone: "ok", text: okText, raw: describeCall(result).text };
		}

		/**
		 * 一条**失败**（设计稿 03 的 `.fail`）：语气 + 标题 + 一句人话 + 「口令发出去了吗」+ 该做什么。
		 *
		 * ⚠️ 四类失败进来的 `kind` 各不相同（见 CRED_TEST_KIND）⇒ 左色条、标题图标、语气都不一样；
		 *    认不出的 code 落中性档，标题直说"不在已知的四类里"，**不猜它是哪一类**。
		 */
		function WizFail(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const kind = props.kind ?? null;
		  const pair = wizTone(kind === null ? "neutral" : kind.tone);
		  return jsxs("div", {
		    "data-oecm-spike": "wizard-fail",
		    "data-fail-kind": props.code === "" ? undefined : props.code,
		    style: {
		      display: "grid", gap: T.s2, marginTop: T.s3, padding: T.s3 + " " + T.s4,
		      border: "1px solid " + pair.line, borderLeft: "3px solid " + pair.bar,
		      borderRadius: T.rCtl, background: pair.bg,
		    },
		    children: [
		      jsxs("div", { key: "h", style: { display: "flex", alignItems: "center", gap: T.s2, fontSize: "12.5px", fontWeight: 620, color: T.ink }, children: [
		        jsx("span", { key: "i", "aria-hidden": "true", style: { color: pair.icon }, children: wizIcon(kind === null ? "warn" : kind.icon, 14) }),
		        jsx("span", { key: "t", children: kind === null ? "后端拒绝了这次测试（原因不在已知的四类里）" : kind.title }),
		      ] }),
		      jsx("p", { key: "p", style: { margin: 0, fontSize: "12px", lineHeight: 1.65, color: T.ink2 }, children: props.text }),
		      kind === null ? null : jsx("div", { key: "m", style: { fontSize: "11.5px", color: T.ink3 }, children: kind.meta }),
		      kind === null ? null : jsxs("div", { key: "a", style: { display: "flex", alignItems: "center", gap: T.s2, fontSize: "11.5px", fontWeight: 600, color: T.ink }, children: [
		        jsx("span", { key: "i", "aria-hidden": "true", style: { color: T.ink3 }, children: wizIcon("arrow", 12) }),
		        jsx("span", { key: "t", "data-oecm-spike": "wizard-fail-todo", children: kind.todo }),
		      ] }),
		    ],
		  });
		}

		/**
		 * 加设备向导（三步）。
		 *
		 * ★★ 三步：**① 连接信息 → ② 指纹（自动取 + 人工核对确认）→ ③ 凭据（先测后写）**。
		 * ★★ **整条流程里第一次写设备表发生在最后一步**（产品方要求）：
		 *    ① 只做本地校验、不发请求；② 用**无状态** `trust/probe-host`（设备还不存在）；
		 *    ③ 用**无状态** `credentials/test-host`。按「完成」才依次
		 *       `POST /api/devices`（带 `hostKey` = 第 ② 步展示的完整指纹）→ 写凭据；
		 *       写失败（或创建回来的状态不是 CONFIRMED）⇒ `DELETE /api/devices?id=` 撤销刚创建的那台。
		 *    ⇒ 半途放弃的向导**不会**在设备表里留下一条 `PENDING_TRUST` 残骸。
		 * ★★ 上一步（②③）：回退时**不丢已经填过的连接信息**，也不丢已经取到的指纹；
		 *    再往前时若连接输入没变，不会重新取指纹。
		 * ★★ ③ 凭据是「**先测后写**」：用户填的这一份必须先经 `POST /api/devices/credentials/test-host`
		 *    在**这台设备上**真的认证通过，「完成（写入凭据）」才可点；改过用户名/口令/连接输入 ⇒
		 *    那份回执作废，必须重测。测试与写入在后端**共用同一套判定**，不会出现"测试说能通、
		 *    写入却失败"的漂移。
		 * ★★ **取指纹失败**：正文只放后端自己那句话（逐字，不另编诊断）+「重新取指纹」；
		 *    原来的"手填指纹"退路已按产品要求**删除**（连同 `manual=true` 的处理）。
		 * ★★ **输入变了 ⇒ 旧指纹与旧测试回执都作废**：id / host / port 任一改动，已经取到的指纹、
		 *    勾选与凭据测试回执立刻清空（旧指纹绝不能被拿去确认新输入；旧测试也不能放行新连接）。
		 * ⚠️ 防盲签没有松：第 ② 步展示的、最后作为 `hostKey` 提交的，都是 `probe.fingerprint` 这一个串。
		 * ⚠️ **滚动**：本组件**自己不滚**（不设高度、不设 overflow）——它挂在添加设备页的唯一滚动体里，
		 *    另起一个滚动容器会变成"滚动条套滚动条"（文件头 ① 的那条 idiom，t39）。
		 * ⚠️ 内部标识符（路由、wire 名、原始 code）**只出现在**每屏的「技术细节（后端原始字段）」折叠里；
		 *    正文里说的是人话。四类失败那一块尤其如此：正文说"该做什么"，code 在折叠里等排障。
		 * ⚠️ **自动取指纹只发一次**：`probedFor` 记下"已经为哪一组连接输入取过"，
		 *    重渲染 / 回到本步 / 前后切换都不会再自动发第二次（见下面的 useEffect）。
		 */
		function AddDeviceWizard(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;

		  const [step, setStep] = React.useState(1);
		  // ⚠️ 表单里**没有** vendor / model（后端设备项已无这两个字段；POST 的 payload 也不再带它们）
		  const [form, setForm] = React.useState({ id: "", host: "", port: "830" });
		  /**
		   * 第 ① 步的**字段级**错误：本地校验的结果（最后一步创建时后端点名字的那句话也放这里）。
		   * ⚠️ 第 ① 步**没有后端调用** —— 设备要到第 ③ 步按「完成」才创建；校验规则与后端
		   *    `DeviceTable.ID_PATTERN` / 端口范围保持同一套（这里是本地预检，不是第二个真相：
		   *    创建时后端仍会再判一次，它的原话照旧上屏）。
		   */
		  const [fieldErrors, setFieldErrors] = React.useState({});
		  /** 第 ① 步这一趟被本地校验拒过吗（只为卡片头那个胶囊，状态要说实话）。 */
		  const [connRejected, setConnRejected] = React.useState(false);
		  /**
		   * 第 ③ 步「完成」收到 409 `device_exists` 后：**停在原步**（不把失败带到下一屏），
		   * 并给一个回到第 ① 步改 id 的出口 —— 不自动重试、不覆盖已有设备。
		   */
		  const [idExists, setIdExists] = React.useState(false);
		  /** 取到的指纹（后端 probe 的 response 原样）。null = 还没取到。 */
		  const [probe, setProbe] = React.useState(null);
		  /**
		   * 取指纹失败时**后端那句话**（逐字）；null = 没有失败。
		   * ⚠️ 正文只显示这一句，不另编诊断。原始 code / 字段另存 `probeRaw`，只进「技术细节」折叠。
		   */
		  const [probeError, setProbeError] = React.useState(null);
		  /** 上一次取指纹的后端原话（`error=<code>` 那一串），只进折叠。 */
		  const [probeRaw, setProbeRaw] = React.useState("");
		  /** 正在取指纹（就地忙态；同时用来挡住并发触发）。 */
		  const [probing, setProbing] = React.useState(false);
		  const [checked, setChecked] = React.useState(false);
		  const [cred, setCred] = React.useState({ username: "", password: "" });
		  // ★★ 连接测试的**归属**（这一版凭据通过没通过）——用版次表示，而不是"再存一份口令去比对"：
		  //    口令在本组件里不许多留一份副本。
		  //      credRev  ：每改一次用户名/口令/连接输入 +1（见 editCred / editForm）
		  //      passedRev：记「**哪一版**通过了测试」；与 credRev 不等 ⇒ 那份回执一律作废
		  //   ⚠️ 测试是**异步**的 ⇒ 回执里必须记下它自己是哪一版的（`credTest.rev`），
		  //      回来时与当时的 credRev 对不上就**不显示**（否则界面上会留下一行"通过了"，
		  //      而它描述的那份凭据已经被用户改掉了）。
		  const [credRev, setCredRev] = React.useState(0);
		  const [passedRev, setPassedRev] = React.useState(-1);
		  // 测试回执：null=还没测过；{ rev, state: "testing" | "passed" | "failed", text, code, raw }
		  //   text = **人话**那一句（正文）；code / raw = 后端与宿主的原话（只进「技术细节」折叠）
		  const [credTest, setCredTest] = React.useState(null);
		  const [note, setNote] = React.useState(null);
		  /** 哪一格控件有焦点（焦点环：内联样式够不着 `:focus`，见 wizCtlStyle）。 */
		  const [focusKey, setFocusKey] = React.useState("");
		  /**
		   * 写动作的**同步**闸门：同一个 tick 里连点两下不会再发一次请求。
		   * ⚠️ 用 ref 而不是 state：`disabled` 要靠一次重渲染才生效，而双击的第二次点击
		   *    可能在重渲染之前就进来了（那会真的创建两次）。
		   */
		  const busy = React.useRef(false);
		  /**
		   * 已经为**哪一组连接输入**自动取过指纹（签名 = id + host + port）。
		   * ⚠️ 这是"自动取指纹只发一次"的唯一闸门：重渲染不会发、来回切步也不会发；
		   *    只有 id/host/port 变了（`editForm` 清空它）才会为新的输入再自动发一次。
		   */
		  const probedFor = React.useRef("");
		  /**
		   * 取指纹请求的**递增值**：输入一变就 +1。
		   * ⚠️ 请求是异步的 —— 旧输入的那一份回来时，若 `probeSeq` 已经变了，就**丢弃**它：
		   *    否则界面会把"旧对端的指纹"挂到"新输入"上，而那个指纹从没为新的输入取过。
		   */
		  const probeSeq = React.useRef(0);
		  /** 同步闸门：同一个 tick 里重复触发（双击 / effect 重跑）不会再发一次取指纹。 */
		  const probingNow = React.useRef(false);

		  /**
		   * 归一化后的连接输入：trim 掉两端空白；端口留空按后端的缺省 830 处理。
		   * ⚠️ 与后端同一套规则（`parseBody` 先 trim，`port.toIntOrNull() ?: 830`）——
		   *    本地校验只是提前把话说清，创建时后端仍会再判一次。
		   */
		  const connOf = function (f) {
		    const rawPort = f.port.trim() === "" ? "830" : f.port.trim();
		    const port = /^\d+$/.test(rawPort) ? Number(rawPort) : NaN;
		    return { id: f.id.trim(), host: f.host.trim(), port: Number.isInteger(port) ? String(port) : rawPort };
		  };

		  /** 第 ① 步的本地校验；返回 `{字段: 一句话}`（空对象 = 通过）。 */
		  const connectionErrors = function (c) {
		    const errors = {};
		    if (c.id === "") errors.id = "请填写设备 id。";
		    else if (!/^[A-Za-z0-9_-]{1,32}$/.test(c.id)) errors.id = "设备 id 只允许字母、数字、下划线与连字符，长度 1 到 32。";
		    if (c.host === "") errors.host = "请填写主机（IP 或域名）。";
		    else if (/[\u0000-\u001f\u007f]/.test(c.host)) errors.host = "主机里不能有控制字符。";
		    if (!/^\d+$/.test(c.port) || Number(c.port) < 1 || Number(c.port) > 65535) errors.port = "端口必须是 1 到 65535 之间的整数。";
		    return errors;
		  };

		  /** 一组连接输入的签名（自动取指纹的闸门按它比）。 */
		  const inputSig = function (c) {
		    return c.id + "\u0000" + c.host + "\u0000" + c.port;
		  };

		  const editForm = function (key, value) {
		    setForm(function (f) { const n = Object.assign({}, f); n[key] = value; return n; });
		    if (key === "id" || key === "host" || key === "port") {
		      // ★★ 连接输入变了 ⇒ 已经取到的指纹**立刻作废**（连同"与设备控制台核对过"的勾选）。
		      //    理由很硬：那份指纹是从**旧的** id/host/port 那台对端取来的；留着它，用户就能拿
		      //    旧指纹去确认新输入 —— 而那正是防盲签要拦住的形态。
		      //    正在飞的请求也一并作废（`probeSeq`）：它回来时描述的是旧输入，不能显示在新输入上。
		      probeSeq.current += 1;
		      probingNow.current = false;
		      probedFor.current = "";
		      setProbe(null);
		      setProbeError(null);
		      setProbeRaw("");
		      setProbing(false);
		      setChecked(false);
		      // ★ 凭据测试也是**针对这一组连接**做的（无状态测试用 host/port）：连接一变，
		      //   那份"通过了"同样作废 —— 否则会拿 A 设备的测试结果去写入 B 设备。
		      setCredRev(function (n) { return n + 1; });
		      setPassedRev(-1);
		      setCredTest(null);
		      setIdExists(false);
		    }
		  };

		  /**
		   * 改用户名 / 口令：**同时**作废上一次测试回执。
		   *
		   * ⚠️ 没有这一步就会出现最要命的那种形态：拿 A 口令测得"通过" ⇒ 用户把口令改成 B
		   *    ⇒ 点「完成」把 B 写进去 —— 那个"通过"根本没测过 B（旧回执被当成了新凭据的通行证）。
		   */
		  const editCred = function (key, value) {
		    setCred(function (c) { const n = Object.assign({}, c); n[key] = value; return n; });
		    setCredRev(function (n) { return n + 1; });
		  };

		  /**
		   * 第 ① 步的「下一步」：**只在本地校验**，不发任何请求。
		   *
		   * ★★ 产品方要求「最后一步才建设备」：曾经的实现在这里 `POST /api/devices`，于是用户
		   *    半途放弃会在设备表里留下一条 `PENDING_TRUST` 残骸（「未完成整个添加设备流程时，
		   *    这个设备就能在设备列表看见了」）。现在第 ① 步一个写动作都没有。
		   */
		  const stepOne = function () {
		    const c = connOf(form);
		    const errors = connectionErrors(c);
		    setFieldErrors(errors);
		    if (Object.keys(errors).length > 0) {
		      setConnRejected(true);
		      // 2026-11 裁决：字段级错误已经逐条标红，不再加一句汇总。
		      setNote({ tone: "danger", text: "" });
		      return;
		    }
		    setConnRejected(false);
		    setIdExists(false);
		    setNote(null);
		    setStep(2);
		  };

		  /**
		   * 取一次指纹（**自动触发**与「重新取指纹」共用这一条路）。
		   *
		   * ★ 用**无状态**的 `trust/probe-host`（设备还不存在）：报文只有 host/port，不读不写设备表。
		   * ⚠️ 一进来就把 `probedFor` 写成当前输入的签名：它同时挡住并发与重渲染 ——
		   *    effect 依赖的是 step + 三个输入，签名没变就什么都不发。
		   * ⚠️ 失败只把**后端那句话**放进 `probeError`（正文）与 `probeRaw`（折叠）：
		   *    前端不替它解释"为什么失败"。
		   */
		  const runProbe = function () {
		    if (probingNow.current === true) return;
		    const c = connOf(form);
		    const errors = connectionErrors(c);
		    if (errors.host !== undefined || errors.port !== undefined) return;
		    probingNow.current = true;
		    const seq = probeSeq.current + 1;
		    probeSeq.current = seq;
		    probedFor.current = inputSig(c);
		    setProbing(true);
		    setProbeError(null);
		    setProbeRaw("");
		    // ★ 重新取的时候先把旧指纹撤下：不能一边转圈一边还显示上一份可确认的指纹。
		    setProbe(null);
		    setChecked(false);
		    callJson(ROUTES.DEVICE_PROBE_HOST, { method: "POST", body: { host: c.host, port: c.port } }).then(function (r) {
		      // ★ 输入在这一趟飞行途中变了 ⇒ 这份回执属于旧输入，直接丢弃（见 editForm 的注释）。
		      if (probeSeq.current !== seq) return;
		      probingNow.current = false;
		      setProbing(false);
		      if (!r.ok) {
		        const n = wizNote(r, "");
		        setProbeError(n.text);
		        setProbeRaw(n.raw);
		        return;
		      }
		      setProbe(r.body.response ?? {});
		    });
		  };

		  /**
		   * ★★ 进入第 ② 步 ⇒ 自动取指纹，**恰好一次**。
		   *
		   * 闸门是 `probedFor`（不是 step 本身）：effect 的依赖是 step + id/host/port，
		   * 重渲染、回到第 ② 步（输入没变）都不会再发；只有输入改了（`editForm` 清空签名）
		   * 才会为新的输入再自动发一次。
		   */
		  React.useEffect(function () {
		    if (step !== 2) return;
		    if (probedFor.current === inputSig(connOf(form))) return;
		    runProbe();
		  }, [step, form.id, form.host, form.port]);

		  /**
		   * 第 ② 步的「下一步」：**不发请求**，只把这一份指纹带到最后一步。
		   *
		   * ★ 指纹的"确认"现在与创建是**同一个动作**：最后一步 `POST /api/devices` 带上
		   *   `hostKey`（就是这一页展示的完整指纹），后端据此直接把设备建为 CONFIRMED。
		   *   ⇒ 不再有单独一次 `trust/confirm` 写（那需要设备已经存在，与"最后一步才建设备"冲突）。
		   * ⚠️ 防盲签没有松：下一页展示的、最后提交的，都是 `probe.fingerprint` 这一个字符串。
		   */
		  const stepConfirm = function () {
		    if (checked !== true || probe === null || textOf(probe.fingerprint) === "") return;
		    setNote(null);
		    setStep(3);
		  };

		  /**
		   * ★★ 「测试连接」：拿**用户刚填的这一份**凭据去设备上真的认证一次
		   *    （上游 `POST /api/devices/credentials/test-host`；无状态，**只验证、不落库**）。
		   *
		   * ⚠️ 为什么不用按设备 id 的那条测试路由：设备要到「完成」才创建，而那条路由要求
		   *    设备已在表里 —— 用它会把向导卡死（404 no_device），或者逼前端先偷偷建设备。
		   *    无状态版本收 host/port，正好匹配"设备还不存在"这一步。
		   * ⚠️ 后端若还没部署这条路由：如实显示它的原话（失败就是失败），**绝不伪造通过**；
		   *    「完成」的闸门（[canFinishCredential]）保持不变。
		   * ⚠️ 失败按**四个 422 code** 分开说话（见 CRED_TEST_FAIL 与 CRED_TEST_KIND）：其中
		   *    `credential_host_key_failed` 的正确反应是**停手带外核对**，不是重试；
		   *    把它和"口令打错了"混成一句，等于把两个相反的动作指成同一个。
		   * ⚠️ 回执分两半：`text` 是人话（上屏），`code` / `raw` 是原话（只进「技术细节」折叠）。
		   */
		  const stepTest = function () {
		    const rev = credRev;
		    const c = connOf(form);
		    setCredTest({ rev: rev, state: "testing", text: "正在用这一份凭据连到设备上测试（只测试：不写入、不落库）…", code: "", raw: "" });
		    // ★ `hostKey` 必须一起发：无状态测试没有设备记录里的锚，后端要靠这个指纹才肯把口令
		    //   发给对端（不发 ⇒ 422 credential_no_trust_anchor，一个字节都不发）。它取自第 ② 步
		    //   那一份**人工核对过**的完整指纹 —— 与最后创建时提交的是同一个字符串。
		    callJson(ROUTES.DEVICE_CREDENTIAL_TEST_HOST, {
		      method: "POST",
		      body: {
		        host: c.host,
		        port: c.port,
		        hostKey: textOf(probe && probe.fingerprint),
		        username: cred.username,
		        password: cred.password,
		      },
		    }).then(function (r) {
		      if (!r.ok) {
		        // ★ 失败 ⇒ 连"上一次通过"也一并作废（「完成」必须回到禁用）
		        setPassedRev(-1);
		        // ⚠️ 两种错误形状分得开（沿用 callJson 的纪律）：
		        //    宿主半边自己的错误（连不上 OECM / 令牌读不到 / 上游没有这条路由）没有 response；
		        //    上游的拒绝则带它自己的 code 与原话。
		        if (r.body.error !== undefined) {
		          const e = r.body.error;
		          setCredTest({
		            rev: rev,
		            state: "failed",
		            // ★ 这一条**不是**四类凭据判定里的任何一类：请求根本没到设备（或路由不存在）。
		            //   说成"口令错了"会把人指去改口令（而该查的是网络/部署）⇒ 只说"没能发出去"。
		            text: "测试没能发出去：" + String(e.message ?? "调用失败") + " —— 这一条不属于四类凭据判定（请求根本没到设备）。",
		            code: "",
		            raw: String(e.code ?? "") + (e.detail ? " · " + String(e.detail) : ""),
		          });
		          return;
		        }
		        const up = r.body.response ?? {};
		        const code = typeof up.error === "string" ? up.error : "";
		        const why = credFailReason(code);
		        const backendMessage = typeof up.message === "string" ? up.message.trim() : "";
		        setCredTest({
		          rev: rev,
		          state: "failed",
		          // ★ 认不出的失败**只说后端那句话**（例如 404 no_device）——不替它编原因，也不造假通过。
		          text: why === null
		            ? (backendMessage !== ""
		              ? backendMessage
		              : (code === "" ? "后端拒绝了这次测试，且没有给出错误码。" : "后端拒绝了这次测试，原因不在已知的四类里。请把「技术细节」里的后端原话交给排障的人。"))
		            : why,
		          code: code,
		          raw: describeCall(r).text,
		        });
		        return;
		      }
		      const up = r.body.response ?? {};
		      setPassedRev(rev);
		      setCredTest({
		        rev: rev,
		        state: "passed",
		        // ★ 成功行说清两件事：这一份**在这台设备上**认证通过、以及**口令没有被保存**
		        text: "这一份凭据已经在这台设备上认证通过；口令没有被保存。现在可以点「完成（写入凭据）」。",
		        code: "",
		        raw: "username_len=" + textOf(up.username_len) + " · password_len=" + textOf(up.password_len),
		      });
		    });
		  };

		  /**
		   * ★★ 「完成（写入凭据）」：**这是整条流程里第一次写设备表**，顺序是硬要求。
		   *
		   *   ① `POST /api/devices`（带 `hostKey` = 第 ② 步展示的完整指纹）⇒ 设备创建即 CONFIRMED；
		   *   ② `POST /api/devices/credentials` ⇒ 写入刚测过的那一份凭据；
		   *   ③ ②失败（或①回来的状态不是 CONFIRMED）⇒ `DELETE /api/devices?id=` **撤销刚创建的那台**。
		   *
		   * ⚠️ 补偿是必须的：没有它，一次凭据写入失败会留下"设备在表里、却没有可用凭据"的半成品，
		   *    而用户会以为添加失败（界面上下一步该做什么也说不清了）。
		   * ⚠️ 409 `device_exists` **不重试、不覆盖**：停在第 ③ 步，原话上屏，让用户回第 ① 步改 id。
		   * ⚠️ 口令在写入尝试后**立即从组件状态清空**（无论成败）；失败时"测试通过"的回执也作废。
		   */
		  const stepWrite = async function () {
		    if (busy.current === true) return;
		    busy.current = true;
		    const c = connOf(form);
		    const fp = textOf(probe && probe.fingerprint);
		    setNote({ tone: "muted", text: "正在创建设备…" });
		    try {
		      const created = await callJson(ROUTES.DEVICES, {
		        method: "POST",
		        body: { id: c.id, host: c.host, port: c.port, hostKey: fp },
		      });
		      const createdNote = wizNote(created, "设备已创建（信任已确认）。");
		      if (!created.ok) {
		        // ★ 409 = id 已被占用：**停在第 ③ 步**（不把失败带到下一屏，也不自动重试）。
		        if (created.status === 409) setIdExists(true);
		        setFieldErrors(wizardFieldErrors(createdNote.text));
		        setNote({
		          tone: "danger",
		          text: createdNote.text + (created.status === 409
		            ? " 请回到第 ① 步换一个设备 id。"
		            : " 设备没有创建，可以改完再试。"),
		          raw: createdNote.raw,
		        });
		        return;
		      }
		      const createdUp = created.body.response ?? {};
		      // ★ 过渡期防护：后端还没接受 `hostKey` 时设备会是 PENDING_TRUST。绝不在这种状态下
		      //   去写凭据（写入那条路由会以 no_trust_anchor 拒绝，而且会留下半台设备）⇒ 当场撤销。
		      if (textOf(createdUp.state) === "PENDING_TRUST") {
		        setNote({ tone: "muted", text: "正在撤销刚创建的设备…" });
		        const undone = await callJson(ROUTES.DEVICES + "?id=" + encodeURIComponent(c.id), { method: "DELETE" });
		        const undoneNote = wizNote(undone, "已撤销刚创建的设备。");
		        setNote({
		          tone: "danger",
		          text: "后端没有把设备建为「已确认信任」，所以凭据没有写入；" +
		            (undone.ok ? "刚创建的设备已撤销，设备表里不会留下半台设备。" : "撤销也失败了：设备 " + c.id + " 可能还在设备表里，请手动删除。"),
		          raw: createdNote.raw + "；" + undoneNote.raw,
		        });
		        setCredTest(null);
		        setPassedRev(-1);
		        return;
		      }

		      setNote({ tone: "muted", text: "正在写入凭据…" });
		      const written = await callJson(ROUTES.DEVICE_CREDENTIALS, {
		        method: "POST",
		        body: { id: c.id, username: cred.username, password: cred.password },
		      });
		      const writtenNote = wizNote(written, "完成：设备已创建，凭据已写入。");
		      // ★ 提交后**立即清空**组件状态里的口令（不进任何存储）
		      setCred({ username: "", password: "" });
		      // ★ 写入这一路自己也带着验证：失败 ⇒ 那一版"测试通过"的回执一并作废（口令已清空，必须重填重测）
		      setCredRev(function (n) { return n + 1; });
		      setPassedRev(-1);
		      if (!written.ok) {
		        const up = written.body.response ?? {};
		        const why = credFailReason(typeof up.error === "string" ? up.error : "");
		        setNote({ tone: "muted", text: "正在撤销刚创建的设备…" });
		        const undone = await callJson(ROUTES.DEVICES + "?id=" + encodeURIComponent(c.id), { method: "DELETE" });
		        const undoneNote = wizNote(undone, "已撤销刚创建的设备。");
		        setNote({
		          tone: "danger",
		          text: (why === null ? "" : why + " ") + writtenNote.text + " " +
		            (undone.ok
		              ? "凭据没有写入，刚创建的设备已撤销，设备表里不会留下半台设备。"
		              : "撤销刚创建的设备也失败了：设备 " + c.id + " 可能还在设备表里，请手动删除。"),
		          raw: writtenNote.raw + "；" + undoneNote.raw,
		        });
		        setCredTest(null);
		        return;
		      }
		      setCredTest(null);
		      setNote(writtenNote);
		      setStep(4);
		    } finally {
		      busy.current = false;
		    }
		  };

		  /**
		   * 一个输入控件：钩子、焦点状态、三种外观都在这里，四处调用共用。
		   *
		   * ⚠️ 钩子是 `wizard-<key>`（拼出来的，不是写字面量）：id / host / port / username /
		   *    password 五个 —— 与改版前**逐个同名**（测试按这些名字取控件）。
		   *    "手填指纹"那一格已随退路一起删除（不再有 manual-fingerprint）。
		   */
		  const input = function (key, opts) {
		    const o = opts ?? {};
		    const bad = fieldErrors[key] !== undefined;
		    const style = o.plain === true ? wizCtlStyle(bad, focusKey === key) : wizCtlMono(wizCtlStyle(bad, focusKey === key));
		    return jsx("input", {
		      "data-oecm-spike": "wizard-" + key,
		      type: o.type ?? "text",
		      value: o.value,
		      placeholder: o.placeholder,
		      autoComplete: o.autoComplete,
		      "aria-invalid": bad ? "true" : undefined,
		      onChange: o.onChange,
		      onFocus: function () { setFocusKey(key); },
		      onBlur: function () { setFocusKey(function (k) { return k === key ? "" : k; }); },
		      style: style,
		    });
		  };

		  /** 一格**可填**的表单（设计稿 03 的 `.field`）：标签在上、控件、说明/错误在控件下方。 */
		  const formField = function (key, label, opts) {
		    const o = opts ?? {};
		    const bad = fieldErrors[key] !== undefined;
		    return jsxs("label", {
		      key: key,
		      "data-oecm-spike": "wizard-field-" + key,
		      "data-bad": bad ? "true" : "false",
		      style: { display: "block", marginBottom: T.s4 },
		      children: [
		        wizLabelRow(label, Object.assign({ key: key }, o), bad),
		        o.control,
		        wizHintRow(key, o.hint, fieldErrors[key]),
		      ],
		    });
		  };

		  /**
		   * 一个勾选框行（设计稿 03 的 `.check`）：**真的** checkbox，不是一个说明文字。
		   *
		   * ⚠️ 钩子：`wizard-ack`（与设备控制台核对过）—— 名字与改版前一致，测试在它上面派发 onChange。
		   *    "改为手填指纹"那一行（`wizard-manual-mode`）已随退路一起删除。
		   * ⚠️ `desc` 可以省略（第 ② 步只留这一句标题 —— 这一屏不摆解释性散文）。
		   */
		  const checkRow = function (key, title, desc, on, onChange) {
		    return jsxs("label", {
		      key: key,
		      style: WIZ_CHECK,
		      children: [
		        jsx("input", {
		          key: "i",
		          "data-oecm-spike": "wizard-" + key,
		          type: "checkbox",
		          checked: on,
		          onChange: onChange,
		          style: { flex: "none", width: "15px", height: "15px", margin: "2px 0 0", accentColor: T.brand, cursor: "pointer" },
		        }),
		        jsxs("span", { key: "t", style: { minWidth: 0 }, children: [
		          jsx("span", { key: "t", style: { display: "block", fontSize: "12.5px", fontWeight: 560, color: T.ink }, children: title }),
		          desc === undefined || desc === "" ? null : jsx("span", { key: "d", style: { display: "block", marginTop: "4px", fontSize: "11.5px", color: T.ink3, lineHeight: 1.6 }, children: desc }),
		        ] }),
		      ],
		    });
		  };

		  /** 卡片头：这一步叫什么 + 一句提示 + 右端的状态胶囊（提示与胶囊都可以省掉）。 */
		  const cardHead = function (title, hint, pillTone, pillText) {
		    return jsxs("div", {
		      key: "h",
		      style: WIZ_CARD_H,
		      children: [
		        jsx("h2", { key: "t", style: { margin: 0, fontSize: "14px", fontWeight: 620, letterSpacing: "-.005em" }, children: title }),
		        hint === "" ? null : jsx("span", { key: "n", style: { fontSize: "12px", color: T.ink3 }, children: hint }),
		        jsx("div", { key: "s", style: { flex: 1 } }),
		        pillText === "" ? null : jsx(Pill, { key: "p", slot: "wizard-step-pill", tone: pillTone, children: pillText }),
		      ],
		    });
		  };

		  /** 「技术细节（后端原始字段）」：内部标识符（路由、wire 名、原始 code）只在这里出现。 */
		  const techFold = function (key, summary, rows) {
		    // ★ 上一次调用的**原话**（`error=<code>` / `state=<原值>` / 后端补的字段）挂在本步的折叠里：
		    //   正文那句是人话，排障要的那一串在这里，两样都不丢。
		    const all = note !== null && typeof note.raw === "string" && note.raw !== ""
		      ? rows.concat([["上一次调用的后端原话", note.raw]])
		      : rows;
		    return jsxs("details", {
		      key: key,
		      "data-oecm-spike": "wizard-tech-" + key,
		    className: "oecm-tech",
		      style: { borderTop: "1px solid " + T.line },
		      children: [
		        jsxs("summary", {
		          key: "s",
		          style: {
		            cursor: "pointer", userSelect: "none", listStyle: "none",
		            display: "flex", alignItems: "center", gap: "7px", padding: "11px " + T.s5,
		            fontSize: "12px", color: T.ink3,
		          },
		          children: [
		            jsx("span", { key: "c", "aria-hidden": "true", style: { display: "inline-block", fontSize: "10px" }, children: "▶" }),
		            jsx("span", { key: "t", children: summary }),
		          ],
		        }),
		        jsx("div", {
		          key: "b",
		          style: { padding: "0 " + T.s5 + " " + T.s4, display: "grid", gap: "7px" },
		          children: all.map(function (r, i) {
		            return jsx(TechRow, { key: String(i), slot: "wizard-tech-row-" + key + "-" + String(i), label: r[0], value: r[1] });
		          }),
		        }),
		      ],
		    });
		  };

		  // ── 步骤条：3 格；已完成打勾（含读屏文字）、当前步高亮、未来步中性 ──────────
		  // ⚠️ 第 ④ 屏（完成）用 `4`：三步**全部**打勾、没有"当前步"。
		  //    写成 `Math.min(step, 3)` 会把第 ③ 步永远留成"当前"—— 完成屏上那看起来像"还差一步"。
		  const curStep = step >= 4 ? 4 : step;
		  const stepsEl = jsx("ol", {
		    "data-oecm-spike": "wizard-steps",
		    style: WIZ_STEPS,
		    children: WIZARD_STEPS.map(function (s, i) {
		      const n = i + 1;
		      const state = n < curStep ? "done" : n === curStep ? "cur" : "next";
		      const box = Object.assign({}, WIZ_STEP_BOX);
		      const chip = Object.assign({}, WIZ_STEP_CHIP);
		      if (state === "done") {
		        box.border = "1px solid " + T.okLine;
		        chip.background = T.okBg;
		        chip.border = "1px solid " + T.okLine;
		        chip.color = T.okInk;
		      } else if (state === "cur") {
		        box.border = "1px solid " + T.brand;
		        box.background = T.brandBg;
		        box.boxShadow = "none";
		        // ⚠️ 圆牌**不填实心 brand**：11.5px 的白字落在实心上实测只有 **4.23:1**（AA 小字要 4.5:1）。
		        //    改成"淡底 + 量过对比度的那一档字"（与已完成那格同法），当前步由**卡片**的
		        //    描边与底色承担（那两样是图形，不受文字对比度约束）。
		        chip.background = T.brandBg;
		        chip.border = "1px solid " + T.brand;
		        chip.color = T.infoInk;
		      }
		      return jsxs("li", {
		        key: String(n),
		        "data-oecm-spike": "wizard-step-" + String(n),
		        "data-state": state,
		        "aria-current": state === "cur" ? "step" : undefined,
		        style: box,
		        children: [
		          jsx("span", {
		            key: "n",
		            style: chip,
		            children: state === "done"
		              ? [wizIcon("check", 12), jsx("span", { key: "sr", style: WIZ_SR, children: "已完成" })]
		              : String(n),
		          }),
		          jsxs("span", { key: "x", style: { minWidth: 0 }, children: [
		            jsx("span", {
		              key: "t",
		              style: {
		                display: "block", fontSize: "12.5px", lineHeight: 1.3,
		                fontWeight: state === "cur" ? 640 : 560,
		                // ⚠️ 当前步用 `infoInk` 而不是 `--o-brand`：后者是**填充**色（白底实测 4.23:1），
		                //    当 12.5px 正文用会掉到 AA 线下。令牌层里没有单独的 brand-ink，而
		                //    `--o-info-ink` 与 `--o-brand` 在宿主那里**是同一个 token**
		                //    （state-business-primary），它才是量过对比度的那一档（≥4.5:1）。
		                color: state === "cur" ? T.infoInk : state === "done" ? T.ink2 : T.ink3,
		              },
		              children: s[0],
		            }),
		            jsx("span", {
		              key: "d",
		              style: { display: "block", fontSize: "11.5px", lineHeight: 1.35, color: state === "cur" ? T.infoInk : T.ink3 },
		              children: s[1],
		            }),
		          ] }),
		        ],
		      });
		    }),
		  });

		  // ── 四屏的正文 + 各屏的卡片 ────────────────────────────────────────────────
		  let body;
		  let head;
		  let fold;
		  let doneCard = null;

		  if (step === 1) {
		    head = cardHead(
		      "① 连接信息",
		      "NETCONF over SSH",
		      connRejected ? "danger" : "neutral",
		      connRejected ? "填写有误" : "待填写",
		    );
		    body = jsxs("div", { key: "s1", children: [
		      formField("id", "设备 id", {
		        required: true,
		        help: "它同时是设备表里的文件名 —— 长度与字符集由后端最终判定。",
		        // 2026-11 裁决：合法字符集与长度由**报错**承担（见校验），不常驻解释。
		        hint: null,
		        // 2026-11 裁决：删掉示例占位符 —— 它看起来像"已填好"，与下面的"请填写设备 id"自相矛盾
		        // （真渲染时用户第一反应是"我明明填了"）。必填标记 + 字段报错足够表达格式。
		        control: input("id", { value: form.id, placeholder: "", onChange: function (e) { editForm("id", e.target.value); } }),
		      }),
		      formField("host", "主机", {
		        required: true,
		        // 占位符已同时给出两种形态（IP / 域名），不必再写一句。
		        hint: null,
		        control: input("host", { value: form.host, placeholder: "", onChange: function (e) { editForm("host", e.target.value); } }),
		      }),
		      formField("port", "端口", {
		        // 默认值 830 已经填在框里，这句话是重复。
		        hint: null,
		        // 端口有默认值 830（已填在框里），占位符是重复。
		        control: input("port", { value: form.port, placeholder: "", onChange: function (e) { editForm("port", e.target.value); } }),
		      }),
		      jsxs("div", { key: "a", style: WIZ_ACTIONS, children: [
		        jsx(Button, {
		          key: "n", "data-oecm-spike": "wizard-next-1", variant: "primary", size: "md",
		          icon: wizIcon("arrow", 14), onClick: stepOne, children: "下一步：取指纹",
		        }),
		        // 2026-11 裁决：删"这一步不创建设备、也不发凭据"这类机制说明。
		      ] }),
		    ] });
		    fold = techFold("conn", "技术细节（后端原始字段）", [
		      ["本步的接口", "（没有请求）只在本地校验连接信息 —— 设备表在本步不会被写"],
		      ["校验项", "id 形状 · host 非空且无控制字符 · port 在 1..65535（留空按 830）"],
		      ["id 形状", "[A-Za-z0-9_-]{1,32}（与后端 DeviceTable.ID_PATTERN 同一条；创建时后端仍会再判）"],
		      ["创建设备的时机", "第 ③ 步按下「完成」才 POST oecm/devices（id · host · port · hostKey）"],
		      ["为什么推到最后", "半途放弃的向导不会在设备表里留下 PENDING_TRUST 残骸"],
		      ["本令牌能力", "device.manage · device.request"],
		    ]);
		  } else if (step === 2) {
		    const full = probe === null ? "" : textOf(probe.fingerprint);
		    // ★ 忙态在"指纹还没回来"时就显示：effect 在这一屏提交之后才触发，中间不能闪一屏空白。
		    const waiting = probing === true || (probe === null && probeError === null);
		    // ⚠️ `wizard-probe-result` / `data-trusted` 是改版前就有的钩子：它仍然包着
		    //    "这一趟 probe 带回了什么"，只是里面现在**只**放完整指纹（这一页只显示指纹）。
		    head = cardHead(
		      "② 指纹",
		      "",
		      "neutral",
		      waiting ? "正在取指纹" : probe !== null && full !== "" ? "已取到" : "没有取到",
		    );
		    body = jsxs("div", { key: "s2", children: [
		      probe !== null && full !== ""
		        ? jsx("div", {
		          key: "d",
		          "data-oecm-spike": "wizard-probe-result",
		          "data-trusted": String(probe.trusted),
		          style: { marginBottom: T.s4 },
		          children: jsx("div", {
		            "data-oecm-spike": "wizard-field-fp-full",
		            children: jsx("code", {
		              "data-oecm-spike": "wizard-full-fingerprint",
		              style: WIZ_FP_FOCUS,
		              children: full,
		            }),
		          }),
		        })
		        : null,
		      // 忙态：就地、最小 —— 只有一句"正在取指纹…"。
		      waiting
		        ? jsx("div", { key: "b", "data-oecm-spike": "wiz-probe-busy", style: WIZ_PROBE_BUSY, children: "正在取指纹…" })
		        : null,
		      // 失败：后端自己那句话（逐字，不另编诊断）+「重新取指纹」。
		      probeError !== null
		        ? jsxs("div", {
		          key: "e", "data-oecm-spike": "wiz-probe-failed", style: { display: "grid", gap: T.s3 },
		          children: [
		            jsx(WizNote, { slot: "wiz-probe-error", tone: "danger", children: probeError }),
		            jsx("div", { key: "r", children: jsx(Button, {
		              "data-oecm-spike": "wiz-probe-retry", variant: "outline", size: "md",
		              icon: wizIcon("refresh", 14), onClick: runProbe, children: "重新取指纹",
		            }) }),
		          ],
		        })
		        : null,
		      // 后端没回 fingerprint（不是失败，但这一屏没有可核对的东西）⇒ 只能重取。
		      probe !== null && full === ""
		        ? jsxs("div", {
		          key: "m", "data-oecm-spike": "wiz-probe-missing", style: { display: "grid", gap: T.s3 },
		          children: [
		            jsx("div", { key: "t", style: { fontSize: "12.5px", color: T.ink2, lineHeight: 1.7 }, children: "后端没有返回完整指纹。" }),
		            jsx("div", { key: "r", children: jsx(Button, {
		              "data-oecm-spike": "wiz-probe-retry", variant: "outline", size: "md",
		              icon: wizIcon("refresh", 14), onClick: runProbe, children: "重新取指纹",
		            }) }),
		          ],
		        })
		        : null,
		      // ★ 确认就在指纹下方（同一页、紧挨着它所指的是那一个字符串）：勾上之前「下一步」禁用。
		      probe !== null && full !== ""
		        ? jsx("div", { key: "ck", "data-oecm-spike": "wizard-checks", style: WIZ_CHECK_GROUP, children:
		          checkRow("ack", "我已与设备控制台核对过这个完整指纹", "", checked, function (e) { setChecked(e.target.checked); })
		        })
		        : null,
		      jsxs("div", { key: "a", style: WIZ_ACTIONS, children: [
		        jsx(Button, {
		          key: "b", "data-oecm-spike": "wiz-back", variant: "ghost", size: "md",
		          onClick: function () { setStep(1); }, children: "← 上一步",
		        }),
		        jsx(Button, {
		          key: "n", "data-oecm-spike": "wizard-next-2", variant: "primary", size: "md",
		          icon: wizIcon("arrow", 14),
		          // ★ 防盲签：没勾"与设备控制台核对过"、或者根本没有指纹 ⇒ 点不动。
		          disabled: !(checked === true && probe !== null && full !== "" && probing !== true),
		          onClick: stepConfirm, children: "下一步：填写凭据",
		        }),
		      ] }),
		    ] });
		    const probeRows = [
		      ["取指纹接口", "POST oecm/devices/trust/probe-host（上游 /api/devices/trust/probe-host；不读不写设备表）"],
		      ["本次返回的字段", probe === null ? "（还没有取到）" : Object.keys(probe).join(" · ")],
		      ["确认怎么生效", "最后一步创建设备时，把这一页展示的完整指纹作为 hostKey 一起提交；后端据此直接建为 CONFIRMED（不再单独 trust/confirm）"],
		      ["锚存在哪", "该设备自己的记录里（hostKey 那一组指纹）—— 删设备即删锚，不留孤儿行"],
		      ["这条路的边界", "取指纹只做 KEX；请求结构里没有用户名 / 口令字段 —— 不是「不发」，是没有可发的"],
		      ["指纹算法", "与 ssh-keygen -lf 同一种（SHA256 的 base64 无填充形态）"],
		    ];
		    if (probeRaw !== "") probeRows.push(["上一次取指纹的后端原话", probeRaw]);
		    fold = techFold("probe", "技术细节（后端原始字段）", probeRows);
		  } else if (step === 3) {
		    // ★★ 只显示**属于当前这一版凭据**的回执（用户改过用户名/口令 ⇒ 版次变了 ⇒ 旧回执不再显示，
		    //    也不能放行「完成」）。`testing` 只用来让按钮在请求飞行期间不可重复点。
		    const testShown = credTestOf(credTest, credRev);
		    const testing = testShown !== null && testShown.state === "testing";
		    const st = testShown === null ? "none" : testShown.state;
		    const kind = st === "failed" ? credFailKind(testShown.code) : null;
		    head = cardHead(
		      "③ 凭据（先测后写）",
		      "测试只验证、不落库",
		      st === "passed" ? "ok" : st === "failed" ? "danger" : st === "testing" ? "info" : "neutral",
		      st === "passed" ? "已测通（还没写入）" : st === "failed" ? "测试未通过" : st === "testing" ? "正在测试" : "未写入",
		    );
		    body = jsxs("div", { key: "s3", children: [
		      jsxs("div", { key: "cols", style: WIZ_COLS, children: [
		        jsxs("div", { key: "l", children: [
		          formField("username", "用户名", {
		            required: true,
		            // 2026-11 产品裁决：删除"此后所有连接都用这个账号"的范围解释 —— 字段名本身自明。
		            hint: null,
		            control: input("username", {
		              value: cred.username, autoComplete: "off",
		              onChange: function (e) { editCred("username", e.target.value); },
		            }),
		          }),
		          formField("password", "口令", {
		            required: true,
		            hint: "提交后立即从组件状态里清空。",
		            control: input("password", {
		              type: "password", value: cred.password, autoComplete: "new-password",
		              plain: true,
		              onChange: function (e) { editCred("password", e.target.value); },
		            }),
		          }),
		        ] }),
		        jsxs("div", { key: "r", style: WIZ_PANE, children: [
		          jsxs("div", { key: "h", style: { display: "flex", alignItems: "center", gap: T.s2, marginBottom: T.s3, fontSize: "12px", fontWeight: 600, color: T.ink2 }, children: [
		            jsx("span", { key: "i", "aria-hidden": "true", style: { color: T.ink3 }, children: wizIcon("lock", 14) }),
		            jsx("span", { key: "t", children: "先测后写" }),
		          ] }),
		          jsx("div", {
		            key: "g",
		            "data-oecm-spike": "wizard-cred-guide",
		            style: { display: "grid", gap: T.s3 },
		            children: [
		              "「测试连接」只验证、不落库：它拿这一份凭据去设备上真的认证一次，什么也不写。",
		              "测试通过之后，「完成（写入凭据）」才可以点；没测通，那个按钮一直是灰的。",
		              "改动用户名或口令 ⇒ 上一次的「通过」立刻作废，必须重测。",
		              // 与 5633 同一裁决：范围与覆盖都不再解释（替换是写入的默认语义）。
		              "原有凭据会被这一份替换。",
		            ].map(function (text, i) {
		              return jsxs("div", { key: String(i), style: { display: "flex", gap: T.s3, alignItems: "flex-start", fontSize: "12.5px", color: T.ink2, lineHeight: 1.6 }, children: [
		                jsx("span", {
		                  key: "n",
		                  style: { flex: "none", width: "20px", height: "20px", borderRadius: T.rCtl, display: "flex", alignItems: "center", justifyContent: "center", background: T.brandBg, color: T.infoInk, fontSize: "11px", fontWeight: 600 },
		                  children: String(i + 1),
		                }),
		                jsx("span", { key: "t", style: { minWidth: 0 }, children: text }),
		              ] });
		            }),
		          }),
		        ] }),
		      ] }),
		      // ── 凭据三态（设计稿 03 的 `.state`）：还没测 / 测试通过 / 测试未通过 ────
		      jsxs("div", {
		        key: "st",
		        "data-oecm-spike": "wizard-cred-state",
		        "data-cred-state": st,
		        style: Object.assign({}, CARD, {
		          marginTop: T.s5, padding: T.s4, display: "flex", flexDirection: "column", gap: T.s3,
		          border: "1px solid " + (st === "passed" ? T.okLine : st === "failed" ? T.dangerLine : T.line),
		        }),
		        children: [
		          jsxs("div", { key: "h", style: { display: "flex", alignItems: "center", gap: T.s2, flexWrap: "wrap" }, children: [
		            jsx(Pill, {
		              key: "p", slot: "wizard-cred-pill",
		              tone: st === "passed" ? "ok" : st === "failed" ? "danger" : st === "testing" ? "info" : "neutral",
		              children: st === "passed" ? "测试通过" : st === "failed" ? "测试未通过" : st === "testing" ? "正在测试…" : "还没测试",
		            }),
		            jsx("span", { key: "s", style: { marginLeft: "auto", fontSize: "11.5px", color: T.ink3 }, children:
		              st === "passed" ? "当前这一版已在这台设备上认证通过"
		                : st === "failed" ? "上一次的「通过」已被收回" : st === "testing" ? "验证中，不写入" : "没测通就不放行" }),
		          ] }),
		          st === "none"
		            ? jsx("p", { key: "p", "data-oecm-spike": "wizard-cred-state-text", style: { margin: 0, fontSize: "12.5px", color: T.ink2 }, children:
		              "这一份凭据还没有在这台设备上验证过，所以「完成（写入凭据）」是禁用的。" })
		            : jsx("p", {
		              key: "p",
		              "data-oecm-spike": "wizard-test-result",
		              "data-test-state": testShown.state,
		              style: { margin: 0, fontSize: "12.5px", color: T.ink2 },
		              children: testShown.text,
		            }),
		          jsxs("div", { key: "a", style: { display: "flex", flexWrap: "wrap", gap: T.s2 }, children: [
		            jsx(Button, {
		              key: "t", "data-oecm-spike": "wizard-test", variant: "outline", size: "sm",
		              disabled: !canTestCredential(cred, testing),
		              onClick: stepTest,
		              children: testing ? "正在测试…" : "测试连接",
		            }),
		            jsx(Button, {
		              key: "n", "data-oecm-spike": "wizard-finish", variant: "primary", size: "sm",
		              // ★★ 只有**当前这一版**凭据测试通过才可点（判据在同文件的 canFinishCredential：
		              //    两个字段非空 **且** passedRev === credRev）⇒ 没测过 / 测挂了 / 改过了，一律禁用。
		              //    后端在写入那条路由上会再验一次 ⇒ 两道都要求"这份凭据在这台设备上真能认证"。
		              disabled: !canFinishCredential(cred, passedRev, credRev),
		              onClick: stepWrite,
		              children: "完成（写入凭据）",
		            }),
		          ] }),
		          // ── 失败的**那一类**：语气、标题、"口令发出去了吗"、该做什么，四类各不相同 ──
		          st === "failed"
		            ? jsx(WizFail, { key: "f", kind: kind, code: textOf(testShown.code), text: testShown.text })
		            : null,
		          jsx("div", { key: "z", style: { marginTop: "auto", fontSize: "11.5px", color: T.ink3, lineHeight: 1.6 }, children:
		            "「测试连接」是次要动作（它只验证），「完成（写入凭据）」是主要动作（它才真的写）。" }),
		        ],
		      }),
		      jsx("div", { key: "back", style: { display: "flex", marginTop: T.s4 }, children: jsx(Button, {
		        "data-oecm-spike": "wiz-back", variant: "ghost", size: "md",
		        onClick: function () { setStep(2); }, children: "← 上一步",
		      }) }),
		    ] });
		    fold = techFold("cred", "技术细节（路由、四个错误码与放行判据）", [
		      ["测试连接", "POST oecm/devices/credentials/test-host（无状态：host · port · username · password；只验证，不落库）"],
		      ["完成时的顺序", "① POST oecm/devices（id · host · port · hostKey）→ ② POST oecm/devices/credentials（id · username · password）"],
		      ["写凭据失败时", "DELETE oecm/devices?id=<id> 撤销刚创建的设备（连同凭据）—— 不留半台设备"],
		      ["四类失败的 code", "credential_no_trust_anchor · credential_host_key_failed · credential_auth_failed · credential_unreachable（HTTP 422）"],
		      ["放行判据", "passedRev === credRev：改过用户名 / 口令 / 连接输入 ⇒ 版次 +1 ⇒ 旧回执自动作废"],
		      ["通过时后端只回", "username_len · password_len"],
		      ["超时预算", "每步 5s × 4 步（连接 / 密钥交换 / 认证 / 打开子系统）= 最坏 20s，与面板代理那侧的超时一致"],
		      ["本令牌能力", "device.credential.write"],
		      st === "none"
		        ? ["本次测试的下场", "（还没有测过）"]
		        : ["本次测试的后端原话", textOf(testShown.code) === "" ? textOf(testShown.raw) : "error=" + textOf(testShown.code) + "；" + textOf(testShown.raw)],
		    ]);
		  } else {
		    // 第 ④ 屏（完成）：步骤条上三步全打勾，这里只留一个明确的出口。
		    head = null;
		    body = null;
		    fold = null;
		    doneCard = jsxs("section", {
		      key: "done",
		      "data-oecm-spike": "wizard-done-card",
		      style: Object.assign({}, CARD, { padding: T.s5, display: "grid", gap: T.s4 }),
		      children: [
		        jsx(WizNote, {
		          slot: "wizard-done", tone: "ok",
		          children: "向导已完成：设备已在表里、信任锚已确认、凭据已写入。",
		        }),
		        jsx("div", { key: "b", children: jsx(Button, {
		          "data-oecm-spike": "wizard-back-to-list", variant: "primary", size: "md",
		          onClick: props.onDone, children: "回到设备列表",
		        }) }),
		      ],
		    });
		  }

		  /**
		   * 把"这一页已经填过东西"报给宿主页：它决定「← 设备清单」要不要先确认一次。
		   * ⚠️ 完成屏（step 4）不算脏 —— 那时没有可丢弃的内容，出口应当直接走。
		   * ⚠️ 端口默认是 "830"：只改过它才算填过（否则一打开这一页就被当成脏的）。
		   */
		  const dirty = step < 4 && (
		    form.id !== "" || form.host !== "" || form.port !== "830" ||
		    probe !== null || checked === true || cred.username !== "" || cred.password !== ""
		  );
		  React.useEffect(function () {
		    if (typeof props.onDirty === "function") props.onDirty(dirty);
		  }, [dirty]);

		  // 页头那句：目标设备是谁（还没填就直说"还没填"，不摆一个空壳）
		  const addr = form.host === "" ? "" : form.host + (form.port === "" ? "" : ":" + form.port);
		  const target = form.id === "" && addr === ""
		    ? "还没填目标设备"
		    : (form.id === "" ? "（还没填设备 id）" : form.id) + (addr === "" ? "" : "（" + addr + "）");

		  return jsxs("section", {
		    "data-oecm-spike": "wizard",
		    "data-wizard-step": String(step),
		    // ⚠️ 本组件**自己不滚**：它挂在添加设备页的唯一滚动体里（另起滚动容器 =
		    //    "滚动条套滚动条"，而 t39 定下的 idiom 是"根撑满 + 一个内部滚动体"）。
		    style: { marginBottom: T.s5, minWidth: 0 },
		    children: [
		      jsxs("div", { key: "h", style: { display: "flex", alignItems: "flex-start", justifyContent: "space-between", gap: T.s4, marginBottom: T.s4 }, children: [
		        jsxs("div", { key: "l", style: { minWidth: 0 }, children: [
		          jsx("h2", { key: "t", "data-oecm-spike": "wizard-title", style: { margin: 0, fontSize: "16px", fontWeight: 620, letterSpacing: "-.01em" }, children: "添加设备" }),
		          jsx("div", { key: "s", style: { marginTop: "4px", fontSize: "12.5px", color: T.ink3 }, children:
		            // 步骤条就在下面，三处信息（几步 / 目标设备 / 顺序）都由控件自明 → 只留标题。
		            "" }),
		        ] }),
		        jsx(Button, {
		          key: "a", "data-oecm-spike": "wizard-abandon", variant: "ghost", size: "md",
		          title: "关掉这个向导。设备只在最后一步创建 —— 现在还没有往设备表写任何东西。",
		          onClick: props.onDone, children: "放弃这次添加",
		        }),
		      ] }),
		      stepsEl,
		      doneCard !== null
		        ? doneCard
		        : jsxs("section", {
		          key: "card",
		          style: CARD,
		          children: [
		            head,
		            jsx("div", { key: "b", "data-oecm-spike": "wizard-body", style: WIZ_CARD_B, children: body }),
		            fold,
		          ],
		        }),
		      // 「失败会怎样」是**跨三步**的那条操作信息（会不会留下东西、能不能救）⇒ 常驻，不进 tooltip
		      jsx("div", { key: "t", style: { marginTop: T.s3, fontSize: "11.5px", color: T.ink3, lineHeight: 1.6 }, children:
		        "" }),
		      note
		        ? jsxs("div", {
		          key: "n",
		          "data-oecm-spike": "wizard-note",
		          style: {
		            marginTop: T.s3, fontSize: "12px", lineHeight: 1.6,
		            color: note.tone === "danger" ? T.dangerInk : note.tone === "ok" ? T.okInk : note.tone === "muted" ? T.ink3 : T.ink2,
		          },
		          children: [
		            jsx("span", { key: "t", children: note.text }),
		            // 409 之后**停在第 ③ 步**；这个出口只是把"该回哪一步改什么"写明。
		            idExists
		              ? jsx("span", { key: "b", style: { display: "inline-flex", marginLeft: T.s3, verticalAlign: "middle" }, children:
		                jsx(Button, {
		                  "data-oecm-spike": "wiz-back-to-conn", variant: "outline", size: "sm",
		                  onClick: function () { setIdExists(false); setNote(null); setStep(1); },
		                  children: "← 改设备 id",
		                }) })
		              : null,
		          ],
		        })
		        : null,
		    ],
		  });
		}

		/**
		 * ★★ 设备变更申请（t75）：待批工作台的**第二类**条目（设计文 §9.4）。
		 *
		 * ★★ 这一块里最重要的一句（⑥，必须进 UI，否则会给人错误的安心感）：
		 *    **审批人看不到口令**（后端只回长度、不回显）⇒ 他批准的是
		 *    "**让这个发起者为该设备换凭据**"，**不是**"批准这个具体口令"。
		 *
		 * ⚠️ 覆盖已有凭据的申请：批准人必须**手打设备 id**（挑战，§5.2/§9.4）——
		 *    光点"批准"不算：它强迫批准人意识到"我在动哪台设备"。
		 * ⚠️ `kind` / `state` 一律**照抄后端**（`device.add` / `device.delete` / `device.trust.confirm` /
		 *    `device.credential.write`），不自造。
		 */
		function DeviceRequestsBlock(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;

		  const [list, setList] = React.useState({ phase: "loading" });
		  const [note, setNote] = React.useState(null);
		  // 挑战：按行记"批准人打出来的设备 id"
		  const [challenge, setChallenge] = React.useState({});

		  const reload = React.useCallback(function () {
		    setList({ phase: "loading" });
		    callJson(ROUTES.DEVICE_REQUESTS).then(function (r) {
		      if (r.body.error !== undefined) {
		        // ⚠️ 路由/能力还没就绪时必须**如实说明**（不是静默空列表，也不是假装没这类申请）
		        setList({ phase: "unavailable", text: String(r.body.error.message) + "（" + String(r.body.error.code) + "）" });
		        return;
		      }
		      const up = r.body.response ?? {};
		      setList({ phase: "ok", rows: parseRequestList(up.requests), count: up.count });
		    });
		  }, []);
		  React.useEffect(function () { reload(); }, [reload, props.nonce]);

		  const decide = function (row, approve) {
		    let payload = { id: row.id };
		    if (approve) {
		      // ★ t79 的修法：字段是 `paramsDigest`（**不是** `digest`）；挑战用**手打的那个值**
		      const built = buildApprovePayload("deviceChange", row, challenge[textOf(row.id)] ?? "");
		      if (built.error) {
		        setNote({ tone: "danger", text: "这一行没有摘要（后端没给 paramsDigest）⇒ 不发批准：回传一个错的只会浪费一次人工动作。" });
		        return;
		      }
		      payload = built.payload;
		    }
		    setNote({ tone: "muted", text: (approve ? "正在批准 " : "正在拒绝 ") + textOf(row.id) + " …" });
		    callJson(approve ? ROUTES.DEVICE_APPROVE : ROUTES.DEVICE_REJECT, { method: "POST", body: payload }).then(function (r) {
		      setNote(describeCall(r));
		      reload();
		    });
		  };

		  let body;
		  if (list.phase === "loading") {
		    body = jsx("div", { "data-oecm-spike": "device-requests-loading", style: { color: T.ink3 }, children: "正在取设备变更申请…" });
		  } else if (list.phase === "unavailable") {
		    body = jsx("div", { "data-oecm-spike": "device-requests-unavailable", style: { color: T.ink3 }, children: "取不到设备变更申请（后端这条路由还没就绪或本令牌没有权限）：" + String(list.text) });
		  } else if (list.rows.length === 0) {
		    body = jsx("div", { "data-oecm-spike": "device-requests-empty", style: { color: T.ink3 }, children: "没有待批的设备变更申请。" });
		  } else {
		    body = jsx("div", { "data-oecm-spike": "device-requests-list", children: list.rows.map(function (r, i) {
		      const kind = textOf(r.kind);
		      const isCred = kind === "device.credential.write";
		      const typed = challenge[textOf(r.id)] ?? "";
		      const canApprove = !isCred || typed === textOf(r.device);
		      return jsxs("div", {
		        key: textOf(r.id) + "#" + String(i),
		        "data-oecm-spike": "device-request-row",
		        "data-request-kind": kind,
		        style: { borderTop: "1px solid " + T.line, padding: "8px 0", display: "grid", gridTemplateColumns: "1fr auto", gap: "12px" },
		        children: [
		          jsxs("span", { key: "f", style: { minWidth: 0 }, children: [
		            jsxs("div", { key: "1", style: { display: "flex", gap: "8px", flexWrap: "wrap", alignItems: "baseline" }, children: [
		              // ★ kind 原样显示（device.add / device.delete / device.trust.confirm / device.credential.write）
		              jsx("code", { key: "k", "data-oecm-spike": "device-request-kind", style: { fontFamily: "var(--dsw-font-family-mono, monospace)" }, children: kind }),
		              jsx("code", { key: "d", style: { fontFamily: "var(--dsw-font-family-mono, monospace)" }, children: textOf(r.device) }),
		              jsx("span", { key: "s", "data-oecm-spike": "device-request-state", children: textOf(r.state) }),
		            ] }),
		            jsx("div", { key: "2", style: { fontSize: "12px", color: T.ink2 }, children:
		              "发起者 " + textOf(r.requestedBy) + "（来源 " + textOf(r.requestedSource) + "） · 到期 " + formatLocal(r.expiresAt) }),
		            textOf(r.reason) === "" ? null : jsx("div", { key: "3", style: { fontSize: "12px" }, children: "理由：" + withEmphasis(textOf(r.reason)) }),
		            jsx("div", { key: "4", style: { fontSize: "12px", color: T.ink3, wordBreak: "break-all" }, children:
		              // ★ t79：这一行**必须**显示摘要（批准要回传它）—— 与回传**同源**
		              "摘要（批准时原样回传这一串，防盲签）：" + approveDigestOf("deviceChange", r) }),
		            // ★★ approverNote（t78 硬要求）：**后端给的那一句，逐字显示、不改写、不缩短**。
		            //    它是"审批人看不到口令"的唯一出口（`DeviceChangeRequests.APPROVER_NOTE_CREDENTIAL`
		            //    → `render()` 的 `approverNote` 字段）；不显示它，批准人就会以为自己对那个口令把过关。
		            //    ⚠️ **不显示成红错**：它不是错误，是一条必须读到的边界说明。
		            textOf(r.approverNote) === ""
		              ? null
		              : jsx("div", {
		                key: "5a",
		                "data-oecm-spike": "device-request-approver-note",
		                style: { marginTop: "4px", color: T.ink, whiteSpace: "pre-wrap" },
		                children: textOf(r.approverNote),
		              }),
		            // 挑战（覆盖凭据那一类才要）：**手打设备 id**
		            isCred
		              ? jsxs("div", { key: "5", style: { fontSize: "12px", marginTop: "4px" }, children: [
		                jsxs("div", { key: "b", style: { marginTop: "4px" }, children: [
		                  jsx("span", { key: "l", style: { color: T.ink3 }, children: "挑战：手打该设备 id 才能批准（" + textOf(r.device) + "）" }),
		                  jsx("input", {
		                    key: "i",
		                    "data-oecm-spike": "credential-challenge",
		                    type: "text",
		                    value: typed,
		                    onChange: function (e) { const v = e.target.value; const k = textOf(r.id); setChallenge(function (c) { const n = Object.assign({}, c); n[k] = v; return n; }); },
		                    style: { display: "block", width: "240px", boxSizing: "border-box", padding: "4px 6px", marginTop: "2px", fontSize: "12px", borderRadius: "6px", border: "1px solid " + T.line, background: T.surface, color: T.ink },
		                  }),
		                ] }),
		              ] })
		              : null,
		          ] }),
		          jsxs("span", { key: "a", style: { display: "inline-flex", gap: "8px", flexWrap: "wrap", alignItems: "start" }, children: [
		            jsx(Button, {
		              key: "y", "data-oecm-spike": "device-approve", variant: "outline", size: "sm",
		              disabled: !canApprove,
		              onClick: function () { decide(r, true); },
		              children: "批准",
		            }),
		            jsx(Button, { key: "n", "data-oecm-spike": "device-reject", variant: "outline", size: "sm", onClick: function () { decide(r, false); }, children: "拒绝" }),
		          ] }),
		        ],
		      });
		    }) });
		  }

		  return jsxs("section", {
		    "data-oecm-spike": "device-requests",
		    style: { marginBottom: "20px", padding: "12px", border: "1px solid " + T.line, borderRadius: "8px" },
		    children: [
		      jsxs("h2", { key: "h", style: { fontSize: "14px", fontWeight: 620, margin: "0 0 4px" }, children: [
		        "待批的设备变更申请",
		        jsx(HelpDot, { slot: "help-device-requests", text: "kind 与 state 是后端原值；批准要回传这一行的摘要，覆盖凭据的那一类还要手打设备 id。" }),
		      ] }),

		      body,
		      note
		        ? jsx("div", { key: "s", "data-oecm-spike": "device-requests-note", style: { fontSize: "12px", marginTop: "8px", color: note.tone === "danger" ? T.dangerInk : T.ink2 }, children: note.text })
		        : null,
		    ],
		  });
		}

		/**
		 * ★ 发起设备变更申请 + 等待批准 + 领票执行（t78）。
		 *
		 * 权威来源＝**代码**（`app/src/main/kotlin/com/oecm/app/DeviceChangeRequestRoutes.kt` 与
		 * `DeviceChangeRequests.kt`），不是任何转述：
		 *   · `POST /api/device-requests`        能力 `device.request` ⇒ 202
		 *     body **只收扁平 {字符串:字符串}**：`kind` / `device` / `reason`（可选）+ 按 kind 的 payload；
		 *     ★ **不接受凭据字段**（出现口令形状的键 ⇒ 400："口令与用户名在执行时才提交"）；
		 *   · `GET /api/device-requests?id=`     本人或批准人 ⇒ 200（**轮询自己那条**就走它）；
		 *   · `POST /api/device-requests/execute` 能力 **`device.request`**（★ 不是 device.manage）
		 *     且 `request.requestedBy == caller.userId`（否则 404，不承认存在）；
		 *     ★ 覆盖凭据那一类在执行时**必须**回 `confirm=<设备 id>` + `username` + `password`；
		 *     ★ `device.trust.confirm` 那类要回 `fingerprint`（与申请里写的必须一致）；
		 *   · 失败一律**原样显示**后端的 `code`/`message`（409 `challenge_mismatch` / `digest_mismatch` /
		 *     `not_approved` / `already_consumed` / `expired` …）——**不自动重试、不替他纠正**。
		 *
		 * ⚠️ 申请后是「**等待人工批准**」——那是**状态**，不是按钮（与「申请巡检」那条一致）。
		 */
		function DeviceChangeRequestBlock(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  const caps = props.caps;

		  // ⚠️ kind 的取值是**后端词汇**（`DeviceChangeRequests.DEVICE_CHANGE_KINDS`），原样用
		  const KINDS = ["device.credential.write", "device.delete", "device.trust.confirm", "device.add"];
		  const [kind, setKind] = React.useState(KINDS[0]);
		  const [device, setDevice] = React.useState(String(props.deviceId ?? ""));
		  const [reason, setReason] = React.useState("");
		  const [payload, setPayload] = React.useState({ host: "", port: "", fingerprint: "" });
		  const [created, setCreated] = React.useState(null);
		  const [note, setNote] = React.useState(null);
		  const [execOpen, setExecOpen] = React.useState(false);
		  const [exec, setExec] = React.useState({ confirm: "", username: "", password: "", fingerprint: "" });

		  const input = function (name, value, onChange, opts) {
		    const o = opts ?? {};
		    return jsx("input", {
		      "data-oecm-spike": "change-request-" + name,
		      type: o.password ? "password" : "text",
		      autoComplete: o.password ? "new-password" : "off",
		      value: value,
		      placeholder: o.placeholder ?? "",
		      onChange: function (e) { onChange(e.target.value); },
		      style: { display: "block", width: o.width ?? "100%", boxSizing: "border-box", padding: "5px 7px", marginTop: "2px", fontSize: "12px", borderRadius: "6px", border: "1px solid " + T.line, background: T.surface, color: T.ink },
		    });
		  };

		  /** 按 kind 组织 body：**扁平字符串**；`device.credential.write` 刻意**不带**凭据。 */
		  const create = function () {
		    const body = { kind: kind, device: device };
		    if (reason.trim() !== "") body.reason = reason.trim();
		    if (kind === "device.add") {
		      // ⚠️ 不再带 vendor / model（后端设备项与创建接口都已没有这两个字段）
		      for (const k of ["host", "port", "fingerprint"]) if (payload[k].trim() !== "") body[k] = payload[k].trim();
		    } else if (kind === "device.trust.confirm") {
		      if (payload.fingerprint.trim() !== "") body.fingerprint = payload.fingerprint.trim();
		    }
		    setNote({ tone: "muted", text: "正在发起申请…" });
		    callJson(ROUTES.DEVICE_REQUESTS, { method: "POST", body: body }).then(function (r) {
		      const d = describeCall(r);
		      setNote(d);
		      if (!r.ok) return;
		      const up = r.body.response ?? {};
		      setCreated(up);
		      setExecOpen(false);
		    });
		  };

		  const poll = function () {
		    if (created === null) return;
		    setNote({ tone: "muted", text: "正在查这条申请…" });
		    callJson(ROUTES.DEVICE_REQUESTS + "?id=" + encodeURIComponent(textOf(created.id))).then(function (r) {
		      const d = describeCall(r);
		      if (!r.ok) { setNote(d); return; }
		      const up = r.body.response ?? {};
		      setCreated(function (c) { return Object.assign({}, c, up); });
		      setNote({ tone: "ok", text: "这条申请现在的状态：" + textOf(up.state) });
		    });
		  };

		  const doExecute = function () {
		    if (created === null) return;
		    const body = { id: textOf(created.id) };
		    if (kind === "device.credential.write") {
		      body.confirm = exec.confirm;      // ★ 挑战：手打的设备 id
		      body.username = exec.username;
		      body.password = exec.password;
		    } else if (kind === "device.trust.confirm") {
		      body.fingerprint = exec.fingerprint;
		    }
		    setNote({ tone: "muted", text: "正在领票执行…" });
		    callJson(ROUTES.DEVICE_EXECUTE, { method: "POST", body: body }).then(function (r) {
		      const d = describeCall(r);
		      // ★ 提交后立即清空口令（不进任何存储）
		      setExec(function (e) { return { confirm: e.confirm, username: "", password: "", fingerprint: e.fingerprint }; });
		      setNote(d);
		      if (r.ok) { const up = r.body.response ?? {}; setCreated(function (c) { return Object.assign({}, c, up); }); }
		    });
		  };

		  const userId = textOf(caps.userId);
		  const isRequester = created !== null && userId !== "" && textOf(created.requestedBy) === userId;
		  const approved = created !== null && textOf(created.state) === "APPROVED";

		  return jsxs("section", {
		    "data-oecm-spike": "change-request",
		    style: { marginBottom: "20px", padding: "12px", border: "1px solid " + T.line, borderRadius: "8px" },
		    children: [
		      jsxs("h2", { key: "h", style: { fontSize: "14px", fontWeight: 620, margin: "0 0 4px" }, children: [
		        "发起设备变更申请",
		        jsx(HelpDot, { slot: "help-change-request", text: "申请不落任何变更：先由人批准，再由申请人领票执行（两步、两份审计）。口令只在执行时才提交。" }),
		      ] }),

		      jsx("label", { key: "k", style: { display: "block", fontSize: "12px", marginBottom: "6px" }, children: [
		        jsx("span", { key: "l", style: { color: T.ink3 }, children: "变更种类（后端的 kind 原值）" }),
		        jsx("select", {
		          key: "i",
		          "data-oecm-spike": "change-request-kind",
		          value: kind,
		          onChange: function (e) { setKind(e.target.value); },
		          style: { display: "block", padding: "5px 7px", marginTop: "2px", fontSize: "12px", borderRadius: "6px", border: "1px solid " + T.line, background: T.surface, color: T.ink },
		          children: KINDS.map(function (k) { return jsx("option", { key: k, value: k, children: k }); }),
		        }),
		      ] }),
		      jsx("label", { key: "d", style: { display: "block", fontSize: "12px", marginBottom: "6px" }, children: [
		        jsx("span", { key: "l", style: { color: T.ink3 }, children: "设备 id" }),
		        input("device", device, setDevice),
		      ] }),
		      kind === "device.add"
		        ? jsxs("div", { key: "add", children: [
		          jsx("label", { key: "h", style: { display: "block", fontSize: "12px" }, children: [jsx("span", { key: "l", style: { color: T.ink3 }, children: "host" }), input("host", payload.host, function (v) { setPayload(function (p) { return Object.assign({}, p, { host: v }); }); })] }),
		          jsx("label", { key: "p", style: { display: "block", fontSize: "12px" }, children: [jsx("span", { key: "l", style: { color: T.ink3 }, children: "port" }), input("port", payload.port, function (v) { setPayload(function (p) { return Object.assign({}, p, { port: v }); }); })] }),
		        ] })
		        : null,
		      kind === "device.trust.confirm"
		        ? jsx("label", { key: "fp", style: { display: "block", fontSize: "12px" }, children: [jsx("span", { key: "l", style: { color: T.ink3 }, children: "指纹（申请里写定的那个；执行时必须原样回传）" }), input("fingerprint", payload.fingerprint, function (v) { setPayload(function (p) { return Object.assign({}, p, { fingerprint: v }); }); })] })
		        : null,
		      jsx("label", { key: "r", style: { display: "block", fontSize: "12px", marginBottom: "6px" }, children: [
		        jsx("span", { key: "l", style: { color: T.ink3 }, children: "理由（可选，后端上限 200 字）" }),
		        input("reason", reason, setReason),
		      ] }),
		      jsx(Button, {
		        key: "s", "data-oecm-spike": "change-request-submit", variant: "outline", size: "sm",
		        disabled: device.trim() === "",
		        onClick: create,
		        children: "发起申请",
		      }),
		      // ★ 申请后：**等待人工批准**是状态，不是按钮
		      created !== null
		        ? jsxs("div", { key: "w", "data-oecm-spike": "change-request-created", style: { marginTop: "10px", fontSize: "12px" }, children: [
		          jsx("div", { key: "1", children: "申请 id：" + textOf(created.id) + " · kind：" + textOf(created.kind) + " · 状态：" + textOf(created.state) }),
		          jsx("div", { key: "2", children: "到期：" + formatLocal(created.expiresAt) + "（到期后这条申请就失效了）" }),
		          jsx("div", { key: "3", "data-oecm-spike": "change-request-waiting", style: { color: T.ink3 }, children: "等待人工批准（申请本身不执行任何动作）" }),
		          jsxs("span", { key: "4", style: { display: "inline-flex", gap: "8px", marginTop: "6px", flexWrap: "wrap" }, children: [
		            jsx(Button, { key: "p", "data-oecm-spike": "change-request-poll", variant: "outline", size: "sm", onClick: poll, children: "查这条申请" }),
		            approved && isRequester
		              ? jsx(Button, { key: "e", "data-oecm-spike": "change-request-execute", variant: "outline", size: "sm", onClick: function () { setExecOpen(true); setNote(null); }, children: "执行（领票）" })
		              : null,
		          ] }),
		          approved && !isRequester
		            ? jsx("div", { key: "5", style: { color: T.ink3 }, children: "这条申请不是你发起的，你执行不了（只有申请人本人能领票）。" })
		            : null,
		          execOpen && approved && isRequester
		            ? jsxs("div", { key: "x", "data-oecm-spike": "change-request-execute-form", style: { marginTop: "8px", paddingTop: "8px", borderTop: "1px solid " + T.line }, children: [
		              kind === "device.credential.write"
		                ? jsxs("div", { key: "c", children: [
		                  jsx("label", { key: "1", style: { display: "block", fontSize: "12px" }, children: [jsx("span", { key: "l", style: { color: T.ink3 }, children: "挑战：手打设备 id（后端要 confirm）" }), input("exec-confirm", exec.confirm, function (v) { setExec(function (e) { return Object.assign({}, e, { confirm: v }); }); })] }),
		                  jsx("label", { key: "2", style: { display: "block", fontSize: "12px" }, children: [jsx("span", { key: "l", style: { color: T.ink3 }, children: "用户名（执行时才提交）" }), input("exec-username", exec.username, function (v) { setExec(function (e) { return Object.assign({}, e, { username: v }); }); })] }),
		                  jsx("label", { key: "3", style: { display: "block", fontSize: "12px" }, children: [jsx("span", { key: "l", style: { color: T.ink3 }, children: "口令（执行时才提交；提交后立即清空）" }), input("exec-password", exec.password, function (v) { setExec(function (e) { return Object.assign({}, e, { password: v }); }); }, { password: true })] }),
		                ] })
		                : null,
		              kind === "device.trust.confirm"
		                ? jsx("label", { key: "f", style: { display: "block", fontSize: "12px" }, children: [jsx("span", { key: "l", style: { color: T.ink3 }, children: "指纹（必须与申请里写的完全一致）" }), input("exec-fingerprint", exec.fingerprint, function (v) { setExec(function (e) { return Object.assign({}, e, { fingerprint: v }); }); })] })
		                : null,
		              jsx(Button, { key: "go", "data-oecm-spike": "change-request-execute-ok", variant: "outline", size: "sm", onClick: doExecute, children: "确认执行" }),
		            ] })
		            : null,
		        ] })
		        : null,
		      note
		        ? jsx("div", { key: "n2", "data-oecm-spike": "change-request-note", style: { fontSize: "12px", marginTop: "8px", color: note.tone === "danger" ? T.dangerInk : T.ink2 }, children: note.text })
		        : null,
		    ],
		  });
		}

		// ============================================================================
		// ★★ 巡检进度（t83）：四种状态，**404 不是 0%**
		//
		// 契约（**以代码为准**：`app/src/main/kotlin/com/oecm/app/InspectionProgressRoutes.kt`）：
		//   `GET /api/inspection/progress?device=<id>`，能力 `inspection.read`，
		//   200 `{device,state,doneSteps,totalSteps,currentStep,startedAt,finishedAt,failedStep,message}`
		//   ｜ 400 ｜ 403（**先于 404**）｜ 404 `no_progress`。
		//   ★ 后端那条 404 的原文自己就写着「⚠️ 这不是「进度 0%」」。
		//
		// 【本段要保住的三条性质（都是"结构上"而不是"记得写"）】
		//   ① **没在跑 ⇒ 不画条**：404/`no_progress` ⇒ `kind:"none"`、`percent: null`
		//      ⇒ 组件里根本不渲染条（一个停在 0% 的假进度条**比没有进度条更糟**）；
		//   ② **失败 ⇒ 不画条**：`FAILED`/`CANCELLED` ⇒ `percent: null` ⇒ 不会出现"卡在 99%"；
		//      失败显示 `failedStep` + `message`（纯文本）；
		//   ③ **未知状态 ⇒ 不画条也不编名字**：`state` 原样转述，`percent: null`。
		//   ★ `percent` 为 null 时**没有条**；为数字时才画 —— 这一条由 `test/progress-view.test.mjs` 钉住。
		// ============================================================================
		/** @oecm-progress:begin */
		/** 正在跑的两种状态（与 host 的 `JobState` 同一套词，不另造）。 */
		const PROGRESS_RUNNING = ["RUNNING", "PENDING"];
		/** 终态（跑到这里就不该再有定时器了）。 */
		const PROGRESS_TERMINAL = ["SUCCESS", "FAILED", "CANCELLED"];

		/**
		 * `doneSteps/totalSteps` → 百分比（**画条的宽度**）。
		 *
		 * ⚠️ `total` 为 0 / 非数 / 负数 ⇒ 返回 `null`（**不画条**）——
		 *    否则会算出 `NaN`/`Infinity`，而 `NaN` 正是 t71 那张网要抓的东西。
		 */
		function progressPercent(done, total) {
		  const d = Number(done);
		  const t = Number(total);
		  if (!Number.isFinite(d) || !Number.isFinite(t) || t <= 0 || d < 0) return null;
		  return Math.max(0, Math.min(100, Math.round((d / t) * 100)));
		}

		/**
		 * 把一次进度调用归一成界面要用的形状。
		 *
		 * @param result `callJson` 的返回（`{ ok, status, body }`）
		 * @returns `{ kind, state, done, total, percent, currentStep, failedStep, message, startedAt, finishedAt }`
		 *   · `kind`: `none`（没在跑）｜`running`｜`success`｜`failed`｜`cancelled`｜`other`（未知状态）｜`error`
		 *   · `percent`: **数字才有条**；`none`/`failed`/`cancelled`/`other` 一律 `null`
		 */
		function progressView(result) {
		  const body = (result && result.body) || {};
		  // 宿主半边的错误（令牌读不到 / 连不上上游）：单独一类，别跟"没在跑"混
		  if (body.error !== undefined) {
		    const e = body.error || {};
		    return { kind: "error", code: textOf(e.code), message: textOf(e.message), required: textOf(e.required), percent: null };
		  }
		  const up = body.response || {};
		  const code = typeof up.error === "string" ? up.error : "";
		  if (code === "no_progress") return { kind: "none", percent: null };   // ★ 没在跑（**不是 0%**）
		  if (code !== "") {
		    return { kind: "error", code: code, message: textOf(up.message), required: textOf(up.required), percent: null };
		  }
		  const state = textOf(up.state);
		  const done = Number(up.doneSteps);
		  const total = Number(up.totalSteps);
		  const kind =
		    PROGRESS_RUNNING.indexOf(state) >= 0 ? "running"
		      : state === "SUCCESS" ? "success"
		        : state === "FAILED" ? "failed"
		          : state === "CANCELLED" ? "cancelled"
		            : "other";
		  // ★ 只有"在跑"与"成功"才画条（成功时后端给的 doneSteps 就等于 totalSteps）；
		  //   失败/取消/未知一律不画 —— 免得把失败画成"卡在 99%"。
		  const barrable = kind === "running" || kind === "success";
		  return {
		    kind: kind,
		    state: state,
		    done: Number.isFinite(done) ? done : null,
		    total: Number.isFinite(total) ? total : null,
		    percent: barrable ? progressPercent(done, total) : null,
		    currentStep: textOf(up.currentStep),
		    failedStep: textOf(up.failedStep),
		    message: textOf(up.message),
		    startedAt: up.startedAt === null || up.startedAt === undefined ? "" : textOf(up.startedAt),
		    finishedAt: up.finishedAt === null || up.finishedAt === undefined ? "" : textOf(up.finishedAt),
		    // ★ t16：本轮哨兵阶段（后端 `sentry` 字段）；没有就 null ⇒ 不渲染（旧后端/旧记录）。
		    sentry: sentryPhaseView(up.sentry),
		    // ★ t25：哨兵检测自己的推进（第二根条）；没有/不是 ran/数不出来 ⇒ null（不渲染）。
		    sentryRun: sentryRunView(up.sentry),
		  };
		}

		/**
		 * 一次巡检的分段（★ 哨兵排**第 0 段**）。
		 *
		 * ⚠️ 顺序 = 后端 `doneSteps` 的**递增顺序**（后端 `InspectionPhase`，t19 起：
		 *    **components（读）→ sentry（写）→ links → topologies → alarms**）。
		 *    ⚠️ 哨兵**不在最前**了：口清单来自**本轮** components 取数（不再用上一轮快照）⇒ 必须先读后写；
		 *       旧顺序会让进度条出现"哨兵已完成、components 还没开始"这种**不可能**的状态。
		 *    哨兵始终算一段（跳过也算走过一步），所以分母恒为 5。
		 * ⚠️ 段名照抄后端 wire 名（`sentry`/`components`/…），不造别名；括号里只是补充说明。
		 */
		const PROGRESS_STEP_DEFS = [
		  ["components", "组件 / 光口 / 功率"],
		  ["sentry", "哨兵检测"],
		  ["links", "交叉链路"],
		  ["topologies", "拓扑登记"],
		  ["alarms", "告警"],
		];

		/**
		 * 按后端给的**分母**取分段定义（**绝不写死段数**）。
		 *
		 * ⚠️ 新后端 `totalSteps=5`（4 步取数 + 哨兵）；**旧后端** `totalSteps=4`（没有哨兵段）。
		 *    按分母对齐 ⇒ 版本同步期间也不会多画一段"后端根本没跑过"的步骤；
		 *    其它没见过的分母就照全表画（不猜，`data-total` 仍如实印后端那个数）。
		 */
		function progressStepDefs(total) {
		  const t = Number(total);
		  if (!Number.isFinite(t) || t <= 0) return PROGRESS_STEP_DEFS;
		  // 旧后端：4 步取数、**没有哨兵段** ⇒ 把哨兵那段去掉（不是取前/后 N 段 —— 哨兵在中间了）
		  if (t === 4) return PROGRESS_STEP_DEFS.filter(function (d) { return d[0] !== "sentry"; });
		  return PROGRESS_STEP_DEFS;
		}

		/**
		 * 每一段的状态（failed > current > done > todo）。
		 *
		 * ⚠️ "已做"用**序号**判（`i < doneSteps`）—— 这件事只在**分段表与后端顺序一致**时才成立，
		 *    这正是为什么分段表要照抄后端 `InspectionPhase` 的枚举顺序（t19 起哨兵在 components **之后**：
		 *    `doneSteps=1` = components 已返回、哨兵正开始）。顺序一改，这张表也要跟着改，
		 *    `test/progress-steps.test.mjs` 直接对后端枚举做逐字校验。
		 * ⚠️ `currentStep` 给了就以它为准（后端知道"正在做哪一步"；`doneSteps` 只在段**做完**时才 +1）。
		 * ⚠️ 认不出的 wire（没登记进表）不会出现 —— 分段表是闭集；后端加步时这里要一起加。
		 */
		function progressStepStates(view) {
		  const v = view === null || view === undefined ? {} : view;
		  const defs = progressStepDefs(v.total);
		  const done = v.done === null || v.done === undefined ? null : Number(v.done);
		  const current = typeof v.currentStep === "string" ? v.currentStep : "";
		  const failed = typeof v.failedStep === "string" ? v.failedStep : "";
		  return defs.map(function (d, i) {
		    let state = "todo";
		    if (failed !== "" && failed === d[0]) state = "failed";
		    else if (v.kind === "success") state = "done";
		    else if (current !== "" && current === d[0]) state = "current";
		    else if (done !== null && Number.isFinite(done) && i < done) state = "done";
		    else if (v.kind === "running" && done !== null && Number.isFinite(done) && i === done) state = "current";
		    return { wire: d[0], desc: d[1], state: state };
		  });
		}

		/** 段序里某个 wire 的中文描述（认不出 ⇒ ""，不编）。 */
		function progressStepDesc(wire) {
		  const w = typeof wire === "string" ? wire : "";
		  for (const d of PROGRESS_STEP_DEFS) {
		    if (d[0] === w) return d[1];
		  }
		  return "";
		}

		/** 只在这两种状态下开轮询（跑完就停 ⇒ 不留一个永远转的定时器）。 */
		function shouldPoll(state) {
		  return PROGRESS_RUNNING.indexOf(textOf(state)) >= 0;
		}

		// ---------------------------------------------------------------------------
		// ★★ 接线（t87）：**"点触发"必须让进度重取**，而那与"报告刷新"是两件事
		//
		// 【t87 的故障】「重新巡检」只 bump 了**报告**的 `nonce`，进度那次 effect 没重跑 ⇒
		//   进度区停在**上一次**的 `SUCCESS` ⇒ `shouldPoll` 为假 ⇒ **定时器从不启动**。
		//   而"进页面时正在跑"那条路是好的 ⇒ 坏的只有"**在本页触发**"这条 —— 恰恰是用户要的那件事。
		//
		// ★ 所以接线的判据是**事件**，不是某个计数器的名字：
		//   · `mount` / `device`（挂载、换设备）⇒ 重取（t83 本来就有）
		//   · `trigger-ok`（本页触发**成功**）⇒ 重取（★ 本笔新增的那条）
		//   · `trigger-failed` ⇒ **不重取、不开轮询**（不能让"没打设备"看起来像"在跑"）
		//   · `report-refresh`（点「刷新(只读)」）⇒ **不碰进度**（它改的是报告；
		//     在跑的时候点刷新**不会**掐断轮询 —— 这是 t87 ③ 的结论，也在这张表里钉住）
		// ---------------------------------------------------------------------------
		/** 触发结果 → 进度区的"接线事件"。 */
		function progressEventForTrigger(ok) {
		  return ok === true ? "trigger-ok" : "trigger-failed";
		}

		/** 这个事件要不要让进度**立刻重取**（`nonce` 不在这个列表里，见上面的理由）。 */
		function progressRefetchFor(event) {
		  return event === "mount" || event === "device" || event === "trigger-ok";
		}

		/**
		 * 轮询闸门：在跑就开；★ 另外给触发后的一个**有界宽限**——
		 * 202 回来时那一轮的进度记录可能还没落到读侧（竞态），宽限让它继续问几次，
		 * 直到看见终态或宽限用完（**不会留一个永远转的定时器**）。
		 */
		const PROGRESS_GRACE_TICKS = 10;

		/** @returns true = 该开定时器 */
		function progressShouldPoll(view, forcePoll) {
		  if (shouldPoll(view === null || view === undefined ? "" : view.state)) return true;
		  return forcePoll === true;
		}
		/** @oecm-progress:end */

		// ============================================================================
		// ★★「本轮哨兵」——进度与报告头部的那一行（t16）
		//
		// 【为什么必须有这一行】`#9`（哨兵检测状态）的结论来自**哨兵前置**：巡检开始时先跑一次哨兵检测，
		//   再把结果写进本轮报告。可面板以前看不到"这一轮到底跑没跑" ⇒ 用户会把 `#9=PASS`
		//   读成"刚测的"，而它可能只是**设备遗留值**（哨兵没跑，报告里的 #9 仍是设备当前状态）。
		//   这是本页最容易被误读的地方 ⇒ 进度区与报告头部各给一句，说清"本轮跑没跑"。
		//
		// 【纪律】
		//   · 只有三种 state（后端词汇：`ran` / `skipped` / `failed`）**都不进正文** —— 正文只放中文那句话；
		//     原始对象（state/reason/ports/polls/…）只进「技术细节」折叠（`SentryPhaseLine` 的 `withTech`）。
		//   · 档位：执行过/跳过 = `neutral`（**绝不是绿**：只有 PASS 才是绿），失败 = `danger`。
		//   · 字段缺失/形状不认 ⇒ **返回 null**（旧报告没有该字段 ⇒ 不显示，不编）。
		// ============================================================================
		/** @oecm-sentry-phase:begin */
		/**
		 * `skipped` 的 reason → 一句能指导行动的话。
		 *
		 * ⚠️ 措辞与后端的 `SentryProgress.sentence()` **同一套**（后端会把同一句话印进进度 message /
		 *    触发消息 / CLI）：两处别各写一份，否则同一个原因在两条路径上说法不同。
		 * ⚠️ 每句都要点出**后果**（`#9` 读到的是设备当前值）—— 少了这半句，用户仍会把 PASS 当成本轮结论。
		 * ⚠️ 闭集只剩 4 种：`disabled` / `no_capability` / `in_use` / `no_sentry_ports`。
		 *    t19 起后端口清单来自**本轮** components 取数 ⇒ 不再有"重启后第一轮没快照"这种跳过原因。
		 * ⚠️ 认不出的 reason：只给通用句（原值进折叠），不编细节。
		 */
		const SENTRY_SKIP_TEXT = {
		  in_use: "本轮哨兵未执行：设备回 in-use（上一轮检测还在跑） ⇒ #9 读到的是设备当前值，不是本轮检测结果",
		  no_capability: "本轮哨兵未执行：调用方没有设备管理权限（哨兵是写操作） ⇒ #9 读到的是设备当前值，不是本轮检测结果",
		  disabled: "本轮哨兵未执行：配置里把「巡检前置哨兵」关掉了 ⇒ #9 读到的是设备当前值，不是本轮检测结果",
		  no_sentry_ports: "本轮哨兵未执行：这台设备没有任何带哨兵配置的口 ⇒ #9 读到的是设备当前值，不是本轮检测结果",
		};

		/** `#9` 结论"非本轮"的那半句（failed 也用它）。 */
		const SENTRY_NOT_THIS_ROUND = " ⇒ #9 读到的是设备当前值，不是本轮检测结果";

		/** 毫秒（后端可能给字符串）→「1.5 秒」；不是数 ⇒ 空串（不编耗时）。 */
		function sentryPhaseSeconds(value) {
		  const ms = Number(value);
		  if (!Number.isFinite(ms) || ms < 0) return "";
		  return (ms / 1000).toFixed(1) + " 秒";
		}

		/**
		 * 后端给的哨兵阶段对象 → 一行字（纯函数：进度区与报告头部共用**同一份**判据）。
		 *
		 * 形状（契约）：`{ state: "ran"|"skipped"|"failed", reason?, ports?, terminalState?, polls?, elapsedMs? }`
		 * @returns `null`（没有这个字段/不认的形状 ⇒ **不渲染**，不编）
		 *   | `{ kind, tone, text, reason, raw }`
		 *   · `kind`: `ran`｜`skipped`｜`failed`
		 *   · `tone`: `neutral`（ran/skipped）｜`danger`（failed）—— `ran` **不是绿**
		 */
		function sentryPhaseView(raw) {
		  if (raw === null || raw === undefined || typeof raw !== "object" || Array.isArray(raw)) return null;
		  const state = textOf(raw.state);
		  if (state === "ran") {
		    const parts = [];
		    // ⚠️ 后端给的是**个数**（`"ports": 272`）；也容忍数组（旧契约的写法）—— 但绝不列口名。
		    if (typeof raw.ports === "number" && Number.isFinite(raw.ports)) parts.push(String(raw.ports) + " 个口");
		    else if (Array.isArray(raw.ports)) parts.push(String(raw.ports.length) + " 个口");
		    // ⚠️ 只报后端给的**终态**；不写"检测中→"（接口没给"看没看到 TESTING"，不能替它断言）。
		    const terminal = textOf(raw.terminalState);
		    if (terminal !== "") parts.push("终态 " + terminal);
		    // ⚠️ t17：`polls`/`elapsedMs` **只进技术细节折叠**（正文只要"几个口 + 终态"两件事）。
		    return { kind: "ran", tone: "neutral", text: "本轮哨兵已执行" + (parts.length === 0 ? "" : "：" + parts.join(" · ")), reason: "", raw: raw };
		  }
		  if (state === "skipped") {
		    const reason = textOf(raw.reason);
		    const text = SENTRY_SKIP_TEXT[reason] ?? "本轮哨兵未执行";
		    return { kind: "skipped", tone: "neutral", text: text, reason: reason, raw: raw };
		  }
		  if (state === "failed") {
		    // 后端只给 `reason`（机读码或原话）；没有就说"没给原因"，不编诊断。
		    const message = textOf(raw.message);
		    const reason = textOf(raw.reason);
		    const why = message !== "" ? message : reason !== "" ? reason : "后端没有给出原因";
		    return { kind: "failed", tone: "danger", text: "本轮哨兵未成：" + why + SENTRY_NOT_THIS_ROUND, reason: reason, raw: raw };
		  }
		  // ★ 没登记的状态：**不猜**（`sentryPhaseView` 不编名字）；原值仍在技术细节折叠的原始对象里。
		  return null;
		}
		/** 后端给的布尔（两种形状都认：`true` / `"true"`）。 */
		function sentryFlag(value) {
		  return value === true || String(value) === "true";
		}

		/**
		 * 后端给的**哨兵检测进度**（进度响应里的 `sentry.progress: {settled, total, notTestable, etaMs}`）
		 * → 第二根进度条要用的形状（纯函数：渲染与测试共用同一份判据）。
		 *
		 * @returns `null`（没有这个字段 / `state != "ran"` / 数不出来 ⇒ **不渲染**，不编）
		 *   | `{ kind, settled, total, percent, percentText, etaText, notes, collapsed, timedOut, raw }`
		 *   · `kind`: `running`｜`stalled`（卡死、放弃等待）｜`timedOut`（旧词，兼容）｜`done`
		 *   · `percent`: 0..100（**timedOut 时封顶 99**：等待超了就不许把条画成"满了"）
		 *   · `collapsed`: 全部落定 ⇒ 收起（只留一行"已完成"）
		 *
		 * ⚠️ 三条诚实规则：
		 *   ① `etaMs` 是**估算** ⇒ 文案必须带"约"（不显示成精确剩余时间）；
		 *   ② `timedOut` ⇒ 停在最后值 + 中性说明，**不是 100%、不是绿、不是红**（它既不是成功也不是失败）；
		 *   ③ `settled == total` ⇒ 完成态（收起），不要一直占位。
		 * ⚠️ 卡死判据：**优先 `stalled`**（后端 t26 起的词：心跳超时被判卡死 ⇒ 放弃等待），
		 *    同时兼容旧的 `timedOut`（"预算到点、我不等了、继续跑"）。两者位置都容忍
		 *    `progress.*` 与 `sentry.*` 两处（形状以后端最终报告为准）。
		 *    两者渲染规则相同，但**文案不同**（`stalled` 更准确：不是"等超时"，是"我们放弃了本轮"）。
		 */
		function sentryRunView(sentryRaw) {
		  const s = sentryRaw !== null && sentryRaw !== undefined && typeof sentryRaw === "object" ? sentryRaw : null;
		  if (s === null) return null;
		  if (textOf(s.state) !== "ran") return null; // 没真的在测 ⇒ 没有第二根条
		  const p = s.progress !== null && s.progress !== undefined && typeof s.progress === "object" && !Array.isArray(s.progress) ? s.progress : null;
		  if (p === null) return null; // 旧后端：没有这个字段 ⇒ 不渲染（不编）
		  const settledRaw = Number(p.settled);
		  const totalRaw = Number(p.total);
		  if (!Number.isFinite(settledRaw) || !Number.isFinite(totalRaw) || totalRaw <= 0) return null;
		  const total = Math.max(0, Math.floor(totalRaw));
		  const settled = Math.max(0, Math.min(Math.floor(settledRaw), total));
		  const notTestableRaw = Number(p.notTestable);
		  const notTestable = Number.isFinite(notTestableRaw) && notTestableRaw > 0 ? Math.floor(notTestableRaw) : 0;
		  const etaRaw = Number(p.etaMs);
		  const etaMs = Number.isFinite(etaRaw) && etaRaw > 0 ? etaRaw : null;
		  // ★ 卡死判据：`stalled` 优先（键存在就以它为准），否则退回旧的 `timedOut`。
		  const hasStalled = p.stalled !== undefined || s.stalled !== undefined;
		  const stalled = hasStalled
		    ? sentryFlag(p.stalled === undefined ? s.stalled : p.stalled)
		    : false;
		  const timedOut = !hasStalled && sentryFlag(p.timedOut === undefined ? s.timedOut : p.timedOut);
		  const allSettled = settled >= total;
		  const done = allSettled && !stalled && !timedOut;
		  const ratio = Math.round((settled / total) * 100);
		  // ⚠️ 卡死/超时封顶 99：不是"少报一格"，而是**不许把"我们放弃了等待"画成完成**
		  //    （数据里 settled/total 仍如实印）。
		  const percent = (stalled || timedOut) ? Math.min(ratio, 99) : ratio;
		  const notes = [];
		  // ⚠️ 两句都必须是**中性事实**：既不说"成功"，也不说"失败"（放弃等待不是检测失败）。
		  if (stalled) notes.push("本轮已放弃等待：设备侧的检测可能仍在进行，以下不是终态");
		  else if (timedOut) notes.push("已超出本轮等待，剩余口仍在设备上检测");
		  if (notTestable > 0) notes.push("另有 " + String(notTestable) + " 个口本轮不可测（织构占用/读不到）");
		  return {
		    kind: stalled ? "stalled" : timedOut ? "timedOut" : done ? "done" : "running",
		    settled: settled,
		    total: total,
		    percent: percent,
		    percentText: String(settled) + " / " + String(total),
		    // ⚠️ "约" 必须留着：这是推算，不是承诺（四舍五入到分钟，向上取整避免"约还需 0 分钟"）
		    etaText: done || stalled || timedOut || etaMs === null ? "" : "约还需 " + String(Math.max(1, Math.ceil(etaMs / 60000))) + " 分钟",
		    notes: notes,
		    collapsed: done,
		    stalled: stalled,
		    timedOut: timedOut,
		    raw: p,
		  };
		}

		/** @oecm-sentry-phase:end */

		/**
		 * 「本轮哨兵」一行（进度区与报告头部共用）。
		 *
		 * ⚠️ 正文只有那一句话（+ 必要时一个动作）；`state`/`reason`/字段名与原始 JSON 只在折叠里。
		 * ⚠️ `phase` 为 null（旧报告没有该字段 / 不认的形状）⇒ **不渲染**。
		 */
		function SentryPhaseLine(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const phase = props.phase === undefined ? null : props.phase;
		  if (phase === null) return null;
		  const danger = phase.tone === "danger";
		  const row = [
		    jsx("span", { key: "t", style: { color: danger ? T.dangerInk : T.ink2 }, children: phase.text }),
		  ];
		  const kids = [jsx("div", { key: "r", style: { display: "inline-flex", alignItems: "center", gap: "10px", flexWrap: "wrap" }, children: row })];
		  if (props.withTech === true) {
		    kids.push(jsx("details", {
		      key: "d",
		      "data-oecm-spike": props.slot + "-tech",
		    className: "oecm-tech",
		      style: { borderTop: "1px solid " + T.line },
		      children: [
		        jsx("summary", {
		          key: "s",
		          style: { cursor: "pointer", userSelect: "none", padding: "6px 0", fontSize: "12px", color: T.ink3 },
		          children: "技术细节（后端原始字段）",
		        }),
		        jsx("div", {
		          key: "b",
		          style: { padding: "0 0 8px", fontFamily: T.mono, fontSize: "11.5px", color: T.ink2, whiteSpace: "pre-wrap", wordBreak: "break-all" },
		          children: JSON.stringify(phase.raw, null, 2),
		        }),
		      ],
		    }));
		  }
		  return jsxs("div", {
		    "data-oecm-spike": props.slot,
		    "data-sentry-phase-kind": phase.kind,
		    "data-tone": phase.tone,
		    style: { display: "grid", gap: "2px", fontSize: "12px" },
		    children: kids,
		  });
		}

		/**
		 * 步骤条（纯渲染）：分段顺序与每段状态都来自 [progressStepStates]。
		 *
		 * ⚠️ 不在这里判"已做/当前" —— 那套判据只在 `progressStepStates` 一处（测试直接钉它）。
		 * ⚠️ 有步态可画吗：正在跑 / 跑完 / 失败 / 取消 —— 这四种才知道步；loading/none/error 不画。
		 * ⚠️ `data-percent` 仍然**只在** percent 非 null 时出现（"失败不给卡在 99%" 那条规则管的是百分比）。
		 * ⚠️ `data-total`/`data-done` 印的是**后端给的数**（分母不写死）。
		 */
		function ProgressStepsBar(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const view = props.view;
		  const pct = props.pct === undefined ? null : props.pct;
		  if (["running", "success", "failed", "cancelled"].indexOf(view.kind) < 0) return null;
		  const STEP_TEXT = { done: "已返回", current: "正在进行", failed: "失败", todo: "待开始" };
		  const STEP_COLOR = { done: T.brand, current: T.brand, failed: T.danger, todo: T.surface2 };
		  return jsx("div", {
		    "data-oecm-spike": "progress-bar",
		    "data-percent": pct === null ? undefined : String(pct),
		    "data-done": String(view.done),
		    "data-total": String(view.total),
		    style: { display: "flex", gap: "10px", margin: "8px 0 2px" },
		    children: progressStepStates(view).map(function (st) {
		      return jsxs("div", {
		        key: st.wire,
		        "data-oecm-spike": "progress-step",
		        "data-step": st.wire,
		        "data-step-state": st.state,
		        style: { flex: "1 1 0%", minWidth: 0 },
		        children: [
		          jsx("div", { key: "b", style: { height: "6px", borderRadius: "3px", background: STEP_COLOR[st.state] } }),
		          jsx("div", { key: "t", style: { marginTop: "5px", fontSize: "11.5px", color: st.state === "todo" ? T.ink3 : T.ink, fontWeight: st.state === "current" ? 600 : 500, fontFamily: T.mono }, children: st.wire }),
		          jsx("div", { key: "s", style: { fontSize: "11px", color: st.state === "failed" ? T.dangerInk : T.ink3 }, children: STEP_TEXT[st.state] + "（" + st.desc + "）" }),
		        ],
		      });
		    }),
		  });
		}

		/**
		 * **第二根进度条**：哨兵检测本身的推进（主进度条下方）。
		 *
		 * ⚠️ 数据来自**同一次**进度轮询（`sentry.progress`）——这里**不另起定时器**（页面 1s 轮询一次，
		 *    第二根条跟着同一个响应刷新）。
		 * ⚠️ 只用中性色（品牌蓝/灰）：绿只给 PASS/FAIL 判定；**timedOut 不是红**（超时不是"检测失败"）。
		 * ⚠️ 原始字段（settled/total/notTestable/etaMs/timedOut）只在「技术细节」折叠里 ——
		 *    正文只有「已完成 X / Y」「约还需 N 分钟」与两句中性说明。
		 */
		function SentryRunBar(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const run = props.run === undefined ? null : props.run;
		  if (run === null) return null;
		  // ★ 全部落定 ⇒ 收起（只留一行"已完成"，不再占一根条的位置）
		  if (run.collapsed === true) {
		    return jsx("div", {
		      "data-oecm-spike": "sentry-run",
		      "data-run-kind": "done",
		      "data-tone": "neutral",
		      style: { marginTop: "6px", fontSize: "12px", color: T.ink2 },
		      children: "哨兵检测已完成 " + run.percentText,
		    });
		  }
		  return jsxs("div", {
		    "data-oecm-spike": "sentry-run",
		    "data-run-kind": run.kind,
		    "data-tone": "neutral",
		    "data-percent": String(run.percent),
		    style: { marginTop: "6px", display: "grid", gap: "4px", fontSize: "12px" },
		    children: [
		      jsxs("div", {
		        key: "h",
		        style: { display: "flex", alignItems: "baseline", gap: "10px", flexWrap: "wrap" },
		        children: [
		          jsx("span", { key: "t", style: { color: T.ink, fontWeight: 560 }, children: "哨兵检测" }),
		          jsx("span", { key: "p", "data-oecm-spike": "sentry-run-count", style: { color: T.ink2 }, children: "已完成 " + run.percentText }),
		          run.etaText === "" ? null : jsx("span", { key: "e", "data-oecm-spike": "sentry-run-eta", style: { color: T.ink3 }, children: run.etaText }),
		        ],
		      }),
		      jsx("div", {
		        key: "track",
		        style: { height: "6px", borderRadius: "3px", background: T.surface2, overflow: "hidden" },
		        children: jsx("div", {
		          style: { height: "100%", width: String(run.percent) + "%", background: T.brand, transition: "width .3s" },
		        }),
		      }),
		      run.notes.map(function (n, i) {
		        return jsx("div", { key: "n" + String(i), "data-oecm-spike": "sentry-run-note", style: { color: T.ink3 }, children: n });
		      }),
		    ],
		  });
		}

		/**
		 * 进度区（**只在设备专属视图**：那是"这台设备在跑什么"）。
		 *
		 * ⚠️ 措辞纪律：轮询 1 秒 ⇒ 界面上的数字**最坏晚 1 秒** ⇒ 文案写「每 1 秒刷新」，
		 *    **不写「实时」**（后端 `InspectionProgressRoutes` 的文件头就是这么要求的）。
		 */
		function ProgressBlock(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;

		  const [view, setView] = React.useState({ kind: "loading" });

		  /**
		   * ★★ 跑到**终态**时通知外面一次（用户实测到的一次自相矛盾）。
		   *
		   * ⚠️ 真实的故障现场：点「重新巡检」→ 进度区写着 `state=SUCCESS · 已完成 4/4`，
		   *    而下面报告区那句还是「还没有巡检报告」—— 因为**报告是跑完才在 OECM 里生成的**，
		   *    而面板只在挂载/刷新时取报告。用户得**手动点一次「刷新(只读)」**才看得见刚跑出来的报告。
		   *    ⇒ 终态时让外面重取一次报告。
		   * ⚠️ 每种终态**只通知一次**（ref 记住），否则"重取 ⇒ 重渲染 ⇒ 再通知"会自激。
		   * ⚠️ 与既有接线纪律不冲突：`shouldPoll` 的语义、触发成功才重取进度、刷新不动进度，
		   *    一条都没动 —— 这里只是**多了一条出口**（进度 → 报告）。
		   */
		  const settledRef = React.useRef(null);
		  React.useEffect(function () {
		    const terminal = ["success", "failed", "cancelled"].indexOf(view.kind) >= 0;
		    if (!terminal) { settledRef.current = null; return; }
		    if (settledRef.current === view.kind) return;
		    settledRef.current = view.kind;
		    if (typeof props.onSettled === "function") props.onSettled();
		  }, [view.kind]);
		  const [ticks, setTicks] = React.useState(0);
		  /** ★ t87：触发成功后的有界宽限（见下面 `progressShouldPoll` 的说明）。 */
		  const [forcePoll, setForcePoll] = React.useState(false);
		  const [graceBase, setGraceBase] = React.useState(0);

		  const load = React.useCallback(function () {
		    callJson(ROUTES.PROGRESS + "?device=" + encodeURIComponent(String(props.deviceId)))
		      .then(function (r) { setView(progressView(r)); })
		      .catch(function (e) { setView({ kind: "error", code: "PLUGIN_ROUTE_UNAVAILABLE", message: String(e && e.message ? e.message : e) }); });
		  }, [props.deviceId]);

		  // ★★ t87 的接线：`props.refetchToken` 由**触发成功**那条路 bump（不是报告的 nonce）
		  //    ⇒ 同一次交互里进度就会被重取，而不是等"下一次别的什么变化"。
		  React.useEffect(function () { load(); }, [load, props.refetchToken]);

		  /**
		   * 触发成功后的**有界宽限**：`refetchToken` 一变就打开，看到终态或满
		   * `PROGRESS_GRACE_TICKS` 次轮询就关（≈10 秒；不会永远转）。
		   */
		  React.useEffect(function () {
		    if (props.refetchToken === undefined || props.refetchToken === 0) return;
		    setForcePoll(true);
		    setGraceBase(ticks);
		  }, [props.refetchToken]);

		  // ★ 轮询**只在"在跑"（或触发后的宽限里）时开**：依赖 `view.kind`/`forcePoll` ⇒
		  //   状态一变终态，cleanup 会清掉定时器，下一次 effect 直接 early-return（不建新定时器）。
		  React.useEffect(function () {
		    if (!progressShouldPoll(view, forcePoll)) return undefined;
		    const timer = setInterval(function () {
		      setTicks(function (n) { return n + 1; });
		      load();
		    }, 1000);
		    return function () { clearInterval(timer); };
		  }, [view.kind, view.state, forcePoll, load]);

		  // ★ 宽限的收尾：看到终态、或已经问过足够多次 ⇒ 关掉（两条路都写在这里，别处不许关）
		  React.useEffect(function () {
		    if (forcePoll !== true) return;
		    const terminal = ["success", "failed", "cancelled"].indexOf(view.kind) >= 0;
		    const spent = ticks - graceBase >= PROGRESS_GRACE_TICKS;
		    if (terminal || spent) setForcePoll(false);
		  }, [forcePoll, view.kind, ticks, graceBase]);

		  // ★ 只有"拿到一个数字"才可能有条：`null`/`undefined`/非数字一律没有条 ——
		  //   这一条是结构性的（不是"记得别画"），也顺带保证 DOM 里永远不会出现 undefined。
		  const pct = typeof view.percent === "number" && Number.isFinite(view.percent) ? view.percent : null;

		  /**
		   * ★★ 分段式进度（设计稿 02；t17 起 **5 段**）：一次巡检 = 前置哨兵 + 4 个采集步骤。
		   *
		   * 一根百分条说不出"现在卡在哪一步"，而排障要的**正是**这个 ——
		   * 而且它在失败时只能不画（见 `progressView` 里 percent=null 的那条），
		   * 于是最需要信息的时刻反而什么都没有。
		   * ⇒ 每段一个 bar + 自己的状态字（已返回 / 正在进行 / 待开始 / 失败）。
		   *
		   * ⚠️ 分段表在 `@oecm-progress` 的 `PROGRESS_STEP_DEFS`（**哨兵第 0 段**，顺序 = 后端
		   *    `InspectionPhase` 的枚举顺序；`test/progress-steps.test.mjs` 直接对后端源码比）。
		   * ⚠️ 步名**照抄后端的 wire 名**，不翻译、不起别名；括号里的中文只是补充说明。
		   * ⚠️ `data-percent` 仍然**只在** percent 非 null 时出现 ——
		   *    "失败不给卡在 99%" 那条规则一个字没动（它管的是**百分比**，不是步态）。
		   */
		  // ★ 分段与状态都由 `@oecm-progress` 的纯函数给（哨兵是**第 0 段**；分母来自后端 `totalSteps`）。
		  const bar = jsx(ProgressStepsBar, { key: "bar", view: view, pct: pct });
		  // ★ t25：第二根条（哨兵检测自己的推进）——数据来自**同一次**进度轮询，不另起轮询。
		  const sentryBar = jsx(SentryRunBar, { key: "sentry-run", run: view.sentryRun });

		  let body;
		  if (view.kind === "loading") {
		    body = jsx("div", { "data-oecm-spike": "progress-loading", style: { color: T.ink3 }, children: "正在取进度…" });
		  } else if (view.kind === "none") {
		    // ★★ 404 no_progress ⇒ **没在跑**：这里**没有 bar 元素**（不是 0% 的条）
		    // 括号里是后端注释的自我引用（"这不是「进度 0%」"），对用户是噪音：只留事实。
		    body = jsx("div", { "data-oecm-spike": "progress-none", children: "当前没有在跑的巡检。" });
		  } else if (view.kind === "error") {
		    body = jsx("div", { "data-oecm-spike": "progress-error", style: { color: T.dangerInk }, children:
		      "取进度失败：" + view.message + "（" + view.code + "）" + (view.required === "" ? "" : "—— 需要能力 " + view.required) });
		  } else if (view.kind === "running") {
		    body = jsxs("div", { key: "r", "data-oecm-spike": "progress-running", children: [
		      // ⚠️ 人话在前（"已完成 4/4 · 完成于 …"），原始 `state=` 那种字段名收进技术细节 ——
		      //    与设备列表屏、事实块同一条纪律（内部标识符不进正文）。
		      jsxs("div", { key: "1", children: [
		        jsx("span", { key: "s", style: { fontWeight: 600 }, children: view.kind === "success" ? "上次巡检已完成" : view.kind === "failed" ? "上次巡检失败" : view.kind === "cancelled" ? "上次巡检已取消" : "正在巡检" }),
		        jsx("span", { key: "c", style: { color: T.ink3 }, children: " · 已完成 " + String(view.done) + "/" + String(view.total) + (view.finishedAt === "" ? "" : " · 完成于 " + formatLocal(view.finishedAt)) }),
		        // ★ `currentStep="sentry"` 要有标签（"正在做哨兵检测…"）：后端知道"正在做哪一步"，
		        //   而 `doneSteps` 只在段**做完**时才 +1 ⇒ 光看条会差一步。认不出的步不给标签（不编）。
		        (function () {
		          const desc = progressStepDesc(view.currentStep);
		          return desc === "" ? null : jsx("span", { key: "cur", "data-oecm-spike": "progress-current-step", style: { color: T.ink3 }, children: " · 正在做" + desc + "…" });
		        })(),
		      ] }),
		      bar,
		      jsx("div", { key: "2", "data-oecm-spike": "progress-polling", style: { color: T.ink3 }, children:
		        "每 1 秒刷新（轮询；界面上的数字最坏晚 1 秒）" }),
		    ] });
		  } else if (view.kind === "success") {
		    body = jsxs("div", { key: "s", "data-oecm-spike": "progress-success", children: [
		      jsx("div", { key: "1", children: "state=" + view.state + " · 已完成 " + String(view.done) + "/" + String(view.total) + (view.finishedAt === "" ? "" : " · 完成于 " + formatLocal(view.finishedAt)) }),
		      bar,
		    ] });
		  } else if (view.kind === "failed" || view.kind === "cancelled") {
		    // ★★ 失败**不画条**（percent 是 null ⇒ 上面那个 bar 压根没构造）：显示失败在哪一步 + 后端的话
		    body = jsxs("div", { key: "f", "data-oecm-spike": "progress-failed", children: [
		      jsx("div", { key: "1", children: "state=" + view.state + " · 未完成 " + String(view.done) + "/" + String(view.total) + (view.failedStep === "" ? "" : " · 失败在 " + view.failedStep) }),
		      view.message === "" ? null : jsx("div", { key: "2", "data-oecm-spike": "progress-failed-message", style: { color: T.dangerInk }, children: withEmphasis(view.message) }),
		    ] });
		  } else {
		    body = jsx("div", { key: "o", "data-oecm-spike": "progress-other", children:
		      "state=" + view.state + " · 已完成 " + String(view.done) + "/" + String(view.total) + "（未登记的状态值，原样显示）" });
		  }

		  return jsxs("section", {
		    "data-oecm-spike": "progress",
		    "data-progress-kind": view.kind,
		    "data-progress-ticks": String(ticks),
		    style: { marginBottom: "12px", padding: "10px", border: "1px solid " + T.line, borderRadius: "8px", fontSize: "12px" },
		    children: [
		      // ⚠️ 这一行**不动**：括号里那两句是**操作信息**，不是机制说明 ——
		      //    「每次现读后端，不缓存」说明它不会给你看旧数，「每 1 秒刷新」说明它自己会动。
		      //    我一度把它挪进问号的 tooltip，被 `progress-wire.test.mjs` 那条措辞网拦下了：
		      //    那两句是 t81 特意定死的（此前写的是"后端快照"，会让人以为不会动）——
		      //    把它们藏进 tooltip 等于把"这页是活的"这件事藏起来，那是**倒退**。
		      //    ⇒ 问号只用于**机制说明**（下面几个块的"为什么这样设计"），不用于操作信息。
		      // 2026-11 裁决：删掉"不缓存 / 每 1 秒刷新"这类**机制说明** —— 进度条会动这件事自明。
		      jsx("div", { key: "h", style: { fontSize: "12px", color: T.ink3 }, children: "巡检进度" }),
		      body,
		      sentryBar,
		      // ★ t16：这一轮哨兵跑没跑（后端 `sentry` 字段；没有就整行不渲染）。
		      jsx(SentryPhaseLine, {
		        key: "sp",
		        phase: view.sentry,
		        slot: "progress-sentry",
		        withTech: true,
		      }),
		    ],
		  });
		}

		// ============================================================================
		// ★★「交叉」页签：一台设备的**交叉连接**（本页当初被删是因为**没有数据源**）
		//
		// 后端 `GET /api/devices/cross-links?id=`（`DeviceCrossLinksRoutes`）上线后它有了唯一真源：
		// **现读设备**的一次 `links` 取数（不是上次巡检的快照）。
		//
		// 四个状态必须分得开（后端用状态码替我们把它们分开了，面板不许再合并）：
		//   · 正在读         —— 现读要建一次会话（秒级；后端上限 30s）
		//   · 有交叉         —— 逐条列：端口对 / 模式 / 两个方向的状态 / 四个衰减
		//   · **没有交叉**   —— `count:0`：设备**明确**回答"没有"，这是事实，不是错误
		//   · **取不到**     —— `502 cross_links_unavailable` 等：**绝不画成空表**
		//     （空表会被读成"没有交叉"这个断言；"没证据"和"没有"是两件事）
		//
		// ⚠️ 三条不许破的细节：
		//   ① `null`（本次没读到）≠ `LINK_DOWN` ⇒ 单元格显示「未返回」；缺了哪些位置由后端
		//      `missingPaths` 给（原文只进折叠）。后端模型里那条教训是"absent 解析成 DOWN 会让
		//      ONE_WAY 业务全量误报"，面板不重犯。
		//   ② 值照抄后端词汇表：`TWO_WAY` / `LINK_UP` 是**后端的词**，面板不起中文别名（纪律④）。
		//   ③ **不轮询**：后端写明"打开页面读一次"；唯一的刷新是用户点「重新读取」。
		// ============================================================================

		/** @oecm-cross-links:begin */
		/** 没读到的叶：**不是** LINK_DOWN、不是 0（后端 `missingPaths` 与之一一对应）。 */
		const CROSS_UNKNOWN = "未返回";

		/** 一个可空字段 → 单元格文本（`null`/`undefined`/空串 ⇒ 「未返回」）。 */
		function crossCell(value) {
		  if (value === null || value === undefined) return CROSS_UNKNOWN;
		  if (typeof value === "string" && value.trim() === "") return CROSS_UNKNOWN;
		  return String(value);
		}

		/**
		 * 一个方向的衰减：绝对值 + 相对值（单位 dBm，后端解析层已 ÷10）。
		 * ⚠️ 数值**原样**印（不四舍五入、不重算）；缺哪个就把哪个标成「未返回」。
		 */
		function crossAttenCell(absolute, relative) {
		  const shown = function (v) { return v === null || v === undefined ? CROSS_UNKNOWN : String(v) + " dBm"; };
		  return "绝对 " + shown(absolute) + " · 相对 " + shown(relative);
		}

		/**
		 * 一次取数结果 → 视图状态（纯函数：渲染与测试共用**同一份**判据）。
		 *
		 * `result` 是 `callJson` 的返回 `{ ok, status, body }`：
		 *   · 成功：`body.response` 就是后端那份 JSON（`device`/`takenAt`/`count`/`links`/`missingPaths`）
		 *   · 失败：宿主半边的 `body.error{code,message,detail}`，或上游顶层 `{error:"…",message:…}`
		 * ⚠️ 失败**没有** `links` 字段（连空数组都不给）：调用方据此**不可能**把"取不到"画成空表。
		 */
		function crossLinksView(result) {
		  const body = result !== null && result !== undefined && result.body !== null && result.body !== undefined ? result.body : null;
		  const up = body !== null && body.response !== undefined && body.response !== null && typeof body.response === "object" ? body.response : null;
		  if (result !== null && result !== undefined && result.ok === true && up !== null) {
		    const links = Array.isArray(up.links) ? up.links : [];
		    // ⚠️ `count` 用后端给的那个数（缺了才退回数组长度 —— 那是同一件事的另一种算法，不是重算口径）。
		    const count = typeof up.count === "number" ? up.count : links.length;
		    return {
		      kind: count === 0 ? "empty" : "links",
		      count: count,
		      status: result.status === undefined ? 200 : result.status,
		      device: textOf(up.device),
		      takenAt: textOf(up.takenAt),
		      links: links,
		      missingPaths: Array.isArray(up.missingPaths) ? up.missingPaths.map(function (p) { return textOf(p); }) : [],
		      raw: up,
		    };
		  }
		  const status = result === null || result === undefined || result.status === undefined ? 0 : result.status;
		  // 宿主半边自己的错误：{ error: { code, message, detail } }
		  const hostError = body !== null && body.error !== null && body.error !== undefined ? body.error : null;
		  if (hostError !== null && typeof hostError === "object") {
		    return {
		      kind: "error",
		      status: status,
		      code: textOf(hostError.code),
		      message: textOf(hostError.message),
		      detail: textOf(hostError.detail),
		      raw: body,
		    };
		  }
		  // 上游（OECM）的错误：顶层 { error: "code", message, step, reason, fixHint, … }，原样带回
		  const e = up !== null ? up : (body !== null ? body : {});
		  return {
		    kind: "error",
		    status: status,
		    code: typeof e.error === "string" ? e.error : "",
		    message: textOf(e.message) !== "" ? textOf(e.message) : "取不到这台设备的交叉连接",
		    step: textOf(e.step),
		    reason: textOf(e.reason),
		    fixHint: textOf(e.fixHint),
		    required: textOf(e.required),
		    raw: e,
		  };
		}
		/** @oecm-cross-links:end */

		/** 「交叉」页签打的那一条同源路由（`?id=` 只带设备 id —— 宿主半边不转发任意查询串）。 */
		function crossLinksUrl(deviceId) {
		  return ROUTES.CROSS_LINKS + "?id=" + encodeURIComponent(String(deviceId));
		}

		/**
		 * 取数壳：**打开页签时读一次** + 用户点「重新读取」再读一次；不做轮询、不缓存。
		 *
		 * ⚠️ 卸载时 `alive=false`：现读一次可能几秒，切走之后不允许再 setState。
		 */
		function CrossLinksTab(props) {
		  const React = require("react");
		  const jsx = require("react/jsx-runtime").jsx;
		  const [result, setResult] = React.useState(null);
		  const [nonce, setNonce] = React.useState(0);
		  React.useEffect(function () {
		    let alive = true;
		    setResult(null);
		    callJson(crossLinksUrl(props.deviceId)).then(function (r) {
		      if (alive) setResult(r);
		    });
		    return function () {
		      alive = false;
		    };
		  }, [props.deviceId, nonce]);
		  return jsx(CrossLinksView, {
		    view: result === null ? { kind: "loading" } : crossLinksView(result),
		    deviceId: props.deviceId,
		    onReload: function () { setNonce(function (n) { return n + 1; }); },
		  });
		}

		/**
		 * 「交叉」页签的**纯渲染**（`view` 由 [crossLinksView] 给出）。
		 *
		 * ⚠️ 正文只放**数据**与**操作事实**（读数时刻 / 缺了几个叶 / 后端原话）；
		 *    路由串、字段名、`missingPaths` 原文、原始 JSON 全部收进「技术细节」折叠
		 *    （纪律③：一个都不进正文，也一个都不删）。
		 */
		function CrossLinksView(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  const view = props.view !== null && props.view !== undefined ? props.view : { kind: "loading" };
		  const loading = view.kind === "loading";
		  const isRows = view.kind === "links" || view.kind === "empty";
		  const columns = ["源端口", "目的端口", "交叉模式", "源→目的", "目的→源", "源→目的 衰减", "目的→源 衰减"];

		  const subline = loading
		    ? "正在向设备读取交叉连接（现读设备，不是上次巡检的快照）…"
		    : view.kind === "error"
		      ? "本次没读到"
		      : (textOf(view.takenAt) === "" ? String(view.count) + " 条" : "读数时刻 " + formatLocal(view.takenAt) + " · " + String(view.count) + " 条");

		  let body;
		  if (loading) {
		    // ⚠️ 等待态写清"为什么慢"（现读设备 / 不是快照）：这是操作事实，用户据此决定要不要等。
		    body = jsx("div", {
		      key: "b",
		      "data-oecm-spike": "cross-loading",
		      style: { padding: "20px 16px", color: T.ink3, fontSize: "12.5px" },
		      children: "正在向设备读取交叉连接（现读设备，不是上次巡检的快照）…",
		    });
		  } else if (view.kind === "error") {
		    // ⚠️ 只显示**后端原话**（message + fixHint）：面板不编诊断、不猜设备状态。
		    body = jsxs("div", {
		      key: "b",
		      "data-oecm-spike": "cross-error",
		      "data-status": String(view.status),
		      style: { padding: "14px 16px", display: "grid", gap: T.s2 },
		      children: [
		        jsx("div", { key: "m", "data-oecm-spike": "cross-error-message", style: { fontSize: "13px", color: T.dangerInk, lineHeight: 1.65 }, children: view.message }),
		        view.fixHint === "" ? null : jsx("div", { key: "f", "data-oecm-spike": "cross-error-hint", style: { fontSize: "12.5px", color: T.ink2, lineHeight: 1.65 }, children: view.fixHint }),
		      ],
		    });
		  } else if (view.kind === "empty") {
		    // ★ 空态：设备**明确**回答"没有交叉"。中性文字（不是红色、不是"未评估"）。
		    body = jsx("div", {
		      key: "b",
		      "data-oecm-spike": "cross-empty",
		      style: { padding: "22px 16px", color: T.ink3, fontSize: "12.5px" },
		      children: "这台设备当前没有交叉连接。",
		    });
		  } else {
		    body = jsxs("div", {
		      key: "b",
		      "data-oecm-spike": "cross-table-wrap",
		      children: [
		        view.missingPaths.length === 0
		          ? null
		          : jsx("div", {
		            key: "mp",
		            "data-oecm-spike": "cross-missing",
		            style: { padding: "10px 16px", fontSize: "12px", color: T.warnInk, borderBottom: "1px solid " + T.line, lineHeight: 1.6 },
		            // 与 1725 同族（2026-11 裁决）：只报事实（几个字段没有返回），不解释"这不代表坏"。
		            children: "本次读数有 " + String(view.missingPaths.length) + " 个字段没有返回。",
		          }),
		        jsxs("table", {
		          "data-oecm-spike": "cross-table",
		          style: { width: "100%", borderCollapse: "separate", borderSpacing: 0 },
		          children: [
		            jsx("thead", {
		              key: "h",
		              children: jsx("tr", {
		                children: columns.map(function (c, i) { return jsx("th", { key: "h" + String(i), style: TH, children: c }); }),
		              }),
		            }),
		            jsx("tbody", {
		              key: "b",
		              children: view.links.map(function (link, i) {
		                const row = link !== null && link !== undefined ? link : {};
		                const cell = i === view.links.length - 1 ? TD_LAST : TD;
		                const mono = Object.assign({}, cell, { fontFamily: T.mono, fontSize: "12px" });
		                return jsxs("tr", {
		                  key: "l" + String(i),
		                  "data-oecm-spike": "cross-row",
		                  "data-src-port": textOf(row.srcPort),
		                  "data-dst-port": textOf(row.dstPort),
		                  children: [
		                    jsx("td", { key: "s", style: mono, children: textOf(row.srcPort) }),
		                    jsx("td", { key: "d", style: mono, children: textOf(row.dstPort) }),
		                    jsx("td", { key: "m", style: cell, children: crossCell(row.crossMode) }),
		                    jsx("td", { key: "a", style: cell, children: crossCell(row.srcDstState) }),
		                    jsx("td", { key: "b", style: cell, children: crossCell(row.dstSrcState) }),
		                    jsx("td", { key: "c", style: cell, children: crossAttenCell(row.srcDstAbsoluteAttenDbm, row.srcDstRelativeAttenDbm) }),
		                    jsx("td", { key: "e", style: cell, children: crossAttenCell(row.dstSrcAbsoluteAttenDbm, row.dstSrcRelativeAttenDbm) }),
		                  ],
		                });
		              }),
		            }),
		          ],
		        }),
		      ],
		    });
		  }

		  // ── 「技术细节」：原始 JSON 与一切内部标识符都在这里（正文一个字都不留）──────
		  const raw = view.raw !== undefined && view.raw !== null ? view.raw : null;
		  const tech = raw === null ? null : jsxs("details", {
		    key: "tech",
		    "data-oecm-spike": "cross-tech",
		    className: "oecm-details oecm-tech",
		    children: [
		      jsx("summary", { key: "s", className: "oecm-details-summary", children: "技术细节（后端原始字段）" }),
		      jsxs("div", { key: "b", style: { padding: "0 14px 12px", display: "grid", gap: "7px" }, children: [
		        jsx(TechRow, {
		          key: "st",
		          slot: "cross-tech-status",
		          label: "本次读数",
		          value: "HTTP " + String(view.status),
		        }),
		        isRows ? null : jsx(TechRow, { key: "code", slot: "cross-tech-code", label: "error", value: view.code === "" ? "（没有 code）" : view.code }),
		        isRows ? null : jsx(TechRow, { key: "req", slot: "cross-tech-required", label: "required", value: view.required === "" ? "（没有）" : view.required }),
		        isRows ? null : jsx(TechRow, { key: "step", slot: "cross-tech-step", label: "step", value: view.step === "" ? "（没有）" : view.step }),
		        isRows ? null : jsx(TechRow, { key: "reason", slot: "cross-tech-reason", label: "reason", value: view.reason === "" ? "（没有）" : view.reason }),
		        jsx("div", {
		          key: "json",
		          "data-oecm-spike": "cross-tech-json",
		          style: { fontFamily: T.mono, fontSize: "11.5px", color: T.ink2, whiteSpace: "pre-wrap", wordBreak: "break-all", fontVariantNumeric: "tabular-nums" },
		          children: JSON.stringify(raw, null, 2),
		        }),
		      ] }),
		    ],
		  });

		  return jsxs("section", {
		    "data-oecm-spike": "page-cross",
		    "data-phase": view.kind,
		    "data-count": isRows ? String(view.count) : "",
		    className: "oecm-card",
		    children: [
		      jsxs("div", {
		        key: "h",
		        className: "oecm-section-head",
		        children: [
		          jsx("h2", { key: "t", className: "oecm-section-title", children: "交叉连接" }),
		          jsx("span", { key: "s", className: "oecm-page-sub", children: subline }),
		          jsx("div", { key: "sp", style: { flex: 1 } }),
		          // ⚠️ 读取中**不给**按钮：现读一次就是一条会话，不能让用户叠着发。
		          loading ? null : jsx(Button, {
		            key: "r",
		            "data-oecm-spike": "cross-reload",
		            variant: "outline",
		            size: "sm",
		            title: "重新向设备读一次交叉连接（每次都是现读，不取缓存）",
		            onClick: props.onReload,
		            children: "重新读取",
		          }),
		        ],
		      }),
		      body,
		      tech,
		    ],
		  });
		}

		// ============================================================================
		// ★★ OXC 组网交叉视图（独立入口；数据只来自后端同一份只读快照）
		//
		// 契约：docs/handoff/OXC组网交叉视图-设计与交接.md §6 / §7。
		//   · 浏览器不直连设备；GET 只读后端缓存，POST 只触发只读刷新并合并轮次。
		//   · 左图计数只来自后端 `edges`；右图端口/弧线只来自同一快照的 `devices`。
		//   · 选中组对时只按端口归属做断言式过滤（不重算第二套权威聚合），
		//     显示条数仍取后端该组对 `count`；明细列表与弧线使用同一筛选结果。
		//   · 不把原始拓扑 JSON / 弧线全量写进 DOM 或控制台。
		// ============================================================================
		/** @oecm-topology-view:begin */
		const TOPOLOGY_DEVICE_STATUS = {
		  FRESH: { label: "最新", tone: "ok" },
		  STALE: { label: "旧值", tone: "warn" },
		  UNAVAILABLE: { label: "不可用", tone: "danger" },
		  PENDING: { label: "等待首次读取", tone: "neutral" },
		  NOT_APPLICABLE: { label: "不涉及本视图", tone: "neutral" },
		};

		const TOPOLOGY_ERROR_LABEL = {
		  not_managed: "设备未纳管",
		  trust_not_confirmed: "信任未确认",
		  credential_unavailable: "凭据不可用",
		  busy: "设备忙，稍后重试",
		  timeout: "读取超时",
		  cross_links_unavailable: "交叉数据不可用",
		};

		const TOPOLOGY_PALETTE = [
		  "var(--o-group-1)",
		  "var(--o-group-2)",
		  "var(--o-group-3)",
		  "var(--o-group-4)",
		  "var(--o-group-5)",
		  "var(--o-group-6)",
		];

		const TOPOLOGY_REFRESH_LABEL = {
		  RUNNING: { label: "手动刷新进行中", tone: "info" },
		  DONE: { label: "手动刷新已完成", tone: "ok" },
		  PARTIAL: { label: "手动刷新部分完成", tone: "warn" },
		  FAILED: { label: "手动刷新失败", tone: "danger" },
		};

		/** 标量 → 文本（非标量只回空串，避免把对象拼成静默写错记号）。 */
		function topoText(value) {
		  if (value === null || value === undefined) return "";
		  if (typeof value === "string") return value;
		  if (typeof value === "number") return Number.isFinite(value) ? String(value) : "";
		  if (typeof value === "boolean") return String(value);
		  return "";
		}

		/** 将设备角色的 wire 值转换为用户可见名称；数据字段和协议值保持原样。 */
		function topologyRoleLabel(value) {
		  const role = topoText(value);
		  return role === "OXC" ? "OCS" : role;
		}

		/** 数字容错（只用于显示/布局；不改写后端字段）。 */
		function topoNum(value) {
		  if (value === null || value === undefined || value === "") return null;
		  if (typeof value === "number") return Number.isFinite(value) ? value : null;
		  if (typeof value === "string" && value.trim() !== "") {
		    const n = Number(value.trim());
		    return Number.isFinite(n) ? n : null;
		  }
		  return null;
		}

		/** 给人看的本地时间（纯函数块内可独立运行）。 */
		function topoLocalTime(iso) {
		  const raw = topoText(iso);
		  if (raw === "") return "";
		  if (typeof formatLocal === "function") return formatLocal(raw);
		  return raw;
		}

		/** 按 UTF-8 字节序比较字符串（Group ID 与组对显示顺序的稳定依据）。 */
		function topologyUtf8Compare(a, b) {
		  const sa = topoText(a);
		  const sb = topoText(b);
		  if (sa === sb) return 0;
		  if (typeof TextEncoder !== "undefined") {
		    const enc = new TextEncoder();
		    const ba = enc.encode(sa);
		    const bb = enc.encode(sb);
		    const n = Math.min(ba.length, bb.length);
		    for (let i = 0; i < n; i += 1) {
		      if (ba[i] !== bb[i]) return ba[i] < bb[i] ? -1 : 1;
		    }
		    return ba.length < bb.length ? -1 : 1;
		  }
		  return sa < sb ? -1 : 1;
		}

		/** 管理 IP 的稳定排序（IPv4 数值优先，其余按字符序）。 */
		function topologyIpCompare(a, b) {
		  const sa = topoText(a);
		  const sb = topoText(b);
		  const pa = sa.split(".");
		  const pb = sb.split(".");
		  if (pa.length === 4 && pb.length === 4) {
		    const na = pa.map(function (x) { return /^\d+$/.test(x) ? Number(x) : null; });
		    const nb = pb.map(function (x) { return /^\d+$/.test(x) ? Number(x) : null; });
		    if (na.every(function (x) { return x !== null; }) && nb.every(function (x) { return x !== null; })) {
		      for (let i = 0; i < 4; i += 1) {
		        if (na[i] !== nb[i]) return na[i] < nb[i] ? -1 : 1;
		      }
		      return 0;
		    }
		  }
		  return topologyUtf8Compare(sa, sb);
		}

		/** 无序组对匹配（不交换设备方向，只判两组是否相同）。 */
		function topologyPairMatch(a, b, c, d) {
		  return (a === c && b === d) || (a === d && b === c);
		}

		/** 点击/键盘选择组对：点同一条边再次触发则取消筛选。 */
		function topologyNextSelection(current, edge) {
		  if (edge === null || edge === undefined) return null;
		  if (current !== null && current !== undefined &&
		    topologyPairMatch(current.a, current.b, edge.groupA, edge.groupB)) {
		    return null;
		  }
		  return { a: edge.groupA, b: edge.groupB };
		}

		/** 后端视图响应归一化成渲染所需的只读模型（字段缺失不补业务默认值）。 */
		function topologyNormalizeView(raw) {
		  if (raw === null || typeof raw !== "object" || Array.isArray(raw)) return null;
		  const state = topoText(raw.state) || "UNKNOWN";
		  const revision = raw.revision === null || raw.revision === undefined ? "" : topoText(raw.revision);
		  const covRaw = raw.coverage !== null && typeof raw.coverage === "object" && !Array.isArray(raw.coverage)
		    ? raw.coverage
		    : null;
		  const coverage = covRaw === null ? null : {
		    eligible: topoNum(covRaw.eligible),
		    fresh: topoNum(covRaw.fresh),
		    stale: topoNum(covRaw.stale),
		    unavailable: topoNum(covRaw.unavailable),
		    pending: topoNum(covRaw.pending),
		  };

		  const seenGroups = new Set();
		  const groups = [];
		  if (Array.isArray(raw.groups)) {
		    for (const g of raw.groups) {
		      if (g === null || typeof g !== "object" || Array.isArray(g)) continue;
		      const id = topoText(g.id);
		      if (id === "" || seenGroups.has(id)) continue;
		      seenGroups.add(id);
		      groups.push({ id: id });
		    }
		  }
		  groups.sort(function (a, b) { return topologyUtf8Compare(a.id, b.id); });
		  const groupColor = new Map();
		  groups.forEach(function (g, i) {
		    groupColor.set(g.id, TOPOLOGY_PALETTE[i % TOPOLOGY_PALETTE.length]);
		  });

		  const edges = [];
		  if (Array.isArray(raw.edges)) {
		    for (const e of raw.edges) {
		      if (e === null || typeof e !== "object" || Array.isArray(e)) continue;
		      const groupA = topoText(e.groupA);
		      const groupB = topoText(e.groupB);
		      if (groupA === "" || groupB === "") continue;
		      edges.push({
		        groupA: groupA,
		        groupB: groupB,
		        count: topoNum(e.count),
		        staleCount: topoNum(e.staleCount),
		      });
		    }
		  }

		  const devices = [];
		  if (Array.isArray(raw.devices)) {
		    for (const d of raw.devices) {
		      if (d === null || typeof d !== "object" || Array.isArray(d)) continue;
		      const ports = [];
		      if (Array.isArray(d.ports)) {
		        for (const p of d.ports) {
		          if (p === null || typeof p !== "object" || Array.isArray(p)) continue;
		          const no = topoNum(p.no);
		          const groupId = topoText(p.groupId);
		          if (no === null || !Number.isInteger(no) || groupId === "") continue;
		          ports.push({
		            no: no,
		            groupId: groupId,
		            switchId: topoText(p.switchId),
		            switchKind: topoText(p.switchKind),
		            switchPort: topoText(p.switchPort),
		          });
		        }
		      }
		      ports.sort(function (a, b) { return a.no - b.no; });
		      const arcs = [];
		      if (Array.isArray(d.arcs)) {
		        for (const a of d.arcs) {
		          if (a === null || typeof a !== "object" || Array.isArray(a)) continue;
		          const src = topoNum(a.src);
		          const dst = topoNum(a.dst);
		          if (src === null || dst === null) continue;
		          arcs.push({
		            src: src,
		            dst: dst,
		            crossMode: a.crossMode === null || a.crossMode === undefined ? null : topoText(a.crossMode),
		            srcDstState: a.srcDstState === null || a.srcDstState === undefined ? null : topoText(a.srcDstState),
		            dstSrcState: a.dstSrcState === null || a.dstSrcState === undefined ? null : topoText(a.dstSrcState),
		          });
		        }
		      }
		      const warnings = [];
		      if (Array.isArray(d.qualityWarnings)) {
		        for (const w of d.qualityWarnings) {
		          const t = topoText(w);
		          if (t !== "") warnings.push(t);
		        }
		      }
		      devices.push({
		        oxcIp: topoText(d.oxcIp),
		        status: topoText(d.status),
		        refreshing: d.refreshing === true,
		        takenAt: d.takenAt === null || d.takenAt === undefined ? "" : topoText(d.takenAt),
		        errorCode: d.errorCode === null || d.errorCode === undefined ? "" : topoText(d.errorCode),
		        ports: ports,
		        arcs: arcs,
		        intraGroupCount: topoNum(d.intraGroupCount),
		        qualityWarnings: warnings,
		      });
		    }
		  }
		  devices.sort(function (a, b) { return topologyIpCompare(a.oxcIp, b.oxcIp); });

		  const manualRaw = raw.manualRefresh !== null && typeof raw.manualRefresh === "object" && !Array.isArray(raw.manualRefresh)
		    ? raw.manualRefresh
		    : null;
		  const manualRefresh = manualRaw === null ? null : {
		    id: topoText(manualRaw.id),
		    status: topoText(manualRaw.status),
		    finishedAt: manualRaw.finishedAt === null || manualRaw.finishedAt === undefined ? "" : topoText(manualRaw.finishedAt),
		  };

		  // 负载仅消费与当前组网 revision 同源的内嵌快照；旧版/跨版本负载一律未知。
		  const loadRaw = raw.switchLoad !== null && typeof raw.switchLoad === "object" && !Array.isArray(raw.switchLoad)
		    ? raw.switchLoad
		    : null;
		  const switchLoad = loadRaw !== null && topoText(loadRaw.revision) === revision
		    ? topologyNormalizeSwitchLoad(loadRaw, revision)
		    : null;

		  return {
		    state: state,
		    revision: revision,
		    refreshIntervalSec: topoNum(raw.refreshIntervalSec),
		    coverage: coverage,
		    groups: groups,
		    groupColor: groupColor,
		    edges: edges,
		    devices: devices,
		    manualRefresh: manualRefresh,
		    switchLoad: switchLoad,
		  };
		}

		/** 交换机端口负载快照归一化；不信任服务端标准窗口标志，标准从未筛选交换机众数推导。 */
		function topologyNormalizeSwitchLoad(raw, topologyRevision) {
		  if (!raw || topoText(raw.revision) !== topoText(topologyRevision)) return null;
		  const switches = [];
		  if (Array.isArray(raw.switches)) {
		    for (const s of raw.switches) {
		      if (!s || typeof s !== "object" || Array.isArray(s)) continue;
		      const ports = (Array.isArray(s.ports) ? s.ports : []).filter(function (p) {
		        return p && typeof p === "object" && !Array.isArray(p) && topoText(p.port) !== "";
		      }).map(function (p) {
		        return {
		          port: topoText(p.port), inUti: topoNum(p.inUti), outUti: topoNum(p.outUti),
		          windowSec: topologyValidWindow(p.windowSec),
		        };
		      });
		      switches.push({
		        switchId: topoText(s.switchId), kind: topoText(s.kind), groupId: topoText(s.groupId),
		        status: topoText(s.status) || "UNKNOWN", refreshing: s.refreshing === true,
		        takenAt: s.takenAt == null ? "" : topoText(s.takenAt),
		        windowSec: topologyValidWindow(s.windowSec), ports: ports,
		      });
		    }
		  }
		  const links = [];
		  if (Array.isArray(raw.links)) {
		    for (const l of raw.links) {
		      const validEnd = function (e) {
		        return e && typeof e === "object" && !Array.isArray(e) && topoText(e.nodeId) !== "" && topoText(e.port) !== "";
		      };
		      if (!l || !validEnd(l.a) || !validEnd(l.b)) continue;
		      links.push({
		        a: { nodeId: topoText(l.a.nodeId), role: topoText(l.a.role), port: topoText(l.a.port) },
		        b: { nodeId: topoText(l.b.nodeId), role: topoText(l.b.role), port: topoText(l.b.port) },
		      });
		    }
		  }
		  return {
		    state: topoText(raw.state) || "UNKNOWN", revision: topoText(raw.revision),
		    snapshotSeq: topoNum(raw.snapshotSeq), generatedAt: raw.generatedAt == null ? "" : topoText(raw.generatedAt),
		    pollIntervalSec: topologyValidWindow(raw.pollIntervalSec), switches: switches, links: links,
		  };
		}

		function topologyValidWindow(value) {
		  const n = topoNum(value);
		  return n !== null && Number.isInteger(n) && n > 0 ? n : null;
		}

		/** 一机一票众数；过滤前调用，平票取最小；无有效窗口时返回 null。 */
		function topologyWindowMode(switches) {
		  const counts = new Map();
		  for (const sw of (Array.isArray(switches) ? switches : [])) {
		    const n = topologyValidWindow(sw && sw.windowSec);
		    if (n !== null) counts.set(n, (counts.get(n) || 0) + 1);
		  }
		  let best = null;
		  let bestCount = 0;
		  for (const [window, count] of counts) {
		    if (count > bestCount || (count === bestCount && (best === null || window < best))) {
		      best = window;
		      bestCount = count;
		    }
		  }
		  return best;
		}

		/** 数字组按数值升序，保留 01 与 1 的独立身份；文本组按主拓扑顺序，未分组置后。 */
		function topologyLoadDeviceCompare(a, b) {
		  if (a.groupId === b.groupId) return topologyIpCompare(a.switchId, b.switchId);
		  if (!a.groupId || !b.groupId) return a.groupId ? -1 : 1;
		  const numericA = /^\d+$/.test(a.groupId), numericB = /^\d+$/.test(b.groupId);
		  if (numericA !== numericB) return numericA ? -1 : 1;
		  if (numericA) {
		    const delta = Number(a.groupId) - Number(b.groupId);
		    if (delta) return delta;
		  }
		  return topologyUtf8Compare(a.groupId, b.groupId);
		}

		// 输入单位为百分数。每档 0.5 个百分点，左闭右开，不对原值做显示舍入。
		const TOPOLOGY_LOAD_STEP = 0.5;
		function topologyLoadHistogram(ports, field) {
		  const bins = new Map();
		  let valid = 0;
		  for (const port of ports) {
		    const value = port[field];
		    if (!Number.isFinite(value) || value < 0) continue;
		    const index = Math.floor(value / TOPOLOGY_LOAD_STEP);
		    if (!Number.isSafeInteger(index) || !Number.isSafeInteger(index + 1)) continue;
		    bins.set(index, (bins.get(index) || 0) + 1);
		    valid++;
		  }
		  const columns = Array.from(bins, function ([index, total]) {
		    return { index: index, total: total, lower: index * TOPOLOGY_LOAD_STEP, upper: (index + 1) * TOPOLOGY_LOAD_STEP };
		  }).sort(function (a, b) { return a.index - b.index; });
		  return { columns: columns, valid: valid, unknown: ports.length - valid };
		}

		/** 只为有数据的区间建柱，按档号定位保留空档。所有可见图共用两个轴。 */
		function topologyLoadHistograms(switches) {
		  const charts = new Map();
		  let slots = 0, peak = 0;
		  for (const sw of switches) {
		    const pair = { in: topologyLoadHistogram(sw.ports, "inUti"), out: topologyLoadHistogram(sw.ports, "outUti") };
		    charts.set(sw, pair);
		    for (const chart of [pair.in, pair.out]) {
		      for (const col of chart.columns) {
		        slots = Math.max(slots, col.index + 1);
		        peak = Math.max(peak, col.total);
		      }
		    }
		  }
		  const step = Math.max(1, Math.ceil(peak / 4));
		  const ceiling = Math.ceil(peak / step) * step;
		  const yTicks = [];
		  for (let n = ceiling; n >= 0; n -= step) yTicks.push(n);
		  // 只稀疏显示横轴刻度，不合并或省去中间的 0.5% 档。
		  const xTicks = [0];
		  const stride = Math.ceil(slots / 4);
		  for (let i = stride; i < slots && slots - i >= stride * 0.8; i += stride) xTicks.push(i);
		  if (slots) xTicks.push(slots);
		  return { charts: charts, slots: slots, ceiling: ceiling, yTicks: yTicks, xTicks: xTicks };
		}

		/** 导入拓扑的两端顺序不固定，端口名只在设备内唯一。 */
		function topologyPortKey(nodeId, port) {
		  return nodeId + "\u0000" + port;
		}

		function topologyPeerIndex(links) {
		  const peers = new Map();
		  function add(local, remote) {
		    const key = topologyPortKey(local.nodeId, local.port);
		    if (!peers.has(key)) peers.set(key, []);
		    peers.get(key).push(remote);
		  }
		  for (const link of links) {
		    add(link.a, link.b);
		    add(link.b, link.a);
		  }
		  return peers;
		}

		/** 某个 Group 的固定颜色（同一快照全页一致；不在映射里时退第一档）。 */
		function topologyGroupColor(view, groupId) {
		  if (view && view.groupColor instanceof Map) {
		    const hit = view.groupColor.get(topoText(groupId));
		    if (hit !== undefined) return hit;
		  }
		  return TOPOLOGY_PALETTE[0];
		}

		/** 左图稳定布局：4 组上/左/右/下，其余按排序后的稳定环形。 */
		function topologyGroupLayout(view) {
		  const groups = view && Array.isArray(view.groups) ? view.groups : [];
		  const n = groups.length;
		  const cx = 260;
		  const cy = 182;
		  const out = [];
		  if (n === 4) {
		    const fixed = [[cx, 56], [82, 182], [438, 182], [cx, 308]];
		    groups.forEach(function (g, i) {
		      out.push({ id: g.id, x: fixed[i][0], y: fixed[i][1], color: topologyGroupColor(view, g.id) });
		    });
		    return out;
		  }
		  groups.forEach(function (g, i) {
		    if (n === 1) {
		      out.push({ id: g.id, x: cx, y: cy, color: topologyGroupColor(view, g.id) });
		      return;
		    }
		    const angle = -Math.PI / 2 + (i * Math.PI * 2) / n;
		    const rx = n === 2 ? 0 : 178;
		    const ry = 126;
		    out.push({
		      id: g.id,
		      x: Math.round(cx + rx * Math.cos(angle)),
		      y: Math.round(cy + ry * Math.sin(angle)),
		      color: topologyGroupColor(view, g.id),
		    });
		  });
		  return out;
		}

		/** Count pill placement: keep clear of nodes and previously placed pills. */
		function topologyEdgeLabelPosition(pa, pb, boxW, boxH, occupied, nodes) {
		  const dx = pb.x - pa.x;
		  const dy = pb.y - pa.y;
		  // 四组十字交点留空：竖边向上、横边向左；横向位移随胶囊宽度增加。
		  const vertical = nodes.length === 4 && dx === 0;
		  const horizontal = nodes.length === 4 && dy === 0;
		  const preferred = vertical ? 0.5 - Math.sign(dy) / 8 : horizontal ? 0.5 - Math.max(44, boxW / 2 + 12) / dx : 0.5;
		  const candidates = [preferred, 1 - preferred, 0.36, 0.64, 0.25, 0.75, 0.18, 0.82, 0.5];
		  const pad = 5;
		  const overlaps = function (a, b) {
		    return Math.abs(a.x - b.x) * 2 < a.w + b.w + pad * 2 &&
		      Math.abs(a.y - b.y) * 2 < a.h + b.h + pad * 2;
		  };
		  for (const t of candidates) {
		    const box = { x: pa.x + dx * t, y: pa.y + dy * t, w: boxW, h: boxH };
		    const onNode = nodes.some(function (node) {
		      return overlaps(box, { x: node.x, y: node.y, w: node.w + 8, h: node.h + 8 });
		    });
		    const onLabel = occupied.some(function (other) { return overlaps(box, other); });
		    if (!onNode && !onLabel) return box;
		  }
		  // For unusually short edges, prefer the candidate farthest from all collisions.
		  return candidates.map(function (t) {
		    const box = { x: pa.x + dx * t, y: pa.y + dy * t, w: boxW, h: boxH };
		    const score = occupied.concat(nodes.map(function (n) {
		      return { x: n.x, y: n.y, w: n.w + 8, h: n.h + 8 };
		    })).reduce(function (best, other) {
		      const gapX = Math.max(0, Math.abs(box.x - other.x) - (box.w + other.w) / 2);
		      const gapY = Math.max(0, Math.abs(box.y - other.y) - (box.h + other.h) / 2);
		      return Math.min(best, Math.hypot(gapX, gapY));
		    }, Infinity);
		    return { box: box, score: score };
		  }).sort(function (a, b) { return b.score - a.score; })[0].box;
		}

		/** 选中组对 → 后端 edges 里的那一条（显示条数以它为准）。 */
		function topologyEdgeFor(edges, selection) {
		  if (selection === null || selection === undefined) return null;
		  if (!Array.isArray(edges)) return null;
		  for (const edge of edges) {
		    if (topologyPairMatch(edge.groupA, edge.groupB, selection.a, selection.b)) return edge;
		  }
		  return null;
		}

		/** 选中组对的断言式过滤：只按端口归属匹配组对，不重算组间聚合计数。 */
		function topologyFilterArcs(device, selection) {
		  const arcs = device && Array.isArray(device.arcs) ? device.arcs : [];
		  if (selection === null || selection === undefined) return arcs.slice();
		  const byNo = new Map();
		  const ports = device && Array.isArray(device.ports) ? device.ports : [];
		  for (const p of ports) byNo.set(String(p.no), p);
		  const out = [];
		  for (const arc of arcs) {
		    const sp = byNo.get(String(arc.src));
		    const dp = byNo.get(String(arc.dst));
		    if (sp === undefined || dp === undefined) continue;
		    if (topologyPairMatch(sp.groupId, dp.groupId, selection.a, selection.b)) out.push(arc);
		  }
		  return out;
		}

		/** 全量口径：只使用同一份快照里的 coverage / edges / devices。 */
		function topologySummary(view) {
		  const cov = view && view.coverage ? view.coverage : null;
		  const covKnown = cov !== null &&
		    cov.eligible !== null && cov.fresh !== null && cov.stale !== null &&
		    cov.unavailable !== null && cov.pending !== null;
		  const devices = view && Array.isArray(view.devices) ? view.devices : [];
		  let devFresh = 0;
		  let devStale = 0;
		  let devUnavailable = 0;
		  let devPending = 0;
		  let dataDevices = 0;
		  let nonDataDevices = 0;
		  let intraSum = 0;
		  let intraKnown = true;
		  for (const d of devices) {
		    if (d.status === "FRESH") { devFresh += 1; dataDevices += 1; }
		    else if (d.status === "STALE") { devStale += 1; dataDevices += 1; }
		    else if (d.status === "UNAVAILABLE") { devUnavailable += 1; nonDataDevices += 1; }
		    else if (d.status === "PENDING") { devPending += 1; nonDataDevices += 1; }
		    else if (d.status !== "NOT_APPLICABLE") { nonDataDevices += 1; }
		    if (d.status === "FRESH" || d.status === "STALE") {
		      if (d.intraGroupCount === null) intraKnown = false;
		      else intraSum += d.intraGroupCount;
		    }
		  }
		  const eligible = covKnown ? cov.eligible : (devFresh + devStale + devUnavailable + devPending);
		  const fresh = covKnown ? cov.fresh : devFresh;
		  const stale = covKnown ? cov.stale : devStale;
		  const unavailable = covKnown ? cov.unavailable : devUnavailable;
		  const pending = covKnown ? cov.pending : devPending;
		  const covered = fresh + stale;
		  const missing = unavailable + pending;
		  const hasAvailable = covered > 0;

		  let total = 0;
		  let countKnown = true;
		  let staleContribution = 0;
		  const edges = view && Array.isArray(view.edges) ? view.edges : [];
		  for (const e of edges) {
		    if (e.count === null) countKnown = false;
		    else total += e.count;
		    if (e.staleCount !== null) staleContribution += e.staleCount;
		  }

		  const completeFresh = view !== null && view !== undefined && view.state === "READY" &&
		    covKnown && cov.eligible === cov.fresh &&
		    cov.stale === 0 && cov.unavailable === 0 && cov.pending === 0;

		  const state = view && view.state ? view.state : "UNKNOWN";
		  let kind = "unknown";
		  let headline = "组网状态未知";
		  if (state === "NOT_IMPORTED") {
		    kind = "notImported";
		    headline = "尚未导入组网拓扑";
		  } else if (state === "LOADING" || (!hasAvailable && pending > 0 && covered === 0)) {
		    kind = "loading";
		    headline = "首次读取中，暂未有可用读数";
		  } else if (!hasAvailable) {
		    kind = "unavailable";
		    headline = "暂无可用读数";
		  } else if (completeFresh) {
		    kind = "ready";
		    headline = "本组网范围内当前组间交叉共 " + (countKnown ? String(total) : "未知") + " 条";
		  } else {
		    kind = "partial";
		    if (countKnown && total === 0 && missing > 0) {
		      headline = "已获取部分未见组间交叉，其余未知";
		    } else {
		      headline = "本组网范围内组间交叉共 " + (countKnown ? String(total) : "未知") + " 条";
		    }
		  }

		  const notes = [];
		  if (hasAvailable) {
		    if (stale > 0 || staleContribution > 0) {
		      let note = "含旧值";
		      if (staleContribution > 0) note += "（旧读数贡献 " + String(staleContribution) + " 条）";
		      else if (stale > 0) note += "（" + String(stale) + " 台设备保留上次读数）";
		      notes.push(note);
		    }
		    if (missing > 0) notes.push("仅已获取设备，覆盖 " + String(covered) + "/" + String(eligible));
		    else if (!covKnown) notes.push("覆盖率未知");
		  }

		  let coverageText = "覆盖率未知";
		  let coverageDetail = "";
		  if (covKnown) {
		    coverageText = "覆盖 " + String(covered) + "/" + String(eligible) + " 台";
		    const parts = [];
		    if (fresh > 0) parts.push("最新 " + String(fresh));
		    if (stale > 0) parts.push("旧值 " + String(stale));
		    if (pending > 0) parts.push("待读取 " + String(pending));
		    if (unavailable > 0) parts.push("不可用 " + String(unavailable));
		    coverageDetail = parts.join(" · ");
		  }

		  let minMs = null;
		  let maxMs = null;
		  let minRaw = "";
		  let maxRaw = "";
		  for (const d of devices) {
		    if (d.takenAt === "") continue;
		    const ms = new Date(d.takenAt).getTime();
		    if (!Number.isFinite(ms)) continue;
		    if (minMs === null || ms < minMs) { minMs = ms; minRaw = d.takenAt; }
		    if (maxMs === null || ms > maxMs) { maxMs = ms; maxRaw = d.takenAt; }
		  }
		  let timeRangeText = "暂无读数时间";
		  let timeRangeRaw = "";
		  if (minMs !== null && maxMs !== null) {
		    if (minMs === maxMs) {
		      timeRangeText = topoLocalTime(minRaw);
		      timeRangeRaw = minRaw;
		    } else {
		      timeRangeText = topoLocalTime(minRaw) + " – " + topoLocalTime(maxRaw);
		      timeRangeRaw = minRaw + " ~ " + maxRaw;
		    }
		  }

		  const intraCount = !intraKnown || nonDataDevices > 0
		    ? null
		    : (dataDevices > 0 || eligible === 0 ? intraSum : null);

		  const stateLabel = kind === "ready" ? "已就绪"
		    : kind === "partial" ? "部分可用"
		      : kind === "unavailable" ? "不可用"
		        : kind === "loading" ? "读取中"
		          : kind === "notImported" ? "未导入"
		            : "状态未知";
		  const stateTone = kind === "ready" ? "ok"
		    : kind === "partial" ? "warn"
		      : kind === "unavailable" ? "danger"
		        : kind === "loading" ? "info"
		          : "neutral";

		  return {
		    kind: kind,
		    stateLabel: stateLabel,
		    stateTone: stateTone,
		    headline: headline,
		    notes: notes,
		    total: countKnown ? total : null,
		    staleContribution: staleContribution,
		    coverageKnown: covKnown,
		    coverageText: coverageText,
		    coverageDetail: coverageDetail,
		    completeFresh: completeFresh,
		    intraCount: intraCount,
		    timeRangeText: timeRangeText,
		    timeRangeRaw: timeRangeRaw,
		  };
		}

		/**
		 * 数据刷新后如何保持/重置筛选（纯函数，便于测试）。
		 *   · revision 变了 ⇒ 重置筛选并提示已切换组网；
		 *   · 同版本且所选组对消失：数据完整才清除并提示“该组对已无交叉”，
		 *     覆盖不足时保留筛选并提示覆盖不足（不得宣告消失）。
		 */
		function topologySelectionUpdate(prevRevision, prevSelection, nextView) {
		  const nextRev = nextView ? nextView.revision : "";
		  const revisionChanged = prevRevision !== null && prevRevision !== undefined &&
		    topoText(prevRevision) !== topoText(nextRev);
		  if (revisionChanged) {
		    return {
		      selection: null,
		      notice: { tone: "warn", text: "组网已切换版本，筛选已重置" },
		      changedRevision: true,
		    };
		  }
		  if (prevSelection === null || prevSelection === undefined) {
		    return { selection: null, notice: null, changedRevision: false };
		  }
		  const edge = topologyEdgeFor(nextView ? nextView.edges : [], prevSelection);
		  if (edge !== null) {
		    return { selection: prevSelection, notice: null, changedRevision: false };
		  }
		  if (topologySummary(nextView).completeFresh) {
		    return {
		      selection: null,
		      notice: { tone: "warn", text: "该组对已无交叉，已清除筛选" },
		      changedRevision: false,
		    };
		  }
		  return {
		    selection: prevSelection,
		    notice: { tone: "warn", text: "覆盖不足，暂不能确认该组对已无交叉" },
		    changedRevision: false,
		  };
		}

		/** 端口完整口名：线路口 n 与 PORT-1-1-n 一一对应。 */
		function topologyPortName(port) {
		  return "PORT-1-1-" + topoText(port ? port.no : "");
		}

		/** 端口悬停/聚焦的可读信息（含 OXC IP、完整口名、对端交换机与 Group）。 */
		function topologyPortText(device, port) {
		  if (!device || !port) return "";
		  const kind = port.switchKind === "" ? "类型未知" : topologyRoleLabel(port.switchKind);
		  const sw = port.switchId === "" ? "交换机未知" : port.switchId;
		  const swPort = port.switchPort === "" ? "端口未知" : port.switchPort;
		  return "OCS " + device.oxcIp + " · 端口 " + topoText(port.no) + "（" + topologyPortName(port) +
		    "） · 组 " + port.groupId + " · " + kind + " " + sw + " 端口 " + swPort;
		}

		/** 模式/状态缺失时显示“未知”，不推断双向。 */
		function topologyArcModeText(value) {
		  const t = topoText(value);
		  return t === "" ? "未知" : t;
		}

		function topologyArcStateText(value) {
		  const t = topoText(value);
		  return t === "" ? "未知" : t;
		}

		/** 弧线悬停/聚焦的可读信息（源/宿、模式、两方向状态、读数时刻）。 */
		function topologyArcText(device, srcPort, dstPort, arc) {
		  if (!device || !srcPort || !dstPort || !arc) return "";
		  const time = device.takenAt === "" ? "暂无读数时间" : topoLocalTime(device.takenAt);
		  return "端口 " + topoText(srcPort.no) + " → 端口 " + topoText(dstPort.no) +
		    " · 模式 " + topologyArcModeText(arc.crossMode) +
		    " · 源→宿 " + topologyArcStateText(arc.srcDstState) +
		    " · 宿→源 " + topologyArcStateText(arc.dstSrcState) +
		    " · 读数 " + time;
		}

		/** 设备状态对应的人话/色调/原因（未知状态不猜好坏）。 */
		function topologyDeviceInfo(device) {
		  const st = device && device.status ? device.status : "";
		  const known = Object.prototype.hasOwnProperty.call(TOPOLOGY_DEVICE_STATUS, st)
		    ? TOPOLOGY_DEVICE_STATUS[st]
		    : { label: st === "" ? "状态未知" : st, tone: "neutral" };
		  const code = device && device.errorCode ? device.errorCode : "";
		  let reason = "";
		  if (code !== "") {
		    reason = Object.prototype.hasOwnProperty.call(TOPOLOGY_ERROR_LABEL, code)
		      ? TOPOLOGY_ERROR_LABEL[code]
		      : "读取失败";
		  }
		  return { label: known.label, tone: known.tone, reason: reason, code: code };
		}

		/** 设备卡头部的交叉概要文案（未读出时是“未知”，不是 0）。 */
		function topologyDeviceSummaryText(device, selected, filteredCount) {
		  const st = device ? device.status : "";
		  if (st === "NOT_APPLICABLE") return "不涉及本视图";
		  if (st === "PENDING") return selected ? "本组对未知（等待首次读取）" : "交叉数未知（等待首次读取）";
		  if (st === "UNAVAILABLE") return selected ? "本组对未知（不可用）" : "交叉数未知（不可用）";
		  if (st === "FRESH" || st === "STALE") {
		    const staleNote = st === "STALE" ? "（含上次读数）" : "";
		    if (selected) return "本组对 " + String(filteredCount) + " 条" + staleNote;
		    const arcs = device && Array.isArray(device.arcs) ? device.arcs : [];
		    return "范围内交叉 " + String(arcs.length) + " 条" + staleNote;
		  }
		  return selected ? "本组对未知" : "交叉数未知";
		}

		/**
		 * 端口保持数值升序；弧线按端点/跨度确定性排序，重叠区间分层，
		 * 弧高同时区分跨度和层级，不依赖后端输入顺序。
		 */
		function topologyArcLayout(ports, arcs, zoom) {
		  const z = Number.isFinite(zoom) && zoom > 0 ? zoom : 1;
		  const list = Array.isArray(ports) ? ports : [];
		  const inputArcs = Array.isArray(arcs) ? arcs : [];
		  const spacing = 26 * z;
		  const margin = 30;
		  const portByNo = new Map();
		  const portPos = new Map();
		  list.forEach(function (p, i) {
		    const key = String(p.no);
		    if (portByNo.has(key)) return;
		    portByNo.set(key, p);
		    portPos.set(key, { x: margin + i * spacing, index: i, port: p });
		  });
		  const portCount = list.length;
		  const width = Math.max(180, margin * 2 + Math.max(0, portCount - 1) * spacing);

		  const candidates = [];
		  inputArcs.forEach(function (arc, index) {
		    if (!arc) return;
		    const sp = portByNo.get(String(arc.src));
		    const dp = portByNo.get(String(arc.dst));
		    if (sp === undefined || dp === undefined) return;
		    const posS = portPos.get(String(arc.src));
		    const posD = portPos.get(String(arc.dst));
		    const lo = Math.min(posS.index, posD.index);
		    const hi = Math.max(posS.index, posD.index);
		    candidates.push({ arc: arc, index: index, sp: sp, dp: dp, posS: posS, posD: posD, lo: lo, hi: hi, span: hi - lo });
		  });
		  // 从内到外放；同跨度按端点位置，方向只用于打破平局。
		  candidates.sort(function (a, b) {
		    return a.span - b.span || a.lo - b.lo || a.posS.index - b.posS.index;
		  });
		  const placed = [];
		  candidates.forEach(function (candidate) {
		    const { arc, index, sp, dp, posS, posD, lo, hi, span } = candidate;
		    // 外弧必须高于所有内弧；部分重叠只占用对应层，不让一串交叠区间无限爬高。
		    let lane = Math.floor(Math.log2(Math.max(1, span)));
		    const busy = new Set();
		    for (const prev of placed) {
		      if (hi < prev.lo || lo > prev.hi) continue;
		      busy.add(prev.lane);
		      if (lo <= prev.lo && hi >= prev.hi) lane = Math.max(lane, prev.lane + 1);
		    }
		    while (busy.has(lane)) lane += 1;
		    const samePort = posS.index === posD.index;
		    placed.push({
		      arc: arc,
		      index: index,
		      srcPort: sp,
		      dstPort: dp,
		      x1: posS.x,
		      x2: posD.x,
		      lane: lane,
		      lo: lo, hi: hi,
		      height: 30 + lane * 22 + 6 * span / (span + 3),
		      samePort: samePort,
		    });
		  });
		  let maxHeight = 24;
		  for (const p of placed) if (p.height > maxHeight) maxHeight = p.height;
		  // 极密集时统一压缩层距，不把超过上限的所有弧钉在同一个高度。
		  if (maxHeight > 252) {
		    const scale = (252 - 30) / (maxHeight - 30);
		    for (const p of placed) p.height = Math.min(252, 30 + (p.height - 30) * scale);
		    maxHeight = 252;
		  }
		  placed.sort(function (a, b) { return a.index - b.index; });
		  const baselineY = 28 + maxHeight;
		  const y0 = baselineY - 7;
		  const svgHeight = baselineY + 46;
		  const outArcs = placed.map(function (p) {
		    let path;
		    if (p.samePort) {
		      const x = p.x1;
		      path = "M " + (x - 2) + " " + y0 +
		        " C " + (x - 26) + " " + (y0 - p.height - 16) + " " +
		        (x + 26) + " " + (y0 - p.height - 16) + " " + (x + 2) + " " + y0;
		    } else {
		      const peakY = y0 - p.height;
		      const controlY = 2 * peakY - y0;
		      const midX = (p.x1 + p.x2) / 2;
		      path = "M " + p.x1 + " " + y0 + " Q " + midX + " " + controlY + " " + p.x2 + " " + y0;
		    }
		    return {
		      arc: p.arc,
		      index: p.index,
		      srcPort: p.srcPort,
		      dstPort: p.dstPort,
		      x1: p.x1,
		      x2: p.x2,
		      lane: p.lane,
		      height: p.height,
		      path: path,
		      y0: y0,
		    };
		  });
		  return {
		    width: width,
		    height: svgHeight,
		    baselineY: baselineY,
		    portPos: portPos,
		    arcs: outArcs,
		  };
		}

		/** 解析 `callJson` 返回的视图响应（兼容宿主信封与直接后端 JSON）。 */
		function topologyViewEnvelope(result) {
		  if (result !== null && result !== undefined && result.ok === true) {
		    const body = result.body;
		    let raw = null;
		    if (body !== null && typeof body === "object") {
		      if (body.response !== null && typeof body.response === "object" && !Array.isArray(body.response)) {
		        raw = body.response;
		      } else if (typeof body.state === "string") {
		        raw = body;
		      }
		    }
		    const view = topologyNormalizeView(raw);
		    if (view !== null) return { kind: "ok", view: view };
		    return { kind: "error", status: typeof result.status === "number" ? result.status : 0, code: "UPSTREAM_ERROR", message: "组网视图响应形状不符合契约" };
		  }
		  const body = result !== null && result !== undefined && result.body !== null && typeof result.body === "object" ? result.body : null;
		  let err = null;
		  if (body !== null) {
		    if (body.error !== null && typeof body.error === "object" && !Array.isArray(body.error)) err = body.error;
		    else if (body.response !== null && typeof body.response === "object" && !Array.isArray(body.response)) err = body.response;
		    else if (typeof body.error === "string") err = body;
		  }
		  const code = err === null ? "" : (topoText(err.code) || topoText(err.error));
		  const message = err === null ? "" : topoText(err.message);
		  return {
		    kind: "error",
		    status: result !== null && result !== undefined && typeof result.status === "number" ? result.status : 0,
		    code: code === "" ? "UPSTREAM_ERROR" : code,
		    message: message === "" ? "取不到组网视图" : message,
		  };
		}

		/** 解析手动刷新 POST 响应（`{revision, refreshId, accepted, coalesced}`）。 */
		function topologyRefreshEnvelope(result) {
		  if (result !== null && result !== undefined && result.ok === true) {
		    const body = result.body;
		    const up = body !== null && typeof body === "object" &&
		      body.response !== null && typeof body.response === "object" && !Array.isArray(body.response)
		      ? body.response
		      : (body !== null && typeof body === "object" && body.accepted !== undefined ? body : null);
		    if (up !== null) {
		      return {
		        kind: "ok",
		        revision: topoText(up.revision),
		        refreshId: topoText(up.refreshId),
		        accepted: up.accepted === true,
		        coalesced: up.coalesced === true,
		      };
		    }
		  }
		  const body = result !== null && result !== undefined && result.body !== null && typeof result.body === "object" ? result.body : null;
		  let err = null;
		  if (body !== null) {
		    if (body.error !== null && typeof body.error === "object" && !Array.isArray(body.error)) err = body.error;
		    else if (body.response !== null && typeof body.response === "object" && !Array.isArray(body.response)) err = body.response;
		    else if (typeof body.error === "string") err = body;
		  }
		  const code = err === null ? "" : (topoText(err.code) || topoText(err.error));
		  const message = err === null ? "" : topoText(err.message);
		  return {
		    kind: "error",
		    status: result !== null && result !== undefined && typeof result.status === "number" ? result.status : 0,
		    code: code === "" ? "UPSTREAM_ERROR" : code,
		    message: message === "" ? "手动刷新未成功" : message,
		  };
		}
		/** @oecm-topology-view:end */

		/** 左侧组对图：组节点 + 非零组对计数线（可点击/键盘选择；空白处清除筛选）。 */
		function TopologyGroupGraph(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const view = props.view;
		  const selection = props.selection !== null && props.selection !== undefined ? props.selection : null;
		  const layout = topologyGroupLayout(view);
		  const pos = new Map();
		  layout.forEach(function (p) { pos.set(p.id, p); });
		  if (layout.length === 0) {
		    return jsx("div", {
		      "data-oecm-spike": "topology-groups-empty",
		      className: "oecm-muted",
		      children: "当前拓扑没有分组。",
		    });
		  }
		  const edges = Array.isArray(view.edges) ? view.edges : [];
		  const drawn = edges.filter(function (e) {
		    return e.count !== null && e.count > 0 && pos.has(e.groupA) && pos.has(e.groupB);
		  }).slice().sort(function (a, b) {
		    return String(a.groupA).localeCompare(String(b.groupA), "en") || String(a.groupB).localeCompare(String(b.groupB), "en");
		  });
		  const occupiedLabels = [];
		  const nodeBounds = layout.map(function (g) {
		    const label = "组 " + g.id;
		    return { x: g.x, y: g.y, w: Math.max(58, label.length * 8 + 28), h: 34 };
		  });
		  const edgeNodes = drawn.map(function (edge, i) {
		    const pa = pos.get(edge.groupA);
		    const pb = pos.get(edge.groupB);
		    const selected = selection !== null && topologyPairMatch(selection.a, selection.b, edge.groupA, edge.groupB);
		    const stale = edge.staleCount !== null && edge.staleCount > 0;
		    const same = edge.groupA === edge.groupB || (pa.x === pb.x && pa.y === pb.y);
		    const aria = "组 " + edge.groupA + (edge.groupA === edge.groupB ? " 组内" : "–组 " + edge.groupB) +
		      "，交叉 " + topoText(edge.count) + " 条" +
		      (stale ? "，含旧值 " + topoText(edge.staleCount) + " 条" : "");
		    const stroke = selected ? T.brand : T.ink3;
		    const sw = selected ? 3.5 : 1.8;
		    const dash = stale ? "6 4" : undefined;
		    let mx = Math.round((pa.x + pb.x) / 2);
		    let my = Math.round((pa.y + pb.y) / 2);
		    let shape;
		    if (same) {
		      shape = jsx("path", {
		        d: "M " + (pa.x + 18) + " " + (pa.y - 14) +
		          " Q " + (pa.x + 92) + " " + (pa.y - 86) + " " + (pa.x - 18) + " " + (pa.y - 14),
		        fill: "none",
		        stroke: stroke,
		        strokeWidth: sw,
		        strokeDasharray: dash,
		        strokeLinecap: "round",
		      });
		      mx = pa.x + 38;
		      my = pa.y - 58;
		    } else {
		      shape = jsx("line", {
		        x1: pa.x, y1: pa.y, x2: pb.x, y2: pb.y,
		        stroke: stroke, strokeWidth: sw, strokeDasharray: dash, strokeLinecap: "round",
		      });
		    }
		    const countText = topoText(edge.count) + (stale ? " · 含旧 " + topoText(edge.staleCount) : "");
		    const boxW = Math.max(26, countText.length * 7.2 + 16);
		    const boxH = 20;
		    if (!same) {
		      const label = topologyEdgeLabelPosition(pa, pb, boxW, boxH, occupiedLabels, nodeBounds);
		      mx = label.x;
		      my = label.y;
		    }
		    occupiedLabels.push({ x: mx, y: my, w: boxW, h: boxH });
		    return jsxs("g", {
		      key: "edge-" + String(i),
		      "data-oecm-spike": "topology-group-edge",
		      "data-group-a": edge.groupA,
		      "data-group-b": edge.groupB,
		      "data-selected": selected ? "true" : "false",
		      className: "topo-edge",
		      role: "button",
		      tabIndex: 0,
		      "aria-pressed": selected ? "true" : "false",
		      "aria-label": aria,
		      style: { cursor: "pointer" },
		      onClick: function (e) { e.stopPropagation(); props.onSelect(edge); },
		      onKeyDown: function (e) {
		        if (e.key === "Enter" || e.key === " ") {
		          e.preventDefault();
		          e.stopPropagation();
		          props.onSelect(edge);
		        }
		      },
		      children: [
		        jsx("title", { key: "t", children: aria }),
		        shape,
		        same ? null : jsx("line", {
		          key: "hit",
		          x1: pa.x, y1: pa.y, x2: pb.x, y2: pb.y,
		          stroke: "transparent", strokeWidth: 16, pointerEvents: "stroke",
		        }),
		        jsx("rect", {
		          key: "lb",
		          x: mx - boxW / 2, y: my - boxH / 2, width: boxW, height: boxH, rx: 10,
		          fill: T.surface,
		          stroke: selected ? T.brand : T.line,
		          strokeWidth: selected ? 2 : 1,
		        }),
		        jsx("rect", {
		          key: "focus", className: "topo-edge-focus", "aria-hidden": true, pointerEvents: "none",
		          x: mx - boxW / 2 - 4, y: my - boxH / 2 - 4, width: boxW + 8, height: boxH + 8, rx: 14,
		          fill: "none", stroke: "none",
		        }),
		        jsx("text", {
		          key: "lt",
		          x: mx, y: my + 0.5, textAnchor: "middle", dominantBaseline: "middle",
		          fontSize: 11, fontWeight: selected ? 700 : 560,
		          fill: selected ? T.ink : T.ink2,
		          children: countText,
		        }),
		      ],
		    });
		  });
		  const nodeNodes = layout.map(function (g) {
		    const label = "组 " + g.id;
		    const w = Math.max(58, label.length * 8 + 28);
		    const h = 34;
		    return jsxs("g", {
		      key: "node-" + g.id,
		      "data-oecm-spike": "topology-group-node",
		      "data-group-id": g.id,
		      children: [
		        jsx("rect", {
		          key: "r",
		          x: g.x - w / 2, y: g.y - h / 2, width: w, height: h, rx: 9,
		          fill: T.surface, stroke: g.color, strokeWidth: 2,
		        }),
		        jsx("circle", { key: "c", cx: g.x - w / 2 + 15, cy: g.y, r: 5, fill: g.color }),
		        jsx("text", {
		          key: "t",
		          x: g.x - w / 2 + 26, y: g.y + 4,
		          fontSize: 12, fontWeight: 620, fill: T.ink,
		          children: label,
		        }),
		      ],
		    });
		  });
		  return jsxs("svg", {
		    "data-oecm-spike": "topology-groups-svg",
		    className: "topo-groups-svg",
		    viewBox: "0 0 520 360",
		    role: "group",
		    "aria-label": "组间交叉计数图：点击组对线或数字，或聚焦后按回车选择筛选",
		    onClick: function () { if (selection !== null) props.onClear(); },
		    children: [
		      jsx("rect", { key: "bg", x: 0, y: 0, width: 520, height: 360, fill: "transparent" }),
		      jsx("g", { key: "edges", children: edgeNodes }),
		      jsx("g", { key: "nodes", children: nodeNodes }),
		    ],
		  });
		}

		/** 右侧单台 OXC 卡片：状态/时间、端口、交叉弧线与可访问明细。 */
		function TopologyDeviceCard(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const d = props.device;
		  const view = props.view;
		  const activeSelection = props.selection !== null && props.selection !== undefined ? props.selection : null;
		  const zoom = typeof props.zoom === "number" ? props.zoom : 1;
		  const [hoverPortNo, setHoverPortNo] = React.useState("");
		  const [hoverArcIdx, setHoverArcIdx] = React.useState(-1);
		  React.useEffect(function () {
		    setHoverArcIdx(-1);
		    setHoverPortNo("");
		  }, [activeSelection !== null ? activeSelection.a : "", activeSelection !== null ? activeSelection.b : ""]);

		  const info = topologyDeviceInfo(d);
		  const selected = activeSelection !== null;
		  const filtered = selected ? topologyFilterArcs(d, activeSelection) : d.arcs.slice();
		  const drawsArcs = d.status === "FRESH" || d.status === "STALE";
		  const visibleArcs = drawsArcs ? filtered : [];
		  // 先排完整读数再筛选，保留端口基线和命中弧线的高度、路径。
		  const layout = topologyArcLayout(d.ports, drawsArcs ? d.arcs : [], zoom);
		  if (selected) {
		    const visible = new Set(visibleArcs);
		    layout.arcs = layout.arcs.filter(function (item) { return visible.has(item.arc); });
		  }
		  const portByNo = new Map();
		  d.ports.forEach(function (p) { portByNo.set(String(p.no), p); });
		  const filteredResolved = [];
		  for (const arc of visibleArcs) {
		    const sp = portByNo.get(String(arc.src));
		    const dp = portByNo.get(String(arc.dst));
		    if (sp !== undefined && dp !== undefined) filteredResolved.push({ arc: arc, sp: sp, dp: dp });
		  }
		  const hitPorts = new Set();
		  if (selected && drawsArcs) {
		    for (const item of layout.arcs) {
		      hitPorts.add(String(item.arc.src));
		      hitPorts.add(String(item.arc.dst));
		    }
		  }
		  const activePort = hoverPortNo === "" ? null : portByNo.get(hoverPortNo) || null;
		  const activeArc = hoverArcIdx >= 0 && hoverArcIdx < layout.arcs.length ? layout.arcs[hoverArcIdx] : null;
		  const infoText = activePort !== null
		    ? topologyPortText(d, activePort)
		    : activeArc !== null
		      ? topologyArcText(d, activeArc.srcPort, activeArc.dstPort, activeArc.arc)
		      : "";
		  const countText = topologyDeviceSummaryText(d, selected, filtered.length);

		  let whenText = "";
		  if (d.status === "FRESH") {
		    whenText = d.takenAt === "" ? "读数时间未知" : "读数 " + topoLocalTime(d.takenAt);
		  } else if (d.status === "STALE") {
		    whenText = d.takenAt === "" ? "含上次读数" : "读数 " + topoLocalTime(d.takenAt) + "（含上次读数）";
		  } else if (d.status === "UNAVAILABLE") {
		    whenText = d.takenAt === "" ? "暂无成功读数" : "最后成功 " + topoLocalTime(d.takenAt);
		  } else if (d.status === "PENDING") {
		    whenText = "等待首次读取";
		  }
		  const reasonText = d.errorCode === "" ? "" : (info.reason === "" ? "读取失败" : info.reason);
		  let intraText = "";
		  if (d.status === "FRESH" || d.status === "STALE") {
		    intraText = d.intraGroupCount === null ? "组内交叉未知" : "组内交叉 " + topoText(d.intraGroupCount) + " 条";
		  } else if (d.status === "UNAVAILABLE" || d.status === "PENDING") {
		    intraText = "组内交叉未知";
		  }

		  const header = jsxs("div", {
		    className: "topo-device-head",
		    "data-oecm-spike": "topology-device-head",
		    children: [
		      jsx("span", {
		        key: "ip",
		        className: "topo-device-ip",
		        "data-oecm-spike": "topology-device-ip",
		        children: d.oxcIp === "" ? "OCS 地址未知" : d.oxcIp,
		      }),
		      jsx(Pill, {
		        key: "st",
		        slot: "topology-device-status",
		        tone: info.tone,
		        title: d.status,
		        children: info.label,
		      }),
		      d.refreshing
		        ? jsx(Pill, { key: "rf", slot: "topology-device-refreshing", tone: "info", children: "刷新中" })
		        : null,
		      jsx("span", {
		        key: "cnt",
		        "data-oecm-spike": "topology-device-count",
		        style: { marginLeft: "auto", fontSize: "12.5px", fontWeight: 600, color: T.ink2 },
		        children: countText,
		      }),
		    ],
		  });

		  const meta = jsxs("div", {
		    className: "topo-device-meta",
		    "data-oecm-spike": "topology-device-meta",
		    children: [
		      whenText === "" ? null : jsx("span", {
		        key: "t",
		        title: d.takenAt === "" ? "" : d.takenAt,
		        children: whenText,
		      }),
		      reasonText === "" ? null : jsx("span", {
		        key: "r",
		        "data-oecm-spike": "topology-device-reason",
		        title: d.errorCode,
		        style: { color: T.dangerInk },
		        children: reasonText,
		      }),
		      intraText === "" ? null : jsx("span", { key: "i", children: intraText }),
		    ],
		  });

		  const nodes = [];
		  if (d.status !== "NOT_APPLICABLE" && d.ports.length > 0) {
		    const markerId = "topo-arrow-" + d.oxcIp.replace(/[^A-Za-z0-9_-]/g, "_");
		    const hasOneWay = layout.arcs.some(function (a) { return a.arc.crossMode === "ONE_WAY"; });
		    const arcNodes = layout.arcs.map(function (item, idx) {
		      const arc = item.arc;
		      const active = hoverArcIdx === idx;
		      const stale = d.status === "STALE";
		      const oneWay = arc.crossMode === "ONE_WAY";
		      const stroke = active || selected ? T.brand : T.ink2;
		      const sw = active ? 3 : (selected ? 2.2 : 1.6);
		      const aria = topologyArcText(d, item.srcPort, item.dstPort, arc);
		      return jsxs("g", {
		        key: "arc-" + String(idx),
		        "data-oecm-spike": "topology-arc",
		        "data-cross-mode": topologyArcModeText(arc.crossMode),
		        "data-src": topoText(arc.src),
		        "data-dst": topoText(arc.dst),
		        "data-active": active ? "true" : "false",
		        className: "topo-arc",
		        role: "img",
		        tabIndex: 0,
		        "aria-label": aria,
		        style: { cursor: "pointer" },
		        onMouseEnter: function () { setHoverArcIdx(idx); },
		        onMouseLeave: function () { setHoverArcIdx(function (cur) { return cur === idx ? -1 : cur; }); },
		        onFocus: function () { setHoverArcIdx(idx); },
		        onBlur: function () { setHoverArcIdx(function (cur) { return cur === idx ? -1 : cur; }); },
		        children: [
		          jsx("title", { key: "t", children: aria }),
		          jsx("path", {
		            key: "hit", d: item.path, fill: "none", stroke: "transparent",
		            strokeWidth: 14, pointerEvents: "stroke",
		          }),
		          jsx("path", {
		            key: "v",
		            d: item.path,
		            fill: "none",
		            stroke: stroke,
		            strokeWidth: sw,
		            strokeDasharray: stale ? "5 4" : undefined,
		            markerEnd: oneWay ? "url(#" + markerId + ")" : undefined,
		            pointerEvents: "none",
		          }),
		        ],
		      });
		    });
		    const portNodes = d.ports.map(function (port) {
		      const pos = layout.portPos.get(String(port.no));
		      if (pos === undefined) return null;
		      const x = pos.x;
		      const y = layout.baselineY;
		      const color = topologyGroupColor(view, port.groupId);
		      const key = String(port.no);
		      const active = hoverPortNo === key;
		      const hit = selected && drawsArcs ? hitPorts.has(key) : false;
		      const dim = selected && drawsArcs && !hit;
		      const aria = topologyPortText(d, port);
		      return jsxs("g", {
		        key: "port-" + key,
		        "data-oecm-spike": "topology-port",
		        "data-port-no": key,
		        "data-group-id": port.groupId,
		        "data-active": active ? "true" : "false",
		        className: "topo-port",
		        role: "img",
		        tabIndex: 0,
		        "aria-label": aria,
		        style: { cursor: "pointer", opacity: dim ? 0.4 : 1 },
		        onMouseEnter: function () { setHoverPortNo(key); },
		        onMouseLeave: function () { setHoverPortNo(function (cur) { return cur === key ? "" : cur; }); },
		        onFocus: function () { setHoverPortNo(key); },
		        onBlur: function () { setHoverPortNo(function (cur) { return cur === key ? "" : cur; }); },
		        children: [
		          jsx("title", { key: "t", children: aria }),
		          jsx("circle", { key: "hit", cx: x, cy: y, r: 11, fill: "transparent" }),
		          jsx("line", {
		            key: "stem", x1: x, y1: y - 9, x2: x, y2: y + 9,
		            stroke: color, strokeWidth: active || hit ? 3 : 1.6, strokeLinecap: "round",
		          }),
		          jsx("circle", { key: "dot", cx: x, cy: y, r: active || hit ? 5 : 4, fill: color }),
		          hit ? jsx("circle", { key: "ring", cx: x, cy: y, r: 9, fill: "none", stroke: color, strokeWidth: 1.2 }) : null,
		          jsx("text", {
		            key: "no", x: x, y: y + 22, textAnchor: "middle", fontSize: 10, fill: T.ink2,
		            style: { fontFamily: T.mono, fontVariantNumeric: "tabular-nums" },
		            children: topoText(port.no),
		          }),
		          jsx("text", {
		            key: "g", x: x, y: y + 34, textAnchor: "middle", fontSize: 8.5, fill: T.ink3,
		            children: "组 " + port.groupId,
		          }),
		        ],
		      });
		    });
		    nodes.push(jsx("div", {
		      key: "legend",
		      className: "topo-legend",
		      "data-oecm-spike": "topology-legend",
		      children: view.groups.map(function (g) {
		        return jsxs("span", {
		          key: "legend-" + g.id,
		          className: "topo-legend-item",
		          children: [
		            jsx("span", {
		              key: "sw",
		              className: "topo-legend-swatch",
		              "aria-hidden": "true",
		              style: { background: topologyGroupColor(view, g.id) },
		            }),
		            jsx("span", { key: "t", children: "组 " + g.id }),
		          ],
		        });
		      }),
		    }));
		    nodes.push(jsx("div", {
		      key: "info",
		      className: "topo-info",
		      "data-oecm-spike": "topology-active-info",
		      "aria-live": "polite",
		      children: infoText === "" ? "悬停或聚焦端口与弧线查看端口及交叉详情" : infoText,
		    }));
		    nodes.push(jsx("div", {
		      key: "lane",
		      className: "topo-lane-scroll",
		      "data-oecm-spike": "topology-lane-scroll",
		      role: "region",
		      tabIndex: 0,
		      "aria-label": "OCS " + d.oxcIp + " 端口与交叉弧线，可横向滚动",
		      children: jsxs("svg", {
		        className: "topo-lane-svg",
		        "data-oecm-spike": "topology-device-svg",
		        width: layout.width,
		        height: layout.height,
		        viewBox: "0 0 " + topoText(layout.width) + " " + topoText(layout.height),
		        role: "group",
		        "aria-label": "OCS " + d.oxcIp + " 端口与交叉弧线图",
		        children: [
		          jsx("defs", {
		            key: "defs",
		            children: hasOneWay
		              ? jsx("marker", {
		                id: markerId,
		                viewBox: "0 0 8 8",
		                refX: 7,
		                refY: 4,
		                markerWidth: 6,
		                markerHeight: 6,
		                orient: "auto-start-reverse",
		                children: jsx("path", { d: "M0,0 L8,4 L0,8 z", fill: T.ink2 }),
		              })
		              : null,
		          }),
		          jsx("g", { key: "arcs", children: arcNodes }),
		          jsx("g", { key: "ports", children: portNodes }),
		        ],
		      }),
		    }));
		  }

		  let detailsNode = null;
		  if (d.status === "NOT_APPLICABLE") {
		    detailsNode = jsx("div", {
		      "data-oecm-spike": "topology-device-na",
		      className: "oecm-muted",
		      children: "该 OCS 没有有效映射，不涉及本视图。",
		    });
		  } else if (d.status === "PENDING") {
		    detailsNode = jsx("div", {
		      "data-oecm-spike": "topology-details-unavailable",
		      className: "oecm-muted",
		      children: "等待首次读取，暂无弧线明细。",
		    });
		  } else if (d.status === "UNAVAILABLE") {
		    detailsNode = jsx("div", {
		      "data-oecm-spike": "topology-details-unavailable",
		      className: "oecm-muted",
		      children: "暂无可用读数，无弧线明细。",
		    });
		  } else if (d.status === "FRESH" || d.status === "STALE") {
		    const summaryText = "交叉明细（" + String(filteredResolved.length) + " 条" +
		      (selected ? "，当前筛选" : "") + (d.status === "STALE" ? "，含上次读数" : "") + "）";
		    const table = filteredResolved.length === 0
		      ? jsx("div", {
		        "data-oecm-spike": "topology-details-empty",
		        style: { padding: "8px 14px 12px", fontSize: "12px", color: T.ink3 },
		        children: selected ? "本组对 0 条" + (d.status === "STALE" ? "（含上次读数）" : "") : "当前读数没有范围内交叉",
		      })
		      : jsxs("table", {
		        className: "topo-table",
		        "data-oecm-spike": "topology-arc-table",
		        children: [
		          jsx("thead", {
		            key: "h",
		            children: jsx("tr", {
		              children: ["源端口", "目的端口", "模式", "源→宿", "宿→源", "读数时刻"].map(function (label) {
		                return jsx("th", { key: label, children: label });
		              }),
		            }),
		          }),
		          jsx("tbody", {
		            key: "b",
		            children: filteredResolved.map(function (row, i) {
		              const time = d.takenAt === "" ? "暂无" : topoLocalTime(d.takenAt);
		              return jsxs("tr", {
		                key: "row-" + String(i),
		                "data-oecm-spike": "topology-arc-row",
		                children: [
		                  jsx("td", { key: "s", children: "端口 " + topoText(row.sp.no) + "（组 " + row.sp.groupId + "）" }),
		                  jsx("td", { key: "d", children: "端口 " + topoText(row.dp.no) + "（组 " + row.dp.groupId + "）" }),
		                  jsx("td", { key: "m", children: topologyArcModeText(row.arc.crossMode) }),
		                  jsx("td", { key: "a", children: topologyArcStateText(row.arc.srcDstState) }),
		                  jsx("td", { key: "b", children: topologyArcStateText(row.arc.dstSrcState) }),
		                  jsx("td", { key: "t", title: d.takenAt, children: time }),
		                ],
		              });
		            }),
		          }),
		        ],
		      });
		    detailsNode = jsxs("details", {
		      "data-oecm-spike": "topology-arc-details",
		      className: "oecm-details",
		      children: [
		        jsx("summary", { key: "s", className: "oecm-details-summary", children: summaryText }),
		        table,
		      ],
		    });
		  }

		  return jsxs("section", {
		    "data-oecm-spike": "topology-device",
		    "data-oxc-ip": d.oxcIp,
		    "data-status": d.status,
		    "data-refreshing": d.refreshing ? "true" : "false",
		    className: "oecm-card",
		    style: { display: "flex", flexDirection: "column", gap: T.s2, minWidth: 0 },
		    children: [
		      header,
		      meta,
		      d.qualityWarnings.length > 0
		        ? jsx("div", {
		          "data-oecm-spike": "topology-quality-warning",
		          className: "oecm-note-warn",
		          style: { marginBottom: 0 },
		          children: "数据质量提示：" + d.qualityWarnings.join("；"),
		        })
		        : null,
		      ...nodes,
		      detailsNode,
		    ],
		  });
		}

		/** 双列组网主视图下方的交换机负载表；连接关系只作为对端信息展示。 */
		function TopologySwitchLoadBoard(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const data = props.switchLoad;
		  const selection = props.selection || null;
		  const [mode, setMode] = React.useState("list");
		  const switches = Array.isArray(data && data.switches) ? data.switches : [];
		  const peers = topologyPeerIndex(mode === "list" ? data.links || [] : []);
		  const standard = topologyWindowMode(switches);
		  const switchById = new Map(switches.map(function (s) { return [s.switchId, s]; }));
		  const visibleSwitches = selection === null ? switches : switches.filter(function (s) {
		    return s.groupId === selection.a || s.groupId === selection.b;
		  });
		  const statusInfo = function (status) {
		    const map = {
		      FRESH: { text: "最新", tone: T.okInk }, STALE: { text: "旧值", tone: T.warnInk },
		      UNAVAILABLE: { text: "不可用", tone: T.dangerInk }, PENDING: { text: "等待首次采集", tone: T.ink2 },
		    };
		    return map[status] || { text: status || "状态未知", tone: T.ink2 };
		  };
		  const windowLabel = function (n) { return n === null ? "未知" : String(n) + " 秒"; };
		  const windowAlert = standard === null
		    ? "尚无可用于比较的统计窗口"
		    : "窗口标准 " + String(standard) + " 秒";
		  const loadLabel = function (v) { return v == null ? "未知" : String(v) + "%"; };
		  const renderPeer = function (remote) {
		    const sw = switchById.get(remote.nodeId);
		    const kind = topologyRoleLabel(remote.role || (sw && sw.kind) || "设备");
		    return jsxs("div", { key: topologyPortKey(remote.nodeId, remote.port), "data-oecm-spike": "topology-load-peer", children: [
		      jsx("div", { children: kind + " " + remote.nodeId }),
		      jsx("div", { className: "topo-load-peer-port", children: remote.port }),
		    ] });
		  };
		  const renderList = function (sw) {
		    const table = sw.ports.length === 0
		      ? jsx("div", { className: "oecm-muted", style: { padding: "8px 0" }, children: selection ? "该组对筛选下没有端口行。" : "拓扑中没有交换机端口。" })
		      : jsxs("div", { style: { overflowX: "auto" }, children: [
		        jsxs("table", { className: "topo-table", "data-oecm-spike": "topology-load-table", "aria-label": sw.switchId + " 端口负载", children: [
		          jsx("thead", { children: jsx("tr", { children: ["端口", "In 负载", "Out 负载", "对端端口"].map(function (label) { return jsx("th", { key: label, scope: "col", children: label }); }) }) }),
		          jsx("tbody", { children: sw.ports.map(function (p) {
		            const rowKey = topologyPortKey(sw.switchId, p.port);
		            const remotes = peers.get(rowKey);
		            return jsxs("tr", {
		              key: rowKey, className: "topo-load-row", "data-oecm-spike": "topology-load-row",
		              "data-switch-id": sw.switchId, "data-port": p.port, "data-connected": remotes ? "true" : "false",
		              children: [
		                jsx("th", { key: "port", scope: "row", children: p.port }),
		                jsx("td", { key: "in", children: loadLabel(p.inUti) }),
		                jsx("td", { key: "out", children: loadLabel(p.outUti) }),
		                jsx("td", { key: "peer", children: remotes ? remotes.map(renderPeer) : "未知" }),
		              ],
		            });
		          }) }),
		        ] }),
		      ] });
		    return table;
		  };
		  const histograms = mode === "statistics" ? topologyLoadHistograms(visibleSwitches) : null;
		  // 每张图只占一个 Tab 入口；键盘用户可顺序检查有数据的区间，或直接跳到两端。
		  const moveColumnFocus = function (event) {
		    const current = event.currentTarget;
		    let target;
		    switch (event.key) {
		      case "ArrowLeft": target = current.previousElementSibling; break;
		      case "ArrowRight": target = current.nextElementSibling; break;
		      case "Home": target = current.parentElement.firstElementChild; break;
		      case "End": target = current.parentElement.lastElementChild; break;
		      default: return;
		    }
		    event.preventDefault();
		    if (target) target.focus();
		  };
		  const renderChart = function (sw, direction) {
		    const { charts, slots, ceiling, yTicks, xTicks } = histograms;
		    const { columns, valid, unknown } = charts.get(sw)[direction.id];
		    const axisMax = slots * TOPOLOGY_LOAD_STEP;
		    return jsxs("div", { className: "topo-load-stat-chart", role: "group",
		      "data-oecm-spike": "topology-load-stat-chart", "data-direction": direction.id,
		      "data-max": String(ceiling), "data-load-max": String(axisMax),
		      "aria-label": sw.switchId + " " + direction.name + " 各负载区间的端口数",
		      children: [
		        jsx("div", { className: "topo-load-chart-meta", children: direction.name + " · 端口数（个） · 有效 " + valid + "/" + sw.ports.length + " · 未知 " + unknown }),
		        !valid ? jsx("div", { className: "topo-load-empty-chart", children: sw.ports.length ? "暂无有效负载读数" : "拓扑中没有交换机端口。" }) :
		        jsxs("div", { className: "topo-load-plot", children: [
		          jsx("div", { className: "topo-load-scale", children: yTicks.map(function (v) {
		            return jsx("span", { key: v, "data-oecm-spike": "topology-load-tick", children: String(v) });
		          }) }),
		          jsxs("div", { className: "topo-load-bars", children: [
		              jsx("ol", { className: "topo-load-columns", "data-dense": slots > 12 ? "true" : "false",
		                style: { "--tick-gap": 100 / (yTicks.length - 1) + "%" },
		                children: columns.map(function (c, index) {
		                  const description = direction.name + " · " + loadLabel(c.lower) + " ≤ 负载 < " + loadLabel(c.upper) + "：" + c.total + " 个端口";
		                  return jsx("li", { className: "topo-load-column", key: c.index, title: description, "aria-label": description,
		                    "data-oecm-spike": "topology-load-column", "data-lower": c.lower, "data-upper": c.upper, "data-count": c.total,
		                    style: { left: c.index / slots * 100 + "%", width: 100 / slots + "%" },
		                    tabIndex: index === 0 ? 0 : -1, onKeyDown: moveColumnFocus,
		                    children: jsx("span", { className: "topo-load-column-fill", "data-oecm-spike": "topology-load-stat-bar",
		                      style: { height: c.total / ceiling * 100 + "%" },
		                      children: jsx("span", { className: "topo-load-column-total", children: String(c.total) }) }),
		                  });
		                }),
		              }),
		              jsx("div", { className: "topo-load-x-axis", children: xTicks.map(function (i) {
		                return jsx("span", { key: i, "data-oecm-spike": "topology-load-column-label", style: { left: i / slots * 100 + "%" },
		                  children: loadLabel(i * TOPOLOGY_LOAD_STEP) });
		              }) }),
		            ],
		          }),
		        ] }),
		      ] });
		  };
		  const renderCard = function (sw, direction) {
		    const info = statusInfo(sw.status);
		    const mismatch = standard !== null && sw.windowSec !== null && sw.windowSec !== standard;
		    return jsxs("section", { key: sw.switchId, className: "oecm-card", "data-oecm-spike": "topology-load-switch", "data-switch-id": sw.switchId, style: { minWidth: 0, display: "flex", flexDirection: "column", gap: T.s2 }, children: [
		      jsxs("div", { className: "topo-device-head", children: [
		        jsx("strong", { children: sw.switchId || "交换机名称未知" }),
		        jsx("span", { style: { color: info.tone, fontSize: "12px", fontWeight: 600 }, children: info.text }),
		        jsx("span", { className: "oecm-muted", children: topologyRoleLabel(sw.kind) + (sw.groupId ? " · 组 " + sw.groupId : "") }),
		        jsx("span", { style: { marginLeft: "auto", fontSize: "12px", color: T.ink3 }, title: sw.takenAt, children: sw.takenAt ? ((sw.status === "UNAVAILABLE" ? "最后成功 " : "采集 ") + topoLocalTime(sw.takenAt)) : "暂无采集时间" }),
		      ] }),
		      jsxs("div", { className: "oecm-muted", children: [
		        jsx("span", { "data-oecm-spike": "topology-load-switch-window", "data-window-mismatch": mismatch ? "true" : "false", style: mismatch ? { color: T.dangerInk, fontWeight: 600 } : undefined,
		          children: "交换机窗口：" + windowLabel(sw.windowSec) + (mismatch ? "（偏离标准）" : "") }),
		        "；" + (sw.refreshing ? "采集中" : "轮询周期 " + windowLabel(data.pollIntervalSec)),
		      ] }),
		      direction ? renderChart(sw, direction) : renderList(sw),
		    ] });
		  };
		  const byRole = { SPINE: [], LEAF: [], OTHER: [] };
		  for (const sw of visibleSwitches) {
		    const kind = sw.kind === "SPINE" || sw.kind === "LEAF" ? sw.kind : "OTHER";
		    byRole[kind].push(sw);
		  }
		  const sections = [];
		  const directions = mode === "list" ? [null] : [
		    { id: "in", name: "In", color: "var(--o-group-1)" },
		    { id: "out", name: "Out", color: "var(--o-group-5)" },
		  ];
		  for (const kind of ["SPINE", "LEAF", "OTHER"]) {
		    const devices = byRole[kind];
		    if (!devices.length) continue;
		    devices.sort(topologyLoadDeviceCompare);
		    const roleName = kind === "SPINE" ? "Spine" : kind === "LEAF" ? "Leaf" : "其他设备";
		    for (const direction of directions) {
		      sections.push(jsxs("section", { key: kind + (direction ? direction.id : ""), className: "topo-load-group",
		        "data-oecm-spike": "topology-load-kind", "data-kind": kind, "data-direction": direction ? direction.id : undefined,
		        style: direction ? { "--load-color": direction.color, "--load-cols": Math.min(4, devices.length) } : undefined,
		        children: [
		          jsx("h3", { className: "topo-load-group-title", children: roleName + (direction ? " " + direction.name : "") + " · " + devices.length + " 台" }),
		          jsx("div", { className: "topo-load-grid", "data-oecm-spike": "topology-load-grid", "data-kind": kind,
		            children: devices.map(function (sw) { return renderCard(sw, direction); }) }),
		        ] }));
		    }
		  }
		  const alert = standard === null ? true : switches.some(function (s) { return s.windowSec !== null && s.windowSec !== standard; });
		  return jsxs("section", { className: "oecm-card", "data-oecm-spike": "topology-switch-load", "data-window-standard": standard === null ? "unknown" : String(standard), style: { display: "flex", flexDirection: "column", gap: T.s3, minWidth: 0 }, children: [
		    jsxs("div", { className: "topo-summary-head", children: [
		      jsx("h2", { className: "oecm-section-title", children: "负载视图" }),
		      jsx("div", { className: "topo-load-view-toggle", role: "group", "aria-label": "负载视图展示方式",
		        children: [["list", "列表展示"], ["statistics", "统计展示"]].map(function (entry) {
		          return jsx("button", { key: entry[0], type: "button", "data-oecm-spike": "topology-load-mode", "data-mode": entry[0],
		            "aria-pressed": mode === entry[0], onClick: function () { setMode(entry[0]); }, children: entry[1] });
		        }) }),
		      jsx("span", { className: "oecm-muted", children: "拓扑版本 " + data.revision + " · " + visibleSwitches.length + "/" + switches.length + " 台" }),
		      jsx("span", { style: { marginLeft: "auto", fontSize: "12px", color: alert ? T.dangerInk : T.ink2, fontWeight: alert ? 700 : 500 }, role: alert ? "alert" : undefined, "data-oecm-spike": "topology-load-window-standard", children: windowAlert + (alert && standard !== null ? "；存在窗口偏差" : "") }),
		    ] }),
		    mode === "statistics" ? jsx("div", { className: "oecm-muted", children: "横轴为负载，每 0.5 个百分点一档（含下限，不含上限）。纵轴为端口数，未知读数不计入。悬停查看区间和数量。" }) : null,
		    visibleSwitches.length === 0
		      ? jsx("div", { className: "oecm-muted", "data-oecm-spike": "topology-load-empty", children: switches.length === 0 ? "拓扑尚无 Leaf / Spine 交换机负载数据。" : "当前组对筛选下没有交换机。" })
		      : jsx("div", { className: "topo-load-groups", "data-view-mode": mode, children: sections }),
		  ] });
		}

		const TOPOLOGY_ZOOM_MIN = 0.7;
		const TOPOLOGY_ZOOM_MAX = 2;
		const TOPOLOGY_ZOOM_STEP = 0.15;

		/** 组网视图主体（纯展示；取数/轮询在 TopologyPage）。 */
		function TopologyBoard(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  const view = props.view;
		  const summary = props.summary;
		  const selection = props.selection !== null && props.selection !== undefined ? props.selection : null;
		  const zoom = typeof props.zoom === "number" ? props.zoom : 1;
		  const notice = props.notice !== null && props.notice !== undefined ? props.notice : null;
		  const manualNote = props.manualNote !== null && props.manualNote !== undefined ? props.manualNote : null;

		  if (view.state === "NOT_IMPORTED") {
		    return jsxs("section", {
		      "data-oecm-spike": "topology-not-imported",
		      className: "oecm-card",
		      style: { display: "flex", flexDirection: "column", gap: T.s2 },
		      children: [
		        jsxs("div", { key: "h", className: "oecm-section-head", style: { marginBottom: 0 }, children: [
		          jsx("h2", { key: "t", className: "oecm-section-title", children: "组网视图" }),
		          jsx(Pill, { key: "s", slot: "topology-state", tone: "neutral", children: "未导入" }),
		        ] }),
		        jsx("div", { key: "hl", className: "topo-headline", "data-oecm-spike": "topology-headline", children: summary.headline }),
		        jsx("div", {
		          key: "p",
		          className: "oecm-muted",
		          children: "等待上游推送完整组网参数面数据后，本页会显示组间交叉计数与 OCS 端口弧线。",
		        }),
		      ],
		    });
		  }

		  let refreshPill = null;
		  if (props.waiting) {
		    refreshPill = jsx(Pill, { slot: "topology-refresh-state", tone: "info", children: "刷新中" });
		  } else if (view.manualRefresh !== null) {
		    const mr = view.manualRefresh;
		    const known = Object.prototype.hasOwnProperty.call(TOPOLOGY_REFRESH_LABEL, mr.status)
		      ? TOPOLOGY_REFRESH_LABEL[mr.status]
		      : { label: mr.status === "" ? "手动刷新状态未知" : mr.status, tone: "neutral" };
		    const label = known.label + (mr.finishedAt !== "" ? " · " + topoLocalTime(mr.finishedAt) : "");
		    refreshPill = jsx(Pill, { slot: "topology-refresh-state", tone: known.tone, title: mr.id, children: label });
		  }

		  const manualToneColor = manualNote === null ? T.ink2
		    : manualNote.tone === "danger" ? T.dangerInk
		      : manualNote.tone === "warn" ? T.warnInk
		        : T.infoInk;

		  const summaryCard = jsxs("section", {
		    className: "oecm-card topo-summary",
		    "data-oecm-spike": "topology-summary",
		    "data-state": view.state,
		    children: [
		      jsxs("div", { key: "h", className: "topo-summary-head", children: [
		        jsx("h2", { key: "t", className: "oecm-section-title", children: "组网概览" }),
		        jsx(Pill, { key: "st", slot: "topology-state", tone: summary.stateTone, title: view.state, children: summary.stateLabel }),
		        jsx("span", {
		          key: "rev",
		          "data-oecm-spike": "topology-revision",
		          style: { fontSize: "12px", color: T.ink2 },
		          children: "组网版本 " + (view.revision === "" ? "未知" : view.revision),
		        }),
		        jsx("span", {
		          key: "cov",
		          "data-oecm-spike": "topology-coverage",
		          style: { fontSize: "12px", color: T.ink2 },
		          children: summary.coverageText + (summary.coverageDetail === "" ? "" : "（" + summary.coverageDetail + "）"),
		        }),
		        jsx("span", {
		          key: "time",
		          "data-oecm-spike": "topology-time-range",
		          title: summary.timeRangeRaw,
		          style: { fontSize: "12px", color: T.ink3 },
		          children: "最近读数时间范围 " + summary.timeRangeText,
		        }),
		        jsx("div", { key: "sp", style: { flex: 1 } }),
		        refreshPill,
		        jsx(Button, {
		          key: "rf",
		          "data-oecm-spike": "topology-refresh",
		          variant: "outline",
		          size: "sm",
		          disabled: props.manualBusy || props.waiting,
		          title: "只触发一次只读刷新，不重新导入拓扑",
		          onClick: props.onRefresh,
		          children: props.manualBusy ? "提交中…" : props.waiting ? "刷新中…" : "手动更新",
		        }),
		      ] }),
		      jsx("div", {
		        key: "hl",
		        "data-oecm-spike": "topology-headline",
		        className: "topo-headline",
		        children: summary.headline,
		      }),
		      summary.notes.length > 0
		        ? jsx("div", {
		          key: "notes",
		          className: "topo-notes",
		          "data-oecm-spike": "topology-notes",
		          children: summary.notes.map(function (note, i) {
		            return jsx(Pill, { key: "note-" + String(i), slot: "topology-note", tone: "warn", children: note });
		          }),
		        })
		        : null,
		      manualNote === null
		        ? null
		        : jsx("div", {
		          key: "mn",
		          "data-oecm-spike": "topology-manual-note",
		          "data-tone": manualNote.tone,
		          style: { fontSize: "12px", lineHeight: 1.55, color: manualToneColor },
		          children: manualNote.text,
		        }),
		    ],
		  });

		  const edge = selection === null ? null : topologyEdgeFor(view.edges, selection);
		  let filterBar;
		  if (selection !== null) {
		    const label = "组 " + selection.a + "–组 " + selection.b;
		    let countText;
		    if (edge === null) countText = "计数未知（覆盖不足）";
		    else if (edge.count === null) countText = "计数未知";
		    else {
		      countText = topoText(edge.count) + " 条" +
		        (edge.staleCount !== null && edge.staleCount > 0 ? "（含旧值 " + topoText(edge.staleCount) + " 条）" : "");
		    }
		    filterBar = jsxs("div", {
		      className: "topo-filter-bar",
		      "data-oecm-spike": "topology-filter",
		      "data-selected": "true",
		      children: [
		        jsx("span", { key: "t", "data-oecm-spike": "topology-filter-text", children: label + " · " + countText }),
		        jsx(Button, {
		          key: "c",
		          "data-oecm-spike": "topology-clear-filter",
		          variant: "outline",
		          size: "sm",
		          onClick: props.onClear,
		          children: "清除筛选",
		        }),
		        jsx("span", { key: "h", className: "oecm-muted", children: "按 Esc 或点空白也可清除" }),
		      ],
		    });
		  } else {
		    const intraText = summary.intraCount === null
		      ? "组内交叉未知"
		      : "组内交叉 " + String(summary.intraCount) + " 条（仅右图全览）";
		    filterBar = jsxs("div", {
		      className: "topo-filter-bar",
		      "data-oecm-spike": "topology-filter",
		      "data-selected": "false",
		      children: [
		        jsx("span", { key: "t", "data-oecm-spike": "topology-filter-text", children: "全部交叉 · " + intraText }),
		        jsx("span", { key: "h", className: "oecm-muted", children: "点击左侧组对筛选右侧弧线" }),
		      ],
		    });
		  }

		  const legend = jsxs("div", {
		    key: "legend",
		    className: "topo-legend",
		    "data-oecm-spike": "topology-group-legend",
		    children: view.groups.map(function (g) {
		      return jsxs("span", {
		        key: "gl-" + g.id,
		        className: "topo-legend-item",
		        children: [
		          jsx("span", {
		            key: "sw",
		            className: "topo-legend-swatch",
		            "aria-hidden": "true",
		            style: { background: topologyGroupColor(view, g.id) },
		          }),
		          jsx("span", { key: "t", children: "组 " + g.id }),
		        ],
		      });
		    }),
		  });

		  const leftCard = jsxs("section", {
		    className: "oecm-card",
		    "data-oecm-spike": "topology-left-card",
		    style: { display: "flex", flexDirection: "column", gap: T.s2, minWidth: 0 },
		    children: [
		      jsxs("div", { key: "h", className: "oecm-section-head", style: { marginBottom: 0 }, children: [
		        jsx("h2", { key: "t", className: "oecm-section-title", children: "组间交叉" }),
		        jsx("span", { key: "s", className: "oecm-page-sub", children: "本组网范围内 · 组对计数" }),
		      ] }),
		      jsx(TopologyGroupGraph, {
		        key: "graph",
		        view: view,
		        selection: selection,
		        onSelect: props.onSelect,
		        onClear: props.onClear,
		      }),
		      legend,
		      filterBar,
		    ],
		  });

		  const rightToolbar = jsxs("div", {
		    key: "tb",
		    className: "oecm-card",
		    "data-oecm-spike": "topology-right-toolbar",
		    style: { display: "flex", alignItems: "center", gap: T.s2, flexWrap: "wrap", padding: "8px 12px" },
		    children: [
		      jsx("span", { key: "t", style: { fontSize: "13px", fontWeight: 600 }, children: "OCS 设备" }),
		      jsx("span", { key: "s", className: "oecm-page-sub", children: "按管理 IP 排列 · 端口按数值升序" }),
		      jsx("div", { key: "sp", style: { flex: 1 } }),
		      jsx(Button, {
		        key: "zo",
		        "data-oecm-spike": "topology-zoom-out",
		        variant: "outline",
		        size: "sm",
		        disabled: zoom <= TOPOLOGY_ZOOM_MIN,
		        title: "缩小端口间距与弧高",
		        onClick: props.onZoomOut,
		        children: "缩小",
		      }),
		      jsx("span", {
		        key: "zl",
		        "data-oecm-spike": "topology-zoom-label",
		        style: { fontSize: "12px", color: T.ink3, minWidth: "42px", textAlign: "center", fontVariantNumeric: "tabular-nums" },
		        children: String(Math.round(zoom * 100)) + "%",
		      }),
		      jsx(Button, {
		        key: "zi",
		        "data-oecm-spike": "topology-zoom-in",
		        variant: "outline",
		        size: "sm",
		        disabled: zoom >= TOPOLOGY_ZOOM_MAX,
		        title: "放大端口间距与弧高",
		        onClick: props.onZoomIn,
		        children: "放大",
		      }),
		    ],
		  });

		  const deviceCards = view.devices.length === 0
		    ? jsx("div", {
		      "data-oecm-spike": "topology-devices-empty",
		      className: "oecm-card",
		      children: "当前拓扑没有 OCS 设备行。",
		    })
		    : view.devices.map(function (d, i) {
		      return jsx(TopologyDeviceCard, {
		        key: (d.oxcIp === "" ? "oxc" : d.oxcIp) + "#" + String(i),
		        device: d,
		        view: view,
		        selection: selection,
		        zoom: zoom,
		      });
		    });

		  const rightCol = jsxs("div", {
		    className: "topo-right",
		    "data-oecm-spike": "topology-right",
		    "aria-label": "OCS 设备端口与交叉弧线",
		    children: [rightToolbar, ...deviceCards],
		  });

		  return jsxs("div", {
		    "data-oecm-spike": "topology-board",
		    className: "oecm-stack",
		    children: [
		      summaryCard,
		      notice === null ? null : jsx("div", {
		        key: "notice",
		        "data-oecm-spike": "topology-notice",
		        className: "oecm-note-warn",
		        style: { marginBottom: 0 },
		        children: notice.text,
		      }),
		      jsxs("div", { key: "main", className: "topo-main", children: [leftCard, rightCol] }),
		      view.switchLoad === null
		        ? jsx("section", { key: "load-unavailable", className: "oecm-card", "data-oecm-spike": "topology-switch-load-empty", children: "交换机端口负载快照未知或与当前组网版本不一致。" })
		        : jsx(TopologySwitchLoadBoard, { key: "load", switchLoad: view.switchLoad, selection: selection }),
		    ],
		  });
		}

		/**
		 * 「组网视图」独立页：GET 缓存每 10 秒读一次；页面重新可见立即读；
		 * 手动刷新 POST 后等待期间每 1 秒读缓存（完成/切版本/35 秒后恢复常规周期）。
		 */
		function TopologyPage(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  const [state, setState] = React.useState({ phase: "loading", view: null, error: "" });
		  const [selection, setSelectionState] = React.useState(null);
		  const [notice, setNotice] = React.useState(null);
		  const [fetchError, setFetchError] = React.useState("");
		  const [zoom, setZoom] = React.useState(1);
		  const [waiting, setWaiting] = React.useState(false);
		  const [manualBusy, setManualBusy] = React.useState(false);
		  const [manualNote, setManualNote] = React.useState(null);
		  const aliveRef = React.useRef(true);
		  const timerRef = React.useRef(null);
		  const inFlightRef = React.useRef(false);
		  const dataRef = React.useRef(null);
		  const selRef = React.useRef(null);
		  const prevRevRef = React.useRef(null);
		  const waitRef = React.useRef(null);
		  const fetchRef = React.useRef(null);
		  const manualGuard = React.useRef(false);

		  const clearSelection = function () {
		    if (selRef.current === null) return;
		    selRef.current = null;
		    setSelectionState(null);
		    setNotice(null);
		  };
		  const selectEdge = function (edge) {
		    if (!edge) { clearSelection(); return; }
		    const next = topologyNextSelection(selRef.current, edge);
		    if (next === null) {
		      clearSelection();
		      return;
		    }
		    selRef.current = next;
		    setSelectionState(next);
		    setNotice(null);
		  };

		  React.useEffect(function () {
		    aliveRef.current = true;

		    function applyData(nextView) {
		      const prevRev = prevRevRef.current;
		      const prevSel = selRef.current;
		      const upd = topologySelectionUpdate(prevRev, prevSel, nextView);
		      if (upd.selection !== prevSel) {
		        selRef.current = upd.selection;
		        setSelectionState(upd.selection);
		      }
		      setNotice(upd.notice);
		      prevRevRef.current = nextView.revision;
		      dataRef.current = nextView;
		      setState({ phase: "ok", view: nextView, error: "" });
		      setFetchError("");

		      const mr = nextView.manualRefresh;
		      const wait = waitRef.current;
		      if (wait !== null) {
		        if (mr !== null && (wait.refreshId === "" || mr.id === "" || mr.id === wait.refreshId)) {
		          wait.seen = true;
		        }
		        const revChanged = wait.revision !== null && wait.revision !== undefined &&
		          topoText(wait.revision) !== topoText(nextView.revision);
		        const finished = mr !== null && (mr.status !== "RUNNING" || mr.finishedAt !== "");
		        const gone = mr === null && wait.seen === true;
		        if (revChanged) {
		          waitRef.current = null;
		          setWaiting(false);
		          setManualNote({ tone: "info", text: "组网已切换版本，已恢复常规刷新" });
		        } else if (finished) {
		          waitRef.current = null;
		          setWaiting(false);
		          const info = Object.prototype.hasOwnProperty.call(TOPOLOGY_REFRESH_LABEL, mr.status)
		            ? TOPOLOGY_REFRESH_LABEL[mr.status]
		            : { label: mr.status === "" ? "手动刷新已结束" : mr.status, tone: "neutral" };
		          setManualNote({
		            tone: info.tone === "danger" ? "danger" : info.tone === "warn" ? "warn" : "info",
		            text: info.label + (mr.finishedAt !== "" ? "（" + topoLocalTime(mr.finishedAt) + "）" : ""),
		          });
		        } else if (gone) {
		          waitRef.current = null;
		          setWaiting(false);
		          setManualNote({ tone: "info", text: "手动刷新已结束，已恢复常规刷新" });
		        } else if (Date.now() - wait.startedAt >= 35000) {
		          waitRef.current = null;
		          setWaiting(false);
		          setManualNote({ tone: "warn", text: "仍在刷新，已恢复常规轮询；旧读数不会标为新值" });
		        }
		      } else if (mr !== null && mr.status === "RUNNING") {
		        waitRef.current = { startedAt: Date.now(), refreshId: mr.id, revision: nextView.revision, seen: true };
		        setWaiting(true);
		        setManualNote({ tone: "info", text: "手动刷新进行中…" });
		      }
		    }

		    function nextDelay() {
		      if (waitRef.current !== null) return 1000;
		      const v = dataRef.current;
		      const sec = v && v.refreshIntervalSec !== null && v.refreshIntervalSec > 0
		        ? v.refreshIntervalSec
		        : 10;
		      return Math.max(1000, sec * 1000);
		    }

		    function schedule(ms) {
		      if (!aliveRef.current) return;
		      if (timerRef.current !== null) clearTimeout(timerRef.current);
		      timerRef.current = setTimeout(function () {
		        timerRef.current = null;
		        fetchOnce();
		      }, ms);
		    }

		    async function fetchOnce() {
		      if (!aliveRef.current) return;
		      if (timerRef.current !== null) {
		        clearTimeout(timerRef.current);
		        timerRef.current = null;
		      }
		      if (inFlightRef.current) return;
		      if (typeof document !== "undefined" && document.hidden) return;
		      inFlightRef.current = true;
		      let result = null;
		      try {
		        result = await callJson(ROUTES.TOPOLOGY_VIEW, { cache: "no-store" });
		      } catch (e) {
		        result = null;
		      }
		      inFlightRef.current = false;
		      if (!aliveRef.current) return;
		      if (result === null) {
		        const msg = "读取组网视图失败";
		        if (dataRef.current === null) setState({ phase: "error", view: null, error: msg });
		        else setFetchError(msg);
		        expireWaitIfNeeded();
		        schedule(nextDelay());
		        return;
		      }
		      const env = topologyViewEnvelope(result);
		      if (env.kind === "ok") {
		        applyData(env.view);
		        schedule(nextDelay());
		        return;
		      }
		      const msg = env.message + (env.code !== "" ? "（" + env.code + "）" : "");
		      if (dataRef.current === null) setState({ phase: "error", view: null, error: msg });
		      else setFetchError(msg);
		      expireWaitIfNeeded();
		      schedule(nextDelay());
		    }

		    function wake() {
		      if (!aliveRef.current) return;
		      if (timerRef.current !== null) {
		        clearTimeout(timerRef.current);
		        timerRef.current = null;
		      }
		      fetchOnce();
		    }

		    function expireWaitIfNeeded() {
		      const wait = waitRef.current;
		      if (wait !== null && Date.now() - wait.startedAt >= 35000) {
		        waitRef.current = null;
		        setWaiting(false);
		        setManualNote({ tone: "warn", text: "仍在刷新，已恢复常规轮询；旧读数不会标为新值" });
		      }
		    }

		    fetchRef.current = wake;
		    function onVisible() {
		      if (typeof document === "undefined") return;
		      if (!document.hidden) wake();
		    }
		    if (typeof document !== "undefined" && typeof document.addEventListener === "function") {
		      document.addEventListener("visibilitychange", onVisible);
		      if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
		        window.addEventListener("focus", onVisible);
		      }
		    }
		    fetchOnce();
		    return function () {
		      aliveRef.current = false;
		      if (timerRef.current !== null) {
		        clearTimeout(timerRef.current);
		        timerRef.current = null;
		      }
		      if (typeof document !== "undefined" && typeof document.removeEventListener === "function") {
		        document.removeEventListener("visibilitychange", onVisible);
		        if (typeof window !== "undefined" && typeof window.removeEventListener === "function") {
		          window.removeEventListener("focus", onVisible);
		        }
		      }
		    };
		  }, []);

		  React.useEffect(function () {
		    if (typeof document === "undefined" || typeof document.addEventListener !== "function") return undefined;
		    const onKey = function (e) {
		      if (e && e.key === "Escape" && selRef.current !== null) {
		        selRef.current = null;
		        setSelectionState(null);
		        setNotice(null);
		      }
		    };
		    document.addEventListener("keydown", onKey);
		    return function () { document.removeEventListener("keydown", onKey); };
		  }, []);

		  const doManualRefresh = function () {
		    if (manualGuard.current || waitRef.current !== null) return;
		    const cur = dataRef.current;
		    if (cur === null || cur.state === "NOT_IMPORTED") return;
		    manualGuard.current = true;
		    setManualBusy(true);
		    setManualNote({ tone: "info", text: "正在提交手动刷新…" });
		    callJson(ROUTES.TOPOLOGY_REFRESH, { method: "POST", body: {} }).then(function (result) {
		      manualGuard.current = false;
		      if (!aliveRef.current) return;
		      setManualBusy(false);
		      const env = topologyRefreshEnvelope(result);
		      if (env.kind !== "ok") {
		        setManualNote({
		          tone: "danger",
		          text: env.message + (env.code !== "" ? "（" + env.code + "）" : ""),
		        });
		        return;
		      }
		      if (!env.accepted && !env.coalesced) {
		        setManualNote({ tone: "warn", text: "后端未受理这次刷新" });
		        return;
		      }
		      const rev = env.revision !== ""
		        ? env.revision
		        : (dataRef.current !== null ? dataRef.current.revision : "");
		      waitRef.current = { startedAt: Date.now(), refreshId: env.refreshId, revision: rev, seen: false };
		      setWaiting(true);
		      setManualNote({
		        tone: "info",
		        text: env.coalesced ? "已合并到进行中的刷新，等待新读数…" : "已受理手动更新，正在等待设备读数…",
		      });
		      if (typeof fetchRef.current === "function") fetchRef.current();
		    });
		  };

		  const zoomStep = function (delta) {
		    setZoom(function (z) {
		      const next = Math.round((z + delta) * 100) / 100;
		      return Math.min(TOPOLOGY_ZOOM_MAX, Math.max(TOPOLOGY_ZOOM_MIN, next));
		    });
		  };

		  let body;
		  if (state.phase === "loading") {
		    body = jsx("section", {
		      className: "oecm-card",
		      "data-oecm-spike": "topology-loading",
		      style: { padding: "20px 16px", color: T.ink3, fontSize: "12.5px" },
		      children: "正在读取组网视图缓存…",
		    });
		  } else if (state.phase === "error") {
		    body = jsxs("section", {
		      className: "oecm-card",
		      "data-oecm-spike": "topology-error",
		      style: { display: "flex", flexDirection: "column", gap: T.s2, alignItems: "flex-start" },
		      children: [
		        jsx("div", {
		          key: "m",
		          style: { color: T.dangerInk, fontSize: "13px", lineHeight: 1.6 },
		          children: "取不到组网视图：" + state.error,
		        }),
		        jsx(Button, {
		          key: "r",
		          "data-oecm-spike": "topology-retry",
		          variant: "outline",
		          size: "sm",
		          onClick: function () {
		            setState({ phase: "loading", view: null, error: "" });
		            if (typeof fetchRef.current === "function") fetchRef.current();
		          },
		          children: "重试",
		        }),
		      ],
		    });
		  } else {
		    const view = state.view;
		    const summary = topologySummary(view);
		    body = jsxs("div", {
		      key: "content",
		      className: "oecm-stack",
		      "data-oecm-spike": "topology-content",
		      children: [
		        fetchError === ""
		          ? null
		          : jsx("div", {
		            key: "fe",
		            className: "oecm-note-warn",
		            "data-oecm-spike": "topology-fetch-warning",
		            style: { marginBottom: 0 },
		            children: "读取组网视图缓存失败：" + fetchError + "（仍显示上次取得的读数）",
		          }),
		        jsx(TopologyBoard, {
		          key: "board",
		          view: view,
		          summary: summary,
		          selection: selection,
		          zoom: zoom,
		          notice: notice,
		          waiting: waiting,
		          manualBusy: manualBusy,
		          manualNote: manualNote,
		          onSelect: selectEdge,
		          onClear: clearSelection,
		          onRefresh: doManualRefresh,
		          onZoomIn: function () { zoomStep(TOPOLOGY_ZOOM_STEP); },
		          onZoomOut: function () { zoomStep(-TOPOLOGY_ZOOM_STEP); },
		        }),
		      ],
		    });
		  }

		  return jsxs("div", {
		    "data-oecm-spike": "panel-root",
		    className: "oecm-page oecm-panel",
		    "data-oecm-raw": OECM_SHOW_RAW,
		    "data-view": "topology",
		    onKeyDown: function (e) {
		      if (e && e.key === "Escape" && selRef.current !== null) clearSelection();
		    },
		    children: [
		      jsxs("header", {
		        key: "head",
		        "data-oecm-spike": "header",
		        className: "oecm-page-head",
		        children: [
		          jsx(Button, {
		            key: "b",
		            "data-oecm-spike": "topology-back-list",
		            variant: "outline",
		            size: "md",
		            onClick: props.onBack,
		            children: "← 设备清单",
		          }),
		          jsxs("div", { key: "m", className: "oecm-head-main", children: [
		            jsx("h1", {
		              key: "t",
		              "data-oecm-spike": "title",
		              className: "oecm-page-title",
		              children: "组网视图",
		            }),
		            jsx("span", {
		              key: "s",
		              className: "oecm-page-sub",
		              children: "OCS 组网交叉视图 · 左右两侧来自同一份后端快照",
		            }),
		          ] }),
		        ],
		      }),
		      jsx("div", {
		        key: "body",
		        className: "oecm-page-body",
		        "data-oecm-spike": "scroll",
		        children: body,
		      }),
		    ],
		  });
		}

		// ============================================================================
		/** 后端给的计数**只读一次**成数字：只为了"要不要换色 / 要不要显示"这一个判断，不改写、不重算。 */
		function countOf(value) {
		  if (value === null || value === undefined || value === "") return null;
		  const n = Number(value);
		  return Number.isFinite(n) ? n : null;
		}

		/** 申请状态里"等待批准"的那一个 wire 名（后端 `RequestState.PENDING`，逐字照抄）。 */
		const PENDING_STATE = "PENDING";

		/**
		 * 数一下**等待批准**的申请有几条（`state=PENDING`）。
		 *
		 * ⚠️ 这是一次**计数**，不是判定：`PENDING` 是后端 `RequestState` 的 wire 名，
		 *    面板不翻译、不重算，也**不**把 `APPROVED`（票已批、还没执行）算成"待批"。
		 * ⚠️ 数不出来就返回 `null`（某一行没给 `state`，或后端改了枚举名）—— 调用方据此显示
		 *    "取不到"，**绝不**把它当成 0：0 是"没有待批申请"，与"数不出来"处置完全相反。
		 */
		function pendingCount(raw) {
		  const rows = parseRequestList(raw);
		  const states = rows.map(function (r) { return textOf((r ?? {}).state); });
		  if (states.some(function (s) { return s === ""; })) return null;
		  let n = 0;
		  states.forEach(function (s) { if (s === PENDING_STATE) n += 1; });
		  return n;
		}

		/**
		 * 设备列表屏（面板的入口）—— 设计稿 01 的落地。
		 *
		 * 这一屏只回答三个问题（设计稿的原话："首屏先回答三个问题：有多少 / 有没有问题 / 什么时候看的"）：
		 *   ① 纳管了几台（其中几台对端身份已确认）—— 数的是后端那一份设备表；
		 *   ② 每台设备的**身份/凭据状态**（都来自设备表那一行）；
		 *   ③ 点进去能看这台设备自己的巡检报告 —— 清单页**不**为每一行取报告。
		 *
		 * ⚠️ 纪律③（不替后端判定）在这一屏的具体落法：
		 *    · 「结论」卡印的是后端 `counts.fail`，**不是**"健康度"；它变红只是因为那个数 > 0；
		 *    · 行里**没有**「最近巡检」列：按设备取报告是每台各一次请求，而清单页不为每一行
		 *      都去取一份（一屏 N 台就是 N 次请求）；报告属于设备页，每台设备各自取；
		 *    · 设备行的顺序**就是后端给的顺序**（本屏不排序、不筛选、不去重）。
		 *    · 内部标识符（能力清单、`count=`、原始枚举值、指纹、路由）全部收进「技术细节」折叠，
		 *      主表里只剩人看得懂的东西 —— 但**一个字段都没删**，只是收进一次点击之后。
		 *
		 * ⚠️ 布局（t39 的 idiom，**不许**改成整页滚动）：根撑满宿主给的固定高度，
		 *    滚动体是里面那个 `flex: 1 1 0%; min-height: 0; overflow-y: auto`。
		 */
		/**
		 * 设备清单（view.name = "list"，面板的根屏）。
		 *
		 * 【这一版为什么把"概览卡"拿掉了】
		 *   上一版在清单上面摆了四张大卡（纳管设备 / 最近一次巡检 / 结论 / 待批申请）。
		 *   用户的原话是「设备总览……不太喜欢」——那四张卡的问题是**它们不是清单的一部分**：
		 *     · 「最近一次巡检」「结论」是**一台设备**的事，而清单是**所有设备**的事；
		 *       那两张卡只能显示"最近一份报告"里那台设备，摆在清单顶上等于用一台的数字
		 *       冒充全局结论（而且报告是哪台的，得点进设备才看得清）；
		 *     · 「待批申请」是**管理动作区**的事，现在从设备页的「管理操作」进入；
		 *     · 剩下真正属于清单的只有设备台数 —— 那它就是页头那句副标题。
		 *   ⇒ 清单页只做一件事：**列出设备、点进去**。添加设备也不再在这页展开，
		 *     而是它自己的页面（`view.name = "add"`）—— 那一页由 AddDevicePage 承载。
		 *
		 * ⚠️ 本屏是面板的根：它没有上级，所以没有返回入口；其余每一屏都有
		 *   **带名字的**返回（「← 设备清单」/「← 返回设备」），不是光秃秃一个箭头。
		 */
		function DeviceListScreen(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  const caps = props.caps;
		  const canManage = caps.capabilities.indexOf(CAP.DEVICE_MANAGE) >= 0;
		  const canReadDevice = caps.capabilities.indexOf(CAP.DEVICE_READ) >= 0;

		  const [list, setList] = React.useState({ phase: "loading" });
		  const [nonce, setNonce] = React.useState(0);
		  const [techOpen, setTechOpen] = React.useState(false);
		  const [techHover, setTechHover] = React.useState(false);

		  /** 设备表（写操作之后要能单独重取）。 */
		  const reload = React.useCallback(function () {
		    setList({ phase: "loading" });
		    callJson(ROUTES.DEVICES).then(function (r) {
		      if (r.body.error !== undefined) {
		        setList({ phase: "error", text: String(r.body.error.message) + "（" + String(r.body.error.code) + "）" });
		        return;
		      }
		      const up = r.body.response ?? {};
		      setList({ phase: "ok", rows: parseRequestList(up.devices), count: up.count });
		    });
		  }, []);

		  // ⚠️ 只挂 `nonce`：卡片头的「刷新」只 `setNonce(n => n+1)`，重取的永远是**这一份只读数据**。
		  React.useEffect(function () { reload(); }, [reload, nonce]);

		  // ── 取到的数据（下面每个数字都是后端字段或它的一次计数）──────────────────
		  const rows = list.phase === "ok" ? list.rows : [];
		  const trustIs = function (value) {
		    return function (d) { return textOf((d ?? {}).trust) === value; };
		  };
		  const confirmed = rows.filter(trustIs("CONFIRMED")).length;
		  const waiting = rows.filter(trustIs("PENDING_TRUST")).length;
		  const otherTrust = rows.length - confirmed - waiting;

		  const subline = list.phase === "ok"
		    ? "纳管的光交叉设备 · 共 " + String(rows.length) + " 台" +
		      (rows.length === 0 ? "" : " · 已确认 " + String(confirmed) + " · 待确认 " + String(waiting) +
		        (otherTrust > 0 ? " · 未登记状态 " + String(otherTrust) : ""))
		    : list.phase === "loading"
		      ? "正在取设备列表…"
		      : "取不到设备列表";

		  // ── 折叠里的原始值（内部标识符只在这里出现）────────────────────────────
		  const capsText = caps.phase === "ok"
		    ? caps.capabilities.join(" · ")
		    : caps.phase === "loading" ? "正在读取本令牌的能力…" : "取不到本令牌的能力（" + String(caps.text) + "）";
		  const rawStates = rows.length === 0
		    ? "（还没有设备）"
		    : rows.map(function (d) {
		      return textOf((d ?? {}).id) + "：trust=" + textOf((d ?? {}).trust) + " / credential=" + textOf((d ?? {}).credential);
		    }).join("；");
		  const fingerprints = rows
		    .map(function (d) { return textOf((d ?? {}).id) + "：" + textOf((d ?? {}).fingerprint); })
		    .filter(function (s) { return s.slice(s.indexOf("：") + 1) !== ""; })
		    .join("；");
		  const extras = rows
		    .map(function (d) {
		      const e = deviceExtraFields(d);
		      return e === "" ? "" : textOf((d ?? {}).id) + "：" + e;
		    })
		    .filter(function (s) { return s !== ""; })
		    .join("；");
		  const createdRaw = rows.length === 0
		    ? "（还没有设备）"
		    : rows.map(function (d) {
		      return textOf((d ?? {}).id) + "：createdBy=" + textOf((d ?? {}).createdBy) + " / createdAt=" + textOf((d ?? {}).createdAt);
		    }).join("；");

		  // ── 设备清单卡 ──────────────────────────────────────────────────────────
		  const head = jsx("thead", {
		    key: "h",
		    children: jsxs("tr", {
		      children: [
		        jsx("th", { key: "n", style: TH, children: "设备" }),
		        jsx("th", { key: "a", style: TH, children: "地址" }),
		        jsx("th", { key: "t", style: TH, children: "对端身份" }),
		        jsx("th", { key: "c", style: TH, children: "凭据" }),
		        jsx("th", { key: "x", "aria-label": "打开设备页", style: Object.assign({}, TH, { width: "44px" }) }),
		      ],
		      }),
		  });

		  let listBody;
		  if (list.phase === "loading") {
		    listBody = jsx("div", { "data-oecm-spike": "devices-loading", style: { padding: "20px 24px", color: T.ink3, fontSize: "12.5px" }, children: "正在取设备列表…" });
		  } else if (list.phase === "error") {
		    listBody = jsx("div", { "data-oecm-spike": "devices-error", style: { padding: "20px 24px", color: T.dangerInk, fontSize: "12.5px" }, children: "取设备列表失败：" + list.text });
		  } else if (rows.length === 0) {
		    // ⚠️ 空态**不是错误**：新装机时它就是首屏，所以用中性插画 + 说明，**绝不用红**。
		    listBody = jsxs("div", {
		      "data-oecm-spike": "devices-empty",
		      style: { display: "flex", flexDirection: "column", alignItems: "center", textAlign: "center", padding: "46px 24px 50px", gap: T.s3 },
		      children: [
		        jsxs("svg", {
		          key: "i", width: 76, height: 52, viewBox: "0 0 76 52", fill: "none", "aria-hidden": "true",
		          style: { opacity: 0.9 },
		          children: [
		            jsx("rect", { key: "1", x: "6.5", y: "12.5", width: "63", height: "30", rx: "4", style: { stroke: T.line2 }, strokeWidth: "1.6" }),
		            jsx("rect", { key: "2", x: "14", y: "20", width: "14", height: "2.6", rx: "1.3", style: { fill: T.line2 } }),
		            jsx("rect", { key: "3", x: "14", y: "27", width: "30", height: "2.6", rx: "1.3", style: { fill: T.line2 } }),
		            jsx("rect", { key: "4", x: "14", y: "34", width: "22", height: "2.6", rx: "1.3", style: { fill: T.line2 } }),
		            jsx("circle", { key: "5", cx: "60", cy: "26", r: "6", style: { stroke: T.brand }, strokeWidth: "1.8" }),
		            jsx("path", { key: "6", d: "M60 22.6v6.8M56.6 26h6.8", style: { stroke: T.brand }, strokeWidth: "1.8", strokeLinecap: "round" }),
		          ],
		        }),
		        jsx("div", { key: "t", style: { fontSize: "14.5px", fontWeight: 600 }, children: "还没有纳管任何设备" }),
		        jsx("p", { key: "p", style: { margin: 0, fontSize: "12.5px", color: T.ink3, maxWidth: "430px", lineHeight: 1.7 }, children:
		          "添加一台设备需要三步：填连接信息 → 取指纹并核对确认（进入这一页会自动取一次指纹）→ 用真实凭据测试连接，测试通过才写入。设备只在最后一步创建；凭据写不进去会当场撤销，不会留下半台设备。" }),
		        canManage
		          ? jsx(Button, { key: "b", "data-oecm-spike": "add-first-device", variant: "primary", size: "md", onClick: props.onAdd, children: "添加第一台设备" })
		          : null,
		      ],
		    });
		  } else {
		    listBody = jsxs("table", {
		      "data-oecm-spike": "devices-list",
		      style: { width: "100%", borderCollapse: "separate", borderSpacing: 0 },
		      children: [
		        head,
		        jsx("tbody", {
		          children: rows.map(function (d, i) {
		            return jsx(DeviceRow, {
		              key: textOf((d ?? {}).id) + "#" + String(i),
		              device: d,
		              onOpen: props.onOpen,
		              lastRow: i === rows.length - 1,
		            });
		          }),
		        }),
		      ],
		    });
		  }

		  const techBody = jsxs("div", {
		    key: "b",
		    "data-oecm-spike": "tech-body",
		    style: { padding: "0 24px 16px", display: "grid", gap: "7px" },
		    children: [
		      jsx(TechRow, { key: "s", slot: "tech-source", label: "设备表来源", value: "GET oecm/devices（本插件的同源路由；宿主半边带 Bearer 打后端 /api/devices，只读）" }),
		      jsx(TechRow, { key: "c", slot: "devices-count", label: "计数", value: list.phase !== "ok" ? "（还没取到）" : (list.count === undefined || list.count === null ? "（后端没给 count）" : "count=" + textOf(list.count)) }),
		      jsx(TechRow, { key: "k", slot: "capabilities", label: "本令牌能力", value: capsText }),
		      jsx(TechRow, { key: "o", slot: "tech-token-source", label: "令牌来源", value: caps.phase === "ok" ? String(caps.source) + " · " + String(caps.userId) : "（还没取到）" }),
		      jsx(TechRow, { key: "r", slot: "tech-raw", label: "原始状态值", value: rawStates }),
		      fingerprints === "" ? null : jsx(TechRow, { key: "f", slot: "tech-fingerprint", label: "指纹", value: fingerprints }),
		      extras === "" ? null : jsx(TechRow, { key: "e", slot: "tech-extra", label: "其他字段（原样）", value: extras }),
		      jsx(TechRow, { key: "t", slot: "page-tech-created", label: "创建者与创建时间", value: createdRaw }),
		    ],
		  });

		  const techFold = jsxs("details", {
		    key: "tech",
		    "data-oecm-spike": "tech-details",
		    className: "oecm-tech",
		    open: techOpen,
		    onToggle: function (e) { setTechOpen(e.target.open); },
		    style: { borderTop: "1px solid " + T.line },
		    children: [
		      jsxs("summary", {
		        key: "s",
		        style: {
		          cursor: "pointer", userSelect: "none",
		          // `display:flex` + `list-style:none` 一起用才把浏览器默认那个三角去掉
		          // （`::-webkit-details-marker` 是伪元素，内联样式够不着）
		          display: "flex", alignItems: "center", gap: "7px", listStyle: "none",
		          padding: "11px 24px", fontSize: "12px",
		          color: techHover ? T.ink2 : T.ink3,
		          background: techHover ? T.surface2 : "transparent",
		        },
		        onMouseEnter: function () { setTechHover(true); },
		        onMouseLeave: function () { setTechHover(false); },
		        children: [
		          jsx("span", { key: "c", "aria-hidden": "true", style: { display: "inline-block", fontSize: "10px", transform: techOpen ? "rotate(90deg)" : "none", transition: "transform .15s" }, children: "▶" }),
		          jsx("span", { key: "t", children: "技术细节（后端原始字段）" }),
		        ],
		      }),
		      techBody,
		    ],
		  });

		  const card = jsxs("section", {
		    key: "card",
		    "data-oecm-spike": "page-list",
		    className: "oecm-card",
		    children: [
		      jsxs("div", { key: "h", className: "oecm-section-head", style: { padding: "14px 24px", borderBottom: "1px solid " + T.line }, children: [
		        jsx("h2", { key: "t", className: "oecm-section-title", children: "设备清单" }),
		        // ⚠️ 不写「按状态排序」：本屏**不排序**，行序就是后端给的序
		        // 2026-11 裁决：删"点任意一行进入设备页" —— 行是按钮、右侧有箭头，自明。
		      ] }),
		      listBody,
		      techFold,
		    ],
		  });

		  return jsxs("div", {
		    "data-oecm-spike": "panel-root",
		    // ⚠️ 令牌层挂在这个 class 上（见文件上方的 `.oecm-panel`）：**每个屏的根都要带它**，
		    //    否则那一屏里的 `var(--o-*)` 全是空值（会静默退化成"没有颜色"）。
		    className: "oecm-page oecm-panel",
		    "data-oecm-raw": OECM_SHOW_RAW,
		    "data-view": "list",
		    children: [
		      jsxs("header", {
		      key: "head",
		      "data-oecm-spike": "header",
		      className: "oecm-page-head",
		      children: [
		        jsxs("div", { key: "m", className: "oecm-head-main", children: [
		          jsx("h1", { key: "t", "data-oecm-spike": "title", className: "oecm-page-title", children: "设备" }),
		          jsx("span", { key: "s", "data-oecm-spike": "page-list-subline", className: "oecm-page-sub", children: subline }),
		        ] }),
		        jsxs("div", { key: "a", className: "oecm-page-actions oecm-actions", children: [
		          canReadDevice
		            ? jsx(Button, {
		              key: "t",
		              "data-oecm-spike": "open-topology",
		              variant: "outline",
		              size: "md",
		              title: "查看 OCS 组网交叉视图（左侧组对计数与右侧设备端口弧线）",
		              onClick: props.onOpenTopology,
		              children: "组网视图",
		            })
		            : null,
		          jsx(Button, {
		            key: "r",
		            "data-oecm-spike": "refresh-all",
		            variant: "ghost",
		            size: "md",
		            title: "重新读一遍设备表（只读 GET，不打设备）",
		            onClick: function () { setNonce(function (n) { return n + 1; }); },
		            children: "刷新",
		          }),
		          // 「添加设备」只在有 device.manage 时出现（按钮不骗人）。它进的是**独立页面**，
		          // 不在本页展开任何表单 —— 这是本版 IA 改动的起点。
		          canManage
		            ? jsx(Button, {
		              key: "a",
		              "data-oecm-spike": "add-device",
		              variant: "primary",
		              size: "md",
		              icon: jsx("svg", { width: 14, height: 14, viewBox: "0 0 16 16", fill: "none", "aria-hidden": "true", children:
		                jsx("path", { d: "M8 3.2v9.6M3.2 8h9.6", style: { stroke: "currentColor" }, strokeWidth: "1.7", strokeLinecap: "round" }) }),
		              onClick: props.onAdd,
		              children: "添加设备",
		            })
		            : null,
		        ] }),
		      ],
		    }),
		      // 清单页的滚动体就是这一个（t39 的 idiom：根撑满 + 一个内部滚动体）
		      jsx("div", { key: "body", className: "oecm-page-body", "data-oecm-spike": "scroll", children: card }),
		    ],
		  });
		}

		/**
		 * 添加设备页（view.name = "add"）：**独立的一页**，占满整个内容区。
		 *
		 * 【为什么它必须是独立页面】
		 *   用户原话：「添加设备居然是在原页面顶部进行的，他应该有个独立页面。」
		 *   上一版把向导展开在**设备清单的顶部**：清单页于是同时是"看设备的地方"与
		 *   "填表单的地方"，滚到一半既不知道自己在哪一步，也看不到清单。
		 *   ⇒ 本版给它自己的一屏，页头只有一件事：**带名字地**回到设备清单。
		 *
		 * ★★ **离开这一页会丢东西时要先问一次**：向导把"有没有已经填过的东西"报上来
		 *   （`onDirty`）；页头的「← 设备清单」与向导自己的「放弃这次添加」都走 `requestLeave` ——
		 *   脏的时候先展开一条内联确认（不弹原生对话框），点「继续填写」就留在原地。
		 *   ⚠️ 只用**一次**确认：用户点了「放弃并返回设备清单」就直接走，不再问第二遍。
		 * ⚠️ 「先测后写」的凭据闸门（四类失败原样）、指纹与勾选全在 `AddDeviceWizard` 里；
		 *    本组件只负责这一页的骨架与那个离开确认。
		 * ⚠️ 它自己的滚动体是**一个**（`.oecm-page-body`）：向导不自带滚动（t39 的 idiom）。
		 */
		function AddDevicePage(props) {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;
		  /** 向导报上来的脏状态（填过 / 取过指纹 / 勾过）。 */
		  const [dirty, setDirty] = React.useState(false);
		  /** 已经展开离开确认了吗（再点一次才真的走）。 */
		  const [leaveAsk, setLeaveAsk] = React.useState(false);
		  const requestLeave = React.useCallback(function () {
		    if (dirty === true) { setLeaveAsk(true); return; }
		    props.onBack();
		  }, [dirty, props.onBack]);
		  const confirmBar = leaveAsk === true
		    ? jsx("div", {
		      "data-oecm-spike": "wiz-leave-confirm",
		      style: {
		        display: "flex", alignItems: "center", flexWrap: "wrap", gap: T.s3,
		        marginBottom: T.s4, padding: T.s3 + " " + T.s4,
		        background: T.warnBg, border: "1px solid " + T.warnLine, borderRadius: T.rCard,
		        fontSize: "12.5px", color: T.ink2, lineHeight: 1.6,
		      },
		      children: [
		        jsx("span", { key: "t", style: { flex: "1 1 260px", minWidth: 0 }, children:
		          "离开这一页会丢掉已经填写的内容和已经取到的指纹。" }),
		        jsx(Button, {
		          key: "c", "data-oecm-spike": "wiz-leave-cancel", variant: "outline", size: "md",
		          onClick: function () { setLeaveAsk(false); }, children: "继续填写",
		        }),
		        jsx(Button, {
		          key: "y", "data-oecm-spike": "wiz-leave-go", variant: "primary", size: "md",
		          onClick: props.onBack, children: "放弃并返回设备清单",
		        }),
		      ],
		    })
		    : null;
		  return jsxs("div", {
		    "data-oecm-spike": "panel-root",
		    className: "oecm-page oecm-panel",
		    "data-oecm-raw": OECM_SHOW_RAW,
		    "data-view": "add",
		    children: [
		      jsxs("header", {
		        key: "head",
		        "data-oecm-spike": "header",
		        className: "oecm-page-head",
		        children: [
		          // ★ 带名字的返回：不是光秃秃一个 ←，而是「回到哪一屏」
		          jsx(Button, {
		            key: "b",
		            "data-oecm-spike": "nav-back-list",
		            variant: "outline",
		            size: "md",
		            onClick: requestLeave,
		            children: "← 设备清单",
		          }),
		          jsxs("div", { key: "m", className: "oecm-head-main", children: [
		            jsx("h1", { key: "t", "data-oecm-spike": "title", className: "oecm-page-title", children: "添加设备" }),
		            jsx("span", { key: "s", className: "oecm-page-sub", children: "三步向导" }),
		          ] }),
		        ],
		      }),
		      jsx("div", {
		        key: "body",
		        className: "oecm-page-body",
		        "data-oecm-spike": "scroll",
		        children: jsxs("div", {
		          "data-oecm-spike": "page-add",
		          style: { minWidth: 0 },
		          children: [
		            confirmBar,
		            jsx(AddDeviceWizard, { key: "wiz", onDone: requestLeave, onDirty: setDirty }),
		          ],
		        }),
		      }),
		    ],
		  });
		}

		/**
		 * ★ 路由器：面板的**唯一真源**是一个视图状态 `view = { name, deviceId?, tab? }`。
		 *
		 *   view.name = "list"    设备清单（根屏，没有返回）
		 *            = "add"     添加设备（独立一页）
		 *            = "device"  设备页（两个页签：设备 / 巡检）
		 *            = "report"  完整报告（独立一页）
		 *
		 * 为什么不再用一堆 boolean（`wizard` / `reportOpen` / `tab`）：
		 *   它们是**并列**的，天然允许"添加表单与设备页同时开着"这种不存在的状态，
		 *   而真正决定"现在在哪一屏"的那一个变量反而要靠别人推。换成一个枚举 +
		 *   `go`/`back` 之后，**任何时刻只有一屏**这件事由类型（这里是值的形状）保证。
		 *
		 * `back()` 的落点是**写名的**（不是"上一屏"的栈）：
		 *   report → device（同一个设备、同一个页签）
		 *   device / add → list
		 * 这个层级只有两层，所以不引入历史栈 —— 栈会让人能"返回到一个已经不存在的设备页"。
		 *
		 * ⚠️ 能力（"我是谁、我能做什么"）**只在这里问一次**，所有屏幕共用 ——
		 *    这样切屏不会各问一遍、也不会出现"两屏对能力的理解不一致"。
		 * ⚠️ 每个屏幕各自渲染自己的根（都带 `data-oecm-spike="panel-root"` 与 `class="oecm-panel"`）：
		 *    t71 的「静默写错」网扫的就是这棵树 ⇒ 任何一屏的可见文本都在网里。
		 */
		function OecmPanel() {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const [caps, setCaps] = React.useState({ phase: "loading", capabilities: [] });
		  const [view, setView] = React.useState({ name: "list" });

		  React.useEffect(function () {
		    let alive = true;
		    callJson(ROUTES.CAPABILITIES).then(function (r) {
		      if (!alive) return;
		      if (r.body.error !== undefined) {
		        setCaps({ phase: "error", capabilities: [], text: String(r.body.error.message) + "（" + String(r.body.error.code) + "）" });
		        return;
		      }
		      setCaps({
		        phase: "ok",
		        capabilities: r.body.capabilities ?? [],
		        source: r.body.source,
		        userId: r.body.userId,
		        note: r.body.note,
		      });
		    });
		    return function () {
		      alive = false;
		    };
		  }, []);

		  /** 去哪里（唯一的写入口）。 */
		  const go = React.useCallback(function (next) { setView(next); }, []);

		  /** 返回：落点由**当前视图**决定（两级，写死的名字，不猜历史）。 */
		  const back = React.useCallback(function () {
		    setView(function (v) {
		      if (v.name === "report") {
		        return { name: "device", deviceId: v.deviceId, tab: deviceTabOf(v.tab) };
		      }
		      return { name: "list" };
		    });
		  }, []);

		  /** 设备页里的页签切换（页签也属于视图状态：切页签不改数据，只改 view）。 */
		  const goTab = React.useCallback(function (tab) {
		    setView(function (v) {
		      if (v.name !== "device") return v;
		      return { name: "device", deviceId: v.deviceId, tab: deviceTabOf(tab) };
		    });
		  }, []);

		  /** 从设备页打开完整报告（带上同一个设备与页签，返回时回到原处）。 */
		  const goReport = React.useCallback(function () {
		    setView(function (v) {
		      if (v.name !== "device") return v;
		      return { name: "report", deviceId: v.deviceId, tab: v.tab };
		    });
		  }, []);

		  let screen;
		  if (view.name === "add") {
		    screen = jsx(AddDevicePage, { key: "screen", onBack: back });
		  } else if (view.name === "topology") {
		    screen = jsx(TopologyPage, { key: "screen", caps: caps, onBack: back });
		  } else if (view.name === "device" || view.name === "report") {
		    // ⚠️ device 与 report 用**同一个组件类型**、同一个 key ⇒ React 复用实例：
		    //    报告数据 / 展开集合 / 筛选项在两者之间不重建（见 DeviceScreen 的说明）。
		    screen = jsx(DeviceScreen, {
		      key: "screen",
		      caps: caps,
		      deviceId: view.deviceId,
		      mode: view.name,
		      tab: view.tab,
		      onBack: back,
		      onTab: goTab,
		      onOpenReport: goReport,
		    });
		  } else {
		    screen = jsx(DeviceListScreen, {
		      key: "screen",
		      caps: caps,
		      onOpen: function (id) { go({ name: "device", deviceId: id, tab: "device" }); },
		      onAdd: function () { go({ name: "add" }); },
		      onOpenTopology: function () { go({ name: "topology" }); },
		    });
		  }

		  /**
		   * ⚠️ **两层 <style> 都只注入一次**（整个面板，不随切屏重建）：
		   *    · 令牌层：`OECM_TOKEN_CSS`，把宿主的 `--dsw-alias-*` 改名为 `--o-*`；
		   *    · 布局层：`OECM_LAYOUT_CSS`，页面骨架与那个**断点**（内联样式写不了媒体查询）。
		   *    内容是**模块常量**（没有任何用户数据）⇒ 用 `children` 直接放文本，
		   *    不碰 `dangerouslySetInnerHTML`。
		   * ⚠️ 它们**不是** panel-root 的后代（是兄弟节点）：`<style>` 放哪儿都生效，
		   *    而 panel-root 那棵树的可见文本会被 t71 那张网逐字扫 —— CSS 源码没必要进那张网。
		   */
		  return jsxs(require("react").Fragment, {
		    children: [
		      jsx("style", { key: "tokens", children: OECM_TOKEN_CSS }),
		      jsx("style", { key: "layout", children: OECM_LAYOUT_CSS }),
		      screen,
		    ],
		  });
		}

		function apply(ctx) {
		  ctx.slots.inject("main", function* () {
		    yield ctx.slots.register({ name: "main", key: PANEL_ID }, OecmPanel);
		  });
		  ctx.slots.inject("sidebar.panellist", function* () {
		    yield ctx.slots.register({ name: "sidebar.panellist", id: PANEL_ID, order: 0, label: () => "OECM" }, OecmIcon);
		  });
		}

		const inject = ["slots"];

		exports.apply = apply;
		exports.inject = inject;
		exports.PANEL_ID = PANEL_ID;
		return module.exports;
	}
});
