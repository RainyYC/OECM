package com.oecm.mockdevice

import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ChannelSubsystem
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 端到端：**真的** SSH 服务 + `netconf` subsystem + RFC6242 framing（MINA 客户端）。
 *
 * ⚠️ 这组断言存在的唯一理由：证明前面那些纯函数/协议断言**确实发生在真实字节流上**。
 *    具体地，它钉住三件"只测接口测不到"的事：
 *      ① SSH 握手 + 口令认证 + subsystem 名字必须是 `netconf`（不是 shell/exec）；
 *      ② hello 走 `]]>]]>`、之后走 `\n#<len>\n`（协商结果体现在线上的字节里）；
 *      ③ `receivedRpcs` 记录的是**客户端真实发出的报文**——
 *         §4.6 的"`<confirmed/>` 必须是空元素"只有靠它才能验证：客户端收什么都可以装，
 *         但服务端看到的是它发出去的字节。
 */
@DisplayName("mock 设备端到端：真 SSH（MINA 客户端）")
@Timeout(60)
class MockDeviceServerTest {
    private val data =
        """
        <components xmlns="http://example.com/oecm">
          <component><name>PORT-1-1-1</name><power>-60.0</power></component>
          <component><name>PORT-1-1-2</name><power>-61.0</power></component>
        </components>
        """.trimIndent()

