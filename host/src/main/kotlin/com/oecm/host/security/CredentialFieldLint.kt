/*
 * OECM — host
 * 凭据字段名的 lint：**一处正则**，三个入口共用（§9.2 的"凭据不落文档 / 不落配置文件"）
 *
 * ============================================================================
 * 【为什么它必须是一处】
 *
 *  §9.2 在配置层已经有一条硬防线（`AppConfig` 的 `CREDENTIAL_KEY` 正则）：任何形如
 *  `password|passwd|pwd|secret|token|credential|private_key|api_key` 的**键名**一律拒绝，
 *  只豁免 `devices.<id>.credential.(storeKey|env)` 这两个**引用**键，且豁免键的**值**
 *  还要过"引用标识符"形状 —— 否则 `storeKey=MyP@ssw0rd` 会绕过 §9.2 **而防线看起来还在**。
 *
 *  ⚠️ 那条防线的价值全在"**每一个能落盘的地方都被它管着**"：
 *    · 配置文件（`oecm.properties`）        ← 已有
 *    · ★ **动态设备表文件**（t74 新增）      ← 本文件让它也过同一条正则
 *    · ★ HTTP 请求体里"走错门"的口令        ← 本文件让非凭据路由也过同一条正则
 *  若这三处各写一份正则，最典型的分叉是"新入口漏了一个词"（比如只写 password 漏掉 pwd）
 *  —— 而漏掉那一处的症状是**口令进了文件，防线看起来完好**。
 *
 * ============================================================================
 * 【它不做什么】
 *
 *  · 它**不**判断值像不像口令（那是 `AppConfig` 里"豁免键的值必须是引用标识符"那条，
 *    语义不同：那条判的是**值**，本文件判的是**键名**）。
 *  · 它**不**读、不打印、不比较任何值 —— 收到的东西只用来决定"拒绝还是放行"。
 *    报错信息由调用方拼，且**必须**不含该值（既有 lint 已经写明这条纪律）。
 * ============================================================================
 */
package com.oecm.host.security

/** 凭据字段名的识别（§9.2）。刻意宽松：宁可误拒一个键，也不能漏放一个口令。 */
object CredentialFieldLint {
    /**
     * 命中即拒绝的**键名**模式。
     *
     * ⚠️ 与 `AppConfig` 里那条保持**逐字一致**（同一份字符串，不是"看起来差不多"）。
     */
    val KEY_PATTERN: Regex =
        Regex(
            "(?i)(password|passwd|pwd|secret|token|credential|private[-_.]?key|api[-_.]?key)",
        )

    /** 设备档案里**允许**的凭据**引用**键（R13 定稿布局）。 */
    val CREDENTIAL_REFERENCE_KEY: Regex = Regex("^devices\\.[^.\\s]+\\.credential\\.(storeKey|env)$")

    /** 动态设备表文件里允许的键（**一个都不是凭据**）。 */
    val DEVICE_TABLE_ALLOWED_KEYS: Set<String> =
        setOf(
            "id",
            "host",
            "port",
            "fingerprint",
            "createdAt",
            "createdBy",
            "source",
        )

    /** @return 命中的键名（调用方据此报错，**不得回显值**）；null = 干净。 */
    fun firstOffendingKey(keys: Iterable<String>): String? = keys.firstOrNull { KEY_PATTERN.containsMatchIn(it) }

    /**
     * 设备表文件：任何一个不在白名单里的键都拒绝。
     *
     * ★ 白名单而不是黑名单：设备表的**形状是我们定的**，没有"未知键也要容忍"的理由；
     *   而白名单顺带把"口令形状的键"全挡在外面（它显然不在白名单里）。
     */
    fun unknownKeys(keys: Iterable<String>): List<String> = keys.filterNot { it in DEVICE_TABLE_ALLOWED_KEYS }

    /**
     * HTTP 请求体：**除凭据路由外**，任何路由的字段名命中即拒。
     *
     * @return 命中的字段名；null = 干净。
     */
    fun firstOffendingBodyField(fields: Iterable<String>): String? = firstOffendingKey(fields)
}
