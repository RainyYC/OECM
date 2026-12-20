/*
 * OECM — session (test)
 * 受管目录监听器（§6.3 第二类受管资源，HANDOFF §4.3 缺口的证据）
 *
 * ============================================================================
 * 为什么这批断言不打在"closeManaged 被调用过"
 * ============================================================================
 * 监听器的泄漏形态与执行器一模一样（§6.3：真正泄漏的是线程与监听器）：
 *   - 只标记 closed，`take()` 上的守护线程仍在 → 持有插件类引用，ClassLoader 收不回
 *   - 关闭不幂等 → 卸载流程中断，留下既没卸干净又无法重试的插件
 *   - 关闭后还能注册目录 → 出现"登记在已回收插件名下"的孤儿监听
 * 故断言打在**可观察后果**上：线程真的没了、事件真的不再产生、
 * 回收后记账表归零、关闭后再注册当场报错。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.ManagedWatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds

class ManagedWatchTest {
    /** 拉取事件直到满足条件或超时（inotify 交付是异步的，不能假设"写完就到"）。 */
    private fun awaitEvents(
        svc: ManagedWatchServiceImpl,
        timeoutMillis: Long = 5_000,
        predicate: (List<WatchEventRecord>) -> Boolean,
    ): List<WatchEventRecord> {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        val acc = mutableListOf<WatchEventRecord>()
        while (System.nanoTime() < deadline) {
            acc += svc.drain()
            if (predicate(acc)) return acc
            Thread.sleep(20)
        }
        return acc
    }

    @Test
    @DisplayName("§6.3 监听器真的交付事件，且事件带目录归属（不是只返回一个句柄）")
    fun watchServiceDeliversEventsWithDirectoryAttribution(
        @TempDir dirA: Path,
        @TempDir dirB: Path,
    ) {
        val registry = ManagedResourceRegistry()
        val svc =
            ManagedWatchServiceFactory(registry).create("plugin-A", "listener")
                as ManagedWatchServiceImpl
        svc.register(dirA, StandardWatchEventKinds.ENTRY_CREATE)
        svc.register(dirB, StandardWatchEventKinds.ENTRY_CREATE)

        Files.writeString(dirA.resolve("cross-a.txt"), "a")
        Files.writeString(dirB.resolve("cross-b.txt"), "b")

        val events =
            awaitEvents(svc) { list ->
                list.any { it.context == "cross-a.txt" } && list.any { it.context == "cross-b.txt" }
            }
        val a = events.single { it.context == "cross-a.txt" }
        val b = events.single { it.context == "cross-b.txt" }
        assertEquals("ENTRY_CREATE", a.kind)
        assertEquals(dirA, a.directory, "事件必须能归属到具体目录（两个目录的事件不得混为一谈）")
        assertEquals(dirB, b.directory)
        assertNotNull(a.at)
        assertEquals(0L, svc.droppedCount, "消费及时时不得丢事件")

        // 两个目录句柄 + 服务本身都在记账表里（§6.3 按插件归属登记）
        assertEquals(3, registry.sizeOf("plugin-A"))
        registry.reclaimAll("plugin-A")
        assertEquals(0, registry.liveCount)
    }

    @Test
    @DisplayName("§6.3 只注册指定事件类型：没注册的事件不得被当成已注册（否则判据形同不存在）")
    fun onlyRegisteredKindsAreDelivered(
        @TempDir dir: Path,
    ) {
        val registry = ManagedResourceRegistry()
        val svc =
            ManagedWatchServiceFactory(registry).create("plugin-A", "create-only")
                as ManagedWatchServiceImpl
        svc.register(dir, StandardWatchEventKinds.ENTRY_CREATE)

        val file = dir.resolve("x.txt")
        Files.writeString(file, "x")
        awaitEvents(svc) { list -> list.any { it.kind == "ENTRY_CREATE" } }

        Files.delete(file)
        Thread.sleep(300) // 给 inotify 足够时间（若注册了删除，事件早该到了）
        val afterDelete = svc.drain()
        assertFalse(
            afterDelete.any { it.kind == "ENTRY_DELETE" },
            "只注册了 ENTRY_CREATE，却收到了 ENTRY_DELETE：注册参数被忽略了（实际=$afterDelete）",
        )
        registry.reclaimAll("plugin-A")
    }

    @Test
    @DisplayName("§6.3 回收后线程真的结束、句柄失效、且不得再注册目录（三条可观察后果）")
    fun reclaimStopsThreadAndForbidsLateRegistration(
        @TempDir dir: Path,
    ) {
        val registry = ManagedResourceRegistry()
        val svc =
            ManagedWatchServiceFactory(registry).create("plugin-A", "listener")
                as ManagedWatchServiceImpl
        svc.register(dir, StandardWatchEventKinds.ENTRY_CREATE)
        assertFalse(svc.isClosed)

        registry.reclaimAll("plugin-A")

        assertEquals(0, registry.sizeOf("plugin-A"), "监听器（含句柄）必须随插件卸载被回收")
        assertEquals(0, registry.liveCount, "回收后不得有未关闭的受管资源")
        assertTrue(svc.isClosed)
        assertTrue(
            svc.awaitPumpGone(3_000),
            "回收后监听线程必须结束 —— 否则它仍持有插件类引用（§6.3）",
        )
        // 已回收的插件不得再获得存活监听：晚到的注册必须当场报错，而不是静默建一个孤儿
        assertThrows(IllegalStateException::class.java) {
            svc.register(dir, StandardWatchEventKinds.ENTRY_CREATE)
        }
    }

    @Test
    @DisplayName("§6.3 不暴露裸 WatchService / WatchKey（API 层防线，反射检查）")
    fun rawWatchServiceIsNotExposed() {
        // ⚠️ 按**类型可赋值性**判定，而不是按类型名包含 "WatchService"：
        //    companion object 的内部类名里也带着 WatchService 字样，
        //    按名字匹配会把它们误报成泄漏（假阳性会让人把断言关掉）。
        val forbidden = listOf(java.nio.file.WatchService::class.java, java.nio.file.WatchKey::class.java)

        fun exposes(c: Class<*>): Boolean = forbidden.any { it.isAssignableFrom(c) }

        val returnTypes =
            ManagedWatchServiceImpl::class.java.methods
                .filter { exposes(it.returnType) }
                .map { it.name }
        assertTrue(returnTypes.isEmpty(), "公开方法不得返回 WatchService/WatchKey，实际=$returnTypes")

        val fieldTypes =
            ManagedWatchServiceImpl::class.java.fields // 仅 public 字段
                .filter { exposes(it.type) }
                .map { it.name }
        assertTrue(fieldTypes.isEmpty(), "不得有 public 的 WatchService/WatchKey 字段，实际=$fieldTypes")

        // 插件侧接口只给了 register + 生命周期（ManagedWatch 只能 cancel）
        val watchMethods =
            ManagedWatch::class.java.methods
                .map { it.name }
                .toSet()
        assertTrue(watchMethods.contains("cancel"))
        assertFalse(
            watchMethods.any { it.contains("Watch") && it != "cancel" },
            "ManagedWatch 不得暴露取事件/取底层对象的方法，实际=$watchMethods",
        )
    }

    @Test
    @DisplayName("§6.3 监听句柄可单独取消（插件主动停止监听目录）")
    fun handleCanBeCancelledIndividually(
        @TempDir dir: Path,
    ) {
        val registry = ManagedResourceRegistry()
        val svc =
            ManagedWatchServiceFactory(registry).create("plugin-A", "listener")
                as ManagedWatchServiceImpl
        val handle = svc.register(dir, StandardWatchEventKinds.ENTRY_CREATE)

        handle.cancel()
        handle.cancel() // 幂等
        // 句柄取消只影响该目录，服务本身仍可用（不得顺手把整个服务关掉）
        assertFalse(svc.isClosed, "取消单个目录句柄不得关闭整个监听器")
        registry.reclaimAll("plugin-A")
        assertEquals(0, registry.liveCount)
    }

    @Test
    @DisplayName("§6.3 已回收的插件不得再拿到受管监听器（晚到的申请当场失效，不留孤儿线程）")
    fun reclaimedPluginCannotAcquireLiveWatchService(
        @TempDir dir: Path,
    ) {
        val registry = ManagedResourceRegistry()
        registry.reclaimAll("plugin-A")

        val late =
            ManagedWatchServiceFactory(registry).create("plugin-A", "late")
                as ManagedWatchServiceImpl
        assertTrue(late.isClosed, "已回收插件拿到的监听器必须是已关闭的句柄")
        assertTrue(late.awaitPumpGone(2_000), "不得启动线程")
        assertThrows(IllegalStateException::class.java) {
            late.register(dir, StandardWatchEventKinds.ENTRY_CREATE)
        }
        assertEquals(0, registry.liveCount)
    }
}
