/*
 * fake-chain-c — 依赖链末端（被依赖者）。提供 chain-c-capability@1.0.0。
 *
 * 用途：① 拓扑排序里必须【最先】启动（它不依赖任何东西）；
 *       ② 卸载不变量的关键角色：b、a 都还在时，卸载 c 必须返回 BLOCKED
 *          并列出阻塞它的依赖方（b 和/或 a）。
 *
 * ⚠️ 为什么链条用【独立的能力名】而不是复用 cross-management：
 *    若 A/B/C 都围绕 cross-management 声明，那么 fake-provider 与
 *    fake-chain-* 之间就会意外产生依赖关系（甚至歧义），
 *    两条互不相干的测试线会互相污染。各自独立命名后，
 *    "只把 chain 三个 jar 放进目录"就能得到一条干净的链。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.Capability;

import java.util.Collections;

public final class FakeChainCPlugin extends FakePluginBase {

    public static final String CAPABILITY_NAME = "chain-c-capability";
    public static final String CAPABILITY_VERSION = "1.0.0";

    public FakeChainCPlugin() {
        super(
                "fake-chain-c",
                "1.0.0",
                Collections.singletonList(new Capability(CAPABILITY_NAME, CAPABILITY_VERSION)),
                Collections.emptyList());
    }
}
