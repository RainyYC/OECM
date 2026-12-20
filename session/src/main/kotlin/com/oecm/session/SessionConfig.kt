/*
 * OECM — session
 * 会话仲裁的可调参数（§9.3 / §9.6）
 *
 * ⚠️ 本文件刻意把"已实测的事实"与"未验证的假设"分开标注。
 *    把 [待验] 项当成契约写死，是这类模块最常见的错误：
 *    真机一跑发现设备 30 秒就踢会话，而代码假设 10 分钟，表现为随机断连，
 *    且错误信息不会指向真正原因。
 *
 * ============================================================================
 * 补齐交接记录的缺口（HANDOFF §4.1 / §4.2 / §5-3）
 * ============================================================================
 * 交接记录指出：阈值"可配置但只能代码内构造，运维改不了"（§9.3 禁止硬编码）。
 * 本文件 + [SessionConfigLoader] 补上两点：
 *  1. 配置可从外部命名空间注入（[PluginConfig] 或 `Map<String,String>`），
 *     键名是稳定契约（[SessionConfigKeys]），运维不改代码即可调整；
 *  2. **[待验] 不是注释里的口号，而是可机检的数据**：[SessionConfig.entries]
 *     把每个键标成 [VerificationBasis.MEASURED_ON_DEVICE] 或
 *     [VerificationBasis.PENDING_ON_DEVICE] 并附依据。
 *     测试断言"待验项必须带依据、且必须能被外部配置"——
 *     于是"把假设伪装成确定值"这件事会在 CI 里失败，而不是只靠人读注释。
 */
package com.oecm.session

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
 * @param healthProbeInterval 主动健康巡检的间隔（[SessionArbiter.sweepIdleSessions]）。
 *   **null = 取 [idleTimeout] 的一半**（派生而不是另写一个常数：
 *   两个常数一旦漂移，会出现"巡检还没跑，会话已被判空闲"的静默失效）。
 *   ⚠️ **[待验]** §11 C1：巡检间隔的正确答案是"设备多久踢空闲会话"，
 *      而那个事实未验证；派生默认值只是"在空闲阈值之前探一次"的保守选择，
 *      **不是事实值**。故它同样被 [VerificationBasis.PENDING_ON_DEVICE] 标注。
 * @param confirmStrategy 确认 pending confirmed 的策略，见 [ConfirmStrategy]。
 *   ⚠️ 默认值依赖于**未验证**的报文形态假设（空 `<commit/>`），
 *      故其存在本身就是把 [待验] 显式化的手段：真机确认后改配置，不改代码。
 */
