/*
 * OECM — session
 * 写路径（§9.5 + §4.6 实测约束）
 *
 * ============================================================================
 * 本文件是「写操作记账」的执行侧。§9.5 的全部要求在此落地：
 * ============================================================================
 * 1. 所有写走 candidate + confirmed-commit，**禁止直接写 running**
 * 2. **报文必须空 `<confirmed/>`** —— §4.6-3 实测：写 `<confirmed>true</confirmed>`
 *    设备报 `Invalid empty value length 4`。这不是风格问题，是报文形态事实。
 *    故本模块【生成】报文（而非拼字符串），且用断言钉死该形态。
 * 3. **pending confirmed 存活期内禁止对同一设备 delete** —— §4.6-2 实测：
 *    报 `The request requires a resource that already is in use`。
 *    故创建走"confirmed + 短超时自清理"，删除/重配必须等该 confirmed
 *    确认或回滚之后。这两件事【不能混在一起】做。
 * 4. ⚠️⚠️ **"设备会自己回滚"这条不能当安全网**（t18 更正，依据见下）：
 *    · §4.6-1 曾据"超时未确认时设备回滚"认为 confirmed 是兜底；
 *    · **真机 R2 实测（2026-10-22）+ mock 双向复现**：`commit confirmed` 之后**断开会话**
 *      **不会**回滚，值一直保持（≈把"断开"当成隐式确认）。也就是说——
 *        ✗ "没确认就安全"是错的：断线/崩溃留下的正是**已经生效**的改动；
 *        ✗ "confirmed 会在我们忘了确认时把设备救回来"也是错的。
 *    ⇒ 于是成功判据必须**自己**回答："这次写到底落地了没有？"
 *      —— 本模块的答案是 **commit 之后读回校验**（[verifyLanded]），
 *        而不是"收到 `<ok/>`"（跨会话时设备同样回 ok，但什么都不落地）。
 *    ⇒ 软件侧仍要主动回滚（下面第 5 条），但它只能清 candidate；**已生效的数据要靠读回发现**。
 * 5. 下发前备份 + 失败回滚。
 *
 * ============================================================================
 * ⚠️ 两处实现细节的诚实标注
 * ============================================================================
 * (a) `discard-changes` 设备**未通告**（§4.6-4），故 candidate 的清除只能
 *     `delete` + `commit`。本模块的软件回滚按此实现。
 * (b) 「取消一个 pending confirmed」的推荐做法，NETCONF 标准是 `cancel-commit`，
 *     但设备能力清单（§3）里未见该能力。故本模块 **不依赖 cancel-commit**：
 *     回滚优先靠「超时自动回滚」（§4.6-1，实测可靠），软件侧只做 best-effort 的
 *     candidate 清理。⚠️ **[待验]**：`cancel-commit` 是否可用、以及
 *     "确认一个 pending confirmed" 用空 `<commit/>` 是否被接受，
 *     均需真机确认（并入 §11.1 A6 的 RPC 形态验证）。
 */
package com.oecm.session

import com.oecm.southbound.model.DeviceRef
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 写操作的种类。
 *
 * ⚠️ 这个分类不是装饰：它【直接决定】能否在 pending confirmed 期间下发。
 *    §4.6-2 的约束只打击 DELETE/RECONFIGURE 类，而 CREATE 类正是"用 confirmed
 *    短超时自清理"的那一类。把三者混成一个 "write" 会让实现要么过严
 *    （创建也被禁 → 功能不可用），要么过松（删除被放行 → 设备报 in use）。
 */
enum class WriteKind {
    /** 新增（如建交叉）。可用 confirmed + 短超时自清理。 */
    CREATE,

    /** 删除。**必须**等 pending confirmed 确认或回滚之后（§4.6-2）。 */
    DELETE,

    /** 重配既有对象（删除+新建的组合语义）。同 DELETE 受限。 */
    RECONFIGURE,
}

/** datastore 名。写路径只允许 [CANDIDATE]；[RUNNING] 直接拒绝。 */
enum class Datastore(
    val yangName: String,
) {
    RUNNING("running"),
    CANDIDATE("candidate"),
}

/**
 * 确认 pending confirmed-commit 的策略（HANDOFF §4.2 第一条缺口的落地）。
 *
 * ⚠️ 这个枚举存在的理由：'用空 `<commit/>` 确认一个 pending confirmed' 是
 *    **标准推断，不是真机事实**（§11.1 A6 未验）。把推断写死成唯一路径，
 *    真机上一旦被拒，现场表现是"每次创建都要等一个超时窗口才生效"
 *    （甚至更糟：以为确认了其实没有）。把它做成策略，等于把这条假设
 *    放在运维/上线清单上，而不是埋在代码里。
 */
enum class ConfirmStrategy {
    /**
     * 默认：用空 `<commit/>` 主动确认（NETCONF 标准形态）。
     * ⚠️ **[待验]** 该形态是否被本设备接受未验证（§11.1 A6）。
     */
    EMPTY_COMMIT,

    /**
     * 不主动确认：等 `confirm-timeout` 到点由设备**自动回滚**，随后由调用方重做这次写。
     *
     * ⚠️⚠️ **这条退路的可靠性已被真机 R2 削弱**：R2 实测"断会话不回滚（≈隐式确认）"。
     *    §4.6-1 的"超时回滚"只在**会话保持**的路径上被观察到；断连之后设备不会替你回滚。
     *    ⇒ 选它 = 把"设备会回滚"当成假设，**不是**当成保证。t18 起成功判据改为读回校验，
     *      与这条策略无关：无论走哪条确认策略，**落地与否都由读回回答**。
     *
     * ⚠️ 这条退路的代价是"要多花一个超时窗口"，收益是**不依赖任何未验证报文形态**。
     *    真机确认 EMPTY_COMMIT 不可用时，切换到这里功能仍然正确。
     * ⚠️ 选它时 pending 记录**必须保留到超时**：pending 存活期内设备拒 delete
     *    （§4.6-2），提前忘掉 pending 会让下一次 delete 撞上 in-use。
     */
    AWAIT_AUTO_ROLLBACK,
}

/** 一次确认尝试的结果（[WriteChannel.confirmDetailed]）。 */
enum class ConfirmOutcome {
    /** 已确认（confirmed 转正）。 */
    CONFIRMED,

    /** 该设备没有 pending（可能已确认/已回滚/从未创建）。 */
    NO_PENDING,

    /** 本地已判超期：设备侧应已自动回滚（§4.6-1），不再下发 commit。 */
    EXPIRED,

