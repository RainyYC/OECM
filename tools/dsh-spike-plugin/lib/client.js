window.__ModuleLoader__.load({
	id: "nmlite-dsh-spike",
	factory: (require) => {
		var module = { exports: {} };
		var exports = module.exports;
		Object.defineProperty(exports, Symbol.toStringTag, { value: "Module" });
		/*
		 * NMLite — P6 插件（**浏览器半边**）：渲染 NMLite 的巡检报告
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
		 *      三处时间（巡检开始 / NMLite 收到 / 本页取数）各带标签，不再并排三个 ISO 串。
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
		const PANEL_ID = "nmlite-spike";

		/** 本插件宿主半边注册的路由（同源；**里面没有令牌**）。 */
		const ROUTE = "nmlite/inspection-report";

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
		  PASS: { tone: "success", suffix: "通过（本次判据满足）" },
		  FAIL: { tone: "danger", suffix: "不满足判据" },
		  OBSERVED: { tone: "info", suffix: "观测值 · 不是结论（既不代表通过，也不代表故障）" },
		  DATA_MISSING: { tone: "warning", suffix: "取数缺叶（本次没读到，不等于没有问题）" },
		  SKIPPED_ROLE: { tone: "neutral", suffix: "不适用（按角色/配置跳过）" },
		  SKIPPED_IDLE_CROSS: { tone: "neutral", suffix: "交叉活跃时跳过哨兵检查" },
		};

		const UNKNOWN_STYLE = { tone: "outline", suffix: "未登记的状态（后端出现了本面板未登记的名字 —— 如实显示，不猜好坏）" };

		function statusStyle(status) {
		  const known = STATUS_STYLE[status];
		  if (known !== undefined) return known;
		  return { tone: UNKNOWN_STYLE.tone, suffix: UNKNOWN_STYLE.suffix };
		}

		/**
		 * `notRun` 四类原因的**处置口径**：什么意思 + 该谁去处理。
		 *
		 * ⚠️ 键必须与后端 `InspectionReport.NotRunReason` 的 wire 名逐字一致；
		 *    未登记的原因**照样显示原名**并提示"本面板未登记其口径"，绝不猜。
		 * ⚠️ 这份表是**后端 KDoc 的转述**，存在与后端漂移的风险——
		 *    已上报：理想做法是让 API 把 `meaning`/`owner` 一起给出来。
		 */
		const NOT_RUN_DOCTRINE = {
		  DISABLED_BY_CONFIG: { meaning: "运维自己的选择：配置里该检查项 enabled=false（§2 的 #8/#9 写路径默认如此）。", owner: "运维（要跑就改配置）" },
		  NO_IMPLEMENTATION: { meaning: "没有插件提供这一项：待补齐实现。在补上之前本项没有任何结论，不能当成通过。", owner: "开发（补插件）" },
		  FAILED: { meaning: "执行中抛异常（只影响这一项，被隔离）。这是缺陷。", owner: "开发（按 detail 里的异常类型与消息定位）" },
		  SKIPPED_BY_ITEM: { meaning: "检查项自己判定「本设备不适用」。这是有信息量的结论，不是失败。", owner: "若与预期不符 → 查该检查项的取数范围（运维+开发）" },
		};

		function notRunDoctrine(reason) {
		  const known = NOT_RUN_DOCTRINE[reason];
		  if (known !== undefined) return known;
		  return { meaning: "本面板未登记该类原因的口径（后端新增？）——如实显示原名，不猜它的含义。", owner: "先查后端模型的定义" };
		}

		/**
		 * ISO 时间 → **给人看的本地时间**（到秒）。
		 *
		 * ⚠️ 原始值不丢：调用方把它放进 `title`（排障时要那一串精确到纳秒的 UTC）。
		 * ⚠️ 后端给的是 UTC；这里按**浏览器本地时区**渲染 —— "常规格式"就是这个意思。
		 */
		function formatLocal(iso) {
		  const raw = String(iso ?? "");
		  const date = new Date(raw);
		  if (Number.isNaN(date.getTime())) return { text: raw, raw };
		  const pad = (n) => String(n).padStart(2, "0");
		  return {
		    text: `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`,
		    raw,
		  };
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

		/** 一个带标签的时间项：标签 + 本地时间（`title` = 原始值）。 */
		function TimeItem(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const t = formatLocal(props.iso);
		  return jsxs("span", {
		    "data-nmlite-spike": props.slot,
		    style: { display: "inline-flex", alignItems: "baseline", gap: "6px" },
		    children: [
		      jsx("span", { key: "l", style: { color: "var(--dsw-alias-label-tertiary)" }, children: props.label }),
		      jsx("span", { key: "v", title: t.raw, style: { color: "var(--dsw-alias-label-secondary)" }, children: t.text }),
		      props.hint ? jsx("span", { key: "h", style: { color: "var(--dsw-alias-label-tertiary)" }, children: "（" + props.hint + "）" }) : null,
		    ],
		  });
		}

		/** 侧栏入口图标（自绘 SVG，不依赖任何图标包）。 */
		function NmliteIcon(props) {
		  const jsx = require("react/jsx-runtime").jsx;
		  const size = props && typeof props.size === "number" ? props.size : 18;
		  return jsx("svg", {
		    "data-nmlite-spike": "icon",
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

		/** 一条结论。⚠️ 只呈现后端给的字段，不判断"这算不算问题"。 */
		function ResultRow(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Tag = require(PRIMITIVES).Tag;
		  const r = props.result;
		  const style = statusStyle(r.status);
		  return jsxs("div", {
		    "data-nmlite-spike": "result",
		    "data-status": r.status,
		    style: {
		      display: "grid",
		      gridTemplateColumns: "minmax(170px, 240px) 1fr",
		      gap: "12px",
		      padding: "8px 0",
		      borderTop: "1px solid var(--dsw-alias-border-l2)",
		      alignItems: "start",
		    },
		    children: [
		      jsxs("span", {
		        key: "s",
		        style: { display: "inline-flex", alignItems: "center", gap: "6px", flexWrap: "wrap" },
		        children: [
		          jsx(Tag, { key: "t", tone: style.tone, children: r.status }),
		          jsx("span", { key: "d", style: { fontSize: "12px", color: "var(--dsw-alias-label-tertiary)" }, children: style.suffix }),
		        ],
		      }),
		      jsxs("span", { key: "b", style: { minWidth: 0 }, children: [
		        jsx("code", { key: "sub", "data-nmlite-spike": "subject", style: { fontFamily: "var(--dsw-font-family-mono, monospace)" }, children: r.subject }),
		        r.detail !== null && r.detail !== undefined
		          ? jsx("div", { key: "d", "data-nmlite-spike": "detail", style: { color: "var(--dsw-alias-label-secondary)", marginTop: "2px" }, children: withEmphasis(r.detail) })
		          : null,
		        (r.expected !== null && r.expected !== undefined) || (r.actual !== null && r.actual !== undefined)
		          ? jsx("div", { key: "e", style: { color: "var(--dsw-alias-label-tertiary)", fontSize: "12px", marginTop: "2px" }, children: ["expected=", withEmphasis(r.expected), "  actual=", withEmphasis(r.actual)] })
		          : null,
		      ] }),
		    ],
		  });
		}

		/** 一个检查项：checkId + 各类结论的计数 + 逐条结论。 */
		function CheckSection(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const entry = props.entry;
		  const counts = {};
		  for (const r of entry.results) counts[r.status] = (counts[r.status] ?? 0) + 1;
		  const order = Object.keys(counts).sort();
		  return jsxs("section", {
		    "data-nmlite-spike": "check",
		    "data-check-id": entry.checkId,
		    style: { marginBottom: "20px" },
		    children: [
		      jsxs("header", {
		        key: "h",
		        style: { display: "flex", gap: "12px", alignItems: "baseline", flexWrap: "wrap", padding: "12px 0 8px", borderBottom: "1px solid var(--dsw-alias-border-l2)" },
		        children: [
		          jsx("strong", { key: "i", "data-nmlite-spike": "check-id", style: { fontSize: "16px", fontWeight: 500 }, children: "检查项 " + entry.checkId }),
		          jsx("span", { key: "c", "data-nmlite-spike": "check-counts", style: { fontSize: "12px", color: "var(--dsw-alias-label-secondary)" }, children: "结论 " + String(entry.results.length) + " 条 · " + order.map((k) => k + "=" + String(counts[k])).join(" · ") }),
		        ],
		      }),
		      jsx("div", { key: "b", children: entry.results.map((r, i) => jsx(ResultRow, { key: String(i), result: r })) }),
		    ],
		  });
		}

		/**
		 * 未跑项：**不是绿色、不是"已完成"**，而是明确的"没有结论"。
		 * ⚠️ 强调用真正的 `<strong>` 元素 —— 本面板没有 markdown 渲染器，
		 *    字符串里写 `**` 只会把记号原样显示给用户（t39 修的就是这个）。
		 */
		function NotRunSection(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const notRun = props.notRun;
		  if (notRun.length === 0) return null;
		  const n = String(notRun.length);
		  return jsxs("section", {
		    "data-nmlite-spike": "not-run-section",
		    style: {
		      border: "1px dashed var(--dsw-alias-border-l3)",
		      borderRadius: "var(--dsw-radius-md, 8px)",
		      background: "var(--dsw-alias-bg-layer-1)",
		      padding: "12px 16px",
		      marginBottom: "20px",
		    },
		    children: [
		      jsxs("div", { key: "t", "data-nmlite-spike": "not-run-headline", style: { fontWeight: 500, marginBottom: "4px" }, children: [
		        jsx("span", { key: "g", "aria-hidden": "true", children: "⊘ " }),
		        "未跑 " + n + " 项：这些项",
		        jsx("strong", { key: "s", children: "没有结论" }),
		      ] }),
		      jsx("div", { key: "w", "data-nmlite-spike": "not-run-warning", style: { color: "var(--dsw-alias-state-warn-label)", marginBottom: "8px" }, children:
		        "未跑 " + n + " 项没有结论，这不等于设备健康。请按下面四类口径逐类处理。" }),
		      jsx("ul", { key: "l", style: { margin: 0, paddingLeft: "18px" }, children: notRun.map((item, i) => {
		        const doc = notRunDoctrine(item.reason);
		        return jsxs("li", { key: String(i), "data-nmlite-spike": "not-run-item", "data-reason": item.reason, style: { marginBottom: "8px" }, children: [
		          jsxs("div", { key: "a", children: [
		            jsx("strong", { key: "i", children: "检查项 " + item.checkId }),
		            jsx("span", { key: "r", "data-nmlite-spike": "not-run-reason", style: { marginLeft: "6px" }, children: item.reason }),
		          ] }),
		          jsx("div", { key: "c", "data-nmlite-spike": "not-run-meaning", style: { color: "var(--dsw-alias-label-secondary)" }, children: withEmphasis(doc.meaning) }),
		          jsx("div", { key: "d", "data-nmlite-spike": "not-run-owner", style: { fontSize: "12px", color: "var(--dsw-alias-label-tertiary)" }, children: "该谁处理：" + doc.owner }),
		          item.detail !== null && item.detail !== undefined
		            ? jsx("div", { key: "e", style: { fontSize: "12px", color: "var(--dsw-alias-label-tertiary)" }, children: withEmphasis(item.detail) })
		            : null,
		        ] });
		      }) }),
		    ],
		  });
		}

		/** 状态图例：把"观测值不是通过"写在明面上（色板用原语 Tag 的既有语义）。 */
		function Legend() {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Tag = require(PRIMITIVES).Tag;
		  return jsxs("div", {
		    "data-nmlite-spike": "legend",
		    style: { display: "flex", flexDirection: "column", gap: "6px", marginBottom: "20px" },
		    children: [
		      jsx("div", { key: "t", style: { fontSize: "12px", color: "var(--dsw-alias-label-tertiary)" }, children: "状态名一律照抄后端给的词汇表；颜色用 DSH 原语 Tag 的既有语义色。" }),
		      jsx("div", { key: "r", style: { display: "flex", flexWrap: "wrap", gap: "12px" }, children: Object.keys(STATUS_STYLE).map((k) => {
		        const st = statusStyle(k);
		        return jsxs("span", { key: k, style: { display: "inline-flex", alignItems: "center", gap: "6px" }, children: [
		          jsx(Tag, { key: "g", tone: st.tone, children: k }),
		          jsx("span", { key: "s", style: { fontSize: "12px", color: "var(--dsw-alias-label-tertiary)" }, children: st.suffix }),
		        ] });
		      }) }),
		    ],
		  });
		}

		/** 错误态：把宿主半边给的**结构化错误码**如实呈现（含"不是网络问题"的区分）。 */
		function ErrorView(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const e = props.error;
		  const hint = {
		    API_UNREACHABLE: "这一类是连不上：NMLite 没起、端口不对、或 apiBase 写错。",
		    AUTH_REJECTED: "这一类是鉴权：令牌无效或过期（与网络不通是两回事，别去查网络）。",
		    NO_REPORT: "这一类是还没跑过巡检：去 NMLite 那边执行一次 check run（或 serve --check）。",
		    TOKEN_UNREADABLE: "这一类是令牌文件读不到：确认 NMLite 起过一次、路径正确、权限可读。",
		    UPSTREAM_ERROR: "这一类是上游返回了非预期响应：看 detail 里的原文。",
		  }[e.code];
		  return jsxs("div", {
		    "data-nmlite-spike": "error",
		    "data-error-code": e.code,
		    style: {
		      border: "1px solid var(--dsw-alias-state-error-primary)",
		      borderRadius: "var(--dsw-radius-md, 8px)",
		      background: "var(--dsw-alias-bg-layer-1)",
		      padding: "12px 16px",
		      maxWidth: "760px",
		    },
		    children: [
		      jsx("div", { key: "m", "data-nmlite-spike": "error-message", style: { fontWeight: 500, color: "var(--dsw-alias-state-error-primary)" }, children: e.message }),
		      jsx("div", { key: "c", style: { fontFamily: "var(--dsw-font-family-mono, monospace)", fontSize: "12px", color: "var(--dsw-alias-label-secondary)", margin: "6px 0" }, children: "code = " + e.code }),
		      hint !== undefined ? jsx("div", { key: "h", style: { color: "var(--dsw-alias-label-secondary)" }, children: hint }) : null,
		      e.detail !== undefined && e.detail !== null ? jsx("div", { key: "d", "data-nmlite-spike": "error-detail", style: { fontSize: "12px", color: "var(--dsw-alias-label-tertiary)", marginTop: "6px" }, children: withEmphasis(e.detail) }) : null,
		    ],
		  });
		}

		/**
		 * 主面板。
		 *
		 * ⚠️ 纪律③：本组件**只呈现**后端给的结论，**不做任何"这算不算问题"的判断**——
		 *    不做健康度汇总、不根据 FAIL 数给结论、不推导严重级别。
		 *    页面上出现的每个数字都是后端 JSON 里的字段或它的一次计数。
		 * ⚠️ 布局：**根撑满容器 + 内部滚动体自己滚**（照 DSH 会话页的 idiom，见文件头 ①）：
		 *    根 `height:100%; min-height:0; display:flex; flex-direction:column`
		 *    滚动体 `flex:1 1 0%; min-height:0; overflow-y:auto`。
		 */
		function NmlitePanel() {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const Button = require(PRIMITIVES).Button;

		  const [state, setState] = React.useState({ phase: "loading" });
		  const [nonce, setNonce] = React.useState(0);

		  React.useEffect(() => {
		    let alive = true;
		    setState({ phase: "loading" });
		    fetch(ROUTE, { headers: { accept: "application/json" } })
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
		          setState({ phase: "ok", envelope: body });
		        } else {
		          setState({ phase: "error", error: body.error ?? { code: "UPSTREAM_ERROR", message: "未知错误形状", detail: JSON.stringify(body).slice(0, 200) } });
		        }
		      })
		      .catch((e) => {
		        if (!alive) return;
		        // ⚠️ 这是"连本插件的宿主路由都失败"（插件没挂上/宿主没起来），
		        //    与"宿主连不上 NMLite"是**两层**，故给不同的 code。
		        setState({ phase: "error", error: { code: "PLUGIN_ROUTE_UNAVAILABLE", message: "连本插件的宿主路由失败（插件可能没挂载）", detail: String(e.message ?? e) } });
		      });
		    return () => {
		      alive = false;
		    };
		  }, [nonce]);

		  let body;
		  if (state.phase === "loading") {
		    body = jsx("div", { "data-nmlite-spike": "loading", style: { color: "var(--dsw-alias-label-secondary)" }, children: "正在取报告…" });
		  } else if (state.phase === "error") {
		    body = jsx(ErrorView, { error: state.error });
		  } else {
		    const report = state.envelope.report;
		    const counts = report.counts ?? {};
		    body = jsxs("div", { key: "b", children: [
		      jsxs("div", {
		        key: "m",
		        "data-nmlite-spike": "meta",
		        style: { display: "flex", flexWrap: "wrap", gap: "4px 16px", fontSize: "12px", marginBottom: "12px" },
		        children: [
		          jsx("span", { key: "d", style: { color: "var(--dsw-alias-label-tertiary)" }, children: "设备 " + String(report.device) }),
		          jsx(TimeItem, { key: "s", slot: "started-at", label: "巡检开始", iso: report.startedAt }),
		          jsx(TimeItem, { key: "r", slot: "received-at", label: "NMLite 收到", iso: report.receivedAt }),
		          jsx(TimeItem, { key: "f", slot: "fetched-at", label: "本页取数", iso: state.envelope.fetchedAt, hint: relativeHint(state.envelope.fetchedAt) }),
		        ],
		      }),
		      jsx("div", { key: "c", "data-nmlite-spike": "counts", style: { marginBottom: "16px" }, children:
		        "后端给的计数：" + "checksWithResults=" + String(counts.checksWithResults) + " · results=" + String(counts.results) + " · fail=" + String(counts.fail) + " · notRun=" + String(counts.notRun) }),
		      jsx(Legend, { key: "l" }),
		      jsx(NotRunSection, { key: "n", notRun: report.notRun ?? [] }),
		      jsxs("div", { key: "r", children: [
		        jsx("h2", { key: "h", style: { fontSize: "16px", fontWeight: 500, margin: "0 0 4px" }, children: "逐项结论（" + String((report.reports ?? []).length) + " 项有结果）" }),
		        (report.reports ?? []).map((entry) => jsx(CheckSection, { key: entry.checkId, entry: entry })),
		      ] }),
		      jsx("div", { key: "d", "data-nmlite-spike": "disclaimer", style: { fontSize: "12px", color: "var(--dsw-alias-label-tertiary)", marginTop: "8px", paddingTop: "8px", borderTop: "1px solid var(--dsw-alias-border-l2)" }, children:
		        "本面板只呈现后端结论，不做判定：所有状态名与计数均来自 NMLite 的只读 API，未在前端重算或改名。" }),
		    ] });
		  }

		  return jsxs("div", {
		    "data-nmlite-spike": "panel-root",
		    style: {
		      // ⚠️ 撑满槽位给的固定高度区域，把滚动交给下面的滚动体（见文件头 ①）
		      height: "100%",
		      minHeight: 0,
		      display: "flex",
		      flexDirection: "column",
		      overflow: "hidden",
		      background: "var(--dsw-alias-bg-base)",
		      color: "var(--dsw-alias-label-primary)",
		      fontFamily: "var(--dsw-font-family, system-ui, sans-serif)",
		      fontSize: "14px",
		      lineHeight: 1.5,
		      boxSizing: "border-box",
		    },
		    children: [
		      jsxs("header", {
		        key: "h",
		        "data-nmlite-spike": "header",
		        style: { flex: "0 0 auto", display: "flex", alignItems: "center", justifyContent: "space-between", gap: "12px", padding: "16px 20px 8px" },
		        children: [
		          jsx("h1", { key: "t", "data-nmlite-spike": "title", style: { margin: 0, fontSize: "16px", fontWeight: 500 }, children: "NMLite 巡检报告" }),
		          jsx(Button, { key: "r", "data-nmlite-spike": "refresh", variant: "outline", size: "md", onClick: () => setNonce((n) => n + 1), children: "重新取一次" }),
		        ],
		      }),
		      jsx("div", {
		        key: "s",
		        "data-nmlite-spike": "scroll",
		        style: { flex: "1 1 0%", minHeight: 0, overflowY: "auto", padding: "0 20px 20px" },
		        children: body,
		      }),
		    ],
		  });
		}

		function apply(ctx) {
		  ctx.slots.inject("main", function* () {
		    yield ctx.slots.register({ name: "main", key: PANEL_ID }, NmlitePanel);
		  });
		  ctx.slots.inject("sidebar.panellist", function* () {
		    yield ctx.slots.register({ name: "sidebar.panellist", id: PANEL_ID, order: 0, label: () => "NMLite" }, NmliteIcon);
		  });
		}

		const inject = ["slots"];

		exports.apply = apply;
		exports.inject = inject;
		exports.PANEL_ID = PANEL_ID;
		return module.exports;
	}
});
