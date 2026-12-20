package com.oecm.southbound.parse

import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import javax.xml.parsers.DocumentBuilderFactory

/**
 * fixtures 载入器 —— B 侧（断言）与 A 侧（实现）的解耦点。
 *
 * 设计约束与理由：
 *
 * 1. 【不引用任何具体实现类】。契约冻结的是接口 [NetconfXmlParser]，
 *    不是实现类名。若测试里出现 `NetconfXmlParserImpl()`，A 改个类名就要连带改测试，
 *    解耦点即失效。故这里只依赖接口，实例由 [Services.parser] 通过反射求得。
 *
 * 2. 【不新增依赖】。southbound 模块只有 JUnit5 + JDK，无 assertj/hamcrest。
 *    本文件刻意用 JDK 原生 DOM 与 JUnit5 原生断言，与项目「不引第三方 XML 库」一致。
 *
 * 3. 【XML 样本一律从 classpath 读】。样本是交付物的一部分（§5.5 七类 fixtures），
 *    必须能被测试与人工双向核对；硬编码在 .kt 里会让样本脱离 resources 目录。
 */
object Fixtures {
    private const val ROOT = "fixtures"

    /** fixtures 的磁盘位置（供诊断输出用，不影响读取路径）。 */
    val fixturesDir: Path = Paths.get("src", "test", "resources", ROOT)

