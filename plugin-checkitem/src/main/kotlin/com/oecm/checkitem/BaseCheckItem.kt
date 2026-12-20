/*
 * OECM — plugin-checkitem
 * 检查项插件的公共生命周期与插件身份（§6.3 / §6.2）
 *
 * ============================================================================
 * 【为什么要有这个基类，而检查项 3 没有改用它】
 *
 * 本次要补三个检查项（#1 / #2 / #10），它们的生命周期语义与 #3 **完全相同**：
 *   - onLoad 只做准备（读插件私有 interval、不申请资源、不起线程、不发 IO）；
 *   - onStart 才置 STARTED 并落一条审计；
 *   - onStop 必须能在【半启动】状态被调用（§6.3 热插拔可靠性的关键）；
 *   - onUnload 之后不得留 CoreContext 引用（ClassLoader 才能回收）；
 *   - 未 STARTED 不得执行检查。
 *
 * 这五条是**插件契约**，不是某个检查项的个性。若三个新检查项各抄一份，
 * 早晚有一份漏掉"半启动 onStop"或"未 STARTED 拒绝执行"——而这两种失效
 * 都不会报错（一次失败的启动留下无法回收的残留 / 卸载后仍在跑）。
 * 故新检查项统一继承本类，只实现 [evaluate]。
 *
 * ⚠️ 检查项 3（[InputPowerCheckItem]）**刻意没有改成继承本类**：
 *    它是先落地的参考实现，且 `PluginWiringTest` 有 17 条断言直接引用它的
 *    嵌套枚举与常量（如 `InputPowerCheckItem.Lifecycle.STOPPED`）。为了"消除重复"
 *    去改一个已被 17 条断言钉住的参考实现，收益（少 60 行）远小于风险
 *    （把一组已验证的生命周期证据搅动一遍）。新检查项走基类，两者语义一致，
 *    并由 `CheckItemPluginWiringTest` 用**同一组断言**同时钉住四个检查项。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.AuditEvent
import com.oecm.plugin.Capability
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CheckItem
import com.oecm.plugin.CoreContext
import com.oecm.plugin.PluginDescriptor
import com.oecm.plugin.Report
import com.oecm.southbound.model.CheckResult
import java.time.Duration

/**
 * 一个检查项插件的身份（id / 能力 / 描述符 / 建议间隔）。
 *
 * ⚠️ [descriptor] 必须与**该插件 jar 的** `META-INF/oecm-plugin.properties` 逐字一致：
 *    加载器按清单规划（不解类），运行时按实例校验（[descriptor]）。两处不一致时
 *    症状是"装配计划与实际不符"，最难查的一类不一致。
 *    `CheckItemPluginWiringTest` 会读回每个插件 jar 的清单资源比对。
 */
data class CheckItemPluginSpec(
    /** 插件 id（注册表主键；一个 jar 一个） */
    val pluginId: String,
    /** §2 的检查项编号 "1".."12" */
    val checkId: String,
    /** 能力名，命名取 `check-item.<被检查的物理量>`（编号会随 §2 增删错位） */
    val capabilityName: String,
    /** §15 建议间隔，缺省 5min（§15 建议的下限） */
    val interval: Duration = DEFAULT_INTERVAL,
) {
    val capability: Capability = Capability(capabilityName, CAPABILITY_VERSION)

    /** 本插件【不依赖】任何能力：检查项的输入全部来自核心注入的 snapshot（§15 红线 1）。 */
    val descriptor: PluginDescriptor =
        PluginDescriptor(pluginId, SPI_VERSION, listOf(capability), emptyList())

    companion object {
        /** 针对哪一版 plugin-api 编译（§6.2）。兼容性按主版本判定。 */
        const val SPI_VERSION: String = "1.0.0"

        const val CAPABILITY_VERSION: String = "1.0.0"

        /** §15 建议 ≥5min；取建议下限，理由是巡检本身是发现问题的唯一手段。 */
        val DEFAULT_INTERVAL: Duration = Duration.ofMinutes(5)
    }
}

/**
 * 检查项插件的公共生命周期实现。
 *
 * 子类只实现 [evaluate]（纯判定：输入来自 [CheckContext]，输出 §13.4 的结果列表）。
 * ⚠️ 本类**不持有任何受管资源**，也不发任何 IO（§15 红线 1、§6.3 的泄漏防线）。
 */
abstract class BaseCheckItemPlugin : CheckItem {
    /** 生命周期状态（供加载器/运维观测；也让"半启动"这件事可断言）。 */
    enum class Lifecycle { NEW, LOADED, STARTED, STOPPED, UNLOADED }

