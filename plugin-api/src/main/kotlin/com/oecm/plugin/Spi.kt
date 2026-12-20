/*
 * OECM — plugin-api
 * 扩展 SPI 与能力接口（§6.2 / §6.3）
 *
 * ⚠️ 【本文件解决一个真实的依赖方向问题，不是搬迁文件】：
 *
 * §6.3 的 `DeviceDriver.getSubtree(dev, rpc: Rpc): Reply` 用到了 Rpc / Reply。
 * 而 Rpc / Reply 原先定义在 `southbound`（实现模块）里。
 * 若 `plugin-api` 依赖 `southbound`，方向就【反了】——
 * SPI 是契约，实现模块依赖契约，绝不能反过来。
 *
 * 故把 Rpc / Reply 定义在 plugin-api（它们是 SPI 契约的一部分：
 * 驱动插件必须能读写这个线级请求/响应结构），`southbound` 反过来依赖 plugin-api。
 * 这同时修掉了一个此前的问题：`southbound` 曾声明依赖 plugin-api 却零引用（死依赖）。
 */
package com.oecm.plugin

import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.model.DeviceSnapshot
import java.time.Duration

// ============================================================================
// 线级请求 / 响应（原在 southbound/transport，移入 SPI 以修正依赖方向）
// ============================================================================

/**
 * 一次 RPC 请求。
 *
 * ⚠️ filter 策略分工（§2，三种用法不得混用）：
 *  1. 枚举端口 = 一次全量 subtree get（`<components/>`），客户端按 name 前缀过滤
 *  2. 执行检查 = 在同一份全量响应上由客户端评估【全部】检查项，【禁止逐口 RPC】
 *  3. 按 key(name) 精确过滤 = 仅用于单对象操作
 *
 * ⚠️ 硬约束（§4.8 实测）：检查路径【只允许一次全量 get】。
 *    284 口逐口过滤外推中位 ~100s、P95 ~640s（10.7 分钟），且会压满设备 RPC 队列。
 */
data class Rpc(
    /** 完整 RPC 报文体（XML 字符串）。 */
    val xml: String,
    /** 逻辑名称，供日志与测试断言使用（如 "get-components-full"）。 */
    val label: String = "",
)

/**
 * RPC 回复。
 *
 * ⚠️ 设备行为边界（§1.4，全部实测）：
 *  - 成功 `<get>` 回复【无 `<ok/>`】（`<ok/>` 是 edit-config 的回复）；无 rpc-error 即成功
 *  - 只支持 subtree 过滤；不支持 XPath
 *  - 不支持叶子值过滤（列端口只能拉全量 + 客户端过滤）
 */
data class Reply(
    /** 完整回复 XML。 */
    val xml: String,
    /** 客户端侧耗时。 */
    val elapsedMillis: Long = 0,
) {
    /** 回复字节数 —— §4.8 实测全量响应约 652KB。 */
    val sizeBytes: Int get() = xml.toByteArray(Charsets.UTF_8).size
}

// ============================================================================
// 扩展点（§6.3 的四条扩展轴）
// ============================================================================

/**
 * 设备驱动插件。
 *
 * ⚠️ 【签名里没有凭据类型，这是刻意的】：`connect(cred)` 在 V2.1 被改为 `DeviceRef`。
 *    原因是 API 不应把凭据类型放进插件可见的签名——这使插件**顺手存下凭据**的路径消失。
 *    这不是"结构上拦住"（同进程代码无法被阻止），而是**把机会成本提高**：
 *    没有凭据类型可用，想持有只能裸 `String`，而裸字段出现在签名里是可审查的。
 *    真正的凭据防线在进程外（§9.2/§9.7），见 [CoreContext] 的说明。
 *    驱动只描述"要对哪台设备做什么"，"怎么连、用什么凭据连"由核心会话层解析。
 *
 * ⚠️ 【不含任何交叉方法】。交叉管理由独立能力接口 [CrossService] 提供（§6.2：
 *    把交叉编译进 DeviceDriver 会让通用南向接口硬绑单一厂商业务域，
 *    接入第二家 OXC 时驱动接口必须分叉）。
 */
interface DeviceDriver : Plugin {
    val vendor: String
    val model: String

    suspend fun getSubtree(
        dev: DeviceRef,
        rpc: Rpc,
    ): Reply

    suspend fun editConfig(
        dev: DeviceRef,
        xml: Rpc,
    )

    suspend fun close(dev: DeviceRef)
}

