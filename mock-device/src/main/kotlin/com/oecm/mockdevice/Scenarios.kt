/*
 * OECM — mock-device / 场景（假设备的"数据"）
 *
 * ============================================================================
 * 【为什么需要"场景"这个概念】
 *
 * 独立程序要能被当成一台真设备接上去（用户在外网调 UI 效果）。而"一台设备"必须有**数据**：
 * 数据从哪来、能不能换，决定了它能不能演示想演示的东西。
 * 故这里把"数据"做成可选的场景，每个场景一句话说明它演示什么：
 *
 *   healthy     全绿：判据全过时不报错（"换个判据就红"的对照组）
 *   sample      与 app 的 `checks-sample.yaml` 配套：把八项检查项的**各类结论都喂出来**
 *               （PASS/FAIL/SKIPPED/DATA_MISSING + 一条 TWO_WAY 交叉）
 *   real-field  ★ 复刻内网真机只读核查的形态：`links`=0 而 `topologies`=126，两者集合重合
 *               —— "已布纤、未开通"是常态。它演示的正是"126 条误报被治好"这件事，
 *               以及 #11 在新口径下的两个取值（在登记里 ⇒ IN_REGISTRY；不在 ⇒ NOT_IN_REGISTRY）
 *   sentry-converging ★ 哨兵状态收敛过渡（**构造**）：交叉两端 = `OXC_EXIST`，其余 `NORMAL`
 *               —— 给 #9 判据一张能稳定复现"取值域 = {NORMAL, OXC_EXIST}"的数据
 *   alarms      sample + 一条**构造**的告警（真机当前无告警）：给 #7 与 UI 告警面板留东西
 *   alarms-present ★ #7 的**全部三条分支**各一条样本（**构造**）：
 *               黑名单内（`R_LOS`）、黑名单外（`EQPT_OPT_LOS`）、**缺 type-id 的畸形条目**
 *
 * ⚠️ 数据来源一律**如实**（real-field 直接照 §1.3/§1.4 的实测值构造，见 RealFieldData.kt），
 *    唯一的例外是 `alarms` 里那条告警（它在场景说明与启动横幅里都明确标了"构造"），
 *    以及 `sentry-converging` 的 `OXC_EXIST`（同样标了"构造"，理由见该函数 KDoc）。
 *
 * ⚠️ 请求模板（`rpc-get-*.xml`）仍在 `scenarios/sample/` 下：独立程序**不需要**它们
 *    （客户端自己发 `<get>`），但 app 的 demo 路径要（它按模板发 RPC）。两者共用一个目录，
 *    于是"样本数据"只有一份（别的地方再抄一份 = 迟早分叉）。
 * ============================================================================
 */
package com.oecm.mockdevice

import java.nio.file.Path

/** 数据根（与 §1.4 的 `running` 顶层 4 根一一对应）。 */
enum class DataRoot(
    val wire: String,
    val fileStem: String,
) {
    COMPONENTS("components", "components"),
    CROSS_LINKS("links", "cross-links"),
    TOPOLOGIES("topologies", "topologies"),
    ALARMS("alarms", "alarms"),
}

/**
 * 一个场景：一台"假设备"的完整数据 + 一句说明。
 *
 * 数据以**真机回复的形态**保存（`<rpc-reply><data>…`），因为：
 *   · 独立程序的那条路要把它还原成"设备的数据存储"，由**真实的子树过滤**来应答 `<get>`
 *     —— 这比"按 RPC 内容匹配一段脚本回复"更接近真机（真机不认识我们的脚本键）；
 *   · 而进程内演示路径本来就在用这个形态（app 的 `SampleSet` 读同一批文件）。
 */
