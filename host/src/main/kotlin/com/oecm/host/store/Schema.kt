/*
 * OECM — host.store
 * **表结构（Exposed）** —— §6 技术选型：`JDBI 或 Exposed + SQLite(WAL)`
 *
 * ============================================================================
 * 【为什么用 Exposed 而不是继续手写 SQL】
 *
 *   之前的存储层是 JDBI + 手写行映射：`DeviceDataRow(...)` 在三个地方各写一遍，
 *   加一个字段要改三处，漏一处就静默丢字段。Exposed 把表定义成 **Kotlin 对象**，
 *   列是类型化属性 —— 编译期就能发现"用了不存在的列"。
 *
 *   ⚠️ 我们**不用** Exposed 的 DAO（`Entity`）：领域对象已经是不可变 data class 且是
 *      唯一真相；再写一套 Entity 必然漂移。表的职责只是"怎么存、怎么查"。
 *
 * ============================================================================
 * 【外键与删除：当前数据随设备死，历史数据独立活】
 *
 *   `device_data` / `device_credentials` → `devices` **CASCADE**：
 *     一类数据脱离设备没有意义；口令必须随设备死（否则留孤儿密钥）。
 *   `data_changes` / `inspection_outcomes` → **不设外键**：
 *     删设备**不能**抹掉历史 —— 历史正是取证要用的。
 *     设备 id 可能被复用 ⇒ 历史里同时记 `generation`（见 `Devices.generation`）。
 *   `audit_events` → 不设外键（审计记的是"发生过什么"，与当前表结构无关）。
 *
 *   ⚠️ SQLite 的外键**默认关闭**，且是**每连接**的：连接串里必须带
 *      `foreign_keys=on`（见 [SqliteStore]），否则 `REFERENCES` 只是一句注释。
 * ============================================================================
 */
package com.oecm.host.store

import org.jetbrains.exposed.sql.ReferenceOption
import org.jetbrains.exposed.sql.Table

/** 纳管的设备（原 `FileDeviceTable` 的一条 properties）。 */
object Devices : Table("devices") {
    val id = text("id")
    val host = text("host")
    val port = integer("port")

    /** 已确认的信任锚（指纹）；null = `PENDING_TRUST`。 */
    val fingerprint = text("fingerprint").nullable()

    /**
     * **代次**：同一个设备 id 被删掉又重建时 +1。
     *
     * ⚠️ 历史表（`data_changes` / `inspection_outcomes`）没有外键，靠
     *    `(device_id, generation)` 区分"这是哪一次的这台设备"。
     *    没有它，删了再建同名设备，两段历史会混在一起。
     */
    val generation = integer("generation").default(1)

    val createdAt = long("created_at")
    val createdBy = text("created_by")

    override val primaryKey = PrimaryKey(id)
}

/** 每设备一份**当前**巡检数据（按 `device_id + kind` 唯一，覆盖写）。 */
object DeviceData : Table("device_data") {
    val deviceId = text("device_id").references(Devices.id, onDelete = ReferenceOption.CASCADE)
    val kind = text("kind")
    val payload = binary("payload")

    /** 这一类数据**实际取自设备**的时刻（不是写入时刻）。 */
    val fetchedAt = long("fetched_at")
    val digest = text("digest")

    /** 取到了但 `missingPaths` 非空 ⇒ true（"取到了"与"取全了"是两件事）。 */
    val partial = integer("partial").default(0)

    override val primaryKey = PrimaryKey(deviceId, kind)
}

/** 设备登录凭据（**密文**；见 `CredentialCipher`）。 */
object DeviceCredentials : Table("device_credentials") {
    val deviceId = text("device_id").references(Devices.id, onDelete = ReferenceOption.CASCADE)

    /** 加密所用的钥匙 id（轮换用；明文永不入库）。 */
    val keyId = text("key_id")

    /** `nonce ‖ ciphertext ‖ tag`（AES-256-GCM；AAD 绑 device_id 与版本）。 */
    val secret = binary("secret")
    val updatedAt = long("updated_at")

    override val primaryKey = PrimaryKey(deviceId)
}

/** 每次刷新一条（**追加型**）。 */
object DataChanges : Table("data_changes") {
    val id = long("id").autoIncrement()
    val deviceId = text("device_id")          // ⚠️ 故意不设外键：历史要活过设备删除
    val generation = integer("generation")    // 与 Devices.generation 对齐
    val at = long("at")
    val step = text("step")
    val attemptId = text("attempt_id")
    val actor = text("actor")
    val outcome = text("outcome")
    val kind = text("kind")
    val beforeDigest = text("before_digest").nullable()
    val afterDigest = text("after_digest").nullable()
    val added = text("added")
    val removed = text("removed")
    val changed = text("changed")
    val nAdded = integer("n_added")
    val nRemoved = integer("n_removed")
    val nChanged = integer("n_changed")
    val truncated = integer("truncated").default(0)

    override val primaryKey = PrimaryKey(id)

    init {
        // ⚠️ 防重：同一 attempt 的同一类数据只许一条。一次重试若重复写入会抛约束异常，
        //    而不是静默再记一条 —— 让"变化发生了两次"这种假象无法产生。
        uniqueIndex("ux_changes_attempt", attemptId, kind)
        index("ix_changes_device_at", false, deviceId, at)
    }
}

/** 轻量结论快照：回答"上周三这台设备判过 PASS 吗"（不存完整报告）。 */
object InspectionOutcomes : Table("inspection_outcomes") {
    val id = long("id").autoIncrement()
    val deviceId = text("device_id")          // 不设外键：历史独立活
    val generation = integer("generation")
    val at = long("at")
    val pass = integer("pass")
    val fail = integer("fail")
    val dataMissing = integer("data_missing")
    val notRun = integer("not_run")
    val verdict = text("verdict")             // PASS / FAIL / UNKNOWN
    val rulesDigest = text("rules_digest")
    val inputsDigest = text("inputs_digest")
    val actor = text("actor")
    val reason = text("reason").nullable()

    override val primaryKey = PrimaryKey(id)
}

/** 审计事件（追加型；库内哈希链 + 外部锚点另行规划）。 */
object AuditEvents : Table("audit_events") {
    val seq = long("seq").autoIncrement()

    /**
     * ⚠️ 存 **ISO-8601 文本**，不是 epoch millis。
     *
     * 链哈希里用的是 `Instant.toString()`；`Instant` 有纳秒精度，存 millis 再还原会**丢精度**，
     * 于是校验报"内容被改" —— 实际是自己把精度截掉了（我们踩过这个坑）。
     */
    val at = text("at")
    val actor = text("actor")

    /** 会话 id / NETCONF message-id：链哈希包含它们 ⇒ 必须能原样还原。 */
    val sessionId = text("session_id").nullable()
    val rpcMessageId = text("rpc_message_id").nullable()
    val action = text("action")
    val result = text("result")
    val subject = text("subject").nullable()
    val detail = text("detail")
    val prevHash = text("prev_hash").nullable()
    val hash = text("hash")

    override val primaryKey = PrimaryKey(seq)
}

/** `schema_version`（手写迁移：两张表的时候引 Flyway 是过度设计）。 */
object SchemaVersion : Table("schema_version") {
    val version = integer("version")
    val appliedAt = long("applied_at")

    override val primaryKey = PrimaryKey(version)
}
