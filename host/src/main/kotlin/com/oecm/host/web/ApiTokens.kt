/*
 * OECM — host
 * API 令牌模型（§9.8 鉴权 / R17「责任主体 + 执行来源」）
 *
 * ============================================================================
 * 【本笔最需要想清楚的一件事：**执行来源必须由服务端判定**】
 *
 * 需求：审计要记「谁（责任主体）+ 来源（人 / Agent）」。
 * 而"来源"如果只是请求里的一个字段（如 `X-OECM-Source: human`），
 * 那么**客户端可以随便声称** —— 一个 Agent 自称"人"，审计就再也回答不了
 * "这次改动是人做的还是 Agent 做的"。本系统的写路径**真的会掉业务**，
 * 所以"来源不可伪称"不是洁癖。
 *
 * 故本设计把来源**绑在令牌上**（[ApiTokenEntry.source]），即：
 *
 *     令牌 ──(服务端映射)──▶ (userId, source)
 *     客户端只能出示/不出示令牌；它对 `source` **没有任何输入渠道**
 *
 * 服务端判定的直接后果：**同一台机器、同一个 Agent、同一个请求头，
 * 换一个令牌就会得到不同的来源** —— 这一条被测试显式钉住
 * （见 `HttpApiServerTest` 的"客户端声称的 source 头被忽略"用例）。
 *
 * ============================================================================
 * 【令牌从哪来（选择与理由）】
 *
 * 由 OECM **首次启动生成**，落在自有文件里（权限 **0600**），运维把它填进 DSH 插件配置。
 * 与另外两个候选的对比：
 *
 *   · "只从环境变量读" —— 环境变量会进 `/proc/<pid>/environ`（同机可读）、
 *     进 systemd unit、进容器 inspect；换机器还得重新分发。而本系统**已经**有
 *     "凭据走环境变量"的约定（§9.2 的 CredentialStore），那是设备口令；
 *     API 令牌是**本机对端**要用的，落文件更自然。
 *   · "配置文件里写明文" —— 会被 §9.2 的凭据键守卫直接拒掉（键名含 token/secret 即拒），
 *     而且配置会进 git / 备份 / 镜像快照。**故意不做**。
 *
 * ⚠️ 【加载时的权限检查：两平台**处置不同**，这是刻意的】
 *   · **POSIX**（Linux/macOS）：已有文件的 group/other 若**任何**权限位被置上 ⇒ **拒绝启动**。
 *     理由：这是一个"读到就能冒充人调 API"的凭据，静默容忍等于把 §9.2 的整条立场放空。
 *     新建路径用 `Files.createFile(attrs)` 直接建成 0600（不是"先建后 chmod"），
 *     但那**只保护新建** —— 旧版本建的、运维拷进来的、从备份还原的文件都要靠这道检查。
 *   · **非 POSIX**（Windows 等：没有权限位）：**查不到就放行 + 高声告警**，不拒绝启动。
 *     "查不到权限位"与"权限过宽"是两件事：前者是平台差异，后者才是风险
 *     （与仓库既有的 `runCatching { setPosixFilePermissions(...) }` 处置一致）。
 *
 * 生成的是**两条**令牌而不是一条：人和 Agent **各持一条**。
 * 这不是为了"多用户"，而是为了让"来源"可判定（见上）——
 * 单一令牌必然要退回到"客户端声明来源"，那正是本设计要避免的。
 *
 * ⚠️ 首次生成时**只打印文件路径，不打印令牌**：令牌在 0600 文件里，
 *    运维从文件里取；进程的任何日志/审计都不回显它（§9.2 的既有立场）。
 *    同时把令牌登记进 [Redactor]：即便将来有人不小心把它拼进日志，
 *    也会被按值抹成 `***`（**第二道**防线；第一道是根本不记）。
 *
 * ============================================================================
 * 【将来要区分更多来源（如 CI、定时任务经 HTTP 触发）怎么扩展】
 *
 *   1. [CallerSource] 加一个常量（**一处**改动，"wire" 字符串即审计里的取值）；
 *   2. 令牌文件里加一行 `<令牌> <用户 id> <新来源>`；
 *   3. 审计侧**不需要改动** —— `source` 是 detail 里的一个值，
 *      主体仍然是 `Subject.User(userId)`（R17 的裁定：**不硬扩第四类 principal**）。
 *   唯一会被"重新审视"的地方是：若新来源需要**不同的权限**（而不是不同的记录），
 *   那说明需要的是**能力模型**（scope），届时应加一个"令牌 → 能力集合"的字段，
 *   而不是继续往 [CallerSource] 里堆常量 —— 本文件把这条边界写在注释里，
 *   免得后人用"再加一个来源"去解决权限问题。
 * ============================================================================
 */
