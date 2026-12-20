/*
 * OECM — southbound-model
 * §13.2 交叉（huawei-dc-oxc-cross / links）与告警（system/alarms）
 */
package com.oecm.southbound.model

// ============================================================================
// 交叉链路 —— §13.2 CrossLink
// ============================================================================
data class CrossLink(
    /** 必, src-port（list key）。 */
    val srcPort: String,
    /** 必, dst-port。 */
    val dstPort: String,
    /** 选, cross-mode。
     *  ⚠️ 受 ≤1s 传播延迟影响（§4.5）：commit 后首读可能缺失 → 【以台账为准】。 */
    val crossMode: CrossMode? = null,
    /** 必, src-dst-state。 */
    val srcDstState: LinkState? = null,
    /** 必, dst-src-state。
     *  ⚠️⚠️ ONE_WAY 时返向恒为 LINK_DOWN，属【设计正常态】而非故障（§4.5 实测）。
     *      若不区分方向而一并判定，ONE_WAY 业务会【全量误报】。 */
    val dstSrcState: LinkState? = null,
    /** 选, 0.1dBm → ÷10，单位 dBm。 */
    val srcDstAbsoluteAttenDbm: Double? = null,
    val srcDstRelativeAttenDbm: Double? = null,
    val dstSrcAbsoluteAttenDbm: Double? = null,
    val dstSrcRelativeAttenDbm: Double? = null,
) {
    /** 该口是否出现在本 link 的 src 或 dst。 */
    fun involves(port: String): Boolean = srcPort == port || dstPort == port

    /**
     * 本 link 处于该端口的角色。
     * 注意：同一口可在不同 link 中扮演不同角色，且作为 dst 的口不唯一
     * （list key 是 src-port）→ 必须建双向索引（§13.2）。
     */
    fun roleOf(port: String): CrossRole? =
        when (port) {
            srcPort -> CrossRole.SRC
            dstPort -> CrossRole.DST
            else -> null
        }
}

enum class CrossRole { SRC, DST }

// ============================================================================
// 告警 —— §13.2 Alarm
// ============================================================================
data class Alarm(
    /** 必, state/type-id。
     *  ⚠️ 精确字符串全集未知（§11 B1）：31 项黑名单全部来自公司清单，从未在设备上见过。 */
    val typeId: String,
    val severity: String? = null,
    val resource: String? = null,
    val time: String? = null,
)
