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
}

internal object InspectionPreflight {

    fun check(config: AppConfig, deviceId: String, env: Map<String, String>): PreflightResult {
        if (config.devices.none { it.id == deviceId }) {
            // 不区分"不存在"与"没纳管"（契约 §5.4）：拒绝原因只进审计。
            return PreflightResult.UnknownDevice("unknown_device:设备不在档案里")
        }
        return when (val decision = DeviceRegistry.of(config.devices, config.admission.toWhitelist())
            .decide(deviceId) { env[it] }) {
            is ConnectDecision.Refused ->
                PreflightResult.UnknownDevice("unknown_device:${decision.reason}")
            is ConnectDecision.Allowed -> PreflightResult.Ok
        }
    }
}
