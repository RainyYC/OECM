/*
 * OECM — host.web
 * API 能力（§2 契约，t63 定稿）
 *
 * ============================================================================
 * 【为什么是"声明的能力 ∩ 来源上限"，而不是二选一】
 *
 *   纯由来源推导 ⇒ 每加一个场景（CI 令牌、只读 Agent）都要加一个来源值，
 *   而来源是"**谁**"、不是"**能做什么**"：混在一起会长成来源枚举爆炸，还会动
 *   §9.1 的主体三分类。
 *   纯自由配置 ⇒ 一次误配就能给 Agent `approval.decide`，而整条审批链的安全性
 *   **全压在"只有人能批"这一点上** ⇒ 它必须不可配置。
 *
 *   ⇒ `effective = declared(令牌) ∩ ceiling(来源)`，配置只能**收窄**。
 *     配置错误的最坏后果因此是"某个令牌变得更没用"（可诊断：403 + 审计），
 *     而不是"某个 Agent 突然能自己批自己"。
 * ============================================================================
 */
package com.oecm.host.web

/** API 能力。⚠️ wire 名一旦发布不得改名（面板与运维文档都在用）。 */
enum class ApiCapability(
    val wire: String,
) {
    /** 读报告：`GET /api/inspection-report`。 */
    INSPECTION_READ("inspection.read"),

    /** 发起申请：`POST /api/inspection/requests`。 */
    INSPECTION_REQUEST("inspection.request"),

    /** 直接触发巡检（打设备）：`POST /api/inspection/triggers`。 */
    INSPECTION_TRIGGER("inspection.trigger"),

    /** 批准/拒绝/列待批：`approval.decide`。 */
    APPROVAL_DECIDE("approval.decide"),

    /** 列设备/看单台：`device.read`（纯读）。 */
    DEVICE_READ("device.read"),

    /**
     * 改设备表：加设备 / 删设备 / 确认或撤销信任锚：`device.manage`。
     *
     * ⚠️ 与 [DEVICE_CREDENTIAL_WRITE] **分开**（用户裁定 P5）：见那里的理由。
     */
    DEVICE_MANAGE("device.manage"),

    /**
     * 写/覆盖凭据：`device.credential.write`（**它比 device.manage 更强**）。
     *
     * ★ 风险不对称：改设备表最坏只是"我们的表里多/少一条"；而**覆盖一台已有设备的凭据**
     *   ⇒ 之后**所有**对该设备的连接都走别人的账号（要么把设备让出去、要么让它不可达），
     *   **而我们自己的表一个字节都没变、防线看起来完好**。
     *   ⇒ 拆成独立能力：可以让"能加设备的人"与"能换凭据的人"不是同一批。
     */
    DEVICE_CREDENTIAL_WRITE("device.credential.write"),

    /** Agent 发起一次设备变更的申请（不落任何变更）：`device.request`。 */
    DEVICE_REQUEST("device.request"),

    /**
     * 导入 OXC 组网拓扑（全量替换参数面快照）：`POST /api/network/topology/import`。
     *
     * ⚠️ 这是写网管数据（不是写设备）：默认不授予 Agent 面板令牌；上游导入方单独持有。
     */
    NETWORK_TOPOLOGY_IMPORT("network.topology.import"),

    /**
     * 手动触发一次组网交叉只读刷新：`POST /api/network/topology/refresh`。
     *
     * ⚠️ 与导入拆开：能看组网视图（`device.read`）不等于能触发刷新；可只读刷新
     *    （只发既有只读交叉取数，不写设备），但默认不授予 Agent 面板令牌。
     */
    NETWORK_TOPOLOGY_REFRESH("network.topology.refresh"),
    ;

    companion object {
        /**
         * **来源上限**：令牌能力的天花板。⚠️ 不可配置 —— 见文件头。
         *
         * `agent` 刻意**不含** [INSPECTION_TRIGGER] 与 [APPROVAL_DECIDE]：
         * Agent 只能"申请"，打设备与批准都必须由人做（§2.1/§2.2 与 §3.3）。
         */
        fun ceilingOf(source: CallerSource): Set<ApiCapability> =
            when (source) {
                CallerSource.HUMAN -> entries.toSet()
                // ★ Agent 只能"申请"：写类（manage / credential.write）与批准（approval.decide）
                //   一律不在它的上限里 —— "每次要单次审批"因此是**能力上不可达**，不是流程约定。
                CallerSource.AGENT ->
                    setOf(
                        INSPECTION_READ,
                        INSPECTION_REQUEST,
                        DEVICE_READ,
                        DEVICE_REQUEST,
                    )
            }

        /**
         * 解析 wire 名。
         *
         * @return null = **无法识别**。调用方（令牌文件解析）必须据此**启动失败**：
         *         拼错的能力名会让"我以为收窄了/放开了"**静默不生效**。
         */
        fun fromWire(text: String): ApiCapability? = entries.firstOrNull { it.wire == text.trim() }
    }
}