/**
 * 检查项插件（§15 给了更完整的契约；此处是 SPI 侧的入口）。
 *
 * ⚠️ §15 红线 1：`CheckItem` **不得**自行发起 NETCONF 请求 ——
 *    一次全量 get 由核心完成并注入（§4.8 硬约束）。
 *    这一条在类型上由 [CheckContext] 体现：它只给 snapshot，不给任何发送能力。
 */
interface CheckItem : Plugin {
    /** "1".."12"，与 §2 编号一致。 */
    val id: String

    /** 建议 ≥5min；受 §4.8 全量 get 4.6s 约束。 */
    val interval: Duration

    /**
     * 本检查项会在 §14 的 check 节里读取的**顶层键**（宿主据此把"插件键"与"笔误"分开）。
     *
     * ⚠️⚠️ 【这是插件与宿主之间的契约，不是注释】
     *
     * 宿主的配置校验（§14.4，`host` 的 `ChecksConfigYaml`）把 check 节的键分成三类：
     * 宿主自己解释的（`rule` / `where` / `defaults` …）、**本属性声明的**、
     * 以及谁都不认识的。只有第三类会报警告——它是"配置写错了"的信号，
     * 而它的价值**完全取决于本属性是否诚实**：
     *
     *   - **声明了就必须真的读**：声明一个不读的键，等于把宿主的校验**说谎**
     *     （该键的笔误会被当成合法键放过，而检查项根本没读它 —— 静默失效）。
     *   - **读了就必须声明**：漏报会让宿主把**合法键**报成"不认识"
     *     —— 假警报（本项目已经栽过同类跟头：检查工具的假警报会训练人忽略警告），
     *     而且一旦将来把"未知键"收紧成错误，**合法配置会在启动期被拒**。
     *
     * ⚠️ **两者都糟，但漏报更糟**：漏报的方向是"把合法的东西判成非法"
     *    （假警报、将来误拒合法配置），而多报只是让笔误检测少发现一类
     *    本来就不会生效的键。故声明时**宁可多报，不可漏报**；
     *    并请用测试钉住"实际读到的键 ⊆ 声明的键"（本仓的做法见
     *    `plugin-checkitem` 的 `ConfigKeyDeclarationTest`）。
     *
     * ⚠️ 只报**顶层键**（`role_rules` 而不是 `role_rules[0].role`）：
     *    嵌套结构由插件自己解释，宿主不深入。
     * ⚠️ 声明宿主已经解释的键（如 `rule`）是**冗余但无害**的（宿主先按"已知键"归类）。
     *
     * ⚠️ 默认实现给空集，保证**既有插件不受影响**（SPI 的增量扩展，不是破坏性变更）：
     *    未声明时宿主退回到自己的兜底集（过渡手段），行为与扩展前一致。
     */
    val configKeys: Set<String> get() = emptySet()

    /**
     * 本检查项实现的 `rule.kind`（宿主据此放行 §14.4-2 的词汇表校验）。
     *
     * ⚠️⚠️ 【与 [configKeys] 完全同形的契约，只是作用于**另一份核心硬编码的名字表**】
     *
     * 宿主的 §14.4-2 原先拿一份**写死的 §14.1 词汇表**做闭集校验。那意味着：
     * **装一个带来新判据 kind 的插件要先改核心源码并重新发布核心** ——
     * 而 §0 把"运行时插件热插拔（不重启）"列为唯一具有排除力的硬需求，
     * §6.2 的扩展轴也明写"新检查项 → 新 CheckItem 插件（热装）"。
     * 一份只属于插件域的名字表被硬编码进核心，是**同一个病的另一个器官**
     * （[configKeys] 那次修的就是它）。
     *
     * 故这里照 [configKeys] 的形状再声明一份，宿主把校验改成
     * 「**§14.1 的已知集 ∪ 插件声明的集**」：
     *
     *   - **声明了就必须真的用**：声明一个自己判不了的 kind，等于让宿主的校验**说谎**
     *     （配置写成那个 kind 会被放行，而插件其实不认它 —— 失败点被推迟到运行期）。
     *   - **用了就必须声明**：漏报会让**合法配置在启动期被拒**（§14.4-2 报"不在词汇表内"），
     *     插件装了却用不了自己的判据。
     *   - ⚠️ **"未知且未声明"仍然报错**：本条校验的本意是**挡住打错的 kind**
     *     （`equals_when_idle` 写成 `equal_when_idle`）。声明机制**不得**被放宽成"什么都收"，
     *     否则笔误静默通过、检查项根本不去判它。
     *
     * ⚠️ 量纲（`value_dbm` 该不该有）**不由本属性表达**：§14.4-1 的量纲规则编码的是
     *    §14.1 那些 kind 的约定，宿主不认识插件声明的 kind 的约定，**不去猜**——
     *    插件自己的配置校验（[CheckConfigView] 的读取侧）是那份约定的权威，
     *    它会拒绝"该有却没有/不该有却有"的写法。
     *
     * ⚠️ 默认实现给空集，保证**既有插件不受影响**（SPI 的增量扩展，不是破坏性变更）：
     *    未声明时宿主只认 §14.1 的已知集，行为与扩展前完全一致。
     *
     * ⚠️ 只报 kind 名（`power_by_fiber_presence`），不要带前缀/命名空间。
     */
    val ruleKinds: Set<String> get() = emptySet()

