/*
 * OECM — southbound / transport / netconf
 * 传输层策略单测：串行化、重连、**写路径不重放**、关闭语义
 *
 * ⚠️ 【为什么这些断言必须存在】
 *    它们是"重连"这件事里唯一会出事的部分。重连本身很简单，难的是**重连之后做什么**：
 *      - 只读 RPC 重发一次：安全；
 *      - 写 RPC 重发：**危险**——设备可能已经执行（回包丢了），重发就是执行两次。
 *        §4.6 的 confirmed-commit 兜底**不能**当作重放的理由：重放 commit 会重置
 *        超时窗口，反而让"超时自动回滚"失效。
 *    这类错误在真机上的表现是"偶发多出一条交叉"，事后极难归因，故必须在本地钉死。
 *
 * ⚠️ 本文件用**假通道工厂**，不起 SSH：这样"第一次连接坏、第二次好"这种场景
 *    可以被精确构造，而不是靠运气复现。
 */
package com.oecm.southbound.transport.netconf

import com.oecm.plugin.Rpc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class NetconfSshTransportTest {
    private val base = NS_NETCONF_BASE

    private fun getRpc(): Rpc = Rpc("""<rpc xmlns="$base"><get/></rpc>""", "get-full")

    private fun editRpc(): Rpc =
        Rpc(
            NetconfRpcTemplates.editConfigCandidate("<links/>"),
            "edit-cross",
        )

    /**
     * 连接配置。
     *
     * ⚠️ **两个超时默认都取"环境容忍度"**（见 [TestBudget]）：本文件除少数几条外，
     *    判据都是串行化 / 重连 / 报文形态，**不是延迟**。原来写死的 2s/3s 在 2 核 CI
     *    上会随机不够（实测复现：12 核占满 + 压单核 ⇒ 6 次里 3 次失败，签名与 CI 逐字一致）。
     * ⚠️ 「超时就是要断言的结论」的用例请显式传 [TestBudget.TIMEOUT_IS_THE_CRITERION_MS]。
     */
    private fun config(
        rpcTimeoutMillis: Long = TestBudget.WALL_CLOCK_TOLERANCE_MS,
        connectTimeoutMillis: Long = TestBudget.WALL_CLOCK_TOLERANCE_MS,
    ) = NetconfConnectConfig(
        host = "127.0.0.1",
        port = 830,
        username = "u",
        password = "p",
        connectTimeoutMillis = connectTimeoutMillis,
        idleTimeoutMillis = rpcTimeoutMillis,
    )

    // ========================================================================
    // 测试替身：设备背书的通道 + 可编排的工厂
    // ========================================================================

    /** 把一条 [ScriptedNetconfDevice] 当成一条"通道"。 */
    private class DeviceChannel(
        private val device: ScriptedNetconfDevice,
    ) : NetconfChannel {
        override val input: InputStream get() = device.clientInput
        override val output: OutputStream get() = device.clientOutput

        override fun close() = device.close()
    }

    /**
     * 写完第 [failWritesAfter] 次之后开始抛 IOException 的通道。
     *
     * 第 1 次写是 hello，第 2 次就是第一条 RPC —— 所以 `failWritesAfter = 1`
     * 表示"hello 正常，第一条 RPC 写到一半链路断了"。
     */
    private class BrokenWriteChannel(
        private val device: ScriptedNetconfDevice,
        private val failWritesAfter: Int,
    ) : NetconfChannel {
        private var writes = 0
        override val input: InputStream get() = device.clientInput
        override val output: OutputStream =
            object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()))

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    writes++
                    if (writes > failWritesAfter) throw IOException("模拟链路中断（第 $writes 次写）")
                    device.clientOutput.write(b, off, len)
                    device.clientOutput.flush()
                }

                override fun flush() = device.clientOutput.flush()
            }

        override fun close() = device.close()
    }

    /**
     * 可编排的通道工厂。
     *
     * @param plans 每次 open() 依次取一份；用完后按 [fallback] 造新设备
     */
    private class FakeChannelFactory(
        private val plans: MutableList<() -> NetconfChannel> = mutableListOf(),
        private val fallback: () -> NetconfChannel = { DeviceChannel(ScriptedNetconfDevice()) },
    ) : NetconfChannelFactory {
        var openCount = 0
            private set
        val allDevices = mutableListOf<ScriptedNetconfDevice>()

        fun addDevice(
            device: ScriptedNetconfDevice,
            broken: Boolean = false,
            failWritesAfter: Int = 1,
        ) {
            allDevices.add(device)
            plans.add(
                if (broken) {
                    ({ BrokenWriteChannel(device, failWritesAfter) })
                } else {
                    ({ DeviceChannel(device) })
                },
            )
        }

        override fun open(): NetconfChannel {
            openCount++
            val plan = if (plans.isNotEmpty()) plans.removeAt(0) else fallback
            return plan()
        }
    }

    // ========================================================================
    // 1. 正常路径：message-id / 会话 id / framing 都对上层可见
    // ========================================================================

    @Test
    fun `一次 get 走完全链路，且审计需要的字段都可取到`(): Unit =
        runBlocking {
            val device =
                ScriptedNetconfDevice(sessionId = 555, responder = { rpc ->
                    ScriptedNetconfDevice.dataReply(rpc.messageId, "<components/>")
                })
            val factory = FakeChannelFactory().also { it.addDevice(device) }
            val transport = NetconfSshTransport(config(), factory)
            try {
                val reply = transport.rpc(getRpc())

                assertTrue(reply.xml.contains("<components/>"))
                assertEquals(1, transport.connectionCount)
                assertEquals(555, transport.deviceSessionId, "§9.1 的 who 需要会话 id")
                assertEquals(1, transport.lastRpcMessageId, "§9.1 的 who 需要 RPC message-id")
                assertEquals(NetconfFraming.CHUNKED, transport.framing)
                assertEquals(1, device.receivedRpcs.size)
            } finally {
                transport.close()
            }
        }

    @Test
    fun `同名传输实例上的并发 RPC 被串行化——不交错`(): Unit =
        runBlocking {
            // §4.6 实测：多会话并发写会触发设备 21001899。同一实例上必须排队。
            val device = ScriptedNetconfDevice()
            val factory = FakeChannelFactory().also { it.addDevice(device) }
            val transport = NetconfSshTransport(config(), factory)
            try {
                // ⚠️⚠️ 三个协程必须**真的并发**，否则这条用例名不副实：
                //    原先用 `async {}`（继承 runBlocking 的**单线程**事件循环）+ 阻塞式等待，
                //    三次 RPC 其实被"同一个线程"天然串起来了 —— 于是去掉那把锁它也可能照绿，
                //    验的是调度器而不是产品。这里改用 Dispatchers.Default（多线程）：
                //    此时**只有那把 mutex** 能保证不交错，用例才真的在验产品。
                // ⚠️ 包一层是为了**诊断**：并发写若破坏串行化，症状往往是"解不出报文"这类
                //    底层异常（实测去掉 mutex 后表现为 IndexOutOfBoundsException）。
                //    直接把裸异常抛出去，读者会以为是解码器的 bug，而不是"串行化被破坏"。
                //    ⚠️ 这里只**包装信息**，不改变任何判据：任何异常仍然让用例红。
                val results =
                    try {
                        (1..3).map { async(Dispatchers.Default) { transport.rpc(getRpc()) } }.awaitAll()
                    } catch (t: Throwable) {
                        throw AssertionError(
                            "同一传输实例上的并发 RPC 未能串行完成：${t::class.simpleName}: ${t.message}。" +
                                "本用例的判据是【同一实例上的 RPC 必须排队】（§4.6 实测：并发写会触发设备 21001899）。" +
                                "出现解码/索引类底层异常通常说明三条报文交错写进了同一条通道——即串行化被破坏。",
                            t,
                        )
                    }
                assertEquals(3, results.size)
                assertEquals(1, transport.connectionCount, "同一实例只应建一条会话")
                assertEquals(
                    listOf(1, 2, 3),
                    device.receivedRpcs.map { it.messageId },
                    "message-id 必须严格递增，说明三次 RPC 是**排队**执行的",
                )
            } finally {
                transport.close()
            }
        }

    // ========================================================================
    // 2. 重连策略：只读可重试，写路径绝不重放
    // ========================================================================

    @Test
    fun `只读 RPC 遇到传输层故障会重连并重试一次`(): Unit =
        runBlocking {
            val failing = ScriptedNetconfDevice()
            val healthy =
                ScriptedNetconfDevice(responder = { rpc ->
                    ScriptedNetconfDevice.dataReply(rpc.messageId, "<components/>")
                })
            val factory =
                FakeChannelFactory()
                    .also { it.addDevice(failing, broken = true, failWritesAfter = 1) }
                    .also { it.addDevice(healthy) }

            val transport = NetconfSshTransport(config(), factory)
            try {
                val reply = transport.rpc(getRpc())
                assertTrue(reply.xml.contains("<components/>"), "重连后应重发并成功")
                assertEquals(2, transport.connectionCount, "必须真的重连了一次")
                assertEquals(2, factory.openCount)
            } finally {
                transport.close()
            }
        }

    @Test
    fun `写 RPC 遇到传输层故障【不】重放——只抛异常`(): Unit =
        runBlocking {
            val failing = ScriptedNetconfDevice()
            val factory =
                FakeChannelFactory()
                    .also { it.addDevice(failing, broken = true, failWritesAfter = 1) }

            val transport = NetconfSshTransport(config(), factory)
            try {
                assertThrows(NetconfTransportException::class.java) {
                    runBlocking { transport.rpc(editRpc()) }
                }
                assertEquals(
                    1,
                    factory.openCount,
                    "写操作在传输层故障后**不得**自动重放（设备可能已执行，重放=执行两次）",
                )
            } finally {
                transport.close()
            }
        }

    @Test
    fun `建连失败可以重试——建连没有副作用`(): Unit =
        runBlocking {
            // 第一次 open 直接抛；第二次给一条好通道。写操作也允许（建连不改设备状态）。
            val good = ScriptedNetconfDevice()
            var opens = 0
            val factory =
                object : NetconfChannelFactory {
                    override fun open(): NetconfChannel {
                        opens++
                        if (opens == 1) throw NetconfConnectException("模拟：第一次建连失败")
                        return DeviceChannel(good)
                    }
                }
            val transport = NetconfSshTransport(config(), factory)
            try {
                val reply = transport.rpc(editRpc())
                assertTrue(reply.xml.contains("<ok/>"))
                assertEquals(1, transport.connectionCount, "只有第二次建连成功")
            } finally {
                transport.close()
            }
        }

    @Test
    fun `全部建连尝试失败时抛出建连异常`(): Unit =
        runBlocking {
            val factory =
                object : NetconfChannelFactory {
                    var opens = 0

                    override fun open(): NetconfChannel {
                        opens++
                        throw NetconfConnectException("模拟：连不上（第 $opens 次）")
                    }
                }
            val transport = NetconfSshTransport(config(), factory)
            try {
                assertThrows(NetconfConnectException::class.java) {
                    runBlocking { transport.rpc(getRpc()) }
                }
                assertEquals(
                    NetconfSshTransport.MAX_CONNECT_RETRIES + 1,
                    factory.opens,
                    "建连失败应重试到上限",
                )
            } finally {
                transport.close()
            }
        }

    @Test
    fun `设备超时后不重发——结果未知，交给上层处置`(): Unit =
        runBlocking {
            val slow = ScriptedNetconfDevice(responder = { _ -> null }) // 永不回复
            val factory = FakeChannelFactory().also { it.addDevice(slow) }
            val transport =
                NetconfSshTransport(
                    // ⚠️ 这一条"超时"**就是判据**（不得重发的前提是"客户端确实超时了"），
                    //    故显式用短超时；上面的 config() 默认值是环境容忍度，两者不可混用。
                    config(rpcTimeoutMillis = TestBudget.TIMEOUT_IS_THE_CRITERION_MS),
                    factory,
                )
            try {
                assertThrows(NetconfTimeoutException::class.java) {
                    runBlocking { transport.rpc(getRpc()) }
                }
                // ⚠️⚠️ 这里曾经直接 `assertEquals(1, slow.receivedRpcs.size)` —— 与 CI 上那条
                //      `expected CHUNKED but was null` 是**同一个病**：`receivedRpcs` 由**设备线程**写，
                //      而"客户端超时"这件事**不能**证明设备已经读到并解码了那条 RPC
                //      （超时恰恰意味着我们没等到设备的任何回应）。CI 慢的时候设备线程还没来得及
                //      解码，size 会是 0 ⇒ 假失败。
                //      正确做法：先**确定性等待**"设备已收到 1 条"，再断言没有第 2 条。
                assertTrue(
                    // 等到"设备确实读到了那条 RPC"为止：这是**环境容忍度**（判据是"不得重发"）。
                    slow.awaitRpcCount(1, TestBudget.WALL_CLOCK_TOLERANCE_MS),
                    "设备未在 2s 内收到那一条 RPC —— 超时用例的前提（设备确实读到了）不成立，" +
                        "此时断言'不得重发'没有意义",
                )
                assertEquals(1, slow.receivedRpcs.size, "超时不得重发（重发会让设备收到两次）")
                // ★ 并且给它一个**有界**的观察窗：重发（若有）会在超时后很快到；窗口内出现第 2 条即红。
                assertFalse(
                    // 有界观察窗（见 TestBudget）——太短会在被抢的机器上漏报"迟到的重发"。
                    slow.awaitRpcCount(2, TestBudget.NO_SECOND_EVENT_WINDOW_MS),
                    "超时之后仍然出现了第 2 条 RPC —— 结果未知的写不能重发：${slow.receivedRpcs.size} 条",
                )
            } finally {
                transport.close()
            }
        }

    // ========================================================================
    // 3. 关闭语义
    // ========================================================================

    @Test
    fun `close 幂等，关闭后再发 RPC 立即失败`(): Unit =
        runBlocking {
            val factory = FakeChannelFactory().also { it.addDevice(ScriptedNetconfDevice()) }
            val transport = NetconfSshTransport(config(), factory)
            transport.close()
            transport.close() // 幂等
            assertThrows(IllegalStateException::class.java) {
                runBlocking { transport.rpc(getRpc()) }
            }
        }

    @Test
    fun `协议标识是 netconf-ssh`() {
        val factory = FakeChannelFactory()
        val transport = NetconfSshTransport(config(), factory)
        assertEquals("netconf-ssh", transport.protocol)
        transport.close()
    }
}
