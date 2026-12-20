/*
 * OECM — host.store
 * 组网拓扑的规范化快照表与 DAO（OXC 组网交叉视图的后端持久层）
 *
 * ============================================================================
 * 【只存"组网视图需要的规范化投影"】
 *
 *   上游的完整报文不进库：这里没有报文列、没有 full_oxc_crosses 表、
 *   没有超节点维度。冗余字段全部在导入时归一化掉，落库的是五张表：
 *     · network_topology_meta  单例（revision / 语义摘要 / 版本 / 导入时刻 / 最近请求 ID）
 *     · network_oxc            声明过的 OXC（管理 IP、声明端口数）
 *     · network_attachment     有效端口映射（OXC 管理 IP + 线路口号 → 交换机端口与 Group）
 *     · network_topology_node  完整拓扑节点（OXC / Leaf / Spine / Server / 未知对端）
 *     · network_topology_link  完整拓扑物理边（两端节点 + 端口，按无序端点去重）
 *
 *   network_attachment 以 (oxc_ip, port_no) 为主键，并以 (switch_id, switch_port_id)
 *   建唯一索引：同一物理交换机端口不可能同时归属两个不同 OXC 端点。
 *
 *   五张表在同一个事务里整体替换（[NetworkTopologyDao.replace]），读方只会看到
 *   完整旧版或完整新版。
 * ============================================================================
 */
package com.oecm.host.store

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

/** 单例元数据行（id 恒为 1）。 */
object NetworkTopologyMeta : Table("network_topology_meta") {
    val id = integer("id")
    val revision = long("revision")
    val digest = text("digest")
    val version = text("version")
    val importedAt = long("imported_at")
    val lastRequestId = text("last_request_id").nullable()

    override val primaryKey = PrimaryKey(id)
}

/** 声明过的 OXC 节点。 */
object NetworkOxc : Table("network_oxc") {
    val oxcIp = text("oxc_ip")
    val portNum = integer("port_num")

    override val primaryKey = PrimaryKey(oxcIp)
}

/** 有效的 OXC 线路口 → Leaf/Spine 物理端口映射。 */
object NetworkAttachment : Table("network_attachment") {
    val oxcIp = text("oxc_ip")
    val portNo = integer("port_no")
    val switchId = text("switch_id")
    val switchPortId = text("switch_port_id")
    val switchKind = text("switch_kind")
    val groupId = text("group_id")

    override val primaryKey = PrimaryKey(oxcIp, portNo)

    init {
        uniqueIndex("ux_network_attachment_switch", switchId, switchPortId)
    }
}

/** 完整拓扑节点（含仅作连线对端的 Server / OXC / 未知节点）。 */
object NetworkTopologyNode : Table("network_topology_node") {
    val nodeId = text("node_id")
    val role = text("role")
    val groupId = text("group_id").nullable()

    override val primaryKey = PrimaryKey(nodeId)
}

/** 完整拓扑物理边。端点方向只作内部规范化，比较时不区分 A/B。 */
object NetworkTopologyLink : Table("network_topology_link") {
    val aNodeId = text("a_node_id")
    val aPortId = text("a_port_id")
    val bNodeId = text("b_node_id")
    val bPortId = text("b_port_id")

    override val primaryKey = PrimaryKey(aNodeId, aPortId, bNodeId, bPortId)
}

data class NetworkTopologyMetaRow(
    val revision: Long,
    val digest: String,
    val version: String,
    val importedAt: Long,
    val lastRequestId: String?,
)

data class NetworkOxcRow(
    val oxcIp: String,
    val portNum: Int,
)

data class NetworkAttachmentRow(
    val oxcIp: String,
    val portNo: Int,
    val switchId: String,
    val switchPortId: String,
    val switchKind: String,
    val groupId: String,
)

data class NetworkTopologyNodeRow(
    val nodeId: String,
    val role: String,
    val groupId: String?,
)

data class NetworkTopologyLinkRow(
    val aNodeId: String,
    val aPortId: String,
    val bNodeId: String,
    val bPortId: String,
)

