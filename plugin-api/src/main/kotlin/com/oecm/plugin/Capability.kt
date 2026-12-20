/*
 * OECM — plugin-api
 * 能力（Capability）与插件描述符（PluginDescriptor）
 *
 * ⚠️ 本文件是 §6.2「核心只保留不可让渡的五项」的第 1 项的载体：
 *    SPI 类型 + 【能力注册表】。插件通过声明 provides / requires 参与能力注册，
 *    加载器据此做拓扑排序与版本校验。
 *
 * 设计要点（每一条都有对应的事故场景，不是风格偏好）：
 *
 * 1. 【能力名与版本分开】。`Capability` = 名字 + 版本，而不是一个字符串。
 *    若用 "cross-management@1.x" 这种字符串，版本比较就得靠解析字符串，
 *    而版本区间是个比字符串相等复杂得多的问题（见 VersionRange）。
 *
 * 2. 【requires 表达"我需要什么"，不表达"我在哪加载"]。插件不得声明
 *    "从某路径加载另一个插件"——那是加载器的事。插件只声明需求，
 *    满足需求的实现由注册表在运行时提供（解耦"谁提供"与"谁使用"）。
 *
 * 3. 【能力不可用时调用方拿到"不可用"，而不是一个抛异常的空实现】。
 *    这是 §6.2 明确写下的要求：不支持交叉的设备不注册 CrossService，
 *    调用方查询注册表得到"无人提供"，而不是拿到一个 NotImplementedError 的桩。
 */
package com.oecm.plugin

/**
 * 能力：一个具名的、带版本的可被插件提供或消费的服务契约。
 *
 * @param name 能力名，如 `cross-management`。**约定用 kebab-case**，
 *             因为它会出现在配置、日志与审计里，可读性优先。
 * @param version 提供方声明的版本（如 `1.0.0`）。语义化版本（major.minor.patch）。
 *
 * ⚠️ 能力名 + 版本的组合才是身份。`cross-management@1.0.0` 与 `@2.0.0`
 *    是两个不同的能力（后者不满足前者的 consumer）。
 */
data class Capability(
    val name: String,
    val version: String,
) {
    init {
        require(name.isNotBlank()) { "能力名不得为空" }
        require(Version.isValid(version)) {
            "能力版本必须为 major.minor.patch 形式，实际=$version（能力=$name）"
        }
    }

    /** 规范化展示形式，用于日志/审计/错误消息。 */
    override fun toString(): String = "$name@$version"

    companion object {
        /**
         * 解析 `name@version` 形式。仅用于【测试与配置读取】，
         * 生产路径请用构造器，避免字符串解析引入歧义。
         *
         * ⚠️ 能力名本身不含 `@`（由 [Capability] 的校验隐含保证：
         *    我们在这里拒绝含 `@` 的名字），否则解析会有歧义。
         */
        fun parseOrNull(raw: String): Capability? {
            val i = raw.indexOf('@')
            if (i <= 0 || i == raw.length - 1) return null
            val name = raw.substring(0, i)
            val version = raw.substring(i + 1)
            return runCatching { Capability(name, version) }.getOrNull()
        }
    }
}

/**
 * 插件对某能力的需求声明。
 *
 * ⚠️ 【这是能力插件的核心代价，也是它唯一的复杂度来源】：
 *    requires 必须表达"可接受的版本范围"，而不是"某个确切版本"。
 *    理由：如果插件 A 要求 `cross-management@1.0.0` 精确相等，
 *    那么交叉插件出一个 1.0.1 补丁版就会让 A 无法加载——
 *    运维被迫同步升级所有消费方，热插拔的收益被吃掉。
 *
 *    故采用【主版本兼容】语义（SemVer 惯例）：
 *    要求 `cross-management@1.x` 表示接受 1.0.0、1.2.3……但拒绝 2.0.0。
 *    主版本变更意味着不兼容变更，这是消费方【必须】重新评审的信号。
 */
