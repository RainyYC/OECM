/*
 * fake-consumer — 依赖 cross-management@1.x（不提供任何能力）。
 *
 * 用途：① 拓扑排序里排在 fake-provider 之后；
 *       ② 与 fake-consumer-v2 组成"同一需求的主版本匹配/不匹配"的对照组。
 *
 * ⚠️ 需求用 CrossService.requirement（主版本 1），与 provider 的提供版本同源。
 *    两个插件不能在"1"这个数字上各写一遍——那样契约改主版本时，
 *    只会有一半跟着变，测试会以"依赖不满足"的形式莫名其妙地红。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.CapabilityRequirement;
import com.nmlite.plugin.CrossService;
import com.nmlite.plugin.CoreContext;

import java.util.Collections;

public final class FakeConsumerPlugin extends FakePluginBase {

    public FakeConsumerPlugin() {
        super(
                "fake-consumer",
                "1.0.0",
                Collections.emptyList(),
                Collections.singletonList(new CapabilityRequirement(CrossService.CAPABILITY_NAME, 1)));
    }

    @Override
    protected void onLoaded(CoreContext context) {
        // 记录 requireCapability 的结果：这是插件侧观察"依赖是否真的被满足"的唯一窗口。
        // 若加载器只按排序启动、却没把能力真正登记进注册表，这里会拿到 null，
        // 而"启动顺序对了"的断言仍然会通过——故必须单独记录。
        probe("requiredCapability", String.valueOf(context.requireCapability(CrossService.CAPABILITY_NAME)));
    }
}
