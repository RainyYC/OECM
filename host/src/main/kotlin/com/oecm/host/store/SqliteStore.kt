/*
 * OECM — host.store
 * **SQLite(WAL) + Exposed** 的打开与迁移
 *
 * ============================================================================
 * 【为什么是数据库（而不是继续用文件）】
 *
 *   设备表/凭据/审计原本都是文件：一台设备一个 properties、一个 TSV、一个追加日志。
 *   对"一条记录一个文件"那是**对的**（可 diff、坏了看得见）。
 *
 *   但巡检数据与变化记录是另一类负载：
 *     · 每次巡检写若干条，要按设备/时间查；
 *     · "写记录"与"换当前数据"必须**原子**（否则出现"数据变了但没有记录"）；
 *     · 规模会累积（272 个口 × 每轮 diff）。
 *   这三条正是数据库擅长的。§6 早就写了 `SQLite(WAL)`。
 *
 * ============================================================================
 * 【WAL / 外键 / busy_timeout 都在连接串里】
 *
 *   ⚠️ SQLite 的外键是**每连接**开关、且**默认关闭**：不写 `foreign_keys=on`，
 *      `REFERENCES ... ON DELETE CASCADE` 就只是一句注释（我们踩过这个坑）。
 *   ⚠️ `busy_timeout`：SQLite 只有一个写者，超时重试比立刻报错更符合这里的用法。
 *   ⚠️ `synchronous=NORMAL`：WAL 下的常规选择 —— 崩溃可能丢最后几条**已提交**事务，
 *      但不会损坏库。对"可以重新巡检"可接受；审计的取证强度另靠外部锚点。
 * ============================================================================
 */
package com.oecm.host.store

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.file.Files
import java.nio.file.Path

class SqliteStore private constructor(
    val db: Database,
    val path: Path,
) {
    /** 变化记录（追加型）。 */
    val changes: ChangeLog by lazy { ChangeLog(db) }

    /** 每设备一份当前巡检数据。 */
    val deviceData: DeviceDataTable by lazy { DeviceDataTable(db) }

    /** 设备表（原文件实现）。 */
    val devices: DeviceTableDao by lazy { DeviceTableDao(db) }

    /** 设备登录凭据（密文）。 */
    val credentials: CredentialDao by lazy { CredentialDao(db) }

    /** 结论快照（轻量历史）。 */
    val outcomes: OutcomeDao by lazy { OutcomeDao(db) }

    /** 组网拓扑的规范化快照（OXC 组网交叉视图；三张表整体替换）。 */
    val networkTopology: NetworkTopologyDao by lazy { NetworkTopologyDao(db) }

    /** 在一个事务里做多件事（Exposed 的 `transaction` 内部嵌套自动复用同一连接）。 */
    fun <T> tx(block: () -> T): T = transaction(db) { block() }

    /** 当前 schema 版本（迁移测试用）。 */
    fun schemaVersion(): Int =
        transaction(db) {
            SchemaVersion.selectAll().map { it[SchemaVersion.version] }.maxOrNull() ?: 0
        }

    companion object {
        const val SCHEMA_VERSION: Int = 3

        fun open(path: Path?): SqliteStore {
            val url =
                if (path == null) {
                    // ⚠️ 内存库必须**常驻连接**，否则最后一个连接关闭时库就没了
                    //    ⇒ 用 shared cache + 一条 keep-alive 连接（见 HOLD_OPEN）。
                    "jdbc:sqlite:file:oecm?mode=memory&cache=shared&journal_mode=WAL&busy_timeout=5000&foreign_keys=on"
                } else {
                    Files.createDirectories(path.toAbsolutePath().parent)
                    "jdbc:sqlite:${path.toAbsolutePath()}?journal_mode=WAL&busy_timeout=5000&synchronous=NORMAL&foreign_keys=on"
                }
            val db = Database.connect(url, driver = "org.sqlite.JDBC")
            val store = SqliteStore(db, path ?: Path.of(":memory:"))
            if (path == null) {
                // 常驻一条连接：Exposed 每次 transaction 可能新建连接，内存库会随之消失
                HOLD_OPEN.add(db.connector())
            }
            migrate(store)
            return store
        }

        private val HOLD_OPEN = ArrayList<Any>()

        private fun migrate(store: SqliteStore) {
            transaction(store.db) {
                SchemaUtils.create(SchemaVersion)
                val current = SchemaVersion.selectAll().map { it[SchemaVersion.version] }.maxOrNull() ?: 0
                if (current < 1) {
                    // ⚠️ 先建父表再建子表：SQLite 接受前向引用，但显式顺序更容易读懂
                    SchemaUtils.create(Devices)
                    SchemaUtils.create(DeviceData, DeviceCredentials)
                    SchemaUtils.create(DataChanges, InspectionOutcomes, AuditEvents)
                    SchemaVersion.insert {
                        it[version] = 1
                        it[appliedAt] = System.currentTimeMillis()
                    }
                }
                if (current < 2) {
                    // 组网拓扑规范化快照（OXC 组网交叉视图）。三张表一起建；无旧数据需要迁入。
                    SchemaUtils.create(NetworkTopologyMeta, NetworkOxc, NetworkAttachment)
                    SchemaVersion.insert {
                        it[version] = 2
                        it[appliedAt] = System.currentTimeMillis()
                    }
                }
                if (current < 3) {
                    // 完整拓扑节点/物理边（交换机端口负载视图与连线曲线）。仅新增表，旧表不动。
                    SchemaUtils.create(NetworkTopologyNode, NetworkTopologyLink)
                    SchemaVersion.insert {
                        it[version] = 3
                        it[appliedAt] = System.currentTimeMillis()
                    }
                }
            }
        }
    }
}
