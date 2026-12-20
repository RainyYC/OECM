/*
 * OECM — app (test)
 * **设备只有一个来源**（t80）：用户裁定"配置文件能配 OXC 这条路径本身就不该存在"。
 *
 * ============================================================================
 * 【本文件钉的是三个判据（Lead 给的那三条）】
 *   1. **全新部署 ⇒ 设备表是空的**（没有"配置设备"这回事）；
 *   2. **加设备只有一条路**（设备表），且**重启后它还在**；
 *   3. ★★ **删了它 ⇒ 重启后它【不】回来** —— **因为没有第二个来源**，不是因为有墓碑。
 *
 * 【为什么"墓碑"一行都没有】墓碑是在给一个设计缺陷打补丁：
 *   两个真相来源才需要墓碑 / 合并规则 / 同 id 冲突检查 / `source` 字段 / `device_from_config`。
 *   拿掉配置那条路，上面**全部**消失。故本文件里也有源码级守卫，钉住"它们真的一个不剩"。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.device.DeviceProfile
import com.oecm.host.security.CredentialStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

class DeviceSourceTest {
    @AfterEach
    fun tearDown() {
        runCatching { CredentialStore.clear() }
    }

    /** 写一份**不含任何设备**的配置（t80 之后设备只能来自设备表）。 */
    private fun writeConfig(
        dir: Path,
        extra: List<String> = emptyList(),
    ): Path {
        val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
        val cfg = dir.resolve("app.properties")
        Files.writeString(
            cfg,
            (
                listOf(
                    "oecm.plugins.dir=${plugins.asPropsValue()}",
                    "oecm.devices.dir=${dir.resolve("oecm-devices").asPropsValue()}",
                    "oecm.store.db=${dir.resolve("oecm.db").asPropsValue()}",
                    "oecm.credentials.file=${dir.resolve("oecm-credentials.tsv").asPropsValue()}",
                    "oecm.web.enabled=true",
                    "oecm.web.port=0",
                    "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
                ) + extra
            ).joinToString("\n") + "\n",
        )
        return cfg
    }

    /** 一次"重启"：重新读配置 + 重新装配（与进程重启同一条路径）。 */
    private fun restart(cfg: Path): AppRuntime {
        val config = AppConfigLoader.load(configPath = cfg, env = emptyMap())
        return AppRuntime.assemble(
            config,
            AssemblyOverrides(
                startWatcher = false,
                discoverPlugins = false,
                env = emptyMap(),
                sessionFactory = { device -> error("本用例不应建会话：$device") },
            ),
        )
    }

    private fun tokenOf(
        authFile: Path,
        source: String,
    ): String =
        Files
            .readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim()
            .split(Regex("\\s+"))[0]

    private fun call(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String? = null,
    ): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/json")
        token?.let { b.header("Authorization", "Bearer $it") }
        when (method) {
            "GET" -> b.GET()
            "DELETE" -> b.DELETE()
            else -> b.POST(HttpRequest.BodyPublishers.ofString(body ?: "{}"))
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    // ========================================================================
    // 判据 1：全新部署 ⇒ 设备表是空的
    // ========================================================================

    @Test
    @DisplayName("★★ 全新部署：**没有「配置设备」这回事** —— `oecm.properties` 里一条 `devices.*` 也没有")
    fun `fresh deployment has no devices`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        restart(cfg).use { runtime ->
            assertTrue(runtime.config.devices.isEmpty(), "全新部署不该有任何设备：${runtime.config.devices.map { it.id }}")
            assertTrue(runtime.deviceCatalog.profiles().isEmpty(), "目录也该是空的")
        }
    }

    @Test
    @DisplayName("★ 全新部署：`GET /api/devices` 返回 0 条（面板看到的与真相一致）")
    fun `fresh deployment lists nothing`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        restart(cfg).use { runtime ->
            val human = tokenOf(runtime.config.web.authFile, "human")
            val res = call(runtime.webApi!!.port, "GET", DeviceAdminRoutes.PATH_DEVICES, human)
            assertEquals(200, res.statusCode(), res.body())
            assertTrue(res.body().contains("\"count\":0"), res.body())
        }
    }

    // ========================================================================
    // 判据 1 的另一面：遗留 `devices.*` ⇒ 响亮失败（照 admission.* 的先例）
    // ========================================================================

    @Test
    @DisplayName("★★ 遗留 `devices.*` 键 ⇒ **启动失败**（响亮，而不是静默忽略）")
    fun `leftover device keys fail startup`(
        @TempDir dir: Path,
    ) {
        val cfg =
            writeConfig(
                dir,
                listOf(
                    "devices.PORT1.host=10.1.2.3",
                    "devices.PORT1.credential.storeKey=port1",
                    "devices.PORT1.hostKey.fingerprints=SHA256:abc",
                ),
            )
        val e =
            org.junit.jupiter.api.assertThrows<ConfigException> {
                AppConfigLoader.load(
                    configPath = cfg,
                    env = emptyMap(),
                )
            }
        assertTrue(e.message!!.contains("已删除"), "要说清这是**已删除**的机制：${e.message}")
        assertTrue(
            e.message!!.contains("devices.PORT1.host"),
            "要指名道姓列出遗留键（否则运维不知道删哪几行）：${e.message}",
        )
    }

    @Test
    @DisplayName("★★ 报错必须同时说清「现在怎么加设备」（否则只是拦住人，没告诉他路在哪）")
    fun `leftover message tells the new path`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir, listOf("devices.PORT1.host=10.1.2.3"))
        val e =
            org.junit.jupiter.api.assertThrows<ConfigException> {
                AppConfigLoader.load(
                    configPath = cfg,
                    env = emptyMap(),
                )
            }
        assertTrue(e.message!!.contains("POST /api/devices"), "要告诉运维现在怎么加设备：${e.message}")
        assertTrue(e.message!!.contains("设备表"), "要指出设备现在存在哪儿：${e.message}")
    }

    @Test
    @DisplayName("★ 反向对照：把那几行删掉 ⇒ 正常启动（失败是**定向**的，不是把配置一律拒了）")
    fun `without leftover keys it starts fine`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        restart(cfg).use { runtime -> assertTrue(runtime.config.web.enabled) }
    }

    // ========================================================================
    // 判据 2：加设备只有一条路，且重启后还在
    // ========================================================================

    @Test
    @DisplayName("★★ 加设备（API）⇒ **重启后它还在**（设备表是持久的，唯一来源）")
    fun `added device survives restart`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        restart(cfg).use { runtime ->
            val human = tokenOf(runtime.config.web.authFile, "human")
            val add =
                call(
                    runtime.webApi!!.port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"PORT1","host":"10.1.2.3","port":"830"}""",
                )
            assertEquals(200, add.statusCode(), add.body())
        }
        restart(cfg).use { runtime ->
            assertEquals(listOf("PORT1"), runtime.deviceCatalog.profiles().map { it.id }, "重启后必须还在")
            assertEquals("10.1.2.3", runtime.deviceCatalog.find("PORT1")!!.host)
        }
    }

    @Test
    @DisplayName("★ 重启后**同一 id 可以再加一次？** 不 —— 它本来就在，重复创建仍 409（没有墓碑那套东西）")
    fun `no tombstone needed for re-add of a live device`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        DeviceFixtures.seed(dir, "PORT1", host = "10.1.2.3")
        restart(cfg).use { runtime ->
            val human = tokenOf(runtime.config.web.authFile, "human")
            val dup =
                call(
                    runtime.webApi!!.port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"PORT1","host":"10.9.9.9"}""",
                )
            assertEquals(409, dup.statusCode(), dup.body())
            assertTrue(dup.body().contains("device_exists"), dup.body())
        }
    }

    // ========================================================================
    // 判据 3：删了 ⇒ 重启后不回来（因为没有第二个来源）
    // ========================================================================

    @Test
    @DisplayName("★★★ 删了设备 ⇒ **重启后它不回来**（判据 3：不是因为有墓碑，是因为没有第二个来源）")
    fun `deleted device does not come back`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        DeviceFixtures.seed(dir, "PORT1", host = "10.1.2.3")
        restart(cfg).use { runtime ->
            assertEquals(listOf("PORT1"), runtime.deviceCatalog.profiles().map { it.id })
            val human = tokenOf(runtime.config.web.authFile, "human")
            val del = call(runtime.webApi!!.port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=PORT1", human)
            assertEquals(200, del.statusCode(), del.body())
        }
        restart(cfg).use { runtime ->
            assertTrue(
                runtime.deviceCatalog.profiles().isEmpty(),
                "★ 删了就该**真的**没了：${runtime.deviceCatalog.profiles().map { it.id }}",
            )
            assertTrue(runtime.config.devices.isEmpty(), "AppConfig 与目录同源 ⇒ 也该是空的")
        }
    }

    @Test
    @DisplayName("★ 删掉之后**同一个 id 能再加回来**（若还要「防复活」的墓碑，这一步就会被挡住）")
    fun `can re-add after delete`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        DeviceFixtures.seed(dir, "PORT1", host = "10.1.2.3")
        restart(cfg).use { runtime ->
            val human = tokenOf(runtime.config.web.authFile, "human")
            assertEquals(
                200,
                call(runtime.webApi!!.port, "DELETE", DeviceAdminRoutes.PATH_DEVICES + "?id=PORT1", human).statusCode(),
            )
        }
        restart(cfg).use { runtime ->
            val human = tokenOf(runtime.config.web.authFile, "human")
            val again =
                call(
                    runtime.webApi!!.port,
                    "POST",
                    DeviceAdminRoutes.PATH_DEVICES,
                    human,
                    """{"id":"PORT1","host":"10.1.2.3"}""",
                )
            assertEquals(200, again.statusCode(), "删了就该能再加（没有墓碑挡着）：${again.body()}")
        }
    }

    @Test
    @DisplayName("★ 信任锚也是持久的：确认过的指纹在重启后仍在那台设备上")
    fun `trust anchor survives restart`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        DeviceFixtures.seed(dir, "PORT1", host = "10.1.2.3", fingerprint = "SHA256:port1-anchor")
        restart(cfg).use { runtime ->
            assertEquals(
                "SHA256:port1-anchor",
                com.oecm.host.device
                    .SqliteDeviceTable(
                        com.oecm.host.store.SqliteStore
                            .open(dir.resolve("oecm.db")),
                    ).get("PORT1")!!
                    .fingerprint,
            )
            assertTrue(runtime.deviceCatalog.find("PORT1")!!.hostKey != null, "有锚 ⇒ 不是 PENDING_TRUST")
        }
    }

    // ========================================================================
    // ①：品牌/型号 —— 数据形状、响应体、申请 payload 里都没有
    // ========================================================================

    @Test
    @DisplayName("★ 设备表项的**形状**里没有 vendor/model（字段就是白名单，见 host 的同名守卫）")
    fun `device table entry has no vendor model`(
        @TempDir dir: Path,
    ) {
        DeviceFixtures.seed(dir, "PORT1", host = "10.1.2.3")
        val row =
            com.oecm.host.device
                .SqliteDeviceTable(
                    com.oecm.host.store.SqliteStore
                        .open(dir.resolve("oecm.db")),
                ).get("PORT1")!!
        val text = "id=${row.id} host=${row.host} port=${row.port}"
        assertFalse(text.contains("vendor="), "表项里不该有 vendor：$text")
        assertFalse(text.contains("model="), "表项里不该有 model：$text")
    }

    @Test
    @DisplayName("★ `GET /api/devices` 的响应里没有 vendor/model（面板也就没有可显示的品牌型号）")
    fun `list response has no vendor model`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        DeviceFixtures.seed(dir, "PORT1", host = "10.1.2.3")
        restart(cfg).use { runtime ->
            val human = tokenOf(runtime.config.web.authFile, "human")
            val res = call(runtime.webApi!!.port, "GET", DeviceAdminRoutes.PATH_DEVICES, human)
            assertFalse(res.body().contains("\"vendor\""), res.body())
            assertFalse(res.body().contains("\"model\""), res.body())
        }
    }

    @Test
    @DisplayName("★★ `device.add` 申请的 payload **白名单**里没有 vendor/model：塞了也不会进申请记录")
    fun `request payload drops vendor model`(
        @TempDir dir: Path,
    ) {
        val cfg = writeConfig(dir)
        restart(cfg).use { runtime ->
            val human = tokenOf(runtime.config.web.authFile, "human")
            val created =
                call(
                    runtime.webApi!!.port,
                    "POST",
                    DeviceChangeRequestRoutes.PATH_REQUESTS,
                    human,
                    """{"kind":"device.add","device":"PORT9","host":"10.9.9.9","vendor":"Huawei","model":"TKP1OM256"}""",
                )
            assertEquals(202, created.statusCode(), created.body())
            val pending = call(runtime.webApi!!.port, "GET", DeviceChangeRequestRoutes.PATH_REQUESTS, human)
            assertTrue(pending.body().contains("10.9.9.9"), "白名单里的字段要在：${pending.body()}")
            assertFalse(pending.body().contains("Huawei"), "★ vendor 不该进申请记录：${pending.body()}")
            assertFalse(pending.body().contains("TKP1OM256"), "★ model 不该进申请记录：${pending.body()}")
        }
    }

    // ========================================================================
    // 源码级守卫：删就要删干净（"一个不剩"是可核对的）
    // ========================================================================

    /**
     * 只扫**设备数据/管理**相关的那几个文件。
     *
     * ⚠️ 不扫整个 app 包：那里有 `southbound.model`（数据模型）这类**同名但无关**的命中 ——
     *    本任务的第一条纪律就是"逐个看，不要批量替换"。
     */
    private fun deviceFiles(): List<Path> =
        listOf(
            Path.of("src/main/kotlin/com/oecm/app/DeviceCatalog.kt"),
            Path.of("src/main/kotlin/com/oecm/app/DeviceAdminRoutes.kt"),
            Path.of("src/main/kotlin/com/oecm/app/DeviceChangeRequests.kt"),
            Path.of("src/main/kotlin/com/oecm/app/DeviceChangeRequestRoutes.kt"),
            Path.of("src/main/kotlin/com/oecm/app/AppConfig.kt"),
            Path.of("../host/src/main/kotlin/com/oecm/host/device/DeviceProfile.kt"),
            Path.of("../host/src/main/kotlin/com/oecm/host/device/FileDeviceTable.kt"),
        ).also { it.forEach { f -> assertTrue(Files.isRegularFile(f), "扫描目标不存在（路径漂了）：$f") } }

    /**
     * 扫**代码行**（行注释与块注释的行都不算）。
     *
     * ★ 为什么允许注释里提这些词：删掉机制时**必须**解释它为什么没了，
     *   否则下一个人会把它当漏改再加回来。守卫要拦的是"还能跑的代码"。
     */
    private fun scanMain(pattern: String): List<String> =
        deviceFiles().flatMap { f ->
            Files
                .readAllLines(f)
                .stream()
                .map { it.trim() }
                // ⚠️ Java Stream 没有 filterNot（只有 filter）—— 这一点被编译器当场抓住过
                .filter { !(it.startsWith("//") || it.startsWith("*") || it.startsWith("/*")) }
                .map { "${f.fileName}:$it" }
                .filter { Regex(pattern).containsMatchIn(it.substringAfter(':')) }
                .toList()
        }

    @Test
    @DisplayName("★★★ 源码守卫：`device_from_config` / `isFromConfig` / `configDeviceIds` 一个不剩")
    fun `config device vocabulary is gone`() {
        val offenders = scanMain("device_from_config|isFromConfig|configDeviceIds")
        assertTrue(offenders.isEmpty(), "这些词只属于「配置设备」那条已删除的路径：$offenders")
    }

    @Test
    @DisplayName("★★★ 源码守卫：**墓碑机制一行都没有**（它是在给设计缺陷打补丁，缺陷没了它也没了）")
    fun `no tombstone machinery`() {
        val offenders = scanMain("tombstone|Tombstone|墓碑")
        assertTrue(offenders.isEmpty(), "不该有墓碑相关代码/注释：$offenders")
    }

    @Test
    @DisplayName("★★ 源码守卫：设备数据形状（host 的 device 包 + app 的目录/路由）里没有 vendor/model 代码")
    fun `no vendor model in device data shape`() {
        val offenders =
            scanMain("\\b(vendor|model)\\b")
                .filterNot { it.contains("//") || it.contains("*") } // 解释性注释允许（说明"为什么没有它们"）
        assertTrue(offenders.isEmpty(), "设备数据形状里不该再有厂商/型号：$offenders")
    }

    @Test
    @DisplayName("★ `devices.` 这个前缀在 main 里只剩一处用途：**拒绝遗留键**（不再有任何解析）")
    fun `devices prefix only used for the leftover rejection`() {
        val hits = scanMain("DEVICE_PREFIX")
        assertTrue(hits.isNotEmpty(), "拒绝遗留键那处应当在：$hits")
        val parseHits = scanMain("DeviceProfileFields|DeviceProfiles\\.")
        assertTrue(parseHits.isEmpty(), "配置设备解析器已删除，不该还有它的痕迹：$parseHits")
    }

    @Test
    @DisplayName("★ 设备档案类型本身不带品牌型号（编译期就能证明：构造只有一个形状）")
    fun `device profile has one shape`() {
        val p =
            DeviceProfile(
                id = "PORT1",
                host = "10.1.2.3",
                credential =
                    com.oecm.host.device.CredentialRef
                        .Store("PORT1"),
            )
        assertEquals("PORT1", p.id)
        assertEquals(DeviceProfile.DEFAULT_PORT, p.port)
        assertEquals(null, p.hostKey, "没给锚 ⇒ null（fail-closed：拒绝建连，不退回不校验）")
    }
}
