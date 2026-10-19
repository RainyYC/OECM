/*
 * OECM — app
 * 设备与凭据的管理端点（t74 切片①/②/⑤ 的**第一条竖线**）
 *
 * ============================================================================
 * 【本文件的端点（能力 → 路径）】
 *
 *   GET    /api/devices                     （device.read）   列设备（设备表 + 动态信息）
 *   POST   /api/devices                     （device.manage） 加设备（**独占创建**在 FileDeviceTable 里）
 *   DELETE /api/devices?id=<id>             （device.manage） 删设备（**连带删凭据**）
 *   POST   /api/devices/credentials         （device.credential.write） 写/覆盖凭据
 *   POST   /api/devices/credentials/test    （device.credential.write） 只验证凭据，不落库
 *   POST   /api/devices/trust/probe         （device.manage） 探指纹（**按 id**：设备必须已在表里）
 *   POST   /api/devices/trust/probe-host    （device.manage） 探指纹（**无设备**：host:port 直连，不碰设备表）
 *   POST   /api/devices/trust/confirm       （device.manage） 确认信任锚（必须回传界面看到的那个指纹）
 *   DELETE /api/devices/trust?id=<id>       （device.manage） 撤销信任（回到 PENDING_TRUST）
 *
 *  ★ 设备变更申请（`device-requests`，切片④）在 DeviceChangeRequestRoutes.kt。
 *
 * ============================================================================
 * 【口令的三条处置（其余两条在别的层）】
 *
 *  ① 只认**一个**入口：本文件的 `POST /api/devices/credentials`（设备变更申请那条在切片④）；
 *     ⇒ 另一条可能的"误投"路径是 `POST /api/devices`（有人把 password 混在加设备里）——
 *     本文件在那里**主动拒**（口令形状的键 ⇒ 400），而不是靠"设备表不认那个键"兜底。
 *  ② **不许进查询串**：口令只从 POST body 读（查询串会进日志/历史/Referer）。
 *  ③ **响应永不回显**：返回体只有 `{id,key,username_len,password_len,stored}` ——
 *     ★ 连 `username` 都不回显（它也是自由文本，而 UI 手上本来就有用户刚输入的值）。
 *
 * ============================================================================
 * 【审计（切片⑥ 的一部分）】四个事件各留痕、**失败也留痕**、**自由文本只记长度**：
 * `device.add` / `device.delete` / `device.credential.write`（`username_len`、`password_len`）。
 * ★ **口令的散列也不记**（短口令可爆破，且散列本身会变成"口令的指纹"）；指纹**可以**记。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.Actor
import com.oecm.host.audit.AuditRecord
import com.oecm.host.audit.Subject
import com.oecm.host.device.CredentialRef
import com.oecm.host.device.DeviceCreateResult
import com.oecm.host.device.DeviceTable
import com.oecm.host.device.FileDeviceTable
import com.oecm.host.security.CredentialFieldLint
import com.oecm.host.security.CredentialVault
import com.oecm.host.security.FileCredentialVault
import com.oecm.host.security.Secret
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.host.web.WebRequest
import com.oecm.host.web.WebResponse
import com.oecm.host.web.WebServer
import java.time.Clock
import java.time.Instant

/** 设备与凭据的管理端点。 */
object DeviceAdminRoutes {

    /** `GET` 列设备 / `POST` 加设备 / `DELETE` 删设备（id 走查询串）。 */
    const val PATH_DEVICES: String = "/api/devices"

    /** `POST` 写/覆盖凭据（先验证设备认证）。 */
    const val PATH_CREDENTIALS: String = "/api/devices/credentials"

    /** `POST` 只验证凭据，不持久化。 */
    const val PATH_CREDENTIAL_TEST: String = "/api/devices/credentials/test"

    /** `POST` 探指纹（**只握手，不认证、不改纳管状态**）。 */
    const val PATH_TRUST_PROBE: String = "/api/devices/trust/probe"

    /**
     * `POST` 探指纹，**不需要设备存在**（向导第一步用：还没建记录就先核对对端指纹）。
     *
     * ★ 与 [PATH_TRUST_PROBE] 的区别只有"从哪取 host/port"：那个查设备表，这个直接收报文。
     *   KEX 与失败口径是**同一份**（见 [DeviceTrust.probeHost]）。
     */
    const val PATH_TRUST_PROBE_HOST: String = "/api/devices/trust/probe-host"

