/*
 * OECM — app
 * 原始报文日志的**接线**（配置级别 → 日志后端 → RpcTrace.sink）
 *
 * ============================================================================
 * 【为什么要一个单独的接线点】
 *
 *   ⚠️ 钩子挂在**传输层**（`NetconfSshTransport.rpcLocked`）：读路径（快照取数、交叉连接）
 *      与写路径（哨兵/写通道）**都**经过那里。挂在会话层会漏掉读路径（t32 的缺陷）。
 *
 *   三件事必须**按顺序**做对，顺序错了症状都很隐蔽：
 *     ① 按 `oecm.log.level` 装日志后端（`Logs.installLevel`）——
 *        不装的话 DEBUG 永远打不出来（`StderrLogBackend` 的 INFO 是写死的）；
 *     ② 只在 DEBUG 时挂 [RpcTrace.sink]（非 DEBUG 保持 null ⇒ 运行期零开销）；
 *     ③ 挂之前就把"格式化 + 截断"算好（别在每一条报文里再判配置）。
 *
 * ============================================================================
 * 【两条日志行的形状（稳定可 grep）】
 *
 *   `→ peer=<host>:<port> msg-id=<n> bytes=<n>`
 *   `← peer=<host>:<port> msg-id=<n> bytes=<n> elapsed=<n>ms`
 *
 *   · 第一行**后跟完整 XML**；第二行同理。XML 里可能有换行（缩进保持原样），
 *     故不做任何重排——要能拿去和抓包逐字对。
 *   · 失败的那次没有 IN 行，而是 OUT 行后缀 `error=<异常类名: message>`：
 *     "设备没回"在报文层面不能是空白。
 *
 * ============================================================================
 * 【脱敏与截断】
 *
 *   · 一定走 [Logs]（`Log.debug`）⇒ 自动脱敏。**不要**直接 println / System.err：
 *     那会绕开本仓唯一的脱敏收口点（`Logging.kt` 文件头）。
 *   · 截断：`oecm.log.raw.maxBytes`（默认 **0 = 不截断**）。
 *     >0 且超长时保留前 N 字节并追加 `…(原始 M 字节，已截断到 N)` ——原始大小永远不丢。
 *     真机 components 应答 ~652KB；DEBUG 下一轮 272 口巡检可能几十 MB，
 *     所以这个上限是**现场自己决定**的旋钮，不在代码里替他们拍。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.security.Level
import com.oecm.host.security.Logs
import com.oecm.southbound.transport.RpcTrace

internal object RpcLogging {
    /** 报文日志的 logger 名（grep `[rpc]` 即可）。 */
    const val LOGGER_NAME: String = "rpc"

    /**
     * 按配置装好日志级别，并在 DEBUG 时挂上报文钩子。
     *
     * @return true = 报文钩子已挂上（DEBUG）
     *
     * ⚠️ 幂等：重复调用只会重设同一个 sink（装配测试会反复调它）。
     */
    fun install(config: AppConfig): Boolean {
        Logs.installStderrLevel(
            when (config.logLevel) {
                LogLevel.ERROR -> Level.ERROR
                LogLevel.WARN -> Level.WARN
                LogLevel.INFO -> Level.INFO
                LogLevel.DEBUG -> Level.DEBUG
            },
        )
        if (config.logLevel != LogLevel.DEBUG) {
            // ★ 非 DEBUG：sink 保持 null ⇒ 运行期**一行额外开销都不做**。
            RpcTrace.sink = null
            return false
        }
        val log = Logs.logger(LOGGER_NAME)
        val maxBytes = config.logRawMaxBytes
        RpcTrace.sink = { e ->
            val arrow = if (e.direction == RpcTrace.Direction.OUT) "→" else "←"
            val head =
                buildString {
                    append(arrow).append(" peer=").append(e.peer)
                    append(" msg-id=").append(e.messageId ?: "-")
                    append(" bytes=").append(e.bytes)
                    e.elapsedMs?.let { append(" elapsed=").append(it).append("ms") }
                    e.error?.let { append(" error=").append(it) }
                }
            log.debug(head + "\n" + truncate(e.xml, maxBytes))
        }
        return true
    }

    /** 卸载钩子（测试用；生产只在换配置时调）。 */
    fun uninstall() {
        RpcTrace.sink = null
    }

    /**
     * 按上限截断（**0 = 不截断**）。
     *
     * ⚠️ 按**字节**截断而不是字符：日志行里写的是 `bytes=`，两处口径必须一致。
     *    截断点可能落在多字节字符中间 ⇒ 用 `decodeToString(throwOnInvalidSequence=false)`
     *    不会抛，最多末尾多一个替换字符（**这也是为什么截断时要写原始字节数**）。
     */
    internal fun truncate(
        xml: String,
        maxBytes: Int,
    ): String {
        if (maxBytes <= 0) return xml
        val raw = xml.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return xml
        val kept = raw.copyOfRange(0, maxBytes).toString(Charsets.UTF_8)
        return kept + "\n…(原始 ${raw.size} 字节，已截断到 $maxBytes)"
    }
}