class MockScenario internal constructor(
    /** 场景名（命令行 `--scenario` 的取值）。 */
    val name: String,
    /** 一句话：这个场景演示什么（启动横幅与 `--list-scenarios` 都会打印）。 */
    val headline: String,
    /** 数据来源说明（如实交代"这是实测/这是构造"）。 */
    val provenance: String,
    private val replies: Map<DataRoot, String>,
) {
    init {
        DataRoot.entries.forEach { root ->
            require(replies.containsKey(root)) { "场景 $name 缺少数据根 ${root.wire}" }
        }
    }

    fun reply(root: DataRoot): String = replies.getValue(root)

    /**
     * 合并成一份**数据存储**（`<data>` 的子节点）——供"真机式"的子树过滤取数。
     *
     * ⚠️ 四个数据根各自是一份回复里的 `<data>` 子节点，这里把它们拼在一起：
     *    于是独立程序不需要**任何**响应脚本，客户端发什么 filter 都由
     *    [SubtreeFilter] 真实裁剪（这与真机的行为一致）。
     */
    val dataXml: String by lazy {
        buildString {
            DataRoot.entries.forEach { root ->
                val children = NetconfXml.parseFragment(NetconfXml.innerXml(dataElementOf(reply(root))))
                children.forEach {
                    append(NetconfXml.serialize(it))
                    append('\n')
                }
            }
        }
    }

    /** 进程内演示路径用的响应脚本（键的语义见 [ResponseRules]）。 */
    fun responses(): Map<String, String> =
        buildMap {
            DataRoot.entries.forEach { root ->
                // 两种键都给：少给一种会让那次 RPC 落到 defaultResponse（<ok/>），
                // 而"少了一个数据源"不会报错——正是最难查的形态（见 app 的 sampleScript）。
                put("<${root.wire}", reply(root))
                put(root.wire, reply(root))
            }
        }

    /** 按本场景组装 mock 设备配置。 */
    fun config(
        port: Int = MockScenarios.DEFAULT_PORT,
        username: String = MockScenarios.DEFAULT_USERNAME,
        password: String = MockScenarios.DEFAULT_PASSWORD,
        hostKeyPath: Path? = null,
        /** true = 只喂数据存储（真机式子树过滤）；false = 只用响应脚本（进程内演示的既有行为）。 */
        dataStoreOnly: Boolean = true,
    ): MockDeviceConfig =
        MockDeviceConfig(
            port = port,
            username = username,
            password = password,
            responses = if (dataStoreOnly) emptyMap() else responses(),
            dataXml = if (dataStoreOnly) dataXml else null,
            hostKeyPath = hostKeyPath,
        )

    private fun dataElementOf(reply: String): org.w3c.dom.Element {
        val root = NetconfXml.parse(reply).documentElement
        return NetconfXml.firstChild(root, "data")
            ?: error("场景 $name 的回复里没有 <data>：${reply.take(80)}")
    }
}

/** 场景注册表：取用与列举（命令行与测试都从这里拿）。 */
object MockScenarios {
    /** 默认场景：全绿，最不容易让人误判"设备有问题"。 */
    const val DEFAULT: String = "healthy"

    /** 默认端口：NETCONF 的 830（真机也是它）。 */
    const val DEFAULT_PORT: Int = 830

    const val DEFAULT_USERNAME: String = "mockuser"
    const val DEFAULT_PASSWORD: String = "mockpass"

    /** 场景名（声明顺序 = `--list-scenarios` 的输出顺序）。 */
    val names: List<String> = listOf("healthy", "sample", "real-field", "sentry-converging", "alarms", "alarms-present")

    /** 取一个场景；名字不认识就**明确列出可选值**（别让人猜）。 */
    fun of(name: String): MockScenario {
        val key = name.trim().lowercase()
        return when (key) {
            "healthy" -> healthy()
            "sample" -> sample()
            "real-field" -> realField()
            "sentry-converging" -> sentryConverging()
            "alarms" -> alarms()
            "alarms-present" -> alarmsPresent()
            else -> throw IllegalArgumentException(
                "不知道场景 '$name'。可选：${names.joinToString(", ")}（默认 $DEFAULT）。" +
                    "用 --list-scenarios 看每个场景演示什么。",
            )
        }
    }