    private val rpcErrorReply =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="102">
         <rpc-error>
          <error-type>protocol</error-type>
          <error-tag>invalid-value</error-tag>
          <error-severity>error</error-severity>
          <error-message xml:lang="en">Invalid value for the requested node.</error-message>
          <error-info><bad-element>components</bad-element></error-info>
         </rpc-error>
        </rpc-reply>
        """.trimIndent()

    private fun rpc(
        body: String,
        id: String = "102",
    ): String =
        """<?xml version="1.0" encoding="UTF-8"?>
           |<rpc xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="$id">$body</rpc>
        """.trimMargin()

    // ------------------------------------------------------------------ 客户端夹具

    /** 把 socket 上的字节搬进阻塞队列：测试侧可以带超时地取，避免挂死。 */
    private class StreamReader(
        input: InputStream,
    ) {
        private val queue = LinkedBlockingQueue<ByteArray>()

        @Volatile private var eof = false

        init {
            Thread({
                val buf = ByteArray(4096)
                while (true) {
                    val n =
                        try {
                            input.read(buf)
                        } catch (e: Exception) {
                            -1
                        }
                    if (n < 0) {
                        eof = true
                        break
                    }
                    if (n > 0) queue.put(buf.copyOf(n))
                }
            }, "mock-device-test-reader").apply { isDaemon = true }.start()
        }

        fun next(timeoutMillis: Long = 10_000): ByteArray? =
            queue.poll(timeoutMillis, TimeUnit.MILLISECONDS).also {
                if (it == null && eof) return null
                if (it == null) error("等待 mock 设备的数据超时（${timeoutMillis}ms）")
            }

        fun awaitEof(timeoutMillis: Long = 10_000): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMillis
            while (System.currentTimeMillis() < deadline) {
                if (queue.poll(100, TimeUnit.MILLISECONDS) != null) continue
                if (eof) return true
            }
            return false
        }
    }

    /** 最朴素的 NETCONF 客户端：MINA 的 SSH 客户端 + 手写 framing。 */
    private class Client(
        handle: MockDeviceHandle,
    ) : AutoCloseable {
        private val ssh = SshClient.setUpDefaultClient()
        private val session: ClientSession
        private val channel: ChannelSubsystem
        private val reader: StreamReader

        /** 写向服务端（`getInvertedIn` = 送入通道输入流，即发给对端）。 */
        val out: OutputStream

        init {
            ssh.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
            ssh.start()
            session =
                ssh
                    .connect(handle.username, handle.host, handle.port)
                    .verify(10, TimeUnit.SECONDS)
                    .session
            session.addPasswordIdentity(handle.password)
            session.auth().verify(10, TimeUnit.SECONDS)
            channel = session.createSubsystemChannel("netconf")
            channel.open().verify(10, TimeUnit.SECONDS)
            out = channel.getInvertedIn()
            reader = StreamReader(channel.getInvertedOut())
        }

        /** 读一条 `]]>]]>` 收尾的报文（hello 阶段）。 */
        fun readEom(): String = String(readUntilSuffix(EomFraming.DELIMITER), StandardCharsets.UTF_8)

        /** 读一条分块报文的**原始字节**（含 framing 头尾），用于断言线上形态。 */
        fun readRawFrame(): ByteArray = readUntilSuffix(ChunkedFraming.END)

        /** 读一条分块报文并解码。 */
        fun readFramed(): String {
            val raw = readRawFrame()
            val decoded = ChunkedDecoder().feed(raw)
            assertEquals(1, decoded.size, "一帧应恰好解出一条报文，实际 ${decoded.size} 条")
            return String(decoded.single(), StandardCharsets.UTF_8)
        }

        fun sendHello(
            capabilities: List<String> =
                listOf(
                    "urn:ietf:params:netconf:base:1.0",
                    "urn:ietf:params:netconf:base:1.1",
                ),
        ) {
            val caps = capabilities.joinToString("") { "<capability>$it</capability>" }
            val hello =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                    "<hello xmlns=\"${NetconfXml.BASE_NS}\"><capabilities>$caps</capabilities></hello>"
            out.write(EomFraming.encode(hello))
            out.flush()
        }

        fun sendRpc(xml: String) {
            ChunkedFraming.write(xml.toByteArray(StandardCharsets.UTF_8), out)
        }

        fun awaitEof(): Boolean = reader.awaitEof()

        private fun readUntilSuffix(suffix: String): ByteArray {
            val tail = suffix.toByteArray(StandardCharsets.UTF_8)
            val acc = ByteArrayOutputStream()
            while (true) {
                val chunk = reader.next() ?: error("mock 设备在报文结束前关闭了通道")
                acc.write(chunk)
                val all = acc.toByteArray()
                if (all.size >= tail.size && all.copyOfRange(all.size - tail.size, all.size).contentEquals(tail)) {
                    return all
                }
                check(acc.size() < 8 * 1024 * 1024) { "读了 ${acc.size()} 字节还没读到报文结尾，疑似 framing 写坏" }
            }
        }

        override fun close() {
            runCatching { channel.close(false) }
            runCatching { session.close(false) }
            runCatching { ssh.stop() }
        }
    }

    // ------------------------------------------------------------------ 断言

    @Test
    @DisplayName("hello 交换 + 分块 get + receivedRpcs：线上字节与服务端记账都对得上")
    fun `hello exchange and framed get over real ssh`() {
        val dev = startMockDevice(MockDeviceConfig(dataXml = data))
        dev.use {
            assertTrue(dev.port > 0, "port=0 时必须拿到系统分配的实际端口，实际 ${dev.port}")
            assertEquals("127.0.0.1", dev.host)

            Client(dev).use { client ->
                // ① 服务端在 subsystem 建立时主动发 hello，且用 `]]>]]>` 收尾（RFC6242 §3.1/§4.1）。
                val hello = client.readEom()
                assertTrue(hello.trimEnd().endsWith(EomFraming.DELIMITER), "hello 必须以 ]]>]]> 收尾")
                assertTrue(hello.contains("<session-id>"), "hello 必须带 session-id：$hello")
                assertTrue(hello.contains("urn:ietf:params:netconf:base:1.0"))
                assertTrue(hello.contains("urn:ietf:params:netconf:base:1.1"))
                assertEquals(emptyList<String>(), dev.receivedHellos, "客户端还没发 hello，记录应为空")

                // ② 客户端 hello（通告 1.1）→ 之后切分块 framing。
                client.sendHello()
                val get =
                    rpc(
                        "<get><filter type=\"subtree\"><components><component><name/></component></components></filter></get>",
                    )
                client.sendRpc(get)

                // ③ 回复必须是**分块编码**的（RFC6242 §4.2：回复同样要分块）。
                val raw = client.readRawFrame()
                val asText = String(raw, StandardCharsets.UTF_8)
                assertTrue(asText.startsWith(ChunkedFraming.START), "回复必须以 `\\n#<len>\\n` 开头，实际：${asText.take(40)}")
                assertTrue(asText.endsWith(ChunkedFraming.END), "回复必须以 `\\n##\\n` 收尾，实际：${asText.takeLast(20)}")

                val reply = String(ChunkedDecoder().feed(raw).single(), StandardCharsets.UTF_8)
                assertTrue(reply.contains("message-id=\"102\""), "必须回显客户端的 message-id：$reply")
                assertTrue(reply.contains("<data>") || reply.contains("<data "), "get 应回 <data>：$reply")
                assertTrue(reply.contains("PORT-1-1-1") && reply.contains("PORT-1-1-2"), "应回出数据存储里的实例")
                assertTrue(!reply.contains("<ok/>"), "get 的成功回复不该有 <ok/>（据它判成功会永远判失败）")

                // ④ receivedRpcs 记的是【客户端发出的字节】——这是传输层断言的基础。
                val seen = dev.receivedRpcs.single()
                assertEquals(get.trim(), seen.trim(), "服务端记账必须与客户端实际发出的报文一致")
                assertTrue(dev.receivedHellos.single().contains("urn:ietf:params:netconf:base:1.1"), "设备侧应看到客户端通告的 1.1")

                dev.clearReceived()
                assertEquals(emptyList<String>(), dev.receivedRpcs, "clearReceived 之后记账应清空")
            }
        }
    }

    @Test
    @DisplayName("配置里指定的 <get> 回复：线上拿到的就是 responses 里写的那份数据")
    fun `configured get payload reaches the client`() {
        val dev =
            startMockDevice(
                MockDeviceConfig(
                    responses =
                        mapOf(
                            // 按 filter 片段命中：只有带上 <components/> 的 get 才走这份回复。
                            "filter:<components/>" to
                                "<components><component><name>ONLY-ONE</name><power>-42.0</power></component></components>",
                        ),
                ),
            )
        dev.use {
            Client(dev).use { client ->
                client.readEom()
                client.sendHello()
                client.sendRpc(rpc("<get><filter type=\"subtree\"><components/></filter></get>"))
                val reply = client.readFramed()
                assertTrue(reply.contains("<data>") || reply.contains("<data "), "data 片段应被包成 <data>：$reply")
                assertTrue(reply.contains("ONLY-ONE") && reply.contains("-42.0"), "配置指定的内容必须原样到达：$reply")
                assertTrue(reply.contains("message-id=\"102\""), "包装后的回复仍要回显 message-id：$reply")
                assertTrue(dev.receivedRpcs.single().contains("<components/>"), "记账应含 filter 原文")
            }
        }
    }

    @Test
    @DisplayName("⚠️ 端到端回归：responses 里放【带注释的完整回复】（app 样本的形态），get+filter 必须拿回真数据")
    fun `commented full reply survives the whole ssh path`() {
        // 与 app 的 DemoCommand.sampleScript 同构：key 用裸子串 "<components"，value 是样本文件原文
        // （声明 + 多行文档注释 + <rpc-reply>）。这正是集成时被打不通的那条路径。
        val commentedReply =
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!--
              demo 样本：全量 <get> 的回复（形状与 §4.1 真机样本一致，规模缩小到 3 个组件）

              ⚠️ 注释里故意出现 <?xml 与 <rpc-reply> 字样：按文本猜形态的判定会被它们带偏。
            -->
            <rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="1">
              <data>
                <components xmlns="http://openconfig.net/yang/platform">
                  <component><name>OCS-1-1</name></component>
                  <component>
                    <name>PORT-1-1-1</name>
                    <optical-port xmlns="http://openconfig.net/yang/transport-line-common">
                      <state><input-power><instant>6.0</instant><min>5.9</min></input-power></state>
                    </optical-port>
                  </component>
                  <component><name>PORT-1-1-SR1</name></component>
                </components>
              </data>
            </rpc-reply>
            """.trimIndent()

