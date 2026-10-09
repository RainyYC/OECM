/*
 * fake-consumer-v2 — 依赖 cross-management@2.x（主版本不匹配）。
 *
 * 用途：期望状态 = BLOCKED，reason 里必须指出缺哪个能力哪个版本。
 *
 * ⚠️ 主版本刻意写【字面量 2】而不是从 CrossService 常量推导：
 *    本插件的全部意义就是"要求一个不存在的版本"，从常量推导会让它随契约
 *    一起变成 1.x，于是测试永远等不到 BLOCKED，且不会有人发现——
 *    这正是"假插件其实没在测它名字所说的事"这一类静默失效。
 *    代价是契约主版本升到 2 时本插件会变成"可满足"，届时它会以
 *    "期望 BLOCKED 实得 STARTED"的形式明确报错，而不是静默通过。
 */
package com.nmlite.plugin.fake;

import com.nmlite.plugin.CapabilityRequirement;
import com.nmlite.plugin.CrossService;

import java.util.Collections;

public final class FakeConsumerV2Plugin extends FakePluginBase {

    public FakeConsumerV2Plugin() {
        super(
                "fake-consumer-v2",
                "1.0.0",
                Collections.emptyList(),
                Collections.singletonList(new CapabilityRequirement(CrossService.CAPABILITY_NAME, 2)));
    }
}