    /** `POST` 确认信任锚（**必须回传界面看到的那个指纹**）。 */
    const val PATH_TRUST_CONFIRM: String = "/api/devices/trust/confirm"

    /** `DELETE` 撤销信任（回到 PENDING_TRUST）。 */
    const val PATH_TRUST: String = "/api/devices/trust"

    /** 查询参数：删除时指定设备（`{id}` 形态做不到，见 t65 §11.6）。 */
    const val QUERY_ID: String = "id"

    /** 路径清单（唯一事实来源：将来 `WebServer` 支持通配时只动这里）。 */
    val ROUTES: List<Pair<String, String>> = listOf(
        "GET" to PATH_DEVICES,
        "POST" to PATH_DEVICES,
        "DELETE" to PATH_DEVICES,
        "POST" to PATH_CREDENTIALS,
        "POST" to PATH_CREDENTIAL_TEST,
        "POST" to PATH_TRUST_PROBE,
        "POST" to PATH_TRUST_PROBE_HOST,
        "POST" to PATH_TRUST_CONFIRM,
        "DELETE" to PATH_TRUST,
    )

    internal fun register(
        server: WebServer,
        config: AppConfig,
        store: DeviceTable,
        credentials: CredentialVault,
        runtimeProvider: () -> AppRuntime,
        clock: Clock,
        catalog: () -> DeviceCatalog,
        /** ★ 由**装配处**注入（它带着"取指纹用的空信任库"这个机制）⇒ 没有默认值。 */
        trust: DeviceTrust,
        /** ★ 由**装配处**注入（它带着"这台设备已确认的锚"这个前提）⇒ 没有默认值。 */
        credentialValidator: CredentialValidator,
    ): WebServer {
        server.register("GET", PATH_DEVICES) { r -> list(r, config, catalog(), credentials) }
        server.register("POST", PATH_DEVICES) { r -> add(r, config, store, runtimeProvider, clock) }
        server.register("DELETE", PATH_DEVICES) { r -> delete(r, config, store, credentials, runtimeProvider, clock) }
        server.register("POST", PATH_CREDENTIALS) { r -> putCredential(r, config, store, credentials, runtimeProvider, clock, credentialValidator) }
        server.register("POST", PATH_CREDENTIAL_TEST) { r -> testCredential(r, store, runtimeProvider, clock, credentialValidator) }
        server.register("POST", PATH_TRUST_PROBE) { r -> probe(r, config, store, trust, runtimeProvider, clock) }
        server.register("POST", PATH_TRUST_PROBE_HOST) { r -> probeHost(r, trust, runtimeProvider, clock) }
        server.register("POST", PATH_TRUST_CONFIRM) { r -> confirm(r, config, store, trust, runtimeProvider, clock) }
        server.register("DELETE", PATH_TRUST) { r -> revoke(r, config, store, trust, runtimeProvider, clock) }
        return server
    }

    // ========================================================================
    // GET /api/devices
    // ========================================================================

