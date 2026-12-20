/*
 * OECM — host
 * 巡检申请的**审批链**：申请 / 批准 / 拒绝 / 单次消费（契约 §3，t63 定稿；本笔 t65 落地）
 *
 * ============================================================================
 * 【★★ 本文件最要紧的一条：`ApproverIdentity` 的三层保证】
 *
 * 契约 §3.3 要求"Agent 不得批准任何申请，包括它自己的"，并且要求**在类型上可证**。
 * 本实现把它做成三层（任意一层单独失效，都还有后两层）：
 *
 *   ① **令牌层（数据）**：`ApiCapability.ceilingOf(AGENT)` **不含** `approval.decide`，
 *      而令牌文件里声明的能力只能与该上限**求交**（`ApiTokens`）⇒ agent 令牌拿不到该能力。
 *   ② **构造点（代码）**：`ApproverIdentity.of(caller)` **同时**要求
 *      `approval.decide ∈ caller.capabilities` **且** `caller.source == HUMAN`。
 *      ⚠️ 为什么还要看来源：`AuthenticatedCaller` 是 data class，**任何代码都能手搓一个**
 *      "source=AGENT 但 capabilities 里塞了 approval.decide"的调用方（例如将来某处写错、
 *      或某个测试夹具抄错）。只看能力的话，那种手搓对象**能拿到身份** ⇒ 保证就漏了。
 *      在这一层再看一眼来源，等于把"上限"在**使用点**再核一遍。
 *   ③ **类型层（语言）**：`ApproverIdentity` 的构造函数是 **private**，
 *      全项目**唯一**的构造路径是 `of(...)`（下面第 ①/② 层就在它里面），
 *      而 `decide(...)` 只接受 `ApproverIdentity`。
 *      ⇒ **"用 agent 身份批准"在代码里没有可编译的表达**：要么拿到一个真身份（不可能，见 ①②），
 *        要么就调不到 `decide`。这不是"我们没那样写"，是**写不出来**。
 *
 *   三层的关系：① 防"正常路径"（运维写文件）；② 防"手搓调用方"；③ 防"绕过 API 直接构造"。
 *
 * ============================================================================
 * 【契约 §3 的其余决定，逐条落在这里】
 *
 *   · **批准 ≠ 执行**：`decide` 只把状态推到 `APPROVED` 并给一张**60 秒的票**；
 *     真正跑是 `claim`（由申请人在票期内发起，见 app 侧的 `/execute`）。
 *   · **单次 = claim 在执行【之前】**：`claim` 用 CAS 把 `APPROVED → CONSUMED`，
 *     抢不到就是 `already_consumed`。⚠️ **本类刻意【没有】"归还票据"的方法** ⇒
 *     "执行失败不归还"不是纪律，而是**没有那个 API**（契约 §3.4：
 *     失败分不清"设备没被碰到"与"碰到了但结论未知"，归还等于让重试绕过审批）。
 *   · **两个过期**：待批（默认 5 分钟）/ 已批票（默认 60 秒）。
 *     过期是**访问时计算**的（`effectiveState`），并可由 `sweepExpired` 显式落定一次
 *     （这样"过期"也能有审计，而不是悄悄消失）。
 *   · **四条并发竞争**：状态迁移全部在**同一把锁**内做 CAS ⇒ 结果确定（见 `decide`/`claim` 的注释）。
 *   · **自由文本**：记录里留原文（面板要显示），**审计只拿长度**（契约 §6.4）。
 *
 * ============================================================================
 * 【存哪儿】进程内内存（契约 §3.8）：持久化要连带定义"重启后 APPROVED 的票还算不算"，
 * 而审计已落盘、终态可追溯 ⇒ 代价只是"重新申请"。故本类**不落盘**，`close()` 即清。
 * ============================================================================
 */
package com.oecm.host.approval

import com.oecm.host.web.ApiCapability
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.host.web.CallerSource
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * 申请的种类（t74 泛化）。
 *
 * ★ 放在**文件级**（不是伴生对象里）：[InspectionRequest] 是顶层数据类，要拿它当默认值。
 * ★ 为什么值得单独一个字段（而不是"复用 deviceId"）：批准人看到的第一件事是
 *   **"这条申请要我批什么"**，而同一个设备上可以同时挂着"换凭据"与"删设备"两条完全不同的申请。
 */
