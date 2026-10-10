/*
 * NMLite — P6 spike 客户端插件（**宿主侧半边**）
 *
 * ⚠️ 这个文件里没有一行业务逻辑，但**不能删**：
 *    插件的浏览器半边（`exports["./client"]`）是**通过宿主侧装载的包**被发现的
 *    （见 @deepseek-ai/dsh-client-ui-plan 的同名注释：
 *     "the empty apply exists so the plugin appears in the host cordis.yml / Loader;
 *      the browser half ships via exports["./client"], discovered through the
 *      package.json dsh.client declaration"）。
 *    也就是说：**先要在 profile 的插件表里挂上，浏览器那半才会被服务端清单收录。**
 */
export function apply() {}
