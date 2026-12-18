/*
 * OECM — P6 插件（**宿主半边**）：OECM 只读 API 的**代理**
 *
 * ============================================================================
 * 【★ 令牌为什么必须留在这里，而不是浏览器】
 *
 * 浏览器那半（`exports["./client"]`）要显示巡检报告，而报告在 OECM 的只读 HTTP 面上，
 * 那条面要 `Authorization: Bearer <令牌>`。若让浏览器直连 OECM：
 *
 *     令牌 → 下发到浏览器 ⇒ 进 devtools、进内存快照、进任何扩展的抓包
 *
 * §9.2 的立场是"不把凭据递给不该拿的地方"。故链路刻意多一跳：
 *
 *     浏览器（React 面板）
 *        ↓ fetch **本插件的路由**（同源、无令牌）
 *     DSH 宿主进程（本文件：读 0600 令牌文件 → 带令牌调 OECM）
 *        ↓
 *     OECM host 的只读 HTTP 面（仅回环）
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
 * 换句话说：**谁能打开这个 DSH 页面，谁就能读到「OECM 那边最近一次报告」** ——
 * 它的保护等级**低于** OECM 自己那条要求 Bearer 令牌的回环 API。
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
export const ROUTE_PATH = "/oecm/inspection-report";

/** OECM 侧的只读路径（与 app 的 `WebApiRoutes.PATH_INSPECTION_REPORT` 一致）。 */
/**
 * ★ 面板读的是**实时结论**（当前数据的纯函数），不是"上次跑完存下来的报告"。
 *
 * ⚠️ 这两者不是同一件东西：`/api/inspection-report` 是"某一轮跑完的留档"，
 *    而 `/api/inspection/conclusion` 每次都按当前数据重算 —— 后者才符合
 *    "结论跟随当前状态"这条产品语义。
 */
export const UPSTREAM_PATH = "/api/inspection/conclusion";

/**
 * 本插件注册的**全部**同源路由（浏览器那半只认这些；每一条都在宿主侧带上 Bearer）。
 *
 * ⚠️ 路径形状取自 OECM 侧的**权威表**（`InspectionApprovalRoutes.ROUTES` 与
 *    `InspectionTriggerRoutes.PATH_INSPECTION_TRIGGERS`），**不是**从设计文转述的：
 *    OECM 的 `WebServer.register` 是**精确匹配**，所以 id 走 body / 查询串，
 *    没有 `{id}` 这种路径参数（设计文 §11.1 已记这条偏差）。
 */
export const ROUTES = {
  /** 取最近一次报告（只读）。 */
  REPORT: ROUTE_PATH,
  /** 面板问"我这个令牌能做什么"（本插件自己算，不上游）。 */
  CAPABILITIES: "/oecm/capabilities",
  /** 直接触发巡检（打设备）：上游 `POST /api/inspection/triggers`。 */
  TRIGGER: "/oecm/inspection/trigger",
  /** 发起申请：上游 `POST /api/inspection/requests`。 */
  REQUEST: "/oecm/inspection/request",
  /** 列待批 / 单条：上游 `GET /api/inspection/requests[?id=]`。 */
  REQUESTS: "/oecm/inspection/requests",
  /** 批准：上游 `POST /api/inspection/requests/approve`（body 必带 digest）。 */
  APPROVE: "/oecm/inspection/approve",
  /** 拒绝：上游 `POST /api/inspection/requests/reject`。 */
  REJECT: "/oecm/inspection/reject",
  // ★ t75 设备管理面（设计文 §5.4/§6.2 的**唯一事实来源**那张表；本地路径与上游同形）
  /** 设备列表（读）/ 加设备（写）。 */
  DEVICES: "/oecm/devices",
  /** 只握手取指纹（**不发凭据**；t73 的 HostKeyProbe）。 */
  DEVICE_PROBE: "/oecm/devices/trust/probe",
  /**
   * ★ 无状态取指纹：设备**还不存在**时也能先核对对端（上游 `POST /api/devices/trust/probe-host`）。
   * ⚠️ 它与 [DEVICE_PROBE] 的区别只有"从哪取 host/port"：那个查设备表、必须先有设备；
   *    这个直接收报文、**不读不写设备表** —— 加设备流程"最后一步才建设备"靠它。
   */
  DEVICE_PROBE_HOST: "/oecm/devices/trust/probe-host",
  /** 确认指纹（必须回传界面展示过的那一个）。 */
  DEVICE_CONFIRM: "/oecm/devices/trust/confirm",
  /** 撤销信任（`?id=`；不删设备、不删凭据）。 */
  DEVICE_UNTRUST: "/oecm/devices/trust",
  /** 写/覆盖凭据（**口令只在这一条路由上被接受**）。 */
  DEVICE_CREDENTIALS: "/oecm/devices/credentials",
  /** ★ 凭据**连接测试**：只验证、**不落库**（上游 `POST /api/devices/credentials/test`）。 */
  DEVICE_CREDENTIAL_TEST: "/oecm/devices/credentials/test",
  /**
   * ★ 凭据**无状态**连接测试：设备**还不存在**时也能先验证这一份凭据
   * （上游 `POST /api/devices/credentials/test-host`；报文是 host/port，不是设备 id）。
   * ⚠️ 与 [DEVICE_CREDENTIAL_TEST] 的分工：那个要求设备已在表里，这个不碰设备表 ——
   *    加设备流程"创建之前先测凭据"靠它。
   */
  DEVICE_CREDENTIAL_TEST_HOST: "/oecm/devices/credentials/test-host",
  /** Agent 发起设备变更申请（读列表 / 发起）。 */
  DEVICE_REQUESTS: "/oecm/device-requests",
  /** 批准 / 拒绝设备变更申请（只有人能）。 */
  DEVICE_APPROVE: "/oecm/device-requests/approve",
  DEVICE_REJECT: "/oecm/device-requests/reject",
  /** ★ t78：领票执行（**只有申请人本人**能过；口令在这一条上才提交）。 */
  DEVICE_EXECUTE: "/oecm/device-requests/execute",
  /** ★ t83：某台设备的巡检进度（**纯读、立刻返回**；轮询间隔由前端定）。 */
  PROGRESS: "/oecm/inspection/progress",
  /**
   * ★ 分步巡检（C 批次后**没有会话**）：GET 看当前数据 / POST 跑一步 / DELETE 清数据。
   * 设备 id + step 是全部输入。
   */
  INSPECTION_STEPS: "/oecm/inspection/steps",
  /**
   * ★ 某台设备的**交叉连接**（`?id=`；只读）。
   * ⚠️ 与 [REPORT] 不是一回事：报告来自 OECM 的内存，而**这条会真的现读设备**
   *    （一次 NETCONF 会话 + 一个 `links` RPC）⇒ 慢，且可能取不到（见 [CROSS_LINKS_TIMEOUT_MS]）。
   */
  CROSS_LINKS: "/oecm/devices/cross-links",
  /**
   * ★ OXC 组网交叉视图（只读缓存；`GET`，不带任何查询参数）。
   * 上游 `GET /api/network/topology/view` 只读缓存，不触发设备取数；
   * 设备读数由后端按版本周期调度。浏览器只打本插件的同源路由。
   */
  TOPOLOGY_VIEW: "/oecm/network/topology/view",
  /**
   * ★ 手动刷新组网视图（`POST`，请求体固定为 `{}`）。
   * 上游 `POST /api/network/topology/refresh` 只触发只读刷新并返回 202；
   * 不接受地址、设备或命令参数。
   */
  TOPOLOGY_REFRESH: "/oecm/network/topology/refresh",
};

