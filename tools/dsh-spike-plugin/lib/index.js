/*
 * NMLite — P6 插件（**宿主半边**）：NMLite 只读 API 的**代理**
 *
 * ============================================================================
 * 【★ 令牌为什么必须留在这里，而不是浏览器】
 *
 * 浏览器那半（`exports["./client"]`）要显示巡检报告，而报告在 NMLite 的只读 HTTP 面上，
 * 那条面要 `Authorization: Bearer <令牌>`。若让浏览器直连 NMLite：
 *
 *     令牌 → 下发到浏览器 ⇒ 进 devtools、进内存快照、进任何扩展的抓包
 *
 * §9.2 的立场是"不把凭据递给不该拿的地方"。故链路刻意多一跳：
 *
 *     浏览器（React 面板）
 *        ↓ fetch **本插件的路由**（同源、无令牌）
 *     DSH 宿主进程（本文件：读 0600 令牌文件 → 带令牌调 NMLite）
 *        ↓
 *     NMLite host 的只读 HTTP 面（仅回环）
 *
 * ⚠️ 这个文件**同时**是"浏览器半边被收录"的前提：
 *    DSH 只把**宿主侧已挂载**的包的 `exports["./client"]` 收进客户端清单
 *    （见 @deepseek-ai/dsh-client-ui-plan 的同名注释）。所以这里的 `apply` 不是空壳，
 *    而是"挂载点 + 代理"二合一。
 *
 * ============================================================================
 * 【⚠️ 本插件自建的路由**没有鉴权** —— 这是事实，不是被忽略的细节】
 *
 * DSH 的 webserver 只做路由分发，**不代劳鉴权**。故这条路由的可达性完全由
 * DSH 自己的边界决定：**只监听回环 + operator 的浏览器会话**。
 * 换句话说：**谁能打开这个 DSH 页面，谁就能读到「NMLite 那边最近一次报告」** ——
 * 它的保护等级**低于** NMLite 自己那条要求 Bearer 令牌的回环 API。
 * 能读到的只是**只读报告**（本插件没有任何写路径），但"保护等级不同"这件事
 * 必须写在明面上，而不是让它看起来像"这条路由自带保护"。见 README 的"前提"一节。
 *
 * ============================================================================
 * 【三条不变量】
 *   1. 令牌只从**文件**读（`tokenFile`）；配置里出现令牌本体 ⇒ **启动即拒绝**（不是忽略）
 *   2. 令牌不进响应体、不进日志（错误消息里只说"令牌文件"与"哪一行不合法"）
 *   3. 错误必须**可区分**：网络不通 / 鉴权被拒 / 还没跑过巡检 / 令牌文件读不了 —— 四类分开报
 * ============================================================================
 */
import { readFile } from "node:fs/promises";
import { isAbsolute } from "node:path";

/** 本插件注册的路由（浏览器那半 fetch 的地址：同源、无令牌）。 */
export const ROUTE_PATH = "/nmlite/inspection-report";

/** NMLite 侧的只读路径（与 app 的 `WebApiRoutes.PATH_INSPECTION_REPORT` 一致）。 */
export const UPSTREAM_PATH = "/api/inspection-report";

/**
 * 配置里**不允许出现**的键名。
 *
 * ⚠️ 这不是"多一层校验"的装饰：把令牌写进 profile patch 会**同时**违反两件事——
 *    它会进版本控制/备份/截图，而且 DSH 的插件配置在 `--dump-config` 里是**明文可读**的。
 *    故这里选择**拒绝启动**，而不是"看到了但不用"。
 */
const FORBIDDEN_KEY = /token|secret|password|passwd|authorization|bearer|credential|api[-_]?key/i;

/** 配置错误（启动即抛：宁可插件起不来，也不要"看起来起来了但配置是错的"）。 */
export class SpikeConfigError extends Error {}

/**
 * 校验并归一化配置。
 *
 * @param raw profile patch 里那一行的 `config` 段
 * @returns `{ apiBase, tokenFile, timeoutMs }`
 */
