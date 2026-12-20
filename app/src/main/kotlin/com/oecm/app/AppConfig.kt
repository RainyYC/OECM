/*
 * OECM — app
 * 启动配置：从文件 / 环境读，装配期校验
 *
 * ============================================================================
 * 【为什么配置是"扁平键值 + 环境覆盖"，而不是又一个 YAML】
 *
 * §14.3 的 YAML 是**判据配置**（检查项/阈值/告警黑名单），它属于检查引擎，
 * 且解析器目前不在本仓（见 §5 优先级 3 的遗留）。启动层的配置是另一类东西：
 * 目录在哪、审计写哪、并发上限多少、白名单允许哪些网段。这类配置的特点是
 * "key 少、必须能被运维一眼看懂、必须能被环境变量覆盖（容器部署）"。
 *
 * 故这里用 `.properties`（JDK 自带解析，离线可用、零依赖）+ `OECM_*` 环境覆盖。
 * **不是**为了少写代码——而是不想让启动层依赖一个"将来会变"的 YAML 解析器。
 * ============================================================================
 * 【§9.2：凭据不进配置文件 —— 这条在这里是"可执行的"，不只是注释】
 *
 * 本加载器会**拒绝**任何看起来是凭据的配置键（password / secret / token / credential …），
 * 直接让进程起不来，并说明正确做法（环境变量 / 凭据库）。
 * 理由：写进配置文件的凭据会进 git、进备份、进镜像快照，
 * 而且每一份副本的生命周期都长于这次部署；"把口令临时写在配置里"从来不是临时的。
 * 让它在启动时**响亮地失败**，比在评审时靠人看要可靠得多。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.device.CredentialRef
import com.oecm.host.device.DeviceProfile
import com.oecm.host.device.FileDeviceTable
import com.oecm.host.security.FileCredentialVault
import com.oecm.session.SessionConfig
import com.oecm.session.SessionConfigLoader
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/** 配置错误：启动期即失败（不进入"带着错配置跑起来"的状态）。 */
class ConfigException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/*
 * ★ **§9.7 的纳管白名单已删除**（t74，用户裁定 P1 读法 A：**准入面就是设备表**）。
 *
 * ⚠️ 遗留的 `admission.*` 键**不再是配置**，而是**启动失败**（见 [AppConfigLoader] 的
 *    [ConfigException]）—— 静默忽略会让运维**以为还有一道闸**，而"配置里写着、实际不生效"
 *    是这类删除最危险的失效形态。要恢复启动，就**删掉那些键**（那正是这次要求的"知情"）。
 *
 * 删掉之后谁在约束"能打哪些设备"、以及**放弃了什么**，逐条见
 * `docs/Agent动态管理OXC-设计.md` §8（"A 挡 X 挡不住 Y，Y 由 B 挡"）与 §8.3（放弃清单）。
 */

/**
 * **插件会话**（经 [com.oecm.session.SessionArbiter] 的写通道）校验对端主机密钥用的锚。
 *
 * ★★ **它不是设备的信任锚**（t84 改名，原名 `oecm.device.hostKey.*`）。
 *   设备的锚**每台一份、存在设备表里**（必须 probe 确认过；`DeviceRecord.fingerprint`）——
 *   真机巡检（`check run` / `serve --check` / 触发 / 审批执行）走的是**那条**路，
 *   与本配置**无关**：`InspectionRunner` 用的策略来自 `DeviceRegistry.decide()`
 *   （即设备表里的指纹），不是这里的全局锚。
 *
 * 三种载体互斥（同时给两种 = 信任决定含糊，启动期直接拒绝）：
 *   - `oecm.session.hostKey.knownHosts=<path>` → [HostKeyPolicy.KnownHosts]（与 OpenSSH 一致，推荐）
 *   - `oecm.session.hostKey.fingerprints=SHA256:...,SHA256:...` → [HostKeyPolicy.Fingerprints]
 *   - `oecm.session.hostKey.tofu=<path>` → [HostKeyPolicy.TrustOnFirstUse]（首次信任并落盘）
 *
 * ⚠️ 三选一都**没有** = 插件会话**拒绝建连**并说明原因（fail-closed；不是"不校验"）。
 *    §9.2（最小权限账号）限制的是"认证后能干什么"，拦不住中间人——
 *    管理面把口令交给谁，只能靠对端身份校验回答；设备那条路由**设备表的锚**回答。
 */
data class HostKeyConfig(
    val knownHostsPath: String? = null,
    val fingerprints: List<String> = emptyList(),
    val tofuPath: String? = null,
) {
    val isConfigured: Boolean
        get() = knownHostsPath != null || fingerprints.isNotEmpty() || tofuPath != null

    fun policyOrNull(): HostKeyPolicy? =
        when {
            knownHostsPath != null ->
                HostKeyPolicy.KnownHosts(
                    java.nio.file.Path
                        .of(knownHostsPath),
                )
            fingerprints.isNotEmpty() -> HostKeyPolicy.Fingerprints(fingerprints.toSet())
            tofuPath != null ->
                HostKeyPolicy.TrustOnFirstUse(
                    java.nio.file.Path
                        .of(tofuPath),
                )
            else -> null
        }
}

/** demo 模式的参数（mock 设备 + 示例样本）。 */
data class DemoConfig(
    /** mock 设备监听端口：0 = 系统分配（默认，避免与真机/其它实例撞端口）。 */
    val port: Int = 0,
    val username: String = DEFAULT_USERNAME,
    val password: String = DEFAULT_PASSWORD,
    /** 样本目录覆盖（默认用 mock-device 的 `scenarios/sample/`）。 */
    val samplesDir: String? = null,
    /**
     * demo 时额外装载的插件 jar（可选）。
     *
     * ⚠️ 它不是"另一个插件目录"：装配仍会扫描 plugins/。指定它是为了让
     *    "拿一个刚构建出来的插件 jar 验一遍热插拔链路"不必先手工拷文件。
     */
    val pluginJar: String? = null,
) {
    /**
     * ⚠️ 口令**没有**配置键，且不加：本加载器会拒绝任何凭据类键（见文件头 §9.2）。
     *    mock 设备的口令是进程内测试常量（[DEFAULT_PASSWORD]），没有保护价值，
     *    也没有"运维需要改它"的场景；为它开一个例外只会削弱那条规则。
     */
    companion object {
        /**
         * ⚠️ 这两个常量是 **mock 设备**的账号口令，不是真机凭据：
         *    mock 设备跑在进程内、监听回路地址，它的口令没有保护价值。
         *    §9.2 的凭据防线针对的是真机（不进配置文件、只经环境/凭据库）。
         */
        const val DEFAULT_USERNAME: String = "mockuser"
        const val DEFAULT_PASSWORD: String = "mockpass"
    }
}

/**
 * 只读 HTTP 面的配置。
 *
 * @param enabled **默认关闭**：默认打开会让每次装配（含全部测试）都去占一个端口，
 *        而"端口被别的进程占了"会变成一个与本次改动无关的偶发失败。
 *        运维明确打开它（`serve` 场景），失败才与他有关。
 * @param port 监听端口（**只能是回环地址**，监听地址不是配置项 —— 见 host 的 `HttpApiServer`）。
 *        `0` = 由 OS 分配（测试用）。
 * @param authFile 令牌文件路径（0600；不存在则首次启动生成两条：人 / Agent）。
 *        ⚠️ 这里放的是**路径**，不是令牌本身（§9.2：凭据不落配置文件）。
 */
data class WebApiConfig(
    val enabled: Boolean = false,
    val port: Int = WebApiConfig.DEFAULT_PORT,
    val authFile: Path = Path.of(WebApiConfig.DEFAULT_AUTH_FILE),
) {
    companion object {
        /** 与 host 的 `HttpApiServer.DEFAULT_PORT` 同源（不是两处各写一个字面量）。 */
        val DEFAULT_PORT: Int = com.oecm.host.web.HttpApiServer.DEFAULT_PORT

        /** 默认令牌文件名（**相对工作目录**，与 `plugins/`、`app.properties` 同一约定）。 */
        const val DEFAULT_AUTH_FILE: String = "api-auth.tsv"
    }
}

