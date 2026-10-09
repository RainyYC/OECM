/*
 * NMLite — southbound
 * NETCONF 传输抽象（§5.1 / §8）
 *
 * ⚠️ 这是「无设备开发」的关键抽象（§5.1）：
 *    把 NETCONF 传输抽象为接口后，解析器/检查项/判据逻辑的单测可注入 fake transport，
 *    返回 §4 样本或按 §3 模型手写的响应 → 【无需设备即可完成全部解析与判据开发】。
 *
 * ⚠️ 生产路径只走 SSH（§5.2）。mock 仅是测试替身。
 *
 * ⚠️ Rpc / Reply 已【移入 plugin-api】（P2）：
 *    §6.3 的 `DeviceDriver.getSubtree(dev, rpc: Rpc): Reply` 需要它们，
 *    而 plugin-api 不能依赖本模块（契约不得依赖实现）。
 *    此处保留类型别名，使既有调用点与测试无需改动。
 */
package com.nmlite.southbound.transport

/**
 * Rpc / Reply 现在定义在 [com.nmlite.plugin]。
 *
 * ⚠️ 保留别名是为了让本模块内既有代码与测试零改动；
 *    但【新代码应直接 import plugin-api 的类型】，以免在实现模块里
 *    再形成一份"看起来是本地定义"的错觉。
 */
typealias Rpc = com.nmlite.plugin.Rpc
typealias Reply = com.nmlite.plugin.Reply

/**
 * 传输层接口。实现方：真实 SSH（生产）/ fake（单测）。
 *
 * ⚠️ 与 plugin-api 的 `SouthboundProvider` 的分工：
 *    - 本接口是【实现侧】的传输抽象，供 `southbound` 内部与测试使用
 *    - `SouthboundProvider` 是【SPI 侧】的插件扩展点（§6.3）
 *    生产实现由 `SouthboundProvider` 插件提供，其内部使用本接口。
 */
interface NetconfTransport : AutoCloseable {
    /** 发起一次 RPC 并等待回复。 */
    suspend fun rpc(request: Rpc): Reply

    /** 传输协议标识（如 "netconf-ssh" / "fake"）。 */
    val protocol: String
}