    /** `--list-scenarios` 的多行输出。 */
    fun describe(): String =
        names.joinToString("\n") { n ->
            val s = of(n)
            "  ${n.padEnd(11)} ${s.headline}\n" +
                "  ${" ".repeat(11)} ${s.provenance}"
        }

    // ---------------------------------------------------------------- 各场景

    /**
     * `sample`：与 app 的 `checks-sample.yaml` 配套的那份数据（从资源目录读）。
     *
     * ⚠️ 文件位置在 `scenarios/sample/`：app 的 `SampleSet` 读的是**同一批文件**
     *    （它按 classpath 路径读，两个模块各读一份会让"样本"分叉）。
     */
    fun sample(): MockScenario =
        MockScenario(
            name = "sample",
            headline = "把八项检查项的各类结论都喂出来（PASS / FAIL / SKIPPED / DATA_MISSING + 一条 TWO_WAY 交叉）",
            provenance = "§1.2/§4.1/§4.2/§4.4/§4.5 的真机读数（样本规模缩小，形态保留）",
            replies = DataRoot.entries.associateWith { load("sample", it) },
        )

    /**
     * `healthy`：全绿。
     *
     * 做法：在 `sample` 之上**逐条修平它故意埋的差异**（清单见 [HEALTHY_FIXES]），
     * 而不是另造一台"完美设备"——那样两份数据的形态会各写一遍，迟早分叉。
     *
     * ⚠️ "全绿"的判据是**零 FAIL**（用 app 的 `checks-sample.yaml` 跑）：
     *    `SKIPPED_ROLE` 依然会出现（ST1-4 与网管口不在 #3 的范围，这是设计如此），
     *    它不是"没查"的证据消失，而是**范围之外**的正确结论。
     */
    fun healthy(): MockScenario {
        val base = sample()
        val replies =
            DataRoot.entries.associateWith { root ->
                if (root != DataRoot.COMPONENTS) {
                    base.reply(root)
                } else {
                    HEALTHY_FIXES.fold(base.reply(root)) { acc, (_, fix) -> fix(acc) }
                }
            }
        return MockScenario(
            name = "healthy",
            headline = "全绿：判据全过时不报错（零 FAIL）",
            provenance = "sample + 逐条修平它埋的差异（清单见 MockScenarios.HEALTHY_FIXES）",
            replies = replies,
        )
    }

    /**
     * `real-field`：★ 复刻内网真机只读核查的形态（生成，不落盘）。
     *
     * 见 [RealFieldData]：`links`=0、`topologies`=126、126 个业务口带光（5.4~7.9 dBm）、
     * 4 个哨兵/监控口常亮、ST1-4 激光开。
     */
    fun realField(): MockScenario =
        MockScenario(
            name = "real-field",
            headline = "复刻内网真机形态：links=0 而 topologies=126（集合重合）——演示 #3 分集合判据与 #11 观测形态",
            provenance = RealFieldData.PROVENANCE,
            replies = RealFieldData.replies(),
        )