    /** 读取 classpath 下的样本原文。 */
    fun read(relative: String): String {
        val path = "$ROOT/$relative"
        val stream =
            Fixtures::class.java.classLoader.getResourceAsStream(path)
                ?: error(
                    "找不到 fixture：$path —— 检查是否位于 southbound/src/test/resources/$ROOT/ 下，" +
                        "且已随 testResources 打包（当前磁盘目录：${fixturesDir.toAbsolutePath()}）",
                )
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    // ========================================================================
    // 样本清单 —— 集中一处，便于核对 §5.5 的七类是否齐备
    // ========================================================================

    const val PORT_1_1_1 = "components/port-1-1-1.xml"
    const val PORT_1_1_256 = "components/port-1-1-256.xml"
    const val PORT_1_1_2_SEPARATOR = "components/port-1-1-2-separator.xml"
    const val PORT_1_1_SR1 = "components/port-1-1-sr1.xml"
    const val PORT_1_1_MONT = "components/port-1-1-mont.xml"
    const val PORT_1_1_MONR = "components/port-1-1-monr.xml"
    const val PORT_1_11_ST1 = "components/port-1-11-st1.xml"
    const val BOARD_OCS_1_1 = "components/board-ocs-1-1.xml"
    const val FULL_COMPONENTS = "components/full-components-response.xml"

    const val CROSS_EMPTY_CONTAINER = "cross/links-empty-container.xml"
    const val CROSS_LINKS_ABSENT = "cross/links-absent.xml"
    const val CROSS_TWO_WAY_BOTH_UP = "cross/two-way-both-up.xml"
    const val CROSS_ONE_WAY_REVERSE_DOWN = "cross/one-way-reverse-down.xml"
    const val CROSS_TWO_WAY_SRC_DST_DOWN = "cross/two-way-src-dst-down.xml"
    const val CROSS_TWO_WAY_SRC_DST_ABSENT = "cross/two-way-src-dst-absent.xml"
    const val CROSS_MODE_ABSENT = "cross/cross-mode-absent.xml"
    const val CROSS_MULTI_LINK_SAME_PORT = "cross/multi-link-same-port.xml"

    const val ALARMS_EMPTY = "alarms/alarms-empty.xml"
    const val ALARMS_NONEMPTY = "alarms/alarms-nonempty.xml"

    // --- 第 4 个数据源：topologies（内网真机核查发现缺失的那个根；#3 误报的根因） ---
    const val TOPOLOGY_LIVE_SHAPE = "topology/live-shape.xml"
    const val TOPOLOGY_REMOTE_FILLED = "topology/remote-filled.xml"
    const val TOPOLOGY_REMOTE_PORT_ID_ZERO_BUT_KNOWN = "topology/remote-port-id-zero-but-known.xml"
    const val TOPOLOGY_ABSENT = "topology/topologies-absent.xml"
    const val TOPOLOGY_CONTAINER_EMPTY = "topology/container-empty.xml"
    const val TOPOLOGY_WRONG_NAMESPACE = "topology/wrong-namespace.xml"
    const val TOPOLOGY_SWITCH_PORT_ABSENT = "topology/switch-port-absent.xml"
    const val TOPOLOGY_ALL_KEYLESS = "topology/all-keyless.xml"
    const val TOPOLOGY_PARTIAL_KEYLESS = "topology/partial-keyless.xml"
    const val TOPOLOGY_UNRECOGNIZED_UINT = "topology/unrecognized-uint.xml"

    const val RPC_GET_NO_OK = "rpc/get-reply-no-ok.xml"
    const val RPC_EDIT_CONFIG_OK = "rpc/edit-config-ok-reply.xml"
    const val RPC_ERROR = "rpc/rpc-error-reply.xml"
    const val RPC_MALFORMED = "rpc/malformed-xml.xml"

    const val MISSING_INPUT_POWER = "missing/missing-input-power.xml"
    const val PRESENT_MINUS_60 = "missing/present-value-minus-60.xml"

    // --- P0-1 命名空间隔离（契约约束 4 的直接证据，A 指出此前无覆盖） ---
    const val WRONG_NAMESPACE = "components/wrong-namespace.xml"
    const val SAME_LOCAL_NAME_TWO_NS = "components/same-local-name-two-ns.xml"

    // --- P0-2 thresholds 位置回归（"有阈值、无光口"是那个真 bug 的发生条件） ---
    const val BOARD_WITH_THRESHOLDS_NO_OPTICAL_PORT =
        "components/board-with-thresholds-no-optical-port.xml"

    // --- P1-6 未知枚举两条处置路径的分岔 ---
    const val UNKNOWN_ENUMS = "components/unknown-enums.xml"

    // --- P1-4 / P1-5 XML 良构但结构不符 §3 模型 ---
    const val RPC_NO_COMPONENTS_ROOT = "rpc/no-components-root.xml"
    const val RPC_ALL_NAMELESS = "rpc/all-nameless-components.xml"
    const val RPC_PARTIAL_NAMELESS = "rpc/partial-nameless-components.xml"

    /** §5.5 七类 fixtures 的全集，供「清单齐备性」测试遍历。 */
    val ALL: List<String> =
        listOf(
            // 1 单位反例
            PORT_1_1_256,
            // 2 阈值归一化（含真探针）
            PORT_1_1_1,
            PORT_1_1_2_SEPARATOR,
            // 3 端口角色变体
            PORT_1_1_SR1,
            PORT_1_1_MONT,
            PORT_1_1_MONR,
            // 4 交叉三分类
            CROSS_EMPTY_CONTAINER,
            CROSS_LINKS_ABSENT,
            CROSS_TWO_WAY_BOTH_UP,
            CROSS_ONE_WAY_REVERSE_DOWN,
            CROSS_TWO_WAY_SRC_DST_DOWN,
            CROSS_TWO_WAY_SRC_DST_ABSENT,
            CROSS_MODE_ABSENT,
            CROSS_MULTI_LINK_SAME_PORT,
            // 5 告警
            ALARMS_EMPTY,
            ALARMS_NONEMPTY,
            // 6 RPC 错误（malformed 刻意畸形，单独处理，不进本清单）
            RPC_GET_NO_OK,
            RPC_EDIT_CONFIG_OK,
            RPC_ERROR,
            // 7 缺失语义正反向
            MISSING_INPUT_POWER,
            PRESENT_MINUS_60,
            // 附：ST1 光源口 + 单板 + 全量响应
            PORT_1_11_ST1,
            BOARD_OCS_1_1,
            FULL_COMPONENTS,
            // P0：命名空间隔离 + thresholds 位置回归
            WRONG_NAMESPACE,
            SAME_LOCAL_NAME_TWO_NS,
            BOARD_WITH_THRESHOLDS_NO_OPTICAL_PORT,
            // P1：未知枚举分岔 + 结构异常（良构 XML，但语义/结构不符 §3 模型）
            UNKNOWN_ENUMS,
            RPC_NO_COMPONENTS_ROOT,
            RPC_ALL_NAMELESS,
            RPC_PARTIAL_NAMELESS,
            // 第 4 个数据源 topologies：现场形态 / 远端判定的两个方向 / 命名空间隔离 / 结构异常
            TOPOLOGY_LIVE_SHAPE,
            TOPOLOGY_REMOTE_FILLED,
            TOPOLOGY_REMOTE_PORT_ID_ZERO_BUT_KNOWN,
            TOPOLOGY_ABSENT,
            TOPOLOGY_CONTAINER_EMPTY,
            TOPOLOGY_WRONG_NAMESPACE,
            TOPOLOGY_SWITCH_PORT_ABSENT,
            TOPOLOGY_ALL_KEYLESS,
            TOPOLOGY_PARTIAL_KEYLESS,
            TOPOLOGY_UNRECOGNIZED_UINT,
        )
}

/**
 * 解析器实例的解析（反射，不引用具体实现类）。
 *
 * ⚠️ A 的实现尚未落地时，[parserOrNull] 返回 null，测试通过
 *    `Assumptions.assumeTrue` 跳过而非失败 —— 跳过与失败是不同结论，
 *    Gradle 会如实报告为 skipped，不会伪装成 passed。
 */
object ParserFactory {
    private const val PKG = "com.oecm.southbound.parse"