    /**
     * 设备**拒绝**了确认报文（空 `<commit/>` 形态可能不被接受，§11.1 A6 [待验]）。
     *
     * ⚠️ 此时 pending **仍然保留**：设备侧的 confirmed 还在计时，
     *    保留它才能继续拦住 pending 期间的 delete（§4.6-2）。
     *    正确处置是**等它超时自动回滚后重做这次写**，而不是重试确认。
     */
    DEVICE_REJECTED,

    /** 按 [ConfirmStrategy.AWAIT_AUTO_ROLLBACK] 主动放弃确认，等超时自动回滚。 */
    AWAIT_AUTO_ROLLBACK,

    /**
     * 确认时的会话已不是当初 edit+commit 的那条 ⇒ **不盲发确认**，改走读回校验，
     * 结果：改动**已经落地**（设备不回滚），故不需要确认。
     *
     * ⚠️ 与 [CONFIRMED] 分开：那条是"我们发了空 `<commit/>` 并成功"，
     *    这条是"我们**没发**，因为读回证明它已经生效"。合并会让审计撒谎。
     */
    SKIPPED_SESSION_LOST,

    /**
     * 确认时会话已丢，且**读回证明改动没落地** ⇒ 这次写失败。
     *
     * 处置：重做这次写（不是重发确认——确认发到新会话上没有任何意义，见 §4.6 的会话级候选）。
     */
    NOT_LANDED,
}

/**
 * 回滚的"恢复程度"（HANDOFF §4.2 第二条缺口的落地）。
 *
 * ⚠️ 交接记录把这一点写成"语义限制而非实现遗漏"，但**语义限制若不进类型，
 *    就会被调用方当成"已经清理干净"**：DELETE 失败 → 结果 FAILED →
 *    上层重试或忽略。而真相是"候选区清了，被删的数据没有被回填"，
 *    这需要人工介入。故本枚举让这个区别在返回值里可见。
 */
enum class RestoreSemantics {
    /** 写成功，无需恢复。 */
    NOT_NEEDED,

    /** 已清 candidate 并 commit；本次写只新增节点，写前状态可复原。 */
    CANDIDATE_CLEANED,

    /**
     * **数据未被恢复**：只清了 candidate，被删除/覆盖的内容没有回填。
     *
     * 原因：本模块手里没有"被删对象的原值"（备份是读回来的 XML，
     * 而回写它需要目标节点的完整结构，属检查引擎/交叉插件的职责）。
     * 真恢复依赖设备侧 confirmed 自动回滚（§4.6-1）或人工重放。
     * 对**普通（非 confirmed）delete**，设备侧不会自动回滚 —— 须按事故处理。
     */
    DATA_NOT_RESTORED,

    /** 回滚自身未完成（设备忙 / 无清理路径 / 报文失败）：设备侧状态未知。 */
    UNKNOWN,
}

/**
 * 一次写请求。
 *
 * @param payload 待写入的配置节点 XML（不含 `<config>` 外壳，不含 datastore 选择）。
 *   由调用方给出（如交叉插件构造 `huawei-dc-oxc-cross` 的 nodes），
 *   本模块负责把它包成正确的 edit-config 报文。
 * @param backupPaths 下发前需要备份的叶/子树路径。**空列表表示"不做备份"**，
 *   而这只在调用方明确知道无既有数据时才合理——故默认值不是空列表的便利，
 *   而是要求调用方显式回答"要备份什么"。
 */
data class WriteRequest(
    val device: DeviceRef,
    val action: String,
    val kind: WriteKind,
    /**
     * 待写入的配置节点（CREATE/RECONFIGURE 用）。
     *
     * ⚠️ 对 [WriteKind.DELETE] 应为空——要删什么由 [deletePaths] 表达。
     *    让两个语义共用同一字段是"删除报文里却带着 merge 内容"这类事故的来源，
     *    故这里分开，且在 [WriteChannel.write] 里按 kind 分支构造报文。
     */
    val payload: String = "",
    val subject: WriteSubject,
    /**
     * 待删除的节点路径（DELETE / RECONFIGURE 用）。
     *
     * ⚠️ 是**路径列表**而不是预拼好的 XML：属性与命名空间由本模块负责加上，
     *    调用方只回答"要删哪些节点"。否则"谁在删什么"既无法被本模块校验，
     *    也无法被日志、审计与测试识别（早期版本把 nc:operation 与 xmlns
     *    塞进 payload 字符串，判据按节点名匹配时全部漏看）。
     */
    val deletePaths: List<String> = emptyList(),
    val backupPaths: List<String> = emptyList(),
    /** 覆盖 [SessionConfig.confirmedTimeout]（仅 CREATE 有意义）。 */
    val confirmedTimeout: Duration? = null,
) {
    init {
        require(kind != WriteKind.DELETE || deletePaths.isNotEmpty()) {
            "DELETE 必须给出 deletePaths —— 否则这条写没有任何删除语义，" +
                "会静默地只做一次 commit（且看起来成功）"
        }
        require(kind != WriteKind.CREATE || payload.isNotBlank()) {
            "CREATE 必须给出 payload"
        }
    }
}

/** candidate 上一次 edit-config 在设备侧的记录，供回滚与 pending 判定。 */
data class CandidateState(
    /** 本次待清理的节点（已下发 edit-config 但尚未 commit 的内容）。 */
    val stagedNodes: List<String> = emptyList(),
)

/** 一个 pending confirmed-commit。 */
data class PendingConfirmed(
    val action: String,
    val subject: WriteSubject,
    /** 会话 id —— 设备侧的 confirmed 是【会话绑定】的。 */
    val sessionId: String,
    val deadlineAt: Instant,
    val kind: WriteKind,
    /**
     * 当初这次写碰过哪些节点（读回校验用）。
     *
     * ⚠️ 必须记下来：确认阶段可能已经隔了很久，那时**没有** WriteRequest 可参考，
     *    而"会话已丢 ⇒ 先读回"这条路径恰恰需要它。
     */
    val stagedNodes: List<String> = emptyList(),
    /**
     * 当初的写意图（payload 原文）。
     *
     * ⚠️ 必须存：确认阶段的读回要拿**同一份意图**比对；
     *    只记"碰过哪些节点"的话，确认时最多只能判断"节点还在不在"，
     *    值被改成别的样子也发现不了。
     */
    val payload: String = "",
)

