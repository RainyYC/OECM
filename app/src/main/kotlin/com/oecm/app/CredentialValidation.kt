/*
 * OECM — app
 * **凭据验证**：在把口令写进凭据库**之前**，先用它去设备上认证一次
 *
 * ============================================================================
 * 【为什么必须有这一步（用户的产品要求）】
 *   "创建设备时，需要用用户提供的凭证进行连接测试，测试成功可通才能继续。"
 *
 *   它的价值不在"多一次检查"，而在**把一句谎话堵掉**：没有这一步时，
 *   `POST /api/devices/credentials` 只要字段非空就回 200 ⇒ 界面显示"凭据已写入"，
 *   而这份凭据可能是错的。错误会**推迟到下一次巡检**才发作，那时：
 *     · 症状是"巡检失败"，而真正的原因在几天前的一次录入；
 *     · 现场的人会去查设备、查网络、查插件 —— 唯独不会去怀疑那个已经回 200 的写入。
 *   ⇒ 把失败**前移**到录入那一刻，并且说清是**哪一类**失败（见 [ValidationResult.Kind]）。
 *
 * ============================================================================
 * 【为什么验证要"用锚"（不是"能连上就算"）】
 *   验证必然要**把口令交出去**。若没有对端身份锚就交，等于把口令递给"自称是那台设备"的
 *   任何人 —— 那是中间人最想要的一次机会，而触发它的却是一个看起来无害的"测试连接"按钮。
 *   ⇒ **没有已确认的锚 ⇒ 拒绝验证**（[ValidationResult.Kind.NO_ANCHOR]），而不是降级为
 *     "先连上试试"。降级会把 [DeviceTrust] 的整套纪律（probe → 人工核对 → confirm）从
 *     侧门绕过去：用户只要在向导里点一下"测试连接"，口令就发出去了。
 *
 * ============================================================================
 * 【分类而不是一句话】四类的**处置**完全不同，故必须分开：
 *
 *   | 类别 | 现场含义 | 人该做什么 |
 *   |---|---|---|
 *   | [ValidationResult.Kind.NO_ANCHOR] | 这台设备还没确认过指纹 | 回去做指纹确认（向导第②③步） |
 *   | [ValidationResult.Kind.HOST_KEY] | 对端出示的密钥与锚**不符** | **按中间人处置**：核对设备是否被换，不要重试 |
 *   | [ValidationResult.Kind.AUTHENTICATION] | 对端（已核对）拒绝了这个账号/口令 | 改账号或口令 |
 *   | [ValidationResult.Kind.CONNECTIVITY] | 网络/端口/服务/subsystem | 查网络与设备状态 |
 *
 *   ⚠️ 这四类**不能**压成"凭据验证失败"一句：那就把"少打一个字符"和"可能是劫持"
 *      说成了同一件事，而这两件事的正确反应恰好相反（一个是改输入，一个是**停手**）。
 */
package com.oecm.app

import com.oecm.host.device.DeviceRecord
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import com.oecm.southbound.transport.netconf.NetconfAuthException
import com.oecm.southbound.transport.netconf.NetconfConnectConfig
import com.oecm.southbound.transport.netconf.NetconfCredentialProbe
import com.oecm.southbound.transport.netconf.NetconfHostKeyException

/**
 * "拿这份凭据去认证一次"的能力。
 *
 * ⚠️ 做成接口（而不是让调用点直接 new 真实的那个）的唯一理由是**测试**：
 *    路由与审批执行路径的用例不能真的去连设备（那会让用例依赖网络与超时），
 *    而"没验证就不许写"这条**必须**在没有设备的情况下也验得了。
 */
internal fun interface CredentialValidator {
    fun validate(
        device: DeviceRecord,
        username: String,
        password: String,
    ): ValidationResult
}

/** 验证的结局。**只有** [Success] 才允许把凭据写进凭据库。 */
internal sealed interface ValidationResult {
    data object Success : ValidationResult

    data class Failed(
        val kind: Kind,
    ) : ValidationResult

