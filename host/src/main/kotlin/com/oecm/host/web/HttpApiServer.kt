/*
 * OECM — host
 * HTTP 服务实现 —— **本模块唯一引用 `com.sun.net.httpserver` 的文件**
 *
 * ============================================================================
 * 【换 ktor 时要动的文件：只有这一个（外加它的测试）】
 *
 * 依赖 HTTP 库类型的地方全部收在这里：
 *   · `HttpServer` / `HttpExchange` / `InetSocketAddress` 的构造与生命周期
 *   · 请求 → [WebRequest]、[WebResponse] → 响应的转换
 *   · 404/405/500 这些"协议层"决定
 * 而 [WebServer]（接缝）、[ApiTokenVerifier]（鉴权模型）、[ApiAccessAudit]（审计）
 * 都与 HTTP 库无关 —— 换实现时它们**一行不用改**，测试也大部分可复用
 * （host 的测试用**真实 HTTP 客户端**打真实端口，故只断言协议行为，不依赖实现细节）。
 *
 * ============================================================================
 * 【请求处理顺序 —— 顺序本身就是安全设计，不能调换】
 *
 *   1. 解析 `Authorization`（三态：缺席 / 格式错 / 出示令牌）
 *   2. **鉴权**（fail-closed）：未通过 ⇒ 立即 401 并落一条 rejected 审计
 *      ⚠️ 401 一律**先于**路由查找：若先查路由，未鉴权的探测者能从 404/405
 *         与 401 的差别里**枚举出存在哪些路径**；而"哪些路径存在"正是他下一步要的。
 *   3. 路由查找：未匹配 ⇒ 404；路径在但方法不符 ⇒ 405
 *   4. 执行 handler：抛异常 ⇒ 500，**响应体不含堆栈**（细节进日志与审计）
 *   5. 每次调用（含 401/404/405/500）**都落一条审计**
 *
 * ============================================================================
 * 【只监听回环 —— 且是"写死"的，不是"默认值"】
 *
 * `HttpServer.create(InetSocketAddress("127.0.0.1", port), …)` 里的地址是**常量**，
 * 不来自配置：本笔的 HTTP 面是给**本机的** DSH 插件用的，没有任何理由对外监听。
 * 一旦它监听到 `0.0.0.0`，一个持有令牌的 Agent 就能从网络上读取巡检报告，
 * 而"只监听本机"这个前提会静默失效（没人会去看 netstat）。故没有"监听地址"这个配置项。
 * ============================================================================
 */
package com.oecm.host.web

import com.oecm.host.security.Log
import com.oecm.host.security.Logs
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 基于 JDK 内置服务器的 [WebServer] 实现。
 *
 * @param requestedPort 请求的监听端口；`0` = 由 OS 分配（测试用）。
 *        ⚠️ 与 [port] 区分：`0` 是"请 OS 分配"，[port] 才是**实际**端口。
 * @param verifier 令牌校验器（来源由它在服务端判定）
 * @param audit HTTP 调用审计
 * @param maxInFlight 处理线程数上限（只读面，默认 4 足够；上限存在的意义是**有界**）
 */
