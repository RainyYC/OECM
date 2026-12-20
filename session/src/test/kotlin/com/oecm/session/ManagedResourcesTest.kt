/*
 * OECM — session (test)
 * 受管资源回收断言（§6.3 泄漏防线）
 *
 * ============================================================================
 * 为什么这批断言不能只看"close 被调用过"
 * ============================================================================
 * §6.3 说得很准：真正泄漏的是【线程与监听器】，不是类本身。
 * 于是有三种"看起来回收了"的假成功：
 *   a) 只标记 closed，线程仍在跑 → 卸载后线程继续持有插件类引用，
 *      ClassLoader 回收不了。断言"closeManaged 被调用"发现不了它。
 *   b) 关闭不幂等 → 第二次调用抛异常，卸载流程中断，
 *      留下一个既没卸干净又无法重试的插件。
 *   c) 回收后又允许申请新资源 → "卸载后残留"重新出现。
 * 故断言要打在【可观察的后果】上：任务是否真的不再执行、
 * 资源计数是否归零、已回收插件是否拿不到存活资源。
 * ============================================================================
 */
package com.oecm.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class ManagedResourcesTest {
    // ========================================================================
    // 归属与回收
    // ========================================================================

    @Test
    @DisplayName("§6.3 按插件归属登记：回收 A 不得触碰 B 的资源")
    fun reclaimIsScopedToPlugin() {
        val registry = ManagedResourceRegistry()
        val a = ManagedExecutorImpl("plugin-A", "exec", registry)
        val b = ManagedExecutorImpl("plugin-B", "exec", registry)

        assertEquals(1, registry.sizeOf("plugin-A"))
        assertEquals(1, registry.sizeOf("plugin-B"))
        assertEquals(2, registry.liveCount)

        registry.reclaimAll("plugin-A")

        // ⚠️ 关键：B 必须【仍然可用】。若回收实现按"全局清空"写，
        //    卸载一个插件会打断其它插件的工作，且不报错。
        assertEquals(0, registry.sizeOf("plugin-A"), "A 名下资源应被清空")
        assertEquals(1, registry.sizeOf("plugin-B"), "B 的资源不得被牵连")
        assertEquals(1, registry.liveCount)
    }

    @Test
    @DisplayName("§6.3 回收必须让【任务真的不再执行】（不只是标记 closed）")
    fun reclaimActuallyStopsTasks() {
        val registry = ManagedResourceRegistry()
        val exec = ManagedExecutorImpl("plugin-A", "ticker", registry)
        val ticks = AtomicInteger(0)

        exec.scheduleAtFixedRate(Duration.ofMillis(10), Duration.ofMillis(10)) { ticks.incrementAndGet() }
        // 等几个周期，确认它确实在跑（否则下面的断言会因"从来没跑过"而假通过）
        val deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos()
        while (ticks.get() < 2 && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(ticks.get() >= 2, "预热失败：周期任务从未执行，本断言将失去意义")

        registry.reclaimAll("plugin-A")

        // ⚠️ 核心断言：回收后任务必须停止推进。
        val afterReclaim = ticks.get()
        Thread.sleep(120)
        assertEquals(
            afterReclaim,
            ticks.get(),
            "回收后周期任务仍在执行 —— 这正是 §6.3 说的线程泄漏，" +
                "它会持有插件类引用并阻止 ClassLoader 回收",
        )
    }

    @Test
    @DisplayName("§6.3 回收是幂等的（reload 失败后重试不得抛异常）")
    fun reclaimIsIdempotent() {
        val registry = ManagedResourceRegistry()
        ManagedExecutorImpl("plugin-A", "exec", registry)

        val first = registry.reclaimAll("plugin-A")
        assertEquals(1, first)
        // 第二次调用不得抛异常，也不得重复计数
        val second = registry.reclaimAll("plugin-A")
        assertEquals(0, second, "第二次回收应无资源可收")
        val third = registry.reclaimAll("plugin-A")
        assertEquals(0, third)
    }

    @Test
    @DisplayName("§6.3 已回收的插件不得再拿到存活资源（否则卸载后残留会重现）")
    fun reclaimedPluginCannotAcquireLiveResources() {
        val registry = ManagedResourceRegistry()
        registry.reclaimAll("plugin-A")

        val late = ManagedExecutorImpl("plugin-A", "late", registry)
        val accepted = registry.register("plugin-A", late)

        assertFalse(accepted, "已回收的插件不得再登记存活资源")
        assertEquals(0, registry.sizeOf("plugin-A"), "晚到的资源不得留在记账表里")
        assertFalse(registry.isReclaimed("plugin-A") && registry.sizeOf("plugin-A") > 0)

        // ⚠️ 关键：晚到的资源必须【已被关闭】，而不是留在表里等人来收。
        //    断言方式是可观察后果：它提交的任务不得执行。
        val ran = AtomicInteger(0)
        late.submit { ran.incrementAndGet() }
        Thread.sleep(60)
        assertEquals(
            0,
            ran.get(),
            "已回收插件的执行器仍在执行任务 —— 插件卸载后线程残留（§6.3）",
        )
    }

    @Test
    @DisplayName("§6.3 已回收的插件可经 forget 重新装载（reload 路径）")
    fun forgetAllowsReload() {
        val registry = ManagedResourceRegistry()
        registry.reclaimAll("plugin-A")
        assertTrue(registry.isReclaimed("plugin-A"))

        registry.forget("plugin-A") // reload：插件重新装载
        assertFalse(registry.isReclaimed("plugin-A"))
        assertTrue(registry.register("plugin-A", ManagedExecutorImpl("plugin-A", "e2", registry)))
    }

    @Test
    @DisplayName("§6.3 单个资源关闭失败不得中断整批回收（一个坏资源不能导致全批泄漏）")
    fun oneFailingResourceDoesNotAbortReclaim() {
        val registry = ManagedResourceRegistry()
        val good = ManagedExecutorImpl("plugin-A", "good", registry)
        val bad =
            object : com.oecm.plugin.ManagedResource {
                override val resourceKind: String get() = "bad"

                override fun closeManaged() = throw RuntimeException("模拟：关闭失败")
            }
        val alsoGood = ManagedExecutorImpl("plugin-A", "alsoGood", registry)
        registry.register("plugin-A", bad)
        assertEquals(3, registry.sizeOf("plugin-A"))

        registry.reclaimAll("plugin-A")

        assertEquals(0, registry.sizeOf("plugin-A"), "整批必须清空，不因一个坏资源而中断")
        // 两个好资源必须真的被关（可观察后果：提交的任务不再执行）
        val ran = AtomicInteger(0)
        good.submit { ran.incrementAndGet() }
        alsoGood.submit { ran.incrementAndGet() }
        Thread.sleep(60)
        assertEquals(0, ran.get(), "好资源也必须被关闭")
    }

    // ========================================================================
    // 不暴露裸 ExecutorService（§6.3 的 API 层面防线）
    // ========================================================================

    @Test
    @DisplayName("§6.3 ManagedExecutor 不暴露裸 ExecutorService（反射检查公开接口）")
    fun managedExecutorDoesNotExposeRawExecutor() {
        val registry = ManagedResourceRegistry()
        val exec = ManagedExecutorImpl("plugin-A", "exec", registry)

        val exposed =
            ManagedExecutorImpl::class.java.methods
                .map { it.returnType.name }
                .filter { it.contains("Executor") || it.contains("Thread") }

        assertTrue(
            exposed.isEmpty(),
            "ManagedExecutor 的公开方法不得返回 ExecutorService/Thread 等可被 wrap 的类型，实际=$exposed",
        )
        // 公开方法只应有提交入口与生命周期，不应有 shutdown/wait 之类
        val names =
            ManagedExecutorImpl::class.java.methods
                .map { it.name }
                .toSet()
        assertFalse(names.contains("shutdown"), "不得暴露 shutdown —— 生命周期由核心掌握")
        assertFalse(names.contains("shutdownNow"))
        assertTrue(names.contains("submit") || names.contains("scheduleAtFixedRate"))
        assertNotNull(exec)
    }

    @Test
    @DisplayName("§6.3 受管任务可取消，且取消后不再执行")
    fun managedTaskCanBeCancelled() {
        val registry = ManagedResourceRegistry()
        val exec = ManagedExecutorImpl("plugin-A", "exec", registry)
        val ran = AtomicInteger(0)

        val task = exec.scheduleAtFixedRate(Duration.ofMillis(5), Duration.ofMillis(5)) { ran.incrementAndGet() }
        val deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos()
        while (ran.get() < 2 && System.nanoTime() < deadline) Thread.sleep(3)
        assertTrue(ran.get() >= 2, "预热失败：任务从未执行")

        task.cancel()
        val afterCancel = ran.get()
        Thread.sleep(80)
        assertTrue(
            ran.get() - afterCancel <= 1,
            "取消后任务不得继续按周期执行（实际又跑了 ${ran.get() - afterCancel} 次）",
        )
    }

    @Test
    @DisplayName("§6.3 受管资源计数归零是可断言的泄漏指标")
    fun liveCountReturnsToZeroAfterFullReclaim() {
        val registry = ManagedResourceRegistry()
        (1..3).forEach { i -> ManagedExecutorImpl("plugin-$i", "exec", registry) }
        assertEquals(3, registry.liveCount)

        (1..3).forEach { i -> registry.reclaimAll("plugin-$i") }
        assertEquals(0, registry.liveCount, "全部回收后不得有未关闭的受管资源")
        assertEquals(3, registry.createdCount)
        assertEquals(3, registry.closedCount)
    }

    // ========================================================================
    // 受管会话租约（§6.3 第三类受管资源）
    // ========================================================================

    @Test
    @DisplayName("§6.3 受管会话租约：onStop 回收后租约失效，且底层会话不被误关")
    fun sessionLeaseIsReclaimedWithoutClosingUnderlyingSession() =
        kotlinx.coroutines.runBlocking {
            val fake = fakeDevice("OXC-A")
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val registry = ManagedResourceRegistry()
            val channel = WriteChannel(arbiter, InMemoryWriteAuditSink())
            val sessions = ManagedSessionFactory(arbiter, registry, channel)

            val lease = sessions.acquire("plugin-A", fake.device, "巡检")
            // 通过租约做一次真实读，确认租约可用
            lease.rpc(com.oecm.plugin.Rpc(xml = "<rpc><get-config><source><running/></source></get-config></rpc>"))
            val underlying = arbiter.currentSessionForTest(fake.device)
            assertTrue(underlying!!.isOpen)
            assertEquals(1, registry.sizeOf("plugin-A"))

            registry.reclaimAll("plugin-A")

            assertEquals(0, registry.sizeOf("plugin-A"), "租约必须随插件卸载被回收")
            assertFalse((lease as ManagedSessionFacade).isActive, "回收后租约必须失效")

            // ⚠️ 关键：底层会话不得被关闭 —— 它可能正被其它插件共用
            //    （"每设备单会话"的含义正是如此）。关它等于插件 A 的卸载
            //    打断了插件 B 的工作，且这个错误不会报错。
            assertTrue(underlying.isOpen, "回收租约不得关闭底层会话（其它插件可能正在共用）")

            // 回收后经该租约下发必须失败，而不是静默重建一个新会话
            try {
                lease.rpc(com.oecm.plugin.Rpc(xml = "<rpc><get-config/></rpc>"))
                throw AssertionError("已回收的租约不得继续下发 RPC（§6.3 泄漏防线）")
            } catch (e: DirectWriteForbiddenException) {
                // 期望
            }
            arbiter.close()
        }

    @Test
    @DisplayName("§6.3 同一设备的多个插件租约互不影响：一个被回收，另一个仍可用")
    fun onePluginLeaseDoesNotAffectAnother() =
        kotlinx.coroutines.runBlocking {
            val fake = fakeDevice("OXC-A")
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val registry = ManagedResourceRegistry()
            val channel = WriteChannel(arbiter, InMemoryWriteAuditSink())
            val sessions = ManagedSessionFactory(arbiter, registry, channel)

            val a = sessions.acquire("plugin-A", fake.device, "用途A")
            val b = sessions.acquire("plugin-B", fake.device, "用途B")
            assertEquals(1, registry.sizeOf("plugin-A"))
            assertEquals(1, registry.sizeOf("plugin-B"))

            registry.reclaimAll("plugin-A")

            assertFalse((a as ManagedSessionFacade).isActive)
            assertTrue((b as ManagedSessionFacade).isActive, "B 的租约不得被 A 的卸载牵连")
            // 两个门面共享同一底层会话（§9.6 每设备单会话复用）
            b.rpc(com.oecm.plugin.Rpc(xml = "<rpc><get-config><source><running/></source></get-config></rpc>"))
            assertEquals(1, host.openCountOf(fake.device), "两个插件共用同一设备的同一会话")
            arbiter.close()
        }

    // ========================================================================
    // 坑 4 回归：执行器必须【自登记】
    // ========================================================================

    @Test
    @DisplayName("坑 4 回归（§6.3）：ManagedExecutorImpl 必须自己登记进记账表，reclaimAll 才收得到它")
    fun executorRegistersItselfSoReclaimCanReachIt() {
        val registry = ManagedResourceRegistry()
        val exec = ManagedExecutorImpl("plugin-A", "leaky-pool", registry)

        // ⚠️ 直接钉住"登记过"这件事：漏登记的后果不是报错，而是 reclaimAll 遍历不到它，
        //    插件卸载后线程池继续跑（§6.3：真正泄漏的是线程）。
        //    交接记录（坑 4）正是被这一条逼出来的修复，故它在回归断言里必须有位置。
        assertEquals(1, registry.sizeOf("plugin-A"), "执行器未自登记 → 回收永远收不到它")
        assertEquals(1, registry.reclaimAll("plugin-A"), "回收必须真的收到这个执行器")

        // 可观察后果：回收后提交的任务不得执行（不只是标记 closed）
        val ran = AtomicInteger(0)
        exec.submit { ran.incrementAndGet() }
        Thread.sleep(60)
        assertEquals(0, ran.get(), "回收后执行器仍在执行任务 → 线程泄漏")
        assertEquals(0, registry.liveCount)
    }
}

/**
 * 关闭之后再提交（2026-11-02 审计发现）。
 *
 * 独立成类：验的是"关闭后提交不得泄漏登记"，与归属/回收的组织方式无关。
 */
class ManagedExecutorClosedSubmitTest {
    @Test
    @DisplayName("★★ 关闭后再提交：句柄必须被注销（否则 liveCount 逐次增长）")
    fun submitAfterCloseDoesNotLeak() {
        val registry = ManagedResourceRegistry()
        val exec = ManagedExecutorImpl("plugin-Z", "exec-z", registry)
        exec.closeManaged() // 先关
        val before = registry.liveCount
        repeat(50) {
            val t = exec.submit(Runnable { })
            // 关闭后提交必须立刻可取消（不能假装在跑）；幂等，重复取消无副作用。
            t.cancel()
        }
        assertEquals(
            before,
            registry.liveCount,
            "关闭后提交不得留下永远登记的句柄：before=" + before + " after=" + registry.liveCount,
        )
    }
}
