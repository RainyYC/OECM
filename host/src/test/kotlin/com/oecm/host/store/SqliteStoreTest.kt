/*
 * OECM — host：SQLite 存储层的自证
 *
 * 这几条网钉的是**这个层存在的理由**，不是"能存取"：
 *   ① WAL 真的开着（否则并发读会被写阻塞，"面板查询不挡巡检"就是空话）；
 *   ② 事务真的原子（写记录 + 换数据必须同生同死，否则会出现"数据变了但没有记录"）；
 *   ③ 同一 attempt 不会重复记（重试不该让"变化"看起来发生两次）；
 *   ④ "从未取过" 与 "取过但为空" 可区分（`read` 返回 null vs 返回空 payload）。
 */
package com.oecm.host.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SqliteStoreTest {
    /** 建一台设备：`device_data` 有外键，先有设备才允许写数据。 */
    private fun seedDevice(
        store: SqliteStore,
        id: String = "oxc-a",
    ) {
        store.devices.insert(DeviceRow(id, "127.0.0.1", 830, null, 1, 1L, "operator"))
    }

    private fun rec(
        device: String = "oxc-a",
        kind: String = "components",
        attemptId: String = "att-1",
        before: String? = "aa",
        after: String? = "bb",
    ) = ChangeRecord(
        device = device,
        at = 1_700_000_000_000,
        step = "components",
        attemptId = attemptId,
        actor = "operator",
        outcome = ChangeRecord.Outcome.OK,
        kind = kind,
        beforeDigest = before,
        afterDigest = after,
        added = listOf("PORT-1-1-1"),
        removed = listOf("PORT-1-1-9"),
        changed = listOf(ChangeRecord.FieldChange("PORT-1-1-2", "rxPower", "-10.0", "-9.8")),
    )

    @Test
    @DisplayName("★ WAL 真的开着（并发读不被写阻塞的前提）")
    fun walIsEnabled(
        @TempDir dir: Path,
    ) {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        val mode =
            store.tx {
                org.jetbrains.exposed.sql.transactions.transaction(store.db) {
                    exec("PRAGMA journal_mode") { rs -> if (rs.next()) rs.getString(1) else "" } ?: ""
                }
            }
        assertEquals("wal", mode.lowercase(), "journal_mode 必须是 WAL：实际=$mode")
    }

    @Test
    @DisplayName("★ schema 迁移到位：两张表 + 版本号")
    fun schemaIsMigrated(
        @TempDir dir: Path,
    ) {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        assertEquals(SqliteStore.SCHEMA_VERSION, store.schemaVersion())
        // 幂等：再开一次不重复迁移、也不报错
        val again = SqliteStore.open(dir.resolve("oecm.db"))
        assertEquals(SqliteStore.SCHEMA_VERSION, again.schemaVersion())
    }

    @Test
    @DisplayName("★★ 事务原子：换数据与写记录同生同死（中途抛出 ⇒ 两样都不留）")
    fun transactionIsAtomic(
        @TempDir dir: Path,
    ) {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        seedDevice(store)

        // 反例：写记录成功、换数据后故意抛 —— 两样都必须回滚
        assertThrows<IllegalStateException> {
            store.tx {
                store.changes.append(rec())
                store.deviceData.upsert(
                    DeviceDataRow("oxc-a", "components", byteArrayOf(1, 2, 3), 1L, "bb", false),
                )
                throw IllegalStateException("模拟提交前失败")
            }
        }
        assertNull(
            store.deviceData.read("oxc-a", "components"),
            "事务回滚后数据不该留下（否则就是'数据变了但没有记录'的另一面）",
        )
        assertEquals(0, store.changes.countFor("oxc-a"), "事务回滚后记录也不该留下")

        // 正例：同样的动作不抛 ⇒ 两样都在
        store.tx {
            store.changes.append(rec())
            store.deviceData.upsert(
                DeviceDataRow("oxc-a", "components", byteArrayOf(1, 2, 3), 1L, "bb", false),
            )
        }
        assertNotNull(store.deviceData.read("oxc-a", "components"))
        assertEquals(1, store.changes.countFor("oxc-a"))
    }

    @Test
    @DisplayName("★★ 同一 attempt 同一 kind 不得重复记（重试不能让'变化'发生两次）")
    fun duplicateAttemptIsRejected(
        @TempDir dir: Path,
    ) {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        seedDevice(store)
        store.changes.append(rec(attemptId = "att-1"))
        assertThrows<Exception> {
            store.changes.append(rec(attemptId = "att-1"))
        }
        assertEquals(1, store.changes.countFor("oxc-a"))
        // 不同 kind 可以各有一条
        store.changes.append(rec(attemptId = "att-1", kind = "links"))
        assertEquals(2, store.changes.countFor("oxc-a"))
    }

    @Test
    @DisplayName("★ 往返保真：列表/字段变化经过编码解码不变形（含逗号与特殊字符）")
    fun roundTripPreservesContent(
        @TempDir dir: Path,
    ) {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        seedDevice(store)
        val tricky =
            rec().copy(
                added = listOf("PORT-1,1-1", "PORT-1-1-2"),
                changed =
                    listOf(
                        ChangeRecord.FieldChange("PORT-1,1-1", "state", "IN_SERVICE", "OUT_OF_SERVICE"),
                    ),
            )
        store.changes.append(tricky)
        val back = store.changes.recent("oxc-a").single()
        assertEquals(tricky.added, back.added, "含逗号的 key 不能被劈开")
        assertEquals(tricky.changed, back.changed)
        assertEquals(tricky.summary(), back.summary())
    }

    @Test
    @DisplayName("★ '从未取过' 与 '取过' 可区分")
    fun absentVersusPresent(
        @TempDir dir: Path,
    ) {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        seedDevice(store)
        assertNull(store.deviceData.read("oxc-a", "links"), "从未取过 ⇒ null")
        store.deviceData.upsert(DeviceDataRow("oxc-a", "links", byteArrayOf(), 1L, "d", false))
        val row = store.deviceData.read("oxc-a", "links")
        assertNotNull(row, "取过（哪怕是空）⇒ 非 null")
        assertEquals(0, row!!.payload.size)
    }

    @Test
    @DisplayName("★ 覆盖写：同一 device+kind 只有一行，fetchedAt 随之推进")
    fun upsertOverwrites(
        @TempDir dir: Path,
    ) {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        seedDevice(store)
        store.deviceData.upsert(DeviceDataRow("oxc-a", "components", byteArrayOf(1), 100L, "d1", false))
        store.deviceData.upsert(DeviceDataRow("oxc-a", "components", byteArrayOf(2), 200L, "d2", true))
        val rows = store.deviceData.readAll("oxc-a")
        assertEquals(1, rows.size, "一类数据只许一行")
        assertEquals(200L, rows.single().fetchedAt)
        assertEquals("d2", rows.single().digest)
        assertTrue(rows.single().partial)
    }

    @Test
    @DisplayName("★★ 外键真的生效（SQLite 默认**不**启用它；漏掉 pragma 等于没有外键）")
    fun foreignKeysAreEnforced(
        @TempDir dir: Path,
    ) {
        val store = SqliteStore.open(dir.resolve("oecm.db"))
        val on =
            store.tx {
                org.jetbrains.exposed.sql.transactions.transaction(store.db) {
                    exec("PRAGMA foreign_keys") { rs -> if (rs.next()) rs.getInt(1) else 0 } ?: 0
                }
            }
        assertEquals(1, on, "PRAGMA foreign_keys 必须为 1（连接串里要有 foreign_keys=on）")
    }
}