/**
 * 日志级别（配置里的四档，取值与 `com.oecm.host.security.Level` 同名）。
 *
 * ⚠️ 单独一个枚举而不是直接用 host 的 [com.oecm.host.security.Level]：
 *    配置解析层的错误信息要能列出"合法取值"，而 host 那个枚举在 host 模块里
 *    （app 依赖它，但配置错误文案不该跟着模块实现走）。
 */
enum class LogLevel {
    ERROR,
    WARN,
    INFO,
    DEBUG,
    ;

    companion object {
        /** 解析；不认识 ⇒ null（调用方据此启动失败）。 */
        fun parse(raw: String): LogLevel? = entries.firstOrNull { it.name == raw.trim().uppercase() }
    }
}

/**
 * 生效配置（装配的唯一输入）。
 *
 * @param auditPath null = 内存审计（demo 与测试），非 null = append-only 落盘（生产）
 * @param sessionRaw `session.*` 原始键值，交给 [SessionConfigLoader] 解析
 * @param pluginRaw `plugin.<id>.<key>` 原始键值，作为插件配置源（命名空间由 loader 隔离）
 * @param source 诊断：本次配置来自哪些位置（打印在 `config show` 里）
 */
data class AppConfig(
    val pluginsDir: Path,
    val auditPath: Path?,
    val maxConcurrent: Int,
    val deviceCapacity: Int,
    /** 同一设备两次巡检触发之间的最短间隔（ms）。0 = 不限。见 [ConfigKeys.INSPECTION_MIN_INTERVAL_MS]。 */
    val inspectionMinIntervalMs: Long = 0,
    /**
     * 巡检**前置哨兵启动**开关（默认 **true** = 产品决定：触发巡检就先把哨兵光打一遍）。
     *
     * ⚠️ 这是**写操作**的开关，不是读：置 true 时一次巡检会多一组
     *    edit-config(candidate) + confirmed-commit + 一次轮询 get（见 `InspectionSentry`）。
     *    关掉它 ⇒ 行为与"没有这个功能"时**一字不差**（零额外 RPC）。
     * ⚠️ 只在"有历史快照 + 调用方具备 device.manage"时才真会写；否则记跳过原因，见 [ConfigKeys.SENTRY_START_ON_INSPECTION]。
     */
    val sentryStartOnInspection: Boolean = true,
    /**
     * **卡死**判据：哨兵落定阶段多久没有任何心跳就判卡死（毫秒，默认 **60000**）。
     *
     * 心跳 = 任一条 RPC 完成，或 `settled` 计数增加。
     * 依据（真机实测 2026-10-26）：272 个哨兵能力口**串行**检测、~1.2s/口
     * ⇒ 60s 内连**一个**口都没落定 = 约 50 个口的时间什么都没发生，只能是卡住。
     *
     * ⚠️ 巡检**没有总预算**：272 口要 4~6 分钟，任何"到点就停"的预算都会让进度条半路死掉。
     *    唯一判异常的标准是**心跳停了**。
     */
    val stallTimeoutSettleMs: Long = 60_000,
    /**
     * **卡死**判据：没有中间进度的阶段（components / links / topologies / alarms 各是一条 RPC）
     * 多久没有心跳就判卡死（毫秒，默认 **90000**）。
     *
     * 依据：真机 components 一条 RPC 约 5s（865KB 报文），但这些阶段**没有中间进度**，
     * 用 60s 会把"慢但正常"误判成卡死。取 90s 与单条 RPC 超时（60s）留出余量：
     * 一条真挂住的 RPC 会先被自己的 60s 超时带出**具体**原因（哪条 RPC、什么错），
     * 而不是被外层判成含糊的"卡死"。
     */
    val stallTimeoutRpcMs: Long = 90_000,
    /**
     * 日志级别（默认 [LogLevel.INFO]）。见 [ConfigKeys.LOG_LEVEL]。
     *
     * ⚠️ 它**真的生效**：启动时按它装后端（`Logs.installLevel`）。
     *    在此之前 `StderrLogBackend` 的 INFO 是写死的、`install` 从未被调用 ⇒ DEBUG 打不出来。
     */
    val logLevel: LogLevel = LogLevel.INFO,
    /**
     * 原始报文日志的**单条截断**上限（字节）。见 [ConfigKeys.LOG_RAW_MAX_BYTES]。
     *
     * **缺省 0 = 不截断**（产品裁决：决定权留给现场）。
     * ⚠️ 代价要写清：真机一次 `components` 应答约 **652KB**，DEBUG 级别下一轮 272 口的巡检
     *    可能产生**几十 MB** 日志 ⇒ DEBUG 是**排查时临时开**的级别，不是常开。
     * ⚠️ 只有 `oecm.log.level=DEBUG` 时有意义（非 DEBUG 时原始报文一条都不打）。
     */
    val logRawMaxBytes: Int = 0,
    /** 待批申请的有效期（ms）。见 [ConfigKeys.APPROVAL_PENDING_TTL_MS]。 */
    val approvalPendingTtlMs: Long = 300_000,
    /** 已批票的有效期（ms）。见 [ConfigKeys.APPROVAL_TICKET_TTL_MS]。 */
    val approvalTicketTtlMs: Long = 60_000,
    /**
     * **设备变更**申请的待批有效期（ms，默认 **30 分钟**；P6）。
     *
     * ⚠️ 与巡检那一档**刻意不同**：确认信任锚常要人走到机柜前核对指纹，
     *    把 5 分钟的窗口套上去，只会训练出"先把窗口调大"或"干脆手填指纹绕过"两种坏习惯。
     */
    val deviceApprovalPendingTtlMs: Long = 1_800_000,
    /** **设备变更**已批票的有效期（ms，默认 **10 分钟**；P6）。 */
    val deviceApprovalTicketTtlMs: Long = 600_000,
    val sessionRaw: Map<String, String>,
    val pluginRaw: Map<String, String>,
    val demo: DemoConfig,
    /**
     * **插件会话**（写通道）的对端主机密钥锚（null = 未配置 ⇒ 会话拒绝建连）。
     * ⚠️ 与设备无关：设备的锚在**设备表**里，每台一份（见 [HostKeyConfig] 的说明）。
     */
    val hostKey: HostKeyConfig,
    /**
     * 设备档案（`devices.<id>.*`，R13 定稿的布局）。空 = 没有任何纳管设备。
     * ⚠️ 凭据只有**引用**，口令本体不在这里（§9.2）。
     */
    val devices: List<DeviceProfile> = emptyList(),
    /** 数据库文件（null = 内存库，仅供无配置文件的纯内存用例）。 */
    val storeDb: Path?,
    /**
     * 动态设备表目录（`oecm-devices/<id>.properties`，0600；t74 切片①/②）。
     *
     * ★★ **设备只有一个来源**（t80）：[devices] 就是**动态设备表**里的全部设备。
     *   配置里的 `devices.<id>.*`（含 `.credential.*` / `.hostKey.*`）**已删除**：
     *   遗留键 ⇒ **启动失败**（与 §9.7 的 `admission.*` 同一条口径）。
     *   ⇒ 于是"两个真相来源"带来的一整族东西（合并规则 / 同 id 冲突检查 / `source` 字段 /
     *     `device_from_config` / "删了重启又回来"）**一起消失了**。
     *
     * ⚠️⚠️ **路径语义（t76 定死，与 [credentialsFile] 同一条规则）**：
     *   · 相对路径一律以**配置文件所在目录**为锚 ⇒ 从任何目录启动，只要配置文件相同，
     *     就指向**同一个目录**（"我读的是哪个"不再取决于 cwd，§9.2 的语境里那是安全问题）；
     *   · 没给值 ⇒ 默认值 = `<配置文件所在目录>/oecm-devices`（**不是** cwd 下的）；
     *   · **没有配置文件时相对路径/默认值一律响亮失败**（不许退回 cwd）。
     *   ⇒ 两个字段**故意没有默认值**：默认值若写成 `Path.of("...")` 就又变回"取决于站在哪"。
     */
    val devicesDir: Path,
    /**
     * 文件凭据库路径（0600 TSV，key=deviceId；t74 切片②）。
     *
     * ⚠️ **一句话判据（t76）**：**从任何目录启动，只要配置文件相同，就读同一个凭据库。**
     *   · 相对路径（含默认值 `<配置文件所在目录>/oecm-credentials.tsv`）以**配置文件目录**为锚；
     *   · 没有配置文件 ⇒ 相对路径/默认值**响亮失败**（`ConfigException` 告诉你怎么配）；
     *   · 绝对路径照用（部署时最省心）。
     * ⚠️ 这条不是"卫生问题"：默认值曾经是 `Path.of("oecm-credentials.tsv")`（相对 **cwd**）⇒
     *    （a）测试把库落在**模块目录**里（套件因此不幂等）、（b）`serve` 从哪个目录启动就读哪个库。
     */
    val credentialsFile: Path,
    /** §14 判据配置路径（null = 未配置 ⇒ `check run` 拒绝执行）。 */
    val checksConfigPath: Path? = null,
    /** 只读 HTTP 面（默认关闭；见 [WebApiConfig]）。 */
    val web: WebApiConfig = WebApiConfig(),
    val source: String,
) {
    /**
     * 真机路径的主机密钥策略。
     *
     * ⚠️⚠️ **未配置时返回 null，调用方必须拒绝连接**，不得退回"不校验"：
     *    传输层的默认值（`HostKeyPolicy.DEFAULT`）是严格的 known_hosts，
     *    但"默认"不是"配置过"——运维可能不知道这条链路需要信任锚。
     *    退回不校验会把 t12 刚修好的中间人缺口重新打开，且**没有任何征兆**。
     *
     * ⚠️ 为什么 app 不替运维选一个默认路径：信任锚是**运维的信任决定**
     *    （信任哪台设备、信到什么程度），不是实现细节。TOFU 是比"不校验"好得多的
     *    中间档，但它同样要运维显式选（见 [HostKeyConfig] 的说明）。
     *
     * 插件会话用的策略（null = 未配置 ⇒ 会话拒建）。
     *
     * ⚠️ **不要**拿它当"设备信任锚"用：设备那条路看**设备表**（t80/t84）。
     *    本方法名保留 `hostKeyPolicyOrNull` 是因为它读的就是 [hostKey] 这个字段。
     */
    fun hostKeyPolicyOrNull(): HostKeyPolicy? = hostKey.policyOrNull()

    /** 会话配置：解析失败即启动失败（错误在装配期暴露，不留到第一次连设备）。 */
    fun sessionConfig(): SessionConfig = SessionConfigLoader.from(sessionRaw)

    /** 待设备侧确认的会话项（§11 的 [待验] 项），启动时应当打印出来而不是静默使用。 */
    fun sessionPendingVerification(): List<String> =
        SessionConfigLoader.pendingVerification(sessionConfig()).map { "${it.key}=${it.value}（${it.note}）" }
}

