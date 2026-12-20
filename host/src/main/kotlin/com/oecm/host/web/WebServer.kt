/*
 * OECM — host
 * HTTP 面的**接缝**（§6.1 / R17）
 *
 * ============================================================================
 * 【为什么这里只有接口与数据类，没有一行 HTTP 实现】
 *
 * 本系统的 HTTP 面要能换实现（将来若 ktor 可用，只应替换**一个**文件），
 * 而"能不能换"取决于**谁依赖了 HTTP 库的类型**。故：
 *
 *   · 本文件：只定义 [WebServer] / [WebRequest] / [WebResponse] / [WebHandler]
 *              —— 不含任何 `com.sun.net.httpserver` 引用。
 *   · `HttpApiServer.kt`：**唯一**引用 JDK HTTP 服务器的文件。
 *   · `ApiTokens.kt` / `ApiAccessAudit.kt`：与 HTTP 库无关（鉴权模型与审计）。
 *
 * ⇒ 换 ktor 时要动的文件：**`HttpApiServer.kt` 一个**（外加它的测试）。
 *
 * ============================================================================
 * 【为什么用 JDK 自带的 `com.sun.net.httpserver`（对 §6.1 的偏离）】
 *
 * §6.1 原文写"ktor 或 Javalin"。但本项目的构建是**离线**的：
 *   · 实现侧核实：离线缓存里 ktor / javalin / netty / jetty / undertow 命中数**全是 0**；
 *   · 内网报告：**Maven Central 直连不通**，只能走公司代理兜底。
 * 引入 ktor 会让**内外网两边都要联网取包** —— 而这一步要的只是一个"能返回 JSON、
 * 带鉴权、只监听回环"的本地 HTTP 面。JDK 自带的 `jdk.httpserver` 模块零新依赖、
 * 已随 JDK 分发，故本笔选它，并把 HTTP 细节收在一个文件里（见上）。
 *
 * ⚠️ 这是**已知偏离**，已报 DOC-EXCHANGE；换 ktor 的成本被刻意压到最小。
 *
 * ============================================================================
 * 【这一层不做什么（边界，避免它长成第二个 app）】
 *
 *   · **不含任何业务路由** —— 路由由装配层注册（app 同时看得到 engine 与 host）。
 *     理由：host **不依赖 engine**，也就看不到 `InspectionReport`；
 *     而"巡检报告长什么样"是业务问题，不该由 host 决定。
 *   · **不判定业务语义**：鉴权、审计、错误处理是它的职责；
 *     "这个报告能不能给这个调用方"不是（本笔只开只读面，见下）。
 *   · **只开只读面**：本笔**不提供任何能触发设备写的路由**。
 *     用户已裁定"Agent 可写但每次单次审批"——那需要审批链，是另一笔的工作。
 *     在那之前，最安全的做法是**根本没有写路由可被注册错**。
 * ============================================================================
 */
package com.oecm.host.web

/**
 * 支持的 HTTP 方法（白名单）。
 *
 * ⚠️ 白名单而不是"任意字符串"：`register("GETT", ...)` 这类笔误会让路由永远匹配不上，
 *    而症状是"404"——排查方向完全错（会去查路径，而不是查方法名拼写）。
 */
enum class HttpMethod { GET, HEAD, POST, PUT, PATCH, DELETE }

/**
 * 一次已**通过鉴权**的请求。
 *
 * ⚠️ [caller] 由服务器在进入 handler **之前**填好：handler 拿到的调用方身份
 *    是**服务端判定**的结果，不是客户端声称的（见 [AuthenticatedCaller] 的说明）。
 */
data class WebRequest(
    val method: String,
    /** 已规范化的路径（不含查询串）。 */
    val path: String,
    /** 查询参数（已 URL 解码；重复键取**第一个**）。 */
    val query: Map<String, String> = emptyMap(),
    /** 请求头，键统一为**小写**（HTTP 头大小写不敏感，统一后调用点不必各自忽略大小写）。 */
    val headers: Map<String, String> = emptyMap(),
    /** 请求体（只读面用不到；保留是为了将来能加只读的 POST 查询）。 */
    val body: String = "",
    val caller: AuthenticatedCaller,
)

/** 一次响应。body 一律是**已经序列化好的**字符串（host 不引 JSON 库，序列化归调用方）。 */
data class WebResponse(
    val status: Int,
    val body: String = "",
    val contentType: String = JSON,
    val headers: Map<String, String> = emptyMap(),
) {
    companion object {
        const val JSON: String = "application/json; charset=utf-8"

        fun json(
            body: String,
            status: Int = 200,
        ): WebResponse = WebResponse(status, body)

        /**
         * 错误响应。
         *
         * ⚠️ 只给一个**稳定的机器可读 code**，不带异常消息/堆栈：
         *    错误信息里经常夹带内部路径、类名、甚至设备地址；
         *    而"为什么失败"应该去**审计与服务端日志**里看（那里有主体与来源）。
         */
        fun error(
            status: Int,
            code: String,
            message: String,
        ): WebResponse = json("""{"error":${quote(code)},"message":${quote(message)}}""", status)

        /**
         * 最小 JSON 字符串转义。
         *
         * ⚠️ 刻意 public：装配层（app）要序列化自己的业务对象（巡检报告），
         *    而"JSON 转义"是**唯一**不该各写一份的工具 —— 两份转义必然在
         *    某个字符（`\u2028`、控制字符）上分叉，而症状是"偶发 JSON 解析失败"。
         *    故这里保留为全项目唯一实现。
         */
        fun quote(s: String): String =
            buildString {
                append('"')
                for (c in s) {
                    when (c) {
                        '"' -> append("\\\"")
                        '\\' -> append("\\\\")
                        '\n' -> append("\\n")
                        '\r' -> append("\\r")
                        '\t' -> append("\\t")
                        else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
                    }
                }
                append('"')
            }
    }
}