    /** 本插件的身份（各检查项一份常量）。 */
    protected abstract val spec: CheckItemPluginSpec

    @Volatile
    private var lifecycle: Lifecycle = Lifecycle.NEW

    /** 宿主上下文。onUnload 后必须为 null（不留指向插件的引用）。 */
    @Volatile
    private var context: CoreContext? = null

    /** onLoad 从插件**私有**配置命名空间读到的间隔（未配置则为 null）。 */
    @Volatile
    private var intervalOverride: Duration? = null

    val currentLifecycle: Lifecycle get() = lifecycle

    final override val id: String get() = spec.checkId

    final override val descriptor: PluginDescriptor get() = spec.descriptor

    /**
     * 建议调度间隔。
     *
     * ⚠️ 可经插件私有配置 `interval_seconds` 覆盖。调度间隔**不是判据阈值**
     *    （§15 红线 4 管的是阈值），故允许有一个有据可依的缺省值（§15 建议下限）。
     *    判据阈值则**没有**任何代码内缺省值。
     */
    final override val interval: Duration get() = intervalOverride ?: spec.interval

    override fun onLoad(ctx: CoreContext) {
        // 只做准备：不申请受管资源、不起线程、不发 IO。
        val raw = ctx.config.get(PRIVATE_KEY_INTERVAL_SECONDS)?.trim()
        if (!raw.isNullOrEmpty()) {
            val seconds = raw.toLongOrNull()
            if (seconds == null || seconds <= 0) {
                // 启动即校验：带着坏配置跑起来只会表现为"调度间隔莫名其妙"。
                throw CheckConfigException(
                    "插件私有配置 $PRIVATE_KEY_INTERVAL_SECONDS=$raw 非法：" +
                        "必须是正整数秒（如 300）。",
                )
            }
            intervalOverride = Duration.ofSeconds(seconds)
        } else {
            intervalOverride = null
        }
        context = ctx
        lifecycle = Lifecycle.LOADED
    }

    override fun onStart() {
        val ctx =
            context ?: throw IllegalStateException(
                "onStart 早于 onLoad（插件=${descriptor.id}）：生命周期回调顺序由加载器保证，此处显式失败而非静默降级",
            )
        lifecycle = Lifecycle.STARTED
        ctx.audit.append(
            AuditEvent(
                action = AUDIT_ACTION_START,
                result = "ok",
                detail =
                    mapOf(
                        "checkId" to id,
                        "intervalSeconds" to interval.seconds.toString(),
                        "intervalFromConfig" to (intervalOverride != null).toString(),
                    ),
            ),
        )
    }

    override fun onStop() {
        // ⚠️ 半启动安全：onStart 从未被调用、或中途抛异常，本方法都必须能正常工作。
        context?.audit?.append(
            AuditEvent(
                action = AUDIT_ACTION_STOP,
                result = "ok",
                detail = mapOf("checkId" to id, "stoppedFrom" to lifecycle.name),
            ),
        )
        lifecycle = Lifecycle.STOPPED
    }

    override fun onUnload() {
        // 此后本插件的类将被 ClassLoader 关闭回收：不得留任何指向它的引用。
        context = null
        lifecycle = Lifecycle.UNLOADED
    }

    /**
     * 执行一次检查（§15）。
     *
     * ⚠️ 这里**刻意**只使用 [CheckContext]：取数不是插件的事（§15 红线 1），
     *    `CheckContext` 在类型上也没有"发 RPC"的能力。
     */
    final override suspend fun run(ctx: CheckContext): Report {
        // 未启动就跑 = 生命周期被绕过。显式失败，而不是"照样跑"。
        check(lifecycle == Lifecycle.STARTED) {
            "插件未处于 STARTED 状态（当前=${lifecycle.name}）不得执行检查：" +
                "onStop 之后不得再跑（插件=${descriptor.id}）"
        }
        return Report(checkId = id, results = evaluate(ctx))
    }

    /** 子类的判定本体（纯函数：只读 [CheckContext]，不做 IO）。 */
    protected abstract fun evaluate(ctx: CheckContext): List<CheckResult>

    companion object {
        /** 插件私有配置键：建议调度间隔（秒）。判据阈值一律走 §14 全局配置。 */
        const val PRIVATE_KEY_INTERVAL_SECONDS: String = "interval_seconds"

        /** 插件启动/停止审计动作（四个检查项一致；who 由核心补全，§9.1）。 */
        const val AUDIT_ACTION_START: String = "check-item.start"
        const val AUDIT_ACTION_STOP: String = "check-item.stop"
    }
}
