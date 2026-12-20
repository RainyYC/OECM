/*
 * OECM — app
 * 只读路由：`GET /api/devices/cross-links?id=<设备id>` —— 一台设备的**交叉连接**
 *
 * ============================================================================
 * 【为什么这条路由存在：面板「交叉管理」页终于有了数据源】
 *
 *   该页当初被删掉的原因**不是设计**，而是**没有数据源**：`plugin-checkitem` 里没有
 *   交叉检查项，设备的 `links` 集合也从未被任何只读路由读出来过 —— 页面上无话可说。
 *   而巡检引擎**本来就在取**这份数据（`SnapshotStep.CROSS_LINKS`，华为私有命名空间
 *   `urn:huawei:params:xml:ns:yang:oxc-cross`），只是它只被检查项消费、没有对外暴露。
 *   本路由把那**同一份**数据暴露出去（取数实现不新增一行：见下面「复用既有取数路径」一段）。
 *
 * ============================================================================
 * 【决定：现读设备（而不是"用最近一次巡检的快照"）—— 取舍写在这里】
 *
 *   · 快照路线的代价不是"慢一点"，而是**要么新增状态、要么语义不清**：
 *     `ReportHub` 只存**报告**、不存快照 ⇒ 要用快照就得再加一个"每台设备最近一份快照"的
 *     存放点，并自己承担"什么时候过期、重启后怎么办、设备删了残留怎么办"。
 *     更关键的是：交叉是**会变**的（增删交叉是运维的日常动作）。一份来自上次巡检的
 *     交叉表在「交叉管理」页上会被读成"现在就是这样"，而那正是本页最容易做错的事。
 *   · 现读的代价是**每次请求开一次会话**（一次 RPC，见下），换来的是"这份数据就是
 *     此刻设备说的那样"，且响应里带 `takenAt` 说清是什么时候读的。
 *   ⇒ 选现读：**不新增任何状态**，也不给"过期数据冒充现状"留口子。
 *
 *   ⚠️ 为了不让"现读"变成"慢"：只发**一个** RPC（`links`），**不**走 `load` 的四次取数
 *      （`components` 真机实测 ~652KB / ~4.6s，为一页交叉表拉它没有道理）。
 *      取数实现是 engine 的 `NetconfSnapshotLoader.loadCrossLinks` —— 与巡检**同一个**
 *      filter 模板、同一个解析器、同一份"取不到"的异常语义（见下）。
 *
 *   ⚠️ 已知限制（不粉饰）：本路由**没有**单飞/限流/缓存 —— 并发两次请求就是两次会话。
 *      巡检那条路也不经会话仲裁器（`buildTransport` 自己建链），本路由与它同形。
 *      ⇒ 面板**不要**高频轮询本路由：它是"用户打开交叉管理页时读一次"的语义。
 *
 * ============================================================================
 * 【能力：`device.read`（不是 `inspection.read`）—— 理由】
 *
 *   这条路由读的是**设备此刻的交叉状态**，不是任何巡检产物：它不碰 `ReportHub`、
 *   不碰检查项、响应里没有一个字段来自报告。`ApiCapability` 里 `device.read` 的定义
 *   就是"列设备/看单台" ⇒ "看这台设备的交叉连接"属于它。
 *
 *   ⚠️ 反过来若挂 `inspection.read`：那会让"只能看报告"的令牌获得**打开设备会话**的能力
 *      （本路由真的要建链），而"看报告"与"打设备"是本系统一直在分开的两件事
 *      （参见 `InspectionProgressRoutes` 的"能看进度"与"能发起巡检"）。
 *      ⚠️ 今天两者的 source ceiling 都含对方，故行为无差别；但把要求**写下来**之后，
 *      将来收窄某个令牌时，这条不会悄悄变成"能读报告就能打设备"。
 *
 * ============================================================================
 * 【状态码：三种"没数据"必须互相分得开】
 *
 *   404 `no_device`               —— 设备不在纳管表里（或 id 打错；两者刻意不区分）
 *   409 `trust_not_confirmed`     —— 在表里但信任锚没确认（不是 404：持有人看得到它）
 *   502 `cross_links_unavailable` —— 取数失败（RPC/解析）。**不是** 200 + 空表：
 *                                   空表是"这台设备没有交叉"这个断言，没有证据不能做。
 *   200 + `count:0`               —— 设备明确回答"没有交叉"（`links` 容器缺席/为空，
 *                                   §4.5 已实测闭合）⇒ 这是**事实**，照实给。
 *
 *   ★ 一句话：**"没有交叉"与"取不到交叉"是两件事**，前者是判据依据，后者只能报错。
 *     把它们合并成同一个 200 空表，是所有交叉口被当成空闲口的起点。
 *
 * ============================================================================
 * 【响应里只有后端字段 —— 不推导、不算健康度】
 *
 *   每个 `links[i]` 的字段**逐一对应** `CrossLink` 的字段（模型是唯一事实来源）。
 *   ⚠️ 缺失叶落成 JSON `null` 而**不是** `LINK_DOWN`/`0`：`srcDstState` 读不到 ≠ 链路断了
 *      （把 absent 解析成 DOWN 会让 ONE_WAY 业务全量误报 —— 那是本仓最贵的一条教训）。
 *      `missingPaths` 一并给出，让"这个值没返回"与"这个值就是 null"在响应里**分得开**。
 *   本路由**不**给"交叉是否正常 / 有几个异常 / 健康度"—— 判定属于检查项与判据配置。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.engine.CrossLinksReading
import com.oecm.engine.CrossLinksUnavailableException
import com.oecm.engine.NetconfSnapshotLoader
import com.oecm.engine.SnapshotStep
import com.oecm.host.audit.AuditLog
import com.oecm.host.device.DeviceProfile
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.host.web.AccessPolicy
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.WebHandler
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.transport.NetconfTransport
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Clock

object DeviceCrossLinksRoutes {
    /** `GET`：一台设备的交叉连接（只读）。 */
    const val PATH_DEVICE_CROSS_LINKS: String = "/api/devices/cross-links"

    /**
     * 查询参数：设备 id。
     *
     * ⚠️ 为什么是查询串而不是 `/{id}/cross-links`：`WebServer.register` 是**精确匹配、
     *    无通配**（与审批路由同一处取舍），为路径好看加一层通配匹配 = 新增一层攻击面。
     *    名字用 `id`：与 `DELETE /api/devices?id=`（同族资源）同一个词。
     */
    const val QUERY_ID: String = "id"

    /** 审计动作名（动作级那一条；HTTP 面另有一条 `http.get`，见 [HttpActionAudit]）。 */
    internal const val ACTION_READ: String = "device.cross_links.read"

    /** 本路由声明的路径（与既有两个 `ROUTES` 表同形）。 */
    val ROUTES: List<Pair<String, String>> = listOf("GET" to PATH_DEVICE_CROSS_LINKS)

    /**
     * 一次读数的**上限**（毫秒）。
     *
     * ⚠️ 为什么必须有它：本路由跑在 HTTP 工作线程上（`HttpApiServer` 默认 4 条），
     *    而传输层自己的**空闲超时是 300 秒**（那是给巡检的长取数用的）。
     *    一台"TCP 通、NETCONF 不回"的设备会让一个 GET 占住一条工作线程 5 分钟；
     *    四条这样的请求就把整个只读面（报告/进度/总览）一起堵死 ——
     *    而"设备卡住"正是运维最需要打开面板的时候。
     *    ⇒ 本路由自己给一个上限，**不沿用**传输层为长取数设的空闲超时。
     * ⚠️ 超时 = **结果未知** = "取不到"（与 RPC 失败同一处置：不给空表）。
     *    30 秒足够一次 links 取数（真机 links 远小于 components 的 ~652KB / ~4.6s）。
     */
    const val DEFAULT_READ_TIMEOUT_MS: Long = 30_000

    private val log: Log = Logs.logger("app.device-cross-links")

    internal fun register(
        server: WebServer,
        config: AppConfig,
        /** 运行期目录（含动态设备）—— 与触发/总览**同一个**来源。 */
        catalog: () -> DeviceCatalog,
        /** 凭据引用的取值环境（与 CLI / 触发路由同源）。 */
        env: Map<String, String>,
        clock: Clock,
        /** 审计出口（与 `AppRuntime.audit` **同一个实例**，由装配处传）。 */
        audit: AuditLog,
        /**
         * 建传输。默认 = 真实 SSH 传输（与 `check run` **同一个** `buildTransport`）。
         *
         * ⚠️ 可注入的唯一理由是测试：真设备/假设备都得能替换。
         *    生产装配**不传**它（与 `AssemblyOverrides` 里那些注入点同一纪律）。
         */
        transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport =
            { profile, credential, policy -> CheckRunCommand.buildTransport(profile, credential, policy) },
        /** 读数上限（见 [DEFAULT_READ_TIMEOUT_MS]）；测试传小值以验证超时那条路。 */
        readTimeoutMillis: Long = DEFAULT_READ_TIMEOUT_MS,
    ): WebServer {
        val handler =
            WebHandler { request ->
                handle(request, config, catalog(), env, clock, audit, transportFactory, readTimeoutMillis)
            }
        server.register("GET", PATH_DEVICE_CROSS_LINKS, AccessPolicy.fixed(ApiCapability.DEVICE_READ), handler)
        return server
    }

    // ========================================================================
    // handler
    // ========================================================================

    internal fun handle(
        request: WebRequest,
        config: AppConfig,
        catalog: DeviceCatalog,
        env: Map<String, String>,
        clock: Clock,
        audit: AuditLog,
        transportFactory: (DeviceProfile, DeviceCredential, HostKeyPolicy) -> NetconfTransport,
        readTimeoutMillis: Long = DEFAULT_READ_TIMEOUT_MS,
    ): WebResponse {
        val caller = request.caller

        // ---- ① 能力（403，先于 400/404：能力不够时连"这台设备在不在表里"都不该告诉他）----
        if (ApiCapability.DEVICE_READ !in caller.capabilities) {
            return WebResponse(
                403,
                InspectionTriggerRoutes.jsonBody(
                    "missing_capability",
                    "该令牌没有 ${ApiCapability.DEVICE_READ.wire} 能力（读设备数据是读面）",
                    "required" to ApiCapability.DEVICE_READ.wire,
                    "source" to caller.source.wire,
                ),
            )
        }

        // ---- ② 参数（400）----
        val id = request.query[QUERY_ID]?.trim().orEmpty()
        if (id.isEmpty()) {
            return WebResponse.error(400, "bad_request", "缺少查询参数 $QUERY_ID")
        }
        if (id.any { it.isISOControl() }) {
            return WebResponse.error(400, "bad_request", "$QUERY_ID 含控制字符")
        }

        // ---- ③ 准入（与巡检**同一条**闸：档案 → 信任锚 → 凭据）----
        // ⚠️ 不是"另写一份判定"：`InspectionPreflight` 就是触发/审批路由用的那一份，
        //    而它把 `DeviceRegistry.decide` 的结论**原样带出**（`PreflightResult.Ok`）
        //    ⇒ 建传输要的（档案 + 凭据 + 信任锚）来自同一次判定，不会出现两次判定不一致。
        val allowed =
            when (val pre = InspectionPreflight.check(config, id, env, catalog)) {
                is PreflightResult.Ok -> pre.allowed
                is PreflightResult.UnknownDevice -> {
                    HttpActionAudit.append(
                        audit,
                        clock,
                        caller,
                        ACTION_READ,
                        "failed:no_device",
                        "device" to id,
                    )
                    return WebResponse.error(
                        404,
                        "no_device",
                        "设备不在纳管名单里（不在设备表，或 id 打错）——两者刻意不区分，避免泄露设备存在性",
                    )
                }
                is PreflightResult.NotTrusted -> {
                    HttpActionAudit.append(
                        audit,
                        clock,
                        caller,
                        ACTION_READ,
                        "failed:trust_not_confirmed",
                        "device" to id,
                    )
                    return WebResponse(
                        409,
                        InspectionTriggerRoutes.jsonBody(
                            "trust_not_confirmed",
                            "该设备的信任锚还没确认：先探测指纹并与设备控制台核对，再确认信任（PENDING_TRUST）。" +
                                "⚠️ 本路由要真的连一次设备，故对端身份必须先核对过。",
                            "device" to id,
                            "required" to "trust.confirm",
                        ),
                    )
                }
            }

        // ---- ④ 现读设备（一次会话 + 一个 RPC，带上限）----
        val transport = transportFactory(allowed.profile, allowed.credential, allowed.hostKey)
        try {
            // ⚠️ 复用 engine 那一步（filter 模板 / 解析 / "取不到"的语义都是同一份）。
            val reading =
                runBlocking {
                    withTimeout(readTimeoutMillis) {
                        NetconfSnapshotLoader(transportFor = { transport }, clock = clock)
                            .loadCrossLinks(DeviceRef(allowed.profile.id))
                    }
                }
            HttpActionAudit.append(
                audit,
                clock,
                caller,
                ACTION_READ,
                "ok",
                "device" to allowed.profile.id,
                // ⚠️ 只记**条数**：审计是长期追加式的，把 284 条交叉逐条抄进去会让它不可读。
                "links" to reading.links.size.toString(),
                "missing_paths" to reading.missingPaths.size.toString(),
            )
            return WebResponse.json(render(allowed.profile.id, reading))
        } catch (_: TimeoutCancellationException) {
            // ⚠️ 超时 = **结果未知** = 取不到（与 RPC 失败同一处置：不给空表）。
            //    别把它当"设备没有交叉"——那正是本文件要挡的那条降级。
            HttpActionAudit.append(
                audit,
                clock,
                caller,
                ACTION_READ,
                "failed:timeout",
                "device" to allowed.profile.id,
                "timeout_ms" to readTimeoutMillis.toString(),
            )
            log.warn("交叉数据取数超时（device=${allowed.profile.id}，上限 ${readTimeoutMillis}ms）")
            return unavailable(allowed.profile.id, SnapshotStep.CROSS_LINKS, "timeout")
        } catch (e: CrossLinksUnavailableException) {
            // ⚠️ 到这里**只有一种正确回答**：说"取不到"。**不是** 200 + 空表 ——
            //    那会把"没有证据"变成一个会被当作判据依据的断言（见文件头）。
            HttpActionAudit.append(
                audit,
                clock,
                caller,
                ACTION_READ,
                "failed:unavailable",
                "device" to allowed.profile.id,
                "step" to e.step.wire,
            )
            // ★ 细节只进日志（异常链里可能有设备地址/类名，不该抛给对端）；
            //   响应里给稳定 code + 可执行的处置（与 probe 的 502 同口径）。
            log.warn(
                "交叉数据取不到（device=${allowed.profile.id}，step=${e.step.wire}）：" +
                    "${e::class.simpleName}: ${e.message}",
                e,
            )
            return unavailable(allowed.profile.id, e.step, "unavailable")
        } finally {
            // ⚠️ 会话必须关：本路由每次请求一条，不关就是泄漏一条 SSH 会话。
            runCatching { transport.close() }
        }
    }

    /**
     * 取不到时的**唯一**响应形状（`502` + 稳定 code）。
     *
     * ⚠️ 两种原因（超时 / 取数失败）共用**同一个 code**：对调用方而言要做的事是同一件
     *    （"这次没拿到，别当成没有交叉"），而 `reason` 只给诊断用。
     * ⚠️ 响应里**没有** `links` 字段：给出空数组就会被读成"没有交叉"（见文件头）。
     */
    private fun unavailable(
        deviceId: String,
        step: SnapshotStep,
        reason: String,
    ): WebResponse =
        WebResponse(
            502,
            InspectionTriggerRoutes.jsonBody(
                "cross_links_unavailable",
                "本次取不到该设备的交叉数据（${step.wire} 子树）——⚠️ 取不到不代表没有交叉。",
                "device" to deviceId,
                "step" to step.wire,
                "reason" to reason,
                "fixHint" to CheckRunCommand.snapshotFixHint(step),
            ),
        )

    // ========================================================================
    // 响应渲染
    // ========================================================================

    /**
     * 交叉数据 → JSON。
     *
     * 形状（字段名 = 模型字段名，单位写在名字里）：
     * ```jsonc
     * {
     *   "device": "1",
     *   "takenAt": "2026-10-21T09:00:00Z",   // 本次读数时刻
     *   "count": 2,
     *   "links": [{
     *     "srcPort": "PORT-1-1-255", "dstPort": "PORT-1-1-256",
     *     "crossMode": "TWO_WAY",              // 可空：commit 后 ≤1s 内首读可能缺失
     *     "srcDstState": "LINK_UP", "dstSrcState": "LINK_UP",
     *     "srcDstAbsoluteAttenDbm": 6.0, …     // 4 个衰减，单位 dBm（解析层已 ÷10）
     *   }],
     *   "missingPaths": ["PORT-1-1-255|links/link/cross-mode"]
     * }
     * ```
     *
     * ⚠️ `null` 是**真实的未知**（该叶本次未返回），不是 `LINK_DOWN`、不是 `0`。
     *    `missingPaths` 与它一一对应（格式 `组件|叶路径`，模型里是唯一构造入口）。
     * ⚠️ `missingPaths` **排序**后输出：集合顺序不稳定，"同一份数据两次请求给出不同顺序"
     *    会让幂等性断言（与缓存/对比）都失去意义。
     * ⚠️ 数值字段（`count` 与 4 个衰减）一律是 **JSON 数字**，不混用字符串
     *    —— 同一个响应里两种类型并存是消费方最容易踩的一脚。
     */
    internal fun render(
        deviceId: String,
        reading: CrossLinksReading,
    ): String =
        buildString {
            append('{')
            append("\"device\":").append(WebResponse.quote(deviceId)).append(',')
            append("\"takenAt\":").append(WebResponse.quote(reading.takenAt.toString())).append(',')
            append("\"count\":").append(reading.links.size).append(',')
            append("\"links\":[")
            reading.links.forEachIndexed { i, link ->
                if (i > 0) append(',')
                appendLink(link)
            }
            append("],")
            append("\"missingPaths\":[")
            reading.missingPaths.map { it.value }.sorted().forEachIndexed { i, key ->
                if (i > 0) append(',')
                append(WebResponse.quote(key))
            }
            append("]}")
        }

    private fun StringBuilder.appendLink(link: CrossLink) {
        append('{')
        append("\"srcPort\":").append(WebResponse.quote(link.srcPort)).append(',')
        append("\"dstPort\":").append(WebResponse.quote(link.dstPort)).append(',')
        append("\"crossMode\":").append(enumOrNull(link.crossMode?.name)).append(',')
        append("\"srcDstState\":").append(enumOrNull(link.srcDstState?.name)).append(',')
        append("\"dstSrcState\":").append(enumOrNull(link.dstSrcState?.name)).append(',')
        append("\"srcDstAbsoluteAttenDbm\":").append(decimalOrNull(link.srcDstAbsoluteAttenDbm)).append(',')
        append("\"srcDstRelativeAttenDbm\":").append(decimalOrNull(link.srcDstRelativeAttenDbm)).append(',')
        append("\"dstSrcAbsoluteAttenDbm\":").append(decimalOrNull(link.dstSrcAbsoluteAttenDbm)).append(',')
        append("\"dstSrcRelativeAttenDbm\":").append(decimalOrNull(link.dstSrcRelativeAttenDbm))
        append('}')
    }

    /** 枚举取**后端词汇**（`TWO_WAY` / `LINK_UP`），不翻成中文别名；空 ⇒ JSON null。 */
    private fun enumOrNull(name: String?): String = name?.let { WebResponse.quote(it) } ?: "null"

    /**
     * 小数按 JSON 数字给出；空 ⇒ JSON null。
     *
     * ⚠️ 非有限值落成 null 而不是 `NaN`/`Infinity`（后者不是合法 JSON，会让整个响应不可解析）。
     *    这是防御性的一步：模型里的值来自 `÷10` 的十进制换算，正常不会是 NaN。
     */
    private fun decimalOrNull(value: Double?): String =
        if (value != null && value.isFinite()) value.toString() else "null"
}