data class CapabilityRequirement(
    val name: String,
    /** 可接受的主版本号。 */
    val major: Int,
) {
    init {
        require(name.isNotBlank()) { "能力名不得为空" }
        require(major >= 0) { "主版本号不得为负：$major" }
    }

    /** 判断某提供方声明的能力是否满足本需求。 */
    fun isSatisfiedBy(provided: Capability): Boolean =
        provided.name == name && Version.parse(provided.version).major == major

    /** 展示形式，如 `cross-management@1.x`。 */
    override fun toString(): String = "$name@$major.x"

    companion object {
        /** 由具体版本构造需求（取其主版本）。 */
        fun of(
            name: String,
            version: String,
        ): CapabilityRequirement = CapabilityRequirement(name, Version.parse(version).major)

        /**
         * 解析 `name@1.x` 或 `name@1.2.3` 形式。
         * 后者按主版本兼容语义处理（1.2.3 → 主版本 1）。
         */
        fun parseOrNull(raw: String): CapabilityRequirement? {
            val i = raw.indexOf('@')
            if (i <= 0 || i == raw.length - 1) return null
            val name = raw.substring(0, i)
            val v = raw.substring(i + 1)
            val major =
                if (v.endsWith(".x")) {
                    v.removeSuffix(".x").toIntOrNull()
                } else {
                    Version.parseOrNull(v)?.major
                } ?: return null
            return runCatching { CapabilityRequirement(name, major) }.getOrNull()
        }
    }
}

/**
 * 语义化版本的极简实现（只做本 SPI 需要的比较，不引入第三方库）。
 *
 * ⚠️ 刻意【不】支持 prerelease/build metadata 的完整 SemVer 语义：
 *    本项目的能力版本由我们自己控制，引入完整 SemVer 会带来
 *    "1.0.0-alpha < 1.0.0" 这类边界，而它对我们没有任何实际用途。
 *    若将来真需要，那说明能力版本管理变复杂了，应当先重新审视设计。
 */
data class Version(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<Version> {
    override fun compareTo(other: Version): Int = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val PATTERN = Regex("""^(\d+)\.(\d+)\.(\d+)$""")

        fun isValid(raw: String): Boolean = PATTERN.matches(raw)

        /** 解析，非法则抛异常（用于已通过 [isValid] 校验的场合）。 */
        fun parse(raw: String): Version {
            val m =
                PATTERN.matchEntire(raw)
                    ?: throw IllegalArgumentException("版本必须为 major.minor.patch 形式：$raw")
            return Version(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        }

        /** 解析，非法返回 null（用于解析外部输入）。 */
        fun parseOrNull(raw: String): Version? =
            PATTERN.matchEntire(raw)?.let {
                Version(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt())
            }
    }
}

/**
 * 插件描述符（§6.2）。
 *
 * @param id 插件唯一标识。**不得重复**——加载器在注册表里以此为主键，
 *           重复 id 视为配置错误（两个 jar 声称自己是同一个插件，
 *           属于运维失误，应当报错而不是让后者静默覆盖前者）。
 * @param spiVersion 插件编译时依赖的 SPI 版本。核心据此做兼容性校验。
 * @param provides 本插件提供的能力。
 * @param requires 本插件依赖的能力。
 *
 * ⚠️ 【spiVersion 的语义必须精确，否则热插拔会变成"装了才知道坏"】：
 *    它表示"本插件是针对哪个 plugin-api 版本编译的"。
 *    核心的 SPI 版本与它不兼容时 → 插件标记 DISABLED + 原因，
 *    而不是启动失败（复用"坏 jar 不拖垮核心"机制，§6.3）。
 *
 *    兼容性判定也用主版本语义：插件与核心的主版本相同即兼容。
 *    理由同 [CapabilityRequirement]：次版本变更应当向后兼容。
 *    §6.2 的提醒在此生效——**SPI 升级意味着所有已装插件过期**，
 *    所以插件只应依赖 plugin-api 这一小块稳定接口。
 */
data class PluginDescriptor(
    val id: String,
    val spiVersion: String,
    val provides: List<Capability> = emptyList(),
    val requires: List<CapabilityRequirement> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "插件 id 不得为空" }
        require(Version.isValid(spiVersion)) {
            "spiVersion 必须为 major.minor.patch 形式，实际=$spiVersion（插件=$id）"
        }
        // 同一插件不得声明两份同名能力（版本不同也不行）——那会让注册表无法裁决
        val dupProvides =
            provides
                .groupingBy { it.name }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        require(dupProvides.isEmpty()) { "插件 $id 重复声明提供同名能力：$dupProvides" }
        val dupRequires =
            requires
                .groupingBy { it.name }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        require(dupRequires.isEmpty()) { "插件 $id 重复声明依赖同名能力：$dupRequires" }
    }
}
