/*
 * OECM — plugin-checkitem
 * 检查项插件的实现本体（§2 检查项 3 / §6.3 生命周期 / §15 契约）
 *
 * ============================================================================
 * 【这是一个"真实的、可热插拔的"插件，而不是一个 SPI 演示】
 *
 * 它必须能通过 `ServiceLoader` 被核心在运行时发现（META-INF/services 声明）、
 * 在**实例化之前**就能被加载器判定兼容性（META-INF/oecm-plugin.properties 清单）、
 * 并且只依赖 plugin-api 这一小块（§6.2）。
 *
 * 生命周期纪律（plugin-api [com.oecm.plugin.Plugin] 注释里的四条）在本类里的落地：
 *
 *  - onLoad 只做准备：存上下文、读**插件私有**配置（只有巡检间隔一项）。
 *    不申请受管资源、不起线程、不发 IO。这一点可被测试证伪：
 *    测试给的 CoreContext 在 newExecutor / newWatchService / acquireSession 上
 *    直接抛异常，故"onLoad/onStart 顺手申请了资源"会立刻红。
 *
 *  - onStart 才是"开跑"：置状态 + 落一条审计。
 *
 *  - onStop 必须能在**半启动**状态下被调用（§6.3 热插拔可靠性的关键）：
 *    本类的 onStop 不假设 onStart 成功过——它只置状态，并在有上下文时落审计。
 *    这么写不是"随手"，而是因为"一次失败的启动留下无法回收的残留"正是
 *    §6.3 要避免的事故形态。本插件不持有资源，故"回收"退化为"状态可查"。
 *
 *  - onUnload 之后不得留下指向本插件的引用：这里清空上下文引用（测试用反射
 *    扫描字段来证明"确实没有 CoreContext 残留"，而不是靠读代码相信）。
 * ============================================================================
 * 【本插件不持有的东西（同样是设计的一部分）】
 *
 *  没有 Executor、没有 WatchService、没有 Session、没有任何缓存目录。
 *  原因是本检查项的输入完全来自核心注入的 DeviceSnapshot（§15 红线 1）：
 *  它不需要自己取数，也就没有需要被回收的东西。
 *  这使它能同时充当"插件的最小可信形态"：一个不申请任何受管资源的插件，
 *  在卸载后天然不留线程/监听器（§6.3 说的"真正泄漏的是线程与监听器"）。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.AuditEvent
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CheckItem
import com.oecm.plugin.CoreContext
import com.oecm.plugin.PluginDescriptor
import com.oecm.plugin.Report
import java.time.Duration

/**
 * 检查项 3：TKP1OM256 输入光功率（交叉感知）。
 *
 * ⚠️ 本类必须有**公开的无参构造器**：`ServiceLoader` 是这样实例化插件的
 *    （`META-INF/services` 只给类名，不给构造参数）。Kotlin 的类在没有构造参数时
 *    自动具备它；一旦有人给本类加上带默认值的构造参数，热插拔会立刻失效，
 *    且失败形态是"装了但没反应"——`PluginWiringTest` 用 ServiceLoader 直接钉住这一点。
 */
class InputPowerCheckItem : CheckItem {
    /**
     * 本项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验，见 [com.oecm.plugin.CheckItem.ruleKinds]）。
     *
     * 检查项 3：本项的**基础判据** `power_by_fiber_presence` 是本插件对 §14.1 的扩展
     * （按布纤登记分集合）；`not_equals` 供 `role_overrides` 用（SR/MON 这类常亮口）。
     * 两者的语义与理由见 [RuleKind]。
     *
     * ⚠️ 与 [configKeys] 同形的契约：**声明了就必须真的用**（否则宿主的校验会说谎）、
     *    **用了就必须声明**（否则合法配置在启动期被拒，插件装了却用不了自己的判据）。
     */
    override val ruleKinds: Set<String> = setOf("power_by_fiber_presence", "not_equals")

    /**
     * §14 check 节里本检查项会读取的键（`CheckItem.configKeys` 契约）。
     *
     * ⚠️ 由**实际读取**推导，不是凭印象：测试用记录视图跑一遍本检查项，
     *    断言"读到的 ⊆ 声明的"（见 `ConfigKeyDeclarationTest`）。
     *    漏报比多报糟——漏报会让宿主的 §14 校验把**合法键**报成「不认识」，
     *    而一旦未知键被收紧成错误，合法配置会在启动期被拒。
     */
    override val configKeys: Set<String> =
        setOf(
            "role_rules", // 端口 → 角色的判定规则（§15 红线 5，缺了本项拒绝运行；R11 待裁决）
            "not_applicable_ports", // 设计上就没有 input 叶的口（1-11 板 MONT/MONR，落 SKIPPED_ROLE）
            "missing_data_policy", // 叶缺失时的处置策略
        )

