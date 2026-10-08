/*
 * NMLite — southbound-model
 * §13.2 类型定义：组件与光口
 */
package com.nmlite.southbound.model

// ============================================================================
// 组件（components/component）—— §13.2 Component
// ============================================================================
data class Component(
    /** 必, key。如 "PORT-1-1-256" / "OCS-1-1"。
     *  ⚠️ 不透明字符串：不得在业务逻辑里 parse 出槽位号等语义（泛化性未知，§11 B3）。 */
    val name: String,

    /** 板卡:必 / 端口:选 —— state/description = 板型码（如 "P1OM256"）；端口类组件可能为空，故类型可空。 */
    val description: String?,

    /** 必, state/type。取值见 §1.2（oc-platform-types:*）。未识别 → OTHER。 */
    val type: ComponentType?,

    /** 必, state/oper-status。已知仅 ACTIVE，全集见 §11 B2。 */
    val operStatus: OperStatus?,

    /** 选, state/admin-state (ENABLED/DISABLED) */
    val adminState: AdminState? = null,

    val hardwareVersion: String? = null,
    val softwareVersion: String? = null,
    val serialNo: String? = null,
    val partNo: String? = null,
    val mfgDate: String? = null,

    /** 选, state/temperature/instant —— 单位【摄氏度】。
     *  这是唯一非 dBm 的度量，故在字段名中显式标注单位。 */
    val temperatureC: Double? = null,

    /** 选, transceiver/state/laser-bias-current —— 单位【mA】。
     *
     * ⚠️ 归属说明（V2.2 补正）：`transceiver` 容器与 `optical-port` 是**兄弟节点**
     *    （同在 component 下，见 §4.2 样本），因此本字段挂在 Component 上，
     *    **不属于** OpticalPort。这也是为什么字段名显式标注单位 mA——
     *    OpticalPower 语义是"功率"，用它承载电流会类型说谎。
     *    处理方式与 temperatureC 一致：度量值 + 字段名标单位。
     *
     * ⚠️ openconfig-transceiver 中该叶的单位在 YANG 里是 mA（milliamps），
     *    属【待验】：真机仅见 5.3/2.7/7.3/8.1 mA 量级，与激光器偏置电流相符。
     *
     * 用途：§2 检查项 5「TKP1OMC 激光器开关」判据为 ST1-4 全部 > 0
     *    （>0 = LASER open；=0 = close）。ST1-4 是【唯一】携带 transceiver 容器的口。
     */
    val laserBiasCurrentMa: Double? = null,

    /** 选, properties/property[name]/state/value。
     *  已知 name：sentry-period(OCS-1-1)、patch-version(CHASSIS)、
     *  rx-port-fault / tx-port-fault(272 业务口)。
     *  ⚠️ value 保持 String：灭灯判定是 `== "false"`，是否转 Boolean 由检查项决定，
     *     解析层不做语义转换（避免把未知取值静默变成 false）。 */
    val properties: Map<String, String> = emptyMap(),
)

// ============================================================================
// 光口（component/optical-port）—— §13.2 OpticalPort
//
// 单位唯一性（§1.4-6，强制条款）：
//   本类所有功率与衰减字段【单位一律 dBm】，业务层不得出现第二种单位。
//   0.1dBm 类型的叶子在【解析层立即 ÷10】，且必须走
//   BigDecimal.movePointLeft(1)，不得先转 Double 再除——`134.0 → 13.4`
//   无法用二进制浮点精确表示，先转 Double 会带误差并污染断言。
// ============================================================================
data class OpticalPort(
    /** 必, 所属 component/name */
    val ownerComponent: String,

    /** 选, optical-port/state/input-power（dBm）。
     *  ⚠️ 缺失与"无光"是两回事，见 OpticalPower 注释与 missingPaths。 */
    val inputPower: OpticalPower? = null,

    /** 选, optical-port/state/output-power（dBm）。
     *  MON 口无此叶 → 缺失属正常（§13.1-3）。 */
    val outputPower: OpticalPower? = null,

    /** 选, optical-port/state/link-state（华为扩展）。
     *  ⚠️ 与交叉 state 是两套独立概念，禁止混用（§13.2 PortLinkState）。 */
    val linkState: PortLinkState? = null,

    /** 选, config/thresholds（单位 dBm，已归一化）。
     *  样本：PORT-1-1-1 = 134.0/0.0(0.1dBm) → 13.4/0.0 dBm。 */
    val thresholds: List<Threshold> = emptyList(),

    /** 选, config/sentry-config（按 dir 两条：in / out 恒各一条）。
     *  ⚠️ sentry-config 是 list，key = dir（§3），故每口恒有 in/out 两条。 */
    val sentryConfig: List<SentryConfig> = emptyList(),

    // --- 以下衰减叶属 optical-port/state，YANG 类型 Dbm = 0.1dBm → 已 ÷10 ---
    /** 选, optical-port/state/infiber-absolute-atten（dBm，已归一化） */
    val infiberAbsoluteAttenDbm: Double? = null,
    val infiberRelativeAttenDbm: Double? = null,
    val outfiberAbsoluteAttenDbm: Double? = null,
    val outfiberRelativeAttenDbm: Double? = null,
) {
    /** 按方向取哨兵配置。 */
    fun sentry(dir: SentryDirection): SentryConfig? =
        sentryConfig.firstOrNull { it.dir == dir }

    /** 按类型取阈值。 */
    fun threshold(type: String): Threshold? =
        thresholds.firstOrNull { it.thresholdType.equals(type, ignoreCase = true) }
}

// ============================================================================
// 光功率 —— §13.2 OpticalPower（dBm）
//
// ⚠️⚠️ 本阶段最危险的失效模式（双向静默通过）：
//   1) 节点【不存在】（如 MONT/MONR 只有存在性）→ 整个 OpticalPower 为 null，
//      且该叶路径须命中 missingPaths。
//   2) 节点【存在且值 = -60.0】→ 这是【真实测量值】"无光"，不是缺失！
//      必须原样保留，且【不】命中 missingPaths。
//   若把 (1) 补成 -60.0，检查项 3 会"全部通过"；若把 (2) 当成缺失，检查项 3
//   永远判不出异常。两种错法都不会抛错，只会静默给出相反结论。
// ============================================================================
data class OpticalPower(
    /** 必（若该节点存在）, instant。单位 dBm。 */
    val instant: Double,
    val min: Double? = null,
    val max: Double? = null,
    /** interval，纳秒。样本值 900000000000 = 900s = 15min。 */
    val intervalNanos: Long? = null,
)

// ============================================================================
// 告警阈值 —— §13.2 Threshold（已归一化，单位 dBm）
// 样本：PORT-1-1-1 POWER_ALM 134.0/0.0(0.1dBm) → 13.4/0.0 dBm
// ============================================================================
data class Threshold(
    /** POWER_ALM / PORT_INFIBER_LOSS / PORT_OUTFIBER_LOSS / PORT_E2E_LOSS */
    val thresholdType: String,
    val highDbm: Double? = null,
    val lowDbm: Double? = null,
)

// ============================================================================
// 哨兵配置项 —— §13.2 SentryConfig
// ============================================================================
data class SentryConfig(
    val dir: SentryDirection,
    val sentryState: SentryState,
)
