/*
 * fake-chain-a — 链条头（依赖方）。不提供任何能力，只依赖 chain-b-capability@1.x。
 *
 * 用途：① 拓扑排序里必须【最后】启动；
 *       ② 若只放 a 的 jar（不放 b、c），它必须 BLOCKED 而不是启动失败——
 *          BLOCKED 是"等条件具备后可能自愈"的状态，§6.2 明确要求区分。
 *          故加载器必须先放 a 再放 b/c，a 自己从 BLOCKED 迁到 STARTED，
 *          无需重启核心。这条只有靠"先坏后好"的目录摆放才测得到。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.CapabilityRequirement;
import com.nmlite.plugin.CoreContext;

import java.util.Collections;

public final class FakeChainAPlugin extends FakePluginBase {

    public static final String REQUIRED_NAME = "chain-b-capability";

    public FakeChainAPlugin() {
        super(
                "fake-chain-a",
                "1.0.0",
                Collections.emptyList(),
                Collections.singletonList(new CapabilityRequirement(REQUIRED_NAME, 1)));
    }

    @Override
    protected void onLoaded(CoreContext context) {
        probe("requiredCapability", String.valueOf(context.requireCapability(REQUIRED_NAME)));
    }
}
