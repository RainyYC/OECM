/*
 * OECM — host
 * **设备表的契约**（唯一一份；t80）
 *
 * ============================================================================
 * 【这个文件里出现 `Path`/`Files`/权限位 ⇒ 就是契约被实现细节污染了】
 *
 *  设计约束（可核对）：**存储机制的知识只允许出现在实现类里**
 *  （[com.oecm.host.device.FileDeviceTable] 是今天的实现；将来换数据库时它被换掉）。
 *  判据：在"契约与领域层"里
 *
 *      grep -rn（正则：nio 的 file 包 / Files 调用 / 权限位常量 / 原子改名 / 构造路径字面量）<这些文件>
 *
 *  应当**为空**；而在实现类里应当**应有尽有**。
 *
 * ⚠️ 为什么不做"顺便把接口开满"：本仓付过学费的那条 —— **一层没有第二个实现的接口不是缝，是负担**。
 *    故这里只开今天真的用到的六个方法（list/get/create/delete/改锚/改凭据在另一份契约里）。
 *    至于"将来可能要按型号查"之类 —— 现在不写（等 DB 来了再说，那时才知道真正要什么形状）。
 *
 * ⚠️ 也**不做** per-entity 仓储、查询 DSL、迁移框架、连接池：那些是"为将来而加、今天没有使用者"的东西。
 * ============================================================================
 */
package com.oecm.host.device

/**
 * 一台设备的**领域记录**（表里的一行）。
 *
 * ★ **只有 id + 连接信息**（t80）：厂商/型号已删（用户：我们并不关心设备的品牌、型号）。
 * ⚠️ [source] 也已删：设备只剩**一个**来源（设备表）⇒ "这台从哪来"不再是个问题。
 */
data class DeviceRecord(
    val id: String,
    val host: String,
    val port: Int,
    /** 已确认的信任锚（指纹）。null = 还没确认（`PENDING_TRUST`）。 */
    val fingerprint: String? = null,
    val createdAt: java.time.Instant,
    val createdBy: String,
) {
    /** 信任锚已确认？（false ⇒ `PENDING_TRUST`，触发/执行会被 409 `trust_not_confirmed` 挡住） */
    val trustConfirmed: Boolean get() = !fingerprint.isNullOrBlank()
}

/** `create` 的结局（独家创建语义的表达）。 */
sealed interface DeviceCreateResult {
    data class Created(
        val device: DeviceRecord,
    ) : DeviceCreateResult

    /** 已存在 ⇒ 把**现有那条**带回去（"谁先建的"这类信息不能丢）。 */
    data class Exists(
        val existing: DeviceRecord,
    ) : DeviceCreateResult
}

/**
 * 设备表契约（**唯一一份**）。
 *
 * ★ 并发语义是契约的一部分：**同一 id 并发创建 ⇒ 恰好一个成功**，其余得到 [DeviceCreateResult.Exists]。
 *   文件实现用 O_EXCL 免费拿到它（见 [FileDeviceTable] 的注释）；换数据库时对应**唯一约束**。
 */
interface DeviceTable {
    /** 当前在册设备（顺序稳定：按 id 排序）。 */
    fun list(): List<DeviceRecord>

    fun get(id: String): DeviceRecord?

    /**
     * 加一台设备。
     *
     * @throws IllegalArgumentException id 形状非法（HTTP 层据此 400）
     */
    fun create(
        id: String,
        host: String,
        port: Int,
        fingerprint: String?,
        createdBy: String,
    ): DeviceCreateResult

    /** 删一台。@return 是否本来就有 */
    fun delete(id: String): Boolean

    /**
     * 改信任锚（[fingerprint] 传 null = 撤销 ⇒ 回到 `PENDING_TRUST`）。
     *
     * @return 是否本来就有这台设备（`false` = 什么都没做）
     */
    fun setFingerprint(
        id: String,
        fingerprint: String?,
    ): Boolean

    companion object {
        /**
         * 设备 id 的形状（**领域规则**，不是机制）：
         * 它是文件名的一部分，也是审计里指代设备的东西 ⇒ 早期就把它约束住。
         */
        val ID_PATTERN: Regex = Regex("^[A-Za-z0-9_-]{1,32}$")
    }
}