const val KIND_INSPECTION: String = "inspection"

/** 设备变更申请的种类（t74 的四种；巡检不在此列）。 */
val DEVICE_CHANGE_KINDS: Set<String> =
    setOf(
        "device.add",
        "device.delete",
        "device.trust.confirm",
        "device.credential.write",
    )

/**
 * ★★ **批准人身份**：只可能由"有 `approval.decide` 能力的 **human** 调用方"得到。
 *
 * @see ApprovalStore 文件头"三层保证"——尤其 ② 为什么还要核来源。
 */
class ApproverIdentity private constructor(
    val userId: String,
) {
    companion object {
        /**
         * 唯一的构造路径（见文件头三层保证的 ②）。
         *
         * @return null = 不是合格的批准人（能力不足**或**来源不是人）。**不抛异常**：
         *         调用方据此回 403 `missing_capability` —— "为什么不能批"要对调用方可见。
         */
        fun of(caller: AuthenticatedCaller): ApproverIdentity? {
            if (ApiCapability.APPROVAL_DECIDE !in caller.capabilities) return null
            if (caller.source != CallerSource.HUMAN) return null
            return ApproverIdentity(caller.userId)
        }
    }

    /** 审计/日志里可读，但**不含**任何凭据（它就是 userId）。 */
    override fun toString(): String = "ApproverIdentity($userId)"
}

/** 申请状态（契约 §3.2）。wire 名与契约一致。 */
enum class RequestState(
    val wire: String,
) {
    PENDING("PENDING"),

    /** 已批准、票在有效期内（**还没执行**）。 */
    APPROVED("APPROVED"),

    /** 票已被消费（**已执行**，无论执行成败）。 */
    CONSUMED("CONSUMED"),

    REJECTED("REJECTED"),
    EXPIRED("EXPIRED"),
    ;

    /** 终态：不可再变更（契约 §3.2）。 */
    val terminal: Boolean get() = this == CONSUMED || this == REJECTED || this == EXPIRED
}

/**
 * 一条巡检申请（契约 §3.1）。
 *
 * ⚠️ [reason] 是**自由文本**：它在**内存**里留着（面板要显示原始理由），
 *    但**审计里只记 [reasonLength]**（契约 §6.4：审计是长期追加式的，
 *    而运维在理由框里粘含口令的工单是极常见失误）。同理 [noteLength]。
 */
data class InspectionRequest(
    val id: String,
    val deviceId: String,
    val requestedBy: String,
    val requestedSource: CallerSource,
    val requestedAt: Instant,
    val reason: String?,
    val paramsDigest: String,
    val state: RequestState,
    /** 待批过期（第一个过期）。 */
    val expiresAt: Instant,
    val decidedBy: String? = null,
    val decidedAt: Instant? = null,
    val note: String? = null,
    /** 已批票的有效期（第二个过期）；未批准时为 null。 */
    val approvedUntil: Instant? = null,
    val consumedAt: Instant? = null,
    val jobId: String? = null,
    /**
     * 申请的种类（t74 泛化）：`inspection` 或设备变更四类（`device.add` / `device.delete` /
     * `device.trust.confirm` / `device.credential.write`）。
     *
     * ★ 为什么值得单独一个字段（而不是"复用 deviceId"）：批准人看到的第一件事是
     *   **"这条申请要我批什么"**，而同一个设备上可以同时挂着"换凭据"和"删设备"两条完全不同的申请。
     */
    val kind: String = KIND_INSPECTION,
    /**
     * 申请的内容（**绝不含秘密**）：设备变更四类各自的可见参数。
     *
     * ⚠️ 口令类只放**长度**（`username_len`/`password_len`）—— 见 [ApprovalStore] 文件头与
     *    `DeviceChangeRequests` 的那条"审批人看不到口令"的说明：批准人批的是
     *    "让 Agent 为该设备换凭据"，**不是**某个具体口令。
     */
    val payload: Map<String, String> = emptyMap(),
) {
    val reasonLength: Int get() = reason?.length ?: 0
    val noteLength: Int get() = note?.length ?: 0
}

/** `decide` 的结局（HTTP 层据此选状态码，契约 §5.4）。 */
sealed interface DecideOutcome {
    data class Approved(
        val request: InspectionRequest,
    ) : DecideOutcome

