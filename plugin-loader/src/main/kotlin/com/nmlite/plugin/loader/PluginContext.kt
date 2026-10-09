/*
 * NMLite — plugin-loader
 * CoreContext 实现 + 配置命名空间隔离 + 审计主体化
 *
 * 每个已加载插件拿到**一个** [PluginContext]，它是插件与核心之间的唯一通道（§6.3）。
 * 本文件的正确性标准不是"能跑"，而是**能否拒绝掉插件不该拿到的东西**。
 *
 * ⚠️ 【三类受管资源全部经本类登记，没有旁路】
 *   §6.3 要求 CoreContext 暴露"受管 executor、受管 WatchService、受管会话"。
 *   本类把三者一律转发给 [ManagedResourceTable]，用**同一张表**登记归属。
 *   Lead 提醒过的那句"不要为每种资源各写一套回收逻辑"，在实现上就落在这里：
 *   [PluginContext] 是唯一的登记入口，回收逻辑只有 `ManagedResourceTable.releaseAll` 一处。
 *
 * ⚠️ 【本类不暴露、也拿不到裸资源】。插件手上只有 [ManagedExecutorImpl] /
 *   [ManagedWatchServiceImpl] / [ManagedSession] 这三个门面，其中没有任何
 *   `raw` 属性。这是 plugin-api 在类型上的约束，本实现只是不去破坏它——
 *   ⚠️ 具体地说：**不要把 `executor` / `watchService` 字段设成 internal 可达**，
 *      Kotlin 的 internal 在同一模块内可见，插件虽然不同 ClassLoader 但
 *      **同属一个 Gradle 模块**时（测试里就是）能直接访问，防线当场失效。
 *      故这里所有底层对象都是 `private`。
 *
 * ⚠️ 【审计主体化（§9.1 的延伸）】
 *   插件调用 `ctx.audit.append(...)` 时只描述"我做了什么"；"我是谁"由核心补，
 *   插件无法伪造。故本类交给插件的是 [ScopedAuditSink]：它在转发前把
 *   插件身份写进 detail，**并覆盖插件自己填的同名字段**（后者是关键，
 *   否则一个恶意/有 bug 的插件只要自己填 `subject` 就能顶掉核心写的）。
 *
 *   ⚠️ 这条正好呼应 task-5 里 host 模块的 Subject 设计：
 *      who 泛化为 User(id) / Plugin(pluginId, jobId) / System(jobId)。
 *      加载器这一侧能确定的只有 Plugin(pluginId)，jobId 则来自插件显式传入的用途描述。
 */
package com.nmlite.plugin.loader

import com.nmlite.plugin.AuditEvent
import com.nmlite.plugin.AuditSink
import com.nmlite.plugin.Capability
import com.nmlite.plugin.CapabilityRequirement
import com.nmlite.plugin.CoreContext
import com.nmlite.plugin.ManagedExecutor
import com.nmlite.plugin.ManagedSession
import com.nmlite.plugin.ManagedWatchService
import com.nmlite.plugin.PluginConfig
import com.nmlite.plugin.PluginDescriptor
import com.nmlite.southbound.model.DeviceRef

/** 审计 detail 里表示发起插件身份的键。核心写入，插件无法覆盖。 */
const val AUDIT_KEY_PLUGIN: String = "subject.plugin"

/** 审计 detail 里表示本次用途/作业的键（对应 host 侧 Subject.Plugin 的 jobId）。 */
const val AUDIT_KEY_JOB: String = "subject.jobId"

/** 审计 detail 里表示插件自行申报的动作来源（如 "onStart"）。 */
const val AUDIT_KEY_ORIGIN: String = "origin"

/**
 * 插件**不得**自行填写的键前缀与键名。
 *
 * ⚠️ 为什么要"剔除"而不只是"覆盖同名键"：插件提交的 detail 会原样落盘，
 *    一个试图伪造身份的插件完全可以填 `subject.pluginId`、`who`、`subject` 这类
 *    **近似但不同名**的键——覆盖 `subject.plugin` 对它毫无作用，
 *    而审计读者看到两行"主体"字段时无法判断哪个是核心写的。
 *    故：核心写入的键前缀（`subject.`）一律先清空再写，另加一张显式的近似键黑名单。
 */
