/*
 * fake-chain-b — 链条中段。既提供 chain-b-capability@1.0.0，又依赖 chain-c-capability@1.x。
 *
 * 用途：既是依赖方又是被依赖方——这正是"逆拓扑序卸载"最有价值的观测点：
 *   只有中间节点同时具备两种身份，才能区分出"卸载顺序按拓扑排"与
 *   "卸载顺序恰好等于加载顺序的倒序"这两种实现（在纯两节点场景下二者等价）。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.Capability;
import com.nmlite.plugin.CapabilityRequirement;
import com.nmlite.plugin.CoreContext;

import java.util.Collections;

public final class FakeChainBPlugin extends FakePluginBase {

    public static final String CAPABILITY_NAME = "chain-b-capability";
    public static final String CAPABILITY_VERSION = "1.0.0";
    public static final String REQUIRED_NAME = "chain-c-capability";

    public FakeChainBPlugin() {
        super(
                "fake-chain-b",
                "1.0.0",
                Collections.singletonList(new Capability(CAPABILITY_NAME, CAPABILITY_VERSION)),
                Collections.singletonList(new CapabilityRequirement(REQUIRED_NAME, 1)));
    }

    @Override
    protected void onLoaded(CoreContext context) {
        probe("requiredCapability", String.valueOf(context.requireCapability(REQUIRED_NAME)));
    }
}
