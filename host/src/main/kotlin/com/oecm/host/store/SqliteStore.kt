/*
 * OECM — host
 * **SQLite 存储层**（§6 技术选型：`JDBI 或 Exposed + SQLite(WAL)`）
 *
 * ============================================================================
 * 【为什么现在才有】
 *
 *   在此之前，持久化全是**文件**：设备表（一台一个 properties）、凭据 TSV、
 *   审计追加日志。对"一台设备一条记录"这种数据，文件是对的（简单、可 diff、坏了看得见）。
 *
 *   但**巡检数据与变化记录**是另一类负载：
 *     · 每次巡检写若干条；要按设备、按时间查；
 *     · "写记录"与"换当前数据"必须**原子**（否则会出现"数据变了但没有记录"）；
 *     · 规模会累积（272 个口 × 每轮 diff）。
 *   这三条正是数据库擅长的。§6 早就写了 SQLite(WAL)，本轮补上。
 *
 *   ⚠️ 只让**新的**两张表进库；存量的设备表/凭据/审计**不动** —— 一次性迁移
 *      风险高、收益低，且审计日志的哈希链本身依赖"追加文件"这个形态。
 *
 * ============================================================================
 * 【WAL 与并发】
 *
 *   · `journal_mode=WAL`：读写不互相阻塞（面板查询不会挡住巡检写入）；
 *   · `busy_timeout`：SQLite 只有一个写者，超时重试比立刻报错更符合这里的使用方式；
 *   · `synchronous=NORMAL`：WAL 下的常规选择 —— 崩溃可能丢最后几条**已提交**事务，
 *     但不会损坏库。对本场景（可以重新巡检）可接受；审计日志仍用文件 + 哈希链，
 *     那条链的持久性要求更高，故不搬进这里。
 * ============================================================================
 */
package com.oecm.host.store

import org.jdbi.v3.core.Handle
import org.jdbi.v3.core.Jdbi
import java.nio.file.Files
import java.nio.file.Path

/** 一次事务的作用域：里面拿到的 [Jdbi] 已开启事务，抛出即整体回滚。 */
class SqliteStore private constructor(
    val jdbi: Jdbi,
    val path: Path,
) {
    /** 变化记录表（追加型）。 */
    val changes: ChangeLog by lazy { ChangeLog(jdbi) }

    /** 每设备一份当前巡检数据（按 `device + kind` 唯一）。 */
    val deviceData: DeviceDataTable by lazy { DeviceDataTable(jdbi) }

    /**
     * 在一个事务里做两件事（写记录 + 换数据）。
     *
     * ⚠️ 这是本类存在的**核心理由**：`refresh()` 必须"要么都成、要么都不成"。
     *    文件方案里这只能靠"先写日志再换内存"的顺序约定，而进程在两行之间被 kill
     *    就会不一致；SQLite 的事务把这件事变成结构性的。
     */
    fun <T> transaction(block: (Handle) -> T): T =
        jdbi.inTransaction<T, RuntimeException> { h -> block(h) }

    /** 当前 schema 版本（迁移测试用）。 */
    fun schemaVersion(): Int =
        jdbi.open().use { h ->
            h.createQuery("SELECT version FROM schema_version ORDER BY version DESC LIMIT 1")
                .mapTo(Int::class.java)
                .one()
        }

    companion object {
        /** schema 版本：加表/改列时 +1，并在 [migrate] 里加一段。 */
        const val SCHEMA_VERSION: Int = 1

        /**
         * 打开（必要时创建）一个库。
         *
         * @param path `null` ⇒ 内存库（测试用；进程退出即丢）
         */
        fun open(path: Path?): SqliteStore {
            val url = if (path == null) {
                // 内存库：shared cache 让同一连接池里的多条连接看到同一个库
                "jdbc:sqlite:file:oecm?mode=memory&cache=shared&journal_mode=WAL&busy_timeout=5000"
            } else {
                Files.createDirectories(path.toAbsolutePath().parent)
                "jdbc:sqlite:${path.toAbsolutePath()}?journal_mode=WAL&busy_timeout=5000&synchronous=NORMAL"
            }
            val jdbi = Jdbi.create(url)
            val store = SqliteStore(jdbi, path ?: Path.of(":memory:"))
            // ⚠️ 内存库必须留一条常驻连接，否则最后一个连接关闭时库就没了
            if (path == null) {
                HOLD_OPEN.add(jdbi.open())
            }
            migrate(store)
            return store
        }

        /** 内存库的常驻连接（只在测试里用；生产路径不碰）。 */
        private val HOLD_OPEN = ArrayList<org.jdbi.v3.core.Handle>()

        private fun migrate(store: SqliteStore) {
            store.jdbi.open().use { h ->
                h.execute(
                    """
                    CREATE TABLE IF NOT EXISTS schema_version (
                      version INTEGER PRIMARY KEY,
                      applied_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                val current = h.createQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version")
                    .mapTo(Int::class.java).one()

                if (current < 1) {
                    h.execute(
                        """
                        CREATE TABLE IF NOT EXISTS device_data (
                          device     TEXT    NOT NULL,
                          kind       TEXT    NOT NULL,
                          payload    BLOB    NOT NULL,
                          fetched_at INTEGER NOT NULL,
                          digest     TEXT    NOT NULL,
                          partial    INTEGER NOT NULL DEFAULT 0,
                          PRIMARY KEY (device, kind)
                        )
                        """.trimIndent(),
                    )
                    h.execute(
                        """
                        CREATE TABLE IF NOT EXISTS data_changes (
                          id            INTEGER PRIMARY KEY AUTOINCREMENT,
                          device        TEXT    NOT NULL,
                          at            INTEGER NOT NULL,
                          step          TEXT    NOT NULL,
                          attempt_id    TEXT    NOT NULL,
                          actor         TEXT    NOT NULL,
                          outcome       TEXT    NOT NULL,
                          kind          TEXT    NOT NULL,
                          before_digest TEXT,
                          after_digest  TEXT,
                          added         TEXT    NOT NULL,
                          removed       TEXT    NOT NULL,
                          changed       TEXT    NOT NULL,
                          n_added       INTEGER NOT NULL,
                          n_removed     INTEGER NOT NULL,
                          n_changed     INTEGER NOT NULL,
                          truncated     INTEGER NOT NULL DEFAULT 0
                        )
                        """.trimIndent(),
                    )
                    // 防重：同一个 attempt 的同一个 kind 只允许一条（重试不会让"变化"发生两次）
                    h.execute(
                        "CREATE UNIQUE INDEX IF NOT EXISTS ux_changes_attempt " +
                            "ON data_changes(attempt_id, kind)",
                    )
                    // 按设备 + 时间查（面板的"最近变化"与排障）
                    h.execute(
                        "CREATE INDEX IF NOT EXISTS ix_changes_device_at ON data_changes(device, at)",
                    )
                    h.execute(
                        "INSERT INTO schema_version(version, applied_at) VALUES (1, ?)",
                        System.currentTimeMillis(),
                    )
                }
            }
        }
    }
}
