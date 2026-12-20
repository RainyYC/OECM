/*
 * OECM — session
 * 会话配置的外部加载（§9.3「禁止硬编码」/ §5-3 的接线缺口）
 *
 * ============================================================================
 * 为什么必须有一个加载器，而不是让调用方 new SessionConfig(...)
 * ============================================================================
 * 交接记录（HANDOFF §4.1 首条 / §5-3）指出：空闲阈值等 [待验] 项"可配置，
 * 但只能代码内构造，运维改不了"。而 §11 的 C1/A6 一旦有真机数据，
 * 需要的正是"不改代码就能调" —— 否则上线当天只能改代码重发。
 *
 * 另外一条同样重要：**拼错的键必须报错，不能静默回落默认值**。
 * 运维把 `session.idleTimeout` 拼成 `session.idleTimeOut` 时，
 * 静默回落的表现是"调了参数没反应"，而这类问题在真机上会被误判成
 * "设备行为诡异"（正是 §11 C1 想避免的那种排查成本）。
 */
package com.oecm.session

import com.oecm.plugin.PluginConfig
import java.time.Duration

/** 配置加载失败。**启动即报错**，不带着半份配置跑（§14.4 的同一条原则）。 */
class SessionConfigException(
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/**
 * 把外部配置（[PluginConfig] 或纯 `Map`）解析成 [SessionConfig]。
 *
 * 容错边界刻意画在"前缀"上：
 *  - `session.*` 里出现不认识的键 → **报错**（几乎总是拼错）
 *  - 非 `session.` 前缀的键 → **忽略**（那是调用方/其它模块的命名空间，
 *    本模块无权对它们提要求）
 */
object SessionConfigLoader {
    /** 允许的时间写法，错误信息里原样列出（避免调用方猜）。 */
    private val DURATION_FORMS = "PT10M（ISO-8601）或 10m / 30s / 500ms / 2h / 1d"

    /**
     * 从插件配置命名空间加载（[PluginConfig] 由插件/宿主提供，§6.3 独立命名空间）。
     *
     * 这里只看 `keys()` 里出现的键，缺省项一律用 [SessionConfig] 的默认值
     * （默认值本身也带 [待验] 标注，见 [SessionConfig.entries]）。
     */
    fun from(config: PluginConfig): SessionConfig {
        val present = config.keys().mapNotNull { key -> config.get(key)?.let { key to it } }.toMap()
        return from(present)
    }

    /** 从纯键值对加载。见 [SessionConfigKeys] 的键名契约。 */
    fun from(entries: Map<String, String>): SessionConfig {
        val ours = entries.filterKeys { it.startsWith(SessionConfigKeys.PREFIX) }
        val unknown = ours.keys - SessionConfigKeys.ALL
        if (unknown.isNotEmpty()) {
            throw SessionConfigException(
                "未知的会话配置键：${unknown.sorted()}。" +
                    "受支持的键：${SessionConfigKeys.ALL.sorted()} —— " +
                    "拼错的键不会报『参数无效』，只会静默回落默认值，故这里直接拒绝",
            )
        }

        val idle =
            ours[SessionConfigKeys.IDLE_TIMEOUT]?.let {
                duration(SessionConfigKeys.IDLE_TIMEOUT, it)
            } ?: SessionConfig.DEFAULT.idleTimeout
        val probe =
            ours[SessionConfigKeys.HEALTH_PROBE_INTERVAL]?.let {
                duration(SessionConfigKeys.HEALTH_PROBE_INTERVAL, it)
            }

        return try {
            SessionConfig(
                idleTimeout = idle,
                maxConcurrent =
                    ours[SessionConfigKeys.MAX_CONCURRENT]?.let {
                        positiveInt(SessionConfigKeys.MAX_CONCURRENT, it)
                    } ?: SessionConfig.DEFAULT.maxConcurrent,
                connectTimeout =
                    ours[SessionConfigKeys.CONNECT_TIMEOUT]?.let {
                        duration(SessionConfigKeys.CONNECT_TIMEOUT, it)
                    } ?: SessionConfig.DEFAULT.connectTimeout,
                confirmedTimeout =
                    ours[SessionConfigKeys.CONFIRMED_TIMEOUT]?.let {
                        duration(SessionConfigKeys.CONFIRMED_TIMEOUT, it)
                    } ?: SessionConfig.DEFAULT.confirmedTimeout,
                requestTimeout =
                    ours[SessionConfigKeys.REQUEST_TIMEOUT]?.let {
                        duration(SessionConfigKeys.REQUEST_TIMEOUT, it)
                    } ?: SessionConfig.DEFAULT.requestTimeout,
                healthProbeInterval = probe,
                confirmStrategy =
                    ours[SessionConfigKeys.CONFIRM_STRATEGY]?.let {
                        confirmStrategy(SessionConfigKeys.CONFIRM_STRATEGY, it)
                    } ?: SessionConfig.DEFAULT.confirmStrategy,
            )
        } catch (e: IllegalArgumentException) {
            // 单值合法但组合非法（如巡检间隔 > 空闲阈值）：把键名带上，
            // 否则运维只会看到一句"必须 ≤"，却不知道是自己改的那一项引起的。
            throw SessionConfigException("会话配置组合非法：${e.message}", e)
        }
    }

    /** 解析时长。支持 ISO-8601 与 `10m` / `30s` / `500ms` / `2h` / `1d` 简写。 */
    fun duration(
        key: String,
        raw: String,
    ): Duration {
        val text = raw.trim()
        if (text.isEmpty()) throw SessionConfigException("$key 的值不得为空")
        // 纯数字是**故意**拒绝的：`10` 到底是秒还是分钟无人能确定，
        // 猜错的后果是一个静默错误的超时窗口（§11 C1 最怕这种）。
        if (text.all { it.isDigit() }) {
            throw SessionConfigException("$key=$text 缺少单位：$text 是秒还是分钟无从确定；请写成 $DURATION_FORMS")
        }
        SHORTHAND.matchEntire(text)?.let { m ->
            val n =
                m.groupValues[1].toLongOrNull()
                    ?: throw SessionConfigException("$key=$raw 数值超出范围")
            val unit = m.groupValues[2].lowercase()
            val millis =
                when (unit) {
                    "ms" -> n
                    "s" -> n * 1000
                    "m" -> n * 60_000
                    "h" -> n * 3_600_000
                    "d" -> n * 86_400_000
                    else -> throw SessionConfigException("$key=$raw 不支持的单位 '$unit'；请写成 $DURATION_FORMS")
                }
            return Duration.ofMillis(millis)
        }
        return try {
            Duration.parse(text)
        } catch (e: java.time.format.DateTimeParseException) {
            throw SessionConfigException("$key=$raw 无法解析为时长；请写成 $DURATION_FORMS", e)
        }
    }

    /** 解析确认策略。 */
    fun confirmStrategy(
        key: String,
        raw: String,
    ): ConfirmStrategy =
        when (raw.trim().lowercase().replace('_', '-')) {
            "empty-commit" -> ConfirmStrategy.EMPTY_COMMIT
            "await-auto-rollback" -> ConfirmStrategy.AWAIT_AUTO_ROLLBACK
            else -> throw SessionConfigException(
                "$key=$raw 不是已知策略；可选：" +
                    ConfirmStrategy.entries.joinToString(" / ") { it.name.lowercase().replace('_', '-') },
            )
        }

    private fun positiveInt(
        key: String,
        raw: String,
    ): Int {
        val v =
            raw.trim().toIntOrNull()
                ?: throw SessionConfigException("$key=$raw 不是整数")
        if (v <= 0) throw SessionConfigException("$key=$raw 必须为正整数")
        return v
    }

    private val SHORTHAND = Regex("""^(\d+)(ms|s|m|h|d)$""", RegexOption.IGNORE_CASE)

    /**
     * 供启动日志使用的一行摘要。
     *
     * ⚠️ 带 [待验] 的项显式带 `[待验]` 前缀：真机排查时，
     *    "这个值是实测的还是假设的"必须一眼可见（§11 的读法约定）。
     */
    fun describe(config: SessionConfig): String =
        config.entries().joinToString("; ") { e ->
            val tag = if (e.basis == VerificationBasis.PENDING_ON_DEVICE) "[待验]" else "[实测]"
            "${e.key}=${e.value}$tag"
        }

    /** 仅列出 [待验] 项，供启动自检/健康检查打点。 */
    fun pendingVerification(config: SessionConfig): List<ConfigEntry> =
        config.entries().filter { it.basis == VerificationBasis.PENDING_ON_DEVICE }
}
