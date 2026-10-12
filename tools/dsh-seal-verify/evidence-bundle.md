# t46 DSH 交付形态：证据（原始输出，逐字抄）

> 用户问："实际环境部署时我需要做什么操作？DSH 需要现场从 npm 安装吗？"
> 答：**不需要**。现场只做四步（校验 → 解包 → 改一处配置 → 起进程）。
> 下面每一步都有实测输出。

---

## ① 出包（我们这边，允许联网）

```
▸ dsh       = …/@deepseek-ai/dsh@0.2.0-rc.2_…/lib/bin.js（0.2.0-rc.2）
▸ dsh 树    = /home/rainy/.local/share/pnpm/global/5（516M）
▸ node      = /home/rainy/.nvm/versions/node/v24.14.0/bin/node（v24.14.0，117M）
    ▸ 已铺封闭层：package.json + pnpm-workspace.yaml + cordis.patch.yml
    ▸ 安装插件：…/tools/dsh-spike-plugin
    dsh: warning: oecm-dsh-spike declares no dsh.bundle — installed as a plain dependency…
    ▸ 封闭层自检（应当全部 disabled，共 8 条）
       ✓ ui-plugin-manager  ✓ ui-settings-plugins  ✓ ui-settings-plugin-inventory
       ✓ plugin-manager     ✓ tool-plugin-manager  ✓ preset-cordis
       ✓ office-to-pdf      ✓ ui-sidebar-documentpreview
▸ 插件已是实体拷贝，pnpm 台账已清
▸ 剔除 146M  @deepseek-ai+libreoffice-kit-wasm@0.1.5（office-to-pdf 已在封闭层关闭）
▸ 体积拆分：
    OECM（app+插件） 9.1M
    DSH 依赖树        370M
    Node 运行时       117M
    DSH_HOME（profile）4.1M
▸ tar = 126M   85e51dd8e6d3dbf49fa790416673a9fd311f06d7553b201903d808e37e57ed2e  oecm-dsh-bundle-0.1.0.tar.gz
```

**bundle 实际大小（拆分）**：tar.gz **126 MB**（上面这一份就是**最终交付产物**：
sha256 `85e51dd8e6d3dbf49fa790416673a9fd311f06d7553b201903d808e37e57ed2e`，
§③ 的离线验收就是解**这一份**跑的） = OECM 9.1M + DSH 依赖树 370M + Node 117M + profile 4.1M
（未压缩 ~500 MB；剔除 146M wasm 前后差 **146 MB**）。

## ② `link:` 已消除（证据）

现场目录（解包后）的三条断言：

```
$ grep -rIl "link:" <SIM> --exclude-dir=node_modules --exclude-dir=.pnpm --exclude='*.md'
(空)
$ find <SIM> -type l -lname '*NMLite*'
(空)
$ readlink <SIM>/dsh-home/profiles/oecm/node_modules/oecm-dsh-spike
(空 —— 不是符号链接)
$ python3 -c "import json;d=json.load(open('<SIM>/dsh-home/profiles/oecm/package.json'));print(d.get('dependencies'))"
{}                       ← 依赖项已删；且 'link:' in json → False
```

> ⚠️ 第一版出包留有 `pnpm-lock.yaml`（里面记着装配期的路径依赖）与手册正文里的字面量，
> 两者都会被 `grep -r "link:"` 命中 —— 已分别**删除 lock** 与**改写手册措辞**，
> 现在现场目录的 grep **真的为空**（deploy 脚本的自检也排除了 `*.md`，注释里说明了原因）。

## ③ ★★ 决定性验收：离线 + 不依赖仓库

> ⚠️ **沙箱限制（如实说明）**：本会话的 bash 每次调用都跑在 `--tmpfs /tmp` 的沙箱里
> （`/tmp`、`/dev/shm` 每次调用重置），而 `/home/rainy` 只读 ⇒
> 任务要求的 `/tmp/deploy-sim` 无法跨调用存在。退而用**工作区内、被 gitignore 的**
> `.deploy-sim/` 作为现场目录，并用**更强的**独立性证据补上（见 ④ 的变异测试）。