data class SessionConfig(
    val idleTimeout: Duration = Duration.ofMinutes(10),
    val maxConcurrent: Int = 8,
    val connectTimeout: Duration = Duration.ofSeconds(15),
    val confirmedTimeout: Duration = Duration.ofSeconds(60),
    val requestTimeout: Duration = Duration.ofSeconds(30),
    val healthProbeInterval: Duration? = null,
    val confirmStrategy: ConfirmStrategy = ConfirmStrategy.EMPTY_COMMIT,
) {
    /** 实际生效的巡检间隔（[healthProbeInterval] 为 null 时按 [idleTimeout] 派生）。 */
    val effectiveHealthProbeInterval: Duration
        get() = healthProbeInterval ?: idleTimeout.dividedBy(2)

    init {
        require(!idleTimeout.isNegative && !idleTimeout.isZero) { "idleTimeout 必须为正：$idleTimeout" }
        require(maxConcurrent >= 1) { "maxConcurrent 至少为 1：$maxConcurrent" }
        require(!connectTimeout.isNegative && !connectTimeout.isZero) { "connectTimeout 必须为正：$connectTimeout" }
        require(!confirmedTimeout.isNegative && !confirmedTimeout.isZero) { "confirmedTimeout 必须为正：$confirmedTimeout" }
        require(!requestTimeout.isNegative && !requestTimeout.isZero) { "requestTimeout 必须为正：$requestTimeout" }
        healthProbeInterval?.let {
            require(!it.isNegative && !it.isZero) { "healthProbeInterval 必须为正：$it" }
            // ⚠️ 巡检间隔必须短于空闲阈值：否则会话总是先被判空闲而重连，
            //    主动巡检永远轮不到 —— 配置写错时应当当场报错，而不是静默失效。
            require(it <= idleTimeout) {
                "healthProbeInterval($it) 必须 ≤ idleTimeout($idleTimeout)：" +
                    "否则空闲重连总是先发生，主动巡检形同不存在"
            }
        }
    }

    /**
     * 逐项列出本配置，并标注每一项的**依据强度**。
     *
     * ⚠️ 这个方法的存在理由：交接记录（HANDOFF §4.1/§4.2）说得很清楚——
     *    这里有多个"未经真机确认的假设值"。注释会被人忽略，而本方法不会：
     *    测试断言"每个 [待验] 项都必须带§11 依据、且必须可经外部配置注入"。
     */
    fun entries(): List<ConfigEntry> =
        listOf(
            ConfigEntry(
                key = SessionConfigKeys.IDLE_TIMEOUT,
                value = idleTimeout.toString(),
                basis = VerificationBasis.PENDING_ON_DEVICE,
                note = "§11 C1：设备多久踢空闲会话未验；10min 是假设值，不是实测",
            ),
            ConfigEntry(
                key = SessionConfigKeys.MAX_CONCURRENT,
                value = maxConcurrent.toString(),
                basis = VerificationBasis.PENDING_ON_DEVICE,
                note = "§11 C2：并发会话上限、只读并发安全性未探明；21001899 只证实了写冲突",
            ),
            ConfigEntry(
                key = SessionConfigKeys.CONNECT_TIMEOUT,
                value = connectTimeout.toString(),
                basis = VerificationBasis.PENDING_ON_DEVICE,
                note = "§11.1 A6：单条 RPC 耗时分布未知，建链耗时更无从外推",
            ),
            ConfigEntry(
                key = SessionConfigKeys.CONFIRMED_TIMEOUT,
                value = confirmedTimeout.toString(),
                basis = VerificationBasis.PENDING_ON_DEVICE,
                note = "§11.1 A6：设备侧是否接受该 confirm-timeout 未验证",
            ),
            ConfigEntry(
                key = SessionConfigKeys.REQUEST_TIMEOUT,
                value = requestTimeout.toString(),
                basis = VerificationBasis.MEASURED_ON_DEVICE,
                note = "§4.8 实测：全量 get 4.6s / 单对象 P95 2.26s，故 30s 有据可依",
            ),
            ConfigEntry(
                key = SessionConfigKeys.HEALTH_PROBE_INTERVAL,
                value = effectiveHealthProbeInterval.toString(),
                basis = VerificationBasis.PENDING_ON_DEVICE,
                note =
                    if (healthProbeInterval == null) {
                        "§11 C1：派生自 idleTimeout/2（未显式配置）；只有'早于空闲阈值'是有据的，绝对值不是"
                    } else {
                        "§11 C1：显式配置；设备空闲踢会话的时间未验"
                    },
            ),
            ConfigEntry(
                key = SessionConfigKeys.CONFIRM_STRATEGY,
                value = confirmStrategy.name,
                basis = VerificationBasis.PENDING_ON_DEVICE,
                note =
                    "§11.1 A6：空 <commit/> 确认 pending 是否被设备接受未验证；" +
                        "EMPTY_COMMIT 是标准推断，AWAIT_AUTO_ROLLBACK 是不依赖该形态的退路",
            ),
        )

    companion object {
        /** 生产默认值。任何一项改动都应先看 [SessionConfig] 的 [待验] 标注。 */
        val DEFAULT = SessionConfig()
    }
}

/**
 * 配置项的依据强度。
 *
 * ⚠️ 两个分支的差别是**上线决策的差别**：
 *    [MEASURED_ON_DEVICE] 可以当契约依赖；
 *    [PENDING_ON_DEVICE] 只能按假设实现，且上线前必须闭环（§11 的读法约定）。
 */
enum class VerificationBasis {
    /** 真机上实测得到（§4.x），可作事实依赖。 */
    MEASURED_ON_DEVICE,

    /** 假设或未在真机验证的推断（§11 [待验]）——**不得当作契约**。 */
    PENDING_ON_DEVICE,
}

/** 一条配置项 + 它的依据。见 [SessionConfig.entries]。 */
data class ConfigEntry(
    val key: String,
    val value: String,
    val basis: VerificationBasis,
    val note: String,
)

/**
 * 会话配置的键名（**稳定契约**，运维文档与配置中心按此写）。
 *
 * ⚠️ 键名一旦发布就不能随意改：改了不会报错，只会让运维的配置**静默失效**，
 *    退回默认值后表现为"调了参数没反应"。故本对象是唯一的键名来源，
 *    加载器（[SessionConfigLoader]）与文档都引用它。
 */
object SessionConfigKeys {
    const val IDLE_TIMEOUT = "session.idleTimeout"
    const val MAX_CONCURRENT = "session.maxConcurrent"
    const val CONNECT_TIMEOUT = "session.connectTimeout"
    const val CONFIRMED_TIMEOUT = "session.confirmedTimeout"
    const val REQUEST_TIMEOUT = "session.requestTimeout"
    const val HEALTH_PROBE_INTERVAL = "session.healthProbeInterval"
    const val CONFIRM_STRATEGY = "session.confirm.strategy"

    /** 全部受支持键。加载器据此拒绝拼错的键（静默回落默认值是更坏的失败）。 */
    val ALL: Set<String> =
        setOf(
            IDLE_TIMEOUT,
            MAX_CONCURRENT,
            CONNECT_TIMEOUT,
            CONFIRMED_TIMEOUT,
            REQUEST_TIMEOUT,
            HEALTH_PROBE_INTERVAL,
            CONFIRM_STRATEGY,
        )

    /** 本模块占用的键前缀。不属于本前缀的键由调用方（其它模块）自行处理。 */
    const val PREFIX = "session."
}
