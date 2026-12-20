/*
 * OECM — host.web
 * **路由访问策略**（§9.8 鉴权分级的唯一执行点）
 *
 * ============================================================================
 * 【为什么策略是"类型"而不是一个 CAP 枚举】
 *
 *   改版前，能力检查写在**每个 handler 的第一行**：
 *       capability(request.caller, ApiCapability.DEVICE_MANAGE)?.let { return it }
 *   漏写一行 ⇒ **默认放行**，没有编译错误、没有测试失败。这是权限系统里最典型的
 *   "默认允许、显式拒绝"——方向反了。
 *
 *   但把策略简化成 `register(..., required = CAP)` 也**不够**：现有路由里至少有三类：
 *     ① 固定能力：绝大多数；
 *     ② **按查询参数选能力**：`/api/inspection/runs/steps?step=…` 里 `sentry` 步要
 *        `inspection.trigger`，其余步只要 `inspection.read`；
 *     ③ **对象级授权**：待批申请详情只有"申请人本人 / 有批准能力的人"能看，
 *        ——它不是某个固定能力，而是"相对于这条数据的关系"。
 *   压成一个枚举，② 会在 handler 里再判一次（等于没解决），③ 根本表达不了。
 *
 *   ⇒ 策略是**可组合的类型**；`HttpApiServer` 在**读 body 与调 handler 之前**执行它。
 *     策略返回 `Deny` 时可以**指定状态码**（③ 有时要用 404 而不是 403，避免泄露存在性）。
 * ============================================================================
 */
package com.oecm.host.web

/** 一次访问判定的结果。 */
sealed interface AccessDecision {
    data object Allow : AccessDecision

    /**
     * 拒绝。
     *
     * @param status 403 = "知道这条路由但你没权限"；404 = "连存在性都不该知道"（对象级授权用）
     * @param code 稳定错误码（进响应与审计，便于排障）
     * @param required 缺哪个能力（可为 null：对象级授权未必是能力不足）
     */
    data class Deny(
        val status: Int = 403,
        val code: String = "missing_capability",
        val message: String = "该令牌没有执行此操作的能力",
        val required: String? = null,
    ) : AccessDecision
}

/**
 * 路由访问策略。
 *
 * ⚠️ 实现必须是**纯函数**：只读 caller 与请求本身，不做 IO、不写状态。
 *    这样"同一个请求判两次得到同一个结论"，审计里记下的判定才可复现。
 */
fun interface AccessPolicy {
    fun check(
        caller: AuthenticatedCaller,
        request: WebRequest,
    ): AccessDecision

    /**
     * 可读标识（进 `registered()`，供"每条路由都声明了策略"的测试断言）。
     *
     * ⚠️ 默认实现给匿名策略一个**显式**的名字，而不是空串：空串会让测试分不清
     *    "声明了但没名字"与"根本没声明"。
     */
    fun label(): String = "custom"

    companion object {
        /** ① 固定能力。 */
        fun fixed(capability: ApiCapability): AccessPolicy =
            object : AccessPolicy {
                override fun check(
                    caller: AuthenticatedCaller,
                    request: WebRequest,
                ): AccessDecision =
                    if (capability in caller.capabilities) {
                        AccessDecision.Allow
                    } else {
                        AccessDecision.Deny(
                            status = 403,
                            code = "missing_capability",
                            message = "该令牌没有 ${capability.wire} 能力（来源 ${caller.source.wire}）",
                            required = capability.wire,
                        )
                    }

                override fun label(): String = "capability:" + capability.wire
            }

        /**
         * ② 按查询参数选能力：`?param=value` 决定要哪个能力。
         *
         * @param fallback 参数缺失或取值未登记时用的能力（**必须给**：fail-closed 用最严的那个）
         */
        fun byQuery(
            param: String,
            byValue: Map<String, ApiCapability>,
            fallback: ApiCapability,
        ): AccessPolicy =
            object : AccessPolicy {
                override fun check(
                    caller: AuthenticatedCaller,
                    request: WebRequest,
                ): AccessDecision {
                    val needed = byValue[request.query[param] ?: ""] ?: fallback
                    return if (needed in caller.capabilities) {
                        AccessDecision.Allow
                    } else {
                        AccessDecision.Deny(
                            status = 403,
                            code = "missing_capability",
                            message = "该令牌没有 ${needed.wire} 能力（来源 ${caller.source.wire}）",
                            required = needed.wire,
                        )
                    }
                }

                override fun label(): String = "query:" + param
            }

        /**
         * ③ 对象级授权：默认拒绝，且给 **404**（不泄露存在性）。
         *    需要 403 语义请用 [custom]。
         */
        fun ownerOnly(predicate: (AuthenticatedCaller, WebRequest) -> Boolean): AccessPolicy =
            object : AccessPolicy {
                override fun check(
                    caller: AuthenticatedCaller,
                    request: WebRequest,
                ): AccessDecision =
                    if (predicate(caller, request)) {
                        AccessDecision.Allow
                    } else {
                        AccessDecision.Deny(status = 404, code = "not_found", message = "没有这条路径")
                    }

                override fun label(): String = "owner-only"
            }

        /**
         * ④ **列表 / 单条**共用一条路由：带 `param` 时放开（由 handler 做对象级判定，
         *    不属于你的回 404），不带时要求 [listCapability]。
         *
         * ⚠️ 这是"按业务分支变化"的那类路由（待批申请的 `GET …?id=`）：
         *    申请人必须能轮询自己那条，但不能看列表。压成一个固定能力会二选一地错。
         * ⚠️ 放开单条**不等于**放行内容：对象级判定仍在 handler 里（这是刻意的双层，
         *    不是"没写完"）。
         */
        fun listOrOwn(
            param: String,
            listCapability: ApiCapability,
        ): AccessPolicy =
            custom("list-or-own:" + param) { caller, request ->
                if (request.query.containsKey(param)) {
                    AccessDecision.Allow
                } else {
                    fixed(listCapability).check(caller, request)
                }
            }

        /** 需要自定义状态码/文案时用它（判定逻辑自己给 [AccessDecision]）。 */
        fun custom(
            label: String,
            predicate: (AuthenticatedCaller, WebRequest) -> AccessDecision,
        ): AccessPolicy =
            object : AccessPolicy {
                override fun check(
                    caller: AuthenticatedCaller,
                    request: WebRequest,
                ): AccessDecision = predicate(caller, request)

                override fun label(): String = label
            }
    }
}
