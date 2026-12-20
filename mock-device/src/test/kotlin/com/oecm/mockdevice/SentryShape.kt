/*
 * OECM — mock-device (test) / 哨兵（sentry）形态的共用断言
 *
 * ============================================================================
 * 【为什么单独放一个对象，而不是在每个用例里各写一遍】
 *
 * "业务口每口恒有 in/out 两条 sentry-config、sentry-state 与 key 叶同级"是**一条判据**：
 * 场景数据（ScenariosTest）与真 SSH 取数（StandaloneDeviceEquivalenceTest）都要按同一口径验。
 * 两处各写一份 ⇒ 迟早一处放宽、另一处还在绷着，而绿的总是松的那份。
 *
 * ⚠️ 一律按 **DOM 结构**判（不按字符串顺序/出现次数猜）：
 *    · 只认 `optical-port/config` 的**直接子元素** `sentry-config`（list 的实例）；
 *    · `sentry-state` 必须是 `sentry-config` 的**直接子元素**（与 key 叶 `dir` 同级，§八 假定 2）——
 *      若有人把它嵌进子容器，这里会看到子元素变成 [dir, 容器名] 而当场红；
 *    · 命名空间也要对（解析层按 NS 取叶：名字对、NS 错照样取不到）。
 *
 * 依据：`docs/内网验证清单.md` §八（§3.1 假定 1/2/3 与 §3.2 的取数方式）。
 * ============================================================================
 */
package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.w3c.dom.Element

internal object SentryShape {
    /** §八 假定 3：目前只见过的两种 `sentry-state`。 */
    val STATES: Set<String> = setOf("NORMAL", "OXC_EXIST")

    /** §3：`sentry-config` 的命名空间（huawei-dc-oxc-interface）。 */
    const val NS: String = "urn:huawei:params:xml:ns:yang:dc-oxc-interface"

    /** 一条 `sentry-config` 的观测形态。 */
    data class Sentry(
        val dir: String?,
        val state: String?,
        /** 这条 sentry-config 的**直接**子元素名（用来钉"state 与 key 叶同级"）。 */
        val childNames: List<String>,
        val namespace: String?,
    )

    /** components 回复：组件名 → 组件元素（按 `<component>` 的第一个 `<name>`）。 */
    fun componentsByName(xml: String): Map<String, Element> {
        val rpc = NetconfXml.parseFragment(xml).first()
        val data = NetconfXml.firstChild(rpc, "data") ?: error("components 回复里没有 <data>")
        val comps = NetconfXml.firstChild(data, "components") ?: error("components 回复里没有 <components>")
        return NetconfXml.childrenNamed(comps, "component").associateBy {
            NetconfXml.firstChild(it, "name")?.textContent ?: error("组件缺 <name>")
        }
    }

    fun sentriesOf(component: Element): List<Sentry> {
        val optical = NetconfXml.firstChild(component, "optical-port") ?: return emptyList()
        val config = NetconfXml.firstChild(optical, "config") ?: return emptyList()
        return NetconfXml.childrenNamed(config, "sentry-config").map { sc ->
            Sentry(
                dir = NetconfXml.firstChild(sc, "dir")?.textContent,
                state = NetconfXml.firstChild(sc, "sentry-state")?.textContent,
                childNames = NetconfXml.childElements(sc).map { NetconfXml.name(it) },
                namespace = sc.namespaceURI,
            )
        }
    }

    /**
     * 业务口的哨兵形态（§八 假定 1/2/3）。
     *
     * 抓到的事：
     *   · 每口恰好 **2** 条（少一条 ⇒ 解析会记 DATA_MISSING，看起来像取数失败，假定 1）；
     *   · `dir` 恰是 `{in,out}`；
     *   · `sentry-state` 与 key 叶 `dir` **同级**（假定 2）；
     *   · 命名空间是 dc-oxc-interface；
     *   · 带 sentry-config 的口**恰好**是业务口（SR/MON/ST/网管口没有，§1.3 的角色事实）。
     */
    fun assertBusinessSentryShape(
        scenario: String,
        xml: String,
        businessPorts: List<String>,
    ) {
        val comps = componentsByName(xml)
        businessPorts.forEach { port ->
            val comp = comps[port] ?: error("$scenario 里没有业务口 $port")
            val sentries = sentriesOf(comp)
            assertEquals(
                2,
                sentries.size,
                "$scenario/$port：业务口恒有 in/out 两条 sentry-config（§八 假定 1），实际 ${sentries.size}",
            )
            assertEquals(
                setOf("in", "out"),
                sentries.map { it.dir }.toSet(),
                "$scenario/$port 的 dir 应恰是 {in,out}，实际 ${sentries.map { it.dir }}",
            )
            sentries.forEach { s ->
                assertEquals(
                    listOf("dir", "sentry-state"),
                    s.childNames,
                    "$scenario/$port：sentry-state 必须与 key 叶 dir 同级（§八 假定 2），实际子元素 ${s.childNames}",
                )
                assertTrue(s.state in STATES, "$scenario/$port 的 sentry-state 越界：${s.state}")
                assertEquals(NS, s.namespace, "$scenario/$port 的 sentry-config 命名空间应为 dc-oxc-interface")
            }
        }
        val withSentry = comps.filterValues { sentriesOf(it).isNotEmpty() }.keys
        assertEquals(businessPorts.toSet(), withSentry, "$scenario：带 sentry-config 的口应恰好是业务口")
    }
}