    /**
     * `sentry-converging`：★ 把 sample 里**交叉两端**的 `sentry-state` 置成 `OXC_EXIST`。
     *
     * 【为什么用"新场景"而不是给 mock 加一个环境变量开关（二选一里的 (a)）】
     *   · 场景是既有扩展点：`--scenario` 与库路径（`MockScenarios.of(...)`）都从这张注册表取，
     *     判据测试只写 `MockScenarios.of("sentry-converging")` 就能拿到这份数据，**不用改两个入口**；
     *   · 场景是**纯函数**（同一份输入 ⇒ 同一份数据，见 RealFieldData 的注释）。环境变量会让
     *     "同一场景名"在不同进程里产出不同数据 ⇒ 测试与演示看到的东西取决于环境，最难查的一类不一致；
     *   · 数据保持**声明式**：`OXC_EXIST` 出现在哪些口、为什么是那些口，都在本文件里可读可断言，
     *     而不是启动时传给进程的一串参数。
     *
     * 【为什么是 255/256 这两个口】
     *   `sample` 的交叉（`reply-get-cross-links.xml`）是 `PORT-1-1-255 → PORT-1-1-256` 的 TWO_WAY。
     *   §4.7 的实测事实是"建/删交叉后**该口** `sentry-state` 变 `OXC_EXIST`，持续数分钟后回 `NORMAL`"
     *   ⇒ 会被波及的正是这条交叉的两端。把它们置成 `OXC_EXIST`、其余业务口保持 `NORMAL`，
     *   既是**规格允许的形态**（取值域 = {NORMAL, OXC_EXIST}，§八 假定 3），
     *   也让"只有交叉涉及的口才是 OXC_EXIST"这件事在数据里看得见。
     *
     * ⚠️ 这是**构造**：外网没有真机数据，`OXC_EXIST` 的**出现/回落时间线**（§八 假定 4）待内网回填。
     *    本场景只保证"能稳定复现这两个取值"，**不**代表真机的持续时间或影响面。
     */
    fun sentryConverging(): MockScenario {
        val base = sample()
        val components =
            CONVERGING_PORTS.fold(base.reply(DataRoot.COMPONENTS)) { acc, port ->
                val block = componentBlock(acc, port)
                // 每个业务口恒有 dir=in / dir=out 两条（§3 的 list key=dir）⇒ 改状态必须**两条一起改**。
                val hits = block.split(NORMAL_SENTRY_STATE).size - 1
                require(hits == 2) {
                    "sentry-converging：$port 应有 in/out 两条 $NORMAL_SENTRY_STATE，实际 $hits 条（样本形态变了？）"
                }
                acc.replace(block, block.replace(NORMAL_SENTRY_STATE, OXC_EXIST_SENTRY_STATE))
            }
        return MockScenario(
            name = "sentry-converging",
            headline = "哨兵状态收敛过渡：交叉两端（PORT-1-1-255/256）sentry-state=OXC_EXIST，其余 NORMAL",
            provenance =
                "⚠️ 构造：按 §4.7「建/删交叉后该口 sentry-state 变 OXC_EXIST、数分钟后回 NORMAL」" +
                    "把 sample 的交叉两端置成 OXC_EXIST；真机的出现/回落时间线与影响面待 " +
                    "docs/内网验证清单.md §八 回填（本场景只复现取值，不代表真机时间线）",
            replies =
                DataRoot.entries.associateWith { root ->
                    if (root == DataRoot.COMPONENTS) components else base.reply(root)
                },
        )
    }

    /** `alarms`：`sample` + 一条构造的告警。 */
    fun alarms(): MockScenario {
        val base = sample()
        // ⚠️ 必须锚定"**整行**的元素"再替换：样本的注释里也写着 `返回 <data/>`，
        //    直接 `replace("<data/>", …)` 会把注释里的那个也换掉（并把告警塞进注释）——
        //    本用例的第一版就是这么错的，靠"恰好 1 条告警"的断言才暴露出来。
        val element = Regex("(?m)^\\s*<data/>\\s*$")
        val alarmsReply =
            base.reply(DataRoot.ALARMS).let { reply ->
                val hits = element.findAll(reply).count()
                require(hits == 1) { "alarms 场景：期望样本里恰好 1 处 <data/> 元素，实际 $hits 处" }
                element.replace(reply) { "<data>" + ALARM_SAMPLE + "</data>" }
            }
        require(alarmsReply.contains("<alarm>")) { "alarms 场景没能把告警塞进 <data/>（样本形态变了？）" }
        return MockScenario(
            name = "alarms",
            headline = "sample + 1 条告警（给将来的 #7 与 UI 告警面板留东西）",
            provenance =
                "⚠️ 那 1 条告警是构造的：真机当前告警为空（§4.3 实测 <data/>），" +
                    "故它不是实测读数，只为让面板有东西可显示",
            replies =
                DataRoot.entries.associateWith { root ->
                    if (root == DataRoot.ALARMS) alarmsReply else base.reply(root)
                },
        )
    }