部署（现场四步中的三步，用交付包里的脚本）：

```
$ tools/dsh-deploy.sh .bundle-out/oecm-dsh-bundle-0.1.0.tar.gz <SIM> \
    --api-base http://127.0.0.1:3922 --token-file <SIM>/dsh-home/oecm-api-auth.tsv \
    --web-port 3922 --dsh-port 3099
▸ 校验 .bundle-out/oecm-dsh-bundle-0.1.0.tar.gz
oecm-dsh-bundle-0.1.0.tar.gz: 成功
▸ 解包到 <SIM>
    已写站点层：<SIM>/dsh-home/cordis.patch.yml（apiBase=http://127.0.0.1:3922）
▸ 已生成 <SIM>/oecm/app.properties（⚠️ 现场还需要按真机补 devices.* / admission.*）
▸ 自检：link: / 指向仓库的符号链接
  ✓ 没有 link:
  ✓ 没有指向仓库的符号链接
```

**用交付包里的 OECM + 交付包里的插件 jar + 交付包里的判据 YAML**（指向内网假设备 `real-field`）：

```
$ <SIM>/bin/oecm --config=<SIM>/oecm/app.properties serve --check=MOCK1 --wait-millis=…
只读 HTTP 面：http://127.0.0.1:3922/api/inspection-report（Bearer 令牌；文件 <SIM>/dsh-home/oecm-api-auth.tsv）
$ curl -H "Authorization: Bearer …" http://127.0.0.1:3922/api/inspection-report
HTTP=200
counts: {'checksWithResults': 8, 'results': 1727, 'fail': 1, 'notRun': 4}
每项条数: [12, 11, 284, 284, 284, 284, 284, 284]
```

**用交付包里的 Node + DSH + DSH_HOME 起 DSH，并把网络打断**（假代理：任何取包尝试都会响亮失败）：

```
$ http_proxy=http://127.0.0.1:1 https_proxy=http://127.0.0.1:1 \
  HTTP_PROXY=http://127.0.0.1:1 HTTPS_PROXY=http://127.0.0.1:1 \
  npm_config_registry=http://127.0.0.1:1 \
  DSH_HOME=<SIM>/dsh-home <SIM>/bin/dsh --profile oecm --port 3099 --no-open
dsh web: http://127.0.0.1:3099/?token=…
```

同样的假代理下 `--dump-config` 的封闭层自检：

```
   封闭层 8 条: ✓ 全部 disabled
```

**面板（DOM 断言，浏览器驱动不参与被测进程）**：

```
侧栏: ["OECM"]                                    ← 封闭生效：没有 Plugins 入口
计数: "后端给的计数：checksWithResults=8 · results=1727 · fail=1 · notRun=4"
折叠区块: 8                                        ← t41 的折叠仍在
点状态: ["error","done","done","done","idle","done","done","idle"]   ← t42 的红/绿/灰仍在（第 11 项 idle=灰）
时间戳: "巡检开始 2026-10-11 23:17:57"              ← 本地时区格式仍在
记号(**)数: 0                                      ← t39/t43 的"渲染文本不许有记号"仍在
errors: （空）
```

截图：`evidence/deploy-panel-offline.png`（这一屏是**交付包离线跑起来**的面板）。

## ④ ★ 独立性变异：把仓库里的插件目录**改名**，面板照常

"没有仓库依赖"这件事，除了"没有 link: / 没有指向仓库的符号链接"，还做了一个**更强**的验证：
把仓库里的插件源码目录**改名**（等于让那条路径彻底不存在），再**重启离线跑着的 DSH**：