/**
 * 配置键表 —— **唯一事实源**。
 *
 * ⚠️ 放在一个 object 里而不是散在各处字符串里的理由：拼错的 key 不会报错，
 *    它只会**静默失效**（用了默认值），而"我明明配了却不生效"是运维最难查的形态之一。
 */
object ConfigKeys {
    const val STORE_DB = "oecm.store.db"
    const val STORE_DB_DEFAULT = "oecm.db"

    const val PLUGINS_DIR = "oecm.plugins.dir"
    const val AUDIT_PATH = "oecm.audit.path"
    const val MAX_CONCURRENT = "oecm.scheduler.maxConcurrent"
    const val DEVICE_CAPACITY = "oecm.scheduler.deviceCapacity"

    /**
     * 同一设备**两次巡检触发**之间的最短间隔（毫秒）。0 = 不限（默认）。
     *
     * ⚠️ 与 [MAX_CONCURRENT] / [DEVICE_CAPACITY] 同一族：都是"别把设备打爆"的闸。
     *    区别在于它防的是**人为连点**（面板按两下），而单飞（同设备同时只跑一次）
     *    防的是"两次真的并发"。两者语义不同，故响应码也不同（409 vs 429）。
     */
    const val INSPECTION_MIN_INTERVAL_MS = "oecm.inspection.minIntervalMs"

    /**
     * 巡检前置的哨兵启动开关（默认 `true`）。
     *
     * ⚠️ 产品决定是"**开**"：哨兵光是巡检的前置动作（触发巡检 = 先把哨兵打一遍），
     *    否则 #9 读到的永远是上一轮的旧值。
     * ⚠️ 关掉才写得出来（`false`）：本键**没有**"auto/inherit"之类的第三态——
     *    猜语义的后果是"我配了却发现它按默认跑"。
     */
    const val SENTRY_START_ON_INSPECTION = "oecm.sentry.startOnInspection"

    /**
     * 日志级别：`ERROR|WARN|INFO|DEBUG`，默认 `INFO`。
     *
     * ⚠️ 非法值 ⇒ **启动失败**并列合法取值（不静默退回 INFO）：
     *    静默退回会让"我明明配了 DEBUG 却没有报文"变成查不出来的怪事。
     * ⚠️ DEBUG 只多出 **RPC 原始报文**与少量诊断行；MINA SSHD 的 slf4j 绑定是刻意的
     *    NOP（`StaticLoggerBinder`），**不会**因为开了 DEBUG 就开始刷日志。
     */
    const val LOG_LEVEL = "oecm.log.level"

    /**
     * 原始报文单条截断上限（字节），**缺省 0 = 不截断**。
     *
     * 真机 components 应答 ~652KB；DEBUG 下一轮 272 口的巡检日志可能到几十 MB。
     * ⇒ 想限制体积就配成一个正数（如 65536），日志里会写
     *   `…(原始 N 字节，已截断到 M)`，原始大小永远不丢。
     */
    const val LOG_RAW_MAX_BYTES = "oecm.log.raw.maxBytes"

    /**
     * **卡死**判据：哨兵落定阶段的心跳阈值（毫秒，缺省 60000）。
     *
     * 真机依据：~1.2s/口 ⇒ 60s 无任何口落定即异常。填 0/负数 ⇒ 启动失败（不猜）。
     * ⚠️ 这不是"总预算"：本仓**没有**巡检总时长上限。
     */
    const val INSPECTION_STALL_SETTLE_MS = "oecm.inspection.stallTimeoutSettleMs"

    /**
     * **卡死**判据：无中间进度阶段（单条 RPC）的心跳阈值（毫秒，缺省 90000）。
     *
     * 与单条 RPC 超时（60s）留出余量，避免两个判据抢跑、把原因说糊。填 0/负数 ⇒ 启动失败。
     */
    const val INSPECTION_STALL_RPC_MS = "oecm.inspection.stallTimeoutRpcMs"

    /** 插件目录的默认**名字**（相对配置文件目录；交付包里与 `app.properties` 同目录）。 */
    const val PLUGINS_DIR_DEFAULT = "plugins"

    /** 动态设备表目录（t74）。默认相对工作目录，与 `plugins/`、`api-auth.tsv` 同一约定。 */
    const val DEVICES_DIR = "oecm.devices.dir"

    /** 文件凭据库路径（t74，0600）。 */
    const val CREDENTIALS_FILE = "oecm.credentials.file"

    /**
     * **待批**申请的有效期（毫秒，默认 5 分钟）。
     *
     * ⚠️ 不给过期 = 一张**长期通行证**（契约 §3.5）：深夜发起、次日早上被"顺手"批准，
     *    那是**盲签**——申请表达的是"现在做这件事"，不是"以后随时可做"。
     */
    const val APPROVAL_PENDING_TTL_MS = "oecm.approval.pendingTtlMs"

    /**
     * **已批票**的有效期（毫秒，默认 60 秒）。
     *
     * ⚠️ 批准的语义是"**现在**可以做"；窗口越短，"票被别人捡去用"与
     *    "批准人心里的上下文早已过期"这两件事的概率越低（契约 §3.5）。
     */
    const val APPROVAL_TICKET_TTL_MS = "oecm.approval.ticketTtlMs"