    /**
     * `alarms-present`：给 #7 一张"三条分支都能演出来"的告警样本。
     *
     * ⚠️ 这三条告警**全部是构造的**：真机当前告警为空（§4.3 实测 `<data/>`），
     *    我们没有真实告警样本（§11 B1 要内网导历史告警才补得上）。
     *    故它们只用于演示判据形态，**不是**设备实测读数——启动横幅与场景说明都标"构造"。
     *
     * 三条分别覆盖：
     *   ① `R_LOS`（**在黑名单里**）⇒ #7 应判 FAIL，并逐项计数；
     *   ② `EQPT_OPT_LOS`（**不在**黑名单）⇒ 不影响结论（产品口径：清单外告警判 PASS，仅列出）；
     *   ③ **缺 type-id** 的条目 ⇒ 解析层跳过并记缺失（钉住"跳过而不是猜一个值"）。
     */
    fun alarmsPresent(): MockScenario {
        val base = sample()
        val element = Regex("(?m)^\\s*<data/>\\s*$")
        val alarmsReply =
            base.reply(DataRoot.ALARMS).let { reply ->
                val hits = element.findAll(reply).count()
                require(hits == 1) { "alarms-present 场景：期望样本里恰好 1 处 <data/> 元素，实际 $hits 处" }
                element.replace(reply) { "<data>" + ALARM_PRESENT_SAMPLE + "</data>" }
            }
        require(alarmsReply.contains("<type-id>R_LOS</type-id>")) { "alarms-present 没能塞进黑名单内的告警" }
        return MockScenario(
            name = "alarms-present",
            headline = "#7 的三条分支：黑名单内 R_LOS / 黑名单外 EQPT_OPT_LOS / 缺 type-id 的畸形条目",
            provenance =
                "⚠️ 三条告警全是构造的：真机当前告警为空（§4.3 实测 <data/>），" +
                    "真实 type-id 需内网导出一次历史告警（《内网验证清单》B1）",
            replies =
                DataRoot.entries.associateWith { root ->
                    if (root == DataRoot.ALARMS) alarmsReply else base.reply(root)
                },
        )
    }

    // ---------------------------------------------------------------- 内部

    /**
     * `sentry-converging` 里被置成 `OXC_EXIST` 的口 = `sample` 那条 TWO_WAY 交叉的两端。
     *
     * ⚠️ 与 `reply-get-cross-links.xml` 的交叉**必须**对得上：判据要演示的是"交叉作业波及的口"，
     *    若这里写成别的口，数据就会说"没参与交叉的口也在 OXC_EXIST"——那是另一件（未观测的）事。
     */
    private val CONVERGING_PORTS: List<String> = listOf("PORT-1-1-255", "PORT-1-1-256")

    /** 业务口哨兵状态的两种已观测取值（§八 假定 3：`{NORMAL, OXC_EXIST}`）。 */
    private const val NORMAL_SENTRY_STATE: String = "<sentry-state>NORMAL</sentry-state>"
    private const val OXC_EXIST_SENTRY_STATE: String = "<sentry-state>OXC_EXIST</sentry-state>"

    /** 从 classpath 读一个场景的某个数据根（缺失即失败：场景数据不全 = 假设备少一个根）。 */
    private fun load(
        scenario: String,
        root: DataRoot,
    ): String {
        val path = "/scenarios/$scenario/reply-get-${root.fileStem}.xml"
        return MockScenarios::class.java
            .getResourceAsStream(path)
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("找不到场景数据 $path（应在 mock-device 的 resources/scenarios/$scenario 下）")
    }

