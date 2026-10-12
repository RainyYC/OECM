# DSH 封闭验收：证据（原始输出，逐字抄）

本目录的 `fake-model.mjs` 是验收用的**假模型**（OpenAI 兼容的 `/v1/chat/completions`）。
它存在的唯一理由：**"Agent 手里还有没有 `plugin_manager`"是运行期事实**——
dump 配置只能看到 row 的 disabled，看不到工具注册表。而模型收到的请求里就有 `tools` 数组。

环境（与 t31/t33 同一套隔离手法）：

- DSH：`DSH_HOME=<worktree>/.probe-dsh node <0.2.0-rc.2 绝对路径>/lib/bin.js --profile nmlite --port 3099 --no-open`
- 假模型：`node tools/dsh-seal-verify/fake-model.mjs --port 3931 --log .probe-fake.jsonl [--probe-tool X]`
- 浏览器：`agent-browser`（`HOME`/`XDG_RUNTIME_DIR`/`TMPDIR` 指向 `.probe-dsh`）
- NMLite：`check run PORT1 --mock` 停驻在 3921（t33 的验收夹具；生产上没有这个手段）

**用的 dsh**：`/home/rainy/.local/share/pnpm/global/5/.pnpm/@deepseek-ai+dsh@0.2.0-rc.2_1fba91b8fed091b0055a23ea531d7f52/node_modules/@deepseek-ai/dsh/lib/bin.js`
（`--version` → `0.2.0-rc.2`。⚠️ PATH 上的 `dsh` 是 `0.1.2-rc.1`，**一次都没用**。）

---

## 1. 能起来 + 界面里没有 Plugins 入口 + 对话面仍在 + 面板仍渲染真报告

启动输出（**没有** "did not activate" 警告）：

```
dsh web: http://127.0.0.1:3099/?token=dGaHpLmznDT760Rrt984qPy6x21lQQAp-eahEe_cqTA
```

**侧栏**（`aside button, nav button` 的 aria-label / 文本）：

```
["NMLite"]
```

**页面上"插件"二字出现的位置**（逐处上下文）：

```
[]
```

**关掉首启提示后**：

```
{ "sidebar": ["NMLite"], "pluginsWord": false,
  "composer": 1,                     ← 对话面在（contenteditable），无模型也能打开
  "prompt": true }                   ← "描述你想要构建的内容, / 调用指令, @ 文件或对话"
```

**设置页导航**（封闭后剩下的页）：

```
["通用设置", "模型", "Agent 预设", "打开配置文件"]      ← 没有「插件」/「插件清单」
```

**Agent 预设页列出的 preset**（逐字）：

```
内置 | 标准模式 | 新任务默认 | standard | 处理代码、文件和资料，适合大多数任务…
内置 | PTC 模式 | ptc | 包含标准模式的所有能力，更适合批量调用工具…
内置 | 极简模式 | minimal | Agent 仅使用终端工具完成任务…
```

★ **创造模式 / cordis 不在列表里** —— 封闭层关掉 `preset-cordis` 的效果直接反映到界面上。
（⚠️ 页面顶部那句说明文案里还写着"扩展 DSH 的能力用「创造模式」"——那是 **DSH 自己的文案**，
它引用的 preset 已被我们关掉。不影响功能，但读起来会困惑；我们不改已安装的 DSH。）

**客户端 bundle 清单**（服务端渲染的 HTML 里 `plugins/??…`）：

```
bundle 条目数: 59
含 ui-plugin-manager: False           ← 不是"入口被藏起来"，是这半边**没被分发**
含 ui-conversation:   True
含 nmlite-dsh-spike:  True            ← 我们的插件仍在
```

⚠️ 页面源码里仍能 grep 到字符串 `@deepseek-ai/dsh-client-ui-plugin-manager`（4 处），
但那是**别的客户端插件在 `inject` 里声明依赖它**（如 `ui-settings-agent-loop` 的 inject 列表），
不是它的 bundle 被装载。**运行期无报错**：

```
$ agent-browser errors      → （空）
$ agent-browser console     → （空）
```

**我们的面板仍是真报告**（封闭不破坏 t33/t35 的链路）：

```
{ "counts": "后端给的计数：checksWithResults=8 · results=95 · fail=5 · notRun=4",
  "checks": 8, "pass": 37, "fail": 5, "observed": 12, "notRun": 4 }
```

截图：`.probe-seal-final.png`（侧栏只有 NMLite）、`.probe-seal-panel.png`（真报告）、
`.probe-seal-settings.png`（设置页导航与预设列表）。
（截图留在验收现场的文件名里，未随仓库提交——它们是过程图，正文的逐字断言才是判据。）

---

## 2. ★ `plugin_manager` 工具不可用（**运行期**实测，不是读码）