class NetworkTopologyDao(
    private val db: Database,
) {
    fun meta(): NetworkTopologyMetaRow? =
        transaction(db) {
            NetworkTopologyMeta
                .selectAll()
                .where { NetworkTopologyMeta.id eq 1 }
                .map {
                    NetworkTopologyMetaRow(
                        revision = it[NetworkTopologyMeta.revision],
                        digest = it[NetworkTopologyMeta.digest],
                        version = it[NetworkTopologyMeta.version],
                        importedAt = it[NetworkTopologyMeta.importedAt],
                        lastRequestId = it[NetworkTopologyMeta.lastRequestId],
                    )
                }.singleOrNull()
        }

    fun oxcs(): List<NetworkOxcRow> =
        transaction(db) {
            NetworkOxc.selectAll().map { NetworkOxcRow(it[NetworkOxc.oxcIp], it[NetworkOxc.portNum]) }
        }

    fun attachments(): List<NetworkAttachmentRow> =
        transaction(db) {
            NetworkAttachment.selectAll().map {
                NetworkAttachmentRow(
                    oxcIp = it[NetworkAttachment.oxcIp],
                    portNo = it[NetworkAttachment.portNo],
                    switchId = it[NetworkAttachment.switchId],
                    switchPortId = it[NetworkAttachment.switchPortId],
                    switchKind = it[NetworkAttachment.switchKind],
                    groupId = it[NetworkAttachment.groupId],
                )
            }
        }

    fun nodes(): List<NetworkTopologyNodeRow> =
        transaction(db) {
            NetworkTopologyNode.selectAll().map {
                NetworkTopologyNodeRow(
                    nodeId = it[NetworkTopologyNode.nodeId],
                    role = it[NetworkTopologyNode.role],
                    groupId = it[NetworkTopologyNode.groupId],
                )
            }
        }

    fun links(): List<NetworkTopologyLinkRow> =
        transaction(db) {
            NetworkTopologyLink.selectAll().map {
                NetworkTopologyLinkRow(
                    aNodeId = it[NetworkTopologyLink.aNodeId],
                    aPortId = it[NetworkTopologyLink.aPortId],
                    bNodeId = it[NetworkTopologyLink.bNodeId],
                    bPortId = it[NetworkTopologyLink.bPortId],
                )
            }
        }

    /**
     * 在一个事务里整体替换三张快照表。
     *
     * 调用方负责串行化（导入锁），本方法只保证"要么全换、要么全不换"。
     */
    fun replace(
        meta: NetworkTopologyMetaRow,
        oxcs: List<NetworkOxcRow>,
        attachments: List<NetworkAttachmentRow>,
        nodes: List<NetworkTopologyNodeRow> = emptyList(),
        links: List<NetworkTopologyLinkRow> = emptyList(),
    ) {
        transaction(db) {
            NetworkTopologyLink.deleteAll()
            NetworkTopologyNode.deleteAll()
            NetworkAttachment.deleteAll()
            NetworkOxc.deleteAll()
            NetworkTopologyMeta.deleteAll()
            NetworkTopologyMeta.insert {
                it[id] = 1
                it[revision] = meta.revision
                it[digest] = meta.digest
                it[version] = meta.version
                it[importedAt] = meta.importedAt
                it[lastRequestId] = meta.lastRequestId
            }
            for (oxc in oxcs) {
                NetworkOxc.insert {
                    it[oxcIp] = oxc.oxcIp
                    it[portNum] = oxc.portNum
                }
            }
            for (a in attachments) {
                NetworkAttachment.insert {
                    it[oxcIp] = a.oxcIp
                    it[portNo] = a.portNo
                    it[switchId] = a.switchId
                    it[switchPortId] = a.switchPortId
                    it[switchKind] = a.switchKind
                    it[groupId] = a.groupId
                }
            }
            for (n in nodes) {
                NetworkTopologyNode.insert {
                    it[nodeId] = n.nodeId
                    it[role] = n.role
                    it[groupId] = n.groupId
                }
            }
            for (l in links) {
                NetworkTopologyLink.insert {
                    it[aNodeId] = l.aNodeId
                    it[aPortId] = l.aPortId
                    it[bNodeId] = l.bNodeId
                    it[bPortId] = l.bPortId
                }
            }
        }
    }

    /** 语义未变时只更新最近请求 ID（不增加 revision、不触碰快照）。 */
    fun touchRequestId(requestId: String?) {
        transaction(db) {
            NetworkTopologyMeta.update({ NetworkTopologyMeta.id eq 1 }) {
                it[lastRequestId] = requestId
            }
        }
    }
}
