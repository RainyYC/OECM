window.__ModuleLoader__.load({
	id: "nmlite-dsh-spike",
	factory: (require) => {
		var module = { exports: {} };
		var exports = module.exports;
		Object.defineProperty(exports, Symbol.toStringTag, { value: "Module" });
		/*
		 * NMLite — P6 spike 客户端插件（**作者态源码**）
		 *
		 * ⚠️ 写法上刻意只用两样东西：
		 *   1. `require(...)` 取**种子表里**的共享模块（react / react/jsx-runtime / dsh-client-ui-slots…）
		 *   2. **不写 JSX**，直接调 `jsx` / `jsxs` —— 于是**不需要**任何转译器/打包器：
		 *      源码就是产物里那段 factory 体的原文（见 scripts/bundle.mjs 的说明）。
		 *
		 * 这正是 P6 要回答的问题：不看仓库源码，能不能低成本造出 DSH 认得的客户端插件？
		 * 结论见同目录 README.md。
		 */

		const PANEL_ID = "nmlite-spike";

		/** 本插件宿主半边注册的路由（同源；**里面没有令牌**）。 */
		const ROUTE = "nmlite/inspection-report";

		/**
		 * 后端**闭合词汇表**的渲染表：键就是后端给的字符串，一个字都不改。
		 *
		 * ⚠️ 纪律①：UI **不得另发明一套状态名**。故左边的键只能是后端会发的那几个；
		 *    右边是"怎么画"，不是"换个说法"——`label` 就是后端那个名字本身。
		 * ⚠️ 纪律②：`OBSERVED` **不得着绿**，也不该是失败的红：它只是事实记录，
		 *    既不代表通过也不代表故障。这里**同时**用了三种可区分信号：
		 *    颜色（蓝，不是绿）/ 形状（实心圆点 vs PASS 的对勾）/ 文字后缀（"观测值 · 不是结论"）。
		 *    ⚠️ 若后端新增了状态而这里没有条目，[statusStyle] 会落到 `UNKNOWN_STYLE`
		 *    ——**显示后端原名 + "未知状态"**，绝不猜它是好是坏。
		 */
		const STATUS_STYLE = {
		  PASS: {
		    label: "PASS",
		    color: "#15803d",
		    background: "#f0fdf4",
		    border: "#bbf7d0",
		    glyph: "\u2713", // ✓
		    suffix: "通过（本次判据满足）",
		  },
		  FAIL: {
		    label: "FAIL",
		    color: "#b91c1c",
		    background: "#fef2f2",
		    border: "#fecaca",
		    glyph: "\u2717", // ✗
		    suffix: "不满足判据",
		  },
		  OBSERVED: {
		    label: "OBSERVED",
		    color: "#1d4ed8",
		    background: "#eff6ff",
		    border: "#bfdbfe",
		    glyph: "\u25CF", // ● 实心圆点：与 PASS 的对勾、FAIL 的叉一眼可分
		    suffix: "观测值 · 不是结论（既不代表通过，也不代表故障）",
		  },
		  DATA_MISSING: {
		    label: "DATA_MISSING",
		    color: "#b45309",
		    background: "#fffbeb",
		    border: "#fde68a",
		    glyph: "\u25CB", // ○
		    suffix: "取数缺叶（本次没读到，不等于没有问题）",
		  },
		  SKIPPED_ROLE: {
		    label: "SKIPPED_ROLE",
		    color: "#4b5563",
		    background: "#f9fafb",
		    border: "#e5e7eb",
		    glyph: "\u2296", // ⊘
		    suffix: "不适用（按角色/配置跳过）",
		  },
		  SKIPPED_IDLE_CROSS: {
		    label: "SKIPPED_IDLE_CROSS",
		    color: "#4b5563",
		    background: "#f9fafb",
		    border: "#e5e7eb",
		    glyph: "\u2296",
		    suffix: "交叉活跃时跳过哨兵检查",
		  },
		};

		const UNKNOWN_STYLE = {
		  glyph: "?",
		  color: "#4b5563",
		  background: "#f3f4f6",
		  border: "#e5e7eb",
		  suffix: "未知状态（后端出现了本面板未登记的名字 —— 如实显示，不猜好坏）",
		};

		function statusStyle(status) {
		  const known = STATUS_STYLE[status];
		  if (known !== undefined) return known;
		  return { label: String(status), suffix: UNKNOWN_STYLE.suffix, glyph: UNKNOWN_STYLE.glyph, color: UNKNOWN_STYLE.color, background: UNKNOWN_STYLE.background, border: UNKNOWN_STYLE.border };
		}

		/**
		 * `notRun` 四类原因的**处置口径**：什么意思 + 该谁去处理。
		 *
		 * ⚠️ 键必须与后端 `InspectionReport.NotRunReason` 的 wire 名逐字一致；
		 *    未登记的原因**照样显示原名**并提示"本面板未登记其口径"，绝不猜。
		 * ⚠️ 这份表是**后端 KDoc 的转述**，存在与后端漂移的风险——
		 *    已上报 lead：理想做法是让 API 把 `meaning`/`owner` 一起给出来（见 README"缺口"）。
		 */
		const NOT_RUN_DOCTRINE = {
		  DISABLED_BY_CONFIG: {
		    meaning: "运维自己的选择：配置里该检查项 enabled=false（§2 的 #8/#9 写路径默认如此）。",
		    owner: "运维（要跑就改配置）",
		  },
		  NO_IMPLEMENTATION: {
		    meaning: "没有插件提供这一项：待补齐实现。在补上之前本项没有任何结论，不能当成通过。",
		    owner: "开发（补插件）",
		  },
		  FAILED: {
		    meaning: "执行中抛异常（只影响这一项，被隔离）。这是缺陷。",
		    owner: "开发（按 detail 里的异常类型与消息定位）",
		  },
		  SKIPPED_BY_ITEM: {
		    meaning: "检查项自己判定「本设备不适用」。这是有信息量的结论，不是失败。",
		    owner: "若与预期不符 → 查该检查项的取数范围（运维+开发）",
		  },
		};

		function notRunDoctrine(reason) {
		  const known = NOT_RUN_DOCTRINE[reason];
		  if (known !== undefined) return known;
		  return { meaning: "本面板未登记该类原因的口径（后端新增？）——如实显示原名，不猜它的含义。", owner: "先查后端模型的定义" };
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
		  const r = props.result;
		  const style = statusStyle(r.status);
		  return jsxs("div", {
		    "data-nmlite-spike": "result",
		    "data-status": r.status,
		    style: {
		      display: "grid",
		      gridTemplateColumns: "minmax(150px, 220px) 1fr",
		      gap: "8px",
		      padding: "6px 8px",
		      borderLeft: "3px solid " + style.border,
		      alignItems: "start",
		    },
		    children: [
		      jsxs("span", {
		        key: "s",
		        "data-nmlite-spike": "status",
		        title: style.suffix,
		        style: { color: style.color, fontWeight: 600, whiteSpace: "nowrap" },
		        children: [jsx("span", { key: "g", "aria-hidden": "true", children: style.glyph + " " }), r.status],
		      }),
		      jsxs("span", { key: "b", style: { minWidth: 0 }, children: [
		        jsx("code", { key: "sub", "data-nmlite-spike": "subject", children: r.subject }),
		        r.detail !== null && r.detail !== undefined
		          ? jsx("div", { key: "d", "data-nmlite-spike": "detail", style: { color: "#374151", marginTop: "2px" }, children: r.detail })
		          : null,
		        (r.expected !== null && r.expected !== undefined) || (r.actual !== null && r.actual !== undefined)
		          ? jsx("div", { key: "e", style: { color: "#6b7280", fontSize: "12px", marginTop: "2px" }, children: "expected=" + String(r.expected) + "  actual=" + String(r.actual) })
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
		    style: { border: "1px solid #e5e7eb", borderRadius: "8px", marginBottom: "12px", overflow: "hidden" },
		    children: [
		      jsxs("header", {
		        key: "h",
		        style: { display: "flex", gap: "12px", alignItems: "baseline", flexWrap: "wrap", padding: "8px 12px", background: "#f9fafb", borderBottom: "1px solid #e5e7eb" },
		        children: [
		          jsx("strong", { key: "i", "data-nmlite-spike": "check-id", children: "检查项 " + entry.checkId }),
		          jsx("span", { key: "c", "data-nmlite-spike": "check-counts", style: { color: "#374151" }, children: "结论 " + String(entry.results.length) + " 条 · " + order.map((k) => k + "=" + String(counts[k])).join(" · ") }),
		        ],
		      }),
		      jsx("div", { key: "b", style: { padding: "6px 4px" }, children: entry.results.map((r, i) => jsx(ResultRow, { key: String(i), result: r })) }),
		    ],
		  });
		}

		/** 未跑项：**不是绿色、不是"已完成"**，而是明确的"没有结论"。 */
		function NotRunSection(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const notRun = props.notRun;
		  if (notRun.length === 0) return null;
		  return jsxs("section", {
		    "data-nmlite-spike": "not-run-section",
		    style: { border: "1px dashed #9ca3af", borderRadius: "8px", background: "#f9fafb", padding: "12px", marginBottom: "12px" },
		    children: [
		      jsx("div", { key: "t", "data-nmlite-spike": "not-run-headline", style: { fontWeight: 700, marginBottom: "6px" }, children: "⊘ 未跑 " + String(notRun.length) + " 项：这些项**没有结论**" }),
		      jsx("div", { key: "w", "data-nmlite-spike": "not-run-warning", style: { color: "#b45309", marginBottom: "8px" }, children: "未跑 " + String(notRun.length) + " 项没有结论，这不等于设备健康。请按下面四类口径逐类处理。" }),
		      jsx("ul", { key: "l", style: { margin: 0, paddingLeft: "18px" }, children: notRun.map((n, i) => {
		        const doc = notRunDoctrine(n.reason);
		        return jsxs("li", { key: String(i), "data-nmlite-spike": "not-run-item", "data-reason": n.reason, style: { marginBottom: "6px" }, children: [
		          jsx("strong", { key: "a", children: "检查项 " + n.checkId }),
		          jsx("span", { key: "b", "data-nmlite-spike": "not-run-reason", style: { marginLeft: "6px" }, children: n.reason }),
		          jsx("div", { key: "c", "data-nmlite-spike": "not-run-meaning", style: { color: "#374151" }, children: doc.meaning }),
		          jsx("div", { key: "d", "data-nmlite-spike": "not-run-owner", style: { color: "#6b7280" }, children: "该谁处理：" + doc.owner }),
		          n.detail !== null && n.detail !== undefined ? jsx("div", { key: "e", style: { color: "#6b7280", fontSize: "12px" }, children: n.detail }) : null,
		        ] });
		      }) }),
		    ],
		  });
		}

		/** 状态图例：把"观测值不是通过"写在明面上。 */
		function Legend() {
		  const jsx = require("react/jsx-runtime").jsx;
		  const order = Object.keys(STATUS_STYLE);
		  return jsx("div", {
		    "data-nmlite-spike": "legend",
		    style: { display: "flex", flexWrap: "wrap", gap: "10px", marginBottom: "12px", fontSize: "12px" },
		    children: order.map((k) => {
		      const st = statusStyle(k);
		      return jsx("span", {
		        key: k,
		        style: { border: "1px solid " + st.border, background: st.background, color: st.color, borderRadius: "999px", padding: "2px 8px" },
		        children: st.glyph + " " + st.label + " —— " + st.suffix,
		      });
		    }),
		  });
		}

		/** 错误态：把宿主半边给的**结构化错误码**如实呈现（含"不是网络问题"的区分）。 */
		function ErrorView(props) {
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;
		  const e = props.error;
		  const hint = {
		    API_UNREACHABLE: "这一类是**连不上**：NMLite 没起、端口不对、或 apiBase 写错。",
		    AUTH_REJECTED: "这一类是**鉴权**：令牌无效/过期（与网络不通是两回事，别去查网络）。",
		    NO_REPORT: "这一类是**还没跑过巡检**：去 NMLite 那边执行一次 `check run`。",
		    TOKEN_UNREADABLE: "这一类是**令牌文件读不到**：确认 NMLite 起过一次、路径正确、权限可读。",
		    UPSTREAM_ERROR: "这一类是**上游返回了非预期响应**：看 detail 里的原文。",
		  }[e.code];
		  return jsxs("div", {
		    "data-nmlite-spike": "error",
		    "data-error-code": e.code,
		    style: { border: "1px solid #fca5a5", background: "#fef2f2", borderRadius: "8px", padding: "12px", maxWidth: "720px" },
		    children: [
		      jsx("div", { key: "m", "data-nmlite-spike": "error-message", style: { fontWeight: 700, color: "#b91c1c" }, children: e.message }),
		      jsx("div", { key: "c", style: { fontFamily: "ui-monospace, monospace", margin: "6px 0" }, children: "code = " + e.code }),
		      hint !== undefined ? jsx("div", { key: "h", children: hint }) : null,
		      e.detail !== undefined && e.detail !== null ? jsx("div", { key: "d", "data-nmlite-spike": "error-detail", style: { color: "#374151", marginTop: "6px" }, children: e.detail }) : null,
		    ],
		  });
		}

		/**
		 * 主面板。
		 *
		 * ⚠️ 纪律③：本组件**只呈现**后端给的结论，**不做任何"这算不算问题"的判断**——
		 *    不做健康度汇总、不根据 FAIL 数给结论、不推导严重级别。
		 *    页面上出现的每个数字都是后端 JSON 里的字段或它的一次计数。
		 */
		function NmlitePanel() {
		  const React = require("react");
		  const jsxs = require("react/jsx-runtime").jsxs;
		  const jsx = require("react/jsx-runtime").jsx;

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
		        // ⚠️ 这里是"连本插件的宿主路由都失败"（通常是插件没挂上/宿主没起来），
		        //    与"宿主连不上 NMLite"是**两层**，故给不同的 code。
		        setState({ phase: "error", error: { code: "PLUGIN_ROUTE_UNAVAILABLE", message: "连本插件的宿主路由失败（插件可能没挂载）", detail: String(e.message ?? e) } });
		      });
		    return () => {
		      alive = false;
		    };
		  }, [nonce]);

		  const header = jsxs("div", { key: "h", style: { display: "flex", alignItems: "baseline", gap: "12px", flexWrap: "wrap" }, children: [
		    jsx("h1", { key: "t", "data-nmlite-spike": "title", style: { margin: "0 0 4px", fontSize: "20px" }, children: "NMLite 巡检报告" }),
		    jsx("button", { key: "r", type: "button", "data-nmlite-spike": "refresh", onClick: () => setNonce((n) => n + 1), children: "重新取一次" }),
		  ] });

		  let body;
		  if (state.phase === "loading") {
		    body = jsx("div", { "data-nmlite-spike": "loading", children: "正在取报告…" });
		  } else if (state.phase === "error") {
		    body = jsx(ErrorView, { error: state.error });
		  } else {
		    const report = state.envelope.report;
		    const counts = report.counts ?? {};
		    body = jsxs("div", { key: "b", children: [
		      jsx("div", { key: "m", "data-nmlite-spike": "meta", style: { color: "#374151", marginBottom: "8px" }, children:
		        "设备 " + String(report.device) + " · 巡检开始 " + String(report.startedAt) + " · NMLite 收到 " + String(report.receivedAt) + " · 本页取数于 " + String(state.envelope.fetchedAt) }),
		      jsx("div", { key: "c", "data-nmlite-spike": "counts", style: { marginBottom: "10px" }, children:
		        "后端给的计数：" + "checksWithResults=" + String(counts.checksWithResults) + " · results=" + String(counts.results) + " · fail=" + String(counts.fail) + " · notRun=" + String(counts.notRun) }),
		      jsx(Legend, { key: "l" }),
		      jsx(NotRunSection, { key: "n", notRun: report.notRun ?? [] }),
		      jsxs("div", { key: "r", children: [
		        jsx("h2", { key: "h", style: { fontSize: "16px", margin: "0 0 8px" }, children: "逐项结论（" + String((report.reports ?? []).length) + " 项有结果）" }),
		        (report.reports ?? []).map((entry) => jsx(CheckSection, { key: entry.checkId, entry: entry })),
		      ] }),
		      jsx("div", { key: "d", "data-nmlite-spike": "disclaimer", style: { color: "#6b7280", fontSize: "12px", marginTop: "8px" }, children:
		        "本面板只呈现后端结论，不做判定：所有状态名与计数均来自 NMLite 的只读 API，未在前端重算或改名。" }),
		    ] });
		  }

		  return jsxs("div", {
		    "data-nmlite-spike": "panel-root",
		    style: { padding: "20px", fontFamily: "system-ui, sans-serif", lineHeight: 1.5, maxWidth: "1080px" },
		    children: [header, body],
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
