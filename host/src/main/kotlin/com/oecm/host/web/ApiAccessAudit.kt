/*
 * OECM — host
 * HTTP 调用的审计（§9.1 的 who / R17 的「责任主体 + 执行来源」）
 *
 * ============================================================================
 * 【主体怎么落：组合，而不是新加第四类 principal】
 *
 * R17 的裁定：审计记「责任主体 + 执行来源」，**不硬扩第四类 principal**。故：
 *
 *     主体   = Subject.User(userId)        ← 令牌映射出来的身份（可检索、可追责）
 *     来源   = detail["source"] = human|agent
 *     经由   = detail["via"] = "http"      ← 与"设备会话"这类通道区分开
 *     动作   = action = "http.get" / "http.post" …
 *     结果   = result = ok|rejected|failed
 *
 * 为什么来源进 detail 而不是新主体：来源**不是主体**——它是"同一主体经哪一类通道发起"。
 * 若做成 `Subject.Agent(...)`，就会出现"同一个 Agent 主体在写审计时既要当主体又要当来源"
 * 的重复建模，而且**将来每加一种来源都要动 Subject 的三分类**（那三分类是 §9.1 的口径，
 * 改它要连带改所有按主体检索的地方）。
 *
 * 扩展性（更多来源）：[CallerSource] 加一个常量 + 令牌文件加一行即可，
 * 审计侧、Subject、AuditRecord 的字段**都不动**（详见 ApiTokens.kt 的文件头）。
 *
 * ============================================================================
 * 【未通过鉴权的请求怎么记 —— 这里有一处必须讲清楚的设计选择】
 *
 * `Subject` **故意没有"匿名/未知"这一档**（见 Subject.kt：三种主体都带可追责标识，
 * 伪造一个 `User("unknown")` 会让"who 不可匿名"这条约束失效）。
 * 但"有人拿着无效令牌来敲门"**必须被记下来**——那正是暴力尝试的形态。
 *
 * 故未鉴权请求的主体记为 `Subject.System("web-api")`，含义是：
 *   **这是"核心的 HTTP 面"自己的行为**——它观察到了这次尝试并决定拒绝。
 * 而"对方是谁"这件事**如实记成未知**：detail 里 `caller=unauthenticated`
 * + 被拒的原因（[RejectReason]），**不编一个用户**。
 *
 * ⚠️ 这与"垃圾桶主体"的区别：`System("web-api")` 指的是**一个具体的、真实存在的组件**
 *    （本文件所在的 HTTP 面），它的行为就是"拒绝"；而 `System("unknown")` 那样的占位符
 *    谁也指不出来。区分点在于：主体描述的是**确实发生了行为的那个东西**。
 *
 * ============================================================================
 * 【绝不回显令牌】
 *
 * 审计 detail 里**没有任何**来自 `Authorization` 头的取值——连被拒令牌的长度都不记。
 * 被拒原因用枚举表达（缺席/格式错/不匹配），既够运维用，又不留令牌的任何片段。
 * （另有一道：令牌在加载时已登记进 [Redactor]，即便将来有人误拼进 detail 也会被抹掉。）
 * ============================================================================
 */
package com.oecm.host.web

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditLog
import com.oecm.host.audit.AuditRecord
import com.oecm.host.audit.AuditResult
import com.oecm.host.audit.Subject
import java.time.Clock
import java.time.Instant

/** 请求被拒的原因（审计取值；**不含任何令牌片段**）。 */
enum class RejectReason(
    val wire: String,
) {
    /** `Authorization` 头缺席。 */
    MISSING("missing"),

    /** 头存在但格式不对（不是 `Bearer <非空>`）。 */
    MALFORMED("malformed"),

    /** 出示了令牌但不匹配任何一条（**不区分**"没这条"与"拼错"）。 */
    UNAUTHORIZED("unauthorized"),
}

/**
 * HTTP 调用 → 审计记录。
 *
 * ⚠️ 本类**只写审计**，不做鉴权判定（判定在 [HttpApiServer]，顺序是"先判定再记录"）——
 *    但**未鉴权的请求也要记**，故 [recordRejected] 单独一个入口。
 */