    /**
     * @param code 给 HTTP 面的**稳定机器可读**错误码（见 `WebResponse.error` 的说明：
     *   错误体只带 code + 一句人话，不带异常消息/堆栈 ⇒ 分类必须落在 code 上，
     *   否则界面只能显示一句无差别的"失败"，用户就无从知道该改口令还是该查网络）。
     */
    enum class Kind(
        val code: String,
        val message: String,
    ) {
        NO_ANCHOR(
            "credential_no_trust_anchor",
            "这台设备还没有确认过信任锚 ⇒ 不能把口令发出去（否则等于递给「自称是它」的任何人）。" +
                "请先取指纹并人工核对。",
        ),
        HOST_KEY(
            "credential_host_key_failed",
            "对端出示的主机密钥与已确认的锚不符 —— 这不是口令问题，请按中间人处置：" +
                "先与设备控制台核对指纹，确认无误后再走「撤销信任 → 重新取指纹 → 重新确认」。",
        ),
        AUTHENTICATION(
            "credential_auth_failed",
            "设备拒绝了这个用户名/口令（对端身份已核对通过）：请确认账号存在、口令正确、" +
                "且该账号允许口令登录。",
        ),
        CONNECTIVITY(
            "credential_unreachable",
            "连不上设备（网络 / 端口 / NETCONF 服务）：凭据没有被验证过，故不会写入。",
        ),
    }
}

/**
 * 真的去设备上认证一次的实现。
 *
 * ⚠️ 【时间预算是一个**算术题**，不是随手挑的数】
 *    [TIMEOUT_MILLIS] 是**每一步**的上限，而一次验证串了**四步**有设备参与的等待：
 *      ① `client.connect(...).verify`   TCP + SSH 传输层
 *      ② `verifier.awaitDecision`       密钥交换的结论（主机密钥校验）
 *      ③ `session.auth().verify`        口令认证
 *      ④ `channel.open().verify`        打开 `netconf` subsystem
 *    ⇒ 最坏情况 ≈ **4 × 5s = 20s**。这个上界必须 **≤ 面板宿主半边那次代理调用的超时**
 *      （`tools/dsh-spike-plugin/lib/index.js` 里给这条"会去打设备"的路由显式放到的 20s）。
 *
 *    ⚠️ 为什么这件事必须写下来：两边一旦不再满足这个不等式，用户看到的就**不是**下面
 *      这四类判定，而是代理自己的超时 —— 于是"口令打错了"会被显示成"环境有问题"，
 *      而这两件事的正确动作恰好相反。这类"两个模块各挑一个数字、谁也不知道对方挑了多少"
 *      的不一致，症状永远出现在**用户那一侧**。
 *
 *    也不设更长：界面上的一个按钮卡 20s 已经是在考验人的耐心了（他会以为它坏了并重复点）。
 */
internal object RealCredentialValidator : CredentialValidator {
    /** 每一步设备等待的上限；四步之和见类 KDoc（必须 ≤ 代理侧 20s）。 */
    private const val TIMEOUT_MILLIS: Long = 5_000

    override fun validate(
        device: DeviceRecord,
        username: String,
        password: String,
    ): ValidationResult {
        // ★ 先看锚：**没有锚就一个字节都不发**（连 TCP 都不连）—— 见文件头的理由。
        val anchor =
            device.fingerprint?.takeIf { it.isNotBlank() }
                ?: return ValidationResult.Failed(ValidationResult.Kind.NO_ANCHOR)
        return try {
            NetconfCredentialProbe.authenticate(
                NetconfConnectConfig(
                    host = device.host,
                    port = device.port,
                    username = username,
                    password = password,
                    connectTimeoutMillis = TIMEOUT_MILLIS,
                    idleTimeoutMillis = TIMEOUT_MILLIS,
                    // ★ 用**这台设备已确认的那个锚**校验对端，不接受任何别的密钥。
                    //   也不提供 override：指纹对不上就该失败（见 HostKeyPolicy 的纪律）。
                    hostKeyPolicy = HostKeyPolicy.Fingerprints(setOf(anchor)),
                ),
            )
            ValidationResult.Success
        } catch (e: NetconfHostKeyException) {
            // ★ 单独一类，且**排在**认证之前判：它要的是"停手核对"，不是"改口令重试"。
            ValidationResult.Failed(ValidationResult.Kind.HOST_KEY)
        } catch (e: NetconfAuthException) {
            ValidationResult.Failed(ValidationResult.Kind.AUTHENTICATION)
        } catch (_: Throwable) {
            // 其余（连不上 / 超时 / subsystem 没注册 / 解析失败）都归"环境"这一类。
            ValidationResult.Failed(ValidationResult.Kind.CONNECTIVITY)
        }
    }
}