    /** 设备变更申请的待批有效期（t74，P6：默认 30 分钟）。 */
    const val DEVICE_APPROVAL_PENDING_TTL_MS = "oecm.deviceApproval.pendingTtlMs"

    /** 设备变更已批票的有效期（t74，P6：默认 10 分钟）。 */
    const val DEVICE_APPROVAL_TICKET_TTL_MS = "oecm.deviceApproval.ticketTtlMs"

    /** 插件会话的锚（三选一互斥）。★ t84 从 `oecm.device.hostKey.*` 改名而来 —— 见下面的已删除前缀。 */
    const val HOSTKEY_KNOWN_HOSTS = "oecm.session.hostKey.knownHosts"
    const val HOSTKEY_FINGERPRINTS = "oecm.session.hostKey.fingerprints"
    const val HOSTKEY_TOFU = "oecm.session.hostKey.tofu"

    /**
     * ★ t84：**旧键名**（`oecm.device.hostKey.*`）—— 遗留 ⇒ **启动失败**。
     *
     * 为什么要响亮：旧名字让人以为"这是设备的信任锚"，而**设备根本不看它**
     * （真机巡检用设备表里的指纹）⇒ 运维写了它、以为给设备配了锚，实际没配。
     * 这与 `devices.*`（t80）是**同一种病**：**一个看起来在做事、其实不起作用的配置键**。
     */
    const val REMOVED_HOSTKEY_PREFIX = "oecm.device.hostKey."

    /** 旧**环境变量**名（同样响亮：见 [AppConfigLoader] 的检查）。 */
    val REMOVED_HOSTKEY_ENV: Set<String> =
        setOf(
            "OECM_HOSTKEY_KNOWN_HOSTS",
            "OECM_HOSTKEY_FINGERPRINTS",
            "OECM_HOSTKEY_TOFU",
        )

    /** §14 判据配置（YAML）的路径。**没有它就没法跑巡检**：判据只能来自配置。 */
    const val CHECKS_CONFIG = "oecm.checks.config"

    /** 设备档案前缀：`devices.<设备id>.<字段>`（**复数**：`device.` 已被 hostKey 占用）。 */
    const val DEVICE_PREFIX = "devices."

    /**
     * 只读 HTTP 面（§6.1 的 host 职责：配置/凭据/审计/HTTP/调度）。
     *
     * ⚠️ 三个键的命名都**刻意不含** token / secret / password / credential 字样：
     *    §9.2 的凭据键守卫（[AppConfigLoader] 的 CREDENTIAL_KEY）会拒掉含这些词的键，
     *    **而它是对的** —— 令牌不该出现在配置文件里（会进 git / 备份 / 镜像快照）。
     *    故这里只配"令牌文件在哪"（`authFile`），令牌本体在该文件里（0600）。
     */
    const val WEB_ENABLED = "oecm.web.enabled"
    const val WEB_PORT = "oecm.web.port"
    const val WEB_AUTH_FILE = "oecm.web.authFile"

    const val DEMO_PORT = "oecm.demo.port"
    const val DEMO_USERNAME = "oecm.demo.username"
    const val DEMO_SAMPLES_DIR = "oecm.demo.samplesDir"
    const val DEMO_PLUGIN_JAR = "oecm.demo.pluginJar"

    /** 插件配置前缀：`plugin.<插件 id>.<键>`（命名空间由 loader 的读侧隔离）。 */
    const val PLUGIN_PREFIX = "plugin."

    /** 会话配置前缀（键集合由 session 模块的 SessionConfigKeys 定义）。 */
    const val SESSION_PREFIX = "session."

    /**
     *
     * ⚠️ 它**不是**配置项，而是**拒绝启动的判据**：出现即报"该机制已删除"。
     */
    const val REMOVED_ADMISSION_PREFIX = "admission."

    /** 环境变量覆盖的映射（容器部署用；环境变量优先于文件）。 */
    val ENV: Map<String, String> =
        mapOf(
            PLUGINS_DIR to "OECM_PLUGINS_DIR",
            AUDIT_PATH to "OECM_AUDIT_PATH",
            MAX_CONCURRENT to "OECM_MAX_CONCURRENT",
            INSPECTION_MIN_INTERVAL_MS to "OECM_INSPECTION_MIN_INTERVAL_MS",
            SENTRY_START_ON_INSPECTION to "OECM_SENTRY_START_ON_INSPECTION",
            DEVICES_DIR to "OECM_DEVICES_DIR",
            CREDENTIALS_FILE to "OECM_CREDENTIALS_FILE",
            APPROVAL_PENDING_TTL_MS to "OECM_APPROVAL_PENDING_TTL_MS",
            APPROVAL_TICKET_TTL_MS to "OECM_APPROVAL_TICKET_TTL_MS",
            DEVICE_APPROVAL_PENDING_TTL_MS to "OECM_DEVICE_APPROVAL_PENDING_TTL_MS",
            DEVICE_APPROVAL_TICKET_TTL_MS to "OECM_DEVICE_APPROVAL_TICKET_TTL_MS",
            DEVICE_CAPACITY to "OECM_DEVICE_CAPACITY",
            HOSTKEY_KNOWN_HOSTS to "OECM_SESSION_HOSTKEY_KNOWN_HOSTS",
            HOSTKEY_FINGERPRINTS to "OECM_SESSION_HOSTKEY_FINGERPRINTS",
            HOSTKEY_TOFU to "OECM_SESSION_HOSTKEY_TOFU",
            CHECKS_CONFIG to "OECM_CHECKS_CONFIG",
            DEMO_PORT to "OECM_DEMO_PORT",
            DEMO_USERNAME to "OECM_DEMO_USERNAME",
            DEMO_SAMPLES_DIR to "OECM_DEMO_SAMPLES_DIR",
            DEMO_PLUGIN_JAR to "OECM_DEMO_PLUGIN_JAR",
            WEB_ENABLED to "OECM_WEB_ENABLED",
            WEB_PORT to "OECM_WEB_PORT",
            WEB_AUTH_FILE to "OECM_WEB_AUTH_FILE",
        )
}

/** 配置加载器。 */
object AppConfigLoader {
    /** 默认配置文件（存在则自动读取；不存在不是错误——环境变量足以完成装配）。 */
    const val DEFAULT_FILE: String = "app.properties"

    /** 凭据键的识别（§9.2）。刻意宽松：宁可误拒一个键，也不能漏放一个口令。 */
    private val CREDENTIAL_KEY =
        Regex(
            "(?i)(password|passwd|pwd|secret|token|credential|private[-_.]?key|api[-_.]?key)",
        )

    /**
     * 豁免：设备档案里**凭据引用**的两个键（R13 定稿的布局，见 [DeviceProfiles]）。
     *
     * ⚠️⚠️ 【为什么必须开这个口子】
     *    R13 定稿的键是 `devices.<id>.credential.storeKey` / `devices.<id>.credential.env`
     *    —— 它们**含 "credential" 字样**，会被上面那条正则整份拒绝，
     *    于是"按定稿布局写的配置"根本加载不了。这是两条规则打架，不是谁写错了。
     *
     * ⚠️ 口子开得**尽可能窄**：只认这两个精确形状，且它们的值是**引用**
     *    （凭据库的键名 / 环境变量的 host 段），不是口令。
     *    `devices.X.credential.password=...` 这类写法仍然被拒（正则照旧命中）。
     *
     * ★ 豁免（t74）：**凭据库的路径**。
     *
     * `oecm.credentials.file` 是"去哪取凭据"，不是凭据本身 —— 与 R13 的
     * `devices.<id>.credential.storeKey|env` 同一性质（引用而非内容）。
     * ⚠️ 豁免只开这一个键，且**值必须长得像路径**（见 [CREDENTIAL_PATH_VALUE]）：
     *    否则"往这个键里写口令"会成为绕过 §9.2 的新路径，而防线看起来还在。
     */
    private val CREDENTIAL_PATH_KEY = Regex("^oecm\\.credentials\\.file$")