package com.oecm.host.web

import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.oecm.host.security.Redactor
import com.oecm.host.security.Secret
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * 执行来源（人 / Agent）。
 *
 * ⚠️ 取值是**服务端从令牌推出来的**，不是客户端给的（见文件头）。
 */
enum class CallerSource(
    val wire: String,
) {
    /** 人类操作者（经 UI/命令行后的 API 调用）。 */
    HUMAN("human"),

    /** 自动化 Agent（如 DSH 插件）。 */
    AGENT("agent"),
    ;

    companion object {
        /** 解析 wire 取值；无法识别返回 null（**不兜底**：来源不可猜）。 */
        fun fromWire(text: String): CallerSource? =
            entries.firstOrNull { it.wire.equals(text.trim(), ignoreCase = true) }
    }
}

/** 鉴权通过后的调用方：**服务端判定**的身份与来源。 */
data class AuthenticatedCaller(
    val userId: String,
    val source: CallerSource,
    /**
     * 这个令牌**实际拥有**的能力 = 声明的 ∩ 来源上限（见 [ApiCapability]）。
     *
     * ⚠️ 默认值 = 来源上限，是刻意的：`AuthenticatedCaller` 的构造点分布在 host
     *    与各处测试里，加一个必填参数会让它们**编译不过**——而"顺手改一堆测试"
     *    正是把网改松的典型路径。默认 = 上限 ⇒ 现有调用点行为不变。
     */
    val capabilities: Set<ApiCapability> = ApiCapability.ceilingOf(source),
) {
    init {
        require(userId.isNotBlank()) { "调用方 userId 不得为空（§9.1 的 who 不可匿名）" }
    }

    /** 审计主体：来源不改变"谁"的三分类（R17：不硬扩第四类 principal）。 */
    val subjectId: String get() = "user:$userId"
}

/** 令牌文件不可用（格式错、权限错……）——**启动期失败**，不降级。 */
class ApiTokenFileException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** 一条令牌：明文只用于比对与登记脱敏，不对外暴露。 */
class ApiTokenEntry(
    val token: Secret,
    val userId: String,
    val source: CallerSource,
    /** 令牌文件第 4 列声明（缺省 = [ApiCapability.ceilingOf] 来源上限）；已与上限求交。 */
    val capabilities: Set<ApiCapability> = ApiCapability.ceilingOf(source),
    /**
     * 文件里已经给的是**摘要**（`sha256:<hex>`）时，这里带着它。
     *
     * ⚠️ 2026-11：令牌文件**不必**再存明文 —— 存 `sha256:<hex>` 即可，
     *    校验时直接比对摘要。明文形态仍然接受（兼容现场既有文件），
     *    但会打一条 WARN：文件泄漏 = 令牌泄漏，这个风险该被看见。
     */
    val givenDigest: ByteArray? = null,
)

/**
 * 令牌文件（0600）：一行一条 `令牌 <用户 id> <来源>`。
 *
 * 用**行式文本**而不是 JSON/YAML：本项目不引 JSON 库，而令牌文件是**运维要手改**的
 * （比如把自己的令牌换掉、加一条 CI 令牌），行式格式的失败面最小——
 * 少一个引号、多一个逗号都不会让整份文件解析失败。
 */