        val dev =
            startMockDevice(
                MockDeviceConfig(
                    responses = mapOf("<components" to commentedReply),
                    defaultResponse = commentedReply,
                ),
            )
        dev.use {
            Client(dev).use { client ->
                client.readEom()
                client.sendHello()
                // 与 app 的 rpc-get-components.xml 同形：get + subtree filter（openconfig 命名空间）。
                client.sendRpc(
                    rpc(
                        """<get><filter type="subtree"><components xmlns="http://openconfig.net/yang/platform"/></filter></get>""",
                    ),
                )
                val reply = client.readFramed()

                // ① 线上回复必须是合法 XML，且 data 里有 components（不是空 <data/>）。
                val doc = NetconfXml.parse(reply)
                val data = NetconfXml.firstChild(doc.documentElement, "data")!!
                val components = NetconfXml.firstChild(data, "components")
                assertNotNull(
                    components,
                    "data 下必须有 <components>；若为空说明完整回复被当成了 data 片段再包一层，" +
                        "filter 就匹配不到任何东西。实际：${reply.take(400)}",
                )
                assertEquals(
                    listOf("OCS-1-1", "PORT-1-1-1", "PORT-1-1-SR1"),
                    NetconfXml.childrenNamed(components!!, "component").map {
                        NetconfXml.firstChild(it, "name")!!.textContent
                    },
                    "三个组件必须都在（数据没被 filter 滤空）",
                )
                // ② 不得出现"回复里再嵌一个 rpc-reply"的形态。
                assertEquals(null, NetconfXml.firstChild(data, "rpc-reply"), "不得把完整回复再包一层 data")
                // ③ 完整回复路径的 message-id 回显（此前这条路径从未在带注释输入上跑过）。
                assertEquals("102", doc.documentElement.getAttribute("message-id"), "实际：${reply.take(200)}")
                // ④ 设备侧记账：客户端发的确实是带 filter 的那条 RPC。
                assertTrue(dev.receivedRpcs.single().contains("openconfig.net/yang/platform"))
            }
        }
    }

    @Test
    @DisplayName("§4.6 复现：<confirmed>true</confirmed> 在【线上】必须被拒，空 <confirmed/> 必须被接受")
    fun `confirmed must be an empty element on the wire`() {
        val dev = startMockDevice(MockDeviceConfig(dataXml = data))
        dev.use {
            Client(dev).use { client ->
                client.readEom()
                client.sendHello()

                client.sendRpc(
                    rpc(
                        """<edit-config><target><candidate/></target><config>""" +
                            """<components><component><name>PORT-1-1-1</name>""" +
                            """<power>-63.0</power></component></components>""" +
                            """</config></edit-config>""",
                    ),
                )
                assertTrue(client.readFramed().contains("<ok/>"), "candidate 编辑应成功")

                // ⚠️ 1.1 风格的写法：真机报 `Invalid empty value length 4`，mock 必须同样拒。
                client.sendRpc(rpc("<commit><confirmed>true</confirmed></commit>"))
                val rejected = client.readFramed()
                assertTrue(rejected.contains("rpc-error"), "有值的 <confirmed> 必须被拒：$rejected")
                assertTrue(
                    rejected.contains("Invalid empty value length 4"),
                    "错误信息必须是真机原话（长度 = 值的字符数）：$rejected",
                )

                // 空元素写法必须通过。
                client.sendRpc(rpc("<commit><confirmed/><confirm-timeout>120</confirm-timeout></commit>"))
                assertTrue(client.readFramed().contains("<ok/>"), "空 <confirmed/> 必须被接受")

                // ⑤ 关键证据：设备侧记到的原文证明客户端**确实**发的是这串字节。
                val seen = dev.receivedRpcs
                assertEquals(3, seen.size)
                assertTrue(seen[1].contains("<confirmed>true</confirmed>"), "第 2 条 RPC 原文：${seen[1]}")
                assertTrue(seen[2].contains("<confirmed/>"), "第 3 条 RPC 原文：${seen[2]}")
            }
        }
    }

    @Test
    @DisplayName("可脚本化错误分支：配置一条按 RPC 内容命中的 rpc-error，客户端线上就能收到")
    fun `scripted rpc error reaches the client`() {
        val dev =
            startMockDevice(
                MockDeviceConfig(
                    dataXml = data,
                    responses = mapOf("tag:get" to rpcErrorReply),
                ),
            )
        dev.use {
            Client(dev).use { client ->
                client.readEom()
                client.sendHello()
                client.sendRpc(rpc("<get/>"))
                val reply = client.readFramed()
                assertTrue(reply.contains("rpc-error"), "脚本化错误分支没生效：$reply")
                assertTrue(reply.contains("<error-tag>invalid-value</error-tag>"), "实际：$reply")
                assertTrue(dev.receivedRpcs.single().contains("<get/>"))
            }
        }
    }

    @Test
    @DisplayName("不通告 base:1.1 的客户端必须继续用 ]]>]]>（否则客户端解不出分块，连接看起来'卡住'）")
    fun `client without 1_1 stays on eom framing`() {
        val dev = startMockDevice(MockDeviceConfig(dataXml = data))
        dev.use {
            Client(dev).use { client ->
                client.readEom()
                client.sendHello(capabilities = listOf("urn:ietf:params:netconf:base:1.0"))
                // 用 EOM 发一条 get，服务端也应当用 EOM 回。
                client.out.write(EomFraming.encode(rpc("<get/>")))
                client.out.flush()
                val reply = client.readEom()
                assertTrue(reply.contains("<data>"), "EOM 模式下的回复应是完整 XML：$reply")
                assertTrue(reply.contains("PORT-1-1-1"))
            }
        }
    }

    @Test
    @DisplayName("port=0：两个并发设备拿到不同端口，且都能连上（避免测试间端口冲突）")
    fun `port zero yields distinct usable ports`() {
        startMockDevice(MockDeviceConfig(dataXml = data)).use { a ->
            startMockDevice(MockDeviceConfig(dataXml = data)).use { b ->
                assertTrue(a.port > 0 && b.port > 0)
                assertTrue(a.port != b.port, "两个 mock 设备不得共用端口：${a.port} / ${b.port}")
                // 端口真的可用：各自能完成 SSH 协商并收到 hello。
                Client(a).use { assertTrue(it.readEom().contains("<session-id>")) }
                Client(b).use { assertTrue(it.readEom().contains("<session-id>")) }
            }
        }
    }

    @Test
    @DisplayName("认证：口令错误必须连不上（mock 不是'谁都能进'的空壳）")
    fun `wrong password is rejected`() {
        val dev = startMockDevice(MockDeviceConfig(dataXml = data, username = "u", password = "right"))
        dev.use {
            val ssh = SshClient.setUpDefaultClient()
            ssh.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
            ssh.start()
            try {
                val session = ssh.connect("u", dev.host, dev.port).verify(10, TimeUnit.SECONDS).session
                session.addPasswordIdentity("wrong")
                assertThrows(Exception::class.java) { session.auth().verify(10, TimeUnit.SECONDS) }
            } finally {
                runCatching { ssh.stop() }
            }
        }
    }

    @Test
    @DisplayName("close-session：回了 <ok/> 之后服务端要关通道（否则客户端只能靠超时收场）")
    fun `close session closes the channel`() {
        val dev = startMockDevice(MockDeviceConfig(dataXml = data))
        dev.use {
            Client(dev).use { client ->
                client.readEom()
                client.sendHello()
                client.sendRpc(rpc("<close-session/>"))
                val reply = client.readFramed()
                assertTrue(reply.contains("<ok/>"), "close-session 应先回 <ok/>：$reply")
                assertTrue(client.awaitEof(), "回完 <ok/> 之后服务端应关闭通道")
            }
        }
    }

    @Test
    @DisplayName("message-id 回显：客户端指定什么，线上就必须回什么（审计要素之一）")
    fun `server echoes the client message id`() {
        val dev = startMockDevice(MockDeviceConfig(dataXml = data))
        dev.use {
            Client(dev).use { client ->
                client.readEom()
                client.sendHello()
                client.sendRpc(rpc("<get/>", id = "31337"))
                val reply = client.readFramed()
                assertTrue(reply.contains("message-id=\"31337\""), "实际：$reply")
                assertNotNull(NetconfXml.parse(reply).documentElement)
            }
        }
    }
}