    private fun list(
        request: WebRequest,
        config: AppConfig,
        catalog: DeviceCatalog,
        credentials: CredentialVault,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_READ)?.let { return it }
        // ★ 用**运行期目录**（配置 + 动态表）：只看 config.devices 会让刚加的设备不出现在列表里。
        val items = catalog.profiles().sortedBy { it.id }.map { p ->
            val dynamic = catalog.dynamicOf(p.id)
            InspectionTriggerRoutes.jsonObject(
                "id" to p.id,
                "host" to p.host,
                "port" to p.port.toString(),
                "trust" to if (p.hostKey == null) "PENDING_TRUST" else "CONFIRMED",
                // ★ 指纹是**公钥散列**（不是秘密）⇒ 可以显示、也可以进审计。
                "fingerprint" to (dynamic?.fingerprint ?: ""),
                // ★ "有没有凭据"要看**取得到吗**（文件库 + env/Vault 两条通路），
                //   而不是"文件库里有吗" —— 否则配置设备永远显示 MISSING，面板会误导人。
                "credential" to if (credentialResolvable(p.credential)) "PRESENT" else "MISSING",
                "createdBy" to (dynamic?.createdBy ?: "config"),
                "createdAt" to (dynamic?.createdAt?.toString() ?: ""),
            )
        }
        return WebResponse(
            200,
            // ⚠️ 数组必须**原样**嵌入（jsonObject 会把它转义成字符串 ⇒ 客户端拿到 "[…]" 字符串）
            body = InspectionTriggerRoutes.jsonRaw(
                "devices" to items.joinToString(",", "[", "]"),
                "count" to items.size.toString(),
            ),
        )
    }

    /**
     * "这台设备的凭据取得到吗" —— **按它的引用取，而不是按 id 猜**。
     *
     * ⚠️ 两条通路（§9.2）：`Store(key)` 走凭据库、`Env(host)` 走环境变量。
     *    只用 `CredentialStore.get(id)` 会让配置设备永远显示 MISSING（它的 key 是 storeKey），
     *    而"面板说没凭据、实际连得上"这种不一致会让人怀疑整套凭据链路。
     */
    private fun credentialResolvable(ref: CredentialRef): Boolean = when (ref) {
        is CredentialRef.Store -> com.oecm.host.security.CredentialStore.get(ref.storeKey) != null
        is CredentialRef.Env -> com.oecm.host.security.CredentialStore.get(ref.host) != null ||
            com.oecm.host.security.CredentialStore.fromEnvironment(ref.host) != null
    }

    // ========================================================================
    // POST /api/devices
    // ========================================================================

    private fun add(
        request: WebRequest,
        config: AppConfig,
        store: DeviceTable,
        runtimeProvider: () -> AppRuntime,
        clock: Clock,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_MANAGE)?.let { return it }
        val fields = parseBody(request) ?: return badBody()

        // ★ 口令形状的键出现在**非凭据**路由 ⇒ 拒（否则它有机会落进设备表文件）。
        CredentialFieldLint.firstOffendingBodyField(fields.keys)?.let {
            audit(runtimeProvider(), clock, request.caller, "device.add", "failed:bad_request", "device" to "")
            return WebResponse.error(
                400, "bad_request",
                "本路由不接受凭据字段（§9.2：口令只进 0600 凭据库，见 POST $PATH_CREDENTIALS）",
            )
        }

        val id = fields["id"]?.trim().orEmpty()
        val host = fields["host"]?.trim().orEmpty()
        val port = fields["port"]?.trim()?.toIntOrNull() ?: 830
        if (id.isEmpty() || host.isEmpty()) return badField("缺少 id 或 host")
        if (id.any { it.isISOControl() } || host.any { it.isISOControl() }) return badField("字段含控制字符")
        if (port !in 1..65535) return badField("port 必须在 1..65535")

        val res = try {
            store.create(
                id = id,
                host = host,
                port = port,
                // ⚠️ 手填指纹是允许的（P11），但它**比 probe 弱**（我们没亲眼见过对端）——
                //    这一点在文档/界面上标注；这里只把它如实落盘。
                fingerprint = fields["fingerprint"]?.trim()?.takeIf { it.isNotEmpty() },
                createdBy = request.caller.userId,
            )
        } catch (e: IllegalArgumentException) {
            return badField(e.message ?: "id 形状非法")
        }
        return when (res) {
            is DeviceCreateResult.Exists -> {
                audit(
                    runtimeProvider(), clock, request.caller, "device.add", "failed:device_exists",
                    "device" to id,
                )
                conflict(
                    "device_exists",
                    "该设备 id 已被占用（创建者 ${res.existing.createdBy}，时间 ${res.existing.createdAt}）",
                    "createdBy" to res.existing.createdBy,
                    "createdAt" to res.existing.createdAt.toString(),
                )
            }
            is DeviceCreateResult.Created -> {
                audit(runtimeProvider(), clock, request.caller, "device.add", "ok", "device" to id)
                WebResponse(
                    200,
                    body = InspectionTriggerRoutes.jsonObject(
                        "id" to res.device.id,
                        "state" to if (res.device.trustConfirmed) "CONFIRMED" else "PENDING_TRUST",
                        "host" to res.device.host,
                        "port" to res.device.port.toString(),
                        "createdAt" to res.device.createdAt.toString(),
                    ),
                )
            }
        }
    }

    // ========================================================================
    // DELETE /api/devices?id=
    // ========================================================================

    private fun delete(
        request: WebRequest,
        config: AppConfig,
        store: DeviceTable,
        credentials: CredentialVault,
        runtimeProvider: () -> AppRuntime,
        clock: Clock,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_MANAGE)?.let { return it }
        val id = request.query[QUERY_ID]?.trim().orEmpty()
        if (id.isEmpty()) return badField("缺少查询参数 $QUERY_ID")
        if (store.get(id) == null) {
            audit(runtimeProvider(), clock, request.caller, "device.delete", "failed:no_device", "device" to id)
            return noDevice()
        }
        store.delete(id)
        // ★ 删设备即删凭据（key=deviceId ⇒ 不可能共享 ⇒ 无孤儿、无连坐）。
        val credentialRemoved = credentials.remove(id)
        audit(
            runtimeProvider(), clock, request.caller, "device.delete", "ok",
            "device" to id,
            "credential_deleted" to credentialRemoved.toString(),
        )
        if (credentialRemoved) {
            audit(
                runtimeProvider(), clock, request.caller, "device.credential.delete", "ok",
                "device" to id, "key" to id,
            )
        }
        return WebResponse(
            200,
            body = InspectionTriggerRoutes.jsonObject(
                "id" to id,
                "deleted" to "true",
                "credentialRemaining" to "false",
            ),
        )
    }

    // ========================================================================
    // POST /api/devices/credentials
    // ========================================================================

    private fun putCredential(
        request: WebRequest,
        config: AppConfig,
        store: DeviceTable,
        credentials: CredentialVault,
        runtimeProvider: () -> AppRuntime,
        clock: Clock,
        validator: CredentialValidator,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_CREDENTIAL_WRITE)?.let { return it }
        val fields = parseBody(request) ?: return badBody()
        val id = fields["id"]?.trim().orEmpty()
        val username = fields["username"]?.trim().orEmpty()
        val password = fields["password"] ?: ""
        if (id.isEmpty() || username.isEmpty() || password.isEmpty()) {
            audit(runtimeProvider(), clock, request.caller, "device.credential.write", "failed:bad_request", "device" to id)
            return badField("缺少 id / username / password")
        }
        if (id.any { it.isISOControl() } || username.any { it.isISOControl() }) return badField("字段含控制字符")
        val device = store.get(id)
        if (device == null) {
            audit(runtimeProvider(), clock, request.caller, "device.credential.write", "failed:no_device", "device" to id)
            return noDevice()
        }
        // ★★ 先验证、后落库：**这份凭据必须现在就能用**（用户要求"测试成功可通才能继续"）。
        //    没有这一步时，字段非空就回 200 ⇒ 界面说"已写入"，而错误推迟到下次巡检才发作，
        //    那时现场的人会去查设备/网络/插件，唯独不会怀疑那次已经回 200 的写入。
        (validator.validate(device, username, password) as? ValidationResult.Failed)?.let {
            return validationFailed(runtimeProvider(), clock, request.caller, "device.credential.write", id, it.kind)
        }
        val overwrite = credentials.has(id)
        return try {
            credentials.put(id, username, Secret.of(password.toCharArray()))
            audit(
                runtimeProvider(), clock, request.caller, "device.credential.write", "ok",
                "device" to id,
                "key" to id,
                // ★ 只记长度：口令的原文与**散列**都不记（短口令可爆破，散列=口令的指纹）。
                "username_len" to username.length.toString(),
                "password_len" to password.length.toString(),
                "overwrite" to overwrite.toString(),
            )
            WebResponse(
                200,
                body = InspectionTriggerRoutes.jsonObject(
                    "id" to id,
                    "key" to id,
                    "username_len" to username.length.toString(),
                    "password_len" to password.length.toString(),
                    "stored" to "true",
                ),
            )
        } catch (e: IllegalArgumentException) {
            audit(runtimeProvider(), clock, request.caller, "device.credential.write", "failed:bad_request", "device" to id)
            badField(e.message ?: "字段非法")
        }
    }

    /**
     * `POST /api/devices/credentials/test` —— **只验证，不落库**。
     *
     * 与 [putCredential] 的区别只有"写不写库"：验证逻辑与失败分类**完全共用**
     * （否则向导里"测试通过"与写入时的判定会各自漂移，而症状是
     * "测试说能通、保存却失败"，最难查的一类不一致）。
     *
     * ⚠️ 它存在的理由不是"让前端少写一点"：向导要在**用户按下完成之前**告诉他行不行，
     *    而 `putCredential` 是"验证 + 写"的原子动作 —— 不能为了让前端试一次就先写进去。
     */
    private fun testCredential(
        request: WebRequest,
        store: DeviceTable,
        runtimeProvider: () -> AppRuntime,
        clock: Clock,
        validator: CredentialValidator,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_CREDENTIAL_WRITE)?.let { return it }
        val fields = parseBody(request) ?: return badBody()
        val id = fields["id"]?.trim().orEmpty()
        val username = fields["username"]?.trim().orEmpty()
        val password = fields["password"] ?: ""
        if (id.isEmpty() || username.isEmpty() || password.isEmpty()) {
            audit(runtimeProvider(), clock, request.caller, "device.credential.test", "failed:bad_request", "device" to id)
            return badField("缺少 id / username / password")
        }
        val device = store.get(id) ?: run {
            audit(runtimeProvider(), clock, request.caller, "device.credential.test", "failed:no_device", "device" to id)
            return noDevice()
        }
        (validator.validate(device, username, password) as? ValidationResult.Failed)?.let {
            return validationFailed(runtimeProvider(), clock, request.caller, "device.credential.test", id, it.kind)
        }
        // ★ 审计里**只有长度**：本接口拿到的口令比任何别的接口都更"半途"，
        //   但录进审计的东西与写入路径**一模一样**（原文与散列都不记）。
        audit(
            runtimeProvider(), clock, request.caller, "device.credential.test", "ok",
            "device" to id,
            "username_len" to username.length.toString(),
            "password_len" to password.length.toString(),
        )
        return WebResponse(
            200,
            body = InspectionTriggerRoutes.jsonObject(
                "id" to id,
                "tested" to "true",
                "stored" to "false",
                "username_len" to username.length.toString(),
                "password_len" to password.length.toString(),
            ),
        )
    }

    /**
     * 验证失败的**唯一出口**（两个路由共用）。
     *
     * ⚠️ 一律 **422**，不是 400/401：请求本身是合法的，是"这份凭据在这台设备上不成立" ——
     *    400 会说成"你报文写错了"，401 会说成"你（调用方）没权限"，两者都会把人指错方向。
     *
     * ⚠️ 响应体只带该类的**稳定 code** 与一句人话（异常消息与堆栈留在服务端）：
     *    分类信息必须在 code 上，否则界面只能显示无差别的"失败"，
     *    而"改口令"与"停手查中间人"是两个相反的动作。
     */
    private fun validationFailed(
        runtime: AppRuntime,
        clock: Clock,
        caller: AuthenticatedCaller,
        action: String,
        id: String,
        kind: ValidationResult.Kind,
    ): WebResponse {
        audit(runtime, clock, caller, action, "failed:${kind.code}", "device" to id, "kind" to kind.name)
        return WebResponse.error(422, kind.code, kind.message)
    }


    private fun probe(
        request: WebRequest,
        config: AppConfig,
        store: DeviceTable,
        trust: DeviceTrust,
        runtimeProvider: () -> AppRuntime,
        clock: Clock,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_MANAGE)?.let { return it }
        val fields = parseBody(request) ?: return badBody()
        val id = fields["id"]?.trim().orEmpty()
        if (id.isEmpty()) return badField("缺少 id")
        return when (val outcome = trust.probe(store, id)) {
            is ProbeOutcome.NotFound -> {
                audit(runtimeProvider(), clock, request.caller, "device.trust.probe", "failed:no_device", "device" to id)
                noDevice()
            }
            is ProbeOutcome.Unreachable -> {
                // ⚠️ **设备侧的问题**（连不上/KEX 失败）⇒ 502，不是 500（不是我们的 bug），且留痕。
                audit(
                    runtimeProvider(), clock, request.caller, "device.trust.probe", "failed:unreachable",
                    "device" to id, "reason" to outcome.reason,
                )
                // ⚠️ 客户端只给一句人话：异常链里有库名/类名（不该抛给对端）。
                //    完整原因进审计（运维查得到）。
                WebResponse(
                    502,
                    InspectionTriggerRoutes.jsonBody(
                        "probe_failed",
                        "取指纹失败：对端连不上或握手失败（细节见服务端日志与审计）",
                        "device" to id,
                    ),
                )
            }
            is ProbeOutcome.Ok -> {
                val p = outcome.presentation
                // ★ `trusted=false` **不是失败** —— 它正是"给人判断"的输入（P2 的裁决）。
                audit(
                    runtimeProvider(), clock, request.caller, "device.trust.probe",
                    if (p.trusted) "ok" else "ok:untrusted",
                    "device" to id,
                    // ★ 指纹是**公钥散列**（不是秘密）⇒ 可以进审计；不符时下面还要记两个。
                    "fingerprint" to p.fingerprint,
                    "trusted" to p.trusted.toString(),
                    "reason" to (p.reason ?: ""),
                )
                WebResponse(
                    200,
                    body = InspectionTriggerRoutes.jsonObject(
                        "id" to id,
                        "algorithm" to "SHA256",
                        "fingerprint" to p.fingerprint,
                        "short" to shortOf(p.fingerprint),
                        // ★ 把"策略接受了吗"如实交出去：false 是给人核对用的，不是错误。
                        "trusted" to p.trusted.toString(),
                        "reason" to (p.reason ?: ""),
                        "knownHostsLine" to (p.knownHostsLine ?: ""),
                    ),
                )
            }
        }
    }

    /**
     * `POST /api/devices/trust/probe-host` —— **无设备**探指纹（向导第一步）。
     *
     * ★ 它存在的理由（产品缺陷，不是"多一个接口"）：id 版 [probe] 必须先有设备记录
     *   ⇒ 向导一开始就得建一台 `PENDING_TRUST` 设备；用户中途放弃就留下一台幽灵设备。
     *   把创建推到**最后一步**，就必须能在"设备还不存在"时看指纹
     *   ⇒ 本路由只做 KEX，**不读、不写设备表**。
     *
     * ⚠️ 能力与 id 版**完全同一个**（`device.manage`）：它同样是对一台设备发起一次连接，
     *    不该因为"还没写进表"就降一档。
     *
     * ⚠️ 响应字段与 id 版**同形**（把 `id` 换成 `host`/`port`，其余一致），界面两侧共用一套渲染。
     *    失败口径也照抄 id 版：连不上/握手失败 ⇒ **502**（设备侧的问题，不是我们的 500），
     *    异常类名/消息只进审计，**不进响应**。
     */
    private fun probeHost(
        request: WebRequest,
        trust: DeviceTrust,
        runtimeProvider: () -> AppRuntime,
        clock: Clock,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_MANAGE)?.let { return it }
        val fields = parseBody(request) ?: return badBody()
        val host = fields["host"]?.trim().orEmpty()
        val rawPort = fields["port"]?.trim().orEmpty()
        val port = rawPort.toIntOrNull()
        if (host.isEmpty() || port == null || host.any { it.isISOControl() } || port !in 1..65535) {
            // ★ 失败也留痕（与 id 版一致）；此时设备还不存在，目标就记报文里的 host:port。
            audit(
                runtimeProvider(), clock, request.caller, "device.trust.probe_host", "failed:bad_request",
                "target" to "$host:$rawPort",
            )
            return badField(
                when {
                    host.isEmpty() -> "缺少 host"
                    rawPort.isEmpty() -> "缺少 port"
                    host.any { it.isISOControl() } -> "字段含控制字符"
                    else -> "port 必须是数字且在 1..65535"
                },
            )
        }
        val target = "$host:$port"
        return when (val outcome = trust.probeHost(host, port)) {
            is ProbeOutcome.NotFound -> {
                // ⚠️ 本路由不查设备表 ⇒ 走不到这一支（sealed 类型要求穷尽，不是兜底）。
                noDevice()
            }
            is ProbeOutcome.Unreachable -> {
                // ⚠️ 与 id 版同口径：**设备侧的问题** ⇒ 502；完整原因只进审计（运维查得到）。
                audit(
                    runtimeProvider(), clock, request.caller, "device.trust.probe_host", "failed:unreachable",
                    "target" to target, "reason" to outcome.reason,
                )
                WebResponse(
                    502,
                    InspectionTriggerRoutes.jsonBody(
                        "probe_failed",
                        "取指纹失败：对端连不上或握手失败（细节见服务端日志与审计）",
                        "target" to target,
                    ),
                )
            }
            is ProbeOutcome.Ok -> {
                val p = outcome.presentation
                // ★ 没有锚可比 ⇒ `trusted=false` 是常态；它**不是失败**（正是给人判断的输入）。
                audit(
                    runtimeProvider(), clock, request.caller, "device.trust.probe_host",
                    if (p.trusted) "ok" else "ok:untrusted",
                    "target" to target,
                    // ★ 指纹是**公钥散列**（不是秘密）⇒ 可以进审计。
                    "fingerprint" to p.fingerprint,
                    "trusted" to p.trusted.toString(),
                    "reason" to (p.reason ?: ""),
                )
                WebResponse(
                    200,
                    body = InspectionTriggerRoutes.jsonObject(
                        // ⚠️ 没有 id（设备还不存在）：目标的标识就是报文的 host:port，
                        //    与审计里的 `target` 是同一串。
                        "host" to host,
                        "port" to port.toString(),
                        "algorithm" to "SHA256",
                        "fingerprint" to p.fingerprint,
                        "short" to shortOf(p.fingerprint),
                        "trusted" to p.trusted.toString(),
                        "reason" to (p.reason ?: ""),
                        "knownHostsLine" to (p.knownHostsLine ?: ""),
                    ),
                )
            }
        }
    }

    private fun confirm(
        request: WebRequest,
        config: AppConfig,
        store: DeviceTable,
        trust: DeviceTrust,
        runtimeProvider: () -> AppRuntime,
        clock: Clock,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_MANAGE)?.let { return it }
        val fields = parseBody(request) ?: return badBody()
        val id = fields["id"]?.trim().orEmpty()
        val fingerprint = fields["fingerprint"]?.trim().orEmpty()
        // ★ 手填指纹（P11）是**显式**声明：它能用，但审计里会标 source=manual（比 probe 弱）。
        val manual = fields["manual"]?.trim()?.lowercase() == "true"
        if (id.isEmpty() || fingerprint.isEmpty()) return badField("缺少 id 或 fingerprint")
        return when (val outcome = trust.confirm(store, id, fingerprint, manual)) {
            is ConfirmOutcome.NotFound -> {
                audit(runtimeProvider(), clock, request.caller, "device.trust.confirm", "failed:no_device", "device" to id)
                noDevice()
            }
            is ConfirmOutcome.FingerprintMismatch -> {
                audit(
                    runtimeProvider(), clock, request.caller, "device.trust.confirm", "failed:fingerprint_mismatch",
                    "device" to id, "seen" to outcome.probed, "echoed" to outcome.echoed,
                )
                conflict(
                    "fingerprint_mismatch",
                    "回传的指纹与刚探到的那个不一致（先 probe 再确认，回传界面展示的那一个）",
                    "seen" to outcome.probed, "echoed" to outcome.echoed,
                )
            }
            is ConfirmOutcome.HostKeyMismatch -> {
                // ★★ 与已确认的锚不同 ⇒ **不写**，且文案照抄 NetconfHostKeyException 的口径。
                audit(
                    runtimeProvider(), clock, request.caller, "device.trust.confirm", "failed:host_key_mismatch",
                    // ★ 不符时**两个都记**（排查中间人的第一手材料）
                    "device" to id, "seen" to outcome.echoed, "anchored" to outcome.anchored,
                )
                conflict(
                    "host_key_mismatch",
                    "对端指纹与已确认的锚不符。" +
                        "处置：①先按已知的专线/跳板排除中间人 ②在设备控制台核对指纹 " +
                        "③若确属正当变更（换板卡/重装系统）：撤销信任→重新探指纹→重新确认。" +
                        "⚠️ 指纹不符时不要把它写进信任库",
                    "seen" to outcome.echoed, "anchored" to outcome.anchored,
                )
            }
            is ConfirmOutcome.Ok -> {
                audit(
                    runtimeProvider(), clock, request.caller, "device.trust.confirm", "ok",
                    "device" to id, "fingerprint" to outcome.fingerprint, "source" to outcome.source,
                )
                WebResponse(
                    200,
                    body = InspectionTriggerRoutes.jsonObject(
                        "id" to id,
                        "trust" to "CONFIRMED",
                        "fingerprint" to outcome.fingerprint,
                        "source" to outcome.source,
                    ),
                )
            }
        }
    }

    private fun revoke(
        request: WebRequest,
        config: AppConfig,
        store: DeviceTable,
        trust: DeviceTrust,
        runtimeProvider: () -> AppRuntime,
        clock: Clock,
    ): WebResponse {
        capability(request.caller, ApiCapability.DEVICE_MANAGE)?.let { return it }
        val id = request.query[QUERY_ID]?.trim().orEmpty()
        if (id.isEmpty()) return badField("缺少查询参数 $QUERY_ID")
        if (store.get(id) == null) {
            audit(runtimeProvider(), clock, request.caller, "device.trust.revoke", "failed:no_device", "device" to id)
            return noDevice()
        }
        val previous = trust.revoke(store, id)
        audit(
            runtimeProvider(), clock, request.caller, "device.trust.revoke", "ok",
            "device" to id, "previous_fingerprint" to (previous ?: "(无)"),
        )
        return WebResponse(
            200,
            body = InspectionTriggerRoutes.jsonObject("id" to id, "trust" to "PENDING_TRUST"),
        )
    }

    /** 便于口头核对的短指纹（与 `ssh-keygen -lf` 同一串的前 16 个字符 + 省略号）。 */
    private fun shortOf(fingerprint: String): String =
        if (fingerprint.length <= 24) fingerprint else fingerprint.take(24) + "…"

    // ========================================================================
    // 共用
    // ========================================================================

    private fun parseBody(request: WebRequest): Map<String, String>? {
        if (request.body.toByteArray(Charsets.UTF_8).size > InspectionTriggerRoutes.MAX_BODY_BYTES) return null
        return InspectionTriggerRoutes.parseFlatJson(request.body)
    }

    private fun badBody(): WebResponse = WebResponse.error(
        400, "bad_request",
        "请求体必须是扁平的 {\"字段\":\"字符串\"} 对象（不支持嵌套/数组/数字）",
    )

    private fun badField(message: String): WebResponse = WebResponse.error(400, "bad_request", message)

    private fun noDevice(): WebResponse = WebResponse.error(
        404, "no_device",
        "设备不在纳管名单里（不在设备表，或不可达 —— 两者刻意不区分，避免泄露设备存在性）",
    )

    private fun conflict(code: String, message: String, vararg extra: Pair<String, String>): WebResponse =
        WebResponse(409, InspectionTriggerRoutes.jsonBody(code, message, *extra))

    /** 能力不足 ⇒ 403（在路由命中之后、先于 400/404；且**不**回显令牌）。 */
    private fun capability(caller: AuthenticatedCaller, capability: ApiCapability): WebResponse? {
        if (capability in caller.capabilities) return null
        return WebResponse(
            403,
            InspectionTriggerRoutes.jsonBody(
                "missing_capability",
                "该令牌没有 ${capability.wire} 能力（来源：${caller.source.wire}）",
                "required" to capability.wire,
                "source" to caller.source.wire,
            ),
        )
    }

    private fun audit(
        runtime: AppRuntime,
        clock: Clock,
        caller: AuthenticatedCaller,
        action: String,
        result: String,
        vararg detail: Pair<String, String>,
    ) {
        runtime.audit.append(
            AuditRecord(
                at = Instant.now(clock),
                actor = Actor(Subject.User(caller.userId)),
                action = action,
                result = result,
                detail = buildMap {
                    put("source", caller.source.wire)
                    put("subject", caller.subjectId)
                    put("via", "http")
                    put("tool", "oecm-http-api")
                    put("api", "1")
                    detail.forEach { (k, v) -> put(k, v) }
                },
            ),
        )
    }
}