class ApiTokenFile private constructor(
    val path: Path,
    val entries: List<ApiTokenEntry>,
) {
    /** 供 [HttpApiServer] 使用的校验器（预计算摘要，请求路径上不再做散列以外的工作）。 */
    fun verifier(): ApiTokenVerifier = ApiTokenVerifier(entries)

    companion object {
        /** 文件头（同时是格式说明：运维打开文件就知道怎么改）。 */
        val HEADER: String =
            listOf(
                "# OECM API 令牌（§9.8）—— 本文件权限必须是 0600，不得进 git / 备份 / 镜像",
                "# 每行：<令牌> <用户 id> <来源 human|agent>",
                "# ⚠️ 来源由令牌决定（服务端判定），客户端无法伪称；人、Agent 请各用一条。",
                "# ⚠️ 本进程不在日志/审计里回显令牌；改完本文件需重启进程生效。",
            ).joinToString("\n")

        /** 默认两条令牌的身份：人与 Agent **各一条**（来源可判定，见文件头）。 */
        const val DEFAULT_HUMAN_USER: String = "operator"
        const val DEFAULT_AGENT_USER: String = "dsh-agent"

        /** 令牌字节数（32 字节 → base64url 43 字符）。低于此长度的**自定义**令牌会被拒绝。 */
        const val TOKEN_BYTES: Int = 32

        /** 自定义令牌的最小长度（见 [parse] 的理由）。 */
        const val MIN_TOKEN_LENGTH: Int = 16

        /**
         * 读取；不存在则**生成**（两条令牌：人 / Agent）并写入 0600。
         *
         * ⚠️ 只打印**路径**，不打印令牌（见文件头）。
         */
        fun loadOrCreate(
            path: Path,
            log: Log = Logs.logger("host.web.tokens"),
            random: SecureRandom = SecureRandom(),
            /** 生成的令牌要不要登记进脱敏器（测试里可关，避免污染全局注册表）。 */
            registerForRedaction: Boolean = true,
        ): ApiTokenFile {
            if (Files.exists(path)) {
                val text =
                    try {
                        Files.readString(path, StandardCharsets.UTF_8)
                    } catch (e: Exception) {
                        throw ApiTokenFileException("读取令牌文件失败：$path —— ${e.message}", e)
                    }
                val entries = parse(path, text).also { register(it, registerForRedaction) }
                checkPermissions(path, log)
                return ApiTokenFile(path, entries)
            }

            val generated =
                listOf(
                    // ⚠️ 首启生成**仍写 3 列**（declared = null ⇒ 取上限）：默认路径不得
                    //    产生"旧二进制读不懂"的文件（契约 §2.4 的升级顺序要求）。
                    entryOf(newToken(random), DEFAULT_HUMAN_USER, CallerSource.HUMAN, null),
                    entryOf(newToken(random), DEFAULT_AGENT_USER, CallerSource.AGENT, null),
                )
            writeNew(path, generated)
            register(generated, registerForRedaction)
            log.info(
                "首次启动：已生成 API 令牌文件 $path（权限 0600，含两条：人 / Agent）。" +
                    "请自行读取并把令牌填进调用方（如 DSH 插件）配置。" +
                    "⚠️ 令牌不会出现在日志里——这是刻意的（§9.2）。",
            )
            return ApiTokenFile(path, generated)
        }

        /**
         * 解析令牌文件内容。
         *
         * 拒绝以下形态（**fail-closed**：宁可启动失败，也不要"少了一条令牌"却毫无察觉）：
         *   · 非空行缺字段 / 字段为空；来源不是 human|agent；用户 id 含空白；
         *   · 令牌重复（两条一样的令牌会让"来源"重新变得不可判定）；
         *   · 令牌过短（[MIN_TOKEN_LENGTH] 以下：短令牌可暴力枚举，
         *     而它的后果不是"读不到数据"，是**别人能冒充人**）。
         */
        fun parse(
            path: Path,
            text: String,
        ): List<ApiTokenEntry> {
            val entries = ArrayList<ApiTokenEntry>()
            text.lineSequence().forEachIndexed { i, raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
                val parts = line.split(Regex("\\s+"))
                if (parts.size !in 3..4) {
                    throw ApiTokenFileException(
                        "令牌文件 $path 第 ${i + 1} 行格式错：需要 <令牌> <用户 id> <来源> [<能力,能力>]，" +
                            "实际 ${parts.size} 个字段。⚠️ 行内容不回显（可能含令牌）。",
                    )
                }
                val (token, userId, sourceWire) = parts
                val hashed = parseHashed(token)
                if (hashed == null && token.length < MIN_TOKEN_LENGTH) {
                    throw ApiTokenFileException(
                        "令牌文件 $path 第 ${i + 1} 行的令牌过短（< $MIN_TOKEN_LENGTH 字符）：" +
                            "短令牌可被爆破，后果是别人能冒充人（来源与主体都会失真）。",
                    )
                }
                val source =
                    CallerSource.fromWire(sourceWire)
                        ?: throw ApiTokenFileException(
                            "令牌文件 $path 第 ${i + 1} 行的来源无法识别：只支持 " +
                                CallerSource.entries.joinToString("/") { it.wire } + "（来源不可猜、不兜底）。",
                        )
                // 第 4 列（可选）：声明的能力。⚠️ 缺省 = 来源上限（旧文件行为不变）；
                // 未知名字一律**启动失败**（fail-closed：拼错的能力名会静默不生效）。
                val declaredWire = parts.getOrNull(3)?.trim().orEmpty()
                val declared =
                    if (declaredWire.isEmpty()) {
                        null
                    } else {
                        declaredWire
                            .split(',', ' ')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .map { name ->
                                ApiCapability.fromWire(name) ?: throw ApiTokenFileException(
                                    "令牌文件 $path 第 ${i + 1} 行的能力名无法识别：" +
                                        "支持 ${ApiCapability.entries.joinToString("/") { it.wire }}。" +
                                        "⚠️ 未知能力名会让「收窄」静默不生效，故一律启动失败。",
                                )
                            }.toSet()
                    }
                val warn = Logs.logger("host.web.tokens")
                if (hashed != null) {
                    warn.debug("令牌文件里存的是摘要（推荐形态）：$path 第 ${i + 1} 行")
                } else {
                    warn.warn(
                        "⚠️ 令牌文件里存着明文令牌：$path 第 ${i + 1} 行。" +
                            "文件泄漏即令牌泄漏；建议改为 sha256:<hex>（本进程两种都认）。",
                    )
                }
                entries += entryOf(if (hashed == null) token else "", userId, source, declared, hashed)
            }
            if (entries.isEmpty()) {
                throw ApiTokenFileException("令牌文件 $path 里没有任何有效令牌（只有注释/空行）——API 会全部 401。")
            }
            val duplicated =
                entries
                    .map { String(it.token.revealForSessionUse()) }
                    .groupingBy { it }
                    .eachCount()
                    .filterValues { it > 1 }
                    .keys
            if (duplicated.isNotEmpty()) {
                throw ApiTokenFileException(
                    "令牌文件 $path 里有重复令牌（${duplicated.size} 条）：重复会让'来源'重新不可判定" +
                        "（同一令牌映射到两个身份）。",
                )
            }
            return entries
        }

        /** 生成一条随机令牌（base64url，无填充）。 */
        fun newToken(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(TOKEN_BYTES)
            random.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        /** `sha256:<64 hex>` ⇒ 摘要字节；否则 null（明文形态）。 */
        private fun parseHashed(token: String): ByteArray? {
            if (!token.startsWith("sha256:")) return null
            val hex = token.removePrefix("sha256:").trim()
            if (hex.length != 64 || !hex.all { it in "0123456789abcdefABCDEF" }) {
                throw ApiTokenFileException(
                    "令牌文件里的 sha256: 值形状不对（要 64 个十六进制字符）。⚠️ 行内容不回显。",
                )
            }
            return ByteArray(32) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        private fun entryOf(
            token: String,
            userId: String,
            source: CallerSource,
            declared: Set<ApiCapability>?,
            givenDigest: ByteArray? = null,
        ): ApiTokenEntry {
            val trimmedUser = userId.trim()
            if (trimmedUser.isEmpty() || trimmedUser.any { it.isWhitespace() }) {
                throw ApiTokenFileException("用户 id 不得为空或含空白：'$userId'（它进审计主体，必须可检索）")
            }
            // ★ effective = declared ∩ ceiling(source)：配置只能**收窄**，不能扩张。
            //   声明的多余能力被**静默降级**为上限（契约 §2.4：不报错，因为那是"更安全"的方向）。
            val ceiling = ApiCapability.ceilingOf(source)
            val effective = declared?.intersect(ceiling) ?: ceiling
            return ApiTokenEntry(Secret.of(token), trimmedUser, source, effective, givenDigest)
        }

        private fun writeNew(
            path: Path,
            entries: List<ApiTokenEntry>,
        ) {
            try {
                path.toAbsolutePath().parent?.let { Files.createDirectories(it) }
                val body =
                    buildString {
                        append(HEADER).append('\n')
                        // ⚠️ 先以 0600 **创建**，再写入内容：若先按默认权限创建再 chmod，
                        //    中间那一瞬令牌是可被同机其他用户读到的（TOCTOU）。
                        entries.forEach { e ->
                            append(String(e.token.revealForSessionUse()))
                                .append(' ')
                                .append(e.userId)
                                .append(' ')
                                .append(e.source.wire)
                                .append('\n')
                        }
                    }
                // ⚠️ 用 createFile(attrs) 而不是 writeString(..., attrs)：
                //    `Files.writeString` **没有**带 FileAttribute 的重载，而
                //    "先按默认权限创建、再 chmod"中间那一瞬令牌是可读的。
                Files.createFile(
                    path,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
                )
                Files.writeString(path, body, StandardCharsets.UTF_8, StandardOpenOption.WRITE)
            } catch (e: java.nio.file.FileAlreadyExistsException) {
                throw ApiTokenFileException(
                    "令牌文件 $path 刚被另一个进程创建：请重启，避免两个进程各持一套令牌。",
                    e,
                )
            } catch (e: Exception) {
                throw ApiTokenFileException(
                    "写入令牌文件失败：$path —— ${e.message}（若文件系统不支持 POSIX 权限，请显式配置一个支持的路径）",
                    e,
                )
            }
            // 双保险：某些文件系统/挂载点会忽略创建属性，故再显式设置一次并**核对**。
            try {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            } catch (e: UnsupportedOperationException) {
                // 非 POSIX 文件系统：无法用 0600 表达。⚠️ 此时**不静默**，WARN 说清后果。
                Logs.logger("host.web.tokens").warn(
                    "令牌文件所在的文件系统不支持 POSIX 权限（$path）：无法强制 0600。" +
                        "请把它放到权限受限的目录，或改用支持 POSIX 权限的路径。",
                )
            }
        }

        /**
         * 核对**既有**文件的权限（新建路径的保护只覆盖新建，见文件头）。
         *
         * 判据：只有 owner 的读/写是允许的；group/other 的任何一位 ⇒ 拒绝启动。
         * 非 POSIX（读不到权限位）⇒ 放行 + 告警（"查不到" ≠ "过宽"，见文件头）。
         */
        private fun checkPermissions(
            path: Path,
            log: Log,
        ) {
            TokenFilePermissions.requireOwnerOnly(path, TokenFilePermissions.readOrNull(path, log), log)
        }

        /** 登记令牌进脱敏器（第二道防线；第一道是根本不记）。 */
        private fun register(
            entries: List<ApiTokenEntry>,
            enabled: Boolean,
        ) {
            if (!enabled) return
            entries.forEach { Redactor.registerSecret(it.token) }
        }
    }
}

/**
 * 令牌文件的权限检查。
 *
 * ⚠️ 刻意做成"读权限"与"判权限"两个**纯函数**，而不是把 try/catch 埋在加载流程里：
 *    非 POSIX 平台（Windows）在 Linux 上无法真实构造，只能靠"把权限位读成 null"来覆盖那条分支 ——
 *    否则那段"优雅降级"的代码会**永远没有断言**，而"没有断言的分支"与"没写"没有区别。
 */
object TokenFilePermissions {
    /** owner 唯一允许的两个权限位（读令牌 + 重写令牌）。 */
    private val ALLOWED: Set<java.nio.file.attribute.PosixFilePermission> =
        setOf(
            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
        )

    /**
     * 读取 POSIX 权限位；**读不到返回 null**（非 POSIX 文件系统 / 平台不支持）。
     *
     * ⚠️ 用 `runCatching`（与仓库既有的 `setPosixFilePermissions` 处置一致）：
     *    "读不到权限位"是**平台差异**，不是安全事件 —— 因此它**不能**导致拒绝启动，
     *    但必须留下告警（否则运维会以为检查过了）。
     */
    fun readOrNull(
        path: Path,
        log: Log,
        kind: String = "令牌文件",
    ): Set<java.nio.file.attribute.PosixFilePermission>? =
        runCatching { Files.getPosixFilePermissions(path) }.getOrElse { e ->
            log.warn(
                "无法读取${kind}的权限位（$path）：${e::class.simpleName}: ${e.message}。" +
                    "⚠️ 这多半是非 POSIX 平台（如 Windows）或特殊挂载点：本次不因此拒绝启动，" +
                    "但请自行确认该文件只有本账号可读。",
            )
            null
        }

    /**
     * 权限必须"只有 owner 可读写"。
     *
     * @param perms `null` = 该平台读不到权限位 ⇒ 放行（已由 [readOrNull] 告警）
     * @throws ApiTokenFileException group/other 有任何权限位时**拒绝启动**
     */
    fun requireOwnerOnly(
        path: Path,
        perms: Set<java.nio.file.attribute.PosixFilePermission>?,
        log: Log,
        /**
         * 这个文件**是什么**（"令牌文件" / "凭据库文件" / "设备表文件"…）。
         *
         * ⚠️ 参数化是必须的（t76）：消息曾经一律写"**令牌文件**"，而它也被**凭据库**用着
         *    ⇒ 出错时运维被指向错误的处置对象（§9.2 的语境里"令牌"与"凭据"混用会误导处置）。
         */
        kind: String = "令牌文件",
        /** 该文件泄漏后的**实际危害**（按文件类型说清，别一律写"令牌"）。 */
        risk: String = "该文件里的令牌能冒充'人'调 API（审计的来源与主体都会失真）",
    ) {
        if (perms == null) return
        val tooOpen = perms.any { it !in ALLOWED }
        if (!tooOpen) return
        val mode = PosixFilePermissions.toString(perms)
        throw ApiTokenFileException(
            "$kind 权限过宽（$path = $mode）：group/other 可读 ⇒ 拒绝启动。" +
                "$risk，" +
                "而 §9.2 的立场是'不递刀' —— 静默容忍等于把整条立场放空。" +
                "修法：chmod 600 ${path.fileName}（只需要 owner 的读/写）。" +
                "⚠️ 新建路径已按 0600 创建，但那只保护新建：旧版本建的、" +
                "运维拷进来的、从备份还原的文件都要靠这道检查。",
        )
    }
}

/**
 * 令牌校验（**常量时间**）。
 *
 * ⚠️⚠️ 【两个刻意的实现选择】
 *
 * 1. **比较 SHA-256 摘要，而不是明文**：
 *    按明文逐字符比较时，`String.equals` 在第一个不同字符处就返回，
 *    于是"逐位试错"可以按响应时间把令牌一位位试出来（经典 timing oracle）。
 *    比较**定长**摘要让长度与内容都不进入时间（长度也不泄漏：摘要是固定 32 字节）。
 *    用 `MessageDigest.isEqual`（JDK 提供的常量时间比较）而不是 `contentEquals`。
 *
 * 2. **不早退**：命中的令牌在第几条，也不该从响应时间上看出来。
 *    故遍历**全部**条目、用"或"累积结果，最后才返回。
 *
 * ⚠️ 这两条**无法用断言钉住**（时间不是可靠的断言对象）——它们是**构造性质**，
 *    靠本注释与代码审查保证；对应的变异验证会说明"这条不适用"，
 *    而不是编一个能通过的红断言。诚实的做法是写清楚，而不是假装测过。
 */
class ApiTokenVerifier(
    entries: List<ApiTokenEntry>,
) {
    private val stored: List<Pair<ByteArray, AuthenticatedCaller>> =
        entries.map {
            // ⚠️ 必须把**求交后**的能力带过去：漏了这一步，令牌第 4 列的"收窄"就静默失效
            //    （默认值 = 上限，而默认值恰好是最宽的那个）。
            (it.givenDigest ?: digest(it.token)) to AuthenticatedCaller(it.userId, it.source, it.capabilities)
        }

    /** 校验通过返回调用方；否则 null（**不区分**"没这条令牌"与"令牌错"）。 */
    fun verify(presented: String?): AuthenticatedCaller? {
        if (presented.isNullOrEmpty()) return null
        val candidate = digest(Secret.of(presented))
        var matched: AuthenticatedCaller? = null
        for ((storedDigest, caller) in stored) {
            if (MessageDigest.isEqual(storedDigest, candidate)) {
                // ⚠️ 不 break：见类注释第 2 条。也**不覆盖**已有命中（重复令牌在加载期已被拒绝）。
                if (matched == null) matched = caller
            }
        }
        return matched
    }

    private fun digest(secret: Secret): ByteArray {
        val chars = secret.revealForSessionUse()
        val bytes = ByteArray(chars.size)
        for (i in chars.indices) bytes[i] = chars[i].code.toByte()
        chars.fill('\u0000')
        return MessageDigest.getInstance("SHA-256").digest(bytes).also {
            bytes.fill(0)
        }
    }
}

/** `Authorization` 头的解析结果（**三态**：缺席 / 格式错 / 出示了令牌）。 */
sealed interface PresentedToken {
    /** 头缺席——"没带令牌"。 */
    data object Missing : PresentedToken

    /** 头存在但不是 `Bearer <非空令牌>`——"格式错"。 */
    data object Malformed : PresentedToken

    /** 出示了令牌（**尚未校验**）。 */
    data class Present(
        val value: String,
    ) : PresentedToken

    companion object {
        /**
         * 解析 `Authorization` 头。
         *
         * ⚠️ 只接受 `Bearer`（RFC 6750）：Basic 会让"人/Agent 来源"退化成一个共享口令，
         *    而来源不可判定正是本笔要解决的问题。
         * ⚠️ 返回的三态**刻意分开**：审计要能回答"是没带、还是格式错、还是令牌不对"——
         *    三者对运维的提示完全不同（配错头 / 拼错方案 / 令牌不匹配）。
         */
        fun parse(header: String?): PresentedToken {
            if (header.isNullOrBlank()) return Missing
            val parts = header.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return Malformed
            val token = parts[1].trim()
            return if (token.isEmpty()) Malformed else Present(token)
        }
    }
}