class ApiAccessAudit(
    private val log: AuditLog,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * 记一次**已鉴权**的调用。
     *
     * @param status HTTP 状态码（决定 `result`）
     * @param durationMillis 服务端处理耗时（运维判断"是不是卡在某条路由上"的唯一线索）
     */
    fun recordAuthorized(
        caller: AuthenticatedCaller,
        method: String,
        path: String,
        status: Int,
        durationMillis: Long,
    ): AuditRecord =
        log.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.User(caller.userId)),
                action = actionOf(method),
                result = resultOf(status),
                detail =
                    baseDetail(method, path, status, durationMillis) +
                        mapOf(
                            "via" to VIA_HTTP,
                            // ★ 执行来源：由令牌在服务端判定，客户端无从影响（见 ApiTokens.kt 文件头）
                            "source" to caller.source.wire,
                            "caller" to "authenticated",
                        ),
            ),
        )

    /**
     * 记一次**被拒**的调用（无令牌 / 格式错 / 令牌不匹配）。
     *
     * 主体是"核心的 HTTP 面"自己（它观察并拒绝了）；"对方是谁"如实记为未知。
     */
    fun recordRejected(
        method: String,
        path: String,
        reason: RejectReason,
        durationMillis: Long,
    ): AuditRecord =
        log.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.System(SUBJECT_JOB)),
                action = actionOf(method),
                result = AuditResult.REJECTED,
                detail =
                    baseDetail(method, path, HTTP_UNAUTHORIZED, durationMillis) +
                        mapOf(
                            "via" to VIA_HTTP,
                            "caller" to "unauthenticated",
                            // ⚠️ 只记原因枚举：不记头内容、不记令牌长度、不记前缀
                            "reason" to reason.wire,
                        ),
            ),
        )

    /**
     * 记一次**兜底失败**（t67）：在"已经应答 500"或"连响应都发不出去"的路径上补记。
     *
     * ⚠️ 为什么不复用 [recordRejected]：那个是**鉴权拒绝**（status 恒 401、result=rejected）——
     *    把 500 记成 rejected 会让"这次失败是调用方的问题还是我们的问题"无从区分（见 [resultOf] 的注释）。
     * ⚠️ [caller] **可为 null**：失败可能发生在鉴权**之前** ⇒ 主体记为 `System("web-api")`
     *    （"本组件观察到了这次失败"，与 [recordRejected] 同一口径），"对方是谁"如实记为未鉴权，
     *    **不编一个用户**（[Subject] 没有任何一档是"匿名"）。
     * ⚠️ detail 里的 `fallback=true` 把这条与正常路径记下的同状态记录**区分开**
     *    （运维据此知道"这次是兜底路径补记的，现场在日志里"）。
     */
    fun recordFailure(
        caller: AuthenticatedCaller?,
        method: String,
        path: String,
        status: Int,
        durationMillis: Long,
    ): AuditRecord =
        log.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = caller?.let { Actor(Subject.User(it.userId)) } ?: Actor(Subject.System(SUBJECT_JOB)),
                action = actionOf(method),
                result = resultOf(status),
                detail =
                    baseDetail(method, path, status, durationMillis) +
                        buildMap {
                            put("via", VIA_HTTP)
                            put("caller", if (caller == null) "unauthenticated" else "authenticated")
                            caller?.let { put("source", it.source.wire) }
                            put("fallback", "true")
                        },
            ),
        )

    private fun baseDetail(
        method: String,
        path: String,
        status: Int,
        durationMillis: Long,
    ): Map<String, String> =
        mapOf(
            "method" to method.uppercase(),
            // ⚠️ 只记**路径**，不记查询串：查询串里可能带设备名/参数，
            //    而"记什么"要能经得起"这条审计将来被谁看到"的追问。
            //    （本笔的只读路由只用路径区分，不需要查询串。）
            "path" to path,
            "status" to status.toString(),
            "durationMs" to durationMillis.toString(),
        )

    companion object {
        const val VIA_HTTP: String = "http"

        /** 未鉴权请求的主体作业名（指的是"本模块这个组件"，不是占位符——见文件头）。 */
        const val SUBJECT_JOB: String = "web-api"

        private const val HTTP_UNAUTHORIZED = 401

        private fun actionOf(method: String): String = "http." + method.lowercase()

        /**
         * HTTP 状态码 → 审计结果（用既有五值，**不新造**）。
         *
         * ⚠️ 映射是刻意的：401/403 与 404/405 都是 `rejected`（请求被拒、没有发生副作用），
         *    5xx 是 `failed`（我们的缺陷），2xx 是 `ok`。
         *    把 5xx 也记成 rejected 会让"这次失败是调用方的问题还是我们的问题"无从区分。
         */
        fun resultOf(status: Int): String =
            when {
                status in 200..299 -> AuditResult.OK
                status in 300..499 -> AuditResult.REJECTED
                else -> AuditResult.FAILED
            }
    }
}
