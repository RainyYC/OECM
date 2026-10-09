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
