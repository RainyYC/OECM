/*
 * OECM — app
 * HTTP **动作级**审计：一条记录该带哪几个公共字段，只写一份
 *
 * ============================================================================
 * 【它与 host 的 `ApiAccessAudit` 分工不同，两者都要有】
 *
 *   · host（`ApiAccessAudit`）：**每个**请求各一条（含 401/404/405/500），
 *     记的是协议事实 —— 方法、路径、状态码、耗时、来源。它**刻意不记查询串**
 *     （查询串里可能带设备名/参数），故"读的是**哪台设备**"不在它里面。
 *   · 本对象：**动作级**的一条 —— "谁让哪台设备发生了什么"（例如读交叉数据）。
 *     设备 id 是这条记录的**关键信息**，也是运维事后追责时要查的那一列。
 *     没有它，审计里只剩一串 `http.get /api/devices/cross-links`，
 *     无法回答"那台设备的交叉数据被谁拉过"。
 *
 *   ⇒ 一次成功调用会同时留下这两条（职责不同，不是重复）。
 *
 * ============================================================================
 * 【为什么公共 detail 只写一份】
 *
 *   `source` / `subject` / `via` / `tool` / `api` 这几个字段是 host 侧检索审计的入口
 *   （见 `ApiAccessAudit` 的 R17 说明）。若每条路由各拼一遍，某一条漏了 `source`，
 *   "按来源过滤"就会**静默少掉一类动作** —— 而少了多少条正是没人知道的那件事。
 *   故收在这里；`DeviceAdminRoutes` 与本文件的路由都只调它。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditLog
import com.oecm.host.audit.AuditRecord
import com.oecm.host.audit.Subject
import com.oecm.host.web.AuthenticatedCaller
import java.time.Clock
import java.time.Instant

/** HTTP 动作审计的唯一实现点。 */
internal object HttpActionAudit {
    /**
     * @param audit 审计出口（= `AppRuntime.audit` 的**同一个实例**）。
     *        ⚠️ 收 `AuditLog` 而不是 `AppRuntime`：装配期路由注册时 runtime 还没建好
     *        （`runtimeRef` 是延迟取用的），而审计出口在那之前就已经存在。
     */
    fun append(
        audit: AuditLog,
        clock: Clock,
        caller: AuthenticatedCaller,
        action: String,
        result: String,
        vararg detail: Pair<String, String>,
    ) {
        audit.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.User(caller.userId)),
                action = action,
                result = result,
                detail =
                    buildMap {
                        put("source", caller.source.wire)
                        put("subject", caller.subjectId)
                        put("via", "http")
                        put("tool", "oecm-http-api")
                        put("api", "1")
                        detail.forEach { (k, v) -> put(k, v) }
                    },
            ),
        )
    }
}
