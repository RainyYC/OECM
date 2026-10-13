/*
 * OECM — app
 * **设备目录**：把"当前在册的设备"合成一份**运行期可见**的视图（t74）
 *
 * ============================================================================
 * 【为什么需要它】`AppConfig.devices` 是**启动时定格**的：
 *  · 配置里的 `devices.*` 永远不会变（那是对的）；
 *  · 但**运行期加进来的动态设备**（`oecm-devices/<id>.properties`）不在里面。
 * ⇒ 触发/执行路径若只看 `config.devices`，就会出现"**加设备成功、扫描却 404**"——
 *   本笔的信任流用例正是这么撞上的（先加设备 → probe/confirm 都成功 → 触发却 404）。
 *
 *  故把"看哪些设备"收进这一个对象：`InspectionPreflight` / `InspectionRunner` /
 *  审批的 `execute` 都从它取，而不是各读各的 `config.devices`。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.device.CredentialRef
import com.oecm.host.device.DeviceProfile
import com.oecm.host.device.DeviceStore
import com.oecm.southbound.transport.netconf.HostKeyPolicy

internal class DeviceCatalog(
    private val configProfiles: List<DeviceProfile>,
    private val store: DeviceStore,
    /** 来自 `oecm.properties` 的 id（不可被 API 删/改凭据；锚也在配置里）。 */
    private val fromConfig: Set<String>,
) {

    /** 当前在册设备（配置 + 动态表）。 */
    fun profiles(): List<DeviceProfile> =
        configProfiles + store.list().map { d ->
            DeviceProfile(
                id = d.id,
                host = d.host,
                port = d.port,
                vendor = d.vendor,
                model = d.model,
                credential = CredentialRef.Store(d.id),
                // ★ 没有锚就是 null ⇒ 拒连（P9：动态设备**没有 TOFU 这一档**）
                hostKey = d.fingerprint?.takeIf { it.isNotBlank() }?.let { HostKeyPolicy.Fingerprints(setOf(it)) },
            )
        }

    fun find(id: String): DeviceProfile? = profiles().firstOrNull { it.id == id }

    fun isFromConfig(id: String): Boolean = id in fromConfig

    /** 动态表里的那一条（列表要回显创建者与时间）；配置设备 ⇒ null。 */
    fun dynamicOf(id: String): com.oecm.host.device.DynamicDevice? = store.get(id)
}
