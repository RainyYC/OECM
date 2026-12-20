/*
 * OECM — host
 * 插件审计事件 → 审计主体（§9.1「who」的插件路径）
 *
 * ============================================================================
 * 【这个文件补的是一处真实缺陷：插件事件的主体字段退化成 core】
 *
 * 缺陷的完整证据链（三处合起来才成立，缺一处都不致命）：
 *
 *   1. `Subject.Plugin(pluginId, jobId)` 的 jobId **必填**（原设计），
 *      于是"没有作业的插件行为"没有合法的表达方式；
 *   2. plugin-loader 的 `AUDIT_KEY_JOB = "subject.jobId"` 只定义、从不写入，
 *      即核心侧也没有给出作业名；
 *   3. 加载器把 `subject.` 前缀的全部键**剔除**（防近似键伪造，这条必须保留），
 *      于是插件自己也**无法**提供作业名。
 *
 *   ⇒ 插件事件永远构造不出 `Subject.Plugin`，只能退化成 `Subject.System(...)`。
 *   ⇒ §9.1 的 who 对插件事件**按主体查不到**：插件身份只活在
 *      `detail["subject.plugin"]` 里，只能靠文本检索。
 *
 * 本文件负责第 1 条与"第 3 条之后"的那一段：把加载器写下的主体字段
 * **编码成 [Subject]**。第 2 条（核心真的写作业名）在 plugin-loader 侧修
 * （`AUDIT_KEY_JOB` 现在由插件的作业声明提升而来）。
 *
 * ============================================================================
 * 【为什么"从 detail 反解主体"是安全的 —— 与"不可伪造"的关系】
 *
 * `subject.` 前缀是**核心保留前缀**：加载器在转发插件事件前先把该前缀下的键
 * 全部剔除、再由核心写入 `subject.plugin`（插件身份，核心已知，不可伪造）。
 * 故到达本文件的这两个键**只可能由核心写入**。
 *
 * ⚠️ 但"只可能"要靠两条防线维持，二者都不许削弱（改动本文件前请先看这两条）：
 *   1. 加载器的前缀剔除 + 近似键黑名单（plugin-loader 的 `subjectivizeAudit`）；
 *   2. 本文件**只认精确的两个键名**（见 [PluginAuditKeys]），
 *      绝不做"以 subject. 开头就算主体"这种宽松匹配 —— 宽松匹配会把
 *      未来的一个近似键变成一次身份伪造。
 *
 * ⚠️ 关于 jobId 的可信度（与 pluginId 的区别，必须说清）：
 *    - pluginId **核心写死**，插件不可伪造 → 这是身份，可用于追责。
 *    - jobId 由**插件自己申报**（它从调度器给的 `TaskContext.jobId` 拿到真作业号，
 *      或自己命名一个作业），核心只做格式校验与提升。
 *      所以它只能用于**相关性定位**（把同一作业的多条记录串起来），不能当作身份。
 *      插件谎报作业名最多把自己的记录归错组，**不能**冒充另一个插件 ——
 *      因为 pluginId 仍由核心写死。
 * ============================================================================
 */
package com.oecm.host.audit

/**
 * 审计 detail 里的主体键（**跨模块契约**，与 plugin-loader 的实现必须逐字一致）。
 *
 * ⚠️ 这里用字面量而不是 import plugin-loader 的常量：host 与 plugin-loader 是
 *    **兄弟模块，不得互相依赖**（DOC-EXCHANGE R10）。契约由两侧各自钉住的字符串表达，
 *    并由测试断言两侧的取值一致（见 `PluginSubjectTest`）。
 */
object PluginAuditKeys {
    /** 发起插件 id。**核心写死**，插件不可伪造（§6.3 / §9.1）。 */
    const val PLUGIN: String = "subject.plugin"

    /** 本次事件所属的作业名；无作业时该键**不存在**（不得写占位符）。 */
    const val JOB: String = "subject.jobId"

    /** 插件申报的作业名不合法时的原因键（核心写入，便于发现插件侧 bug）。 */
    const val JOB_REJECTED: String = "subject.jobId.rejected"
}

/**
 * 主体相关的查询与编码。
 *
 * ⚠️ 刻意**不**提供"按 `subject.` 前缀匹配主体"的宽松入口：
 *    审计的主体必须能被**精确**表达（谁能改、谁不能改），前缀匹配会让
 *    "谁写的"取决于字符串拼写而不是类型。
 */
object PluginSubjects {
    /**
     * 从一条插件审计事件的 detail 反解出主体；不是插件事件时返回 null。
     *
     * @return `Subject.Plugin(pluginId, jobId?)`：
     *   - 有 [PluginAuditKeys.JOB] → 该作业名
     *   - 无该键（或值为空白）→ `jobId = null`，表示"本次行为不隶属任何作业"
     *
     * ⚠️ 返回 null 只有一个原因：**detail 里没有核心写的 [PluginAuditKeys.PLUGIN]**。
     *    这时调用方应当用自己已知的主体（如核心自己的 Actor），
     *    而**不得**退化成某个"core"占位主体 —— 那正是本缺陷的形态。
     */
    fun fromDetail(detail: Map<String, String>): Subject.Plugin? {
        val pluginId = detail[PluginAuditKeys.PLUGIN]?.trim().orEmpty()
        if (pluginId.isEmpty()) return null
        // ⚠️ 只做**防御性归一化**（空白视为"没有作业"），不在这里做格式校验：
        //    校验的唯一实现在加载器（插件申报进来的地方），两处校验必然漂移。
        val jobId = detail[PluginAuditKeys.JOB]?.trim()?.takeIf { it.isNotEmpty() }
        return Subject.Plugin(pluginId, jobId)
    }

    /**
     * 按插件查审计记录 —— 这是本缺陷的**验收口**："按主体查得到"。
     *
     * ⚠️ 比较的是 `pluginId` 字段，**不是** `subjectId` 的字符串前缀：
     *    `plugin:cross` 是 `plugin:cross-mgmt` 的字符串前缀，按前缀查会把
     *    另一个插件的记录混进来。这条边界值得一个专门的断言（见测试）。
     *
     * ⚠️ 返回**该插件的全部记录**，含带作业与不带作业的两种（它们都是这个插件做的）。
     *    若只要某个作业的记录，调用方再按 `jobId` 过滤 —— 两个维度分开表达，
     *    免得"插件级查询"与"作业级查询"混成一个方法、语义随调用点漂移。
     */
    fun recordsOf(
        records: List<AuditRecord>,
        pluginId: String,
    ): List<AuditRecord> = records.filter { (it.actor.subject as? Subject.Plugin)?.pluginId == pluginId }
}
