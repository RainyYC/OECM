package com.oecm.app

import java.nio.file.Path

/**
 * 把一个 [Path] 安全地嵌进 `.properties` 文本里。
 *
 * ⚠️⚠️ 【为什么需要它：Properties 的转义陷阱 —— 已在 Windows 上真实踩到】
 *
 * `java.util.Properties.load` 把 `\` 当**转义引导符**。Windows 路径里满是反斜杠，
 * 于是直接把路径拼进 properties 文本会得到**被改坏的值**。以下全部是实测结果
 * （不是推测，见 docs/运行与运维.md 的说明）：
 *
 * ```
 *     C:\net\oecm\plugins  →  C:<LF>etoecmplugins   （\n 已知 ⇒ 真换行；\o/\p 未知 ⇒ 反斜杠被静默丢掉）
 *     ⚠️ 路径示例按「含哪个转义」挑，不按项目名挑（原因见 AppConfig 同一段注释）。
 *     C:\temp\x          →  C:<TAB>empx             （\t 是已知转义）
 *     C:\Users\rainy     →  C:Users<CR>ainy         （\r 是已知转义）
 *     C:\data\x          →  C:datax                 （未知转义 ⇒ 反斜杠被【静默丢掉】）
 * ```
 *
 * 换成正斜杠就没这个问题 —— Windows 的路径 API 同样接受 `/`：
 *
 * ```
 *     C:/oecm/plugins  →  C:/oecm/plugins       ✓
 * ```
 *
 * 这也正是给运维的建议（见 `docs/运行与运维.md`）：**properties 里的路径写正斜杠**；
 * 或者改用环境变量（`OECM_*` 不做任何转义处理）。
 *
 * ⚠️ 本函数存在的意义是让"拼 properties 文本"这件事**只有一处写法**，
 *    而不是每个用例各自记得转义 —— 那是注定会漏的（本仓第一次就漏了 3 处，
 *    其中 2 处被内网报出来、1 处是排查时顺带发现的）。
 */
internal fun Path.asPropsValue(): String = toString().replace('\\', '/')