    override val id: String = CheckItemSpec.CHECK_ID

    override val descriptor: PluginDescriptor = CheckItemSpec.DESCRIPTOR

    /** 插件生命周期状态（供加载器/运维观测；也让"半启动"这件事可断言）。 */
    enum class Lifecycle { NEW, LOADED, STARTED, STOPPED, UNLOADED }

    @Volatile
    private var lifecycle: Lifecycle = Lifecycle.NEW

    /** 宿主上下文。onUnload 后必须为 null（不留指向插件的引用）。 */
    @Volatile
    private var context: CoreContext? = null

    /** onLoad 从插件**私有**配置命名空间读到的间隔（未配置则为 null）。 */
    @Volatile
    private var intervalOverride: Duration? = null

    /** 当前生命周期状态。 */
    val currentLifecycle: Lifecycle get() = lifecycle

    /**
     * 建议调度间隔。
     *
     * ⚠️ 可经插件私有配置 `interval_seconds` 覆盖（onLoad 读取）。
     *    调度间隔**不是判据阈值**（§15 红线 4 管的是阈值），故允许有一个
     *    有据可依的缺省值：§15 建议 ≥5min，这里取建议的下限。
     *    ⚠️ 而判据阈值**没有**任何代码内缺省值——它只能来自 CheckContext.config。
     */
    override val interval: Duration
        get() = intervalOverride ?: CheckItemSpec.INTERVAL

    override fun onLoad(ctx: CoreContext) {
        // 只做准备：不申请受管资源、不起线程、不发 IO。
        val raw = ctx.config.get(PRIVATE_KEY_INTERVAL_SECONDS)?.trim()
        if (!raw.isNullOrEmpty()) {
            val seconds = raw.toLongOrNull()
            if (seconds == null || seconds <= 0) {
                // 启动即校验：带着一个坏配置跑起来，表现会是"调度间隔莫名其妙"，
                // 而错误信息不会指向配置项。故这里直接拒绝装载。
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
                action = CheckItemSpec.AUDIT_ACTION_START,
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
        //    故这里【不】断言 lifecycle == STARTED，也不假设 context 存在。
        //    违反这一条的后果是"一次失败的启动留下无法回收的残留"（§6.3）。
        context?.audit?.append(
            AuditEvent(
                action = CheckItemSpec.AUDIT_ACTION_STOP,
                result = "ok",
                detail = mapOf("checkId" to id, "stoppedFrom" to lifecycle.name),
            ),
        )
        lifecycle = Lifecycle.STOPPED
    }

    override fun onUnload() {
        // 此后本插件的类将被 ClassLoader 关闭回收：不得留任何指向它的引用。
        // 本插件没有线程/监听器/静态注册，唯一的引用就是这个上下文。
        context = null
        lifecycle = Lifecycle.UNLOADED
    }

    /**
     * 执行一次检查（§15）。
     *
     * @param ctx 由核心注入：一次全量 get 的解析结果 + 本检查项的 §14 配置节 + 时钟。
     *   ⚠️ 这里**刻意**不使用 [CoreContext]：取数不是插件的事（§15 红线 1）。
     */
    override suspend fun run(ctx: CheckContext): Report {
        // 未启动就跑 = 生命周期被绕过。显式失败，而不是"照样跑"：
        // 卸载后仍在跑（或未启动就被调度）是热插拔事故的典型形态。
        check(lifecycle == Lifecycle.STARTED) {
            "插件未处于 STARTED 状态（当前=${lifecycle.name}）不得执行检查：" +
                "onStop 之后不得再跑（插件=${descriptor.id}）"
        }

        // ⚠️ 配置按本项的口径校验（必须"按布纤登记分集合"，且不接受 cross_aware）——
        //    见 [CheckItemSpec.PROFILE]：这套口径是对 §14.1 的扩展，理由在那儿写清。
        val config = CheckConfigReader.read(ctx.config, CheckItemSpec.PROFILE)
        val snapshot = ctx.snapshot
        val index = InputPowerJudge.crossIndex(snapshot)

        // 候选端口全集 → 逐口判定。**不做任何逐口请求**（§2 filter 策略 2）：
        // 所有取值都来自同一个 snapshot。
        val results =
            InputPowerJudge.portUniverse(snapshot).map { port ->
                InputPowerJudge.judge(port = port, config = config, snapshot = snapshot, index = index)
            }

        return Report(checkId = id, results = results)
    }

    companion object {
        /**
         * 插件私有配置键：建议调度间隔（秒）。
         *
         * ⚠️ 只有这一项。判据阈值一律走 §14 全局配置（CheckContext.config）——
         *    把阈值放进插件私有命名空间会造成"运维要改两处才生效"，
         *    而漏改一处的症状是"改了没反应"。
         */
        const val PRIVATE_KEY_INTERVAL_SECONDS: String = "interval_seconds"
    }
}