private val RESERVED_AUDIT_KEYS: Set<String> = setOf("who", "subject", "plugin", "pluginId")

private const val RESERVED_AUDIT_PREFIX: String = "subject."

/**
 * 把一个插件提交的审计事件"主体化"。
 *
 * ⚠️ 独立成**纯函数**而不是内联在 [ScopedAuditSink] 里，是为了让它可被直接单测：
 *    "核心写的主体字段能否被插件覆盖"是本模块最容易写错、且错了也不报错的一条，
 *    用一个纯函数表达，就能用一条直白的断言钉死它。
 *
 * @param event 插件提交的事件。
 * @param pluginId 核心已知的插件身份。
 * @param origin 事件来源标记（如生命周期阶段），由加载器给出。
 * @return 主体字段已由核心写入的新事件（不修改入参）。
 */
fun subjectivizeAudit(event: AuditEvent, pluginId: String, origin: String? = null): AuditEvent {
    val detail = LinkedHashMap<String, String>()
    // 先剔除插件自填的伪主体字段，再写核心值——顺序不能反。
    event.detail.forEach { (k, v) ->
        if (k.startsWith(RESERVED_AUDIT_PREFIX) || k in RESERVED_AUDIT_KEYS) return@forEach
        detail[k] = v
    }
    detail[AUDIT_KEY_PLUGIN] = pluginId
    if (origin != null) detail[AUDIT_KEY_ORIGIN] = origin
    return event.copy(detail = detail)
}


/**
 * 交给某个插件的审计出口：只转发 + 钉死身份。
 *
 * ⚠️ 它**只实现 [AuditSink]**（只有 append）。插件拿不到 `snapshot()`，
 *    所以 §9.1 的"append-only"对插件是真的——不是靠文档叮嘱。
 */
internal class ScopedAuditSink(
    private val delegate: AuditSink,
    private val pluginId: String,
) : AuditSink {

    override fun append(event: AuditEvent) {
        delegate.append(subjectivizeAudit(event, pluginId))
    }
}

/**
 * 插件配置视图：按 `plugin.<id>.` 前缀隔离（§6.3 "插件配置用独立命名空间"）。
 *
 * ⚠️ 【隔离做在读取侧，且只有这一个实现点】
 *   若让每个模块各传一份"属于我的子 map"，隔离就会有 N 个实现点，漏一个就串号。
 *   这里统一从扁平全局 map 读取并加前缀，插件 A 用 [keyOf] 拿到的是
 *   `plugin.A.x`，读 `plugin.B.y` 必须先知道 B 的 id 且**显式拼前缀**——
 *   而 [get] 只接受**短键**，所以它连拼都拼不出来。
 *
 * ⚠️ 【为什么把前缀拼装收在 [keyOf] 里】：测试可以直接断言
 *    `ctx.config.get("x")` 读不到别人的 `plugin.other.x`，这条断言不依赖任何 mock。
 */
internal class NamespacedPluginConfig(
    private val source: PluginConfigSource,
    private val pluginId: String,
) : PluginConfig {

    private val prefix: String = "plugin.$pluginId."

    /** 短键 → 全局键。插件只能表达短键，故无法越界。 */
    internal fun keyOf(key: String): String = prefix + key

    override fun get(key: String): String? = source.raw()[keyOf(key)]

    override fun getOrDefault(key: String, default: String): String = get(key) ?: default

    override fun keys(): Set<String> {
        val p = prefix
        return source.raw().keys
            .filter { it.startsWith(p) }
            .map { it.substring(p.length) }
            .toSet()
    }
}

/**
 * 单个插件的 CoreContext 实现。
 *
 * @param descriptor 该插件的描述符（插件自己声明的，已通过校验）。
 * @param pluginId 插件 id —— 登记资源与写审计主体都用它。
 * @param registry 能力注册表（查询用；**注册发生在加载成功之后**，见 PluginLoader）。
 * @param table 受管资源登记表。
 * @param services 核心服务集合（审计/配置/会话）。
 * @param satisfiedRequires 该插件声明且**当前已满足**的依赖，用于 [requireCapability]。
 */
