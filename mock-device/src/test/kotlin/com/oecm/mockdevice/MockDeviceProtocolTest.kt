package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.w3c.dom.Element

/**
 * mock 设备**协议侧**行为的断言（不起 SSH，直接喂 RPC 原文）。
 *
 * ⚠️ 为什么把协议层与 SSH 层拆开测：
 *    端到端测试一旦红了，你无法立刻知道是 framing 错了、还是协议错了。
 *    这组用纯函数入口把"设备怎么答"钉死（快、稳），端到端那组只负责证明
 *    "这些行为确实发生在真实 SSH 字节流上"。
 *
 * ⚠️ 本组刻意把 goal-V2.2 §4.6 的三条**实测约束**写死成断言（含错误信息原文），
 *    因为它们正是"客户端写错了也测不出来"的地方。
 */
@DisplayName("mock 设备协议侧：hello / get / edit-config / confirmed-commit")
class MockDeviceProtocolTest {
    /** 可手动触发的回滚调度器：把"10 分钟后回滚"变成"我说了算"。 */
    private class FakeScheduler : RollbackScheduler {
        var scheduledAction: (() -> Unit)? = null
        var scheduledTimeout: Long? = null
        var cancelled = false

        override fun schedule(
            timeoutSeconds: Long,
            action: () -> Unit,
        ): () -> Unit {
            scheduledTimeout = timeoutSeconds
            scheduledAction = action
            return { cancelled = true }
        }

        fun fire() {
            scheduledAction?.invoke()
        }
    }

    private val data =
        """
        <components xmlns="http://example.com/oecm">
          <component><name>PORT-1-1-1</name><power>-60.0</power></component>
          <component><name>PORT-1-1-2</name><power>-61.0</power></component>
        </components>
        """.trimIndent()

    private fun protocol(
        responses: Map<String, String> = emptyMap(),
        dataXml: String? = data,
        scheduler: FakeScheduler = FakeScheduler(),
    ) = MockDeviceProtocol(MockDeviceConfig(responses = responses, dataXml = dataXml), 7, scheduler)

    private fun rpc(
        body: String,
        id: String = "102",
    ): String =
        """<?xml version="1.0" encoding="UTF-8"?>
           |<rpc xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="$id">$body</rpc>
        """.trimMargin()

    private fun replyRoot(reply: String): Element = NetconfXml.parse(reply).documentElement

    private fun dataOf(reply: String): Element {
        val root = replyRoot(reply)
        assertEquals("rpc-reply", NetconfXml.name(root))
        return NetconfXml.firstChild(root, "data")
            ?: error("回复里没有 <data>：$reply")
    }

    private fun errorTagOf(reply: String): String =
        NetconfXml.firstChild(NetconfXml.firstChild(replyRoot(reply), "rpc-error"), "error-tag")!!.textContent

    private fun errorMessageOf(reply: String): String =
        NetconfXml.firstChild(NetconfXml.firstChild(replyRoot(reply), "rpc-error"), "error-message")!!.textContent

    private fun namesUnder(
        parent: Element?,
        container: String,
    ): List<String> {
        val box = NetconfXml.firstChild(parent, container) ?: return emptyList()
        return NetconfXml.childrenNamed(box, "component").map {
            NetconfXml.firstChild(it, "name")?.textContent.orEmpty()
        }
    }

