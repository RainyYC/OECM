/*
 * OECM — session
 * NETCONF 写报文生成与分类（§4.6 实测形态）
 *
 * ============================================================================
 * 为什么把报文形态【用代码生成】而不是让调用方拼字符串
 * ============================================================================
 * §4.6-3 的实测事实是：
 *   - 必须空 `<confirmed/>`
 *   - 写 `<confirmed>true</confirmed>` → 设备报 `Invalid empty value length 4`
 *
 * 注意这个错误的特征：**它不是"少写了什么"，而是"多写了什么"**。
 * 任何按直觉补 `<confirmed>true</confirmed>`（1.1 风格）的实现都会踩中它，
 * 而"直觉"在这里是绝大多数人的默认想法。所以正确形态必须被固化在
 * 一个地方（本文件），且被测试钉死——否则它会在某次"顺手重构"里被改回去。
 *
 * 本文件的 [confirmedCommit] 与 [PROHIBITED_CONFIRMED_TRUE] 就是这道钉子：
 * 前者生成正确形态，后者供测试断言"我们生成的报文里不含这个子串"。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.Rpc
import java.time.Duration

/** NETCONF 报文的生成与判别。全部为纯函数，便于单测断言报文形态。 */
object NetconfXml {
    const val BASE_NS = "urn:ietf:params:xml:ns:netconf:base:1.0"

    /**
     * §4.6-3 实测的错误形态：写 `<confirmed>true</confirmed>` 会被设备拒绝，
     * 报 `Invalid empty value length 4`。
     *
     * ⚠️ 这个常量存在的唯一目的是让测试能断言"我们生成的报文不含它"。
     *    "不生成错误的东西"如果没有断言，就等于没有保证。
     */
    const val PROHIBITED_CONFIRMED_TRUE = "<confirmed>true</confirmed>"

    /** 正确的 confirmed 形态：空元素，无文本内容，无属性。 */
    const val CONFIRMED_EMPTY = "<confirmed/>"

    /**
     * message-id 占位符。
     *
     * ⚠️ 生成的报文先带占位符，由 [SessionArbiter] 在**下发前**用真实分配到的
     *    message-id 替换（[withMessageId]）。为什么不在生成时写死：
     *    message-id 必须与实际下发顺序一致（§9.1 的 who 要能在设备日志里对账），
     *    而生成报文时还不知道它是第几条。
     */
    const val MESSAGE_ID_PLACEHOLDER = "__MID__"

    /**
     * 把 [SessionArbiter] 分配到的 message-id 写进报文。
     *
     * ⚠️ 这一步不是装饰：只分配不落报文时，审计里的 message-id 是一个**本地序号**，
     *    与设备日志里的 message-id 毫无关系 —— "去设备日志里找那条 RPC"这一步就断了，
     *    而这一步正是 §9.1 要求记 message-id 的全部理由。
     *
     * 两条路径都必须覆盖，缺一条就会留下"审计对不上设备日志"的窗口：
     *  1. 本模块生成的报文带 [MESSAGE_ID_PLACEHOLDER] → 替换占位符；
     *  2. **插件自带的报文没有占位符**（例如 `ManagedSession.rpc` 转发的读请求）
     *     → 给根元素 `<rpc>` 补上 `message-id="N"`。
     *     这不是可选的：RFC 6241 要求 `<rpc>` 必须带 message-id，
     *     且插件路径正是 §9.1 who 最需要的一路（"哪个插件、哪条消息"）。
     *
     * ⚠️ message-id 属于**会话层**的关联标识（由客户端栈生成、逐条递增），
     *    不属于调用方的业务报文。故调用方若自带了一个 message-id，
     *    这里会以仲裁器分配的为准**覆盖**它 —— 否则审计里的 id 与设备日志里的
     *    id 是两个不同的数，who 就无法对账，而这恰恰是本方法存在的唯一理由。
     *
     * ⚠️ 不是 `<rpc>` 形态的报文（裸 XML 片段）原样返回：本模块不为非 NETCONF
     *    报文凭空造一个根元素。
     */
    fun withMessageId(
        rpc: Rpc,
        messageId: Long,
    ): Rpc {
        val replaced = rpc.xml.replace(MESSAGE_ID_PLACEHOLDER, messageId.toString())
        val normalized = withRootMessageId(replaced, messageId)
        return if (normalized == rpc.xml) rpc else rpc.copy(xml = normalized)
    }