方法：把默认模型指到假模型（`--patch` 覆盖层：`llm-pi-ai.providers.nmlite-fake` +
`agent-default-model`），跑一次 headless 会话；假模型在**带工具的 Agent 轮**上
**强行**发一个对 `plugin_manager` 的 tool_call（不管它有没有被广告出来），并记录两件事：
`tools` 数组里有哪些工具、宿主对这次调用的回应。

封闭 profile 的记录：

```
kind=tool-turn  tools= 24  plugin_manager=无
kind=after-tool tools= 24  plugin_manager=无
   ← 工具结果：Error: unknown tool "plugin_manager"
```

24 个工具（逐字）：`bash create_goal edit exit_plan_mode get_goal glob grep interrupt_agent
job_kill job_list job_output list_agents read read_image send_message skill subagent
subagent_fork todo_write update_goal web_fetch web_search workflow write`
—— 明细见 [../dsh-profile/still-reachable.md](../dsh-profile/still-reachable.md) §1。

**灵敏度对照**（证明"看不见"不是因为我的观测手段瞎）：
把同一个假模型改成探测 `bash`（一个**确实存在**的工具）并带上参数：

```
$ node fake-model.mjs --probe-tool bash --probe-args '{"command":"echo probe-ok-marker"}'
kind=tool-turn  tools= 24  bash= 有
   ← 工具结果：Error: invalid arguments: missing required property "description"
```

⇒ 工具**真的被调用到了**（被真正的 `bash` 实现校验了参数）。
所以"`plugin_manager` 未出现在 `tools` 里、且强行调用得到 `unknown tool`"是**真实的不可用**。

⚠️ 过程中一个**失败的控制组**也如实记下：我试着把 `preset-cordis` 做成默认 preset
（对照"未封闭时它能用"），新建的 preset row 卡在
`pending (waiting for service: agentPresets)`，没能激活 ⇒ 该控制组**没做成**，
改用上面的 `bash` 灵敏度对照。

---

## 3. 三条硬性验收（能起/没入口/工具不可用）与其它

| 验收 | 结果 |
|---|---|
| 封闭 DSH 能起来 | ✓ 启动无警告、无报错（见 §1） |
| 界面没有 Plugins 入口 | ✓ 侧栏只剩 `NMLite`；设置里无插件页；页面文本无"插件"；客户端清单不含该 bundle |
| `plugin_manager` 工具不可用 | ✓ 运行期：不在 `tools` 里；强行调用 → `Error: unknown tool "plugin_manager"` |
| 我们的 NMLite 面板仍在且渲染真报告 | ✓ 8 项 / 95 条 / FAIL 5 / OBSERVED 12 / notRun 4 |
| 对话面仍在（无模型可打开） | ✓ `contenteditable` 在、提示文本在、无模型时首启弹窗可"稍后配置" |
| 创造模式（cordis）从预设列表消失 | ✓ 只列 standard/ptc/minimal |

---

## 4. ★ 反向验证：手改站点层能不能把 Plugins 入口加回来

在 `$DSH_HOME/cordis.patch.yml`（站点层，**在封闭层之后**应用）追加：

```yaml
- id: ui-plugin-manager
  disabled: false
- id: ui-settings-plugins
  disabled: false
- id: ui-settings-plugin-inventory
  disabled: false
```

dump 合成结果：

```
ui-plugin-manager              disabled: false      ← 被翻回来了
ui-settings-plugins            disabled: false
ui-settings-plugin-inventory   disabled: false
plugin-manager                 disabled: true       ← 这三条我没加，仍是封闭状态
tool-plugin-manager            disabled: true
preset-cordis                  disabled: true
```

重启后的界面：

```
{ "sidebar": ["NMLite", "插件"], "pluginsWord": true }
```

⇒ **能加回来**。拿掉那段、重启后：

```
{ "sidebar": ["NMLite"], "pluginsWord": false }
```

**结论（如实记录）**：封闭层是**配置层**，不是权限系统。
它挡住"界面/会话里的顺手操作"，挡不住"能写这些文件的人"（以及 `--patch`、CLI）。
真正封死要靠 `$DSH_HOME` 的持有方式（专用用户/只读）+ 变更流程 —— 已写进
[../dsh-profile/still-reachable.md](../dsh-profile/still-reachable.md) §6 请用户决策。

---

## 5. 隔离与清理

- 全程 `DSH_HOME` = 本 worktree 内的临时目录；端口 `3099`（DSH）/`3921`（NMLite）/`3931`（假模型）都非默认。
- **没碰真 DSH 的证据**：DSH 安装目录与包 + 真实 pnpm store 近数小时被改文件数 = **0**；
  `~/.dsh/profiles` 的 mtime 仍是 `2026-09-23`（我启动的实例只写临时 DSH_HOME）。
- 收尾：三个进程已停、端口已释放、`.probe-*` 临时目录已删（含 NMLite 的真令牌文件）。
