# NMLite 的**封闭 DSH**（profile + 装配脚本）

> 用户的要求（原话）：
> "这个 dsh 应该是在**系统中封闭**的，**仅在我们软件系统要求时才会有 dsh 升级 / 插件增删之类的操作**，
> 而不是像正常 dsh 一样是一个通用的。"

本目录是这条要求的落地物：**封闭层（profile patch）+ 装配脚本**。
验收证据见 `../dsh-seal-verify/evidence.md`；**封闭之后还能碰什么**见 [still-reachable.md](still-reachable.md)。

## ① 目录里有什么、为什么

| 文件 | 作用 |
|---|---|
| `package.json` | `dsh.profile.bundles` = `dsh-base` + `dsh-web-app`（我们只要这两个 bundle） |
| `cordis.patch.yml` | ★ **封闭层**：本配置就是"封闭"本身（下面逐条列） |
| `pnpm-workspace.yaml` | 与 DSH 随包模板一致（`nodeLinker: hoisted` 是 DSH 解析插件名的前提） |
| （**没有** `cordis.yml`） | ⚠️ 它由 DSH **每次启动重写**；提交它没有意义，设只读会让启动 EACCES 失败 |

放在 `tools/dsh-profile/` 的理由：`tools/` 已经是"DSH 侧集成物"的所在地
（`tools/dsh-spike-plugin/` 是那个客户端插件），封闭层与它同属"怎么把 DSH 装成我们的内部组件"。
不放 `app/`：它不是 NMLite 的发行物，而是**部署形态**。

## ② 封闭层到底关了哪些 row（逐条）

| row id | 是什么 | 封闭后 | 依据 |
|---|---|---|---|
| `ui-plugin-manager` | 侧栏的 **Plugins 页**（能装/卸/启停插件） | `disabled: true` | 封闭的核心目标 |
| `ui-settings-plugins` | 设置里的 **插件** 页 | `disabled: true` | 同上（少关一个就还有一条路） |
| `ui-settings-plugin-inventory` | 设置里的 **插件清单** 页 | `disabled: true` | 同上 |
| `plugin-manager` | 宿主侧**插件管理服务**（enable/disable/watch） | `disabled: true` | 装/卸的执行体 |
| `tool-plugin-manager` | 给 Agent 的 `plugin_manager` 工具 | `disabled: true` | 顶层本来就 disabled，这里**显式再钉一次**（不依赖上游默认值） |
| `preset-cordis` | **Creator preset**（唯一在 profile 模式下启用 `tool-plugin-manager` 的 preset，还带 `tool-cordis`） | `disabled: true` | preset 的嵌套 row 改不到 ⇒ 整档关 |

**刻意保留**（用户要的能力，不在"封闭"范围内）：

- `ui-conversation`：对话面是 AI 的入口 —— 用户把 AI 当作"更自由化更灵活的管理方式"。**无模型时也能打开**（已实测）。
- `preset-standard` / `preset-ptc` / `preset-minimal`：它们的嵌套 `tool-plugin-manager` 本来就是 `disabled: true`，
  且是常规执行能力（终端/子代理/工作流/网络搜索…）。**注意**：这里的判断不是"顺手关掉更安全"——
  用户明确要 AI 的能力，**能力盘点交给用户决定**（见 still-reachable.md）。
- 其它一切执行类工具与设置页。

## ③ 怎么装配、怎么启动

```bash
# 装配（幂等）：DSH_HOME 指到**我们自己的目录**（这是封闭的前提）
NMLITE_API_TOKEN_FILE=/abs/path/api-auth.tsv \
  tools/dsh-assemble.sh /srv/nmlite/.dsh-home
```

装配脚本做四件事（每一步都有理由）：

1. **profile 不存在就由随包 web 模板创建**（bundles 的安装交给 DSH 自己走 pnpm）；
   已存在就复用 —— `cordis.yml` 由 DSH 自己维护，**脚本不碰它**。
2. 把我们仓库里的三样铺进 `$DSH_HOME/profiles/<name>/`（`package.json` / `pnpm-workspace.yaml` / `cordis.patch.yml`）。
3. **装我们的插件**：`dsh plugin --profile <name> add <本地目录> --store-dir=$DSH_HOME/store --cache-dir=$DSH_HOME/pnpm-cache`
   —— ⚠️ 不带这两个参数时它会写**真实 pnpm store**，只读环境直接 `EROFS`（t31 踩过）。
4. 写**站点层** `$DSH_HOME/cordis.patch.yml`：插入我们的插件 row + 它的两样配置
   （`apiBase` 与**令牌文件路径**——不放令牌本体，写了令牌本体会被插件启动即拒绝）。

启动：

```bash
DSH_HOME=/srv/nmlite/.dsh-home node <0.2.0-rc.2 的绝对路径>/lib/bin.js --profile nmlite --port 3099 --no-open
```

⚠️ **发行必须钉死 launcher**：本机 PATH 上的 `dsh` 是 **0.1.2-rc.1**（没有 `--from-default-profile`），
pnpm 全局装的才是 **0.2.0-rc.2**。装配脚本会**校验版本**并在不符时退出（避免"装出来的东西不可复现"）。

## ④ 封闭能挡什么、**挡不住**什么（★ 这一节最重要）

**能挡**：**界面与会话里的**插件管理动作。

- 侧栏不再有 Plugins 入口；设置里不再有插件页/插件清单页（实测：`aside/nav` 里只剩 `NMLite`；
  页面文本里**一处**"插件"都没有）；
- 客户端 roster 里**根本不含** `ui-plugin-manager` 的 bundle（实测：59 条清单里没有它）
  —— 不是"入口被隐藏"，是**这半边没被分发给浏览器**；
- Agent 的会话工具注册表里没有 `plugin_manager`（实测 24 个工具，强行调用返回
  `Error: unknown tool "plugin_manager"`）；
- Agent 预设列表里不再有**创造模式**（cordis）（实测只列 标准模式 / PTC 模式 / 极简模式）。

**挡不住**（DSH 本身没有权限系统，patch 是**配置层**）：

- 有文件写权限的人改 `$DSH_HOME/cordis.patch.yml`（站点层在封闭层**之后**应用）
  或加 `--patch`、或直接跑 CLI（`dsh plugin add` 对我们的 profile 照样有效）⇒ **封闭即被解除**。
- ★ **实测**（`evidence.md` §4）：在站点层加 `- id: ui-plugin-manager` + `disabled: false` 重启后，
  侧栏的 **Plugins 入口回来了**（`sidebar = ["NMLite","插件"]`）。拿掉那段又恢复封闭。
  这是**如实记录**：本层不是"防篡改"，它防的是"界面/会话里的顺手操作"，不是"手里有 shell 的人"。
- 上游自己也可能引入新的插件管理入口（升级时变了不会报错）。

⇒ 因此**发行方式**才是真正的边界：`$DSH_HOME` 由我们持有、以只读或专用用户跑、
配置文件不进运维的写路径。**本层只是把"随手就能改"变成"必须动文件/命令行"**。

## ⑤ 一个要记住的坑（自检脚本自己错了）

装配脚本最后会 dump 一次合成结果，逐条检查 6 个 row 是否真的 `disabled`。
第一版写成 `node ... --dump-config | python3 - <<'PY'` —— **heredoc 占用了 stdin**，
python 读到的其实是脚本本身，于是自检**全部 ✗**（而封闭其实是好的）。
现在改成"先落临时文件再解析"。教训与 §④ 同源：**检查器也会撒谎，所以检查器要有证据**。