    suspend fun run(ctx: CheckContext): Report
}

/**
 * 检查上下文（§15）。
 *
 * ⚠️ 这个接口【刻意不提供任何发送 RPC 的能力】——
 *    §15 红线 1 若只写在文档里就会被违反，写在类型里则无法违反。
 */
interface CheckContext {
    /** 本次唯一一次全量 get 的解析结果（由核心提供）。 */
    val snapshot: DeviceSnapshot

    /** §14 中本 check 的配置节。 */
    val config: CheckConfigView

    /** 判据阈值【只能】来自 config，不得硬编码（§15 红线 4）。 */
    val clock: java.time.Clock

    /**
     * 本轮巡检里**触发后轮询到的哨兵终态**；null = 本轮没有触发（或没触发成功）。
     *
     * ⚠️ 为什么它必须出现在上下文里：巡检**不是只读**——它在取到 components 之后会
     *    真的写一次设备（触发哨兵检测），然后轮询终态。`snapshot` 里的 `sentry-state`
     *    是**取数那一刻**读到的值（可能是上一轮留下的），两者**不是**同一个事实。
     *    把轮询结果交给检查项，检查项才能说清"这条结论来自本轮触发后轮询，还是快照原值"。
     *
     * ⚠️ 两个来源都必须是**同一台设备、同一轮**（由引擎在装配时保证）：
     *    本接口不提供"跨数据源调和"的能力——那正是 §13.3 禁止的事。
     */
    val sentry: SentryObservation? get() = null
}

/**
 * 一轮巡检里，**我们自己触发**的那次哨兵检测的**结局**（按口 + 整次结果）。
 *
 * 与 [com.oecm.southbound.model.DeviceSnapshot] 里的 `sentry-state` 的区别：
 *   · 快照值 = 取数那一刻设备上看到的值（可能来自上一轮检测，甚至几天前）；
 *   · 本对象 = 本轮**下发**哨兵启动命令的结果（下面这三类）+ 轮询到的终态（[statesByPort]）。
 * 检查项要能区分这两者，否则"设备遗留的 NORMAL"会被当成"刚检测过"；
 * 而"这一次下发到底成没成"也只有这里能回答（#8 的判据就是它）。
 *
 * ## state 是**机读闭集**（与巡检进度的 `sentry.state` 逐字一致）
 * · [STATE_RAN]：命令真的写下去了（终态可能在 [statesByPort] 里，也可能因超时没落定）
 * · [STATE_SKIPPED]：按规则**没有下发**（见 [reason]）
 * · [STATE_FAILED]：下发了但**失败**（设备拒绝 / 会话变了 / 异常，原因见 [reason]）
 *
 * ⚠️ 只有 ran 是"我们真的动过设备"；skipped 与 failed 都不是。
 *    "没下发"与"下发失败"是两件事（前者是规则决定、后者是事故），故分成两个词。
 *
 * @param statesByPort 口 → 终态 wire 名（`NORMAL` / `FAILED` / `FAULT` / `OXC_EXIST` / `UNKNOWN` …）；
 *   只含**本轮真的下发过**的口。不在表里的口，其状态只能来自快照。
 * @param reason skipped/failed 的原因（机读：`in_use` / `disabled` / `no_capability` /
 *   `no_sentry_ports` / `device_rejected` / …）；ran 时为 null
 * @param ports 本轮真的下发的口**数**（skipped/failed 时为 0）
 * @param stalled 判卡死（心跳超时、放弃等待）：仍给值，但"没落定"这件事必须能被读到
 */
