# 封闭之后**仍然可达**的能力（盘点，供用户决策）

> 封闭（见 [README](README.md)）只解决一件事：**装/卸插件、改 DSH 构成**。
> 本文如实盘点封闭之后**仍然能碰**的东西。
> ⚠️ **我没有顺手把它们也关掉** —— 用户没要求，而且"AI 的能力"正是他要的。
> 这里只列事实 + 给出需要用户拍板的问题。
>
> 所有条目都有实测来源：会话工具表来自 `../dsh-seal-verify/evidence.md` §2（假模型收到的
> `tools` 数组，**运行期**证据）；界面条目来自同文件 §1 的 DOM 断言。

## 1. 会话里的**执行类工具**：24 个，全部还在

封闭后 Agent 手里的工具（运行期实测，**逐字**）：

```
bash  create_goal  edit  exit_plan_mode  get_goal  glob  grep  interrupt_agent
job_kill  job_list  job_output  list_agents  read  read_image  send_message
skill  subagent  subagent_fork  todo_write  update_goal  web_fetch  web_search
workflow  write
```

按能力归类（我的读法，供决策）：

| 类别 | 工具 | 意味着什么 |
|---|---|---|
| 本地执行 | `bash` | 能跑任意命令（含 `dsh plugin add`、`git`、`curl`）——**这是封闭最大的旁路**：有 `bash` 就能改 patch 文件 |
| 文件读写 | `read` `write` `edit` `glob` `grep` | 能读写工作区（含 `$DSH_HOME` 若在可写范围内） |
| 委派/编排 | `subagent` `subagent_fork` `list_agents` `interrupt_agent` `send_message` `workflow` | 能起子代理、跑工作流脚本 |
| 后台任务 | `job_list` `job_output` `job_kill` | 能起/杀后台作业 |
| 外部信息 | `web_search` `web_fetch` | **能出网**（数据外发的一个口子） |
| 技能 | `skill` | 能加载技能目录里的技能 |
| 目标/待办 | `create_goal` `get_goal` `update_goal` `todo_write` | 自我管理，无副作用 |
| 图片 | `read_image` | 读图片 |

⚠️ 其中 **`bash` + `write`** 合起来等于"能改 `$DSH_HOME/cordis.patch.yml`"，
即 §④ 里那条"封闭挡不住"的路 —— 只是从"点一下界面"变成"AI 自己动手"。
**如果用户要的是"连 AI 也改不了构成"，那必须另加手段**（见第 4 节的问题）。

## 2. 设置页仍然能改什么（实测导航）

设置里剩下的页：**通用设置 / 模型 / Agent 预设 / 打开配置文件**（后者的实测结果是
"**无法打开配置文件**"，即这条在当前环境里点不通，但按钮仍在）。

| 页 | 能改什么（实测页面上的条目） | 影响面 |
|---|---|---|
| **模型** | 添加/切换模型与提供商（含自定义 `baseURL` + API Key） | 决定 AI 用哪个模型/端点 ⇒ **数据去哪** |
| **通用设置** | 权限模式（实测"工作区内修改"）、语言、外观（浅色/深色/跟随系统）、字号、工作步骤展示详细度、快捷键（含编辑）、繁忙时的发送行为（排队发送）、性能与用量展示详细度、**"在使用官方模型 API 时上传 Session Log"** | 会话行为与会话内容**出网**开关 |
| **Agent 预设** | 在 标准模式 / PTC 模式 / 极简模式 之间切换（创造模式已被封闭层移除） | AI 的工具集与工作方式 |
| — | 侧栏/工作区：新会话、历史会话列表、工作区切换 | — |

## 3. 会话与界面层面

- **对话面可用（无模型时也能打开）**：实测输入面（`contenteditable`）在、提示文本
  "描述你想要构建的内容, / 调用指令, @ 文件或对话" 在 ⇒ `/` 指令、`@` 文件引用仍在。
- **会话历史**：实测侧栏列出了我验收时跑的那个会话（"封闭验收：请调用 plugin_manager"），
  说明会话持久化仍在（`session-persistence-jsonl` 没关）。
- **工作区**：可以切换工作目录（本次实测显示 `dshseal`）。

## 4. 不经过界面也仍然可达的路（有 shell 就行）

| 路径 | 实测/依据 | 说明 |
|---|---|---|
| `$DSH_HOME/cordis.patch.yml`（站点层） | **实测**：加回 `ui-plugin-manager` ⇒ Plugins 入口回归 | 站点层在封闭层**之后**应用 |
| `dsh ... --patch <file>`（CLI 覆盖层） | 本次验收就是这么把假模型接进来的 | 命令行加一层，优先级最高 |
| `dsh plugin --profile <name> add <路径>` | 装配脚本自己就在用 | 封闭层不拦 CLI |
| `settings.yaml` | **实测**：写它配默认模型**没有生效**（被 DSH 导入并重命名为 `settings.yaml.imported`；同进程内默认模型仍解析到旧 provider） | 想预置配置请用 patch 层，别指望 settings.yaml 的导入时机 |
| DSH 自身升级（pnpm 全局安装） | 与本层无关 | "仅在我们要求时才升级"要靠**变更流程**，不是靠 patch |

## 5. 我**没有**去关的东西（以及为什么不关）

终端/文件写入/子代理/工作流/网络搜索/技能、模型与端点设置、会话设置（权限/语言/外观/快捷键）、
预设切换（standard/ptc/minimal）、Session Log 上传开关、会话历史 —— **全部保留**。
理由：用户把 AI 当作"更自由化更灵活的管理方式"，收窄 AI 的能力需要**用户明确要求**，
不是执行者可以顺手做的决定。

## 6. 需要用户拍板的问题

1. **AI 能不能改自己的构成？** 现在能（`bash` + `write` ⇒ 可改 patch 文件）。
   若要禁止，得靠 `$DSH_HOME` 只读/专用用户（见下），而不是 patch 层。
2. **要不要收窄 AI 的工具集？**（例如去掉 `web_search`/`web_fetch` 的**出网**能力，
   或去掉 `workflow`）——现在 24 个工具全在。
3. **数据出网这件事要不要管？** 两个口子：模型页可填任意 `baseURL`；
   通用设置里有"上传 Session Log"。二者都影响"设备/会话信息去哪"。
4. **要不要在 NMLite 侧加审计**（谁在什么时候让 AI 跑了哪些工具）？
   现在 DSH 侧没有任何"操作留痕给 NMLite"的路子。
5. **唯一能真正封死的做法**（超出本笔范围，仅提出）：把 `$DSH_HOME` 交给专用用户/只读挂载，
   把"改文件"这条路也堵上；DSH 本身**没有**权限系统（已核实：全仓无白名单机制、
   也不提供只读锁定 —— profile 的 `cordis.yml` 每次启动被重写，设只读会 EACCES 启动失败）。
