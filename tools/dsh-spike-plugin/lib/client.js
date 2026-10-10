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

		/**
		 * 侧栏入口的图标：一个纯 SVG（不依赖 dsh-client-ui-primitives 的图标集——
		 * 少一个对外部模块的依赖，就少一处"看起来能用、换个版本会炸"的地方）。
		 */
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

		/**
		 * 主槽位（`main`）的面板内容。
		 *
		 * ⚠️ 必须是 **React 18 函数组件**（`SlotComponent<P> = (props) => ReactNode`）。
		 *    面板是被 key 选中渲染的：`main` 槽位用 `entryKey = activePanelId`，
		 *    所以侧栏条目 `id` 与这里的 `key` 用同一个 `PANEL_ID` 就能对上。
		 */
		function NmlitePanel() {
		  const React = require("react");
		  const jsx = require("react/jsx-runtime").jsx;
		  const jsxs = require("react/jsx-runtime").jsxs;

		  const [now, setNow] = React.useState(() => new Date().toISOString());
		  const [hits, setHits] = React.useState(0);

		  React.useEffect(() => {
		    const timer = setInterval(() => setNow(new Date().toISOString()), 1000);
		    return () => clearInterval(timer);
		  }, []);

		  return jsxs("div", {
		    "data-nmlite-spike": "panel-root",
		    style: { padding: "24px", fontFamily: "system-ui, sans-serif", lineHeight: 1.6 },
		    children: [
		      jsx("h1", { key: "t", "data-nmlite-spike": "title", style: { margin: "0 0 8px" }, children: "NMLite spike OK" }),
		      jsx("p", { key: "k", style: { margin: "0 0 16px", opacity: 0.7 }, children: "P6 客户端插件产物协议验证" }),
		      jsx("p", { key: "n", "data-nmlite-spike": "clock", style: { fontFamily: "ui-monospace, monospace" }, children: "now = " + now }),
		      jsx("button", {
		        key: "b",
		        type: "button",
		        "data-nmlite-spike": "counter",
		        onClick: () => setHits((n) => n + 1),
		        children: "点击计数：" + String(hits),
		      }),
		    ],
		  });
		}

		/**
		 * 浏览器侧插件体。
		 *
		 * @param ctx 浏览器侧 cordis 上下文（可用服务由 `inject` 声明）
		 */
		function apply(ctx) {
		  // 主面板：key 与侧栏条目的 id 相同 ⇒ 点侧栏就能切到它
		  ctx.slots.inject("main", function* () {
		    yield ctx.slots.register({ name: "main", key: PANEL_ID }, NmlitePanel);
		  });

		  // 侧栏入口（sidebar.panellist）：点击由侧栏自己处理（selectPanel(id)）
		  ctx.slots.inject("sidebar.panellist", function* () {
		    yield ctx.slots.register(
		      { name: "sidebar.panellist", id: PANEL_ID, order: 0, label: () => "NMLite" },
		      NmliteIcon,
		    );
		  });
		}

		/** cordis 服务依赖：只用到 slots（不碰 layout/locale/remote，减少踩坑面）。 */
		const inject = ["slots"];

		exports.apply = apply;
		exports.inject = inject;
		exports.PANEL_ID = PANEL_ID;
		return module.exports;
	}
});