class HttpApiServer(
    private val requestedPort: Int = DEFAULT_PORT,
    private val verifier: ApiTokenVerifier,
    private val audit: ApiAccessAudit,
    private val maxInFlight: Int = 4,
    private val log: Log = Logs.logger("host.web"),
) : WebServer {
    private data class RouteKey(
        val method: String,
        val path: String,
    )

    private val routes = LinkedHashMap<RouteKey, RouteEntry>()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var server: HttpServer? = null

    @Volatile
    private var executor: ExecutorService? = null

    override val port: Int
        get() = server?.address?.port ?: -1

    override val boundAddress: InetAddress?
        get() = server?.address?.address

    override fun registered(): List<RegisteredRoute> =
        routes.entries.map { (k, v) -> RegisteredRoute(k.method, k.path, v.policy.label()) }

    override fun register(
        method: String,
        path: String,
        policy: AccessPolicy,
        handler: WebHandler,
    ) {
        register(method, path, policy, MAX_BODY_BYTES, handler, explicitLimit = false)
    }

    override fun register(
        method: String,
        path: String,
        policy: AccessPolicy,
        maxBodyBytes: Int,
        handler: WebHandler,
    ) {
        register(method, path, policy, maxBodyBytes, handler, explicitLimit = true)
    }

    private fun register(
        method: String,
        path: String,
        policy: AccessPolicy,
        maxBodyBytes: Int,
        handler: WebHandler,
        explicitLimit: Boolean,
    ) {
        check(!started.get()) {
            "路由只能在 start() 之前注册：运行期改路由集合会让审计与鉴权判定的输入变得不可复现"
        }
        val normalizedMethod = method.trim().uppercase()
        require(HttpMethod.entries.any { it.name == normalizedMethod }) {
            "不支持的 HTTP 方法 '$method'（白名单：${HttpMethod.entries.joinToString("/") { it.name }}）—— " +
                "方法名写错会让路由永远匹配不上，症状却是 404，排查方向会完全错"
        }
        require(path.startsWith("/")) { "路由路径必须以 / 开头：'$path'" }
        require(!path.contains('?')) { "路由路径不得含查询串：'$path'（查询参数在 handler 里取）" }
        require(maxBodyBytes > 0) { "请求体上限必须为正数：$maxBodyBytes" }
        val key = RouteKey(normalizedMethod, path)
        check(routes.put(key, RouteEntry(policy, handler, maxBodyBytes, explicitLimit)) == null) {
            "路由重复注册：$normalizedMethod $path"
        }
    }

    override fun start(): Int {
        check(!started.getAndSet(true)) { "已启动过（start 只允许调用一次）" }
        val pool =
            Executors.newFixedThreadPool(maxInFlight) { r ->
                // ⚠️ daemon：忘记 close 的调用方不会把 JVM 挂住（测试里尤其重要——
                //    一个非 daemon 的池会让测试进程结束后仍然存活）。
                Thread(r, "oecm-web-api").apply { isDaemon = true }
            }
        val bound =
            try {
                // ⚠️ 回环地址是**常量**（见文件头）：没有"监听地址"配置项，也就没有配错的机会。
                val address: InetSocketAddress = InetSocketAddress(InetAddress.getByName(LOOPBACK), requestedPort)
                val created: HttpServer = HttpServer.create(address, BACKLOG)
                created
            } catch (e: IOException) {
                pool.shutdownNow()
                throw WebServerStartupException(
                    "HTTP 面无法绑定 $LOOPBACK:$requestedPort —— ${e.message}。" +
                        "⚠️ 端口被占用不会自动换端口：静默换端口会让运维按配置去连一个没人监听的端口，" +
                        "症状是'连接被拒'而真因无人得知。请释放端口或改 ${'$'}oecm.web.port。",
                    e,
                )
            }
        bound.createContext("/") { exchange -> handle(exchange) }
        bound.executor = pool
        bound.start()
        server = bound
        executor = pool
        log.info("HTTP 面已启动：http://$LOOPBACK:${bound.address.port}（仅回环；令牌鉴权；只读路由）")
        return bound.address.port
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // 先停服务端（不再收新请求），再关线程池。
        server?.stop(0)
        server = null
        executor?.shutdownNow()
        executor?.awaitTermination(2, TimeUnit.SECONDS)
        executor = null
        log.info("HTTP 面已停止")
    }

    // ========================================================================
    // 请求处理
    // ========================================================================
    //
    // ★★ 次序原则（t67）：**审计先落库、响应后发出**。
    //
    // 【为什么不能反过来】respond-then-audit 的窗口是**真实且不可修补**的：响应一发出
    //   就**无法收回**，而审计记录可能**永远缺失**（崩在两者之间 / 进程被 kill）
    //   ⇒ 调用方**已经拿到 500**，审计里却查不到这次尝试（§9.1「每一次尝试都留痕」不成立，
    //     而本仓的纪律是"失败也要留痕"——t53）。
    //   ⚠️ 这条窗口曾被当成"测试写得稳不稳"的问题（t66 的一条偶发）——
    //     它是**产品侧**的次序问题，测试侧的有界等待只会让它更难被发现。
    //
    // 【代价与边界】
    //   · 响应被"审计单次追加"延迟（内存单锁，微秒级；审计本就不是热点路径）。
    //   · `elapsedMs` 仍在**审计之前**算 ⇒ 它的语义不变（服务端处理耗时，不含审计时间）。
    //   · 审计失败 ⇒ 落到下面的兜底支 ⇒ 记 ERROR + 回 500：**绝不回一个自己记不下来的成功状态**。
    //   · 兜底支自己也要尽力补记（`recordFailure`），只有在审计本身坏掉时才只剩日志。
    //

    private fun handle(exchange: HttpExchange) {
        val startedAt = System.nanoTime()
        val method = exchange.requestMethod.uppercase()
        val path = exchange.requestURI.path ?: "/"
        var caller: AuthenticatedCaller? = null
        // ★ 这次尝试**是否已经留痕**（t67）：兜底支据此决定要不要补记，避免同一次调用记两条。
        var audited = false
        try {
            // ---- 1) 解析 Authorization（三态）----
            val presented = PresentedToken.parse(exchange.requestHeaders.getFirst(HEADER_AUTHORIZATION))

            // ---- 2) 鉴权（fail-closed）——**先于**路由查找，见文件头 ----
            if (presented !is PresentedToken.Present) {
                val reason = if (presented is PresentedToken.Missing) RejectReason.MISSING else RejectReason.MALFORMED
                val response =
                    WebResponse
                        .error(401, "unauthorized", "缺少或格式错误的 Bearer 令牌")
                        .copy(headers = mapOf(HEADER_WWW_AUTHENTICATE to "Bearer"))
                // ★★ 先审计、后 respond（见下方"次序"注释）——401 也是"一次尝试"，也必须留痕。
                audit.recordRejected(method, path, reason, elapsedMs(startedAt))
                audited = true
                respond(exchange, response)
                log.debug("HTTP 401：$method $path（$reason）") // ⚠️ 不记头内容
                return
            }
            val authenticated = verifier.verify(presented.value)
            if (authenticated == null) {
                val response =
                    WebResponse
                        .error(401, "unauthorized", "令牌无效")
                        .copy(headers = mapOf(HEADER_WWW_AUTHENTICATE to "Bearer"))
                audit.recordRejected(method, path, RejectReason.UNAUTHORIZED, elapsedMs(startedAt))
                audited = true
                respond(exchange, response)
                log.debug("HTTP 401：$method $path（${RejectReason.UNAUTHORIZED.wire}）")
                return
            }
            caller = authenticated

            // ---- 3) 路由查找 ----
            val entry = routes[RouteKey(method, path)]
            if (entry == null) {
                val status = if (routes.keys.any { it.path == path }) 405 else 404
                val response =
                    WebResponse.error(
                        status,
                        if (status == 405) "method_not_allowed" else "not_found",
                        if (status == 405) "该路径不支持 $method" else "没有这条路径",
                    )
                audit.recordAuthorized(authenticated, method, path, status, elapsedMs(startedAt))
                audited = true
                respond(exchange, response)
                return
            }

            // ---- 3.5) 访问策略（**先于读 body、先于 handler**）----
            //   ⚠️ 401 已经在上一步发生过 ⇒ 这里不存在"未认证先判权"。
            //   ⚠️ 用 head 版请求判定：策略只看 method/path/query/headers，
            //      不读 body —— 未授权的请求不该先把 body 读进内存。
            val head = requestHead(exchange, authenticated)
            val decision = entry.policy.check(authenticated, head)
            if (decision is AccessDecision.Deny) {
                // ⚠️ 403 的 body 必须带 `required` 与 `source`（契约 §5.4）：
                //    "缺哪个能力、你是什么来源"是这条拒绝**唯一可据以自救**的信息。
                //    只给一句 message 会让调用方只能猜（旧实现是每个 handler 自己拼的，
                //    现在统一在这里拼 —— 形状只有这样才不可能某个路由漏字段）。
                val response =
                    if (decision.required != null) {
                        WebResponse(
                            decision.status,
                            "{\"error\":" + WebResponse.quote(decision.code) +
                                ",\"message\":" + WebResponse.quote(decision.message) +
                                ",\"required\":" + WebResponse.quote(decision.required) +
                                ",\"source\":" + WebResponse.quote(authenticated.source.wire) + "}",
                        )
                    } else {
                        WebResponse.error(decision.status, decision.code, decision.message)
                    }
                audit.recordAuthorized(authenticated, method, path, response.status, elapsedMs(startedAt))
                audited = true
                respond(exchange, response)
                log.debug("HTTP ${response.status}：$method $path（${decision.code}）")
                return
            }

            // ---- 4) 执行 handler ----
            // ⚠️ 这里**只算响应**、不回：回响应必须排在审计**之后**（见下方"次序"注释）。
            val response =
                try {
                    entry.handler.handle(requestOf(exchange, authenticated, entry))
                } catch (e: RequestBodyTooLargeException) {
                    if (entry.explicitLimit) {
                        log.warn("HTTP 413：请求体超过该路由上限（limit=${entry.maxBodyBytes}，path=$path）")
                        WebResponse.error(413, "payload_too_large", "请求体超过上限 ${entry.maxBodyBytes} 字节")
                    } else {
                        // 默认路由保持历史语义：超限落在 handler 异常分支（500 + 审计留痕）。
                        log.error("HTTP handler 抛异常：$method $path（subject=${authenticated.subjectId}）", e)
                        WebResponse.error(500, "internal_error", "服务端处理失败（细节见服务端日志与审计）")
                    }
                } catch (e: Throwable) {
                    if (e is InterruptedException) Thread.currentThread().interrupt()
                    // ⚠️ 堆栈只进**服务端日志**（它会脱敏），响应体只给稳定 code。
                    log.error("HTTP handler 抛异常：$method $path（subject=${authenticated.subjectId}）", e)
                    WebResponse.error(500, "internal_error", "服务端处理失败（细节见服务端日志与审计）")
                }
            audit.recordAuthorized(authenticated, method, path, response.status, elapsedMs(startedAt))
            audited = true
            respond(exchange, response)
        } catch (e: Throwable) {
            // 兜底：连"回响应"都失败（客户端断了）、**或审计本身写不进去**时，
            // 不能让服务器线程带着异常退出。
            log.warn("HTTP 请求处理失败（$method $path）：${e::class.simpleName}: ${e.message}")
            if (!audited) {
                // ★ 兜底支**也**要留痕（t67 补上的一处缺口：这条路径此前**一条都不记**）：
                //    失败可能发生在"审计点"之前（令牌校验抛异常、路由表查询抛异常、respond 抛异常…）
                //    ⇒ 应答了 500 却零留痕，正是 §9.1 最不能接受的形态。
                //    ⚠️ 但审计自己坏掉时这里必然再抛 ⇒ 只能记日志：**不许静默**。
                runCatching { audit.recordFailure(caller, method, path, 500, elapsedMs(startedAt)) }
                    .onFailure { log.error("审计写入失败：这次调用只留在日志里（$method $path）", it) }
            }
            runCatching { respond(exchange, WebResponse.error(500, "internal_error", "服务端处理失败")) }
        } finally {
            exchange.close()
        }
    }

    /** 只含"判定需要"的部分（**不读 body**）：策略与 404 判定都用它。 */
    private fun requestHead(
        exchange: HttpExchange,
        caller: AuthenticatedCaller,
    ): WebRequest =
        WebRequest(
            method = exchange.requestMethod.uppercase(),
            path = exchange.requestURI.path ?: "/",
            query = parseQuery(exchange.requestURI.rawQuery),
            headers = exchange.requestHeaders.entries.associate { (k, v) -> k.lowercase() to (v.firstOrNull() ?: "") },
            body = "",
            caller = caller,
        )

    private data class RouteEntry(
        val policy: AccessPolicy,
        val handler: WebHandler,
        val maxBodyBytes: Int,
        /** true = 显式指定了上限（超限回 413）；false = 默认上限（沿用历史 500 语义）。 */
        val explicitLimit: Boolean,
    )

    private class RequestBodyTooLargeException(
        val limit: Int,
    ) : RuntimeException("request body exceeds $limit bytes")

    private fun requestOf(
        exchange: HttpExchange,
        caller: AuthenticatedCaller,
        entry: RouteEntry,
    ): WebRequest =
        WebRequest(
            method = exchange.requestMethod.uppercase(),
            path = exchange.requestURI.path ?: "/",
            query = parseQuery(exchange.requestURI.rawQuery),
            headers = exchange.requestHeaders.entries.associate { (k, v) -> k.lowercase() to (v.firstOrNull() ?: "") },
            body = readBody(exchange, caller, entry.maxBodyBytes),
            caller = caller,
        )

    /**
     * 读取请求体（带上限）。
     *
     * ⚠️ 本笔的路由都是只读 GET（无 body），但注册接口允许 POST —— 若不加上限，
     *    一个 `Content-Length` 很大的请求就能把内存吃掉。上限是**有界性**的体现，
     *    不是"以后再说"的优化。
     */
    private fun readBody(
        exchange: HttpExchange,
        caller: AuthenticatedCaller,
        maxBodyBytes: Int,
    ): String {
        if (exchange.requestMethod.equals("GET", true) || exchange.requestMethod.equals("HEAD", true)) return ""
        val bytes = exchange.requestBody.readNBytes(maxBodyBytes + 1)
        if (bytes.size > maxBodyBytes) {
            log.warn("HTTP 请求体超限（> $maxBodyBytes 字节）：subject=${caller.subjectId} path=${exchange.requestURI.path}")
            throw RequestBodyTooLargeException(maxBodyBytes)
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun respond(
        exchange: HttpExchange,
        response: WebResponse,
    ) {
        val bytes = response.body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set(HEADER_CONTENT_TYPE, response.contentType)
        response.headers.forEach { (k, v) -> exchange.responseHeaders.set(k, v) }
        // HEAD 不能带 body（RFC 9110），但 Content-Length 仍应反映实体长度。
        if (exchange.requestMethod.equals("HEAD", true)) {
            exchange.sendResponseHeaders(response.status, -1)
            return
        }
        exchange.sendResponseHeaders(response.status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val key = if (idx < 0) pair else pair.substring(0, idx)
            val value = if (idx < 0) "" else pair.substring(idx + 1)
            val decodedKey = urlDecode(key)
            // ⚠️ 重复键取**第一个**（而不是最后一个）：语义固定，避免"同名参数谁生效"成为隐患。
            out.putIfAbsent(decodedKey, urlDecode(value))
        }
        return out
    }

    private fun urlDecode(text: String): String =
        runCatching { URLDecoder.decode(text, StandardCharsets.UTF_8) }.getOrDefault(text)

    private fun elapsedMs(startedAt: Long): Long = (System.nanoTime() - startedAt) / 1_000_000

    companion object {
        /**
         * 默认端口。
         *
         * ⚠️ 选一个不常见的值（而不是 8080/8000）：本机可能已有别的开发服务，
         *    撞端口会让 OECM **启动失败**（这是刻意行为，见 [WebServerStartupException]），
         *    此时运维只需改一个配置项；但若默认值恰好是"另一个常用服务的端口"，
         *    这类失败会频繁到让人以为是 bug。
         */
        const val DEFAULT_PORT: Int = 17187

        /** ⚠️ **常量**（不来自配置）：本笔没有"监听地址"这个配置项，见文件头。 */
        const val LOOPBACK: String = "127.0.0.1"

        const val HEADER_AUTHORIZATION: String = "Authorization"
        const val HEADER_WWW_AUTHENTICATE: String = "WWW-Authenticate"
        const val HEADER_CONTENT_TYPE: String = "Content-Type"

        const val BACKLOG: Int = 16
        const val MAX_BODY_BYTES: Int = 64 * 1024
    }
}