export function readConfig(raw) {
  const config = raw ?? {};
  if (typeof config !== "object" || Array.isArray(config)) {
    throw new SpikeConfigError("插件配置必须是映射（apiBase / tokenFile），实际是 " + typeof config);
  }

  // ---- ① 令牌本体一律拒绝（而不是"忽略它"）----
  const offenders = Object.keys(config).filter(
    (key) => key !== "tokenFile" && FORBIDDEN_KEY.test(key),
  );
  if (offenders.length > 0) {
    throw new SpikeConfigError(
      `插件配置里出现疑似凭据的键：${offenders.join(", ")}。` +
        "本插件**只接受令牌文件路径**（tokenFile），不接受令牌本身——" +
        "令牌留在 NMLite 生成的 0600 文件里，由宿主进程读取（§9.2）。" +
        `请删掉 ${offenders.join("/")}，改成 tokenFile: <那个 0600 文件的绝对路径>。`,
    );
  }

  const apiBase = String(config.apiBase ?? "").trim();
  if (apiBase === "") throw new SpikeConfigError("缺少 apiBase（NMLite 只读 HTTP 面的基址，如 http://127.0.0.1:3921）");
  let parsed;
  try {
    parsed = new URL(apiBase);
  } catch {
    throw new SpikeConfigError(`apiBase 不是合法 URL：${apiBase}`);
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new SpikeConfigError(`apiBase 只支持 http/https，实际 ${parsed.protocol}`);
  }
  if (config.allowNonLoopback !== true) {
    // ⚠️ 默认只允许回环：NMLite 那条面本来就只监听 127.0.0.1；
    //    而把"代理读报告"指向任意主机，等于让它变成一个可被引流出去的动作。
    const host = parsed.hostname;
    const loopback = host === "127.0.0.1" || host === "::1" || host === "localhost";
    if (!loopback) {
      throw new SpikeConfigError(
        `apiBase 指向非回环主机（${host}）：NMLite 的只读 HTTP 面只监听 127.0.0.1。` +
          "若确实需要跨机代理，请显式加 allowNonLoopback: true —— 并先想清楚那条面暴露给了谁。",
      );
    }
  }

  const tokenFile = String(config.tokenFile ?? "").trim();
  if (tokenFile === "") {
    throw new SpikeConfigError(
      "缺少 tokenFile（NMLite 生成的令牌文件绝对路径，权限 0600）。" +
        "⚠️ 不要把令牌本身写进配置：那会进版本控制、备份与 --dump-config 的输出。",
    );
  }
  // ② 值看起来像令牌（而不是路径）也拒绝：这正是"把令牌填进 tokenFile"的常见形态
  if (!isAbsolute(tokenFile) || !tokenFile.includes("/")) {
    throw new SpikeConfigError(
      `tokenFile 看起来不是路径（${tokenFile}）。它必须是**绝对路径**；` +
        "若这是令牌本身，请把它留在 0600 文件里，并把那个文件的路径写在这里。",
    );
  }

  const timeoutMs = Number(config.timeoutMs ?? 5000);
  if (!Number.isFinite(timeoutMs) || timeoutMs <= 0) {
    throw new SpikeConfigError(`timeoutMs 必须是正数，实际 ${config.timeoutMs}`);
  }
  return { apiBase: parsed.origin + parsed.pathname.replace(/\/$/, ""), tokenFile, timeoutMs };
}

/**
 * 从 NMLite 的令牌文件里取**人**令牌（格式：`<令牌> <用户 id> <来源>`，来源 ∈ human/agent）。
 *
 * ⚠️ 只取 `human`：本面板是**人在看报告**。用 agent 令牌会让审计把"人看的"记成
 *    "Agent 读的"——而这条区分正是 host 侧那条令牌设计（来源绑在令牌上）的全部意义。
 */
export async function readToken(tokenFile) {
  let text;
  try {
    text = await readFile(tokenFile, "utf8");
  } catch (e) {
    throw new SpikeConfigError(
      `读不到令牌文件 ${tokenFile}（${e.code ?? e.name}）。` +
        "它由 NMLite 首次启动时生成（0600）——确认 NMLite 起过一次、路径正确、当前用户可读。",
    );
  }
  for (const line of text.split("\n")) {
    if (line.startsWith("#") || line.trim() === "") continue;
    const parts = line.trim().split(/\s+/);
    if (parts.length === 3 && parts[2] === "human") return parts[0];
  }
  throw new SpikeConfigError(`令牌文件 ${tokenFile} 里没有 human 那一行（格式：<令牌> <用户 id> human）`);
}

/** 结构化错误码（浏览器那半据此把"网络不通"与"鉴权问题"分开显示）。 */
export const ErrorCode = {
  API_UNREACHABLE: "API_UNREACHABLE",
  AUTH_REJECTED: "AUTH_REJECTED",
  NO_REPORT: "NO_REPORT",
  TOKEN_UNREADABLE: "TOKEN_UNREADABLE",
  UPSTREAM_ERROR: "UPSTREAM_ERROR",
  CONFIG_ERROR: "CONFIG_ERROR",
};

/**
 * 取一次报告，归一化成**一个信封**（浏览器那半因此只有一条代码路径）。
 *
 * @returns `{ status, body }`：`body.ok=true` 时带 `report`；否则带 `error{code,message,detail}`
 */
