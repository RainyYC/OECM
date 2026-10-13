/*
 * OECM — app
 * 设备预检：把"这台设备现在能不能被碰"**只写一份**（触发路由与审批路由共用）
 *
 * ============================================================================
 * 【为什么必须共用】
 *
 * 契约 §4.1 的说法 C 要求"拒绝理由取值受限于同一个枚举"。若两条路由各写一遍
 * "档案里有没有 → 白名单 → 凭据引用"，某次改动后必然分叉，而分叉的症状是
 * **两条入口的 404 语义不一样**（一条说"不在档案"，一条说"不在白名单"）——
 * 那既是信息泄露（能区分设备是否存在），也让运维看到两套说法。
 *
 * ⚠️ 本函数**不是**准入判定的实现：它调用的就是 CLI 那条闸的同一份
 *    `DeviceRegistry.decide`（档案 → 白名单 → 凭据引用/信任锚）。本文件只负责
 *    "把它的结果翻译成一个当前路由能用的形状"，**不**新增任何放行条件。
 * ⚠️ 它**只**用于"立刻给出 404，而不是等到异步任务失败"。真正的执行仍会在
 *    `InspectionRunner.inspect` 里**再走一遍**同一份闸（幂等，且那一次才是权威）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.device.ConnectDecision
import com.oecm.host.device.DeviceRegistry

/** 预检结果。 */
internal sealed interface PreflightResult {

    data object Ok : PreflightResult

    /**
     * 这台设备现在不能被碰（对客户端一律 404 `unknown_device`）。
     *
     * @param reason 形如 `unknown_device:NotWhitelisted` —— 取值受限于 `RefusalReason` 的枚举名
     *               或固定短语，**不是**自由文本（契约 §4.3：审计里不出现客户端可控的字符串）。
     */
    data class UnknownDevice(val reason: String) : PreflightResult

    /**
     * 设备**在表里**、但**信任锚还没确认**（`PENDING_TRUST`）⇒ 触发/执行要回 **409**（P7），
     * 而不是 404：
     *  · 404 的用途是"不泄露存在性"，而 `device.read` 的持有者本来就在设备列表里看得到它；
     *  · 此时回 404 会让运维以为"设备没保存"，而正确动作是**去确认指纹**。
     */
    data class NotTrusted(val deviceId: String) : PreflightResult
}

internal object InspectionPreflight {

    fun check(
        config: AppConfig,
        deviceId: String,
        env: Map<String, String>,
        /** ★ 运行期目录（含动态设备）。null ⇒ 只按配置里的设备（旧调用点/测试的默认）。 */
        catalog: DeviceCatalog? = null,
    ): PreflightResult {
        val profiles = catalog?.profiles() ?: config.devices
        if (profiles.none { it.id == deviceId }) {
            // 不区分"不存在"与"没纳管"（契约 §5.4）：拒绝原因只进审计。
            return PreflightResult.UnknownDevice("unknown_device:设备不在档案里")
        }
        return when (val decision = DeviceRegistry.of(profiles)
            .decide(deviceId) { env[it] }) {
            is ConnectDecision.Refused ->
                // ★ P7：缺信任锚是"还没确认"，不是"不可达/不存在" ⇒ 交给上层回 409。
                if (decision.reason == com.oecm.host.device.RefusalReason.HOST_KEY_UNCONFIGURED) {
                    PreflightResult.NotTrusted(deviceId)
                } else {
                    PreflightResult.UnknownDevice("unknown_device:${decision.reason}")
                }
            is ConnectDecision.Allowed -> PreflightResult.Ok
        }
    }
}
