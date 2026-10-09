/*
 * NMLite — session
 * 会话仲裁的可调参数（§9.6）
 *
 * ⚠️ 本文件刻意把"已实测的事实"与"未验证的假设"分开标注。
 *    把 [待验] 项当成契约写死，是这类模块最常见的错误：
 *    真机一跑发现设备 30 秒就踢会话，而代码假设 10 分钟，表现为随机断连，
 *    且错误信息不会指向真正原因。
 */
package com.nmlite.session

import java.time.Duration

/**
 * @param idleTimeout 空闲多久后重连（§9.6「空闲重连」）。
 *   ⚠️ **[待验]** §11 C1：设备多久踢空闲 SSH 会话**未经真机确认**。
 *      取 10 分钟是保守假设（比任何已知探测间隔短，比常见 keepalive 长），
 *      **不是事实**。真机确认后需回填，并考虑设备侧是否有 keepalive 上限。
 *      现在做成可配置 + 默认值，是因为上线前一定会调它。
 * @param maxConcurrent 全局并发 RPC 上限（§9.6「有界并发，上限可配置」）。
 *   ⚠️ 语义是**在飞的 RPC 数**，不是会话数：同设备已被串行化（每设备最多 1 个在飞），
 *      故它实际限制的是【跨设备并行度】。
 *   ⚠️ **[待验]** §11 C2：并发会话上限、多会话并发只读是否安全 —— 未探明。
 *      已知 `21001899` 是**写**冲突，读侧未知，故本上限在只读路径上也保守取值。
 * @param connectTimeout 建链超时。一台设备不可达时不得让调用方无限等待（§9.6）。
 *   ⚠️ **[待验]** §11.1 A6：单条 RPC 耗时分布未知（决定超时设置与并发窗口）。
 * @param confirmedTimeout candidate + confirmed-commit 的自清理窗口（§9.5 / §4.6）。
 *   ⚠️ **[待验]** 取 60 秒的理由：创建类写操作要"confirmed + 短超时自清理"，
 *      窗口必须**足够短**以免长时间占住设备（pending 期间禁 delete，见 §4.6-2），
 *      又必须**足够长**以覆盖一次确认往返。设备侧是否接受该值未验证。
 * @param requestTimeout 单次 RPC 的超时。
 *   ⚠️ 依据 §4.8【实测】：全量 get 4.6s（~652KB）；
 *      按 name 精确过滤 min 302ms / 中位 351ms / **P95 2.26s**。
 *      取 30 秒对单对象操作宽裕，同时仍能兜住"设备无响应"。
 *      **不得**据此对 284 口做逐口 RPC（P95 外推 640s，已是硬约束禁止项）。
 */
data class SessionConfig(
    val idleTimeout: Duration = Duration.ofMinutes(10),
    val maxConcurrent: Int = 8,
    val connectTimeout: Duration = Duration.ofSeconds(15),
    val confirmedTimeout: Duration = Duration.ofSeconds(60),
    val requestTimeout: Duration = Duration.ofSeconds(30),
) {
    init {
        require(!idleTimeout.isNegative && !idleTimeout.isZero) { "idleTimeout 必须为正：$idleTimeout" }
        require(maxConcurrent >= 1) { "maxConcurrent 至少为 1：$maxConcurrent" }
        require(!connectTimeout.isNegative && !connectTimeout.isZero) { "connectTimeout 必须为正：$connectTimeout" }
        require(!confirmedTimeout.isNegative && !confirmedTimeout.isZero) { "confirmedTimeout 必须为正：$confirmedTimeout" }
        require(!requestTimeout.isNegative && !requestTimeout.isZero) { "requestTimeout 必须为正：$requestTimeout" }
    }

    companion object {
        /** 生产默认值。任何一项改动都应先看 [SessionConfig] 的 [待验] 标注。 */
        val DEFAULT = SessionConfig()
    }
}
