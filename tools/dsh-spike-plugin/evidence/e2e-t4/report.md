# t4 端到端验收：真实加设备 + 写凭据 + 失败补偿 + 清理

时间：2026-10-21 17:03–17:20（+08:00）
后端：`app/build/install` 现役 JVM（pid 932352，`/tmp/d-app.log`，本次会话日志 0 条 ERROR/Exception）
面板：DSH `--profile oecm --port 3098`（`DSH_HOME=.dsh-home`），浏览器会话 `agent-browser --session t4`
被测目标：mock 设备 `127.10.0.12:8300`，口令取 `~/.oecm-mock-access/device-credentials.txt` 的 `oxc-b` 行

## 基线（17:05:33）

- `oecm-devices/`：`1.properties`(252B, md5 83bd2f5e…) + `b.properties`(252B, md5 84d75ad0…) + `probe-known_hosts`(0B)
- `oecm-credentials.tsv`：md5 5e8fec77…，id = {1, b}
- `GET /api/devices` → `count 2`：1 CONFIRMED PRESENT、b CONFIRMED PRESENT

## ① 真实加设备（面板三步向导 → 完成）

| 步骤 | 面板钩子 | 实测请求 | HTTP |
|---|---|---|---|
| ① 连接信息 → 下一步 | `wizard-next-1` | **无请求**（本地校验） | — |
| ② 指纹 → 勾选核对 → 下一步 | `wizard-ack` / `wizard-next-2` | `POST oecm/devices/trust/probe-host` | 200 |
| ③ 测试连接 | `wizard-test` | `POST oecm/devices/credentials/test-host` | 200 |
| ③ 完成 | `wizard-finish` | `POST oecm/devices` → `POST oecm/devices/credentials` | 200 → 200 |

- 一次性 id：`e2e-t4-170647`；第②步指纹 `SHA256:02ivIgBkH3kYQuw6jKjIFa2UH9ks+0OE69WKKIWV2oo`
- 第③步文案：「测试通过」（`data-cred-state=passed`），完成按钮由 disabled 转 enabled
- 完成后后端：`e2e-t4-170647 CONFIRMED PRESENT`；文件 `e2e-t4-170647.properties`(264B) 落盘；`oecm-credentials.tsv` 新增该 id
- 完成屏：`wizard-done-card` →「回到设备列表」→ 清单页 3 行，含 `e2e-t4-170647 … 已确认信任 已配置`（截图 02）

## ② 409（预期行为，不是失败）

用已存在的 id `e2e-t4-170647` 重走三步：第③步 `POST oecm/devices` → **409**，无 credentials 请求、无重试。
面板停在第③步（`data-wizard-step=3`），`wizard-note` 原文：
「该设备 id 已被占用（创建者 operator，时间 2026-10-21T09:09:48.218431171Z） 请回到第 ① 步换一个设备 id.」+ 出口「← 改设备 id」（`wiz-back-to-conn`）。
设备表/凭据库与 ① 之后逐字相同（截图 03）。

## ③ 补偿（写凭据失败 ⇒ 撤销刚创建的设备）

**(a) 面板路径**（凭据 POST 在浏览器层注入失败，创建与 DELETE 都是真请求）：
`POST oecm/devices` 200 → 凭据写入失败 → `DELETE oecm/devices?id=e2e-t4-comp2-1715` **200**。
面板文案：「…认证失败… 凭据没有写入，刚创建的设备已撤销，设备表里不会留下半台设备。」停在第③步，完成屏不出现。
表：无 `e2e-t4-comp2-1715.properties`，凭据库无该 id（截图 04）。

**(b) 全真实 HTTP 序列**（不用注入）：
`POST /api/devices`（带 hostKey）→ **200 state=CONFIRMED**；`POST /api/devices/credentials` 用错口令 → **422 credential_auth_failed**；
此时**确实**存在半台设备（文件在、凭据 0 行）⇒ `DELETE /api/devices?id=` → **200**，文件消失、凭据仍 0 行。

## ④ 清理与基线回归（17:17:10）

`DELETE /api/devices?id=e2e-t4-170647` → 200；`DELETE /api/devices?id=e2e-t4-comp-1713` → 200。
最终快照与基线 `diff` **IDENTICAL**：
- 设备表 2 个 properties，md5 逐个等于基线；`probe-known_hosts` 仍 0B
- `oecm-credentials.tsv` md5 = 5e8fec77…（与基线相同），id = {1, b}
- `GET /api/devices` → count 2，均 CONFIRMED PRESENT
- 面板清单：`共 2 台 · 已确认 2 · 待确认 0`（截图 05）

## 没验证到的 / 观察

- 面板路径那次「写凭据失败」是**浏览器层注入**的（后端没有真的拒绝），面板的失败分支与 DELETE 是真的；全真实的失败分支由 (b) 的 HTTP 序列覆盖（没有经过面板 UI）。
- 浏览器里 `agent-browser click <ref>` 点面板按钮无效（`add-device` 例外），改用 `eval` 派发 `.click()`；`network route --body` 在本机不生效（拦截不到请求），故改用 `window.fetch` 注入。
- 17:10 左右 3098 实例曾被重启（队友验收），第①轮完成屏读取后页面面板消失；17:19 又重启一次（pid 970628）。页面消失与实例重启时间吻合，未单独判定为面板缺陷。
- **全量回归的诚实口径**：
  - `tools/verify.sh --all` 第一次（17:20）撞并发构建 ⇒ `:app:test` 在测试发现阶段 `NoClassDefFoundError: com/oecm/app/AppConfig`（构建竞态，不是代码）。
  - 第二次 `--all` 报「1346 用例 / 0 失败 / ✓ 全绿」，但 10 个 `:test` 全是 **FROM-CACHE**（1s、0 条 FROM-CACHE 之外的执行）⇒ 那是**假绿**，没有采纳。
  - 真跑（`--no-build-cache`，先删 `*/build/test-results/test`）：`:app:test` **283** / 其余 9 模块 **1063** ⇒ **1346 用例 / 0 失败 / 0 跳过**。这是**当前工作树**（含 t1/t2 未提交改动）的数字。
  - 面板侧：`node scripts/bundle.mjs --check` exit 0（270800 字节、4049 个字面量无 markdown 记号）；`node --test test/*.test.mjs` **153 / 153**。
- 并发构建确实会互相踩：一次 `--no-build-cache` 全量跑在 `:app:test` 中途被 `java.io.EOFException` 打断（同一时刻有另一个 Gradle 构建在跑）。改成"单模块、静默时跑"后全部通过。
- 后端进程未重启（本次没有重建 `app/build/install`）；DSH 3098 实例被队友重启过两次（17:10 左右、17:19），与本次代码无关。