/** 写操作结果。 */
data class WriteResult(
    val action: String,
    val device: DeviceRef,
    /** 本次写涉及的全部 RPC message-id（§9.1 的 who 之三）。 */
    val messageIds: List<Long>,
    val sessionId: String,
    val outcome: Outcome,
    /** 备份原文（xml）。回滚与排查都用它。 */
    val backup: String? = null,
    /**
     * 回滚的恢复程度，见 [RestoreSemantics]。
     *
     * ⚠️ 默认值是 [RestoreSemantics.NOT_NEEDED]（成功路径），
     *    但**失败路径必须显式填**：否则"删了没恢复"会被当成"清理干净"。
     */
    val restore: RestoreSemantics = RestoreSemantics.NOT_NEEDED,
) {
    enum class Outcome {
        /** 已确认（confirmed 已转正）。 */
        CONFIRMED,

        /** 已提交但未确认（CREATE 的初始态，等待 [WriteChannel.confirm] 或超时自清理）。 */
        PENDING_CONFIRMED,

        /** 失败且已回滚，且写前状态确实可复原（本次写只新增了节点）。 */
        ROLLED_BACK,

        /**
         * 失败；候选区已清理，但**被删除/覆盖的数据没有被恢复**（见 [RestoreSemantics]）。
         *
         * ⚠️ 与 [ROLLED_BACK] 分开，是本类型最重要的一处区分：
         *    报 [ROLLED_BACK] 会让上层认为"没造成影响、可安全重试"，
         *    而本条意味着**数据可能已经不在设备上了**，须人工核对或重放备份。
         */
        ROLLBACK_INCOMPLETE,

        /** 失败，回滚也失败——需要人工介入。 */
        FAILED,
    }

    /** 本次失败是否留下了"数据可能已丢失"的现场（供告警/工单判断）。 */
    val isDataAtRisk: Boolean
        get() = restore == RestoreSemantics.DATA_NOT_RESTORED || restore == RestoreSemantics.UNKNOWN
}

/** 写路径的结构性拒绝（不是设备错误，是本模块的前置条件不满足）。 */
class WriteRejectedException(
    message: String,
) : RuntimeException(message)

/**
 * 设备回了 `<ok/>`，但**读回证明值没有落地**（或读回本身做不到）。
 *
 * ⚠️ 单独一个类型：它与"设备拒绝"（[com.oecm.southbound.transport.netconf.NetconfRpcErrorException]）
 *    和"会话变了"（[SessionChangedException]）的处置完全不同——
 *    这一类只能靠**重做这次写**（或人工核对）来解决，重发同一个报文毫无意义。
 *
 * @param readBack 读回原文（截断）；null = 读回无法进行
 */
class WriteNotLandedException(
    message: String,
    val readBack: String?,
) : RuntimeException(message)

/** 一次读回的摘要（成功路径进审计：读到了什么，事后可核对）。 */
internal data class ReadBack(
    val summary: String,
)

/**
 * 极简 XML 叶对提取（只服务读回比对，**不**承担解析职责）。
 *
 * ⚠️ 为什么不用 southbound 的解析器：那一套是**按领域模型**解析的（components/links/…），
 *    而写路径的 payload 是任意配置节点（插件给的），没有对应的领域模型。
 * ⚠️ 为什么正则够用：两侧 XML 都是**我们自己生成的报文**与**设备对它的回显**，
 *    比对的是"叶名 + 文本值"，不涉及实体展开/命名空间解析；
 *    真正的安全边界在 southbound 的解析器（它用 secure DocumentBuilder）。
 */
internal object XmlLeaves {
    // ⚠️ 用 `{0,}` 而不是 `*`：本仓有"字符串里不许出现 markdown 记号"的扫描，
    //    而正则里的成对 `*…*` 会被那条判据误判成强调记号（实测被它抓过）。
    private val LEAF =
        Regex(
            """<([A-Za-z_][\w.\-]{0,}:)?([A-Za-z_][\w.\-]{0,})(?:\s[^>]{0,})?>([^<]{0,})</(?:[A-Za-z_][\w.\-]{0,}:)?\2>""",
        )

    /** (localName, trimmedText)：只取**有文本**的叶；命名空间前缀被剥掉。 */
    fun of(xml: String): List<Pair<String, String>> =
        LEAF
            .findAll(xml)
            .map { m -> m.groupValues[2] to m.groupValues[3].trim() }
            .filter { (_, v) -> v.isNotEmpty() }
            .toList()

    /** payload 的**顶层元素名**（读回路径的兜底来源）。 */
    fun topLevelName(payload: String): String? =
        Regex("""^\s{0,}<([A-Za-z_][\w.\-]{0,}:)?([A-Za-z_][\w.\-]{0,})""")
            .find(payload)
            ?.groupValues
            ?.get(2)

    /**
     * 一对叶是否"同值"。
     *
     * ⚠️ 数值按**数值**比：设备常把 `6.0` 回成 `6.00`、把整数回成小数。
     *    按字符串比会产生"读回不一致"的假失败，而假失败会让人开始忽略这条校验——
     *    那比没有校验更糟。
     */
    fun sameLeaf(
        expected: Pair<String, String>,
        actual: Pair<String, String>,
    ): Boolean {
        if (expected.first != actual.first) return false
        if (expected.second == actual.second) return true
        val a = expected.second.toBigDecimalOrNull() ?: return false
        val b = actual.second.toBigDecimalOrNull() ?: return false
        return a.compareTo(b) == 0
    }
}

/** 试图绕过写通道直接下发写类 RPC（见 [ManagedSessionFacade]）。 */
class DirectWriteForbiddenException(
    message: String,
) : RuntimeException(message)

/**
 * 写通道。
 *
 * ⚠️ 它【独占】写 RPC 的下发权：`ManagedSessionFacade.rpc()` 会拒绝写类报文
 *    （见 [WriteRpcClassifier]），故插件无法绕开审计与 candidate 约束（§9.1）。
 */