    /** 定位并实例化 [NetconfXmlParser] 的唯一实现。找不到返回 null。 */
    fun parserOrNull(): NetconfXmlParser? = probe().getOrNull()

    /** 诊断信息：为什么没找到实现（供跳过消息输出）。 */
    fun diagnosis(): String = probe().exceptionOrNull()?.message ?: "（无诊断信息）"

    private fun probe(): Result<NetconfXmlParser> =
        runCatching {
            val impls = findImplementations()
            when (impls.size) {
                0 ->
                    error(
                        "classpath 上没有任何 NetconfXmlParser 实现。" +
                            "若 A 尚未提交解析器，这是【预期状态】——本组断言会跳过（skipped），不是失败。",
                    )
                1 -> instantiate(impls.single())
                else ->
                    error(
                        "classpath 上有多个 NetconfXmlParser 实现：${impls.map { it.name }}。" +
                            "断言无法确定被测对象，必须先消除歧义。",
                    )
            }
        }

    /** 扫描实现类所在包下的全部已加载/可加载类，挑出接口的实现。 */
    private fun findImplementations(): List<Class<*>> {
        val classes = scanPackageClasses(PKG)
        return classes.filter { cls ->
            cls != NetconfXmlParser::class.java &&
                NetconfXmlParser::class.java.isAssignableFrom(cls) &&
                !cls.isInterface &&
                !java.lang.reflect.Modifier
                    .isAbstract(cls.modifiers)
        }
    }

    private fun instantiate(cls: Class<*>): NetconfXmlParser {
        val ctor = cls.getDeclaredConstructor()
        ctor.isAccessible = true
        return ctor.newInstance() as NetconfXmlParser
    }

    /**
     * 枚举包内的类。
     *
     * 走 classpath 上的目录条目（test/build 产物都是目录而非 jar），
     * 避免引入反射扫描库。找不到候选目录时返回空表 —— 由调用方报"无实现"。
     */
    private fun scanPackageClasses(pkg: String): List<Class<*>> {
        val resourcePath = pkg.replace('.', '/')
        val urls =
            ParserFactory::class.java.classLoader
                .getResources(resourcePath)
                .toList()
        val result = mutableListOf<Class<*>>()
        for (url in urls) {
            if (url.protocol != "file") continue
            val dir = Paths.get(url.toURI())
            if (!Files.isDirectory(dir)) continue
            Files.list(dir).use { entries ->
                entries
                    .filter { it.fileName.toString().endsWith(".class") }
                    .forEach { file ->
                        val simple = file.fileName.toString().removeSuffix(".class")
                        // 跳过匿名/内部类（$ 分隔），它们不会被当作解析器实现
                        if (simple.contains('$')) return@forEach
                        runCatching { Class.forName("$pkg.$simple") }.getOrNull()?.let(result::add)
                    }
            }
        }
        return result
    }
}

/**
 * 0.1dBm → dBm 的参考实现 —— 【测试侧的独立参照】。
 *
 * ⚠️ 这是断言能"钉死"实现的根据：它不从被测代码里读归一化结果，
 *    而是从 fixture 的【原始文本】独立算出期望值。
 *    若它与被测实现同源（比如调同一个工具函数），断言就退化成同义反复。
 *
 * 走 BigDecimal.movePointLeft(1)，理由见 §5.5 与 UnitNormalizationTest 的注释。
 */
object DbmNormalizer {
    /** 原始 0.1dBm 文本 → dBm 的 BigDecimal（精确，不经过 Double）。 */
    fun toDbm(raw: String): BigDecimal = BigDecimal(raw.trim()).movePointLeft(1)