data class SentryObservation(
    val state: String,
    val reason: String? = null,
    val ports: Int = 0,
    val statesByPort: Map<String, String> = emptyMap(),
    val polls: Int = 0,
    val elapsedMs: Long = 0,
    /**
     * 是否因**卡死**（心跳超时）而放弃等待。
     *
     * ⚠️ 不是"总预算到点"：本仓没有巡检总时长上限；只有"一段时间内什么都没发生"才判卡死。
     * ⚠️ 为 true 时**未落定的口仍是 TESTING**，绝不能当成 NORMAL/PASS。
     */
    val stalled: Boolean = false,
    /** 已落定的**可测**口数（**估算**：设备没有作业进度 API，只能从"已离开 TESTING"反推）。 */
    val settledPorts: Int = 0,
    /** 分母 = 本次触发的口数**减去**不可测的口数（见 [notTestablePorts]）。 */
    val totalPorts: Int = 0,
    /**
     * 本轮**不可能被测**的口数（`OXC_EXIST` 织构占用 / `UNKNOWN` 读不到）。
     *
     * ⚠️ 它们**不进分母**：把"永远进不了 TESTING"的口算进分母，进度只会一直虚高且永远走不满。
     */
    val notTestablePorts: Int = 0,
    /** 按实测速率外推的剩余时间（毫秒）。**估算**，非设备上报；仅用于"约还需 x"这类措辞。 */
    val etaMs: Long = 0,
) {
    /** 真的下发过（这是"设备被写过"的唯一判据）。 */
    val ran: Boolean get() = state == STATE_RAN

    /**
     * 人话摘要（进结果 detail / 报告）。
     *
     * ⚠️ 三种结局各说各的事实，**不共用**一句话：把"没下发"说成"已执行"是
     *    本仓最忌讳的那种谎（面板会据此把旧值当成新结论）。
     */
    fun summary(): String =
        when (state) {
            STATE_RAN ->
                "下发成功：" + ports + " 个口 · 终态 " + (terminalState() ?: "未落定") +
                    " · 轮询 " + polls + " 次 · " + elapsedMs + " ms" + (if (stalled) "（判卡死，已放弃等待）" else "")
            STATE_SKIPPED -> "本轮未下发（" + (reason ?: "原因未知") + "）"
            STATE_FAILED -> "下发失败（" + (reason ?: "原因未知") + "）"
            else -> "结局未知（state=" + state + "）"
        }

    /**
     * 进度一句话（`已落定 N/M（不可测 K）`）；没下发或没有可测口时为 null。
     *
     * ⚠️ 与 [summary] 分开：summary 讲"这次下发成不成"，本方法讲"检测走到哪了"。
     *    合在一句里的后果是"下发成功"与"检测做完"被读成同一件事。
     */
    fun settleNote(): String? =
        if (ran && totalPorts > 0) "已落定 $settledPorts/$totalPorts（不可测 $notTestablePorts）" else null

    /** 多口时取"全部一致"的那个终态；不一致则给出众数并标注分歧。 */
    private fun terminalState(): String? {
        val states = statesByPort.values.toList()
        if (states.isEmpty()) return null
        val counts = states.groupingBy { it }.eachCount()
        val top = counts.entries.sortedByDescending { it.value }
        return if (top.size == 1) top.first().key else top.first().key + "（另有 " + (top.size - 1) + " 种取值）"
    }

    companion object {
        const val STATE_RAN: String = "ran"
        const val STATE_SKIPPED: String = "skipped"
        const val STATE_FAILED: String = "failed"
    }
}

/**
 * 检查项配置视图（§14 的读取侧）。
 *
 * ⚠️ 用视图接口而非 Map，是为了让"判据阈值只能来自配置"这条约束可检查：
 *    实现可以在 [raw] 里记录访问路径，用于测试"没有硬编码阈值"。
 */
interface CheckConfigView {
    fun get(key: String): String?

    fun getList(key: String): List<String>

    fun raw(): Map<String, Any?>
}

/** 检查报告（§15 的 `Report`）。 */
data class Report(
    val checkId: String,
    val results: List<com.oecm.southbound.model.CheckResult>,
)

/**
 * 南向协议插件。
 *
 * ⚠️ 承载【传输协议】，不承载设备域语义（§6.2 的接口归属纠错）：
 *    "getOxcLinkStates 不是协议操作"，故交叉方法不放这里。
 */
interface SouthboundProvider : Plugin {
    /** 协议标识，如 "netconf-ssh"。 */
    val protocol: String
}

// ============================================================================
// 能力接口（不属于上面任何一个 —— §6.2 的红线）
// ============================================================================