    /**
     * `healthy` 在 `sample` 的 **components** 上做的修平动作（逐条点名"修什么、为什么"）。
     *
     * ⚠️ 每条都必须**真的改到东西**（[replaceExactly] / `require` 会当场失败）：
     *    清单与样本脱节时若静默不改，"全绿"就成了假结论——样本里的真实差异还在，
     *    而演示与用例却以为它被修平了。
     */
    private val HEALTHY_FIXES: List<Pair<String, (String) -> String>> =
        listOf(
            // ① FAN-1-96 的实际板型码是 P1FANR，台账（checks-sample.yaml 的 board_expectations）
            //    登记的是 P1FAN —— sample 故意留着这处差异给 #1 演示；healthy 按台账修平。
            "FAN-1-96 的板型码改为台账登记的 P1FAN（#1 的那条 FAIL 就来自这处差异）" to { xml ->
                val block = componentBlock(xml, "FAN-1-96")
                // ⚠️ 在**该组件块内**替换，不要在整份 XML 上找长串：一旦样本的注释/缩进变了，
                //    长串匹配就会静默失配（本轮就是这么被抓住的）。
                require(block.contains("<description>P1FANR</description>")) {
                    "healthy 修平失败：FAN-1-96 的 description 不再是 P1FANR（样本形态变了？）"
                }
                xml.replace(
                    block,
                    block.replace("<description>P1FANR</description>", "<description>P1FAN</description>"),
                )
            },
            // ② PORT-1-1-2 的 rx-port-fault=true 是 sample 故意留的灭灯故障（给 #10 演示）。
            "PORT-1-1-2 的 rx-port-fault 改为 false（#10 的那条 FAIL 来自它）" to { xml ->
                val block = componentBlock(xml, "PORT-1-1-2")
                // ⚠️ 在该组件块内替换：整份 XML 上找 "<name>rx-port-fault</name><value>true</value>"
                //    会同时匹配 config 与 state 两处（value=true 在组件里出现两次）。
                require(block.contains("<value>true</value>")) { "healthy 修平失败：PORT-1-1-2 已无 true" }
                xml.replace(block, block.replace("<value>true</value>", "<value>false</value>"))
            },
            // ③ PORT-1-1-3 在 sample 里两个 property 都没返回（给 #10 演示 DATA_MISSING）。
            "给 PORT-1-1-3 补上 rx/tx-port-fault=false（#10 的那条 DATA_MISSING 来自它）" to { xml ->
                val block = componentBlock(xml, "PORT-1-1-3")
                require(!block.contains("rx-port-fault")) { "PORT-1-1-3 已经有 property 了（样本形态变了）" }
                val props =
                    """
        <properties>
          <property>
            <name>rx-port-fault</name>
            <config><name>rx-port-fault</name><value>false</value></config>
            <state><name>rx-port-fault</name><value>false</value></state>
          </property>
          <property>
            <name>tx-port-fault</name>
            <config><name>tx-port-fault</name><value>false</value></config>
            <state><name>tx-port-fault</name><value>false</value></state>
          </property>
        </properties>
""".trimEnd('\n')
                xml.replace(block, block.replace("        <optical-port", props + "\n        <optical-port"))
            },
            // ④ sample 里 1-1-2 / 255 / 256 **登记了布纤却无光**（#3 判 LOS/断纤）。
            //    真机形态是"登记布纤的口都有光"（拓扑 126 ↔ 带光 126 完全重合），健康设备亦然。
            "让已登记布纤的 PORT-1-1-2 / 255 / 256 有光（修平 sample 的 3 条 LOS）" to { xml ->
                listOf("PORT-1-1-2" to "5.6", "PORT-1-1-255" to "6.2", "PORT-1-1-256" to "7.0")
                    .fold(xml) { acc, (port, dbm) ->
                        val block = componentBlock(acc, port)
                        val fixed =
                            block.replace(
                                "<input-power><instant>-60.0</instant>",
                                "<input-power><instant>$dbm</instant>",
                            )
                        require(fixed != block) { "healthy 修平失败：$port 的 input-power 形态变了" }
                        acc.replace(block, fixed)
                    }
            },
            // ⑤ 台账点名 PSU-1-115，而 sample 故意不返回它（给 #1 演示 DATA_MISSING）。
            "补上台账点名却未返回的 PSU-1-115（#1 的那条 DATA_MISSING 来自它）" to { xml ->
                require(!xml.contains("<name>PSU-1-115</name>")) { "PSU-1-115 已存在（样本形态变了）" }
                val block =
                    """
      <component>
        <name>PSU-1-115</name>
        <config><name>PSU-1-115</name></config>
        <state>
          <name>PSU-1-115</name>
          <type xmlns:oc-platform-types="http://openconfig.net/yang/platform-types">oc-platform-types:POWER_SUPPLY</type>
          <description>P1PAH</description>
          <oper-status xmlns:oc-platform-types="http://openconfig.net/yang/platform-types">oc-platform-types:ACTIVE</oper-status>
        </state>
      </component>
""".trimEnd('\n')
                xml.replace("    </components>", block + "\n    </components>")
            },
        )