    data class Rejected(
        val request: InspectionRequest,
    ) : DecideOutcome

    /**
     * 未生效的批准/拒绝。
     *
     * @param code ∈ `no_request` / `expired` / `already_decided` / `digest_mismatch` / `self_approval`
     * @param detail 给 body 用的补充信息（如当前状态与批准人 —— "信息不丢"，契约 §3.6）
     */
    data class Failed(
        val code: String,
        val detail: Map<String, String> = emptyMap(),
    ) : DecideOutcome
}

/** `claim`（申请人发起执行）的结局。 */
sealed interface ClaimOutcome {
    /** 抢到票：状态已 CAS 成 `CONSUMED`，调用方可以开始执行（**失败也不归还**）。 */
    data class Granted(
        val request: InspectionRequest,
    ) : ClaimOutcome

    /**
     * 未抢到。
     *
     * @param code ∈ `no_request` / `not_requester` / `not_approved` / `expired` /
     *             `ticket_expired` / `already_consumed`
     */
    data class Failed(
        val code: String,
        val detail: Map<String, String> = emptyMap(),
    ) : ClaimOutcome
}

/**
 * 审批链的存储与状态机。线程安全（所有状态迁移在同一把锁内 CAS）。
 *
 * @param pendingTtl 待批有效期（契约 §3.5：默认 5 分钟）
 * @param ticketTtl 已批票有效期（契约 §3.5：默认 60 秒）
 */
