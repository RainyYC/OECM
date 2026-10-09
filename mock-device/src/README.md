# mock-device — 模拟 NETCONF 设备

**开发/测试工具，不进生产部署。**

外网开发没有可交互的真机，而传输层要验证的正是"与对端对话"这件事：
SSH 握手、RFC6242 chunked framing、hello/capabilities、message-id、subtree get、
edit-config（candidate + confirmed-commit）。

因此本模块用 MINA SSHD 的服务端跑一个**真的** SSH 服务，在上面实现 NETCONF
协议侧行为——而不是把 `NetconfTransport` 接口 mock 掉（那样上述每一项都测不到）。

被谁使用：
- `southbound` 的传输层测试
- `app` 的演示模式（无设备端到端跑通）

入口：`startMockDevice(MockDeviceConfig(...))`

---

## 1. 怎么起（传输层 / app 都看这一节）

```kotlin
val dev = startMockDevice(
    MockDeviceConfig(
        port = 0,                       // 0 = 系统分配随机端口，避免并发测试抢端口
        username = "mockuser",
        password = "mockpass",
        dataXml = """
            <components>
              <component><name>PORT-1-1-1</name><power>-60.0</power></component>
            </components>
        """.trimIndent(),              // 初始数据存储（<get> 回读、edit-config 修改的对象）
        responses = mapOf(              // 可脚本化的响应（见 §3）
            "<components/>" to """<components><component><name>PORT-1-1-1</name></component></components>""",
        ),
    ),
)
// dev.host = "127.0.0.1"（只绑回环），dev.port = 实际端口，dev.username/password = 你配的那个
// …用完必须关：
dev.use { /* … */ }   // 或 dev.close()
```

连接方式就是标准 NETCONF over SSH：`ssh -s <host> -p <port> netconf`
（**subsystem 名必须是 `netconf`**，不是 shell/exec）。mock 只接受口令认证，
不接受公钥；口令错了会被拒。

`port = 0` 时 `dev.port` 返回系统分配的实际端口（`SshServer.start()` 后读取），
并发起多个设备不会冲突。

## 2. 设备侧协议行为（与真机对齐的部分）

| 行为 | 说明 |
|---|---|
| hello | 子系统建立时**服务端主动发** hello（`]]>]]>` 收尾），含 `session-id`、`base:1.0`/`base:1.1` 等 12 项能力 |
| framing | 双方都通告 `base:1.1` → 之后用 RFC6242 分块 framing（`\n#<len>\n…\n##\n`，**回复也分块**）；否则继续 `]]>]]>` |
| `<get>` / `<get-config>` | 支持 subtree filter；**不支持 XPath**（`type="xpath"` → rpc-error）；**不支持叶子值过滤**（filter 里写 `<name>PORT-1-1-1</name>` 只按名字选，会回**全部**同名实例——与真机一致）；`<get-config><source><candidate/>` 可读未提交的 candidate |
| get 的回复形态 | 有 `<data>`、**没有 `<ok/>`**（据 `<ok/>` 判成功会永远判失败） |
| `<edit-config>` | 支持 `candidate` / `running`；`merge`/`replace`/`create`/`delete`/`remove`（按"第一个叶子"当键定位列表实例）；`create` 撞已有 → `data-exists`，`delete` 打不存在 → `data-missing` |
| `<commit>` | 普通 commit 落 running；`<commit><confirmed/></commit>` 进入 pending（默认 600s 超时，可用 `<confirm-timeout>` 覆盖） |
| ⚠️ `<confirmed/>` 必须是**空元素** | 写 `<confirmed>true</confirmed>` 会被拒：`error-tag=invalid-value`、`error-message="Invalid empty value length 4"`（真机 §4.6 实测原话，长度 = 值的字符数） |
| pending 期间 delete | 被拒：`error-tag=in-use`、`message="The request requires a resource that already is in use"`（§4.6 实测） |
| 回滚 | pending 到期自动回滚；`<cancel-commit/>` 回滚；**会话/通道关闭也立即回滚**（mock 用关通道代替真机的"超时后仍回滚"，不引入 sleep） |
| `<discard-changes>` | 未通告 → 直接拒（`operation-not-supported`）。真机也不支持，别在代码里依赖它 |
| `<close-session>` | 先回 `<ok/>`，然后服务端关通道（RFC6242 §5） |
| `<validate>` | 回 `<ok/>` |
| message-id | 一律**回显**客户端发来的那个（真机行为）。要测"客户端是否校验 message-id"，用 `raw:` 规则故意回错（见 §3） |
| 其他操作 | 用 `defaultResponse`（默认 `<ok/>`） |