internal class PluginContext(
    override val descriptor: PluginDescriptor,
    private val pluginId: String,
    private val registry: CapabilityRegistry,
    private val table: ManagedResourceTable,
    private val services: CoreServices,
    @Volatile private var satisfiedRequires: Map<String, Capability> = emptyMap(),
) : CoreContext {

    override val config: PluginConfig = NamespacedPluginConfig(services.configSource, pluginId)

    override val audit: AuditSink = ScopedAuditSink(services.audit, pluginId)

    /**
     * ⚠️ 每个执行器**单独一个线程池**（而非共享池）是刻意的：
     *    共享池会让"回收这个插件的执行器"变成"回收所有人的执行器"。
     *    代价是线程数随插件数增长——但插件数是运维可控的小数字，
     *    而"卸载 A 影响了 B"是正确性问题，性质完全不同。
     */
    override fun newExecutor(name: String): ManagedExecutor {
        val exec = ManagedExecutorImpl(
            pluginId = pluginId,
            name = name,
            table = table,
            threadNamePrefix = "nmlite-plugin-$pluginId",
        )
        table.register(pluginId, ManagedExecutor.KIND, exec, leaf = false)
        return exec
    }

    override fun newWatchService(name: String): ManagedWatchService {
        val ws = ManagedWatchServiceImpl(pluginId, name, table)
        table.register(pluginId, ManagedWatchService.KIND, ws, leaf = false)
        return ws
    }

    /**
     * 取得受管会话。
     *
     * ⚠️ 会话按 **sessionId 租约**登记（见 ManagedResourceTable.sessionLeases），
     *    因为 §9.6 要求同一设备复用同一底层会话——于是多个插件可能拿到**同一对象**。
     *    若第一个卸载者直接关掉它，第二个插件手里的会话就死了，而它完全无辜。
     */
    override suspend fun acquireSession(dev: DeviceRef, purpose: String): ManagedSession {
        val session = services.sessionProvider.acquire(dev, purpose)
        table.acquireSessionLease(session.sessionId)
        table.register(pluginId, ManagedSession.KIND, session, leaf = false)
        // 申请会话本身也进审计：§9.1 的 who 要能看出"谁在打这台设备"。
        // ⚠️ 这里只记设备与用途，**不含凭据**（§9.2）。
        audit.append(
            AuditEvent(
                action = "session.acquire",
                result = "ok",
                detail = mapOf(
                    "device" to dev.opaqueId,
                    "purpose" to purpose,
                    "sessionId" to session.sessionId,
                ),
            ),
        )
        return session
    }

    override fun <T : Any> capabilities(capability: Class<T>): T? = registry.lookupByType(capability)

    override fun requireCapability(name: String): Capability? = satisfiedRequires[name]

    /** 加载器在依赖状态变化时刷新（如某提供方卸载后）。 */
    internal fun updateSatisfiedRequires(satisfied: Map<String, Capability>) {
        satisfiedRequires = satisfied
    }
}

/**
 * 计算某插件的 requires 中**当前已被满足**的那些。
 *
 * ⚠️ 返回 `name → 实际提供的 Capability`，而不是 Boolean 集合。
 *    因为插件经 `requireCapability(name)` 拿到的应当是**提供方的真实版本**，
 *    否则插件无法在日志里说明"我用的是 1.2.0 而不是 1.0.0"——
 *    而出问题时这一条信息往往就是分水岭。
 *
 * @param requires 插件声明的需求。
 * @param registry 当前注册表。
 * @return 满足的 `名 → 已提供的 Capability`。
 */
internal fun satisfiedRequires(
    requires: List<CapabilityRequirement>,
    registry: CapabilityRegistry,
): Map<String, Capability> = requires.mapNotNull { req ->
    val reg = registry.lookup(req.name) ?: return@mapNotNull null
    // ⚠️ 必须用 isSatisfiedBy（主版本语义）而不是"名字相同就算满足"。
    //    后者会让 requires cross-management@1.x 被 2.0.0 的提供方满足，
    //    而 §6.2 明说主版本变更意味着不兼容变更。
    if (req.isSatisfiedBy(reg.capability)) req.name to reg.capability else null
}.toMap()
