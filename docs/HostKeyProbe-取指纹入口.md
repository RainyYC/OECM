# `HostKeyProbe` —— 「先看指纹、再输密码」的取指纹入口（t73）

> ⚠️ 本仓**没有** `southbound/README.md`（各模块的说明在根 `README.md` 的"模块"表与 `docs/` 索引里），
> 而根 README 不在本笔的写范围（`southbound/src/**`、`docs/**`）。故接口说明放这里；
> **建议落地那一笔在根 README 的文档索引里加一行**（一行改动）。

## 它解决什么

界面上加设备时，有一步是**人工核对对端指纹**。在此之前 southbound 只有"连上并认证"一个入口
⇒ 想拿指纹就得**先把凭据交出去**。现在可以先：**只做密钥交换（KEX）、不认证** → 拿指纹给人核对
→ 确认后才填凭据。★ 这在协议上本来就是对的顺序（**SSH 的 KEX 在认证之前**）。

## 接口（签名与语义）

```kotlin
package com.oecm.southbound.transport.netconf

/** 取指纹的请求。**刻意不含任何凭据字段**。 */
data class HostKeyProbeRequest(
    val host: String,
    val port: Int = NetconfConnectConfig.DEFAULT_PORT,   // 默认 830
    val connectTimeoutMillis: Long = 10_000,
    val hostKeyPolicy: HostKeyPolicy,                     // ⚠️ 必填，没有"不校验"的默认值
)

/** 对端出示的主机密钥（取值都是"给人核对/照抄"用的）。 */
data class HostKeyPresentation(
    val host: String,
    val port: Int,
    /** OpenSSH 风格指纹（`SHA256:…`），与 `ssh-keygen -lf` 同一算法。 */
    val fingerprint: String,
    /** 这份密钥是否被策略接受。★ `false` **不是错误** —— 它正是"核对"这一步的输入。 */
    val trusted: Boolean,
    /** `trusted=false` 时的人可读原因（未知主机 / 密钥变更 / 不在白名单 / 读不到信任库）。 */
    val reason: String?,
    /** 可直接粘进 known_hosts 的一行；策略接受时为 `null`（没有要贴的东西）。 */
    val knownHostsLine: String?,
    /** 该策略下的信任载体（known_hosts 路径等），供界面指路。 */
    val trustStore: Path?,
    val policyDescription: String,
)

object HostKeyProbe {
    /**
     * 连上 → 完成 KEX → 取指纹 → **断开**。**不发任何凭据**。
     *
     * @throws NetconfConnectException 连不上 / KEX 失败（明确失败，不是 null、不静默）。
     *         ⚠️ 对端身份"不符"**不**抛异常 —— 见 [HostKeyPresentation.trusted]。
     */
    fun probe(
        request: HostKeyProbeRequest,
        warn: (String) -> Unit = HostKeyVerifiers.defaultWarn,
    ): HostKeyPresentation
}
```

## 语义上要说清的四件事

1. **不发凭据是结构使然，不是纪律**：[HostKeyProbeRequest] **没有** `username` / `password` 字段
   —— 不是"我们不发送"，而是**这里没有可发送的东西**。
   ⇒ 调用方想"顺手认证一下"都做不到（类型里没有可传的入口）。
2. **它不是"跳过校验"的口子，它**就是**校验那一步**：对端身份仍按 [HostKeyPolicy] 校验，
   用的是与生产那条路**同一个** `HostKeyVerifiers.create(...)`（见 `SshHandshake`）。
   本入口**不新增任何**"不校验 / 接受任意"开关；既有逃生口只有
   `HostKeyPolicy.InsecureAcceptAnyHostKey`（老代码就有、启用即告警），本入口只是沿用策略。
3. **"不符"不抛异常**：`trusted=false` + `reason` + `knownHostsLine`。
   理由：**"取指纹"这个动作本身不该因为"不符"而失败** —— 不符是给**人**看的判断
   （他正要决定要不要信任这把新密钥）。把它变成异常，等于让工具替人下结论。
   ⚠️ 反过来，**用凭据那条路**（`NetconfSshTransport`）在同样情形下**必须**抛
   `NetconfHostKeyException`（身份可疑时绝不能继续把口令递过去）——两条路的差别正是本入口存在的意义。
4. **`trusted` 的含义**：这份密钥是否被**当前**策略接受。界面上"加设备"的正确用法是：
   先用生产将采用的那个策略探一次 → 把 `fingerprint` 给人核对 →
   人确认后把 `knownHostsLine`（或指纹）写进信任库 → 再填凭据。

## 落地时怎么用（给实现那一笔）

```kotlin
// ① 探（还不存在任何凭据）
val presentation = HostKeyProbe.probe(
    HostKeyProbeRequest(host = "10.1.2.3", hostKeyPolicy = HostKeyPolicy.KnownHosts(knownHostsPath)),
)
// ② 给人核对：presentation.fingerprint（与 ssh-keygen -lf 同格式，可直接对照）
//    trusted=false 时把 presentation.knownHostsLine 显示成"可复制的一行"，并显示 reason
// ③ 人确认后才收集账号/口令，并把该行写进信任库
```

## 结构依据：为什么"没有第二份建连 + 校验"

`SshClient.setUpDefaultClient()`、`HostKeyVerifiers.create(...)`、`addPasswordIdentity(...)`
在 `southbound/src/main` 里**各恰好一处**（都在 `NetconfChannel.kt` 的 `SshHandshake` /
`open()` 里）。`open()` 与 `HostKeyProbe` 都调 `SshHandshake`，区别只在
"校验之后要不要交出凭据"：`open()` 继续 `addPasswordIdentity + auth()`，取指纹入口到此为止。

⚠️ 这条约束有**结构性理由**，不是洁癖：两份拷贝最典型的分叉是
**"某一份忘了把拒绝翻译成 `NetconfHostKeyException`"** —— 于是身份可疑又被报成"连接失败"，
而这正是 `HostKeyVerifiers` 这一层存在的全部理由。

**这条由用例钉住**（`HostKeyProbeTest` 的结构断言）：上述三个名字在 main 里各恰好一处，
且取指纹入口里**没有**认证调用、**没有**"不校验"开关（按行判、跳过注释行）。

## 本笔**没有**做的事

- **没有**实现设备管理（那是 `t72` 设计的落地，尚未派）。
- **没有**改 `host/`、`app/`、`tools/`（面板与落地那一笔的范围）。
- **没有**新增任何"不校验对端"的开关（§9.2 的原话仍然成立）。