    /** 取某个 `<component>` 块的原文（从 `<component>` 到配对的 `</component>`）。 */
    private fun componentBlock(
        xml: String,
        name: String,
    ): String {
        val marker = "<name>$name</name>"
        val at = xml.indexOf(marker)
        check(at >= 0) { "样本里没有组件 $name" }
        val start = xml.lastIndexOf("<component>", at)
        check(start >= 0) { "组件 $name 前找不到 <component>" }
        val end = xml.indexOf("</component>", at)
        check(end >= 0) { "组件 $name 后找不到 </component>" }
        return xml.substring(start, end + "</component>".length)
    }

    /** 断言"样本里恰好有一处"再替换：脱节时当场失败，而不是静默不改。 */
    private fun replaceExactly(
        xml: String,
        old: String,
        new: String,
        what: String,
    ): String {
        val n = xml.split(old).size - 1
        require(n == 1) { "healthy 修平失败：$what —— 样本里期望 1 处匹配，实际 $n 处" }
        return xml.replace(old, new)
    }

    /**
     * `alarms-present` 的三条**构造**告警（见该场景的 KDoc）。
     *
     * ⚠️ 第三条**故意缺 type-id**：它模拟"设备回了一条不完整的告警"。解析层会跳过它并
     *    记一条缺失（`system/alarms/alarm/state/type-id`）——#7 据此知道"还有几条没比过"。
     * ⚠️ 不要为了让样本"看起来干净"把它删掉：那是本仓唯一能钉住"跳过而不是猜"的样本。
     */
    private val ALARM_PRESENT_SAMPLE: String =
        """
        <system xmlns="http://openconfig.net/yang/system">
          <alarms>
            <alarm>
              <state>
                <type-id>R_LOS</type-id>
                <severity>major</severity>
                <resource>PORT-1-1-3</resource>
                <time>2026-10-26T01:10:00Z</time>
              </state>
            </alarm>
            <alarm>
              <state>
                <type-id>R_LOS</type-id>
                <severity>major</severity>
                <resource>PORT-1-1-4</resource>
                <time>2026-10-26T01:11:00Z</time>
              </state>
            </alarm>
            <alarm>
              <state>
                <type-id>EQPT_OPT_LOS</type-id>
                <severity>minor</severity>
                <resource>PORT-1-1-7</resource>
                <time>2026-10-26T01:12:00Z</time>
              </state>
            </alarm>
            <alarm>
              <state>
                <severity>warning</severity>
                <resource>PORT-1-1-9</resource>
                <time>2026-10-26T01:13:00Z</time>
              </state>
            </alarm>
          </alarms>
        </system>
        """.trimIndent()

    /** `alarms` 场景里那条**构造**的告警（真机当前无告警，见场景说明与启动横幅）。 */
    private val ALARM_SAMPLE: String =
        """
        <system xmlns="http://openconfig.net/yang/system">
          <alarms>
            <alarm>
              <state>
                <type-id>EQPT_OPT_LOS</type-id>
                <severity>major</severity>
                <resource>PORT-1-1-7</resource>
                <time>2026-10-11T09:12:33Z</time>
              </state>
            </alarm>
          </alarms>
        </system>
        """.trimIndent()
}