```
$ mv tools/dsh-spike-plugin tools/dsh-spike-plugin.RENAMED-FOR-TEST
$ http_proxy=http://127.0.0.1:1 … DSH_HOME=<SIM>/dsh-home <SIM>/bin/dsh --profile oecm --port 3099 --no-open
dsh web: http://127.0.0.1:3099/?token=I3Pp5vEJAyKIEJQ_kAAU4qXQ5kIy-hRSKybpUlnGD3s

=== ★ 独立性变异后的面板（仓库插件目录已改名 ⇒ 若靠仓库就该空/报错）===
{"侧栏":["OECM"],
 "计数":"后端给的计数：checksWithResults=8 · results=1727 · fail=1 · notRun=4",
 "折叠区块":8, "错误":null}
```

⇒ 交付包用的是**它自己那份拷贝**，与仓库路径无关。（测完已把目录名还原。）

## ⑤ 那 146 MB：结论与理由（**与最初线索不同**）

| 问题 | 结论 |
|---|---|
| 是谁引入的？ | **不是** `documentpreview`。实测链路：`@deepseek-ai/dsh` → `dsh-office-to-pdf` → `libreoffice-kit` → **`libreoffice-kit-wasm`（146 MB）**；`dsh-skill-office` 也依赖它 |
| 安装期能省吗？ | **不能**。pnpm 装的是**包声明的依赖**，而 `office-to-pdf` 是 `@deepseek-ai/dsh` 的**普通依赖**（`optionalDependencies: None`、peer 里也没有它）⇒ 正常安装路径必然下载 |
| 那怎么办？ | **不改 DSH 的依赖声明**（那是 fork，代价远大于 146 MB）。做法是：把两个消费者（`office-to-pdf`、`ui-sidebar-documentpreview`）**在封闭层关掉**（我们不做文档转换/预览），然后**从我们的交付包里剔除那个包目录**，并实测密封组合仍能启动、面板仍能渲染真报告 |
| 代价（如实写） | 将来若要用 Office 转换/文档预览，**必须重新出包**；`--keep-office-wasm` 可保留它 |

## ⑥ 版本锁定

`<SIM>/manifest.json`（随包）：

```json
{"bundle":{"name":"oecm-dsh-bundle-0.1.0","version":"0.1.0","builtAt":"…","gitRev":"…"},
 "dsh":{"version":"0.2.0-rc.2","launcher":"dsh/node_modules/@deepseek-ai/dsh/lib/bin.js"},
 "node":{"version":"v24.14.0","binary":"node/bin/node"},
 "profile":"oecm","officeWasmPruned":true,
 "why":"DSH 是预览版且产物协议没有版本兼容契约（t31 核实）⇒ 升级是受控变更；tools/dsh-spike-plugin 就是为此留的回归探针。"}
```

## ⑦ 出包/部署脚本自己踩的三个坑（都已修，留给下一个人）

1. **`jsx` 之外的第一类坑：bash 的 `true` 不是 Python 字面量** —— 生成 manifest 时直接插进
   Python 源码 ⇒ `NameError`；改成先转 `True/False` 再插。
2. **硬编码主类名**：`bin/oecm` 写死了 `com.nmlite.app.MainKt`，而项目已改名为 `com.oecm.*`
   （同一件事还波及配置键前缀 `nmlite.*` → `oecm.*`，写错**不报错**、只会"配置全是空的"）。
   现在改为直接调 installDist 自带的 `bin/app`（classpath 与主类由构建期生成，**改名免疫**），
   模板键名也改成 `oecm.*`。
   ⚠️ 这两处都是"**只有真起进程才暴露**"的错 —— 也正是"必须端到端跑一遍"的理由。
3. **自检脚本的前置检查**：`$APPDIST` 拼错（`set -u` 直接炸），改成检查 `app/bin/app` 可执行。

## ⑧ 现场手册

[`docs/现场部署-运维手册.md`](../../docs/现场部署-运维手册.md)：前置（含 **JRE 17+** 这一条 ——
DSH 是 Node 应用、**OECM 是 JVM 应用**，交付包不含 JRE）、四步部署、起停、
**"面板里没有 OECM 入口"这类静默失效先看什么**（这是最坑的一类：`--dump-config` 照样退 0）、
体积拆分、146 MB 的结论、升级为什么必须受控。