    /**
     * 路径形状：允许字母数字与 `. _ - / \\ :`，**不允许空格与 `@ ! # $ % ^ & * ( ) + = ; ' "`**。
     * 口令天然会带后者中的某几个，故这条形状检查足以堵住"把口令当路径写进来"。
     */
    private val CREDENTIAL_PATH_VALUE = Regex("^[A-Za-z0-9_./\\\\:-]{1,255}$")

    private val CREDENTIAL_REFERENCE_KEY =
        Regex(
            "^devices\\.[^.\\s]+\\.credential\\.(storeKey|env)$",
        )

    /**
     * 豁免键的**值**必须是"引用标识符"形状。
     *
     * ⚠️⚠️ 【为什么光豁免键名不够——这道值校验是 §9.2 的最后一环】
     *    上面那条防线是**按键名**判的，而豁免说的是"这些**键名**可以"。
     *    于是一个误解了语义的运维可以写：
     *
     *        devices.PORT1.credential.storeKey=MyP@ssw0rd      # ← 口令直接落进配置文件
     *
     *    豁免就把它放进来了 —— **§9.2 被绕过，而防线看起来还在**。
     *    故豁免键的值必须长得像"引用"（凭据库的键名 / 环境变量的 host 段）：
     *    字母数字加 `.` `_` `-`，长度 ≤ 64。口令天然带 `@` `#` `!` `*` 之类，
     *    也不会只有这几种字符。
     *
     * ⚠️ 这是**硬拒绝**，不是警告：§9.2 是安全性质的要求（口令不落文档、
     *    不落配置文件）。警告的失效形态是"日志里报了一句，配置文件照旧生效"。
     *
     * ⚠️ 报错信息**不得回显该值**：那个值很可能就是口令本身，
     *    回显等于把它打进终端、日志、工单截图——防线就又漏了一遍。
     */
    private val REFERENCE_IDENTIFIER = Regex("^[A-Za-z0-9_.-]{1,64}$")

    /**
     * `credential.env` 的值是**设备地址**（用来派生环境变量名），故额外允许 `:`。
     *
     * ⚠️ 这不是放松，是避免一个**功能性误杀**：IPv6 地址形如 `fe80::1`，
     *    没有冒号就写不出来；而 [com.oecm.host.security.CredentialStore.fromEnvironment]
     *    的键派生里**明确**把 `:` 映射成 `_`（见其 envKey），说明该约定本就预期冒号。
     *    `storeKey` 是运维自取的标识符，不需要冒号，故仍按上面那条严格判。
     */
    private val REFERENCE_HOST = Regex("^[A-Za-z0-9_.:-]{1,64}$")