    /** 给根元素 `<rpc>` 挂上/覆盖 `message-id`；非 `<rpc>` 报文原样返回。 */
    private fun withRootMessageId(
        xml: String,
        messageId: Long,
    ): String {
        val rootStart = xml.indexOf("<rpc")
        if (rootStart < 0) return xml
        // ⚠️ 只在**根元素**的起始标签内改：报文体里若出现字符串 "message-id"
        //    （例如被配置的节点名），改它就越权改了业务报文。
        val rootEnd = xml.indexOf('>', rootStart)
        if (rootEnd < 0) return xml
        val head = xml.substring(0, rootEnd)
        val tail = xml.substring(rootEnd)
        val attr = Regex("""\s+message-id\s*=\s*"[^"]*"""")
        val newHead =
            if (attr.containsMatchIn(head)) {
                attr.replaceFirst(head, " message-id=\"$messageId\"")
            } else {
                "$head message-id=\"$messageId\""
            }
        return newHead + tail
    }

    /** 读配置（备份用）。datastore = running（读侧写 running 是正常的）。 */
    fun getConfig(paths: List<String>): Rpc {
        require(paths.isNotEmpty()) { "备份路径不得为空" }
        val filter = paths.joinToString("") { "<$it/>" }
        return Rpc(
            xml =
                """<rpc message-id="__MID__" xmlns="$BASE_NS">""" +
                    """<get-config><source><running/></source>""" +
                    """<filter type="subtree">$filter</filter>""" +
                    """</get-config></rpc>""",
            label = "get-config-backup",
        )
    }

    /**
     * 读运行态（`<get>` + subtree filter）。
     *
     * ⚠️ 与 [getConfig] 的区别：这个发的是 `<get>`（读**设备当前数据**，含 config 子树），
     *    用于"下发之后立刻回读同一条数据"的路径（例如哨兵触发后轮询 `sentry-state`）。
     *    [getConfig] 是 `<get-config>`（只读配置库），用于写前备份。
     *
     * @param filterXml 子树过滤器**内容**（不含 `<filter>` 包裹）：
     *   形如 `<components xmlns="…"><component><name>PORT-1-1-2</name></component></components>`。
     *   ⚠️ 只带 list key 时，按 RFC 6241 是"选中该 list 条目"；实现侧必须容忍设备
     *   **忽略过滤、返回整棵子树**（真机对叶子值过滤的支持未确认，§1.4-2）——
     *   故调用方要按名字从回复里**取自己关心的那几条**，不得假设回复只含过滤项。
     */
    fun getSubtree(filterXml: String): Rpc {
        require(filterXml.isNotBlank()) { "subtree 过滤器不得为空：空过滤器会拉回整棵 running" }
        return Rpc(
            xml =
                """<rpc message-id="__MID__" xmlns="$BASE_NS">""" +
                    """<get><filter type="subtree">$filterXml</filter></get></rpc>""",
            label = "get-subtree",
        )
    }

    /**
     * edit-config → candidate（merge 语义）。
     *
     * ⚠️ target **恒为 candidate**（§9.5：禁止直接写 running）。
     *    本函数不提供 target 参数，正是为了让"写 running"在类型上不可能
     *    ——而不是靠调用方记得别写 running。
     */
    fun editConfigCandidate(payload: String): Rpc =
        Rpc(
            xml =
                """<rpc message-id="__MID__" xmlns="$BASE_NS">""" +
                    """<edit-config><target><candidate/></target>""" +
                    """<config>$payload</config>""" +
                    """</edit-config></rpc>""",
            label = "edit-config-candidate",
        )

    /**
     * confirmed-commit。
     *
     * ⚠️ **报文形态：空 `<confirmed/>`**（§4.6-3 实测）。
     *    写成 `<confirmed>true</confirmed>` 设备报 `Invalid empty value length 4`。
     *
     * @param timeout confirm-timeout。**必须短**：pending confirmed 存活期内
     *   禁止对同一设备 delete（§4.6-2），窗口越长设备被占住的越久。
     */
    fun confirmedCommit(timeout: Duration): Rpc =
        Rpc(
            xml =
                """<rpc message-id="__MID__" xmlns="$BASE_NS">""" +
                    """<commit>""" +
                    """$CONFIRMED_EMPTY""" +
                    """<confirm-timeout>${timeout.seconds}</confirm-timeout>""" +
                    """</commit></rpc>""",
            label = "commit-confirmed",
        )

    /**
     * 普通 commit（确认 pending confirmed / 提交删除）。
     *
     * ⚠️ **[待验]**：用空 `<commit/>` 确认一个 pending confirmed 是否符合
     *    设备预期。NETCONF 标准的取消路径是 `cancel-commit`，但设备能力清单
     *    （§3）未见该能力，故本模块不经 cancel-commit 做回滚
     *    （改用 §4.6-1 的"超时自动回滚"，已实测可靠）。
     */
    fun plainCommit(): Rpc =
        Rpc(
            xml = """<rpc message-id="__MID__" xmlns="$BASE_NS"><commit/></rpc>""",
            label = "commit",
        )

    /**
     * 删除若干节点。
     *
     * ⚠️ 删除【两个语义层次】必须分开，混成一个字符串是踩过坑的原因：
     *    - [paths] 是**节点路径**，本模块负责给它们挂上 `nc:operation="delete"`
     *    - [Datastore] 的选择（candidate）由本模块决定
     *    调用方只回答"要删哪些路径"，不接触报文形态。
     *    早期版本让调用方把 `nc:operation="delete"` 连同 xmlns 一起塞进 payload，
     *    结果是"谁在删什么"这件事既无法被本模块校验，也无法被设备/测试识别
     *    ——属性与 xmlns 插在节点名后面，任何按节点名匹配的判据都会漏看。
     *    §4.6-4：`discard-changes` 未通告，故清 candidate 只能靠 delete + commit。
     */
    fun deleteNodes(paths: List<String>): Rpc {
        require(paths.isNotEmpty()) { "删除路径不得为空" }
        val body = paths.joinToString("") { """<$it nc:operation="delete"/>""" }
        return Rpc(
            xml =
                """<rpc message-id="__MID__" xmlns="$BASE_NS" """ +
                    """xmlns:nc="$BASE_NS">""" +
                    """<edit-config><target><candidate/></target>""" +
                    """<config>$body</config>""" +
                    """</edit-config></rpc>""",
            label = "edit-config-delete",
        )
    }

    /**
     * 从报文里抽出 `nc:operation="delete"` 的节点名。
     *
     * ⚠️ 这是**写路径自己也要用**的判据：回滚要知道"我删了什么"、
     *    运维要能从日志读出"这次 delete 打的是哪个节点"。
     *    属性可能插在节点名之后（含 xmlns），故必须以
     *    "属性序列中出现 nc:operation=delete" 为准，而不是按元素名匹配。
     */
    fun deletedNodes(xml: String): List<String> =
        Regex("""<([A-Za-z][A-Za-z0-9\-_.]*)\s+[^<>]*nc:operation\s*=\s*"delete"""")
            .findAll(xml)
            .map { it.groupValues[1] }
            .toList()

    /**
     * 从报文里抽出被选择的 datastore 名。
     *
     * ⚠️ 这是**校验**用的，不是解析业务数据用的。写路径用它拒绝"指向 running 的写"。
     *    实现刻意极简（子串匹配 `<target><running/>`），因为调用点只有这一个，
     *    且它守的是"我们自己生成的报文"——不是攻击面，不需要抗畸形输入。
     */
    fun datastoresIn(xml: String): Set<String> =
        Datastore.entries
            .mapNotNull { ds ->
                val marker = "<${ds.yangName}/>"
                if (xml.contains(marker)) ds.yangName else null
            }.toSet()
}

/**
 * 写类 RPC 的判别（供 [ManagedSessionFacade] 拒绝绕过写通道的下发）。
 *
 * ============================================================================
 * ⚠️ 这条防线的作用与边界，必须说清（否则会被当成"安全边界"）
 * ============================================================================
 * plugin-api 的 `ManagedSession.rpc` 注释写明"写操作不得经此接口直接下发"，
 * 但注释不是防线。真正拦住它的是这里：门面对写类报文【拒绝下发】。
 *
 * 它的作用是**让"顺手绕过"变得不可能**：一个插件作者想写设备时，
 * 只有 [WriteChannel] 一条路，而那条路上有 candidate 约束、confirmed 超时、
 * 备份回滚与强制审计（§9.1 / §9.5）。
 *
 * ⚠️ **但它不是安全边界**：同进程代码仍可用反射访问内部对象（见 plugin-api
 *    对 §6.2 措辞的更正）。本模块的定位同样是"不递刀"，不是"拦得住恶意"。
 */
object WriteRpcClassifier {
    /** 会改变设备配置的 RPC 元素（NETCONF base:1.0 的写操作集合）。 */
    private val WRITE_ELEMENTS =
        listOf(
            "<edit-config",
            "<commit",
            "<cancel-commit",
            "<discard-changes",
            "<copy-config",
            "<delete-config",
            "<lock",
            "<unlock",
        )

    /** 写语义的内联属性（哪怕挂在一个看起来是读的元素下）。 */
    private val WRITE_ATTRS =
        listOf(
            "nc:operation=",
            "operation=\"delete\"",
            "operation=\"replace\"",
            "operation=\"create\"",
            "operation=\"merge\"",
        )

    /**
     * 是否属于写类 RPC。
     *
     * ⚠️ 判别【宁可过严】：这是"拒绝下发"，误判为写的后果是插件报错并改用写通道
     *    （可恢复）；误判为读的后果是绕过审计直写设备（不可恢复，且设备侧
     *    可能报 21001899）。不对称的代价决定了判据的方向。
     */
    fun isWrite(xml: String): Boolean = WRITE_ELEMENTS.any { xml.contains(it) } || WRITE_ATTRS.any { xml.contains(it) }
}