    /** 原始 0.1dBm 文本 → dBm 的 Double（出口转换，用于与模型字段比对）。 */
    fun toDbmDouble(raw: String): Double = toDbm(raw).toDouble()

    /**
     * 【刻意保留的错误实现】—— 先转 Double 再除。
     *
     * 仅供测试内部证明「本组样本确实能区分两条路径」之用（见
     * UnitNormalizationTest`separatorSampleCatchesDoubleDivisionPath`）。
     * 生产代码【绝不】得使用。
     */
    fun naiveDoubleDivision(raw: String): Double = raw.trim().toDouble() / 10.0
}

/** 断言辅助：Double 容差。 */
object Tolerance {
    /**
     * dBm 比较容差。
     *
     * 取 1e-9 而非 0：模型字段是 Double，出口转换必然带最小表示误差；
     * 但 1e-9 远小于任何真实归一化分歧（Byte 路径的偏差在 1e-13 量级，
     * 而"忘了归一化"的偏差是 10 倍量级），故既不会放过真错误，也不会误杀正确实现。
     */
    const val DBM = 1e-9

    /** 温度（摄氏度）容差 —— 温度不做归一化，仅防浮点表示误差。 */
    const val CELSIUS = 1e-9
}

/**
 * missingPaths 的 leafPath 字面量（B 侧书写来源）。
 *
 * ⚠️ 与 A 的 LeafPaths.kt 逐字一致 —— 这是 A/B 解耦点。
 *    两边各自手写拼串正是 README-P1 §2 禁止的；此处集中定义，
 *    使"路径拼错"表现为一处编译错误，而不是"断言莫名其妙地红"。
 *
 * ⚠️ 粒度：到容器名，【不含 /instant】（Lead 裁决）。
 */
object LeafPath {
    const val INPUT_POWER = "optical-port/state/input-power"
    const val OUTPUT_POWER = "optical-port/state/output-power"
    const val SENTRY_CONFIG = "optical-port/config/sentry-config"
    const val LASER_BIAS_CURRENT = "transceiver/state/laser-bias-current"
    const val THRESHOLDS = "config/thresholds"
}

/** 测试用 XML 工具：只做「读原文 + 取叶文本」，不参与被测语义。 */
object XmlProbe {
    /** 按命名空间 + 局部名取第一个匹配叶的文本。找不到返回 null。 */
    fun leafText(
        xml: String,
        namespace: String,
        localName: String,
    ): String? {
        val doc = parse(xml)
        val nodes = doc.getElementsByTagNameNS(namespace, localName)
        return if (nodes.length == 0) null else nodes.item(0).textContent.trim()
    }

    /**
     * 剥掉 XML 注释，只留标记正文。
     *
     * ⚠️ 为什么必须这样：fixtures 里写了大量解释性注释，其中会出现
     *    "<ok/>"、"<links" 这类【文本】。若断言直接对原文做 contains，
     *    命中的可能是注释而非真实标记 —— 断言会为错误的理由变绿或变红。
     *    （本文件的注释就曾让「不含 <ok/>」与「不含 <links」两条断言误判。）
     */
    fun stripComments(xml: String): String = xml.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    /** 取全部匹配叶的文本。 */
    fun leafTexts(
        xml: String,
        namespace: String,
        localName: String,
    ): List<String> {
        val doc = parse(xml)
        val nodes = doc.getElementsByTagNameNS(namespace, localName)
        return (0 until nodes.length).map { nodes.item(it).textContent.trim() }
    }

    private fun parse(xml: String) =
        DocumentBuilderFactory
            .newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(xml.byteInputStream(Charsets.UTF_8))
}