class ApprovalStore(
    private val pendingTtl: Duration = Duration.ofMinutes(5),
    private val ticketTtl: Duration = Duration.ofSeconds(60),
    private val clock: Clock = Clock.systemUTC(),
    /** 申请 id 的随机源（128bit；契约 §3.6：可猜的 id + 缺能力检查会合成越权面）。 */
    private val random: SecureRandom = SecureRandom(),
) {
    companion object {
        /** 待批有效期的默认值（与 [ApprovalStore] 的默认参数一致，供配置层对照）。 */
        val DEFAULT_PENDING_TTL: Duration = Duration.ofMinutes(5)

        /** 已批票有效期的默认值。 */
        val DEFAULT_TICKET_TTL: Duration = Duration.ofSeconds(60)

        /** 参数摘要的前缀（面板回传时逐字比对）。 */
        const val DIGEST_PREFIX: String = "sha256:"

        /**
         * 摘要截取的字节数（8 字节 = 64 bit = 16 位 hex）。
         *
         * ⚠️ 不是"越短越省事"：长度是**给人核对**与**防拿错**这两件事的交点。
         *    面板那一列要放得下，而"两条不同申请撞车"的概率（2⁻⁶⁴）远低于
         *    "人抄错一位"的概率 —— 后者才是这道闸真正防的东西。
         */
        const val DIGEST_BYTES: Int = 8
    }

    private val lock = Any()
    private val requests = LinkedHashMap<String, InspectionRequest>()

    /** 申请 id：`req-` + 128bit base64url（**不可猜**，见文件头）。 */
    private fun newId(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return "req-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * 参数摘要：把"**批准人看到的那一条**"绑定成一个短摘要（契约 §3.7 防盲签）。
     *
     * ⚠️⚠️ 旧实现是 `"sha256:" + 设备 id` —— 它**根本不携带内容**：
     *    两条同在 MOCK1 的申请（理由完全不同）摘要**逐字相同**
     *    ⇒ 拿 A 的摘要去批 B **照样通过** ⇒ "防盲签"是**空的**。
     *    这正是本项目一路在治的同一族：**机制存在、调用存在、比较存在 ——
     *    但它比较的那个值不携带它要保护的信息。**
     *
     * 现在 = `sha256:` + 前 64 bit（16 位 hex），输入是**规范化编码**的四个字段：
     *   ① 申请 id ② 设备 id ③ 理由 ④ 创建时刻
     *   ⇒ 两条在"批准者能看到的任何东西"上不同的申请，摘要必然不同；
     *     而 id 与创建时刻让"两条看起来一模一样的申请"也分得开。
     *
     * · **长度前缀编码**（`<len>:<值>`）：`("ab","c")` 与 `("a","bc")` 必须不同，
     *   拼接歧义会让两条不同申请撞成同一摘要。
     * · **截到 64 bit 是刻意的**：这道闸防的是**拿错一条 / 抄错一位**，
     *   不是抗碰撞攻击（不可猜性由申请 id 的 128bit 承担）；
     *   同时保证摘要**放得进面板一列**、人能逐字核对（不是为了好看，是因为它要给人看）。
     * · 四个字段在创建后**都不可变** ⇒ 同一条申请的摘要**稳定**（面板显示它、批准时原样回传）。
     *   若将来允许改理由，摘要**必须**跟着变 —— 那正是"你看到的那份"的字面意思。
     */
    fun digestOf(
        deviceId: String,
        id: String,
        requestedAt: Instant,
        reason: String?,
        /** ★ t74：**内容**也要进摘要**（见下面注释：只把 deviceId 放进摘要是空的防盲签）。 */
        payload: Map<String, String> = emptyMap(),
    ): String {
        val canonical =
            buildString {
                append("oecm-approval-v1")
                append('|').append(lengthPrefixed(id))
                append('|').append(lengthPrefixed(deviceId.trim()))
                append('|').append(lengthPrefixed(reason ?: ""))
                append('|').append(lengthPrefixed("${requestedAt.epochSecond}.${requestedAt.nano}"))
                // ★ 键排序后逐个长度前缀编码：两条"参数不同"的设备变更申请必须有不同摘要
                payload.toSortedMap().forEach { (k, v) ->
                    append('|').append(lengthPrefixed(k)).append('=').append(lengthPrefixed(v))
                }
            }
        val hash = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return DIGEST_PREFIX + hash.take(DIGEST_BYTES).joinToString("") { "%02x".format(it) }
    }

    /** 长度前缀：消除拼接歧义（见 [digestOf]）。 */
    private fun lengthPrefixed(value: String): String = "${value.length}:$value"

    /** 申请人发起一条申请（**不执行**）。 */
    fun create(
        by: AuthenticatedCaller,
        deviceId: String,
        reason: String?,
        /** t74 泛化：默认仍是巡检申请 ⇒ 旧调用点逐字不变。 */
        kind: String = KIND_INSPECTION,
        payload: Map<String, String> = emptyMap(),
    ): InspectionRequest {
        val now = Instant.now(clock)
        // ⚠️ id 与 now 必须先落成局部量：摘要绑定的是**这一条**的 (id, 设备, 理由, 时刻)，
        //    若先建对象再算摘要，就只能回头去读对象（形态上容易被误改成"只按设备算"）。
        val id = newId()
        val request =
            InspectionRequest(
                id = id,
                deviceId = deviceId,
                requestedBy = by.userId,
                requestedSource = by.source,
                requestedAt = now,
                reason = reason,
                paramsDigest =
                    digestOf(
                        deviceId = deviceId,
                        id = id,
                        requestedAt = now,
                        reason = reason,
                        payload = payload,
                    ),
                kind = kind,
                payload = payload,
                state = RequestState.PENDING,
                expiresAt = now.plus(pendingTtl),
            )
        synchronized(lock) { requests[request.id] = request }
        return request
    }

    /**
     * 批准或拒绝。**只接受 [ApproverIdentity]**（见文件头三层保证）。
     *
     * 四条竞争里的两条在这里定死：
     *  · 两个 `decide` 抢同一申请 ⇒ 锁内 CAS ⇒ **恰好一个**成功，另一个 `already_decided`
     *    （`detail` 带**当前状态与批准人** —— 信息不丢，契约 §3.6）。
     *  · `decide` 与**待批过期**同时 ⇒ 以 `now` 判定的过期**先**看 ⇒ `expired`，**不复活**。
     */
    fun decide(
        id: String,
        by: ApproverIdentity,
        approve: Boolean,
        digest: String?,
        note: String?,
        now: Instant = Instant.now(clock),
    ): DecideOutcome =
        synchronized(lock) {
            val current = requests[id] ?: return@synchronized DecideOutcome.Failed("no_request")

            // ★★ 自批禁止：**按 userId 判，不按令牌**。
            //   同一人两个令牌、或 human/agent 共用 userId，都不构成"两个主体"——
            //   审批的意义是"另一个人看过"，不是"另一串字符点过"。
            //   （Agent 那一半已由能力上限堵死：`ceiling(agent)` 不含 approval.decide。）
            if (current.requestedBy == by.userId) {
                return@synchronized DecideOutcome.Failed(
                    "self_approval",
                    mapOf("state" to RequestState.PENDING.wire),
                )
            }
            val state = effectiveState(current, now)
            if (state == RequestState.EXPIRED) {
                requests[id] = current.copy(state = RequestState.EXPIRED)
                return@synchronized DecideOutcome.Failed(
                    "expired",
                    mapOf("state" to RequestState.EXPIRED.wire, "requestedBy" to current.requestedBy),
                )
            }
            if (state != RequestState.PENDING) {
                return@synchronized DecideOutcome.Failed(
                    "already_decided",
                    buildMap {
                        put("state", state.wire)
                        current.decidedBy?.let { put("decidedBy", it) }
                        current.decidedAt?.let { put("decidedAt", it.toString()) }
                        current.consumedAt?.let { put("consumedAt", it.toString()) }
                    },
                )
            }
            if (approve) {
                // ★ 防盲签（契约 §3.7）：回传的摘要必须**逐字**等于申请里那一份。
                //    摘要不符用 409（不是 400）：请求本身是合法的，"状态不允许这次批准"才是原因。
                if (digest != current.paramsDigest) {
                    return@synchronized DecideOutcome.Failed(
                        "digest_mismatch",
                        mapOf("expectedDigest" to current.paramsDigest, "state" to RequestState.PENDING.wire),
                    )
                }
                val approved =
                    current.copy(
                        state = RequestState.APPROVED,
                        decidedBy = by.userId,
                        decidedAt = now,
                        approvedUntil = now.plus(ticketTtl),
                    )
                requests[id] = approved
                DecideOutcome.Approved(approved)
            } else {
                val rejected =
                    current.copy(
                        state = RequestState.REJECTED,
                        decidedBy = by.userId,
                        decidedAt = now,
                        note = note,
                    )
                requests[id] = rejected
                DecideOutcome.Rejected(rejected)
            }
        }

    /**
     * 申请人**在票期内**领取这张票（= 发起执行）。CAS：`APPROVED → CONSUMED`。
     *
     * 另两条竞争在这里定死：
     *  · 两次 `claim` 抢同一张票 ⇒ 恰好一个 `Granted`，另一个 `already_consumed`；
     *  · `claim` 与**票过期**同时 ⇒ 过期先看 ⇒ `ticket_expired`
     *    （⚠️ 与 `already_consumed` **分开**：前者是"批了但没执行"，后者是"已经执行过"，处置不同）。
     *
     * ⚠️ **只允许申请人本人**领取（契约 §3.4）：批准是"给某个人"的，不是"谁看见谁能用"。
     * ⚠️ 本类**没有**"归还"方法 ⇒ 执行失败不归还（见文件头）。
     */
    fun claim(
        id: String,
        by: AuthenticatedCaller,
        now: Instant = Instant.now(clock),
    ): ClaimOutcome =
        synchronized(lock) {
            val current = requests[id] ?: return@synchronized ClaimOutcome.Failed("no_request")
            if (current.requestedBy != by.userId) {
                // ⚠️ 不透露"这条存在但属于别人"（与 404 同纪律）：细节里不带 requestedBy。
                return@synchronized ClaimOutcome.Failed("not_requester")
            }
            val state = effectiveState(current, now)
            when (state) {
                RequestState.PENDING -> return@synchronized ClaimOutcome.Failed(
                    "not_approved",
                    mapOf("state" to RequestState.PENDING.wire),
                )
                RequestState.EXPIRED -> {
                    requests[id] = current.copy(state = RequestState.EXPIRED)
                    return@synchronized ClaimOutcome.Failed(
                        "ticket_expired",
                        mapOf(
                            "state" to RequestState.EXPIRED.wire,
                            "approvedUntil" to (current.approvedUntil?.toString() ?: ""),
                        ),
                    )
                }
                RequestState.CONSUMED -> return@synchronized ClaimOutcome.Failed(
                    "already_consumed",
                    mapOf(
                        "state" to RequestState.CONSUMED.wire,
                        "consumedAt" to (current.consumedAt?.toString() ?: ""),
                    ),
                )
                RequestState.REJECTED -> return@synchronized ClaimOutcome.Failed(
                    "already_decided",
                    mapOf("state" to RequestState.REJECTED.wire),
                )
                RequestState.APPROVED -> Unit
            }
            val consumed = current.copy(state = RequestState.CONSUMED, consumedAt = now)
            requests[id] = consumed
            ClaimOutcome.Granted(consumed)
        }

    /**
     * **只读**地取当前有效状态（含"票期已过 ⇒ EXPIRED"的落定语义，与 [claim] 一致）。
     *
     * 用途：执行入口要在"问设备忙不忙"**之前**先回答"这张票还能不能用"——
     * 否则已被消费的票会被 `inspection_running` 抢先挡掉，调用方会以为"等设备空了再来"，
     * 而实际上它永远失败（票不可归还）。见 `InspectionApproval.execute` 的 ⓪.5。
     */
    fun peekState(
        id: String,
        now: Instant = Instant.now(clock),
    ): RequestState? =
        synchronized(lock) {
            val current = requests[id] ?: return@synchronized null
            effectiveState(current, now)
        }

    /** 记下这次执行对应的 jobId（执行已发起；仅用于展示/审计，状态已是 CONSUMED）。 */
    fun attachJob(
        id: String,
        jobId: String,
    ): InspectionRequest? =
        synchronized(lock) {
            val current = requests[id] ?: return@synchronized null
            current.copy(jobId = jobId).also { requests[id] = it }
        }

    /** 单条查询（权限判定在**调用方**：本人或 `approval.decide`，契约 §5.1）。 */
    fun get(id: String): InspectionRequest? = synchronized(lock) { requests[id] }

    /**
     * 待批准列表（调用方必须已具备 `approval.decide` —— 契约 §5.1：
     * **Agent 看不到待批列表**，少一个诱导面）。
     *
     * ⚠️ 顺手把过期的定下来（见 [sweepExpired] 的说明），这样列表里不出现"看着还能批其实早过期"的条目。
     */
    fun pending(now: Instant = Instant.now(clock)): List<InspectionRequest> {
        sweepExpired(now)
        return synchronized(lock) { requests.values.filter { it.state == RequestState.PENDING }.toList() }
    }

    /**
     * 把"已过期但还标着 PENDING/APPROVED"的条目**落定**成 `EXPIRED`，返回本次新落定的那些。
     *
     * ⚠️ 为什么要有这个方法（而不是只在读的时候"看起来过期"）：
     *    过期也要**有审计**（契约 §6）。调用方拿返回值逐条落一条 `inspection.expire`。
     *    否则一条没人再碰的申请会**永远停在 PENDING**：既没被执行，也没留下"它过期了"的痕迹。
     */
    fun sweepExpired(now: Instant = Instant.now(clock)): List<InspectionRequest> =
        synchronized(lock) {
            val newly = ArrayList<InspectionRequest>()
            for ((id, r) in requests.entries.toList()) {
                if (r.state == RequestState.PENDING || r.state == RequestState.APPROVED) {
                    if (effectiveState(r, now) == RequestState.EXPIRED) {
                        val expired = r.copy(state = RequestState.EXPIRED)
                        requests[id] = expired
                        newly += expired
                    }
                }
            }
            newly
        }

    /**
     * **访问时计算**的有效状态（契约 §3.2）。
     *
     * ⚠️ 过期是"时间到了"这样一件**客观事实**，不该依赖"有没有人来扫" ⇒ 读的时候就算出来。
     *    `sweepExpired` 只是把它**落定**（以便落审计），不是过期的前提。
     */
    fun effectiveState(
        request: InspectionRequest,
        now: Instant = Instant.now(clock),
    ): RequestState =
        when (request.state) {
            RequestState.PENDING -> if (!now.isBefore(request.expiresAt)) RequestState.EXPIRED else RequestState.PENDING
            RequestState.APPROVED -> {
                val until = request.approvedUntil
                if (until == null || !now.isBefore(until)) RequestState.EXPIRED else RequestState.APPROVED
            }
            else -> request.state
        }

    /** 当前记录数（测试/观测用）。 */
    val size: Int get() = synchronized(lock) { requests.size }
}