/**
 * 能力的 **wire 名**（与 host 的 `ApiCapability` 一一对应）。
 *
 * ⚠️ 这几个字符串是**契约**：令牌文件第 4 列、403 的 `required`、审计里都用它。
 */
export const CAPABILITY = {
  READ: "inspection.read",
  REQUEST: "inspection.request",
  TRIGGER: "inspection.trigger",
  DECIDE: "approval.decide",
  // ★ t75：设备管理面（设计文 §5.1 的四条，wire 名逐字照抄）
  DEVICE_READ: "device.read",
  DEVICE_MANAGE: "device.manage",
  DEVICE_CREDENTIAL_WRITE: "device.credential.write",
  DEVICE_REQUEST: "device.request",
};

/**
 * **来源上限** —— 这是 host 侧 `ApiCapability.ceilingOf` 的 JS 副本。
 *
 * ⚠️ 为什么这里必须抄一份（而不是"问上游"）：OECM 的 API **没有** capabilities 端点
 *    （注册的路由恰好只有报告 + 触发 + 审批五条）。而"我能不能触发"这件事，
 *    上游只会在**真正发起动作之后**才用 403 回答 —— 拿它当探测手段会**真的打设备**。
 *    ⇒ 面板只能从**同一个令牌文件**（服务器与插件读的是同一份）推出能力集合。
 * ⚠️ 副本会漂移 ⇒ 三条约束：
 *    ① 这份表与 host 的 `ceilingOf` 必须逐字一致（`test/host-half.test.mjs` 钉了 wire 名）；
 *    ② 能力集合**只用来决定"显示哪个按钮"**，不做任何授权判断 ——
 *       真正的 403 由 OECM 在动作那一刻给出，面板把它**原样显示**（后端说了算）；
 *    ③ 已在 README 记为契约缺口：**建议上游加一个只读的 capabilities 端点**。
 */
const CEILING = {
  human: [
    CAPABILITY.READ,
    CAPABILITY.REQUEST,
    CAPABILITY.TRIGGER,
    CAPABILITY.DECIDE,
    CAPABILITY.DEVICE_READ,
    CAPABILITY.DEVICE_MANAGE,
    CAPABILITY.DEVICE_CREDENTIAL_WRITE,
    CAPABILITY.DEVICE_REQUEST,
  ],
  // ★ agent 拿不到 device.manage / device.credential.write（设计文 §5.1）：
  //   "Agent 改设备表每次要单次审批"不是流程约定，而是**能力上不可达**。
  agent: [CAPABILITY.READ, CAPABILITY.REQUEST, CAPABILITY.DEVICE_READ, CAPABILITY.DEVICE_REQUEST],
};

/** 全部已知能力名（用于把令牌文件里**拼错的**能力如实报出来，而不是静默丢掉）。 */
export const KNOWN_CAPABILITIES = [
  CAPABILITY.READ,
  CAPABILITY.REQUEST,
  CAPABILITY.TRIGGER,
  CAPABILITY.DECIDE,
  CAPABILITY.DEVICE_READ,
  CAPABILITY.DEVICE_MANAGE,
  CAPABILITY.DEVICE_CREDENTIAL_WRITE,
  CAPABILITY.DEVICE_REQUEST,
];

/**
 * 算一个令牌的**有效能力**：`effective = declared(令牌第 4 列) ∩ ceiling(source)`。
 *
 * ⚠️ 与 host 侧同规则、同数据源（同一个 0600 文件）。第 4 列**缺省**时取整个 ceiling
 *    （host 的 `ApiTokenEntry.capabilities` 默认值就是这个）。
 */