export async function fetchReport(config, deps = {}) {
  const readTokenFn = deps.readToken ?? readToken;
  const fetchFn = deps.fetch ?? globalThis.fetch;

  let token;
  try {
    token = await readTokenFn(config.tokenFile);
  } catch (e) {
    return envelope(503, ErrorCode.TOKEN_UNREADABLE, "取不到访问 NMLite 的令牌", String(e.message ?? e));
  }

  const url = config.apiBase + UPSTREAM_PATH;
  let response;
  try {
    response = await fetchFn(url, {
      headers: { authorization: `Bearer ${token}`, accept: "application/json" },
      signal: AbortSignal.timeout(config.timeoutMs),
    });
  } catch (e) {
    // 连不上 / 超时：与"鉴权被拒"必须分开报（运维动作完全不同）
    return envelope(
      502,
      ErrorCode.API_UNREACHABLE,
      `连不上 NMLite 的只读 HTTP 面（${url}）`,
      `${e.name ?? "Error"}: ${e.message ?? e}。检查 NMLite 是否在跑、端口与 apiBase 是否一致。`,
    );
  }

  const text = await response.text().catch(() => "");
  if (response.status === 401 || response.status === 403) {
    return envelope(
      502,
      ErrorCode.AUTH_REJECTED,
      "NMLite 拒绝了这次调用（令牌无效或来源不对）",
      `HTTP ${response.status}。令牌取自 ${config.tokenFile} 的 human 那一行；` +
        "若 NMLite 重新生成过令牌文件，这里读到的可能是旧文件。",
    );
  }
  if (response.status === 404) {
    // ⚠️ NMLite 刻意用 404 区分"没跑过巡检"与"跑了但结论为空"（见其路由注释）
    return envelope(
      404,
      ErrorCode.NO_REPORT,
      "NMLite 那边还没有巡检报告",
      "本次 NMLite 启动以来还没跑过 `check run`（报告只在内存里，重启后要重跑一次）。" +
        "NMLite 的 HTTP 面**不会**替你触发巡检。",
    );
  }
  if (!response.ok) {
    return envelope(502, ErrorCode.UPSTREAM_ERROR, `NMLite 返回了 HTTP ${response.status}`, text.slice(0, 500));
  }

  let report;
  try {
    report = JSON.parse(text);
  } catch (e) {
    return envelope(502, ErrorCode.UPSTREAM_ERROR, "NMLite 的响应不是 JSON", `${e.message ?? e}：${text.slice(0, 200)}`);
  }
  return {
    status: 200,
    body: { ok: true, fetchedAt: new Date().toISOString(), upstream: url, report },
  };
}

function envelope(status, code, message, detail) {
  return { status, body: { ok: false, error: { code, message, detail } } };
}

/** Cordis 服务依赖：只用到 webServer（注册自己的路由）。 */
export const inject = ["webServer"];

/**
 * Cordis 插件体。`config` 就是 profile patch 那一行的 `config` 段。
 *
 * ⚠️ 配置非法 ⇒ 这里**抛**：插件起不来（DSH 会报出来）。
 *    绝不"起来了但读不到令牌"——那种形态在面板上看起来像"报告是空的"。
 */
export function apply(ctx, config) {
  const cfg = readConfig(config);

  ctx.effect(
    () =>
      ctx.webServer.register({
        kind: "exact",
        path: ROUTE_PATH,
        handler: async (req, res) => {
          if (req.method !== "GET" && req.method !== "HEAD") {
            res.writeHead(405, { "content-type": "application/json; charset=utf-8", allow: "GET, HEAD" });
            res.end(JSON.stringify({ ok: false, error: { code: "METHOD_NOT_ALLOWED", message: "只提供 GET/HEAD" } }));
            return;
          }
          const { status, body } = await fetchReport(cfg);
          const payload = JSON.stringify(body);
          res.writeHead(status, {
            "content-type": "application/json; charset=utf-8",
            "cache-control": "no-store",
            "content-length": Buffer.byteLength(payload),
          });
          res.end(req.method === "HEAD" ? undefined : payload);
        },
      }),
    "nmlite-dsh-spike: inspection-report proxy",
  );

  // ⚠️ 只打印**路径**，绝不打印令牌或令牌文件内容（§9.2）
  ctx.logger?.info?.(
    `nmlite-dsh-spike: 代理已就绪 ${ROUTE_PATH} → ${cfg.apiBase}${UPSTREAM_PATH}（令牌来自 ${cfg.tokenFile}，不回显）`,
  );
}