/** 一条已注册的路由（[WebServer.registered] 的返回元素）。 */
data class RegisteredRoute(
    val method: String,
    val path: String,
    /** 该路由的访问策略标签（测试用：断言每条路由都**声明了**策略，而不是空/未设）。 */
    val policy: String = "",
)

/** 路由处理体。**同步**执行（JDK 服务器是线程模型；一次请求一个线程）。 */
fun interface WebHandler {
    fun handle(request: WebRequest): WebResponse
}

/**
 * 带鉴权的本地 HTTP 服务。
 *
 * 契约（实现必须满足，测试逐条钉住）：
 *  1. **只监听回环地址**（`127.0.0.1`）——**不得**监听 `0.0.0.0`；
 *  2. 端口可配（`0` = 让 OS 分配），**端口占用 ⇒ 启动期失败**（不静默降级）；
 *  3. **fail-closed**：无令牌 / 格式错 / 令牌错 ⇒ 401，**不得**进入路由；
 *  4. 未匹配路径 ⇒ 404；路径匹配但方法不符 ⇒ 405；
 *  5. handler 抛异常 ⇒ 500，**响应体不含堆栈**（细节进服务端日志与审计）；
 *  6. 每次调用落一条审计：**责任主体 + 执行来源 + 路径/动作**；
 *  7. 日志与审计里**不得回显令牌**。
 */
interface WebServer : AutoCloseable {
    /** 实际监听端口（`port = 0` 启动后由 OS 分配，这里给出真实值）；未启动时为 -1。 */
    val port: Int

    /**
     * 实际绑定的地址（未启动时为 null）。
     *
     * ⚠️ 暴露它是为了让"只监听回环"**可被断言**（而不是只断言"能连上"）：
     *    测试要能直接看到 `127.0.0.1`，否则"改成了 0.0.0.0"这种改动只会在
     *    部署后的 netstat 里被发现。类型是 `java.net.InetAddress`（不是 HTTP 库的类型），
     *    故接缝仍然与 HTTP 库无关。
     */
    val boundAddress: java.net.InetAddress?

    /**
     * 注册一条路由。
     *
     * ⚠️ 只允许在 [start] **之前**注册（装配期一次性接线）：
     *    允许运行期注册会让"路由集合"可变，而路由集合是审计与鉴权判定的输入。
     *
     * 注册一条路由**并声明它的访问策略**。
     *
     * ⚠️ 策略是**必填**的（旧的三参数重载已删除）：漏声明在编译期就过不去，
     *    而不是等到运行期"默认放行"。见 [AccessPolicy] 的说明。
     */
    fun register(
        method: String,
        path: String,
        policy: AccessPolicy,
        handler: WebHandler,
    )

    /**
     * 注册一条路由并显式指定请求体上限（字节）。
     *
     * 默认实现转发到四参数版本（忽略上限）——只有 HTTP 实现需要真正执行它；
     * 需要更大请求体的路由（如组网拓扑导入）用它显式声明自己的上限。
     */
    fun register(
        method: String,
        path: String,
        policy: AccessPolicy,
        maxBodyBytes: Int,
        handler: WebHandler,
    ) {
        register(method, path, policy, handler)
    }

    /**
     * **只读**地列出已注册的路由（方法 + 路径，注册顺序）。
     *
     * ⚠️ 存在的唯一理由是让"路由集合"这类**负命题**可被断言：
     *    契约 §7.2① 要钉住"非 GET **恰好五条**"——"没有第六条"是这个断言唯一在意的性质，
     *    而它必须从**真正装配出来的面**上读，不能靠读源码猜。
     * ⚠️ 它是**只读**的：不提供注册/注销入口（注册只允许在 [start] 之前，见上）。
     */
    fun registered(): List<RegisteredRoute>

    /** 绑定并开始服务。返回实际端口。 */
    fun start(): Int
}

/**
 * 启动失败（端口被占用、地址不可绑定……）。
 *
 * ⚠️ **刻意不是"降级到一个随机端口"**：静默换端口会让运维按配置去连一个
 *    没人监听的端口，症状是"连接被拒"，而真正的原因（端口冲突）无人得知。
 *    本系统的立场一贯是：宁可启动失败并说清原因，也不要带着错误配置继续跑。
 */
class WebServerStartupException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