export function effectiveCapabilities(source, declared) {
  const ceiling = CEILING[source];
  if (!ceiling) return { capabilities: [], unknownSource: true };
  if (declared === null) return { capabilities: ceiling.slice(), declared };
  const unknown = declared.filter((c) => !KNOWN_CAPABILITIES.includes(c));
  return { capabilities: declared.filter((c) => ceiling.includes(c)), declared, unknown };
}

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
        "令牌留在 OECM 生成的 0600 文件里，由宿主进程读取（§9.2）。" +
        `请删掉 ${offenders.join("/")}，改成 tokenFile: <那个 0600 文件的绝对路径>。`,
    );
  }

  const apiBase = String(config.apiBase ?? "").trim();
  if (apiBase === "") throw new SpikeConfigError("缺少 apiBase（OECM 只读 HTTP 面的基址，如 http://127.0.0.1:3921）");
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
    // ⚠️ 默认只允许回环：OECM 那条面本来就只监听 127.0.0.1；
    //    而把"代理读报告"指向任意主机，等于让它变成一个可被引流出去的动作。
    const host = parsed.hostname;
    const loopback = host === "127.0.0.1" || host === "::1" || host === "localhost";
    if (!loopback) {
      throw new SpikeConfigError(
        `apiBase 指向非回环主机（${host}）：OECM 的只读 HTTP 面只监听 127.0.0.1。` +
          "若确实需要跨机代理，请显式加 allowNonLoopback: true —— 并先想清楚那条面暴露给了谁。",
      );
    }
  }

  const tokenFile = String(config.tokenFile ?? "").trim();
  if (tokenFile === "") {
    throw new SpikeConfigError(
      "缺少 tokenFile（OECM 生成的令牌文件绝对路径，权限 0600）。" +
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
 * 从 OECM 的令牌文件里取**人**令牌（格式：`<令牌> <用户 id> <来源>`，来源 ∈ human/agent）。
 *
 * ⚠️ 只取 `human`：本面板是**人在看报告**。用 agent 令牌会让审计把"人看的"记成
 *    "Agent 读的"——而这条区分正是 host 侧那条令牌设计（来源绑在令牌上）的全部意义。
 */
export async function readToken(tokenFile) {
  return (await readCredential(tokenFile)).token;
}

/**
 * 读令牌文件的那一行，并把**这一行的身份与能力**一并解析出来。
 *
 * 令牌文件格式（host 的 `ApiTokenFile`，一行一条）：
 *   `<令牌> <用户 id> <来源 human|agent> [<能力,能力>]`
 *
 * ⚠️ 只取 `human` 那一行（沿用 t33 的裁决：本面板是**人在看报告**；用 agent 令牌会把审计
 *    里"人看的"记成"Agent 读的"）。⇒ 面板要显示「申请巡检」那种 agent 形态时，
 *    只能靠"把 human 令牌的第 4 列收窄成 inspection.request"来构造（见 README）。
 * ⚠️ 返回值里有令牌本体 ⇒ **只在宿主进程内传**，绝不进响应体/日志。
 */
export async function readCredential(tokenFile) {
  let text;
  try {
    text = await readFile(tokenFile, "utf8");
  } catch (e) {
    throw new SpikeConfigError(
      `读不到令牌文件 ${tokenFile}（${e.code ?? e.name}）。` +
        "它由 OECM 首次启动时生成（0600）——确认 OECM 起过一次、路径正确、当前用户可读。",
    );
  }
  for (const line of text.split("\n")) {
    if (line.startsWith("#") || line.trim() === "") continue;
    const parts = line.trim().split(/\s+/);
    if (parts.length >= 3 && parts[2] === "human") {
      const declared = parts.length >= 4 ? parts[3].split(",").map((s) => s.trim()).filter((s) => s !== "") : null;
      const eff = effectiveCapabilities(parts[2], declared);
      return {
        token: parts[0],
        userId: parts[1],
        source: parts[2],
        declared: declared === null ? CEILING[parts[2]].slice() : declared,
        capabilities: eff.capabilities,
        unknownCapabilities: eff.unknown ?? [],
      };
    }
  }
  throw new SpikeConfigError(`令牌文件 ${tokenFile} 里没有 human 那一行（格式：<令牌> <用户 id> human [<能力,能力>]）`);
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
 * ★ 按设备取报告（`?id=<deviceId>`）：契约名是 `id`，后端已按它实现 ⇒ 这里**一次请求、一条路径**。
 *   不带 `id` 时行为与以前**逐字不变**（最近收到的那份）。
 * ★ 带 `id` 而响应里的 `device` 不是那台 ⇒ 那是**后端的契约违约**，按 `UPSTREAM_ERROR` 报出来：
 *   既不许把别台设备的报告当成本台的，也不许悄悄退回"最近一份"（两者都会静默错人）。
 *
 * @param deps.deviceId 可选：只取这台设备的报告（宿主半边从浏览器 URL 的 `?id=` 读出）
 * @returns `{ status, body }`：`body.ok=true` 时带 `report`；否则带 `error{code,message,detail}`
 */
export async function fetchReport(config, deps = {}) {
  const readTokenFn = deps.readToken ?? readToken;
  const fetchFn = deps.fetch ?? globalThis.fetch;
  const deviceId = typeof deps.deviceId === "string" && deps.deviceId.trim() !== "" ? deps.deviceId.trim() : null;

  let token;
  try {
    token = await readTokenFn(config.tokenFile);
  } catch (e) {
    return envelope(503, ErrorCode.TOKEN_UNREADABLE, "取不到访问 OECM 的令牌", String(e.message ?? e));
  }

  // ★ 实时结论必须点名设备：没有设备的"结论"只能是别台的（或全局最近一份），那是**静默错人**。
  if (deviceId === null) {
    return envelope(400, "BAD_REQUEST", "缺少设备 id", "结论是这台设备当前数据的函数：请带 ?id=<设备 id>（宿主会转成 ?device=）。");
  }
  const url = config.apiBase + UPSTREAM_PATH + "?device=" + encodeURIComponent(deviceId);
  let response;
  try {
    response = await fetchFn(url, {
      headers: { authorization: `Bearer ${token}`, accept: "application/json" },
      signal: AbortSignal.timeout(config.timeoutMs),
    });
  } catch (e) {
    return envelope(
      502,
      ErrorCode.API_UNREACHABLE,
      `连不上 OECM 的只读 HTTP 面（${url}）`,
      `${e.name ?? "Error"}: ${e.message ?? e}。检查 OECM 是否在跑、端口与 apiBase 是否一致。`,
    );
  }
  const text = await response.text().catch(() => "");
  let parsed = null;
  try {
    parsed = text === "" ? null : JSON.parse(text);
  } catch (e) {
    parsed = null;
  }

  const status = response.status;
  if (status === 401 || status === 403) {
    return envelope(
      502,
      ErrorCode.AUTH_REJECTED,
      "OECM 拒绝了这次调用（令牌无效或来源不对）",
      `HTTP ${status}。令牌取自 ${config.tokenFile} 的 human 那一行；` +
        "若 OECM 重新生成过令牌文件，这里读到的可能是旧文件。",
    );
  }
  if (status === 404) {
    const upstreamError = parsed && typeof parsed.error === "string" ? parsed.error : "";
    // ⚠️ `no_report` 是**明确结论**（这台设备没有报告），不是"路由不存在" ⇒ 照抄上游那句话。
    if (upstreamError === "no_report") return noReportEnvelope(parsed);
    return envelope(
      404,
      ErrorCode.NO_REPORT,
      "OECM 那边还没有巡检报告",
      "本次 OECM 启动以来还没跑过巡检（报告只在内存里，重启后要重跑一次）。",
    );
  }
  // ★ 409 `missing_data`：这台设备还没取过数据 ⇒ 结论**给不出来**（不是失败）。
  //   面板把它当"空态"处理：引导去取数，而不是显示一份假报告或一个红色错误。
  if (status === 409 && parsed && parsed.error === "missing_data") {
    return {
      status: 200,
      body: {
        ok: false,
        error: {
          code: ErrorCode.NO_REPORT,
          message: "这台设备还没有取数：先在「分步巡检」里把 ①③④⑤ 跑一遍",
          detail: Array.isArray(parsed.missing) ? parsed.missing.join("、") : "",
        },
      },
    };
  }
  if (!response.ok) {
    return envelope(502, ErrorCode.UPSTREAM_ERROR, `OECM 返回了 HTTP ${status}`, text.slice(0, 500));
  }
  if (parsed === null) {
    return envelope(502, ErrorCode.UPSTREAM_ERROR, "OECM 的响应不是 JSON", text.slice(0, 200));
  }
  // ★ 按设备取：响应里的 `device` 必须就是请求的那台（响应缺这个字段时无法核对，照旧放行）。
  if (deviceId !== null && parsed.device !== undefined && String(parsed.device) !== deviceId) {
    return envelope(
      502,
      ErrorCode.UPSTREAM_ERROR,
      "OECM 返回的报告不是请求的那台设备",
      `请求 id=${deviceId}，响应里的 device=${String(parsed.device)}（查询参数被忽略了）。` +
        "这份报告不会被当成那台设备的报告。",
    );
  }
  return reportEnvelope(url, parsed);
}

/** 成功信封：`upstream` 是本次真正打过的那一条 URL。 */
function reportEnvelope(url, report) {
  return {
    status: 200,
    body: { ok: true, fetchedAt: new Date().toISOString(), upstream: url, report },
  };
}

/**
 * "这台设备还没有报告"：**照抄上游那句话**（它点明了是哪台设备、以及已知设备清单），
 * 只有提示语缺失时才用通用句。`code` 仍是既有的 `NO_REPORT`（不新造错误码）。
 */
function noReportEnvelope(parsed) {
  const message = parsed && typeof parsed.message === "string" && parsed.message.trim() !== ""
    ? parsed.message.trim()
    : "OECM 那边还没有巡检报告";
  return envelope(
    404,
    ErrorCode.NO_REPORT,
    message,
    "本次 OECM 启动以来还没跑过巡检（报告只在内存里，重启后要重跑一次）。",
  );
}

function envelope(status, code, message, detail) {
  return { status, body: { ok: false, error: { code, message, detail } } };
}

/**
 * 面板问"这个令牌能做什么" —— **不上游**，从令牌文件算（理由见 [CEILING] 的注释）。
 *
 * ⚠️ 响应里**没有令牌**、没有令牌文件内容，只有能力名与身份。
 * ⚠️ [capabilities] 只决定"显示哪个按钮"；动作能不能成，仍由 OECM 在那一刻用 403 回答。
 */
export async function capabilitiesEnvelope(config, deps = {}) {
  const readFn = deps.readCredential ?? readCredential;
  let cred;
  try {
    cred = await readFn(config.tokenFile);
  } catch (e) {
    return envelope(503, ErrorCode.TOKEN_UNREADABLE, "取不到访问 OECM 的令牌", String(e.message ?? e));
  }
  return {
    status: 200,
    body: {
      ok: true,
      source: cred.source,
      userId: cred.userId,
      capabilities: cred.capabilities,
      declared: cred.declared,
      unknownCapabilities: cred.unknownCapabilities,
      ceiling: CEILING[cred.source] ?? [],
      // 如实交代这条信息的**来源与边界**（面板上会原样显示这句）
      note:
        "能力取自令牌文件（服务器与插件读同一份）：effective = declared(第 4 列) ∩ ceiling(source)。" +
        "它只决定面板显示哪些按钮；能不能做，由 OECM 在动作那一刻判定。",
    },
  };
}

/**
 * 往 OECM 发一次**带 Bearer** 的调用（触发 / 申请 / 待批 / 批准 / 拒绝），
 * 并把结果归一化。**令牌只在宿主进程里**，绝不进响应体。
 *
 * @param spec `{ method, path, query?, body?, timeoutMs? }`（path 必须是 [ROUTES] 里那几个上游路径）
 *   ⚠️ `timeoutMs` 是**逐次覆盖**，缺省仍用 `config.timeoutMs`（默认 5000）。**只有"会去打设备"
 *      的路由才该覆盖它**：那些路由的耗时由设备的握手/认证决定，不是本进程能定的；
 *      而 5s 一到就掐，用户看到的是"连不上 OECM"（`API_UNREACHABLE`）——
 *      明明是"设备慢/口令被拒"，却把人指去查网络。覆盖值必须**有名有姓**地写清来由。
 * @returns `{ status, body }`；body 形如 `{ ok, upstreamStatus, from, response }`，
 *          `response` 是**上游原样的 JSON**（含它自己的错误码 / message / detail）——
 *          面板只转述，不重写。⚠️ 与 `fetchReport` 同一条纪律：错误必须可区分。
 */
export async function callUpstream(config, spec, deps = {}) {
  const readFn = deps.readCredential ?? readCredential;
  const fetchFn = deps.fetch ?? globalThis.fetch;

  let cred;
  try {
    cred = await readFn(config.tokenFile);
  } catch (e) {
    return envelope(503, ErrorCode.TOKEN_UNREADABLE, "取不到访问 OECM 的令牌", String(e.message ?? e));
  }

  const url = config.apiBase + spec.path + (spec.query ? "?" + spec.query : "");
  const headers = { authorization: `Bearer ${cred.token}`, accept: "application/json" };
  const init = { method: spec.method, headers, signal: AbortSignal.timeout(spec.timeoutMs ?? config.timeoutMs) };
  if (spec.body !== undefined) {
    headers["content-type"] = "application/json";
    init.body = JSON.stringify(spec.body);
  }

  let response;
  try {
    response = await fetchFn(url, init);
  } catch (e) {
    // 连不上 / 超时：与"鉴权被拒"必须分开（运维动作完全不同）
    return envelope(
      502,
      ErrorCode.API_UNREACHABLE,
      `连不上 OECM 的 HTTP 面（${url}）`,
      `${e.name ?? "Error"}: ${e.message ?? e}。检查 OECM 是否在跑、端口与 apiBase 是否一致。`,
    );
  }

  const text = await response.text().catch(() => "");
  let upstream = null;
  try {
    upstream = text === "" ? null : JSON.parse(text);
  } catch (e) {
    upstream = null;
  }
  if (upstream === null) {
    return envelope(
      502,
      ErrorCode.UPSTREAM_ERROR,
      `OECM 返回了 HTTP ${response.status}，且响应不是 JSON`,
      text.slice(0, 300),
    );
  }
  return {
    status: response.status,
    body: { ok: response.ok, upstreamStatus: response.status, from: url, response: upstream },
  };
}

/** Cordis 服务依赖：只用到 webServer（注册自己的路由）。 */
export const inject = ["webServer"];

/** OECM 侧的上游路径（**逐条对照**权威表：`InspectionApprovalRoutes.ROUTES` + 触发路由）。 */
/** 本地路由 → 上游路径的对照表（t89 的契约网要 import 它来比对后端声明）。 */
export const UPSTREAM = {
  REPORT: UPSTREAM_PATH,
  TRIGGERS: "/api/inspection/triggers",
  REQUESTS: "/api/inspection/requests",
  APPROVE: "/api/inspection/requests/approve",
  REJECT: "/api/inspection/requests/reject",
  // ★ t75（设计文 §6.2 端点总表逐条对照）
  DEVICES: "/api/devices",
  DEVICE_PROBE: "/api/devices/trust/probe",
  DEVICE_PROBE_HOST: "/api/devices/trust/probe-host",
  DEVICE_CONFIRM: "/api/devices/trust/confirm",
  DEVICE_UNTRUST: "/api/devices/trust",
  DEVICE_CREDENTIALS: "/api/devices/credentials",
  /** ★ 凭据连接测试（`POST`；**只验证、不落库**）。 */
  DEVICE_CREDENTIAL_TEST: "/api/devices/credentials/test",
  /** ★ 凭据无状态测试（`POST`；设备还不存在，报文是 host/port）。 */
  DEVICE_CREDENTIAL_TEST_HOST: "/api/devices/credentials/test-host",
  DEVICE_REQUESTS: "/api/device-requests",
  DEVICE_APPROVE: "/api/device-requests/approve",
  DEVICE_REJECT: "/api/device-requests/reject",
  DEVICE_EXECUTE: "/api/device-requests/execute",
  PROGRESS: "/api/inspection/progress",
  /** ★ 交叉连接（`GET`，`?id=`；**现读设备**，见 [CROSS_LINKS_TIMEOUT_MS]）。 */
  DEVICE_CROSS_LINKS: "/api/devices/cross-links",
  /** ★ 分步巡检（无会话）：设备 id + step 走查询串。 */
  INSPECTION_STEPS: "/api/inspection/steps",
  /** ★ OXC 组网交叉视图只读缓存（无查询参数）。 */
  TOPOLOGY_VIEW: "/api/network/topology/view",
  /** ★ 手动触发组网视图刷新（只读刷新；请求体固定 `{}`）。 */
  TOPOLOGY_REFRESH: "/api/network/topology/refresh",
};

/**
 * ★★ 凭据**连接测试**这条路由的预算（毫秒）—— 与 `config.timeoutMs`（默认 5000）**分开**。
 *
 * ⚠️ 为什么必须分开：这条路由**真的去打设备**，而设备不是本进程能定的。后端
 *    `RealCredentialValidator` 给**每一步** 10s（TCP/SSH 建连 → KEX → 口令认证 → 开
 *    `netconf` subsystem），一次测试是这四步串起来 ⇒ 最坏情况远超 5s。
 *    5s 一到就掐，用户看到的是代理超时（`API_UNREACHABLE`）**而不是那四类判定** ——
 *    于是"口令错/被中间人挡下"被读成"网络不通"，而这两件事的正确动作完全不同。
 * ⚠️ 这个数只表示**本进程愿意等多久**，不表示设备一定会在 20s 内答复；
 *    真超时了也仍然报 `API_UNREACHABLE`（如实说"没测成"，不猜原因）。
 */
export const CREDENTIAL_TEST_TIMEOUT_MS = 20000;

/**
 * ★★ 交叉连接这条路由的等待预算（毫秒）—— 与 `config.timeoutMs`（默认 5000）**分开**。
 *
 * ⚠️ 为什么：这条路由是**现读设备**（一次 NETCONF 会话 + 一个 `links` RPC），
 *    后端自己给了 30s 上限（`DeviceCrossLinksRoutes.DEFAULT_READ_TIMEOUT_MS`）。
 *    代理若只等 5s，用户看到的是**代理超时**（`API_UNREACHABLE`）而不是后端那句
 *    "取不到 ≠ 没有交叉"（`cross_links_unavailable`）—— 后者才是有稳定 code 的结论。
 * ⚠️ 必须**大于**后端的上限，否则后端的 502 永远来不到浏览器
 *    （`test/cross-links.test.mjs` 会读后端那个常量来钉这一条，后端调大就会红）。
 * ⚠️ 超时仍然如实报 `API_UNREACHABLE`（"没读到"），不猜设备有没有交叉。
 */
export const CROSS_LINKS_TIMEOUT_MS = 35000;

/**
 * ★★ 分步巡检**单步执行**的等待预算（毫秒）。
 *
 * ⚠️ 单步是**同步执行**（后端 `POST /api/inspection/runs/steps` 等这一步做完才回）：
 *    `components` 在真机上是 4~6 秒、且要扫全部端口；默认 5s 会把第一步掐成"网络不通"。
 *    取 120s：比真机最长单步（十几次握手 + 取数）还留足余量，又不至于让用户以为界面卡死
 *    （真卡死由后端自己判，不靠代理超时）。
 */
export const RUN_STEP_TIMEOUT_MS = 120000;

/**
 * ★★ 哨兵步（`step=sentry`）的等待预算（毫秒）= **300s**。
 *
 * ⚠️ 真机实测（2026-10-28）：这一步要**写设备并等 272 口跑完**，实测 **60s**；
 *    其它步 1s 内。用 120s 会在设备稍慢时把代理等到超时，而后端**还在跑**——
 *    用户看到"网络不通"，重启浏览器发现那一步其实成了。余量给到 5 倍。
 */
export const RUN_SENTRY_STEP_TIMEOUT_MS = 300000;

/**
 * 读一个 JSON 请求体（有上限；超限 / 不是 JSON ⇒ 明确拒绝，不静默当空对象）。
 *
 * ⚠️ 这条路由**不是**自带保护的（见文件头）：能打开 DSH 页面的人都能打它。
 *    故体积上限是必须的 —— 否则它是一条免费的放大器。
 */
async function readJsonBody(req, maxBytes = 8 * 1024) {
  const chunks = [];
  let size = 0;
  for await (const chunk of req) {
    size += chunk.length;
    if (size > maxBytes) return { tooLarge: true };
    chunks.push(chunk);
  }
  const text = Buffer.concat(chunks).toString("utf8").trim();
  if (text === "") return { value: {} };
  try {
    return { value: JSON.parse(text) };
  } catch (e) {
    return { badJson: true };
  }
}

/**
 * 读浏览器请求 URL 里的一个查询参数（只读我们自己的同源路由）。
 *
 * ⚠️ 宿主侧只**按名字取**需要的参数，不把整条查询串原样转给上游（见设计文 §6.1 的
 *    "不把任意查询串转给上游"）。返回值已解码；没有/空串 ⇒ null。
 */
function queryParamOf(req, name) {
  const raw = String((req && req.url) || "");
  const at = raw.indexOf("?");
  if (at < 0) return null;
  const value = new URLSearchParams(raw.slice(at + 1)).get(name);
  if (value === null) return null;
  const trimmed = value.trim();
  return trimmed === "" ? null : trimmed;
}

/**
 * Cordis 插件体。`config` 就是 profile patch 那一行的 `config` 段。
 *
 * ⚠️ 配置非法 ⇒ 这里**抛**：插件起不来（DSH 会报出来）。
 *    绝不"起来了但读不到令牌"——那种形态在面板上看起来像"报告是空的"。
 *
 * ★ 令牌纪律（t33 立、本笔沿用）：**浏览器只打本插件的同源路由**，每条路由都在宿主侧
 *   现读令牌文件、现拼 `Bearer` ⇒ 令牌不进浏览器、不进响应体、不进日志。
 */
export function apply(ctx, config) {
  const cfg = readConfig(config);

  /** 注册一条"同源、无令牌"的 JSON 路由（令牌只在下面的 handle 里出现）。 */
  const registerJson = (path, label, allow, handle) =>
    ctx.effect(
      () =>
        ctx.webServer.register({
          kind: "exact",
          path,
          handler: async (req, res) => {
            const send = (status, body) => {
              const payload = JSON.stringify(body);
              res.writeHead(status, {
                "content-type": "application/json; charset=utf-8",
                "cache-control": "no-store",
                "content-length": Buffer.byteLength(payload),
              });
              res.end(req.method === "HEAD" ? undefined : payload);
            };
            if (!allow.includes(req.method)) {
              res.writeHead(405, {
                "content-type": "application/json; charset=utf-8",
                allow: allow.join(", "),
              });
              res.end(JSON.stringify({ ok: false, error: { code: "METHOD_NOT_ALLOWED", message: "只提供 " + allow.join("/") } }));
              return;
            }
            try {
              const { status, body } = await handle(req);
              send(status, body);
            } catch (e) {
              // 宿主侧自己的异常：**不把细节漏出去**（可能是路径/令牌相关），但要可区分
              send(500, { ok: false, error: { code: "HOST_ERROR", message: "宿主侧处理失败", detail: String(e.message ?? e).slice(0, 200) } });
            }
          },
        }),
      label,
    );

  // ① 报告（转发浏览器的 `?id=<deviceId>` —— 按设备取报告；理由见 [fetchReport] 的文件头）
  registerJson(ROUTES.REPORT, "oecm-dsh-spike: inspection-report proxy", ["GET", "HEAD"], (req) =>
    fetchReport(cfg, { deviceId: queryParamOf(req, "id") }));

  // ② 能力（不上游：从令牌文件算，见 CEILING 的注释）
  registerJson(ROUTES.CAPABILITIES, "oecm-dsh-spike: capabilities", ["GET", "HEAD"], () => capabilitiesEnvelope(cfg));

  // ③ 直接触发巡检（打设备；上游会按 inspection.trigger 判能力）
  registerJson(ROUTES.TRIGGER, "oecm-dsh-spike: inspection trigger proxy", ["POST"], async (req) => {
    const body = await readJsonBody(req);
    if (body.tooLarge) return { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体过大" } } };
    if (body.badJson) return { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体不是 JSON" } } };
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.TRIGGERS, body: body.value });
  });

  // ④ 发起申请（上游按 inspection.request 判能力）
  registerJson(ROUTES.REQUEST, "oecm-dsh-spike: inspection request proxy", ["POST"], async (req) => {
    const body = await readJsonBody(req);
    if (body.tooLarge) return { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体过大" } } };
    if (body.badJson) return { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体不是 JSON" } } };
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.REQUESTS, body: body.value });
  });

  // ⑤ 列待批 / 单条（只透传 id —— 不把任意查询串转给上游）
  registerJson(ROUTES.REQUESTS, "oecm-dsh-spike: inspection requests proxy", ["GET", "HEAD"], (req) => {
    const raw = String(req.url ?? "");
    const q = raw.includes("?") ? raw.slice(raw.indexOf("?") + 1) : "";
    const id = new URLSearchParams(q).get("id");
    return callUpstream(cfg, {
      method: "GET",
      path: UPSTREAM.REQUESTS,
      query: id ? "id=" + encodeURIComponent(id) : undefined,
    });
  });

  // ⑥ 批准（body 里的 digest **由浏览器原样带回来**，见 client.js 的防盲签注释）
  registerJson(ROUTES.APPROVE, "oecm-dsh-spike: approval proxy", ["POST"], async (req) => {
    const body = await readJsonBody(req);
    if (body.tooLarge) return { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体过大" } } };
    if (body.badJson) return { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体不是 JSON" } } };
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.APPROVE, body: body.value });
  });

  // ⑦ 拒绝
  registerJson(ROUTES.REJECT, "oecm-dsh-spike: rejection proxy", ["POST"], async (req) => {
    const body = await readJsonBody(req);
    if (body.tooLarge) return { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体过大" } } };
    if (body.badJson) return { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体不是 JSON" } } };
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.REJECT, body: body.value });
  });

  // ==========================================================================
  // ★★ t75：设备管理面（设计文 §5.4 路由→能力表 / §6.2 端点总表，逐条对照）
  //
  // ⚠️ 这些路由**都**走宿主半边代理：浏览器不带令牌，也**不带口令** ——
  //    口令只在 `POST /oecm/devices/credentials`（或设备变更申请）那一条里作为**请求体**
  //    经过本进程；本进程**不回显、不进日志、不写进任何响应体**（上游按契约也只回长度）。
  // ==========================================================================

  /** 读查询串里的某个参数并**原样**透传（`{x}` 路径参数做不到，见设计文 §6.1）。 */
  const queryOf = (req, name) => {
    const raw = String(req.url ?? "");
    const q = raw.includes("?") ? raw.slice(raw.indexOf("?") + 1) : "";
    const v = new URLSearchParams(q).get(name);
    return v ? name + "=" + encodeURIComponent(v) : undefined;
  };

  /** 读 `?id=`（读/删类都走查询串；`{id}` 路径参数做不到，见设计文 §6.1）。 */
  const idQueryOf = (req) => {
    const raw = String(req.url ?? "");
    const q = raw.includes("?") ? raw.slice(raw.indexOf("?") + 1) : "";
    const id = new URLSearchParams(q).get("id");
    return id ? "id=" + encodeURIComponent(id) : undefined;
  };

  /** 读 JSON 体并统一处理两种坏形状（三个写类路由共用）。 */
  const bodyOrError = async (req) => {
    const body = await readJsonBody(req);
    if (body.tooLarge) return { error: { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体过大" } } } };
    if (body.badJson) return { error: { status: 400, body: { ok: false, error: { code: "BAD_REQUEST", message: "请求体不是 JSON" } } } };
    return { value: body.value };
  };

  // ⑧ 设备表：GET=列表 / POST=加设备 / DELETE=删设备（`?id=`）
  //    ⚠️ **一条路径只能注册一次**（DSH 的路由是精确匹配、按路径分发）⇒ 三种方法写在同一个
  //       handler 里按 `req.method` 分派；分成两次 `register` 会在启动时撞车。
  registerJson(ROUTES.DEVICES, "oecm-dsh-spike: devices proxy", ["GET", "HEAD", "POST", "DELETE"], async (req) => {
    if (req.method === "GET" || req.method === "HEAD") {
      return callUpstream(cfg, { method: "GET", path: UPSTREAM.DEVICES });
    }
    if (req.method === "DELETE") {
      // 删设备：连带凭据；配置设备 ⇒ 上游 409 device_from_config（面板原样显示原因）
      return callUpstream(cfg, { method: "DELETE", path: UPSTREAM.DEVICES, query: idQueryOf(req) });
    }
    const b = await bodyOrError(req);
    if (b.error) return b.error;
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.DEVICES, body: b.value });
  });

  // ⑩ 取指纹（**只握手、不发凭据**；t73 的 HostKeyProbe）
  registerJson(ROUTES.DEVICE_PROBE, "oecm-dsh-spike: host-key probe proxy", ["POST"], async (req) => {
    const b = await bodyOrError(req);
    if (b.error) return b.error;
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.DEVICE_PROBE, body: b.value });
  });

  // ⑩b ★ 无状态取指纹（设备**还不存在**）：报文是 host/port，上游不读不写设备表。
  //     加设备向导"最后一步才建设备"靠它 —— 没有它，向导一开始就得建一台 PENDING_TRUST 残骸。
  registerJson(ROUTES.DEVICE_PROBE_HOST, "oecm-dsh-spike: stateless host-key probe proxy", ["POST"], async (req) => {
    const b = await bodyOrError(req);
    if (b.error) return b.error;
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.DEVICE_PROBE_HOST, body: b.value });
  });

  // ⑪ 确认指纹（必须回传界面展示过的那一个 —— 与 t65 的 digest 同一条防盲签理由）
  registerJson(ROUTES.DEVICE_CONFIRM, "oecm-dsh-spike: trust confirm proxy", ["POST"], async (req) => {
    const b = await bodyOrError(req);
    if (b.error) return b.error;
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.DEVICE_CONFIRM, body: b.value });
  });

  // ⑫ 撤销信任（回到 PENDING_TRUST；不删设备、不删凭据）
  registerJson(ROUTES.DEVICE_UNTRUST, "oecm-dsh-spike: trust revoke proxy", ["DELETE"], (req) =>
    callUpstream(cfg, { method: "DELETE", path: UPSTREAM.DEVICE_UNTRUST, query: idQueryOf(req) }));

  // ⑬ 写/覆盖凭据（★ 口令只经过这里；本进程不回显、不打日志）
  registerJson(ROUTES.DEVICE_CREDENTIALS, "oecm-dsh-spike: credentials proxy", ["POST"], async (req) => {
    const b = await bodyOrError(req);
    if (b.error) return b.error;
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.DEVICE_CREDENTIALS, body: b.value });
  });

  // ⑬b 凭据**连接测试**（上游 `POST /api/devices/credentials/test`）：
  //    ★ 这条路由**绝不落库** —— 它把请求原样转给上游那条"只验证、不写"的路由，
  //      本进程既不写任何存储、也不把凭据写进任何响应体或日志；
  //      回给浏览器的只有上游的判定（200 的长度，或 422 的 code + 一句人话）。
  //    ⚠️ 它**不回显口令**：这一点与写入那条路由同一条纪律（上游按契约也只回长度）。
  //    ★ 预算用 CREDENTIAL_TEST_TIMEOUT_MS（设备量级），**不是** config.timeoutMs ——
  //      理由见那个常量的注释（后端逐步 10s，一次测试串四步；5s 会把它掐成"连不上"）。
  registerJson(ROUTES.DEVICE_CREDENTIAL_TEST, "oecm-dsh-spike: credential test proxy", ["POST"], async (req) => {
    const b = await bodyOrError(req);
    if (b.error) return b.error;
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.DEVICE_CREDENTIAL_TEST, body: b.value, timeoutMs: CREDENTIAL_TEST_TIMEOUT_MS });
  });

  // ⑬c ★ 凭据**无状态**测试（设备**还不存在**）：报文是 host/port + 凭据，不碰设备表。
  //     加设备向导"创建之前先测凭据"靠它 —— 否则测试那条路由要求设备已在表里，
  //     而新流程又要求"最后一步才建设备"，两者会把向导卡死。
  //     ⚠️ 与 ⑬b 同一条口令纪律：只转发、不回显、不落库；预算同样用设备量级。
  registerJson(ROUTES.DEVICE_CREDENTIAL_TEST_HOST, "oecm-dsh-spike: stateless credential test proxy", ["POST"], async (req) => {
    const b = await bodyOrError(req);
    if (b.error) return b.error;
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.DEVICE_CREDENTIAL_TEST_HOST, body: b.value, timeoutMs: CREDENTIAL_TEST_TIMEOUT_MS });
  });

  // ⑭ 设备变更申请：列表 / 单条（人）/ 发起（Agent 或人）
  registerJson(ROUTES.DEVICE_REQUESTS, "oecm-dsh-spike: device-requests proxy", ["GET", "HEAD", "POST"], async (req) => {
    if (req.method === "GET" || req.method === "HEAD") {
      return callUpstream(cfg, { method: "GET", path: UPSTREAM.DEVICE_REQUESTS, query: idQueryOf(req) });
    }
    const b = await bodyOrError(req);
    if (b.error) return b.error;
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.DEVICE_REQUESTS, body: b.value });
  });

  // ⑯ 巡检进度（`?device=` 纯读透传；**不做长轮询、不 sleep、不 hold 连接** ——
  //    后端那条路由是"一次调用=一次快照读"，轮询间隔由前端定）
  registerJson(ROUTES.PROGRESS, "oecm-dsh-spike: progress proxy", ["GET", "HEAD"], (req) =>
    callUpstream(cfg, { method: "GET", path: UPSTREAM.PROGRESS, query: queryOf(req, "device") }));

  // ⑰ 交叉连接（`?id=` 纯读透传；**这条真的会现读设备** ⇒ 用它自己的等待预算）
  //    ⚠️ 不轮询：后端那条路由是"打开页面读一次"的语义（每次一条会话），
  //       面板只在挂载/用户点「重新读取」时打它。
  registerJson(ROUTES.CROSS_LINKS, "oecm-dsh-spike: device cross-links proxy", ["GET", "HEAD"], (req) =>
    callUpstream(cfg, {
      method: "GET",
      path: UPSTREAM.DEVICE_CROSS_LINKS,
      query: queryOf(req, "id"),
      timeoutMs: CROSS_LINKS_TIMEOUT_MS,
    }));

  // ⑰b OXC 组网交叉视图（**只读缓存**，无查询参数）：固定上游路径，不转发任何查询串。
  //     ⚠️ 浏览器不直接连设备，也不持令牌；这条 GET 只读后端缓存，不触发 NETCONF。
  registerJson(ROUTES.TOPOLOGY_VIEW, "oecm-dsh-spike: network topology view proxy", ["GET", "HEAD"], () =>
    callUpstream(cfg, { method: "GET", path: UPSTREAM.TOPOLOGY_VIEW }));

  // ⑰c 手动刷新组网视图：固定上游路径与空对象请求体 `{}`；拒绝任何额外字段，
  //     不允许借这条代理传入任意地址、查询串或设备命令。
  registerJson(ROUTES.TOPOLOGY_REFRESH, "oecm-dsh-spike: network topology refresh proxy", ["POST"], async (req) => {
    const b = await bodyOrError(req);
    if (b.error) return b.error;
    const v = b.value;
    if (v === null || typeof v !== "object" || Array.isArray(v) || Object.keys(v).length > 0) {
      return {
        status: 400,
        body: { ok: false, error: { code: "BAD_REQUEST", message: "组网刷新请求体只接受空对象 {}" } },
      };
    }
    return callUpstream(cfg, { method: "POST", path: UPSTREAM.TOPOLOGY_REFRESH, body: {} });
  });

  // ⑲ 分步巡检（无会话）：`?device=` + `?step=`
  //     GET 看当前数据（立刻返回）/ POST 跑一步（要等设备）/ DELETE 清当前数据。
  registerJson(ROUTES.INSPECTION_STEPS, "oecm-dsh-spike: inspection steps proxy", ["POST", "GET", "DELETE"], (req) => {
    const parts = [queryOf(req, "device"), queryOf(req, "step")].filter(function (x) { return x !== undefined; });
    const query = parts.length === 0 ? undefined : parts.join("&");
    if (req.method !== "POST") {
      return callUpstream(cfg, { method: req.method, path: UPSTREAM.INSPECTION_STEPS, query: query });
    }
    // ⚠️ 哨兵步要等设备跑完（实测 60s）⇒ 单独一档 300s；其余步 120s
    const isSentry = String(req.url ?? "").indexOf("step=sentry") >= 0;
    return callUpstream(cfg, {
      method: "POST",
      path: UPSTREAM.INSPECTION_STEPS,
      query: query,
      timeoutMs: isSentry ? RUN_SENTRY_STEP_TIMEOUT_MS : RUN_STEP_TIMEOUT_MS,
    });
  });

  // ⑮ 批准 / 拒绝设备变更申请（只有人能；覆盖凭据还要回挑战 `confirm=<deviceId>`）
  for (const spec of [
    [ROUTES.DEVICE_APPROVE, UPSTREAM.DEVICE_APPROVE, "device-approve proxy"],
    [ROUTES.DEVICE_REJECT, UPSTREAM.DEVICE_REJECT, "device-reject proxy"],
    // ★ t78：执行（申请人领票）—— 口令在这条路由上才提交（见 app 侧 DeviceChangeRequestRoutes 的文件头）
    [ROUTES.DEVICE_EXECUTE, UPSTREAM.DEVICE_EXECUTE, "device-execute proxy"],
  ]) {
    registerJson(spec[0], "oecm-dsh-spike: " + spec[2], ["POST"], async (req) => {
      const b = await bodyOrError(req);
      if (b.error) return b.error;
      return callUpstream(cfg, { method: "POST", path: spec[1], body: b.value });
    });
  }

  // ⚠️ 只打印**路径**，绝不打印令牌或令牌文件内容（§9.2）
  ctx.logger?.info?.(
    `oecm-dsh-spike: 代理已就绪 ${Object.values(ROUTES).join(" / ")} → ${cfg.apiBase}` +
      `（报告 ${UPSTREAM_PATH}；令牌来自 ${cfg.tokenFile}，不回显）`,
  );
}