/**
 * 交叉管理能力（§6.2）。
 *
 * ⚠️⚠️ 【为什么它是独立能力接口，而不是 DeviceDriver 或 SouthboundProvider 的方法】
 *
 *  - 放 `DeviceDriver` → 每台设备的驱动（含普通交换机）都要实现 4 个 OXC 专用方法；
 *    交叉语义一变，所有驱动一起改版。
 *  - 放 `SouthboundProvider` → 把传输协议与设备域语义混在一个接口；
 *    `getOxcLinkStates` 本身不是协议操作，协议插件不该为业务模型变化而改版。
 *
 *  放独立能力接口后得到一个内网方案拿不到的性质：**优雅降级** ——
 *  不支持交叉的设备干脆不注册该能力，调用方拿到"能力不可用"（`null`），
 *  而不是一个抛 `NotImplementedError` 的驱动。
 *
 * ⚠️ 【对文档的一处刻意偏离，需在 DOC-EXCHANGE 提出】：
 *    文档写 `getExistingCross(dev): List<CrossRecord>`，但 §13.2（唯一权威）
 *    定义的是 `CrossLink`，全文并无 `CrossRecord` 定义。
 *    且 `OxcLinkState` 在文档中【也被引用但从未定义】。
 *    本实现统一采用 §13.2 的 [CrossLink]（它已含 src/dst/state/mode/atten，
 *    足以表达 §2 交叉感知三分类所需的一切），避免为同一概念造两份类型。
 */
interface CrossService {
    suspend fun getExistingCross(dev: DeviceRef): List<CrossLink>

    suspend fun addCrosses(
        dev: DeviceRef,
        list: List<CrossLink>,
    )

    suspend fun deleteCrosses(
        dev: DeviceRef,
        list: List<CrossLink>,
    )

    /**
     * 读交叉链路状态（§2 交叉感知的数据源）。
     *
     * ⚠️ 返回的 state 叶语义（§4.5 实测）：
     *  - 整条 link 缺席 = 无交叉
     *  - link 存在时两个 state 叶【恒在】，取值 ∈ {LINK_UP, LINK_DOWN}
     *  - `absent`（读不到）表示未知，**不得**当作 DOWN 或 UP
     *
     * ⚠️ `ONE_WAY` 的返向 `dst-src-state=LINK_DOWN` 是【设计正常态】——
     *    调用方必须区分方向，否则 ONE_WAY 业务会全量误报。
     */
    suspend fun getOxcLinkStates(dev: DeviceRef): List<CrossLink>

    companion object {
        /** 能力名与主版本 —— 供 provides / requires 引用，避免各处硬编码字符串。 */
        const val CAPABILITY_NAME = "cross-management"
        const val CAPABILITY_VERSION = "1.0.0"

        val capability: Capability get() = Capability(CAPABILITY_NAME, CAPABILITY_VERSION)
        val requirement: CapabilityRequirement get() = CapabilityRequirement(CAPABILITY_NAME, 1)
    }
}

/**
 * 交换机侧能力（C5，§11.4 待裁决项 —— 此处只落类型，不冻结用途）。
 *
 * ⚠️ §11.4 的 C5 明确：**P2 定红线，P3 定签名**。
 *    本接口现在只用来表达"交换机访问也必须走核心会话"这条红线，
 *    具体签名（是否独立能力接口 / 是否挂 SouthboundProvider 实现）留待 P3。
 *
 *    §11.4 记录的"双答同一结论"：
 *      ① 若"自带驱动" = 自建 SSH → 违反 §6.2；
 *      ② 若"自带驱动" = 仅声明 SPI、会话仍由核心开 → 必须有新接口。
 *    故无论内网怎么答，结论都是"要新接口且不许自建会话"。
 */
interface SwitchService {
    /** 交换机端口状态查询（§7 的 queryPortStatus）。 */
    suspend fun queryPortStatus(
        dev: DeviceRef,
        portName: String,
    ): Boolean

    /** LLDP 邻居查询（§7 的 queryLldpNeighbors）。 */
    suspend fun queryLldpNeighbors(dev: DeviceRef): List<String>

    /** 系统名查询（§7 的 getSysName）。 */
    suspend fun getSysName(dev: DeviceRef): String?

    companion object {
        const val CAPABILITY_NAME = "switch-access"
        const val CAPABILITY_VERSION = "1.0.0"

        val capability: Capability get() = Capability(CAPABILITY_NAME, CAPABILITY_VERSION)
        val requirement: CapabilityRequirement get() = CapabilityRequirement(CAPABILITY_NAME, 1)
    }
}