    /**
     * 读取配置。
     *
     * @param configPath `--config=` / `OECM_CONFIG` 指定的文件；null = 查找 [DEFAULT_FILE]
     * @param env 环境变量视图（注入以便测试）
     * @param propertiesText 直接给定配置文件内容（测试用；null = 走文件系统）
     */
    fun load(
        configPath: Path? = null,
        env: Map<String, String> = emptyMap(),
        propertiesText: String? = null,
        /**
         * **锚点目录**：仅在"内联配置（[propertiesText]）"时用来锚定相对路径。
         *
         * ⚠️ 它**不是** "cwd 的替代品"：不传 = **没有锚** ⇒ 任何相对路径（含默认值）都会
         *    **响亮失败**（见 [resolveAgainstAnchor]）。测试要锚点请传 `@TempDir`。
         * ⚠️ 生产路径不吃这个参数：有配置文件时锚点就是**配置文件所在目录**。
         */
        baseDir: Path? = null,
    ): AppConfig {
        val sources = ArrayList<String>()
        val props = Properties()

        val file: Path? =
            when {
                propertiesText != null -> null
                configPath != null -> configPath
                env["OECM_CONFIG"]?.isNotBlank() == true -> Path.of(env.getValue("OECM_CONFIG"))
                // ⚠️ 只查 baseDir（显式给的锚点）与 cwd 下的默认配置文件 —— 找不到就是"没有配置文件"，
                //    由锚点解析决定"相对路径要不要响亮失败"（见 resolveAgainstAnchor）。
                baseDir?.let { it.resolve(DEFAULT_FILE) }?.takeIf { Files.isRegularFile(it) } != null ->
                    baseDir!!.resolve(DEFAULT_FILE)
                Files.isRegularFile(Path.of(DEFAULT_FILE)) -> Path.of(DEFAULT_FILE)
                else -> null
            }

        when {
            propertiesText != null -> {
                props.load(propertiesText.byteInputStream(Charsets.UTF_8))
                sources += "内联（测试）"
            }
            file != null -> {
                if (!Files.isRegularFile(file)) {
                    throw ConfigException("配置文件不存在：${file.toAbsolutePath()}")
                }
                Files.newInputStream(file).use { props.load(it) }
                sources += "文件 ${file.toAbsolutePath()}"
            }
        }
        if (sources.isEmpty()) sources += "默认值"

        // ====================================================================
        // ★★ 路径锚点（t76）：相对路径一律以**配置文件所在目录**为锚
        //
        // 【为什么】默认值曾经是 `Path.of("oecm-credentials.tsv")` —— **相对 cwd** ⇒
        //   · 测试的 cwd 是模块目录 ⇒ 库落在 `app/`（套件不幂等，且**本地红 / CI 绿**）；
        //   · `serve` 从哪个目录启动就读哪个库 ⇒ "我读的是哪个库取决于我站在哪"，
        //     在 §9.2（凭据）的语境里这是**安全问题**，不只是卫生问题。
        // 【判据】从任何目录启动，只要配置文件相同，就读同一个库。
        // 【没有配置文件时】不退回 cwd —— **响亮失败**并说清怎么配（照 admission.* 的口径）。
        // ====================================================================
        val anchor: Path? =
            when {
                file != null -> file.toAbsolutePath().normalize().parent
                baseDir != null -> baseDir.toAbsolutePath().normalize()
                else -> null
            }

        fun resolveAgainstAnchor(
            key: String,
            value: String,
        ): Path {
            val candidate = Path.of(value)
            if (candidate.isAbsolute) return candidate.normalize()
            val base =
                anchor ?: throw ConfigException(
                    "配置项 $key 是相对路径（'$value'），而这次启动没有配置文件 ⇒ 无法确定它相对谁。" +
                        "⚠️ 用 cwd 当锚会让『我读的是哪个文件』取决于我站在哪个目录 —— " +
                        "在 §9.2（凭据）的语境里那是安全问题，不只是卫生问题。" +
                        "修：① 用 --config=<配置文件> 启动（它的目录就是锚点）；" +
                        "或 ② 把 $key 写成绝对路径。" +
                        "⚠️ 测试请传 baseDir=@TempDir（内联配置时的锚点），不要让它落在模块目录里。",
                )
            return base.resolve(candidate).normalize()
        }

        fun resolveDefault(
            key: String,
            defaultName: String,
        ): Path {
            val base =
                anchor ?: throw ConfigException(
                    "没有配置文件 ⇒ 无法确定 $key 的默认值（'$defaultName'）该放在哪。" +
                        "⚠️ 不退回 cwd：那会让『我读的是哪个库』取决于启动目录。" +
                        "修：① 用 --config=<配置文件> 启动（默认值就落在它旁边）；" +
                        "或 ② 显式配 $key=<绝对路径>。",
                )
            return base.resolve(defaultName).normalize()
        }

        // ---- ⚠️ 反斜杠转义陷阱（Windows）：值里出现控制字符 ⇒ 路径已被 Properties 吃坏 ----
        //
        // java.util.Properties.load 把 `\` 当【转义引导符】。以下全部是实测结果：
        //     C:\net\oecm\plugins  →  C:<LF>etoecmplugins（\n 已知 ⇒ 真换行；\o/\p 未知 ⇒ 反斜杠被静默丢掉）
        //     ⚠️ 示例路径是「按含哪个转义来挑」的（net 给 \n），**不**是按项目名挑的：
        //        项目改名会让「品牌名当路径片段」的示例**换一种转义**，从而不再触发本防线（真实踩过）。
        //     C:\temp\x          →  C:<TAB>empx          （\t 是已知转义）
        //     C:\Users\rainy     →  C:Users<CR>ainy      （\r 是已知转义）
        //     C:\data\x          →  C:datax              （未知转义 ⇒ 反斜杠被【静默丢掉】）
        //
        // 症状极隐蔽：运维在 app.properties 里写 Windows 路径 → 值被改坏 →
        // 插件目录找不到 → 报"0 个插件"而**没有任何错误**。
        //
        // 故把"值里含控制字符"直接当配置错误拒绝 —— 本应用没有任何一个配置值
        // 需要控制字符，所以这是个安全的不变量。
        //
        // ⚠️ 它只能抓住前三种（含已知转义的）。第四种（未知转义、纯丢反斜杠）
        //    无法与"运维真的就想要 C:datax"区分 —— 那条只能靠文档与"用正斜杠"的建议兜。
        val controlCharKeys =
            props.stringPropertyNames().filter { k ->
                props.getProperty(k)?.any { it.code < 0x20 } == true
            }
        if (controlCharKeys.isNotEmpty()) {
            throw ConfigException(
                "配置值里出现控制字符：$controlCharKeys —— 最可能是 Windows 路径的反斜杠" +
                    "被 properties 转义吃掉了。properties 格式里 \\ 是转义引导符：" +
                    "\\n/\\t/\\r 会变成真正的控制字符，未知转义（如 \\U、\\p）" +
                    "则静默丢掉反斜杠。两条出路：" +
                    "① 路径写【正斜杠】（Windows 同样接受）：C:/oecm/plugins；" +
                    "② 改用环境变量（不做转义处理）：OECM_PLUGINS_DIR=C:\\oecm\\plugins。",
            )
        }

        // ---- §9.2：凭据不得出现在配置文件里 ----
        val offenders =
            props.keys
                .map { it.toString() }
                .filter {
                    CREDENTIAL_KEY.containsMatchIn(it) &&
                        !CREDENTIAL_REFERENCE_KEY.matches(it) &&
                        !CREDENTIAL_PATH_KEY.matches(it)
                }
        if (offenders.isNotEmpty()) {
            throw ConfigException(
                "配置文件里出现凭据类键：$offenders —— §9.2 要求「凭据不落文档、不落配置文件」。" +
                    "请改为环境变量或凭据库注入（设备口令见 CredentialStore.fromEnvironment，" +
                    "命名约定 OECM_DEVICE_<HOST>_USERNAME/_PASSWORD）。" +
                    "把口令写进配置会让它进 git / 备份 / 镜像快照，而每一份副本都比这次部署活得久。",
            )
        }

        // ---- §9.2 的第二道：豁免键的**值**必须是引用，不能是口令 ----
        // ⚠️ 上面那道防线只判键名，豁免只说了"这些键名可以"——两者合起来仍留一个洞：
        //    把口令写进 credential.storeKey 的值里。故这里对豁免键的值再判一次形状。
        // 路径键的值也要过形状检查（同上：只判键名会留一个"往路径里写口令"的洞）。
        val badPaths =
            props.keys
                .map { it.toString() }
                .filter { CREDENTIAL_PATH_KEY.matches(it) }
                .filterNot { CREDENTIAL_PATH_VALUE.matches(props.getProperty(it).orEmpty().trim()) }
        if (badPaths.isNotEmpty()) {
            // ⚠️ 同样只报键名、不回显值。
            throw ConfigException(
                "凭据库路径键的值不像路径：${badPaths.sorted()}。" +
                    "这里要写的是「去哪取凭据」（0600 的文件路径），不是口令本身。" +
                    "⚠️ 报错刻意不回显值——它可能就是口令。",
            )
        }

        val badReferences =
            props.keys
                .map { it.toString() }
                .filter { CREDENTIAL_REFERENCE_KEY.matches(it) }
                .filterNot { key ->
                    val value = props.getProperty(key).orEmpty().trim()
                    if (key.endsWith(".credential.env")) {
                        REFERENCE_HOST.matches(value)
                    } else {
                        REFERENCE_IDENTIFIER.matches(value)
                    }
                }
        if (badReferences.isNotEmpty()) {
            // ⚠️ 只报键名，**不回显值**：那个值很可能就是口令本身。
            throw ConfigException(
                "设备档案里的凭据引用键出现了不像'引用'的值：${badReferences.sorted()}。" +
                    "这两个键（credential.storeKey / credential.env）要写的是去哪取凭据" +
                    "（凭据库的键名 / 设备的 IP），不是口令本身。" +
                    "值里出现标识符不允许的字符（@ ! 空格 / 等）通常意味着口令被直接写进了配置文件" +
                    " —— 那正是 §9.2 明令禁止的" +
                    "（会进 git / 备份 / 镜像快照，而每一份副本都比这次部署活得久）。" +
                    "正确做法：值写成标识符（字母数字 . _ -，≤64 字符，env 形式可用 IPv6 的 :），" +
                    "口令本身经环境变量或凭据库注入。" +
                    "⚠️ 报错刻意不回显值——它可能就是口令。",
            )
        }

        fun raw(key: String): String? {
            val envName = ConfigKeys.ENV[key]
            if (envName != null) {
                val v = env[envName]
                if (!v.isNullOrBlank()) {
                    sources += "环境 $envName"
                    return v
                }
            }
            return props.getProperty(key)?.takeIf { it.isNotBlank() }
        }

        // ⚠️ 同一类（t76）：插件目录 / 审计文件也是"读的是哪个"取决于站在哪。
        //    交付包里 `app.properties` 与 `plugins/`、`audit.jsonl` 同目录 ⇒ 锚定后行为不变，
        //    但从别处启动不再读错目录。
        val pluginsDir =
            raw(ConfigKeys.PLUGINS_DIR)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { resolveAgainstAnchor(ConfigKeys.PLUGINS_DIR, it) }
                ?: resolveDefault(ConfigKeys.PLUGINS_DIR, ConfigKeys.PLUGINS_DIR_DEFAULT)
        val auditRaw = raw(ConfigKeys.AUDIT_PATH)?.trim()
        val auditPath =
            when (auditRaw?.lowercase()) {
                null, "memory", "none" -> null
                else -> resolveAgainstAnchor(ConfigKeys.AUDIT_PATH, auditRaw)
            }
        val maxConcurrent = intOf(raw(ConfigKeys.MAX_CONCURRENT) ?: "4", ConfigKeys.MAX_CONCURRENT)
        val deviceCapacity = intOf(raw(ConfigKeys.DEVICE_CAPACITY) ?: "1", ConfigKeys.DEVICE_CAPACITY)
        val inspectionMinIntervalMs =
            longOf(
                raw(ConfigKeys.INSPECTION_MIN_INTERVAL_MS) ?: "0",
                ConfigKeys.INSPECTION_MIN_INTERVAL_MS,
            ).also {
                if (it < 0) {
                    throw ConfigException("${ConfigKeys.INSPECTION_MIN_INTERVAL_MS} 不得为负（原样收到：$it）")
                }
            }
        // ★ 巡检前置哨兵：默认 true（产品决定）。只接受 true/false——同 oecm.web.enabled 的理由：
        //   猜 yes/1/on 的语义，猜错的形态是"我明明配了却按默认跑"，而这是一条**写路径**。
        val sentryStartOnInspection =
            when (
                val text = raw(ConfigKeys.SENTRY_START_ON_INSPECTION)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ) {
                null, "true" -> true
                "false" -> false
                else -> throw ConfigException(
                    "${ConfigKeys.SENTRY_START_ON_INSPECTION} 只接受 true/false（原样收到：$text）——" +
                        "这是一条写路径（会往设备写 sentry-state=START），不能靠猜。",
                )
            }
        val logLevel =
            when (val raw = raw(ConfigKeys.LOG_LEVEL)?.trim()?.takeIf { it.isNotEmpty() }) {
                null -> LogLevel.INFO
                else ->
                    LogLevel.parse(raw) ?: throw ConfigException(
                        "${ConfigKeys.LOG_LEVEL} 只接受 ${LogLevel.entries.joinToString("|")}（原样收到：'$raw'）。" +
                            "⚠️ 不静默退回 INFO：那会让『我配了 DEBUG 却没有报文』变成查不出来的怪事。",
                    )
            }
        val logRawMaxBytes =
            longOf(
                raw(ConfigKeys.LOG_RAW_MAX_BYTES) ?: "0",
                ConfigKeys.LOG_RAW_MAX_BYTES,
            ).also {
                if (it < 0) {
                    throw ConfigException("${ConfigKeys.LOG_RAW_MAX_BYTES} 不得为负（0 = 不截断；原样收到：$it）")
                }
            }.toInt()
        val stallTimeoutSettleMs =
            positiveMillis(
                raw(ConfigKeys.INSPECTION_STALL_SETTLE_MS),
                ConfigKeys.INSPECTION_STALL_SETTLE_MS,
                "60000",
            )
        val stallTimeoutRpcMs =
            positiveMillis(
                raw(ConfigKeys.INSPECTION_STALL_RPC_MS),
                ConfigKeys.INSPECTION_STALL_RPC_MS,
                "90000",
            )
        val deviceApprovalPendingTtlMs =
            longOf(
                raw(ConfigKeys.DEVICE_APPROVAL_PENDING_TTL_MS) ?: "1800000",
                ConfigKeys.DEVICE_APPROVAL_PENDING_TTL_MS,
            )
        val deviceApprovalTicketTtlMs =
            longOf(
                raw(ConfigKeys.DEVICE_APPROVAL_TICKET_TTL_MS) ?: "600000",
                ConfigKeys.DEVICE_APPROVAL_TICKET_TTL_MS,
            )
        val approvalPendingTtlMs =
            longOf(
                raw(ConfigKeys.APPROVAL_PENDING_TTL_MS) ?: "300000",
                ConfigKeys.APPROVAL_PENDING_TTL_MS,
            ).also {
                if (it <= 0) {
                    throw ConfigException(
                        "${ConfigKeys.APPROVAL_PENDING_TTL_MS} 必须为正（原样收到：$it）——" +
                            "过期是审批链的必要组成：不给过期等于发长期通行证",
                    )
                }
            }
        val approvalTicketTtlMs =
            longOf(
                raw(ConfigKeys.APPROVAL_TICKET_TTL_MS) ?: "60000",
                ConfigKeys.APPROVAL_TICKET_TTL_MS,
            ).also {
                if (it <= 0) {
                    throw ConfigException("${ConfigKeys.APPROVAL_TICKET_TTL_MS} 必须为正（原样收到：$it）")
                }
            }
        if (maxConcurrent < 1) {
            throw ConfigException("有界并发上限必须 ≥ 1（${ConfigKeys.MAX_CONCURRENT}=$maxConcurrent）")
        }
        if (deviceCapacity < 1) {
            throw ConfigException(
                "每设备容量必须 ≥ 1（${ConfigKeys.DEVICE_CAPACITY}=$deviceCapacity）。" +
                    "默认 1 = §6.4 严格串行；加大容量需要设备侧确认读侧是否容忍并发（§11.3-C2）",
            )
        }

        val sessionRaw =
            props
                .stringPropertyNames()
                .filter { it.startsWith(ConfigKeys.SESSION_PREFIX) }
                .associateWith { props.getProperty(it) }
        val pluginRaw =
            props
                .stringPropertyNames()
                .filter { it.startsWith(ConfigKeys.PLUGIN_PREFIX) }
                .associateWith { props.getProperty(it) }

        val hostKey =
            HostKeyConfig(
                knownHostsPath = raw(ConfigKeys.HOSTKEY_KNOWN_HOSTS),
                fingerprints = csvOf(raw(ConfigKeys.HOSTKEY_FINGERPRINTS)),
                tofuPath = raw(ConfigKeys.HOSTKEY_TOFU),
            )
        val trustAnchors =
            listOfNotNull(
                hostKey.knownHostsPath?.let { "knownHosts=$it" },
                hostKey.fingerprints.takeIf { it.isNotEmpty() }?.let { "fingerprints=${it.size} 个" },
                hostKey.tofuPath?.let { "tofu=$it" },
            )
        if (trustAnchors.size > 1) {
            throw ConfigException(
                "对端主机密钥的信任锚给了多个（${trustAnchors.joinToString("；")}）：" +
                    "信任必须只有一个载体，否则一旦它们结论不同，没人说得清该信谁。" +
                    "请只保留一个（推荐 ${ConfigKeys.HOSTKEY_KNOWN_HOSTS}）。",
            )
        }

        // 设备档案解析要看到**全部**键（devices.* 与全局 hostKey 都要），
        // 故在这里摊平成 Map：`Properties` 的默认值层也已合并进来（stringPropertyNames 的语义）。
        val allProps: Map<String, String> = props.stringPropertyNames().associateWith { props.getProperty(it) }

        // ★★ §9.7 白名单已删除（t74）：遗留键**拒绝启动**，而不是静默忽略。
        val removedAdmissionKeys =
            props
                .stringPropertyNames()
                .filter { it.startsWith(ConfigKeys.REMOVED_ADMISSION_PREFIX) }
                .sorted()
        if (removedAdmissionKeys.isNotEmpty()) {
            throw ConfigException(
                "配置里有 ${removedAdmissionKeys.size} 个已删除机制的键（§9.7 纳管白名单，t74 已删除）：" +
                    "${removedAdmissionKeys.joinToString("、")}。" +
                    "⚠️ 准入面现在是「设备表」（配置里的 devices.* + 动态设备表）：把设备加进表就纳管。" +
                    "这两组键不再生效，故这里选择响亮失败而不是忽略——" +
                    "留着它们会让人以为还有一道闸。要启动，请删掉这些键（这正是一次知情的确认）。",
            )
        }

        // ★★ 设备配置键已删除（t80）：遗留 `devices.<id>.*` ⇒ **拒绝启动**。
        //   为什么与 `admission.*` 同一条口径（响亮、而非向后兼容地忽略）：
        //   · 这两者是"设备的**第二个来源**"，而静默忽略会让运维以为"我在配置里配的设备还在"——
        //     实际它不在设备表里、连不上、也不会出现在面板上（最坏的一类故障：**看起来配过了**）；
        //   · 报错本身就把**现在怎么加设备**讲清楚（见下），故升级成本只是一次知情的确认。
        val removedDeviceKeys =
            props
                .stringPropertyNames()
                .filter { it.startsWith(ConfigKeys.DEVICE_PREFIX) }
                .sorted()
        if (removedDeviceKeys.isNotEmpty()) {
            throw ConfigException(
                "配置里有 ${removedDeviceKeys.size} 个已删除机制的键（devices.<设备id>.<字段> 设备档案，t80 已删除）：" +
                    "${removedDeviceKeys.joinToString("、")}。" +
                    "⚠️ 设备现在只有一个来源：设备表（" + ConfigKeys.DEVICES_DIR + " 指向的目录，一台一个文件）。" +
                    "加设备只有一条路：POST /api/devices（面板的「加设备」或 CLI 走的是同一条）。" +
                    "设备表是持久的 ⇒ 加一次就一直在，删了就真的不回来。" +
                    "要启动，请把这些键从配置里删掉（这正是一次知情的确认）。",
            )
        }

        // ★★ 插件会话锚的**旧键名**（t84）：遗留 ⇒ 拒绝启动，并说清它到底管什么。
        val removedHostKeyKeys =
            props
                .stringPropertyNames()
                .filter { it.startsWith(ConfigKeys.REMOVED_HOSTKEY_PREFIX) }
                .sorted()
        val removedHostKeyEnv = env.keys.filter { it in ConfigKeys.REMOVED_HOSTKEY_ENV }.sorted()
        if (removedHostKeyKeys.isNotEmpty() || removedHostKeyEnv.isNotEmpty()) {
            throw ConfigException(
                "配置里出现已改名的插件会话锚键（t84）：" +
                    (removedHostKeyKeys + removedHostKeyEnv).joinToString("、") + "。" +
                    "⚠️ 这族键从来只管插件会话（写通道），不是设备的信任锚 —— " +
                    "设备的锚每台一份、存在设备表里（加设备后先 probe 指纹再确认），真机巡检看的是那一个。" +
                    "新名字是 " + ConfigKeys.HOSTKEY_KNOWN_HOSTS + " / " +
                    ConfigKeys.HOSTKEY_FINGERPRINTS + " / " + ConfigKeys.HOSTKEY_TOFU +
                    "（环境变量 " + ConfigKeys.ENV[ConfigKeys.HOSTKEY_KNOWN_HOSTS] +
                    " / " + ConfigKeys.ENV[ConfigKeys.HOSTKEY_FINGERPRINTS] +
                    " / " + ConfigKeys.ENV[ConfigKeys.HOSTKEY_TOFU] + "）。" +
                    "要启动，请把它们改名（这正是一次知情的确认）。",
            )
        }

        // ---- 动态设备表 + 文件凭据库（t74 切片①②）----
        val storeDb =
            raw(ConfigKeys.STORE_DB)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { resolveAgainstAnchor(ConfigKeys.STORE_DB, it) }
                ?: anchor?.resolve(ConfigKeys.STORE_DB_DEFAULT)?.normalize()
        val devicesDir =
            raw(ConfigKeys.DEVICES_DIR)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { resolveAgainstAnchor(ConfigKeys.DEVICES_DIR, it) }
                ?: resolveDefault(ConfigKeys.DEVICES_DIR, FileDeviceTable.DIR_DEFAULT)
        val credentialsFile =
            raw(ConfigKeys.CREDENTIALS_FILE)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { resolveAgainstAnchor(ConfigKeys.CREDENTIALS_FILE, it) }
                ?: resolveDefault(ConfigKeys.CREDENTIALS_FILE, FileCredentialVault.DEFAULT_FILE)
        // ★ 动态设备：一台一个文件（0600）。它的凭据引用是 `Store(<id>)`（key=deviceId），
        //   信任锚是"已确认的指纹"（**没有 TOFU 这一档**，P9）。
        val dynamic =
            FileDeviceTable.readOnly(devicesDir).list().map { d ->
                DeviceProfile(
                    id = d.id,
                    host = d.host,
                    port = d.port,
                    credential =
                        com.oecm.host.device.CredentialRef
                            .Store(d.id),
                    hostKey =
                        d.fingerprint
                            ?.takeIf { it.isNotBlank() }
                            ?.let {
                                com.oecm.southbound.transport.netconf.HostKeyPolicy
                                    .Fingerprints(setOf(it))
                            },
                )
            }
        // ★ 凭据库（0600）：加载进 CredentialStore，让 `CredentialRef.Store(id)` 取得到。
        //   ⚠️ 这是**启动期装配**的一部分（与令牌文件的加载同一性质），失败即启动失败。
        runCatching { FileCredentialVault.open(credentialsFile) }.getOrElse {
            throw ConfigException(
                it.message ?: "凭据库加载失败",
            )
        }

        val demo =
            DemoConfig(
                port = intOf(raw(ConfigKeys.DEMO_PORT) ?: "0", ConfigKeys.DEMO_PORT),
                username = raw(ConfigKeys.DEMO_USERNAME) ?: DemoConfig.DEFAULT_USERNAME,
                samplesDir = raw(ConfigKeys.DEMO_SAMPLES_DIR),
                pluginJar = raw(ConfigKeys.DEMO_PLUGIN_JAR),
            )

        return AppConfig(
            pluginsDir = pluginsDir,
            auditPath = auditPath,
            maxConcurrent = maxConcurrent,
            deviceCapacity = deviceCapacity,
            inspectionMinIntervalMs = inspectionMinIntervalMs,
            approvalPendingTtlMs = approvalPendingTtlMs,
            approvalTicketTtlMs = approvalTicketTtlMs,
            deviceApprovalPendingTtlMs = deviceApprovalPendingTtlMs,
            deviceApprovalTicketTtlMs = deviceApprovalTicketTtlMs,
            sessionRaw = sessionRaw,
            pluginRaw = pluginRaw,
            demo = demo,
            hostKey = hostKey,
            // 设备 = **设备表**（唯一来源，t80）。没有信任锚的 ⇒ hostKey=null ⇒ 建连被拒
            // （fail-closed + P9：动态设备**没有 TOFU 这一档**）。
            devices = dynamic,
            devicesDir = devicesDir,
            credentialsFile = credentialsFile,
            checksConfigPath =
                raw(ConfigKeys.CHECKS_CONFIG)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { resolveAgainstAnchor(ConfigKeys.CHECKS_CONFIG, it) },
            storeDb = storeDb,
            sentryStartOnInspection = sentryStartOnInspection,
            logLevel = logLevel,
            logRawMaxBytes = logRawMaxBytes,
            stallTimeoutSettleMs = stallTimeoutSettleMs,
            stallTimeoutRpcMs = stallTimeoutRpcMs,
            web =
                webOf(
                    enabledText = raw(ConfigKeys.WEB_ENABLED),
                    portText = raw(ConfigKeys.WEB_PORT),
                    authFilePath =
                        raw(ConfigKeys.WEB_AUTH_FILE)
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { resolveAgainstAnchor(ConfigKeys.WEB_AUTH_FILE, it) }
                            ?: resolveDefault(ConfigKeys.WEB_AUTH_FILE, WebApiConfig.DEFAULT_AUTH_FILE),
                ),
            source = sources.distinct().joinToString(" + "),
        )
    }

