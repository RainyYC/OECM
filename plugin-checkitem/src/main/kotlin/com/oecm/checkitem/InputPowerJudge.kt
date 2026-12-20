/*
 * OECM — plugin-checkitem
 * 检查项 3 的判定入口：TKP1OM256 输入光功率（交叉感知三分类）
 *
 * ============================================================================
 * 【本文件现在是薄门面，判定体在 PortPowerJudge】
 *
 * 检查项 4（输出光功率）与检查项 3 的判定逻辑逐字同构，只有叶不同。为了让
 * "交叉三分类的翻译"只有一份（重复那份最容易走样，走样即 ONE_WAY 全量误报或
 * 真实故障被吞，§13.3），判定体已抽到 [PortPowerJudge]，并按叶参数化。
 * 本对象保留原有 API 与常量，使本模块既有调用点与 22 条断言零改动。
 *
 * ============================================================================
 * 【本文件只做判定，不做取数、不发请求】
 *
 * 输入全部来自参数：核心注入的 [DeviceSnapshot] + 已校验的 [CheckConfig]。
 * 这使判定成为**纯函数**，因而可以用 §13.2 的模型对象直接构造用例
 * （不需要设备、不需要传输层、不需要会话）——这正是本模块能离线验收的原因。
 *
 * §15 红线 1（不得自行发起 NETCONF 请求）在这里是"无法违反"而不是"不要违反"：
 * 本文件没有任何对象能发 RPC，`CheckContext` 的类型里也没有这个能力。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.southbound.model.CheckResult
import com.oecm.southbound.model.CrossLink
import com.oecm.southbound.model.DeviceSnapshot

/** 检查项 3（输入光功率）的判定器。 */
object InputPowerJudge {
    /** 本检查项读取的 metric（§14.3 `metric` 字段的取值）。 */
    const val METRIC: String = "optical_port.state.input_power.instant"

    /** input-power 的叶路径（**必须**与解析器写入 `missingPaths` 的路径一致，§15）。 */
    const val LEAF_PATH: String = "optical-port/state/input-power"

    /** 端口组件名的前缀（§2 的 filter 策略 1；不是"按前缀猜角色"）。 */
    const val PORT_NAME_PREFIX: String = PortPowerJudge.PORT_NAME_PREFIX

    /** 候选端口全集（组件名以 `PORT-` 开头 ∪ 有 optical-port 容器）。 */
    fun portUniverse(snapshot: DeviceSnapshot): List<String> = PortPowerJudge.portUniverse(snapshot)

    /** 建双向交叉索引（一次跑批建一次）。 */
    fun crossIndex(snapshot: DeviceSnapshot): Map<String, List<CrossLink>> = PortPowerJudge.crossIndex(snapshot)

    /**
     * 判定单个端口（判定体见 [PortPowerJudge.judge]，此处固定 `leaf = INPUT`）。
     *
     * @param index [crossIndex] 的结果（由调用方建一次，避免逐口重复扫）
     */
    fun judge(
        port: String,
        config: CheckConfig,
        snapshot: DeviceSnapshot,
        index: Map<String, List<CrossLink>>,
        checkId: String = CheckItemSpec.CHECK_ID,
    ): CheckResult =
        PortPowerJudge.judge(
            port = port,
            config = config,
            snapshot = snapshot,
            index = index,
            leaf = PortPowerLeaf.INPUT,
            checkId = checkId,
        )
}