    // ========================================================================
    @Nested
    @DisplayName("hello：session-id + 能力 + framing 协商")
    inner class Hello {
        @Test
        @DisplayName("设备 hello 必须含 session-id、base:1.0 与 base:1.1")
        fun `hello carries session id and base capabilities`() {
            val hello = protocol().hello()
            assertTrue(hello.contains("<session-id>7</session-id>"), "hello 必须带本次会话的 session-id：$hello")
            assertTrue(hello.contains("urn:ietf:params:netconf:base:1.0"))
            assertTrue(hello.contains("urn:ietf:params:netconf:base:1.1"))
        }

        @Test
        @DisplayName("双方都通告 base:1.1 才切分块 framing；只通告 1.0 时必须留在 EOM")
        fun `framing negotiation follows base 1_1`() {
            val p = protocol()
            val with11 =
                p.onClientHello(
                    "<hello xmlns=\"${NetconfXml.BASE_NS}\"><capabilities>" +
                        "<capability>urn:ietf:params:netconf:base:1.0</capability>" +
                        "<capability>urn:ietf:params:netconf:base:1.1</capability>" +
                        "</capabilities></hello>",
                )
            assertTrue(with11.chunkedFraming, "双方都通告 1.1 时应切分块")
            assertEquals(2, with11.clientCapabilities.size)

            val only10 =
                p.onClientHello(
                    "<hello xmlns=\"${NetconfXml.BASE_NS}\"><capabilities>" +
                        "<capability>urn:ietf:params:netconf:base:1.0</capability></capabilities></hello>",
                )
            assertFalse(only10.chunkedFraming, "客户端只通告 1.0 时不得使用分块 framing（对端解不出来）")
        }

        @Test
        @DisplayName("首条报文不是 hello 时必须终止：抛异常（hello 不是 RPC，不能回 rpc-error）")
        fun `non hello first message is rejected`() {
            val e =
                org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
                    protocol().onClientHello("<rpc message-id=\"1\"/>")
                }
            assertTrue(e.message!!.contains("hello"), "实际：${e.message}")
        }
    }

    // ========================================================================
    @Nested
    @DisplayName("get：子树过滤与真实设备一致（不支持 XPath / 不支持叶子值过滤）")
    inner class Get {
        @Test
        @DisplayName("成功 get 的回复有 <data>、【没有】<ok/>（把 <ok/> 当成功标志会永远判失败）")
        fun `get reply has no ok`() {
            val reply = protocol().handleRpc(rpc("<get/>")).reply
            assertNotNull(NetconfXml.firstChild(replyRoot(reply), "data"), "应有 <data>：$reply")
            assertEquals(null, NetconfXml.firstChild(replyRoot(reply), "ok"), "get 的回复不得含 <ok/>：$reply")
        }

        @Test
        @DisplayName("无 filter 时返回整棵树")
        fun `no filter returns everything`() {
            val reply = protocol().handleRpc(rpc("<get/>")).reply
            assertEquals(listOf("PORT-1-1-1", "PORT-1-1-2"), namesUnder(dataOf(reply), "components"))
        }

        @Test
        @DisplayName("按容器名过滤：只回选中的子树，且子节点按 filter 裁剪")
        fun `subtree filter selects by container`() {
            val reply =
                protocol()
                    .handleRpc(
                        rpc(
                            "<get><filter type=\"subtree\"><components><component><power/></component></components></filter></get>",
                        ),
                    ).reply
            val components = NetconfXml.firstChild(dataOf(reply), "components")!!
            // 两个实例都匹配 `component`（filter 只按名字选），但每个实例只回 filter 点名的叶子。
            val instances = NetconfXml.childrenNamed(components, "component")
            assertEquals(2, instances.size, "filter 未点名 name，故只有 power 被选；实例数不变")
            instances.forEach { c ->
                assertNotNull(NetconfXml.firstChild(c, "power"), "filter 只要 power，就必须带上")
                assertEquals(null, NetconfXml.firstChild(c, "name"), "filter 没要 name，就不得带回")
            }
        }

        @Test
        @DisplayName("叶子【值】不参与匹配：filter 写 <name>PORT-1-1-1</name> 也会回全部同名实例")
        fun `leaf value is ignored`() {
            val reply =
                protocol()
                    .handleRpc(
                        rpc(
                            """<get><filter type="subtree"><components><component><name>PORT-1-1-1</name></component></components></filter></get>""",
                        ),
                    ).reply
            // ⚠️ 这正是"不支持叶子值过滤"的可断言形态：真机与 mock 都回 2 个 component。
            //    若哪天有人"顺手支持"了值过滤，这条会红——而那会掩盖真机上会踩的坑。
            assertEquals(
                listOf("PORT-1-1-1", "PORT-1-1-2"),
                namesUnder(dataOf(reply), "components"),
                "值过滤不该生效：设备不认识『值等于 X』这种条件",
            )
        }

        @Test
        @DisplayName("XPath filter 必须被拒（真机只支持 subtree）")
        fun `xpath filter is rejected`() {
            val reply =
                protocol()
                    .handleRpc(
                        rpc("""<get><filter type="xpath" select="/components/component"/></get>"""),
                    ).reply
            assertEquals("operation-not-supported", errorTagOf(reply))
        }

        @Test
        @DisplayName("nc:select 也必须被拒（不是 subtree 语义）")
        fun `select attribute is rejected`() {
            val reply =
                protocol()
                    .handleRpc(
                        rpc(
                            """<get><filter type="subtree"><components xmlns:nc="urn:ietf:params:xml:ns:netconf:base:1.0" nc:select="x"/></filter></get>""",
                        ),
                    ).reply
            assertEquals("operation-not-supported", errorTagOf(reply))
        }

        @Test
        @DisplayName("get-config 可以读 candidate（未 commit 的改动要看得见）")
        fun `get config can read candidate`() {
            val p = protocol()
            p.handleRpc(
                rpc(
                    """<edit-config><target><candidate/></target><config>""" +
                        """<components><component><name>PORT-1-1-1</name>""" +
                        """<power>-63.0</power></component></components>""" +
                        """</config></edit-config>""",
                ),
            )
            val running = p.handleRpc(rpc("<get-config><source><running/></source></get-config>")).reply
            val candidate = p.handleRpc(rpc("<get-config><source><candidate/></source></get-config>")).reply
            assertTrue(running.contains("-60.0"), "running 不该被 candidate 的编辑改到：$running")
            assertTrue(candidate.contains("-63.0"), "candidate 应看到未提交的编辑：$candidate")
        }
    }

    // ========================================================================
    @Nested
    @DisplayName("edit-config / commit：candidate + confirmed-commit")
    inner class WritePath {
        private fun editPower(
            value: String,
            target: String = "candidate",
        ): String =
            rpc(
                """<edit-config><target><$target/></target><config>""" +
                    """<components><component><name>PORT-1-1-1</name><power>$value</power></component></components>""" +
                    """</config></edit-config>""",
            )

        @Test
        @DisplayName("candidate 编辑不该动 running；commit 之后才生效")
        fun `candidate then commit`() {
            val p = protocol()
            val editReply = p.handleRpc(editPower("-63.0")).reply
            assertNotNull(NetconfXml.firstChild(replyRoot(editReply), "ok"), "edit-config 成功应回 <ok/>：$editReply")
            assertTrue(p.runningXml().contains("-60.0"), "commit 之前 running 不变")

            val commitReply = p.handleRpc(rpc("<commit/>")).reply
            assertNotNull(NetconfXml.firstChild(replyRoot(commitReply), "ok"))
            assertTrue(p.runningXml().contains("-63.0"), "commit 之后 running 必须变（否则写路径验证不了任何东西）")
        }

        @Test
        @DisplayName("§4.6 ⚠️ <confirmed/> 必须是空元素：写 <confirmed>true</confirmed> 必须被拒并带真机原话")
        fun `non empty confirmed is rejected with the device message`() {
            val p = protocol()
            p.handleRpc(editPower("-63.0"))
            val reply = p.handleRpc(rpc("<commit><confirmed>true</confirmed></commit>")).reply
            assertEquals("invalid-value", errorTagOf(reply))
            // 真机原话就是这句（长度 = 值的字符数）。客户端要靠它判断"我把 1.1 风格写进了 1.0 报文"。
            assertEquals("Invalid empty value length 4", errorMessageOf(reply))
            assertEquals(
                "confirmed",
                NetconfXml
                    .firstChild(
                        NetconfXml.firstChild(replyRoot(reply), "rpc-error"),
                        "error-info",
                    )?.let { NetconfXml.firstChild(it, "bad-element")?.textContent },
            )
        }

        @Test
        @DisplayName("空 <confirmed/> 必须被接受，并在超时后自动回滚到提交前（§4.6 的兜底安全网）")
        fun `empty confirmed commits and rolls back on timeout`() {
            val scheduler = FakeScheduler()
            val p = protocol(scheduler = scheduler)
            p.handleRpc(editPower("-63.0"))
            val reply = p.handleRpc(rpc("<commit><confirmed/><confirm-timeout>120</confirm-timeout></commit>")).reply
            assertNotNull(NetconfXml.firstChild(replyRoot(reply), "ok"), "空 <confirmed/> 必须被接受：$reply")
            assertEquals(120L, scheduler.scheduledTimeout, "confirm-timeout 必须被采纳")
            assertTrue(p.isPendingConfirmed())
            assertTrue(p.runningXml().contains("-63.0"), "confirmed commit 先落地，再等确认")

            scheduler.fire()
            assertFalse(p.isPendingConfirmed(), "超时后不再处于 pending")
            assertTrue(p.runningXml().contains("-60.0"), "超时未确认必须回滚到提交前（实测兜底行为）")
        }

        @Test
        @DisplayName("pending confirmed 期间 delete 必须被拒（§4.6：requires a resource that already is in use）")
        fun `delete during pending confirmed is rejected`() {
            val p = protocol()
            p.handleRpc(editPower("-63.0"))
            p.handleRpc(rpc("<commit><confirmed/></commit>"))
            val reply =
                p
                    .handleRpc(
                        rpc(
                            """<edit-config><target><candidate/></target><config>""" +
                                """<components><component nc:operation="delete" """ +
                                """xmlns:nc="urn:ietf:params:xml:ns:netconf:base:1.0">""" +
                                """<name>PORT-1-1-1</name></component></components></config></edit-config>""",
                        ),
                    ).reply
            assertEquals("in-use", errorTagOf(reply))
            assertTrue(errorMessageOf(reply).contains("already is in use"), "实际：${errorMessageOf(reply)}")
        }

        @Test
        @DisplayName("再次 commit 确认掉 pending：之后超时也不得回滚")
        fun `second commit confirms pending`() {
            val scheduler = FakeScheduler()
            val p = protocol(scheduler = scheduler)
            p.handleRpc(editPower("-63.0"))
            p.handleRpc(rpc("<commit><confirmed/></commit>"))
            p.handleRpc(rpc("<commit/>"))
            assertFalse(p.isPendingConfirmed(), "普通 commit 应确认掉 pending")
            assertTrue(scheduler.cancelled, "确认后必须取消失效的回滚定时器")
            scheduler.fire() // 即便定时器真的响了（已被取消却仍被触发），也不得改变已确认的结果
            assertTrue(p.runningXml().contains("-63.0"), "已确认的提交不得被回滚")
        }

        @Test
        @DisplayName("会话关闭时 pending 立即回滚（mock 用通道关闭代替真机的超时）")
        fun `channel close rolls back pending`() {
            val p = protocol()
            p.handleRpc(editPower("-63.0"))
            p.handleRpc(rpc("<commit><confirmed/></commit>"))
            p.onChannelClosed()
            assertTrue(p.runningXml().contains("-60.0"), "会话中断后必须无残留（否则会把半提交状态留在设备上）")
        }

        @Test
        @DisplayName("§4.6 ④ discard-changes 未被通告：必须拒，不能\"顺手支持\"")
        fun `discard changes is rejected`() {
            val reply = protocol().handleRpc(rpc("<discard-changes/>")).reply
            assertEquals("operation-not-supported", errorTagOf(reply))
        }

        @Test
        @DisplayName("delete 打在不存在的节点上要报 data-missing（否则客户端无法发现自己的路径错了）")
        fun `delete of a missing node fails`() {
            val reply =
                protocol()
                    .handleRpc(
                        rpc(
                            """<edit-config><target><candidate/></target><config>""" +
                                """<components><component nc:operation="delete" """ +
                                """xmlns:nc="urn:ietf:params:xml:ns:netconf:base:1.0">""" +
                                """<name>PORT-9-9-9</name></component></components></config></edit-config>""",
                        ),
                    ).reply
            assertEquals("data-missing", errorTagOf(reply))
        }
    }

    // ========================================================================
    @Nested
    @DisplayName("杂项：message-id 回显、脚本化回复、非法报文、close-session")
    inner class Misc {
        @Test
        @DisplayName("⚠️ 回归：带注释的完整回复不得被当成 data 片段（否则 filter 一上数据全空）")
        fun `commented full reply is not re-wrapped`() {
            val commented =
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!--
                  demo 样本：全量 <get> 的回复（就是 app 用的那种形态）

                  这里故意再写一句 <?xml 与 <rpc-reply>，让"按文本猜形态"的实现现形。
                -->
                <rpc-reply xmlns="${NetconfXml.BASE_NS}" message-id="1">
                  <data>
                    <components xmlns="http://openconfig.net/yang/platform">
                      <component><name>PORT-1-1-1</name><power>-60.0</power></component>
                      <component><name>PORT-1-1-2</name><power>-61.0</power></component>
                    </components>
                  </data>
                </rpc-reply>
                """.trimIndent()
            val p = protocol(responses = mapOf("<components" to commented), dataXml = null)

            val reply =
                p
                    .handleRpc(
                        rpc(
                            """<get><filter type="subtree"><components xmlns="http://openconfig.net/yang/platform"/></filter></get>""",
                        ),
                    ).reply

            val data = dataOf(reply)
            // ① 不得再套一层 <data><rpc-reply><data>…：data 的直接子元素就该是 components。
            assertEquals(
                listOf("components"),
                NetconfXml.childElements(data).map { NetconfXml.name(it) },
                "完整回复被误判成片段时会多包一层 <rpc-reply>，实际：$reply",
            )
            // ② 数据必须真的在（不是空 <data/>）。
            val components = NetconfXml.firstChild(data, "components")!!
            assertEquals(
                listOf("PORT-1-1-1", "PORT-1-1-2"),
                NetconfXml.childrenNamed(components, "component").map {
                    NetconfXml.firstChild(it, "name")!!.textContent
                },
                "带注释的完整回复经 filter 之后数据不能为空：$reply",
            )
            // ③ 完整回复路径的 message-id 回显（这条路径此前从未在带注释的输入上跑过）。
            assertEquals("102", replyRoot(reply).getAttribute("message-id"), "实际：${reply.take(200)}")
            // ④ 声明 + 注释 + rpc-reply 的输入仍要是合法 XML（注释不能被吞掉导致文档损坏）。
            assertNotNull(NetconfXml.parse(reply).documentElement)
        }

        @Test
        @DisplayName("配错的响应脚本（非法 XML）回 rpc-error 并点名规则 key，而不是把会话线程抛崩")
        fun `invalid xml fixture is reported instead of killing the session`() {
            val p = protocol(responses = mapOf("tag:get" to "<components><unclosed></components>"))
            val reply = p.handleRpc(rpc("<get/>")).reply
            assertEquals("operation-failed", errorTagOf(reply))
            assertTrue(errorMessageOf(reply).contains("tag:get"), "错误信息要点名是哪条规则配错了：$reply")
        }

        @Test
        @DisplayName("message-id 必须回显客户端的那个（不回显就测不出客户端是否在校验）")
        fun `message id is echoed`() {
            val reply = protocol().handleRpc(rpc("<get/>", id = "987654")).reply
            assertEquals("987654", replyRoot(reply).getAttribute("message-id"))
        }

        @Test
        @DisplayName("脚本化规则：data 片段会被包成 rpc-reply/data，且 filter 真实生效")
        fun `scripted fragment is wrapped and filtered`() {
            val p =
                protocol(
                    responses =
                        mapOf(
                            "tag:get" to "<components><component><name>ONLY</name></component></components>",
                        ),
                )
            val reply =
                p
                    .handleRpc(
                        rpc(
                            "<get><filter type=\"subtree\"><components><component><name/></component></components></filter></get>",
                        ),
                    ).reply
            assertTrue(reply.contains("<rpc-reply"), "片段必须被包成完整回复：$reply")
            assertEquals(listOf("ONLY"), namesUnder(dataOf(reply), "components"))
        }

        @Test
        @DisplayName("filter: 规则按 filter 片段命中，且不受序列化出来的 xmlns 声明干扰")
        fun `filter rule matches the filter fragment`() {
            val p =
                protocol(
                    responses =
                        mapOf(
                            "filter:<components/>" to
                                "<components><component><name>FROM-FILTER-RULE</name></component></components>",
                        ),
                    dataXml = null, // 存储为空：能拿到内容就说明命中的是脚本规则，而不是数据存储
                )
            val matched =
                p
                    .handleRpc(
                        rpc("<get><filter type=\"subtree\"><components/></filter></get>"),
                    ).reply
            assertTrue(matched.contains("FROM-FILTER-RULE"), "filter 片段命中失败（xmlns 声明不应干扰匹配）：$matched")

            // 不带该 filter 的 get（存储为空）命中不了这条规则，回空 data。
            val notMatched = p.handleRpc(rpc("<get/>")).reply
            assertTrue(!notMatched.contains("FROM-FILTER-RULE"), "无 filter 时不该命中：$notMatched")
        }

        @Test
        @DisplayName("脚本化的完整回复也要回显 message-id（否则客户端的校验分支永远测不到）")
        fun `scripted full reply echoes the message id`() {
            val p =
                protocol(
                    responses =
                        mapOf(
                            "tag:get" to
                                """<rpc-reply xmlns="${NetconfXml.BASE_NS}" message-id="1">""" +
                                """<ok/></rpc-reply>""",
                        ),
                )
            val reply = p.handleRpc(rpc("<get/>", id = "987")).reply
            // 设备侧看到的 id 是 987；无论脚本里写的是几，回复都必须是 987。
            assertEquals("987", replyRoot(reply).getAttribute("message-id"), "实际：$reply")
        }

        @Test
        @DisplayName("raw: 规则原样发出（制造 message-id 不匹配，供客户端测校验分支）")
        fun `raw rule keeps the message id as written`() {
            val p =
                protocol(
                    responses =
                        mapOf(
                            "raw:<rpc" to
                                """<rpc-reply xmlns="${NetconfXml.BASE_NS}" message-id="WRONG"><ok/></rpc-reply>""",
                        ),
                )
            val reply = p.handleRpc(rpc("<get/>", id = "5")).reply
            assertTrue(reply.contains("message-id=\"WRONG\""), "raw 规则不得改 message-id：$reply")
        }

        @Test
        @DisplayName("未实现的操作走 defaultResponse（冻结配置里承诺的\"无匹配默认回复\"）")
        fun `unknown operation uses default response`() {
            val p = protocol(responses = emptyMap())
            val reply = p.handleRpc(rpc("<get-schema/>")).reply
            assertNotNull(NetconfXml.firstChild(replyRoot(reply), "ok"), "应使用 DEFAULT_OK：$reply")
        }

        @Test
        @DisplayName("非法 XML 必须回 malformed-message，并且 message-id 可提取时仍要回显")
        fun `malformed xml is reported`() {
            val reply = protocol().handleRpc("""<rpc message-id="42"><get>""").reply
            assertEquals("malformed-message", errorTagOf(reply))
            assertEquals("42", replyRoot(reply).getAttribute("message-id"))
        }

        @Test
        @DisplayName("close-session 回 <ok/> 并要求关闭通道（RFC 6242 §5）")
        fun `close session replies ok and asks to close`() {
            val outcome = protocol().handleRpc(rpc("<close-session/>"))
            assertTrue(outcome.closeChannel, "close-session 之后服务端应关通道")
            assertNotNull(NetconfXml.firstChild(replyRoot(outcome.reply), "ok"))
        }

        @Test
        @DisplayName("validate 回 <ok/>（写路径会先 validate）")
        fun `validate replies ok`() {
            val reply =
                protocol()
                    .handleRpc(
                        rpc("""<validate><source><candidate/></source></validate>"""),
                    ).reply
            assertNotNull(NetconfXml.firstChild(replyRoot(reply), "ok"))
        }
    }
}
