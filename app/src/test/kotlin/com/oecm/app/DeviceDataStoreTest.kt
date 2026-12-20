package com.oecm.app

import com.oecm.host.store.SqliteStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** C 批次数据层：每设备一份当前数据 + 每次刷新一条变化记录（同事务）。 */
class DeviceDataStoreTest {
    private fun store(dir: Path): SqliteStore =
        SqliteStore.open(dir.resolve("oecm.db")).also {
            it.devices.insert(
                com.oecm.host.store
                    .DeviceRow("DEV1", "10.0.0.1", 830, null, 1, 1L, "t"),
            )
        }

    private fun at(ms: Long) = Clock.fixed(Instant.ofEpochMilli(ms), ZoneOffset.UTC)

    @Test
    @DisplayName("★ 从未取过 ⇒ read 返回 null（与「取到了空」可区分）")
    fun absentIsNotNull(
        @TempDir dir: Path,
    ) {
        val s = store(dir)
        val data = DeviceDataStore(s, at(1000))
        assertNull(data.read("DEV1", DeviceDataStore.Kind.COMPONENTS))
    }

    @Test
    @DisplayName("★★ 第一次刷新：记一条变化，added 是全部键，beforeDigest 为 null")
    fun firstRefresh(
        @TempDir dir: Path,
    ) {
        val s = store(dir)
        val data = DeviceDataStore(s, at(2000))
        val r =
            data.refresh(
                "DEV1",
                DeviceDataStore.Kind.COMPONENTS,
                "payload-1".toByteArray(),
                listOf("port1" to "a", "port2" to "b"),
                actor = "operator",
                attemptId = "att-1",
            )
        assertTrue(r.firstFetch)
        assertEquals(listOf("port1", "port2"), r.added)
        assertTrue(r.removed.isEmpty() && r.changed.isEmpty())

        val history = data.history("DEV1")
        assertEquals(1, history.size)
        assertNull(history[0].beforeDigest, "第一次没有 before")
        assertEquals(DeviceDataStore.Kind.COMPONENTS, history[0].kind)
        assertEquals(2, history[0].countAdded)
    }

    @Test
    @DisplayName("★★ 第二次刷新：added/removed/changed 三种都要分得清")
    fun diffOnSecondRefresh(
        @TempDir dir: Path,
    ) {
        val s = store(dir)
        val data = DeviceDataStore(s, at(3000))
        data.refresh(
            "DEV1",
            DeviceDataStore.Kind.LINKS,
            "p1".toByteArray(),
            listOf("l1" to "a", "l2" to "b"),
            actor = "o",
            attemptId = "a1",
        )
        val r =
            data.refresh(
                "DEV1",
                DeviceDataStore.Kind.LINKS,
                "p2".toByteArray(),
                listOf("l1" to "a", "l2" to "B!", "l3" to "c"),
                actor = "o",
                attemptId = "a2",
            )

        assertEquals(false, r.firstFetch)
        assertEquals(listOf("l3"), r.added)
        assertTrue(r.removed.isEmpty())
        assertEquals(listOf("l2"), r.changed.map { it.key })

        val last = data.history("DEV1").first()
        assertEquals(1, last.countAdded)
        assertEquals(1, last.countChanged)
        assertEquals("l2", last.changed.single().key)
    }

    @Test
    @DisplayName("★★ 原子：刷新失败（约束/异常）不得留下「数据变了但没有记录」")
    fun atomicOnFailure(
        @TempDir dir: Path,
    ) {
        val s = store(dir)
        val data = DeviceDataStore(s, at(4000))
        // 用一个必然冲突的 attempt（先写一条同 attempt+kind），第二次刷新必须失败且不覆盖数据
        data.refresh(
            "DEV1",
            DeviceDataStore.Kind.ALARMS,
            "p1".toByteArray(),
            listOf("x" to "1"),
            actor = "o",
            attemptId = "same",
        )
        val threw =
            runCatching {
                data.refresh(
                    "DEV1",
                    DeviceDataStore.Kind.ALARMS,
                    "p2".toByteArray(),
                    listOf("x" to "2"),
                    actor = "o",
                    attemptId = "same",
                )
            }.isFailure
        assertTrue(threw, "同一 attempt+kind 重复写入必须被唯一索引拒绝")
        assertEquals(
            "p1",
            data.read("DEV1", DeviceDataStore.Kind.ALARMS)!!.payload.toString(Charsets.UTF_8),
            "失败后数据必须还是旧的（事务回滚）",
        )
    }

    @Test
    @DisplayName("★ fetchedAt 来自时钟：用户据此判断是否过时")
    fun fetchedAtComesFromClock(
        @TempDir dir: Path,
    ) {
        val s = store(dir)
        val data = DeviceDataStore(s, at(5000))
        val r =
            data.refresh(
                "DEV1",
                DeviceDataStore.Kind.SENTRY,
                "p".toByteArray(),
                emptyList(),
                actor = "o",
                attemptId = "s1",
            )
        assertEquals(Instant.ofEpochMilli(5000), r.slice.fetchedAt)
    }
}