    /**
     * `oecm.web.*` → [WebApiConfig]。
     *
     * ⚠️ 端口范围在这里校验：`oecm.web.port=70000` 若被放过，会在**绑定那一刻**
     *    才失败（甚至表现为"启动失败"而看不出是配置写错）。配置期报错才说得清。
     * ⚠️ 布尔值只接受 true/false（不接受 1/0/yes）：配置解析不该猜语义，
     *    猜错的形态是"我明明配了 yes 却还是关闭"。
     */
    private fun webOf(
        enabledText: String?,
        portText: String?,
        authFilePath: Path,
    ): WebApiConfig {
        val enabledRaw = enabledText?.trim()?.takeIf { it.isNotEmpty() } ?: "false"
        val enabled =
            when (enabledRaw.lowercase()) {
                "true" -> true
                "false" -> false
                else -> throw ConfigException(
                    "${ConfigKeys.WEB_ENABLED} 只接受 true/false（原样收到：$enabledRaw）——" +
                        "不猜 yes/1/on 的语义：猜错会表现为'配了却不生效'。",
                )
            }
        val port =
            intOf(
                portText?.trim()?.takeIf { it.isNotEmpty() } ?: WebApiConfig.DEFAULT_PORT.toString(),
                ConfigKeys.WEB_PORT,
            )
        if (port !in 0..65535) {
            throw ConfigException("${ConfigKeys.WEB_PORT} 必须在 0..65535 之间（原样收到：$port）")
        }
        return WebApiConfig(enabled = enabled, port = port, authFile = authFilePath)
    }

    private fun intOf(
        text: String,
        key: String,
    ): Int = text.trim().toIntOrNull() ?: throw ConfigException("$key 需要一个整数（原样收到：$text）")

    private fun longOf(
        text: String,
        key: String,
    ): Long = text.trim().toLongOrNull() ?: throw ConfigException("$key 需要一个整数（原样收到：$text）")

    /**
     * 正整数毫秒配置（卡死阈值这类）。
     *
     * ⚠️ 0/负数一律**启动失败**，不夹成默认值：0 的效果是"立刻判卡死"，
     *    而夹成默认值会让"我配了 0 却按 60s 跑"变成查不出来的怪事。
     */
    private fun positiveMillis(
        rawValue: String?,
        key: String,
        default: String,
    ): Long {
        val value = longOf(rawValue ?: default, key)
        if (value <= 0) {
            throw ConfigException("$key 必须是正整数毫秒（原样收到：$value）——0 等于立刻判卡死，不猜。")
        }
        return value
    }

    private fun csvOf(text: String?): List<String> =
        text?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
}
