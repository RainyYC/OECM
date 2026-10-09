/*
 * fake-simple — 无依赖、无能力的最小插件。
 *
 * 用途：热插拔的基本正确性——装载 / 启动 / 停止 / 卸载四个回调的【顺序】。
 * 它是唯一一个不依赖能力注册表的插件，故任何"顺序恰好等于 X"的断言
 * 都能在它身上先跑通，再去测链条插件（避免把"顺序错"与"依赖没满足"混在一起排查）。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.CoreContext;

public final class FakeSimplePlugin extends FakePluginBase {

    public FakeSimplePlugin() {
        // traceId = id = "fake-simple"，无能力、无依赖。
        super("fake-simple", "1.0.0", java.util.Collections.emptyList(), java.util.Collections.emptyList());
    }

    @Override
    protected void onLoaded(CoreContext context) {
        // 记录注入的配置命名空间（§6.3：插件配置独立命名空间）。
        // 记录的是【键集合】而不是值——值可能随环境变化，断言会变成环境依赖。
        probe("configKeys", String.join(",", context.getConfig().keys()));
        probe("descriptorId", context.getDescriptor().getId());
    }

    @Override
    protected void onStarted() {
        // 刻意不申请任何受管资源：用来验证"没有资源的插件也能正常卸载"。
        probe("started", "true");
    }
}