## 3. 怎么配响应（脚本化异常分支）

`MockDeviceConfig.responses`：key 是**匹配规则**，value 是**回复**。按 Map 迭代顺序取**第一条命中**：

| key 形态 | 语义 |
|---|---|
| `tag:get` | `<rpc>` 下第一个操作元素的 localName 等于 `get` |
| `filter:<components/>` | 只在 `<filter>` 子树里匹配（用于"同一操作、不同过滤"给不同回复）；匹配前会去掉 xmlns 声明，所以写 `<components/>` 就够了 |
| `contains:<text>` 或裸 key（如 `<edit-config`） | 整条 RPC 原文包含该子串 |
| `exact:<xml>` | RPC 原文（去首尾空白）完全相等 |
| `raw:<text>` | 同上匹配，但回复**原样发出**：不改 message-id、不包装（测客户端校验用） |

value 的两种形态：
- **完整回复**（根元素是 `<rpc-reply>`，如 `MockDeviceConfig.DEFAULT_OK`）→ 原样发出，只回显 message-id；
- **data 片段**（如 `<components>…</components>`）→ 包成 `<rpc-reply><data>…</data></rpc-reply>`；
  请求是 `<get>`/`<get-config>` 且带 subtree filter 时，**filter 会真实生效**。

示例：让 `<get>` 回一个 rpc-error（客户端异常路径）

```kotlin
responses = mapOf("tag:get" to """
    <rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="1">
      <rpc-error><error-type>protocol</error-type><error-tag>invalid-value</error-tag>
      <error-severity>error</error-severity>
      <error-message xml:lang="en">Invalid value for the requested node.</error-message></rpc-error>
    </rpc-reply>""")
```

## 4. 怎么断言"客户端发出的报文"

```kotlin
dev.receivedRpcs        // List<String>：迄今收到的 **RPC 原文**（trim 过、按到达顺序，跨会话）
dev.receivedHellos      // List<String>：收到的客户端 hello 原文（可断言它通告了 base:1.1）
dev.clearReceived()     // 清空 RPC 记账（分阶段断言）
```

`receivedRpcs` 是**关键证据面**：它验证的是客户端真实发出的字节，而不只是客户端收到了什么。
典型用法（写路径的硬要求）：

```kotlin
transport.rpc(Rpc(editConfigXml))            // 客户端下发
assertTrue(dev.receivedRpcs.single().contains("<confirmed/>"))
assertFalse(dev.receivedRpcs.single().contains("<confirmed>true</confirmed>"))
```

## 5. 已知边界（有意为之，别当缺陷）

- **不校验 YANG 模型**：不检查叶子是否存在/类型是否合法（真机才校验）。mock 验证的是
  **协议侧行为**，不是数据模型。列表实例的"键"按"编辑元素里第一个叶子"推断。
- **不校验命名空间**：filter 里元素命名空间为 null 或 NETCONF base 命名空间时按通配处理
  （否则每个 filter 都要手抄设备专有命名空间）。因此 mock **测不出**"客户端命名空间写错"。
- **`dataXml` 是追加的可选字段**（在 `MockDeviceConfig` 末尾、有默认值）：没有它，
  `<get>` 回读、`commit` 生效、confirmed-commit 回滚都没有可观测对象。
- **confirmed-commit 的超时**：测试里不要 `sleep`。用 `FakeScheduler` 直接触发回滚
  （协议层单测），或断开通道断言回滚（端到端）。

## 6. 代码地图

| 文件 | 职责 |
|---|---|
| `Framing.kt` | RFC6242 §4 两种 framing 的纯函数编解码 + 增量解码器（不碰 IO） |
| `NetconfXml.kt` | mock 内部的 DOM 读写（解析/序列化/message-id 回显/命名空间匹配） |
| `SubtreeFilter.kt` | RFC6241 §6.4.1 子集过滤（按真机能力边界裁剪） |
| `ResponseRules.kt` | `responses` 的规则匹配 |
| `EditMerge.kt` | edit-config 的 merge/replace/create/delete/remove |
| `MockDeviceProtocol.kt` | 协议侧状态机（hello/get/edit-config/commit/回滚）—— **不碰 socket** |
| `MinaMockDevice.kt` | MINA SSHD 服务端 + `netconf` subsystem + 每条 RPC 记账 |
| `MockDevice.kt` | 冻结入口：`MockDeviceConfig` / `MockDeviceHandle` / `startMockDevice` |