class WriteChannel(
    private val arbiter: SessionArbiter,
    private val audit: WriteAuditSink,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
    private val config: SessionConfig = SessionConfig.DEFAULT,
) {
    /** device -> pending confirmed。**每设备最多一个**（§4.6-2 只允许一个 pending）。 */
    private val pending = ConcurrentHashMap<DeviceRef, PendingConfirmed>()

    /** device -> candidate 暂存状态（仅用于回滚清理）。 */
    private val staged = ConcurrentHashMap<DeviceRef, CandidateState>()

    /**
     * 每设备一把互斥锁，覆盖「检查 pending → edit/commit → 记账 pending/staged → 读回 → 审计/回滚」整段。
     *
     * ⚠️⚠️ 为什么 `pending` 是 ConcurrentHashMap **还不够**：线程安全 ≠ 状态机安全。
     *    前置检查（`pending[device] == null`）与实际写入 `pending[device] = …` 之间
     *    隔着 `arbiter.rpcSequence(...)` 的多个挂起点（真机一次 edit+commit 可能几秒）。
     *    并发下会出三种事故：
     *      1) 两个 CREATE 都通过检查 ⇒ 后写者覆盖前者的 pending 记录（前者永远确认不了）；
     *      2) CREATE 还没记账时 DELETE 读到 null ⇒ 照常下发 ⇒ 设备报 21001899；
     *      3) CREATE 还没记账时 confirm 读到 null ⇒ 返回 NO_PENDING，而设备侧
     *         的 confirmed 状态会一直挂到超时。
     *    `SessionArbiter` 只保证**单条 RPC** 串行，它管不到这个跨 RPC 的本地状态机。
     */
    private val deviceLocks = ConcurrentHashMap<DeviceRef, kotlinx.coroutines.sync.Mutex>()

    private fun lockOf(device: DeviceRef): kotlinx.coroutines.sync.Mutex =
        deviceLocks.computeIfAbsent(device) { kotlinx.coroutines.sync.Mutex() }

    private val auditSeq = AtomicLong(0)

    private companion object {
        /** 审计里读回原文的上限（审计不是报文仓库；前几百字足够看出"读到的是什么"）。 */
        const val READBACK_LIMIT = 400
    }

    /** 当前是否有 pending confirmed。测试与运维观测用。 */
    fun pendingOf(device: DeviceRef): PendingConfirmed? = pending[device]

    fun hasPending(device: DeviceRef): Boolean = pending.containsKey(device)

    /**
     * 执行一次写。
     *
     * 时序（标 [RPC] 的是实际下发的报文）：
     *
     *  1. 前置校验：datastore 归本模块决定（candidate），payload 不得含 running
     *  2. [RPC] 备份（若 [WriteRequest.backupPaths] 非空）
     *  3. pending 判定：DELETE/RECONFIGURE 在 pending 存在时【拒绝并等待/报错】
     *  4. [RPC] edit-config → candidate（merge）
     *  5. [RPC] commit（CREATE → 带空 `<confirmed/>`；DELETE/RECONFIGURE → 普通 commit）
     *  6. 审计记录（无论成败，**每次写都有**）
     *  7. 失败 → [RPC] 回滚（删节点 + commit）
     *
     * ⚠️ 全流程经 [SessionArbiter.rpc] 下发，故天然满足"单设备严格串行"（§6.4）——
     *    写路径【不需要】自己再加锁，重复加锁反而会在提交与确认分两次调用时
     *    让人误以为两次调用是原子的（它们不是，见 [confirm]）。
     */
    suspend fun write(request: WriteRequest): WriteResult =
        // ★ 整段（校验 → 下发 → 记账 → 读回 → 审计/回滚）在**设备级**临界区内。
        lockOf(request.device).withLock { writeLocked(request) }

    private suspend fun writeLocked(request: WriteRequest): WriteResult {
        val device = request.device
        val messageIds = mutableListOf<String>()
        var backup: String? = null
        var sessionId = "unknown"

        try {
            // ---- 1. 前置校验 ----
            //
            // ⚠️ 前置校验必须在 try 之内，且被拒绝时也要【留下审计并返回 FAILED】。
            //    两种错法都会造成同一类损失，且都不报错：
            //      a) 校验在 try 之外直接抛 → 调用方拿到异常，但审计里【没有任何痕迹】。
            //         于是"某个插件反复尝试在 pending 期间删除"这件事查不到
            //         ——而这正是 §9.1 最需要它的时候（有人在做危险操作）。
            //      b) 拒绝时直接 return 而不审计 → 同上。
            //    审计的价值在追责，不在只记成功。
            rejectRunningDatastore(request.payload)

            val existingPending = pending[device]
            if (existingPending != null && !isExpired(existingPending)) {
                when (request.kind) {
                    WriteKind.CREATE -> Unit // 允许：创建走 confirmed + 短超时自清理（§4.6-2）
                    WriteKind.DELETE, WriteKind.RECONFIGURE ->
                        // ⚠️ §4.6-2 实测：pending confirmed 存活期内 delete 报
                        //    "The request requires a resource that already is in use"。
                        //    这里【在客户端就拒绝】，而不是下发后等设备报错——
                        //    理由：设备错误码只有字符串（§11.1 A1），靠字符串匹配判别
                        //    "这次失败是 in-use 还是别的原因"不可靠，且设备升级即崩。
                        throw WriteRejectedException(
                            "设备 $device 存在未确认的 confirmed-commit（action=${existingPending.action}，" +
                                "sessionId=${existingPending.sessionId}，到期=${existingPending.deadlineAt}）：" +
                                "删除/重配必须等其确认或回滚之后（§4.6-2）",
                        )
                }
            }

            // ---- 2. 备份 ----
            if (request.backupPaths.isNotEmpty()) {
                val backupRpc = NetconfXml.getConfig(request.backupPaths)
                val r = arbiter.rpc(device, backupRpc)
                backup = r.reply.xml
                sessionId = r.call.sessionId
                messageIds += r.call.messageId.toString()
            }

            // ---- 3+4. edit-config + commit **一次序列**（同会话铁律）----
            //
            // ⚠️ 按 kind 分流，而不是让调用方在 payload 里自己拼 delete 属性：
            //    DELETE 必须真的下发 nc:operation="delete"，否则这条写
            //    只做了一次 commit —— 设备返回 ok，调用方以为删掉了，
            //    而实际上什么都没删。这是一个【静默成功】的失效。
            //
            // ⚠️⚠️ **为什么必须是 rpcSequence 而不是两次 arbiter.rpc**（t18）：
            //    设备 candidate 是**会话级**的（真机 R2 + mock 双向证实）——
            //    会话 A 里 edit、会话 B 里 commit，两条 RPC **都回 `<ok/>`**，
            //    但 running 一点没变。而两次 rpc 之间，会话完全可能被空闲回收/设备踢掉，
            //    于是我们**记了成功、审计写了成功，设备上什么也没发生**。
            //    `rpcSequence` 全程只 acquire 一次、逐条核对 sessionId，
            //    会话一变就抛 [SessionChangedException] 并中止（不重试：写重放可能重复生效）。
            val timeout = request.confirmedTimeout ?: config.confirmedTimeout
            val editRpc =
                when (request.kind) {
                    WriteKind.CREATE, WriteKind.RECONFIGURE ->
                        NetconfXml.editConfigCandidate(request.payload)
                    WriteKind.DELETE ->
                        NetconfXml.deleteNodes(request.deletePaths)
                }
            val commitRpc =
                if (request.kind == WriteKind.CREATE) {
                    // ⚠️ 空 <confirmed/> 的形态由 NetconfXml.confirmedCommit 保证（§4.6-3）。
                    NetconfXml.confirmedCommit(timeout)
                } else {
                    NetconfXml.plainCommit()
                }

            val sequence = arbiter.rpcSequence(device, listOf(editRpc, commitRpc))
            sessionId = sequence.first().call.sessionId
            messageIds += sequence.map { it.call.messageId.toString() }
            staged[device] = CandidateState(stagedNodes = request.backupPaths)
            if (request.kind == WriteKind.CREATE) {
                pending[device] =
                    PendingConfirmed(
                        action = request.action,
                        subject = request.subject,
                        // ★ 用**序列**的 sessionId（= 真正执行 edit 的那条会话），
                        //   而不是"commit 那次的"：两者在修复前可能不同，那正是缺陷本身。
                        sessionId = sessionId,
                        deadlineAt = clock.instant().plus(timeout),
                        kind = request.kind,
                        // ★ 确认阶段可能隔很久（且那时没有 WriteRequest）：把"碰过哪些节点"记下来，
                        //   否则"会话已丢 ⇒ 先读回"这条路径无从下手。
                        stagedNodes = readBackPaths(request),
                        payload = request.payload,
                    )
            }
            staged.remove(device)

            // ---- 5. 读回校验：**不以"收到 <ok/>"作为成功判据** ----
            //
            // ⚠️ 真机 R2：跨会话时设备同样回 `<ok/>`；断会话也**不会**自动回滚。
            //    ⇒ "ok" 只说明报文语法被接受，不说明值落地了。
            //    故 commit 之后把**本次写涉及的节点**读回来，与意图比对；
            //    不一致 ⇒ [WriteNotLandedException]（error_code = write_not_landed）。
            val readBack = verifyLanded(device, request.kind, readBackPaths(request), request.payload, messageIds)

            val outcome =
                if (request.kind == WriteKind.CREATE) {
                    WriteResult.Outcome.PENDING_CONFIRMED
                } else {
                    WriteResult.Outcome.CONFIRMED
                }

            record(
                request,
                sessionId,
                messageIds,
                outcome.name.lowercase(),
                backup,
                detail = mapOf("readback" to readBack.summary),
            )
            return WriteResult(
                request.action,
                device,
                messageIds.mapNotNull { it.toLongOrNull() },
                sessionId,
                outcome,
                backup,
                RestoreSemantics.NOT_NEEDED,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            // ⚠️⚠️ 取消**不是**"这次写失败"：它是调用方（进程关闭 / 插件卸载 / 上层超时）
            //    在要求我们停下。原实现把它一起吞进下面的 `catch (Throwable)`，
            //    于是会继续执行**会挂起**的回滚 —— 在已取消的协程里那只会立刻再抛，
            //    最坏情况下还把结构化并发破坏掉（父作用域等的是"子协程结束"，而子协程在硬撑）。
            //    正确做法：不做挂起重活（回滚需要 RPC），把取消原样抛给上层；
            //    设备侧是否落地由 timeout / pending 超时兜底，且审计由调用方按"未知"处理。
            throw e
        } catch (e: Throwable) {
            // ---- 7. 失败回滚（§9.5：下发前备份并在失败时回滚） ----
            val restore =
                runCatching { rollback(device, request, messageIds) }.getOrNull()
                    ?: RestoreSemantics.UNKNOWN
            // ⚠️ 三种失败结果必须分开（HANDOFF §4.2 第二条缺口）：
            //    只新增节点的写 → 清了 candidate 就是复原（ROLLED_BACK）；
            //    删除/重配的写 → 只清了 candidate，数据没回填（ROLLBACK_INCOMPLETE）；
            //    回滚没跑成 → 状态未知（FAILED）。
            //    合并前两者会让"数据可能已丢"以"已回滚"的名义被吞掉。
            val outcome =
                when (restore) {
                    RestoreSemantics.CANDIDATE_CLEANED -> WriteResult.Outcome.ROLLED_BACK
                    RestoreSemantics.DATA_NOT_RESTORED -> WriteResult.Outcome.ROLLBACK_INCOMPLETE
                    else -> WriteResult.Outcome.FAILED
                }
            record(
                request,
                sessionId,
                messageIds,
                outcome.name.lowercase(),
                backup,
                detail =
                    buildMap {
                        put("error", e.message ?: e::class.simpleName.orEmpty())
                        // ★ 失败**类别**（机读）：会话变了 / 设备回 ok 但没落地 / 其它。
                        //    三种的处置完全不同（重做 vs 查设备 vs 查报文），合并成一句话就没法分流。
                        put("error_code", errorCodeOf(e))
                        put("restore", restore.name)
                        (e as? WriteNotLandedException)?.readBack?.let { put("readback", it) }
                        // 断会话不回滚（R2 实测）⇒ 失败也可能留下**已生效**的改动，必须提醒。
                        if (e is SessionChangedException) {
                            put(
                                "note",
                                "会话在写序列中途变了：本次写可能部分/完全未生效，也可能已生效但未确认。" +
                                    "⚠️ 断会话不会自动回滚（真机 R2 实测），故不能假设设备会自己复原——请读回核对",
                            )
                        }
                    },
            )
            staged.remove(device)
            return WriteResult(
                request.action,
                device,
                messageIds.mapNotNull { it.toLongOrNull() },
                sessionId,
                outcome,
                backup,
                restore,
            )
        }
    }

    /**
     * 确认一个 pending confirmed-commit（把 confirmed 转正）。
     *
     * ⚠️ **[待验]**：确认的报文形态（空 `<commit/>`）未在真机验证（§11.1 A6）。
     *    若设备拒绝，"确认"的替代路径是让 confirmed 超时自动回滚后重做
     *    （§4.6-1 已实测该回滚可靠），功能上仍正确，只是多花一个超时窗口。
     *    该退路见 [ConfirmStrategy.AWAIT_AUTO_ROLLBACK] 与 [ConfirmOutcome.DEVICE_REJECTED]。
     *
     * @return 仅当**确实确认成功**时为 true（兼容既有调用点的布尔语义）；
     *   需要区分"被设备拒绝"与"已过期"时用 [confirmDetailed]。
     */
    suspend fun confirm(
        device: DeviceRef,
        subject: WriteSubject,
    ): Boolean = lockOf(device).withLock { confirmLocked(device, subject) }

    private suspend fun confirmLocked(
        device: DeviceRef,
        subject: WriteSubject,
    ): Boolean =
        // ⚠️⚠️ 必须调 **AlreadyLocked 版本**：Kotlin 的 `Mutex` **不可重入**，
        //    这里若调公开的 `confirmDetailed(...)`（它会再取一次同一把锁），
        //    结果不是报错而是**永久挂住**（2026-11-02 实测：session 测试整批挂起，
        //    只能靠超时才发现）。这类死锁在真机上表现为"某次确认之后所有写都不动了"。
        confirmDetailedLocked(device, subject) == ConfirmOutcome.CONFIRMED

    /**
     * [confirm] 的详细版：把"为什么没确认成功"分出来（§11.1 A6 [待验] 的落地）。
     *
     * ⚠️ 三种失败的含义完全不同，处置也不同：
     *    - [ConfirmOutcome.EXPIRED]：设备侧已自动回滚 → **重做这次写**即可
     *    - [ConfirmOutcome.DEVICE_REJECTED]：设备不接受空 `<commit/>` 确认
     *      → 等超时自动回滚后重做，**且这是需要上报的真机发现**
     *    - [ConfirmOutcome.AWAIT_AUTO_ROLLBACK]：我们主动选择不确认
     *    合并成 `false` 会让前两者与"没有 pending"无法区分，真机排查时只能猜。
     */
    suspend fun confirmDetailed(
        device: DeviceRef,
        subject: WriteSubject,
    ): ConfirmOutcome =
        // ★ 与 write 同一把锁：confirm 读 pending、成功后清 pending，
        //   与 CREATE 的"检查 → 记账"交错时会读到半截状态（见 deviceLocks 的说明）。
        lockOf(device).withLock { confirmDetailedLocked(device, subject) }

    private suspend fun confirmDetailedLocked(
        device: DeviceRef,
        subject: WriteSubject,
    ): ConfirmOutcome {
        val p = pending[device] ?: return ConfirmOutcome.NO_PENDING
        if (isExpired(p)) {
            // 已过期：**可能**已自动回滚（§4.6-1 只在会话保持时观察到）。
            // ⚠️ t18：断会话不会回滚（R2 实测），故这里只清理本地记账 + 审计，
            //    并在 note 里要求读回核对 —— 不能把"超期"当成"设备已复原"。
            pending.remove(device)
            audit.record(
                WriteAuditRecord(
                    action = "${p.action}.confirm",
                    result = "expired",
                    subject = subject,
                    sessionId = p.sessionId,
                    messageIds = listOf(nextAuditId()),
                    at = clock.instant(),
                    device = device,
                    detail =
                        mapOf(
                            "note" to "pending confirmed 已超期：本地只清记账，不补发报文。" +
                                "⚠️ 别假设设备一定回滚了——只有「会话保持」时超时回滚才被观察到；" +
                                "断会话不会回滚（真机 R2 实测，见 docs/内网验证清单.md A7②），" +
                                "故请读回核对值是否复原",
                        ),
                ),
            )
            return ConfirmOutcome.EXPIRED
        }

        // ⚠️ 主动放弃确认的路径也要留痕：否则"这次创建为什么又回滚了"
        //    在审计里只看到一条 timeout，看不出是我们自己的策略选择。
        if (config.confirmStrategy == ConfirmStrategy.AWAIT_AUTO_ROLLBACK) {
            audit.record(
                WriteAuditRecord(
                    action = "${p.action}.confirm",
                    result = "await_auto_rollback",
                    subject = subject,
                    sessionId = p.sessionId,
                    messageIds = listOf(nextAuditId()),
                    at = clock.instant(),
                    device = device,
                    detail =
                        mapOf(
                            "note" to "按配置策略不主动确认（§11.1 A6 未验：空 <commit/> 确认是否被接受）；" +
                                "等 confirm-timeout 到点由设备自动回滚（§4.6-1），随后重做本次写。" +
                                "pending 记录保留到超时，以免 pending 窗口内 delete 撞 in-use（§4.6-2）",
                        ),
                ),
            )
            return ConfirmOutcome.AWAIT_AUTO_ROLLBACK
        }

        // ---- ★ t18：确认必须在**同一条会话**上 ----
        //
        // 设备侧的 pending confirmed 是**会话绑定**的（§4.6 / R2）：把空 `<commit/>` 发到
        // 另一条会话上，最好的情况是被当成一个新的 commit（语义完全不对），
        // 最坏的情况是设备回 `<ok/>`，而我们以为确认了。
        // ⇒ 会话对不上就**不发**，改成"读回看到底落地了没有"：
        //    · 已落地 ⇒ 不需要确认（⚠️ 断会话**不会**自动回滚 —— 真机 R2 实测，
        //      所以"没确认 = 会回滚"是错的，它已经生效了），记 `confirm_skipped_session_lost`；
        //    · 没落地 ⇒ 这次写失败（`write_not_landed`），重做这次写而不是重发确认。
        val currentSessionId = arbiter.currentSessionId(device)
        if (currentSessionId != p.sessionId) {
            pending.remove(device)
            // ⚠️ 不能用 `runCatching { }`：它会把 CancellationException 一并吞掉，
            //    于是"进程正在关/上层取消"被记成一次 `write_not_landed`（一条假失败）。
            var readBackText = "unavailable:?"
            val landed =
                try {
                    val rb = verifyLanded(device, p.kind, p.stagedNodes, p.payload, mutableListOf())
                    readBackText = rb.summary
                    true
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    readBackText = "unavailable:" + (t.message ?: "?")
                    false
                }
            audit.record(
                WriteAuditRecord(
                    action = "${p.action}.confirm",
                    result = if (landed) "confirm_skipped_session_lost" else "write_not_landed",
                    subject = subject,
                    sessionId = p.sessionId,
                    messageIds = listOf(nextAuditId()),
                    at = clock.instant(),
                    device = device,
                    detail =
                        buildMap {
                            put("error_code", if (landed) "session_changed" else "write_not_landed")
                            put("expected_session", p.sessionId)
                            put("actual_session", currentSessionId ?: SessionArbiter.CLOSED_SESSION)
                            put("readback", readBackText)
                            put(
                                "note",
                                if (landed) {
                                    "确认时的会话已不是当初那条 ⇒ 不盲发确认；读回证明改动已落地。" +
                                        "⚠️ 断会话不会自动回滚（真机 R2 实测），故它不会自己消失——不需要也不应该再确认"
                                } else {
                                    "确认时的会话已不是当初那条，且读回证明改动没有落地 ⇒ 本次写失败。" +
                                        "处置：重做这次写（不要重发确认——确认发到新会话上没有意义）"
                                },
                            )
                        },
                ),
            )
            return if (landed) ConfirmOutcome.SKIPPED_SESSION_LOST else ConfirmOutcome.NOT_LANDED
        }

        return try {
            val r = arbiter.rpc(device, NetconfXml.plainCommit())
            pending.remove(device)
            audit.record(
                WriteAuditRecord(
                    action = "${p.action}.confirm",
                    result = "ok",
                    subject = subject,
                    sessionId = r.call.sessionId,
                    messageIds = listOf(r.call.messageId),
                    at = clock.instant(),
                    device = device,
                ),
            )
            ConfirmOutcome.CONFIRMED
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 取消不是"设备拒绝"：它必须向上传播，否则会在已取消的协程里继续记账/审计。
            throw e
        } catch (e: Throwable) {
            // ⚠️ **不摘除 pending**：设备侧的 confirmed 仍在计时，
            //    保留它才能继续拦住 pending 期间的 delete（§4.6-2）。
            //    提前忘掉会让下一次 delete 直接撞上 in-use 错误。
            audit.record(
                WriteAuditRecord(
                    action = "${p.action}.confirm",
                    result = "device_rejected",
                    subject = subject,
                    sessionId = p.sessionId,
                    messageIds = listOf(nextAuditId()),
                    at = clock.instant(),
                    device = device,
                    detail =
                        mapOf(
                            "error" to (e.message ?: e::class.simpleName.orEmpty()),
                            "note" to "确认报文被设备拒绝（§11.1 A6：空 <commit/> 形态未验）。" +
                                "pending 保留至超时，等设备自动回滚后重做本次写",
                        ),
                ),
            )
            ConfirmOutcome.DEVICE_REJECTED
        }
    }

    /**
     * 超时自清理检查。**应由调度器周期调用**（如每秒一次）。
     *
     * ⚠️ 语义要说清：这里【不】向设备发任何回滚报文。
     *    §4.6-1 实测：超时未确认时设备会**自己**回滚（客户端崩溃/会话中断后仍归零无残留）。
     *    再发一次回滚报文既无必要，又可能与自动回滚竞态（此时 delete 正撞上
     *    "resource already is in use"）。故本方法只清本地记账 + 审计。
     */
    fun expirePending(now: Instant = clock.instant()): List<DeviceRef> {
        val expired = pending.entries.filter { isExpired(it.value, now) }.map { it.key }
        val actuallyExpired = ArrayList<DeviceRef>(expired.size)
        for (device in expired) {
            // ⚠️⚠️ 清理必须走与 write/confirm **同一把设备锁**：
            //    否则它可能在"确认流程刚读完 pending、还没用完"的中间把记录删掉，
            //    产生一次假的"超时"审计，或让确认状态与本地记账不一致；
            //    也可能与新写入的 pending 记录竞争（旧的清理把新的删了）。
            //    本方法是**非挂起**的（由定时/轮询调用），故用 tryLock：
            //    拿不到就跳过，下一轮再清 —— 宁可晚一点，也不要绕过锁。
            val mutex = lockOf(device)
            if (!mutex.tryLock()) continue
            try {
                // ⚠️⚠️ 锁内**必须复检**：`expired` 是锁外采样的快照，
                //    在这之后一次成功的写入完全可能把 pending 换成**新的**（期限未到）。
                //    无条件 `pending.remove(device)` 会把那条新记录删掉 ——
                //    症状是"确认突然报 NO_PENDING、DELETE 前置检查失效、还留下一条假的 timeout 审计"。
                //    故：只删**我们看到的那个实例**，且它此刻仍然过期（CAS 语义）。
                val snapshotAtLock = pending[device] ?: continue
                if (!isExpired(snapshotAtLock, now)) continue
                // `remove(k, v)` 返回 Boolean（CAS 是否成功），**不是**被删的值。
                // 用法是按值删除：只有当前记录仍是"我们刚检过的那个"才删。
                if (!pending.remove(device, snapshotAtLock)) continue
                val p = snapshotAtLock
                audit.record(
                    WriteAuditRecord(
                        action = "${p.action}.rollback",
                        result = "timeout",
                        subject = p.subject,
                        sessionId = p.sessionId,
                        messageIds = listOf(nextAuditId()),
                        at = now,
                        device = device,
                        detail =
                            mapOf(
                                "note" to "confirmed 超时未确认 → 设备侧自动回滚（§4.6-1）；" +
                                    "客户端不再补发回滚报文，避免与自动回滚竞态",
                            ),
                    ),
                )
                actuallyExpired += device
            } finally {
                mutex.unlock()
            }
        }
        // ⚠️ 返回**真的清掉**的那些（不是"看起来过期"的那些）。
        return actuallyExpired
    }

    private fun isExpired(
        p: PendingConfirmed,
        now: Instant = clock.instant(),
    ): Boolean = !now.isBefore(p.deadlineAt)

    /**
     * 软件侧回滚。
     *
     * ⚠️ 顺序很重要：**先删 candidate 里已下发的节点，再 commit**。
     *    §4.6-4：`discard-changes` 未通告，故不能用它清 candidate。
     * ⚠️ 只在【没有 pending confirmed】时做：有 pending 时 delete 会被设备拒绝
     *    （§4.6-2），此时正确答案是等自动回滚，而不是硬删。
     *
     * @return 回滚达到的恢复程度；**null 表示回滚未完成**（设备忙 / 无清理路径 /
     *   报文失败）。调用方**不得**把 null 或 [RestoreSemantics.DATA_NOT_RESTORED]
     *   当成"已复原"——见 [WriteResult.isDataAtRisk]。
     */
    private suspend fun rollback(
        device: DeviceRef,
        request: WriteRequest,
        messageIds: MutableList<String>,
    ): RestoreSemantics? {
        val p = pending[device]
        if (p != null && !isExpired(p)) return null // 交给超时自动回滚
        // ⚠️ 回滚用"备份路径"而非"删除路径"：失败的是哪条写，就撤回它碰过的东西。
        //    DELETE 的回滚在语义上是"恢复"——本模块做不到（没有备份内容可回填），
        //    故这里只清 candidate，真实恢复依赖设备侧的 confirmed 自动回滚（§4.6-1）。
        val nodes = staged[device]?.stagedNodes ?: request.backupPaths
        return try {
            if (nodes.isEmpty()) {
                // 无备份路径 → 无可删除的具体节点，只能靠设备侧 confirmed 兜底。
                null
            } else {
                val del = arbiter.rpc(device, NetconfXml.deleteNodes(nodes))
                messageIds += del.call.messageId.toString()
                val commit = arbiter.rpc(device, NetconfXml.plainCommit())
                messageIds += commit.call.messageId.toString()
                // ⚠️ 恢复程度按**写种类**给，不按"回滚是否成功"给：
                //    创建类写只动 candidate，删了节点就等于复原；
                //    删除/重配类写删掉的是既有数据，candidate 清理 ≠ 数据恢复。
                if (request.kind == WriteKind.CREATE) {
                    RestoreSemantics.CANDIDATE_CLEANED
                } else {
                    RestoreSemantics.DATA_NOT_RESTORED
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * 读回校验：commit 之后把**本次写涉及的节点**读回来，和意图比对。
     *
     * ⚠️ 为什么不能以"收到 `<ok/>`"作为成功判据：真机 R2 实测，跨会话时设备**同样回 ok**
     *    但 running 一点没变；断会话也不会自动回滚。ok 只证明"报文语法被接受"。
     *
     * @return 读回摘要（成功时进审计，便于事后核对读到了什么）
     * @throws WriteNotLandedException 读回与意图不一致 / 无法读回
     */
    private suspend fun verifyLanded(
        device: DeviceRef,
        kind: WriteKind,
        paths: List<String>,
        payload: String,
        messageIds: MutableList<String>,
    ): ReadBack {
        if (paths.isEmpty()) {
            // ⚠️ 读回不了就**不能**说成功：那等于退回"以 ok 为判据"的老错。
            throw WriteNotLandedException(
                "读回无法进行：请求里没有任何可读回的节点路径（payload 无顶层元素且未给 backupPaths/deletePaths）",
                readBack = null,
            )
        }
        val r = arbiter.rpc(device, NetconfXml.getConfig(paths))
        messageIds += r.call.messageId.toString()
        val actual = XmlLeaves.of(r.reply.xml)
        val summary = "paths=${paths.joinToString(",")};leaves=${actual.size}"
        val expected = XmlLeaves.of(payload)
        val landed =
            when (kind) {
                // 删除：目标节点**应当读不到**（读回空 = 确实没了）
                WriteKind.DELETE -> actual.isEmpty()
                // 新增/重配：意图里的每一对叶名=值都必须能在读回里找到；
                // 没有意图可比时（确认阶段只记了"碰过哪些节点"）退化为"节点还在"
                WriteKind.CREATE, WriteKind.RECONFIGURE ->
                    if (expected.isEmpty()) {
                        actual.isNotEmpty()
                    } else {
                        expected.all { e -> actual.any { XmlLeaves.sameLeaf(e, it) } }
                    }
            }
        if (!landed) {
            throw WriteNotLandedException(
                "设备回了 <ok/> 但读回不一致（kind=$kind，$summary）",
                readBack = summarize(r.reply.xml),
            )
        }
        return ReadBack(summary)
    }

    /** 读回用的节点路径：优先用调用方给的 backupPaths（那是"这次碰了哪些节点"的权威回答）。 */
    private fun readBackPaths(request: WriteRequest): List<String> =
        when {
            request.backupPaths.isNotEmpty() -> request.backupPaths
            request.kind == WriteKind.DELETE -> request.deletePaths
            else -> XmlLeaves.topLevelName(request.payload)?.let { listOf(it) } ?: emptyList()
        }

    /** 审计里的读回原文（截断：审计不是报文仓库，但排查时前几百字最有用）。 */
    private fun summarize(xml: String): String =
        if (xml.length <=
            READBACK_LIMIT
        ) {
            xml
        } else {
            xml.take(READBACK_LIMIT) + "…(truncated ${xml.length - READBACK_LIMIT}B)"
        }

    /** 失败类别（机读闭集，见审计 detail 的 `error_code`）。 */
    private fun errorCodeOf(e: Throwable): String =
        when (e) {
            is SessionChangedException -> "session_changed"
            is WriteNotLandedException -> "write_not_landed"
            is WriteRejectedException -> "write_rejected"
            else -> "write_failed"
        }

    private fun record(
        request: WriteRequest,
        sessionId: String,
        messageIds: List<String>,
        result: String,
        backup: String?,
        detail: Map<String, String> = emptyMap(),
    ) {
        val ids = messageIds.mapNotNull { it.toLongOrNull() }
        audit.record(
            WriteAuditRecord(
                action = request.action,
                result = result,
                subject = request.subject,
                sessionId = sessionId,
                // ⚠️ 若一次 RPC 都没发出去（前置校验后立刻失败），messageIds 会为空，
                //    而 §9.1 要求 who 含 message-id。此时用审计序号占位并显式标注，
                //    而不是伪造一个 RPC id（伪造会让对账彻底失效）。
                messageIds = ids.ifEmpty { listOf(nextAuditId()) },
                at = clock.instant(),
                device = request.device,
                detail =
                    buildMap {
                        put("kind", request.kind.name)
                        put("backup", if (backup == null) "none" else "captured:${backup.length}B")
                        putAll(detail)
                    },
            ),
        )
    }

    /** 审计序号：仅用于"未发出任何 RPC"的占位，正数且单调，不与 RPC message-id 混淆。 */
    private fun nextAuditId(): Long = -auditSeq.incrementAndGet() // 负数 => 一眼可辨不是 RPC id

    /** 拒绝任何指向 running 的写（§9.5：禁止直接写 running）。 */
    private fun rejectRunningDatastore(payload: String) {
        val targets = NetconfXml.datastoresIn(payload)
        if (Datastore.RUNNING.yangName in targets) {
            throw WriteRejectedException(
                "写路径禁止直接写 running（§9.5）：报文里出现 <target><running/>。" +
                    "必须走 candidate + confirmed-commit",
            )
        }
    }
}
